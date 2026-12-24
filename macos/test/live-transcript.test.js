'use strict';
// The live transcript: the connection to AssemblyAI, turns with speaker labels, pause and resume,
// a dropped connection, the saved transcripts and their Markdown.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { WebSocketServer } = require('ws');
const { waitFor } = require('../src/core/util');
const T = require('../src/core/live-transcript');

/** A fake AssemblyAI: counts connections, keeps what each got, and sends what the test says. */
async function provider({ refuse = false } = {}) {
  const p = { connections: [], latest: null };
  p.wss = new WebSocketServer({
    port: 0,
    host: '127.0.0.1',
    perMessageDeflate: false,
    verifyClient: (info, done) => (refuse ? done(false, 401, 'Unauthorized') : done(true)),
  });
  p.wss.on('connection', (c, req) => {
    const conn = { socket: c, query: req.url, audio: 0, texts: [] };
    p.connections.push(conn);
    p.latest = conn;
    c.on('message', (data, isBinary) => (isBinary ? (conn.audio += data.length) : conn.texts.push(data.toString())));
    c.on('error', () => {});
  });
  await new Promise((r) => p.wss.on('listening', r));
  p.url = `ws://127.0.0.1:${p.wss.address().port}/v3/ws`;
  p.turn = (order, end, transcript, speaker = 'A') =>
    p.latest.socket.send(JSON.stringify({ type: 'Turn', turn_order: order, end_of_turn: end, turn_is_formatted: end, transcript, speaker_label: speaker }));
  p.close = () => {
    for (const c of p.wss.clients) c.terminate();
    return new Promise((r) => p.wss.close(() => r()));
  };
  return p;
}

function store() {
  return new T.TranscriptStore(fs.mkdtempSync(path.join(os.tmpdir(), 'dd-transcripts-')));
}

/** 100 ms of audio: five 20 ms frames. */
function speak(live, chunks = 1) {
  for (let i = 0; i < 5 * chunks; i++) live.audio(Buffer.alloc(640));
}

const until = (c, what) => waitFor(c, 3000, what);

test('turnsWithSpeakerLabelsAreWrittenDownLiveAndSaved', async () => {
  const p = await provider();
  const s = store();
  let live;
  try {
    live = new T.LiveTranscript({ key: 'k', store: s, url: p.url });
    live.start();
    await until(() => live.connection === 'open', 'open');
    assert.match(p.latest.query, /speech_model=assemblyai-stt-3-7-realtime&speaker_labels=true/);
    speak(live, 3);
    await until(() => p.latest.audio === 3 * 3200, 'the audio');
    p.turn(0, false, 'Shall we');
    await until(() => live.snapshot().partial && live.snapshot().partial.text === 'Shall we', 'the partial');
    p.turn(0, true, 'Shall we start?');
    p.turn(1, true, 'Yes, go ahead.', 'B');
    await until(() => live.snapshot().turns.length === 2, 'two turns');
    assert.equal(live.snapshot().partial, null);
    assert.deepEqual(live.snapshot().turns.map((t) => [t.speaker, t.text]), [['A', 'Shall we start?'], ['B', 'Yes, go ahead.']]);
    const saved = s.load(live.snapshot().id);
    assert.equal(saved.turns.length, 2);
    live.finish();
  } finally {
    live.finish();
    await p.close();
  }
});

test('pauseAsksForTheLastWordsAndClosesStartGoesOnInTheSameTranscript', async () => {
  const p = await provider();
  const s = store();
  let live;
  try {
    live = new T.LiveTranscript({ key: 'k', store: s, url: p.url });
    live.start();
    await until(() => live.connection === 'open', 'open');
    const id = live.snapshot().id;
    p.turn(0, false, 'The budget is');
    await until(() => live.snapshot().partial, 'the partial');
    live.pause();
    await until(() => p.latest.texts.includes('{"type":"Terminate"}'), 'Terminate');
    p.turn(0, true, 'The budget is fine.');
    await until(() => live.snapshot().turns.length === 1, 'the last words after Terminate');
    speak(live, 2);
    assert.equal(p.latest.audio, 0, 'nothing goes out while paused');
    live.start();
    await until(() => p.connections.length === 2 && live.connection === 'open', 'a new connection');
    assert.equal(live.snapshot().id, id, 'the same transcript');
    p.turn(0, true, 'Next point.');
    await until(() => live.snapshot().turns.length === 2, 'turn 0 of the new session counts');
    live.finish();
    assert.equal(live.snapshot().state, 'idle');
    assert.equal(s.list().length, 1);
  } finally {
    live.finish();
    await p.close();
  }
});

test('aDroppedConnectionOpensAgainAndKeepsTheWordsOfTheTurnItEndedIn', async () => {
  const p = await provider();
  const s = store();
  let live;
  try {
    live = new T.LiveTranscript({ key: 'k', store: s, url: p.url, retryMs: 50 });
    live.start();
    await until(() => live.connection === 'open', 'open');
    p.turn(0, false, 'Half a sentence');
    await until(() => live.snapshot().partial, 'the partial');
    p.latest.socket.terminate();
    await until(() => p.connections.length === 2 && live.connection === 'open', 'open again');
    assert.equal(live.snapshot().state, 'recording');
    assert.deepEqual(live.snapshot().turns.map((t) => t.text), ['Half a sentence']);
    live.finish();
  } finally {
    live.finish();
    await p.close();
  }
});

test('aRefusedKeyPausesAndSaysWhy', async () => {
  const p = await provider({ refuse: true });
  const s = store();
  let live;
  try {
    live = new T.LiveTranscript({ key: 'bad', store: s, url: p.url });
    live.start();
    await until(() => live.snapshot().state === 'paused', 'paused');
    assert.match(live.snapshot().error, /AssemblyAI refused the connection \(HTTP 401/);
  } finally {
    live.finish();
    await p.close();
  }
});

test('theListIsNewestFirstAndMarkdownGroupsASpeakersTurns', () => {
  const s = store();
  const at = new Date(2026, 11, 3, 14, 5).getTime();
  s.save({ id: '20261203-140500', startedAt: at, endedAt: at + 600_000, recordedMs: 600_000, turns: [
    { speaker: 'A', text: 'Hello.', at },
    { speaker: 'A', text: 'Can you hear me?', at: at + 2000 },
    { speaker: 'B', text: 'Yes.', at: at + 60_000 },
  ] });
  s.save({ id: '20261202-090000', startedAt: at - 86_400_000, endedAt: at - 86_000_000, recordedMs: 1000, turns: [] });
  const list = s.list();
  assert.deepEqual(list.map((x) => x.id), ['20261203-140500', '20261202-090000']);
  assert.equal(list[0].words, 6);
  assert.equal(list[0].preview, 'Hello. Can you hear me? Yes.');
  assert.equal(
    T.toMarkdown(s.load('20261203-140500')),
    '# Transcript, 3 December 2026, 14:05–14:15\n\n**Speaker A** (14:05)\n\nHello.\n\nCan you hear me?\n\n**Speaker B** (14:06)\n\nYes.\n',
  );
  assert.throws(() => s.load('../prefs'), /Not a transcript/);
});
