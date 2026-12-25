'use strict';
// A conversation against fake services: the live connection, breaks, refusals, the text model
// stepping in, reading aloud, and what is saved.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const { WebSocketServer } = require('ws');
const { waitFor } = require('../src/core/util');
const { TranscriptStore } = require('../src/core/live-transcript');
const { Translator } = require('../src/core/translate/translator');
const { Cloud, CloudError, codeOf } = require('../src/core/cloud');
const openrouter = require('../src/core/openrouter');

const until = (c, what) => waitFor(c, 4000, what);
const tone = (level) => {
  const b = Buffer.alloc(640);
  for (let i = 0; i < 320; i++) b.writeInt16LE(Math.round(Math.sin(i / 3) * level * 46000), i * 2);
  return b;
};
const LOUD = tone(0.1),
  QUIET = tone(0.001);

async function service({ refuse = null } = {}) {
  const p = { all: [], latest: null, refuse };
  p.wss = new WebSocketServer({ port: 0, host: '127.0.0.1', perMessageDeflate: false, verifyClient: (i, done) => (p.refuse ? done(false, p.refuse[0], p.refuse[1]) : done(true)) });
  p.wss.on('connection', (c, req) => {
    const conn = { socket: c, headers: req.headers, bytes: 0, texts: [] };
    p.all.push(conn);
    p.latest = conn;
    c.on('message', (d, bin) => {
      if (bin) return (conn.bytes += d.length);
      conn.texts.push(JSON.parse(d.toString()));
      if (/finalize/.test(d.toString()) && !p.deaf) c.send(JSON.stringify({ tokens: [{ text: '<fin>', is_final: true }] }));
    });
    c.on('error', () => {});
  });
  await new Promise((r) => p.wss.on('listening', r));
  p.url = `ws://127.0.0.1:${p.wss.address().port}/`;
  p.say = (text, tr, { lang = 'es', from = 0, end = true, speaker = '1' } = {}) => {
    const tokens = text.split(/(?= )/).map((t, i) => ({ text: t, start_ms: from + i * 200, end_ms: from + i * 200 + 180, is_final: end, speaker, language: lang, translation_status: 'original' }));
    if (tr) tokens.push({ text: tr, is_final: end, language: lang === 'es' ? 'en' : 'es', source_language: lang, translation_status: 'translation' });
    if (end) tokens.push({ text: '<end>', is_final: true });
    p.latest.socket.send(JSON.stringify({ tokens }));
  };
  p.close = () => {
    for (const c of p.wss.clients) c.terminate();
    return new Promise((r) => p.wss.close(r));
  };
  return p;
}

function make(p, settings = {}, more = {}) {
  const store = new TranscriptStore(fs.mkdtempSync(path.join(os.tmpdir(), 'dd-conv-')));
  const said = [];
  const t = new Translator({
    settings: { mode: 'talk', mic: true, system: true, mine: 'en', theirs: 'es', service: 'soniox', silenceMs: 1000, read: false, role: '', ...settings },
    access: async () => ({ url: p.url, headers: { Authorization: 'Bearer k' } }),
    explain: (ex) => ({ message: ex.message, fatal: !!ex.fatal || /HTTP 40[123]/.test(ex.message) }),
    text: { cost: 0, translate: async (x) => ({ text: 'model: ' + x, by: '' }) },
    say: (text, on) => {
      const s = { text, on, stopped: false, stop: () => (s.stopped = true) };
      said.push(s);
      return s;
    },
    store,
    retryMs: [30],
    ...more,
  });
  return { t, store, said };
}
const sound = (t, mic, sys, frames) => {
  for (let i = 0; i < frames; i++) t.audio(mic, sys);
};
const lines = (t) => t.chat.items.filter((i) => i.kind === 'line');

test('aCallIsWrittenDownWithWhoSpokeAndSaved', async () => {
  const p = await service();
  const { t, store } = make(p);
  try {
    t.start();
    await until(() => t.state === 'listening', 'connected');
    await until(() => p.latest.texts.length, 'the config');
    assert.deepEqual(p.latest.texts[0].translation, { type: 'two_way', language_a: 'en', language_b: 'es' });
    assert.equal(p.latest.headers.authorization, 'Bearer k');
    sound(t, QUIET, LOUD, 60);
    p.say('Hola amiga', 'Hello friend');
    await until(() => lines(t).length === 1, 'a line');
    assert.equal(lines(t)[0].who, 'them');
    assert.equal(lines(t)[0].tr, 'Hello friend');
    sound(t, QUIET, QUIET, 60); // 1.2 s of quiet
    await until(() => !t.chat.turn, 'the turn is over');
    const r = await t.finish();
    const saved = store.load(r.id);
    assert.equal(saved.kind, 'conversation');
    assert.deepEqual(saved.turns.map((x) => [x.who, x.text, x.tr]), [['them', 'Hola amiga', 'Hello friend']]);
  } finally {
    await t.finish();
    await p.close();
  }
});

