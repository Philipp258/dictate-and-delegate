'use strict';
// A note's journey end to end in the real app (headless): the speech model answers busy twice, the
// fallback writes it down, and the note goes to the assistant because its button was clicked while
// recording. The note page says where it is, Details shows every try with the real error. A second
// recording meant for the assistant fails to be written down: Home lists it under Needs you, and Retry
// writes it down and sends it (0.3.8 forgot that choice on Retry). The text to insert comes back to the first note.
// Run: scripts/e2e.sh journey

const assert = require('assert/strict');
const fs = require('fs');
const path = require('path');
const { app } = require('electron');
const { startFake } = require('../support/fakes');
const { fakeLink } = require('../support/fake-link');
const { waitFor, sleep } = require('../../src/core/util');

module.exports = async function (dd) {
  const [or, service] = await Promise.all([startFake('fake_openrouter.py'), fakeLink({ answer: () => {} })]);
  process.env.DD_OPENROUTER_URL = or.url + '/api/v1';
  try {
    const { ctx } = dd;
    ctx.vault.set('openrouterKey', 'sk-or-fake');
    // 0. After the update: you had an assistant, and no link yet. It's said on Home, in Settings, and
    // where you'd use it; nothing you say is lost.
    ctx.prefs.set('onboarded', true);
    ctx.prefs.set('chiefId', 'thr_old');
    const first = dd.openMain('home');
    const page = () => first.webContents.executeJavaScript('document.body.innerText').catch(() => '');
    const press = (label) =>
      first.webContents.executeJavaScript(`(() => { const b = [...document.querySelectorAll('button')].find((x) => x.textContent.trim() === ${JSON.stringify(label)}); if (b) b.click(); return !!b; })()`);
    const shot = async (name) => process.env.DD_UI_OUT && (await sleep(500), fs.writeFileSync(path.join(process.env.DD_UI_OUT, name + '.png'), (await first.webContents.capturePage()).toPNG()));
    await waitFor(async () => /Your assistant needs a new link\s+Since this update the app reaches it over a link\. Paste yours to go on\./.test(await page()), 15000, 'the card on Home');
    await shot('needs-link-home');
    assert.ok(await press('Paste the link'));
    await waitFor(async () => /Go on without an assistant/.test(await page()), 10000, 'the page to paste it');
    await shot('needs-link-page');
    dd.openMain('home');
    await waitFor(async () => /Paste the link/.test(await page()), 10000, 'Home again');
    dd.startCall();
    await waitFor(async () => /Go on without an assistant/.test(await page()), 10000, 'the page, on starting a call');
    assert.ok(!dd.call().snapshot().active);
    await or.post('/test/script', { transcribe: [{ text: 'Said before the link was there.' }] });
    const early = dd.dictation();
    await early.start();
    await waitFor(() => early.snapshot().state === 'recording', 10000, 'recording without a link');
    await sleep(1200);
    dd.startCall(); // The shortcut while dictating: the recording goes on.
    assert.equal(early.snapshot().state, 'recording');
    dd.panelAction('assistant');
    await early.stop();
    await waitFor(() => /What you said is kept as a note/.test(early.snapshot().session.message), 15000, 'the line on the panel');
    const kept0 = early.snapshot().session.noteId;
    dd.openMain('home');
    await waitFor(async () => /Needs you[^]*no link was connected, so it waits for you/i.test(await page()), 10000, 'the note under Needs you');
    await shot('needs-link-note');
    assert.ok(await first.webContents.executeJavaScript("[...document.querySelectorAll('.warncard')].every((c) => c.scrollWidth <= c.clientWidth)"), 'the lines stay in their cards');

    // The link is an invitation: clicked twice it's used once, and the key it brought is what's kept.
    const invitation = service.invite();
    assert.deepEqual(await Promise.all([ctx.connect(invitation), ctx.connect(invitation)]), Array(2).fill('✓  Connected to Alfred.'));
    const kept = () => JSON.parse(fs.readFileSync(path.join(app.getPath('userData'), 'secrets.json'), 'utf8')).linkKey;
    assert.equal(kept(), service.key);
    await waitFor(() => service.invitation === null, 5000, 'the invitation is over by itself');
    await assert.rejects(ctx.connect(invitation), /A link works only once/);
    // A new one whose key can't be saved: the old key stays in use, and the invitation still works.
    const old = service.key;
    const next = service.invite();
    const save = ctx.vault.save;
    ctx.vault.save = () => {
      throw new Error('the disk is full');
    };
    await assert.rejects(ctx.connect(next), /The key could not be saved: the disk is full/);
    ctx.vault.save = save;
    assert.equal(ctx.vault.get('linkKey'), old);
    await ctx.connect(next);
    assert.equal(kept(), service.key);
    await ctx.link.test();
    await waitFor(async () => !/needs a new link/.test(await page()), 10000, 'the card is gone');
    assert.equal(await early.sendNote(kept0, 'USER'), null);
    assert.equal(service.of('said')[0].text, 'Said before the link was there.');
    service.done(service.of('said')[0].id);
    service.taken.length = 0;
    const said = () => service.of('said').map((f) => f.text);
    const d = dd.dictation();

    // 1. Busy twice, then the fallback; Send to Alfred clicked while recording.
    await or.post('/test/script', { transcribe: [{ error: 'busy' }, { error: 'busy' }, { text: 'Remind me to call the garage about the brakes.' }] });
    await d.start();
    await waitFor(() => d.snapshot().state === 'recording', 10000, 'recording');
    await sleep(1500);
    dd.panelAction('assistant');
    await d.stop();
    await waitFor(() => d.snapshot().state === 'copied', 30000, 'written down by the fallback').catch((e) => {
      throw new Error(e.message + ' ' + JSON.stringify(d.snapshot()));
    });
    await waitFor(() => said().some((c) => c.includes('call the garage')), 15000, 'sent');
    const id = d.snapshot().session.noteId;
    const note = ctx.history.load(id);
    assert.equal(note.fallbackUsed, 'openai/gpt-transcribe');
    const speech = note.log.filter((x) => x.step === 'speech');
    assert.equal(speech.length, 3, JSON.stringify(note.log));
    assert.match(speech[0].error, /HTTP 429/);
    await waitFor(() => ctx.history.load(id).chiefSent, 5000, 'known to be sent');
    assert.equal(ctx.history.load(id).chiefRequest, service.of('said')[0].id);
    service.insert('Hello, the brakes squeak.', { to: service.of('said')[0].id });
    await waitFor(() => d.snapshot().session.reply, 10000, 'the text to insert on the panel');
    dd.panelAction('insertReply');
    await waitFor(() => service.of('heard').length === 1, 10000, 'taken');

    // 2. The note page says where it is; Details has every try and its network log lines.
    const win = dd.openMain('note:' + id);
    const text = () => win.webContents.executeJavaScript('document.body.innerText').catch(() => '');
    await waitFor(async () => /Sent to Alfred/.test(await text()), 15000, 'the note page').catch(async (e) => {
      throw new Error(e.message + ': ' + (await text()).slice(0, 600));
    });
    assert.match(await text(), new RegExp('request ' + ctx.history.load(id).chiefRequest));
    // It pauses for hours: the page says so, and no failure.
    service.state(service.of('said')[0].id, 'waiting', 'usage limit until 16:00');
    await waitFor(async () => /waiting for Alfred: usage limit until 16:00/.test(await text()), 10000, 'why it waits');
    service.state(service.of('said')[0].id, 'working');
    await waitFor(async () => !/usage limit/.test(await text()), 10000, 'it goes on');
    const click = (label) =>
      win.webContents.executeJavaScript(`(() => { const b = [...document.querySelectorAll('button')].find((x) => x.textContent.trim() === ${JSON.stringify(label)}); if (b) b.click(); return !!b; })()`);
    assert.ok(await click('Details'), 'a Details button');
    await waitFor(async () => /Steps and tries/.test(await text()), 10000, 'the details page');
    const details = await text();
    assert.match(details, /writing down \| microsoft\/mai-transcribe-2\.5 .*failed: The model is busy or rate-limited \(HTTP 429/);
    assert.match(details, /to the assistant \| .*request/);
    assert.match(details, /note [0-9a-f]{8}/, 'its network log lines');
    assert.match(details, /body \{"error"/, 'the error answer is kept');

    // 3. Meant for the assistant, not written down: Needs you on Home; Retry writes it down and sends it.
    await or.post('/test/script', { transcribe: [{ error: 'invalid' }, { error: 'invalid' }] });
    await d.start();
    await waitFor(() => d.snapshot().state === 'recording', 10000, 'recording again');
    await sleep(1200);
    dd.panelAction('assistant');
    await d.stop();
    await waitFor(() => d.snapshot().state === 'error' || d.hasSavedRecording(), 15000, 'the failure').catch((e) => {
      throw new Error(e.message + ' ' + JSON.stringify(d.snapshot()));
    });
    dd.openMain('home');
    await waitFor(async () => /Needs you/i.test(await text()), 15000, 'Needs you on Home').catch(async (e) => {
      throw new Error(e.message + ': ' + (await text()).slice(0, 800));
    });
    assert.match(await text(), /For Alfred: not written down: OpenRouter couldn't run this request \(HTTP 400\): Fake invalid request The audio is kept/);
    await or.post('/test/script', { transcribe: [{ text: 'Second note for Alfred.' }] });
    await d.retry();
    await waitFor(() => said().includes('Second note for Alfred.'), 15000, 'the retried note sent');
  } finally {
    or.stop();
    await service.stop();
  }
};
