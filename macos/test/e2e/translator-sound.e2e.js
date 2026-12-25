'use strict';
// The translator with the real audio window (headless, a WAV as the microphone): the window dies in
// the middle, Aloud is switched, a cloud link reaches only the beta, and quitting right after End
// waits for the last words. Soniox is made up.
// Run: DD_FLAVOR=beta scripts/e2e.sh translator-sound

const assert = require('assert/strict');
const { WebSocketServer } = require('ws');
const { SONIOX_KEY } = require('../../src/core/translate/access');
const { waitFor, sleep } = require('../../src/core/util');

module.exports = async function (dd) {
  const { ctx } = dd;
  const soniox = new WebSocketServer({ port: 0, host: '127.0.0.1' });
  let bytes = 0,
    ws = null;
  soniox.on('connection', (c) => {
    ws = c;
    c.on('message', (d, bin) => {
      if (bin) return (bytes += d.length);
      // The last words take a second.
      if (/finalize/.test(d)) setTimeout(() => c.send(JSON.stringify({ tokens: [{ text: 'The very last words.', is_final: true, start_ms: 0, end_ms: 900, speaker: '1', language: 'en', translation_status: 'original' }, { text: 'Las últimas palabras.', is_final: true, language: 'es', translation_status: 'translation' }, { text: '<fin>', is_final: true }] })), 1000);
    });
  });
  await new Promise((r) => soniox.on('listening', r));
  process.env.DD_SONIOX_URL = 'ws://127.0.0.1:' + soniox.address().port + '/';
  try {
    ctx.prefs.set('onboarded', true);
    ctx.vault.set(SONIOX_KEY, 'soniox-fake');
    const t = dd.translator();
    t.open();
    await t.methods.change({ where: 'room', mine: 'en', theirs: 'es', read: false });
    await t.methods.start();
    await waitFor(() => bytes > 32000, 8000, 'the microphone at the service');
    const talk = t.talk();

    // Aloud, on and off quickly: the microphone goes on as it is.
    let started = 0;
    const real = dd.audio.mixStart.bind(dd.audio);
    dd.audio.mixStart = (...a) => (started++, real(...a));
    await Promise.all([t.methods.change({ read: true }), t.methods.change({ read: false })]);
    await sleep(300);
    assert.equal(started, 0);
    assert.equal(talk.running, true);

    // The audio window dies: it's started again, and the hole is marked.
    dd.audio.win.webContents.forcefullyCrashRenderer();
    await waitFor(() => started === 1 && talk.chat.items.some((i) => i.kind === 'gap'), 15000, 'the sound again');
    const had = bytes;
    await waitFor(() => bytes > had + 32000, 8000, 'sound after it');
    assert.equal(talk.running, true);
    // Again right after: not in circles; it stops and says so.
    dd.audio.win.webContents.forcefullyCrashRenderer();
    await waitFor(() => !talk.running && talk.problems.some((p) => /press Resume/.test(p.text)), 8000, 'it says so');
    await t.methods.resume();
    await waitFor(() => talk.running && talk.state === 'listening' && ws.readyState === 1, 15000, 'going on');
    const then = bytes;
    await waitFor(() => bytes > then + 64000, 8000, 'sound once more');

    // End, and at once Quit: both wait for the last words.
    t.methods.end();
    await t.quit();
    assert.equal(talk.state, 'over');
    const saved = JSON.parse(require('fs').readFileSync(require('path').join(ctx.files.transcripts, talk.record.id + '.json'), 'utf8'));
    assert.ok(saved.turns.some((x) => x.text === 'The very last words.'), JSON.stringify(saved.turns).slice(0, 400));

    // Stopped a moment after starting, at any point of it: no microphone stays open.
    const open = () => dd.audio.win.webContents.executeJavaScript('!!mix');
    for (const ms of [0, 10, 20, 30, 45, 70]) {
      const starting = real({ pair: true, mic: true, system: false, what: 'translator' }, () => {}).catch(() => {});
      await sleep(ms);
      dd.audio.mixStop('translator');
      await starting;
      await sleep(60);
      assert.equal(await open(), false, 'open after a stop at ' + ms + ' ms');
    }

    // Quitting in a live transcript: its last words are waited for too.
    dd.audio.mixStart = (o, ...rest) => real({ ...o, system: false }, ...rest); // No sound of the computer here.
    const x = dd.transcripts();
    const before = bytes;
    await x.methods.start();
    await waitFor(() => bytes > before + 32000, 8000, 'the live transcript at the service');
    const id = x.live().transcript.id;
    await x.quit();
    const kept = JSON.parse(require('fs').readFileSync(require('path').join(ctx.files.transcripts, id + '.json'), 'utf8'));
    assert.ok(kept.turns.some((v) => /The very last words/.test(v.text)), JSON.stringify(kept.turns));
  } finally {
    for (const c of soniox.clients) c.terminate();
    soniox.close();
  }
};