test('aBreakLosesNothingTheSoundNotWrittenDownIsSentAgain', async () => {
  const p = await service();
  const { t } = make(p);
  try {
    t.start();
    await until(() => t.state === 'listening', 'connected');
    sound(t, QUIET, LOUD, 100);
    await until(() => p.latest.bytes === 64000, 'the sound');
    p.say('Hola amiga', 'Hello friend'); // written down up to 380 ms
    await until(() => lines(t).length === 1, 'a line');
    p.latest.socket.terminate();
    await until(() => t.state === 'reconnecting', 'broken');
    sound(t, QUIET, LOUD, 50);
    await until(() => p.all.length === 2 && t.state === 'listening', 'back');
    await until(() => p.latest.bytes === (100 - 19 + 50) * 640, 'the held sound');
    const gap = t.chat.items.find((i) => i.kind === 'gap');
    assert.equal(gap.lostMs, 0);
  } finally {
    await t.finish();
    await p.close();
  }
});

test('aRefusalStopsAndSaysWhyAndGoesOnLater', async () => {
  const p = await service({ refuse: [402, 'Payment Required'] });
  const { t } = make(p);
  try {
    t.start();
    await until(() => t.state === 'refused', 'refused');
    assert.match(t.snapshot().error.message, /HTTP 402/);
    assert.equal(t.running, false);
    p.refuse = null;
    t.resume();
    await until(() => t.state === 'listening', 'on again');
  } finally {
    await t.finish();
    await p.close();
  }
});

test('aLineTheServiceLeavesUntranslatedIsDoneByTheTextModel', async () => {
  const p = await service();
  const { t } = make(p);
  try {
    t.start();
    await until(() => t.state === 'listening', 'connected');
    sound(t, QUIET, LOUD, 60);
    p.say('Hola amiga', '');
    await until(() => lines(t)[0] && lines(t)[0].tr === 'model: Hola amiga', 'translated');
  } finally {
    await t.finish();
    await p.close();
  }
});

test('readingAloudOnACallIsOnlyTheirWordsAndStopsWhenSomeoneSpeaks', async () => {
  const p = await service();
  const { t, said } = make(p, { read: true });
  try {
    t.start();
    await until(() => t.state === 'listening', 'connected');
    sound(t, QUIET, LOUD, 60);
    p.say('¿Cómo estás hoy?', 'How are you today?');
    await until(() => lines(t).length === 1, 'a line');
    sound(t, QUIET, QUIET, 60);
    await until(() => said.length === 1, 'read');
    assert.equal(said[0].text, 'How are you today?');
    // The app's own voice, heard again, is nobody's words.
    p.say('How are you today?', '', { lang: 'en', from: 2000 });
    // Somebody really speaks: silent at once.
    p.say('I am very tired', 'Estoy muy cansado', { lang: 'en', from: 3000, end: false, speaker: '2' });
    await until(() => said[0].stopped, 'stopped');
    assert.equal(lines(t).length, 1);
    assert.equal(lines(t)[0].read, 'stopped');
  } finally {
    await t.finish();
    await p.close();
  }
});

