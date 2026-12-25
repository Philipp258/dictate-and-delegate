'use strict';
// Own keys or the cloud: what a refusal says, what costs read like, the live transcript through
// Soniox, and which updates the beta takes.
const test = require('node:test');
const assert = require('node:assert/strict');
const access = require('../src/core/translate/access');
const { money, useCredits } = require('../src/core/money');
const { SpokenTranscript } = require('../src/core/translate/written');
const updates = require('../src/core/updates');

const { waitFor } = require('../src/core/util');

test('refusalsInPlainWords', () => {
  const own = (message, more) => access.explain(Object.assign(new Error(message), more), { service: 'soniox', viaCloud: false });
  assert.match(own('HTTP 401').message, /Soniox doesn't accept your key/);
  assert.equal(own('HTTP 401').fatal, true);
  assert.match(own('x', { status: 402 }).message, /credit is used up/);
  assert.equal(own('HTTP 503').fatal, false);
  assert.match(own('closed').message, /connection to Soniox was lost/);
  const cloud = (code) => access.explain({ code, message: code, status: 0 }, { service: 'soniox', viaCloud: true });
  assert.match(cloud('no_credit').message, /credits are used up/);
  assert.equal(cloud('no_credit').fatal, true);
  assert.equal(cloud('busy').fatal, false);
  assert.equal(cloud('blocked').fatal, true);
  // Whatever the cloud says, it never reads like a code.
  for (const c of ['signed_out', 'no_credit', 'cloud_limit', 'too_many_live', 'provider_down', 'blocked', 'busy']) assert.doesNotMatch(cloud(c).message, /_/, c);
});

test('dollarsWithOwnKeysCreditsInTheCloud', () => {
  assert.equal(money(0.0017, 4), '$0.0017');
  useCredits(() => true);
  try {
    assert.equal(money(0.0017, 4), '1.7 credits');
    assert.equal(money(0.001, 4), '1 credit');
    assert.equal(money(0.00002, 4), 'under 0.1 credits');
    assert.equal(money(3.25, 2), '3,250 credits');
  } finally {
    useCredits(() => false);
  }
});

test('theLiveTranscriptThroughSoniox', async () => {
  let on = null;
  const sent = [];
  const saved = [];
  const t = new SpokenTranscript({
    store: { save: (x) => saved.push(JSON.parse(JSON.stringify(x))) },
    access: async () => ({ url: 'ws://x', headers: {} }),
    explain: (e) => ({ message: e.message, fatal: false }),
    openSocket: async (_url, _headers, events) => {
      on = events;
      return { send: (d) => sent.push(d), open: () => true, close() {}, ping() {}, lastFrameAt: () => Date.now() };
    },
  });
  t.start();
  while (!sent.length) await new Promise(setImmediate);
  assert.equal(JSON.parse(sent[0]).translation, undefined); // Only written down.
  const loud = Buffer.alloc(640, Buffer.from([0, 32]));
  for (let i = 0; i < 50; i++) t.audio(loud);
  assert.ok(sent.length > 5);
  on.message(JSON.stringify({ tokens: [{ text: 'Good', is_final: true, start_ms: 0, end_ms: 300, speaker: '1', language: 'en' }, { text: ' morning.', is_final: true, start_ms: 300, end_ms: 800, speaker: '1', language: 'en' }, { text: '<end>', is_final: true }] }));
  assert.deepEqual(saved.at(-1).turns.map((x) => [x.speaker, x.text]), [['A', 'Good morning.']]);
  const over = t.finish();
  on.message(JSON.stringify({ tokens: [{ text: '<fin>', is_final: true }] }));
  await over;
});

test('theBetaLooksOnlyAtItsOwnList', async () => {
  const asked = [];
  const list = { mac: { version: '9.0.0', arm64: { url: 'https://cloud.example/beta/a.zip', sha256: 'a'.repeat(64) }, x64: { url: 'https://cloud.example/beta/x.zip', sha256: 'b'.repeat(64) } } };
  const look = (current) => updates.fetchFeed(async (u) => (asked.push(String(u)), new Response(JSON.stringify(list))), { url: 'https://cloud.example/beta/latest.json', arch: 'arm64', current });
  const { found } = await look('0.1.0');
  assert.deepEqual(asked, ['https://cloud.example/beta/latest.json']);
  assert.deepEqual([found.version, found.zip.url, found.zip.digest], ['9.0.0', 'https://cloud.example/beta/a.zip', 'sha256:' + 'a'.repeat(64)]);
  assert.equal((await look('9.0.0')).found, null);
  list.mac.arm64.url = 'https://elsewhere.example/a.zip'; // Only from the same server.
  assert.equal((await look('0.1.0')).error, 'unexpected answer');
});

test('aLiveTranscriptPausedOfflineKeepsTheLastWords', async () => {
  let on = null,
    away = false;
  const sent = [];
  const t = new SpokenTranscript({
    store: { save() {} },
    access: async () => ({ url: 'ws://x', headers: {} }),
    explain: (e) => ({ message: 'The connection was lost.', fatal: false, said: e.message }),
    openSocket: async (_url, _headers, events) => {
      if (away) throw new Error('offline');
      on = events;
      return { send: (d) => sent.push(d), open: () => true, close() {}, ping() {}, lastFrameAt: () => Date.now() };
    },
  });
  const loud = Buffer.alloc(640, Buffer.from([0, 32]));
  const until = async (c) => { for (let i = 0; i < 300 && !c(); i++) await new Promise((r) => setTimeout(r, 20)); assert.ok(c()); };
  t.start();
  await until(() => sent.length);
  on.message(JSON.stringify({ tokens: [{ text: 'Good mor', is_final: false, start_ms: 0, end_ms: 300, speaker: '1' }] }));
  away = true;
  on.ended(1006, '');
  for (let i = 0; i < 100; i++) t.audio(loud);
  const { transcript } = t;
  t.pause();
  await until(() => /kept/.test(t.error));
  assert.equal(t.closing(), true);
  t.giveUp(); // The app quits.
  await until(() => !t.closing());
  assert.match(transcript.turns.map((x) => x.text).join(' | '), /speech are missing here.*Good mor|Good mor.*speech are missing here/);
});

test('whyALiveTranscriptStoppedStaysAfterItsLastWords', async () => {
  let on = null;
  const t = new SpokenTranscript({
    store: { save() {} },
    access: async () => ({ url: 'ws://x', headers: {} }),
    explain: (e) => ({ message: e.message, fatal: false }),
    openSocket: async (_url, _headers, events) => ((on = events), { send: (d) => /finalize/.test(d) && setTimeout(() => events.message(JSON.stringify({ tokens: [{ text: 'Last words.', is_final: true, start_ms: 0, end_ms: 400 }, { text: '<fin>', is_final: true }] })), 20), open: () => true, close() {}, ping() {}, lastFrameAt: () => Date.now() }),
  });
  t.start();
  await waitFor(() => on && t.connection === 'open', 3000, 'connected');
  for (let i = 0; i < 40; i++) t.audio(Buffer.alloc(640, Buffer.from([0, 32])));
  t.pause();
  t.error = 'The microphone stopped.';
  await waitFor(() => !t.closing(), 3000, 'the last words');
  assert.equal(t.transcript.turns.at(-1).text, 'Last words.');
  assert.equal(t.error, 'The microphone stopped.');
});
