'use strict';
// The translator in the real app (headless): choosing, a call with two sources, words
// as they are spoken, a correction by the teacher, the small window, a lost connection, a refusal,
// Pause, the end, and the conversation among the transcripts.
// Soniox and OpenRouter are made up, the sound comes as frames of the two sources.
// Run: scripts/e2e.sh translator (or with DD_FLAVOR=beta)   (DD_UI_OUT=<folder> keeps pictures)

const assert = require('assert/strict');
const fs = require('fs');
const path = require('path');
const http = require('http');
const { nativeTheme } = require('electron');
const { WebSocketServer } = require('ws');
const openrouter = require('../../src/core/openrouter');
const { SONIOX_KEY } = require('../../src/core/translate/access');
const { rms } = require('../../src/core/translate/levels');
const { waitFor, sleep } = require('../../src/core/util');

const sound = (level) => {
  const b = Buffer.alloc(640);
  for (let i = 0; i < 320; i++) b.writeInt16LE(Math.round(Math.sin(i / 3) * level * 46000), i * 2);
  return b;
};
const LOUD = sound(0.1),
  QUIET = sound(0.001);

module.exports = async function (dd) {
  const { ctx } = dd;
  // ------------------------------------------------ made-up services
  const soniox = new WebSocketServer({ port: 0, host: '127.0.0.1', verifyClient: (i, done) => (refuse ? done(false, refuse, 'no') : done(true)) });
  let refuse = 0,
    ws = null,
    bytes = 0,
    pending = [];
  const configs = [];
  soniox.on('connection', (c) => {
    ws = c;
    bytes = 0;
    pending = [];
    c.on('message', (d, bin) => {
      if (bin) return (bytes += d.length);
      const m = d.toString() && JSON.parse(d);
      if (m.model) configs.push(m);
      if (m.type === 'finalize') c.send(JSON.stringify({ tokens: [...pending.splice(0).map((t) => ({ ...t, is_final: true })), { text: '<fin>', is_final: true }] }));
    });
  });
  await new Promise((r) => soniox.on('listening', r));
  process.env.DD_SONIOX_URL = 'ws://127.0.0.1:' + soniox.address().port + '/';
  let note = null;
  const asked = [];
  const router = http.createServer(async (req, res) => {
    let body = '';
    for await (const c of req) body += c;
    asked.push(req.url);
    res.setHeader('content-type', 'application/json');
    if (/decisions/.test(req.url)) return res.end(JSON.stringify({ answers: { add: { choice: note ? 'yes' : 'no', probabilities: { yes: note ? 0.95 : 0.05 } } }, usage: { cost: 0.0001 } }));
    const content = note && /better_language/.test(body) ? JSON.stringify(note) : 'ok';
    note = null;
    res.end(JSON.stringify({ choices: [{ message: { content } }], usage: { cost: 0.0002 } }));
  });
  await new Promise((r) => router.listen(0, '127.0.0.1', r));
  process.env.DD_OPENROUTER_URL = 'http://127.0.0.1:' + router.address().port + '/api/v1';

  // ------------------------------------------------ the real audio window first: the microphone alone
  const real = [];
  await dd.audio.mixStart({ pair: true, mic: true, system: false, what: 'translator' }, (mic, sys) => real.push([mic, sys]));
  await waitFor(() => real.length > 100, 8000, 'frames of the microphone');
  dd.audio.mixStop('translator');
  assert.ok(real.every(([mic, sys]) => mic.length === 640 && sys === null));
  assert.ok(real.some(([mic]) => rms(mic) > 0.01), 'with sound in them');

  // ------------------------------------------------ the sound: two sources, in real time
  let feed = null,
    speaks = '';
  dd.audio.mixStart = async (opts, onFrame) => {
    assert.equal(opts.pair, true);
    let sent = 0;
    const from = Date.now();
    clearInterval(feed);
    feed = setInterval(() => {
      for (; sent * 20 < Date.now() - from; sent++) {
        const gap = (sent * 20) % 300 >= 240;
        onFrame(opts.mic ? (speaks === 'me' && !gap ? LOUD : QUIET) : null, opts.system ? (speaks === 'them' && !gap ? LOUD : QUIET) : null);
      }
    }, 20);
    return { label: 'fake', rate: 16000 };
  };
  dd.audio.mixStop = () => clearInterval(feed);

  /** Somebody says this: words come one by one, then it's finished with its translation. */
  async function says(who, text, tr, lang, { finish = true, quick = false } = {}) {
    speaks = who;
    const voice = who === 'me' ? '1' : '2';
    const begin = bytes / 32;
    const words = text.split(/(?= )/);
    const wait = quick ? 60 : 130;
    const tokens = (n, final) => words.slice(0, n).map((t, i) => ({ text: t, start_ms: begin + i * wait, end_ms: begin + (i + 1) * wait, is_final: final, speaker: voice, language: lang, translation_status: 'original' }));
    const translation = (share, final) => ({ text: tr.slice(0, Math.ceil(tr.length * share)), is_final: final, speaker: voice, language: lang === 'es' ? 'en' : 'es', source_language: lang, translation_status: 'translation' });
    for (let n = 1; n <= words.length; n++) {
      await sleep(wait);
      pending = [...tokens(n, false), translation((n - 1) / words.length, false)];
      ws.send(JSON.stringify({ tokens: pending }));
    }
    if (!finish) return; // Still speaking.
    // No service gives times for sound it doesn't have yet (on a busy computer it comes late).
    await waitFor(() => bytes / 32 >= begin + words.length * wait, 8000, 'the sound of these words');
    speaks = '';
    pending = [];
    ws.send(JSON.stringify({ tokens: [...tokens(words.length, true), translation(1, true), { text: '<end>', is_final: true }] }));
  }

  const out = process.env.DD_UI_OUT;
  if (out) fs.mkdirSync(out, { recursive: true });
  const shot = async (win, name) => {
    if (!out) return;
    for (const mode of ['light', 'dark']) {
      nativeTheme.themeSource = mode;
      await sleep(350);
      fs.writeFileSync(path.join(out, `translator-${name}-${mode}.png`), (await win.webContents.capturePage()).toPNG());
    }
  };
  const on = (win) => {
    const js = (code) => win.webContents.executeJavaScript(code);
    const text = () => js('document.body.innerText').catch(() => '');
    return {
      js,
      text,
      shows: (re) =>
        waitFor(async () => re.test(await text()), 8000, String(re)).catch(async (e) => {
          throw new Error(e.message + ': ' + (await text()).slice(0, 1200));
        }),
      click: async (id) => {
        await waitFor(() => js(`(() => { const b = document.getElementById('${id}'); return !!b && !!b.offsetParent && !b.disabled; })()`), 5000, 'the button ' + id);
        await js(`document.getElementById('${id}').click()`);
      },
    };
  };

  try {
    // 1. No key yet: it says what it needs.
    ctx.prefs.set('onboarded', true);
    const t = dd.translator();
    const win = t.open();
    const w = on(win);
    await waitFor(() => !win.webContents.isLoading(), 8000, 'the window');
    await w.shows(/needs a speech service/);
    await shot(win, 'nokey');
    ctx.vault.set(openrouter.KEY, 'sk-or-fake');
    ctx.vault.set(SONIOX_KEY, 'soniox-fake');
    await t.methods.change({ where: 'call', mine: 'en', theirs: 'es', role: 'teacher', silenceMs: 1000 });
    await w.shows(/With your own key/);
    await shot(win, 'setup');

    // 2. The call: both sides, in both languages, whose it is by the source.
    await w.click('start');
    await waitFor(() => ws && configs.length === 1, 8000, 'the connection');
    assert.deepEqual(configs[0].translation, { type: 'two_way', language_a: 'en', language_b: 'es' });
    await w.shows(/Listening/);
    await shot(win, 'empty');
    await says('them', '¡Hola! ¿Qué tal el fin de semana?', 'Hi! How was the weekend?', 'es');
    await w.shows(/How was the weekend/);
    await sleep(1300);
    await says('me', 'Really good, we went to the mountains and walked all day.', 'Muy bien, fuimos a la montaña y caminamos todo el día.', 'en');
    await sleep(1300);
    await says('them', 'Qué bonito. ¿Y ahora en español? Cuéntame qué hicisteis.', 'How lovely. And now in Spanish? Tell me what you did.', 'es');
    await sleep(1300);
    // Spanish from him: still his, because it came from the microphone.
    note = { kind: 'mistake', speaker: 'learner', said: 'fuemos', better: 'fuimos', better_language: 'Spanish', why_mine: 'irregular past of ir', why_theirs: 'pasado irregular de ir' };
    await says('me', 'Nosotros fuemos a un lago muy grande.', 'We went to a very big lake.', 'es');
    await w.shows(/fuemos → fuimos\s+irregular past of ir/);
    assert.doesNotMatch(await w.text(), /pasado irregular/); // On a call nobody else sees this window.
    let lines = t.talk().chat.items.filter((i) => i.kind === 'line');
    assert.deepEqual(lines.map((i) => i.who), ['them', 'me', 'them', 'me']);
    await says('them', 'Muy bien, casi perfecto. Un lago, ¿en qué parte de', 'Very good, almost perfect. A lake, in which part of', 'es', { finish: false });
    await w.shows(/A lake, in which/);
    await shot(win, 'talk');

    // 3. The small window on top of the call.
    await w.click('float');
    await waitFor(() => t.float() && !t.float().webContents.isLoading(), 8000, 'the small window');
    const f = on(t.float());
    await f.shows(/A lake, in which/);
    await sleep(300);
    await shot(t.float(), 'float');

    // 4. The connection breaks while they speak: nothing said is lost, and it says so meanwhile.
    refuse = 503;
    ws.terminate();
    await w.shows(/kept meanwhile/);
    await f.shows(/onnect/);
    await shot(win, 'lost');
    speaks = 'me';
    await sleep(800);
    speaks = '';
    refuse = 0;
    await waitFor(() => configs.length === 2 && t.talk().state === 'listening', 12000, 'a new connection');
    await waitFor(() => bytes > 0.6 * 32000, 3000, 'the words said meanwhile');
    assert.match(await w.text(), /Un lago/); // What was on screen stayed.
    await says('them', 'Un lago, ¿en qué parte de España?', 'A lake, in which part of Spain?', 'es', { quick: true });
    await w.shows(/part of Spain/);
    await sleep(1100);
    await says('me', 'In the north, near the coast.', 'En el norte, cerca de la costa.', 'en', { quick: true });
    await w.shows(/near the coast/);

    // 5. No credit any more: it stops, says why, and Resume goes on.
    refuse = 402;
    ws.terminate();
    await w.shows(/credit is used up/);
    assert.equal(t.talk().running, false);
    await shot(win, 'refused');
    refuse = 0;
    const had = configs.length;
    await w.js("[...document.querySelectorAll('#notices button')].find((b) => b.textContent === 'Resume').click()");
    await waitFor(() => configs.length === had + 1 && t.talk().state === 'listening', 8000, 'going on');
    await w.shows(/Listening/);

    // 6. Pause and Resume, then the end; it's saved with both languages.
    await w.click('pause');
    await w.shows(/Paused/);
    await waitFor(() => ws.readyState === 3, 3000, 'nothing is billed while paused');
    await w.shows(/Resume/);
    await w.click('pause');
    await waitFor(() => t.talk().state === 'listening', 8000, 'listening again');
    await sleep(300); // The sound held meanwhile has arrived.
    await says('them', 'Perfecto, hasta el jueves.', 'Perfect, see you Thursday.', 'es', { quick: true });
    await w.shows(/see you Thursday/);
    assert.equal(t.talk().chat.items.at(-1).who, 'them');
    await w.click('end');
    await w.shows(/Saved in Transcripts/);
    assert.equal(t.float(), null);
    await shot(win, 'ended');
    await w.click('saved');
    const past = dd.transcripts().open();
    const p = on(past);
    await p.shows(/see you Thursday/);
    await p.shows(/fuimos/);
    await shot(past, 'past');
  } finally {
    clearInterval(feed);
    for (const c of soniox.clients) c.terminate();
    soniox.close();
    router.close();
  }
};