test('requestsGoThroughTheCloudInCloudModeAndItsRefusalsArePlainWords', async () => {
  const seen = [];
  const server = http.createServer((req, res) => {
    seen.push([req.method, req.url, req.headers.authorization, req.headers['x-dd-kind']]);
    const answer = (status, body) => {
      res.writeHead(status, { 'content-type': 'application/json' });
      res.end(JSON.stringify(body));
    };
    if (req.url === '/v1/signup') return answer(200, { token: 'tok', name: 'mia' });
    if (req.url.endsWith('/chat/completions')) return answer(402, { error: { code: 'no_credit', message: 'x' } });
    if (req.url.endsWith('/decisions')) return answer(200, { answers: {} });
    answer(401, { error: { code: 'signed_out', message: 'x' } });
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const kv = (m = new Map()) => ({ get: (k, d) => (m.has(k) ? m.get(k) : d), set: (k, v) => m.set(k, v), remove: (k) => m.delete(k) });
  const vault = kv(new Map([['openrouterKey', 'mine']]));
  const cloud = new Cloud({ prefs: kv(), vault, host: '127.0.0.1:' + server.address().port });
  openrouter.useAccess(() => cloud.access());
  try {
    assert.equal(cloud.access(), null, 'own keys: the cloud is never asked');
    await cloud.signup({ invite: 'a', name: 'mia', password: 'p' });
    const client = new openrouter.OpenRouter({ vault, kind: 'translate' });
    await assert.rejects(client.chat({ model: 'x' }), (e) => e instanceof CloudError && e.fatal && /credits are used up/.test(e.message));
    await client.decide({ model: 'y' }, 1000);
    assert.deepEqual(seen[1], ['POST', '/v1/openrouter/chat/completions', 'Bearer tok', 'translate']);
    assert.equal(seen[2][1], '/v1/openrouter/decisions');
    await assert.rejects(cloud.account(), /signed out/);
    assert.equal(codeOf('{"error":{"code":429}}'), '');
    cloud.useKeys();
    assert.equal(openrouter.keyOf(vault), 'mine');
  } finally {
    openrouter.useAccess(null);
    server.close();
  }
});

test('scribeCutsALineBetweenThePeople', async () => {
  const { TextModels } = require('../src/core/translate/text');
  const said = 'Wie lange dauert das? Unos diez minutos, más o menos.';
  const answers = ['{"pieces":[{"language":"German","text":"Wie lange?","translation":"x"}]}', JSON.stringify({ pieces: [{ language: 'German', text: 'Wie lange dauert das?', translation: '¿Cuánto dura?' }, { language: 'Spanish', text: 'Unos diez minutos, más o menos.', translation: 'Ungefähr zehn Minuten.' }] })];
  const text = new TextModels({ client: () => ({ call: async () => ({ choices: [{ message: { content: answers.shift() } }] }) }) });
  const t = new Translator({ settings: { mode: 'talk', mic: true, system: false, mine: 'de', theirs: 'es', service: 'scribe', silenceMs: 1000 }, access: async () => ({}), explain: (e) => e, store: { save() {} }, text });
  t.running = true;
  t.line({ text: said, lang: 'de', voice: '', source: '', tr: '', startMs: 0, endMs: 0, whole: true });
  t.live({ text: 'Y luego', lang: 'es' });
  assert.equal(t.chat.partial.text, said + ' Y luego'); // Seen at once, also while it's being cut.
  await until(() => t.chat.items.length === 2, 'pieces');
  assert.deepEqual(t.chat.items.map((i) => [i.who, i.text, i.tr, i.state]), [
    ['me', 'Wie lange dauert das?', '¿Cuánto dura?', 'done'],
    ['them', 'Unos diez minutos, más o menos.', 'Ungefähr zehn Minuten.', 'done'],
  ]);
});

test('scribeWithoutPiecesKeepsTheLine', async () => {
  const text = { cost: 0, pieces: async () => { throw new Error('down'); }, translate: async () => ({ text: 'Hola a todos', by: '' }) };
  const t = new Translator({ settings: { mode: 'talk', mic: true, system: false, mine: 'de', theirs: 'es', service: 'scribe', silenceMs: 1000 }, access: async () => ({}), explain: (e) => e, store: { save() {} }, text });
  t.running = true;
  t.line({ text: 'Hallo ihr beiden da', lang: 'de', voice: '', source: '', tr: '', startMs: 0, endMs: 0, whole: true });
  await until(() => t.chat.items[0] && t.chat.items[0].tr, 'the whole line, translated');
  assert.equal(t.chat.items[0].text, 'Hallo ihr beiden da');
});

test('wordsNotFinishedStayShownWhileTheConnectionIsAway', async () => {
  const p = await service();
  const { t, store } = make(p);
  try {
    t.start();
    await until(() => p.latest, 'a connection');
    t.audio(LOUD, QUIET);
    p.say('Un lago en el', 'A lake in the', { end: false });
    await until(() => t.chat.partial, 'words');
    p.refuse = [503, 'busy'];
    p.latest.socket.terminate();
    await until(() => t.state === 'reconnecting', 'the break');
    assert.equal(t.chat.partial.text, 'Un lago en el');
    const r = await t.finish(); // Ended without the connection: kept as they are.
    assert.equal(store.load(r.id).turns.at(-1).text, 'Un lago en el');
  } finally {
    await p.close();
  }
});

// ------------------------------------------------ nothing said is lost, or it's marked

test('endingWhileTheConnectionIsAwayWaitsAndThenWritesItDown', async () => {
  const p = await service();
  const { t, store } = make(p);
  try {
    t.start();
    await until(() => t.state === 'listening' && p.latest && p.latest.texts.length, 'connected');
    p.refuse = [503, 'busy'];
    p.latest.socket.terminate();
    await until(() => t.state === 'reconnecting', 'the break');
    sound(t, LOUD, QUIET, 100); // 2 s, said while it is away.
    let over = false;
    const end = t.finish().then((r) => ((over = true), r));
    assert.equal(t.finish() instanceof Promise, true);
    await new Promise((r) => setTimeout(r, 200));
    assert.equal(over, false);
    assert.ok(t.snapshot().unheardMs >= 1500);
    const before = p.all.length;
    p.refuse = null;
    await until(() => p.all.length > before && p.latest.bytes > 60000, 'the sound');
    p.say('One more thing.', 'Una cosa más.', { lang: 'en', end: true });
    const r = await end;
    const kept = store.load(r.id).turns;
    assert.equal(kept.at(-1).kind === 'gap' ? kept.at(-2).text : kept.at(-1).text, 'One more thing.');
    assert.ok(!kept.some((x) => x.kind === 'gap' && x.lostMs));
  } finally {
    await p.close();
  }
});

test('givingUpMarksWhatIsMissing', async () => {
  const p = await service({ refuse: [503, 'busy'] });
  const { t, store } = make(p);
  try {
    t.start();
    await until(() => t.state === 'reconnecting', 'no connection');
    sound(t, LOUD, QUIET, 100);
    const end = t.finish();
    t.speech.giveUp();
    const gap = store.load((await end).id).turns.at(-1);
    assert.equal(gap.kind, 'gap');
    assert.ok(gap.lostMs >= 1500, String(gap.lostMs));
  } finally {
    await p.close();
  }
});

test('pauseKeepsWordsNobodyFinishes', async () => {
  const p = await service();
  const { t } = make(p);
  try {
    t.start();
    await until(() => t.state === 'listening' && p.latest && p.latest.texts.length, 'connected');
    p.say('Quiet words', 'Palabras', { lang: 'en', end: false }); // Too quiet for the voice detection.
    await until(() => t.chat.partial, 'words');
    p.deaf = true; // Asked for the last words, the service doesn't answer.
    await t.pause();
    assert.deepEqual(lines(t).map((i) => i.text), ['Quiet words']);
  } finally {
    await t.finish();
    await p.close();
  }
});

test('pauseAndAtOnceResumeListensAgain', async () => {
  const p = await service();
  const { t } = make(p);
  try {
    t.start();
    await until(() => t.state === 'listening' && p.latest && p.latest.texts.length, 'connected');
    sound(t, LOUD, QUIET, 50);
    const paused = t.pause();
    const again = t.resume();
    await Promise.all([paused, again]);
    await until(() => t.running && t.state === 'listening' && p.all.length === 2, 'listening');
    await until(() => p.latest.texts.length, 'the config');
    const had = p.latest.bytes;
    sound(t, LOUD, QUIET, 50);
    await until(() => p.latest.bytes > had, 'sound arriving');
  } finally {
    await t.finish();
    await p.close();
  }
});

test('aFullDiskOrNoSoundIsSaidAndTheTextGoesOn', async () => {
  const p = await service();
  const { t } = make(p);
  try {
    t.recorder = { add() { throw new Error('ENOSPC'); }, end() { throw new Error('ENOSPC'); } };
    let silent = 0;
    t.onSilent = () => silent++;
    t.start();
    await until(() => t.state === 'listening', 'connected');
    sound(t, LOUD, QUIET, 50);
    assert.match(t.problems[0].text, /can't be kept/);
    await until(() => p.latest.bytes > 10000, 'the sound still goes out');
    for (let i = 0; i < 20; i++) t.tick();
    assert.equal(silent, 1);
  } finally {
    await t.finish();
    await p.close();
  }
});

test('aScribeLineLeavesTheWordsBegunSince', () => {
  const { LiveSpeech } = require('../src/core/translate/live-speech');
  const s = new LiveSpeech({ service: 'scribe', access: null, on: {} });
  s.socket = null;
  const say = (n, voice) => { for (let i = 0; i < n; i++) s.audio(QUIET, voice); };
  s.state = 'x';
  say(100, true);
  say(40, false);
  say(20, true); // Already the next sentence.
  s.done(s.covered());
  assert.equal(s.unheard(), 400);
});

test('aModelsAnswerIsNeverQuotedInAnError', async () => {
  const { TextModels } = require('../src/core/translate/text');
  const text = new TextModels({ client: () => ({ call: async () => ({ choices: [{ message: { content: 'Mi hermana vive en' } }] }) }) });
  await assert.rejects(text.pieces('Mi hermana vive en Madrid', 'de', 'es'), (e) => !/hermana/.test(e.message));
  await assert.rejects(text.note('teacher', 'x', 'de', 'es'), (e) => !/hermana/.test(e.message));
});

test('aSignInAtAnotherServerTakesNothingElseThere', async () => {
  const mem = () => { const m = new Map(); return { get: (k, d = '') => (m.has(k) ? m.get(k) : d), set: (k, v) => m.set(k, v), remove: (k) => m.delete(k) }; };
  const prefs = mem(), vault = mem();
  let answer;
  const asked = [];
  const cloud = new Cloud({ prefs, vault, host: 'mine.example', fetch: (url, o) => (asked.push([String(url), o.headers.Authorization]), new Promise((r) => (answer = r))) });
  vault.set('cloudToken', 'secret');
  prefs.set('accessMode', 'cloud');
  const a = cloud.login({ name: 'x', password: 'y', host: 'other.example' }).catch((e) => e);
  await until(() => answer, 'asked');
  assert.match(cloud.access().base, /mine\.example/);
  assert.deepEqual(asked, [['https://other.example/v1/login', undefined]]);
  answer(new Response('{"error":{"code":"login_wrong"}}', { status: 403 }));
  await a;
  assert.equal(cloud.host(), 'mine.example');
});

// ------------------------------------------------ slow answers, and lines without times

/** A LiveSpeech over a made-up connection: on.message(...) is what the service says, sent what it got. */
function spoken(kind, more = {}) {
  const { LiveSpeech } = require('../src/core/translate/live-speech');
  const got = { lines: [], gaps: [], live: null, sent: [], events: null, opened: 0, away: false, states: [] };
  const s = new LiveSpeech({
    service: kind,
    access: async () => ({ url: 'ws://x' }),
    config: kind === 'soniox' ? {} : null,
    explain: (e) => ({ message: e.message, fatal: /credit/.test(e.message) }),
    retryMs: [20],
    pauseMs: 1000,
    openSocket: null,
    open: async (_u, _h, events) => {
      if (got.away) throw new Error('offline');
      got.events = events;
      got.opened++;
      return { send: (d) => got.sent.push(d), open: () => !got.shut, close() {}, ping() {}, lastFrameAt: () => Date.now() };
    },
    on: { live: (p) => (got.live = p), line: (l) => got.lines.push(l), more() {}, nothing: () => (got.live = null), gap: (g) => got.gaps.push(g), state: (x, d) => got.states.push([x, d]) },
    ...more,
  });
  got.hears = (m) => got.events.message(JSON.stringify(m));
  got.sound = (ms, voice) => { for (let i = 0; i < ms / 20; i++) s.audio(voice ? LOUD : QUIET, voice); };
  return { s, got };
}
const scribeLine = (text) => ({ message_type: 'committed_transcript_with_timestamps', text });

test('aSlowServiceAtPauseLosesOnlyWhatIsMarkedAndResumeHearsTheRest', async () => {
  const { s, got } = spoken('soniox');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.sound(8000, true);
  got.hears({ tokens: [{ text: 'Hola', is_final: false, start_ms: 0, end_ms: 500 }, { text: ' uno', is_final: false, start_ms: 500, end_ms: 1000 }] });
  await s.pause(50);
  assert.deepEqual(got.lines.map((l) => l.text), ['Hola uno']);
  assert.ok(s.unheard() >= 6900 && s.unheard() <= 7100, String(s.unheard()));
  s.resume();
  await until(() => got.opened === 2 && s.state === 'listening', 'again');
  s.giveUp();
  await s.close(50);
  assert.ok(got.gaps.at(-1).lostMs >= 6900);
});

test('endWithoutThemAlsoEndsTheWaitForAnAnswer', async () => {
  const { s, got } = spoken('soniox');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.sound(3000, true);
  const from = Date.now();
  const end = s.close(5000);
  s.giveUp();
  await end;
  assert.ok(Date.now() - from < 1000);
  assert.ok(got.gaps.at(-1).lostMs >= 2900);
});

test('scribeSentencesSentAgainAreAllWaitedFor', async () => {
  // Also with a click in the pauses, which our voice detection takes for a voice.
  for (const click of [0, 120, 300]) {
    const { s, got } = spoken('scribe');
    s.start();
    await until(() => s.state === 'listening', 'connected');
    got.away = true;
    got.events.ended(1006, '');
    for (let i = 0; i < 4; i++) { got.sound(1500, true); got.sound(500, false); got.sound(click, true); got.sound(600, false); }
    got.away = false;
    await until(() => s.state === 'listening', 'back');
    let over = false;
    const end = s.close(3000).then(() => (over = true));
    for (const text of ['one', 'two', 'three', 'four']) {
      got.hears(scribeLine(text));
      await new Promise((r) => setTimeout(r, 60));
      assert.equal(over, false, 'after ' + text);
    }
    got.hears(scribeLine(''));
    await end;
    assert.deepEqual(got.lines.map((l) => l.text), ['one', 'two', 'three', 'four']);
    assert.ok(!got.gaps.some((g) => g.lostMs));
    assert.equal(got.opened, 2);
  }
});

test('aBreakWhileSentencesAreSentAgainKeepsTheOnesNotWrittenYet', async () => {
  const { s, got } = spoken('scribe');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.events.ended(1006, '');
  for (let i = 0; i < 3; i++) { got.sound(1500, true); got.sound(1200, false); }
  await until(() => s.state === 'listening', 'back');
  got.hears(scribeLine('one'));
  assert.equal(s.unheard(), 3000);
  s.giveUp();
  await s.close(10);
  assert.ok(got.gaps.at(-1).lostMs >= 2900);
});

test('anOrdinaryScribeEndWritesNothingTwice', async () => {
  // Pauses and clicks where we'd count more lines than Scribe makes.
  for (const said of [[[1000, 1], [400, 0], [1000, 1]], [[120, 1], [1200, 0], [1500, 1]], [[1500, 1], [900, 0], [1500, 1]]]) {
    const { s, got } = spoken('scribe');
    s.start();
    await until(() => s.state === 'listening', 'connected');
    for (const [ms, voice] of said) got.sound(ms, !!voice);
    const end = s.close(3000);
    got.hears(scribeLine('all of it'));
    got.hears(scribeLine(''));
    await end;
    assert.equal(got.opened, 1);
    assert.deepEqual(got.lines.map((l) => l.text), ['all of it']);
    assert.equal(got.gaps.length, 0);
  }
});

test('anOlderEmptyAnswerIsNotTheEnd', async () => {
  const { s, got } = spoken('scribe');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.sound(1000, true);
  got.sound(1200, false);
  s.finish(); // The conversation's own request, just before the end.
  got.sound(1000, true);
  let over = false;
  const end = s.close(3000).then(() => (over = true));
  got.hears(scribeLine('one'));
  got.hears(scribeLine('')); // For that older request.
  await new Promise((r) => setTimeout(r, 400));
  assert.equal(over, false);
  got.hears(scribeLine('two'));
  got.hears(scribeLine(''));
  await end;
  assert.deepEqual(got.lines.map((l) => l.text), ['one', 'two']);
  assert.equal(got.gaps.length, 0);
});

test('aRefusedRequestToFinishIsNoAnswer', async () => {
  const { s, got } = spoken('scribe');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.sound(2000, true);
  const end = s.close(3000);
  got.hears({ message_type: 'commit_throttled', error: 'too soon' });
  await until(() => got.opened === 2, 'sent again');
  await until(() => s.hungUp, 'asked again');
  got.hears(scribeLine('all of it'));
  got.hears(scribeLine(''));
  await end;
  assert.deepEqual(got.lines.map((l) => l.text), ['all of it']);
  assert.equal(got.gaps.filter((g) => g.lostMs).length, 0);
});

test('theEndGoesOnTryingWhenTheConnectionBreaksAgain', async () => {
  const { s, got } = spoken('soniox');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.sound(2000, true);
  const end = s.close(3000);
  for (let n = 1; n <= 3; n++) {
    await until(() => got.opened === n && s.hungUp, 'connection ' + n);
    got.events.ended(1006, '');
  }
  await until(() => got.opened === 4 && s.hungUp, 'once more');
  got.hears({ tokens: [{ text: 'Here.', is_final: true, start_ms: 0, end_ms: 1900 }, { text: '<fin>', is_final: true }] });
  await end;
  assert.deepEqual(got.lines.map((l) => l.text), ['Here.']);
  assert.equal(got.gaps.filter((g) => g.lostMs).length, 0);
});

test('aRefusalThatComesAsTheConnectionOpensIsOne', async () => {
  const { s, got } = spoken('soniox', {
    open: async (_u, _h, events) => {
      got.opened++;
      events.message(JSON.stringify({ dd: 'error', code: 'no_credit', message: 'no credit' }));
      return { send() {}, open: () => false, close() {}, ping() {}, lastFrameAt: () => Date.now() };
    },
  });
  s.start();
  await until(() => s.state === 'refused', 'refused');
  await new Promise((r) => setTimeout(r, 80));
  assert.equal(got.opened, 1);
});

test('wordsBehindALineBeingCutAreKeptAtTheEnd', async () => {
  let cut;
  const p = await service();
  const { t, store } = make(p, { service: 'scribe', system: false }, { text: { cost: 0, translate: async () => ({ text: 'x', by: '' }), pieces: () => new Promise((r) => (cut = r)) } });
  try {
    t.start();
    await until(() => t.state === 'listening' && p.latest, 'connected');
    p.latest.socket.send(JSON.stringify(scribeLine('primera frase dicha')));
    await until(() => cut, 'the cutting');
    p.latest.socket.send(JSON.stringify({ message_type: 'partial_transcript', text: 'segunda frase ahora' }));
    await until(() => t.chat.partial && /segunda/.test(t.chat.partial.text), 'the next words');
    cut({ pieces: [{ text: 'primera frase dicha', lang: 'es', tr: 'first' }], by: '' });
    await until(() => lines(t).length === 1, 'placed');
    assert.equal(t.chat.partial.text, 'segunda frase ahora');
    const r = await t.finish();
    assert.deepEqual(store.load(r.id).turns.filter((x) => x.who).map((x) => x.text), ['primera frase dicha', 'segunda frase ahora']);
  } finally {
    await p.close();
  }
});

test('aNewTokenAndTheOldServerAreNeverThereTogether', async () => {
  const mem = () => { const m = new Map(); return { get: (k, d = '') => (m.has(k) ? m.get(k) : d), set: (k, v) => m.set(k, v), remove: (k) => m.delete(k) }; };
  const prefs = mem(), vault = mem();
  const seen = [];
  const cloud = new Cloud({ prefs, vault, host: 'mine.example', fetch: async () => new Response('{"token":"new"}', { status: 200 }) });
  vault.flush = async () => { seen.push([cloud.host(), vault.get('cloudToken')]); };
  vault.set('cloudToken', 'old');
  prefs.set('accessMode', 'cloud');
  await cloud.login({ name: 'x', password: 'y', host: 'other.example' });
  assert.deepEqual(seen, [['mine.example', ''], ['other.example', 'new']]);
});

test('aScribeLineOfTwoPeopleGetsEachPartsOwnLanguage', async () => {
  const p = await service();
  const asked = [];
  const text = { cost: 0, translate: async () => ({ text: 'x', by: '' }), pieces: async (x) => (asked.push(x), { pieces: [{ text: x, lang: /walked/.test(x) ? 'en' : 'es', tr: 'T:' + x }], by: '' }) };
  const { t } = make(p, { service: 'scribe' }, { text });
  try {
    t.start();
    await until(() => t.state === 'listening' && p.latest, 'connected');
    // Asked to finish before: the quiet sent with that is in Scribe's times, not in ours.
    sound(t, QUIET, QUIET, 50);
    t.speech.finish();
    sound(t, LOUD, QUIET, 60);
    sound(t, QUIET, LOUD, 60);
    const at = 1.5;
    const w = (x, from) => x.split(' ').map((word, i) => ({ text: word, start: at + from + i * 0.28, end: at + from + i * 0.28 + 0.26 }));
    p.latest.socket.send(JSON.stringify({ message_type: 'committed_transcript_with_timestamps', language_code: 'spa', text: 'we walked all day qué bonito fue eso', words: [...w('we walked all day', 0.02), ...w('qué bonito fue eso', 1.22)] }));
    await until(() => lines(t).length === 2, 'both');
    assert.deepEqual(lines(t).map((l) => [l.who, l.lang, l.text]), [['me', 'en', 'we walked all day'], ['them', 'es', 'qué bonito fue eso']]);
    assert.ok(t.speech.unheard() < 200, String(t.speech.unheard()));
  } finally {
    t.speech.giveUp();
    await t.finish();
    await p.close();
  }
});

test('withoutWordTimesAWrittenSentenceIsntKeptBecauseOfAnOlderPause', async () => {
  const { s, got } = spoken('scribe');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.sound(1500, true);
  got.sound(1100, false);
  got.sound(1500, true); // Begun when the first line comes.
  got.hears(scribeLine('one'));
  assert.equal(s.unheard(), 1500);
  got.sound(600, false);
  got.hears(scribeLine('two'));
  assert.equal(s.unheard(), 0);
  s.giveUp();
  await s.close(10);
});

test('noAnswerAtTheEndIsMarkedAndSoundWithoutAVoiceIsAskedForToo', async () => {
  const { s, got } = spoken('scribe');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.sound(2000, true);
  got.hears({ message_type: 'partial_transcript', text: 'segunda frase' });
  const end = s.close(50);
  await until(() => got.opened === 2 && s.hungUp, 'sent again');
  got.hears({ message_type: 'partial_transcript', text: 'segunda frase' });
  await end;
  assert.ok(got.gaps.at(-1).lostMs >= 1900, 'how far the words go is not known');

  // Loud noise: what is said counts as no voice for us, but the service writes it down.
  const b = spoken('soniox');
  b.s.start();
  await until(() => b.s.state === 'listening', 'connected');
  b.got.sound(3000, false);
  const over = b.s.close(3000);
  await until(() => b.s.hungUp, 'asked');
  b.got.hears({ tokens: [{ text: 'Still here.', is_final: true, start_ms: 0, end_ms: 900 }, { text: '<fin>', is_final: true }] });
  await over;
  assert.deepEqual(b.got.lines.map((l) => l.text), ['Still here.']);
});

test('aRequestLeavesScribeEnoughSoundAlsoWhenItEndsTheLineItself', async () => {
  for (const quiet of [0, 300, 500, 700, 860, 980, 1100, 2000]) {
    const { s, got } = spoken('scribe');
    s.start();
    await until(() => s.state === 'listening', 'connected');
    got.sound(1000, true);
    got.sound(quiet, false);
    const n = got.sent.length;
    s.finish();
    const ask = got.sent.slice(n).map((d) => JSON.parse(d)).find((m) => m.commit);
    const after = quiet + Buffer.from(ask.audio_base_64, 'base64').length / 32 - 1000; // Scribe's own end of the line, at 1 s.
    assert.ok(after <= 0 || quiet >= 1000 || after >= 400, quiet + ': ' + after);
    s.giveUp();
    await s.close(10);
  }
});

test('theEndWaitsWhileTheServiceStillCatchesUp', async () => {
  const { s, got } = spoken('soniox');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.sound(4000, true);
  const end = s.close(150);
  for (let n = 1; n <= 5; n++) {
    await new Promise((r) => setTimeout(r, 80));
    got.hears({ tokens: [], total_audio_proc_ms: n * 700 });
  }
  got.hears({ tokens: [{ text: 'All.', is_final: true, start_ms: 0, end_ms: 3900 }, { text: '<fin>', is_final: true }] });
  await end;
  assert.equal(got.opened, 1);
  assert.deepEqual([got.lines.length, got.gaps.length], [1, 0]);
});

test('loudNoiseWhileTheConnectionIsAwayIsNotForgottenAtTheEnd', async () => {
  for (const [level, waits] of [[LOUD, true], [QUIET, false]]) {
    const { s, got } = spoken('soniox');
    s.start();
    await until(() => s.state === 'listening', 'connected');
    got.away = true;
    got.events.ended(1006, '');
    for (let i = 0; i < 200; i++) s.audio(level, false); // Our voice detection hears none.
    let over = false;
    const end = s.close(100).then(() => (over = true));
    await new Promise((r) => setTimeout(r, 150));
    assert.equal(over, !waits); // A quiet room isn't waited for.
    s.giveUp();
    await end;
    assert.equal(got.gaps.some((g) => g.lostMs >= 3900), waits);
  }
});

test('aLongPauseInSoundSentAgainIsNoMissingAnswer', async () => {
  const { s, got } = spoken('scribe');
  s.start();
  await until(() => s.state === 'listening', 'connected');
  got.events.ended(1006, '');
  got.sound(1000, true);
  got.sound(1500, false);
  got.sound(1000, true);
  await until(() => s.state === 'listening', 'back');
  const end = s.close(100);
  await new Promise((r) => setTimeout(r, 900));
  got.hears(scribeLine('one'));
  got.hears(scribeLine('two'));
  got.hears(scribeLine(''));
  await end;
  assert.deepEqual(got.lines.map((l) => l.text), ['one', 'two']);
  assert.equal(got.gaps.filter((g) => g.lostMs).length, 0);
  assert.equal(got.opened, 2);
});

// ------------------------------------------------ the teacher

function lesson(answers, settings = {}) {
  const asked = [];
  const text = {
    cost: 0,
    translate: async () => ({ text: 'x', by: '' }),
    decide: async (role, conversation) => (asked.push(conversation), true),
    note: async (role, all, fresh) => {
      const a = answers.shift();
      if (a instanceof Error) throw a;
      return a || null;
    },
  };
  const { t, said } = make({ url: 'ws://127.0.0.1:9/' }, { role: 'teacher', ...settings }, { text, access: () => new Promise(() => {}) });
  t.start();
  const line = (text1, lang, source) => (t.chat.line({ text: text1, lang, source, tr: 'x', trLang: '' }, Date.now()), t.chat.endTurn('silence'));
  const notes = () => t.chat.items.filter((i) => i.kind === 'note');
  const end = () => (t.speech.giveUp(), clearInterval(t.timer));
  return { t, said, asked, line, notes, end };
}
const FIX = { said: 'todo la sopa', better: 'toda la sopa', betterLang: 'es', mine: 'soup is feminine', theirs: 'sopa es femenino', for: 'both' };

test('theTeacherSaysAThingOnceAndKnowsWhoSaidWhat', async () => {
  const { t, asked, line, notes, end } = lesson([FIX, { ...FIX, better: 'Toda la sopa.' }]);
  line('Y mi hermano ha comido todo la sopa.', 'es', 'me');
  line('Muy bien.', 'es', 'them'); // While the first question is being answered.
  await until(() => asked.length === 2 && !t.assisting, 'both questions');
  assert.match(asked[0], /EARLIER:\n\n\nNEW:\n\[Person A, in Spanish\] Y mi hermano/);
  assert.match(asked[1], /\[Person A, in Spanish\] Y mi hermano.*\n\[Assistant\] todo la sopa → toda la sopa soup is feminine\n\nNEW:\n\[Person B, in Spanish\] Muy bien\.$/s);
  assert.equal(notes().length, 1);
  assert.equal(notes()[0].theirs, ''); // On a call nobody else sees it.
  assert.equal(t.turns().find((x) => x.kind === 'note').text, 'todo la sopa → toda la sopa');
  end();
});

test('oneMissOfTheTeacherIsTriedAgainInSilenceAndAnyAnswerTakesTheNoticeBack', async () => {
  const { t, line, notes, end } = lesson([new Error('HTTP 502'), FIX, new Error('HTTP 502'), new Error('HTTP 502'), null]);
  const said = () => t.problems.some((p) => p.id === 'notes');
  line('ha comido todo la sopa', 'es', 'me');
  await until(() => notes().length === 1, 'the second try');
  assert.equal(said(), false);
  line('Otra frase mía aquí.', 'es', 'me');
  await until(said, 'two misses');
  line('Y otra más por fin.', 'es', 'me');
  await until(() => !said(), 'taken back, with nothing to add');
  end();
});

test('onlyTheBetterWordsAreReadAloud', async () => {
  const { t, said, line, notes, end } = lesson([FIX], { read: true, system: false });
  line('ha comido todo la sopa', '', 'me');
  await until(() => notes().length === 1, 'the note');
  await until(() => said.some((s) => s.text === 'toda la sopa') || (said.at(-1) && (said.at(-1).on.ended(true), false)), 'read');
  assert.equal(notes()[0].theirs, 'sopa es femenino');
  end();
});
