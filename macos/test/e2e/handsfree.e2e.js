'use strict';
// A hands-free call end to end in the real app (headless): the fake microphone talks for 2.4 s
// and pauses; the turn is written down at the fake OpenRouter, Jev says it's a question, it goes
// over the link to a small service, whose answer comes back in two parts, the voice is fetched and
// played by the audio window, a cut heals by itself, and hanging up tells the service the call ended.
// Run: DD_WAV_PATTERN=call DD_WAV_SECONDS=7 scripts/e2e.sh handsfree

const assert = require('assert/strict');
const fs = require('fs');
const path = require('path');
const { startFake } = require('../support/fakes');
const { fakeLink } = require('../support/fake-link');
const { waitFor, sleep, withTimeout } = require('../../src/core/util');

const step = (what) => {
  if (process.env.DD_TRACE) fs.appendFileSync(process.env.DD_TRACE, `e2e: ${what} ${Date.now()}\n`);
};

module.exports = async function (dd) {
  const [or, service] = await Promise.all([startFake('fake_openrouter.py'), fakeLink({ answer: (f, s) => {
    // The first question is answered in two parts; what comes after isn't answered.
    if (s.of('said').length > 1) return s.done(f.id);
    s.state(f.id, 'working');
    s.say('At ten.', { to: f.id, call: f.call });
    s.say('At the agency.', { to: f.id, call: f.call });
    s.done(f.id);
  } })]);
  process.env.DD_OPENROUTER_URL = or.url + '/api/v1';
  const shots = process.env.DD_SHOTS || '/tmp/dd-e2e';
  fs.mkdirSync(shots, { recursive: true });
  try {
    const { ctx } = dd;
    ctx.vault.set('openrouterKey', 'sk-or-fake');
    await ctx.connect(service.link);
    ctx.prefs.set('hfEndOfTurnPauseMs', 1500); // The looped WAV pauses 4.6 s, less than the default 5 s.
    ctx.prefs.set('hfLive', false); // No AssemblyAI here: turns are written down from their audio.
    await or.post('/test/script', {
      transcribe: [{ text: 'What time is the viewing tomorrow? Over.', cost: 0.001 }],
      decide: [{ turn: 'question' }, { turn: 'question' }, { turn: 'question' }],
    });
    const said = (text) => service.of('said').find((f) => f.text.includes(text));
    const calls = () => service.of('call').map((f) => f.state);

    step('start call');
    dd.startCall();
    const call = dd.call();
    await waitFor(() => call.active(), 5000, 'call active');
    await waitFor(() => calls().includes('started'), 15000, 'call start told');
    await waitFor(() => said('What time is the viewing tomorrow?'), 25000, 'the turn sent').catch((e) => {
      throw new Error(e.message + ' log: ' + JSON.stringify(call.snapshot().reasons).slice(0, 800));
    });
    step('turn sent');
    const message = said('What time is the viewing tomorrow?');
    assert.equal(message.from, 'call');
    assert.equal(message.call, service.of('call')[0].call);
    await capture(dd, path.join(shots, 'callbar.png'));

    await waitFor(async () => (await or.get('/test/requests')).requests.some((r) => r.kind === 'speech'), 15000, 'the voice was fetched');
    await waitFor(() => ['PLAYING', 'REPLY_COMING'].includes(call.snapshot().live) || /Playing|Reply/.test(call.snapshot().liveLabel), 15000, 'the reply plays').catch((e) => {
      throw new Error(e.message + ' ' + JSON.stringify(call.snapshot()).slice(0, 900));
    });
    step('reply playing');
    await waitFor(() => !['PLAYING', 'REPLY_COMING'].includes(call.snapshot().live), 20000, 'the reply ended');
    const log = fs.readFileSync(ctx.files.handsFreeLog, 'utf8');
    assert.match(log, /reply|read/i, 'the call log has the reply');

    // The connection goes in the call: it stays on, and heals by itself.
    step('cut');
    const before = service.connections;
    service.cut();
    await waitFor(() => service.connections > before && ctx.link.status().ready, 15000, 'connected again');
    assert.ok(call.active());

    step('end call');
    await withTimeout(call.end(), 50000, 'the end');
    await waitFor(() => calls().includes('ended'), 15000, 'call end told');
    // Every part of the answer is told of once: heard, or missed.
    const told = [...service.of('heard').flatMap((f) => f.ns), ...service.taken.flatMap((f) => (f.missed || []).map((m) => m.n))];
    assert.deepEqual([...new Set(told)].sort(), [1, 2], JSON.stringify(service.taken));
    const notes = ctx.history.all().filter((n) => n.json.handsFree);
    assert.ok(notes.some((n) => n.json.chiefRequest === message.id), 'the note of the message sent, among ' + notes.map((n) => n.json.chiefRequest).join(', '));
    fs.writeFileSync(path.join(shots, 'handsfree.log'), log);
    // The technical data, as the running app collects it: the call and its message, no text.
    const events = ctx.telemetry.lines().map((l) => JSON.parse(l));
    assert.ok(events.some((e) => e.kind === 'call' && e.ended === 'by hand' && e.turns >= 1), JSON.stringify(events));
    assert.ok(events.some((e) => e.kind === 'message' && e.request === message.id && e.handsFree));
    assert.ok(!/viewing|agency/.test(ctx.telemetry.read()));
    // And Send everything, through the window's API's own parts.
    await ctx.everything.prepare({ calls: true });
    assert.equal(await ctx.everything.send(true), null, ctx.everything.line());
    assert.equal(service.of('report').length, 1);
  } finally {
    or.stop();
    await service.stop();
  }
};

async function capture(dd, file) {
  try {
    const { BrowserWindow } = require('electron');
    const bar = BrowserWindow.getAllWindows().find((w) => /callbar/.test(w.webContents.getURL()));
    if (!bar) return;
    const img = await withTimeout(bar.webContents.capturePage(), 3000);
    fs.writeFileSync(file, img.toPNG());
  } catch (e) {
    console.log('screenshot failed', e.message);
  }
}
