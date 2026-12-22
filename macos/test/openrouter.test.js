'use strict';
// The request bodies the app sends to OpenRouter (OpenRouterTest.java).
const test = require('node:test');
const assert = require('node:assert/strict');
const OpenRouter = require('../src/core/openrouter');
const TextModel = require('../src/core/text-model');

test('wordsReachEachHostInItsOwnFormat', () => {
  const words = ['Kubernetes', ' ', 'Ljubljana'];
  const mai = OpenRouter.transcriptionBody('microsoft/mai-transcribe-2', 'UklGRg==', words);
  assert.equal(mai.response_format, 'json');
  assert.equal(mai.input_audio.format, 'wav');
  assert.equal(mai.input_audio.data, 'UklGRg==');
  assert.equal(JSON.stringify(mai.provider.options.azure.phraseList.phrases), '["Kubernetes","Ljubljana"]');

  const openai = OpenRouter.providerOptions('openai/gpt-transcribe', words).options.openai;
  assert.equal(openai.prompt, 'Kubernetes, Ljubljana');
  assert.equal(openai.keywords.length, 2);
  assert.ok(!('keywords' in OpenRouter.providerOptions('openai/whisper-1', words).options.openai));
  assert.equal(OpenRouter.providerOptions('assemblyai/universal-3-5-pro', words).options.assemblyai.keyterms_prompt.length, 2);
});

test('noWordsOrAModelWithoutHintsSendNoProviderOptions', () => {
  assert.equal(OpenRouter.providerOptions('microsoft/mai-transcribe-2', []), null);
  assert.equal(OpenRouter.providerOptions('deepgram/nova-3', ['Drift']), null);
  assert.ok(!('provider' in OpenRouter.transcriptionBody('microsoft/mai-transcribe-2', 'x', [])));
  const many = [];
  for (let i = 0; i < 150; i++) many.push('w' + i);
  assert.equal(
    OpenRouter.providerOptions('assemblyai/universal-3-5-pro', many).options.assemblyai.keyterms_prompt.length,
    OpenRouter.MAX_WORDS,
  );
});

test('chatBodiesReportTheirCostAndReadPdfsAsText', () => {
  const plain = [{ role: 'user', content: 'hi' }];
  const check = OpenRouter.chatBody('fast/model', plain, 200, true);
  assert.equal(check.usage.include, true);
  assert.equal(check.max_tokens, 200);
  assert.equal(check.reasoning.enabled, false);
  assert.ok(!('plugins' in check));

  const parts = [
    { type: 'text', text: 'reply to this' },
    { type: 'file', file: { filename: 'offer.pdf' } },
  ];
  const text = OpenRouter.chatBody(TextModel.MODEL, [{ role: 'user', content: parts }], 4096, false);
  assert.ok(!('reasoning' in text));
  const plugin = text.plugins[0];
  assert.equal(plugin.id, 'file-parser');
  assert.equal(plugin.pdf.engine, 'pdf-text');
});

test('aMissingCostIsUnknownNotFree', () => {
  assert.equal(OpenRouter.cost({ usage: { cost: 0.00042 } }), 0.00042);
  assert.equal(OpenRouter.cost({ usage: {} }), null);
  assert.equal(OpenRouter.cost({}), null);
  assert.equal(OpenRouter.cost({ usage: { cost: 'n/a' } }), null);
  assert.equal(OpenRouter.cost({ usage: { cost: true } }), null);
  // Mac: "" isn't 0 (Number("") would be), and a negative cost is unknown.
  assert.equal(OpenRouter.cost({ usage: { cost: '' } }), null);
  assert.equal(OpenRouter.cost({ usage: { cost: -1 } }), null);
  assert.equal(OpenRouter.cost({ usage: { cost: '1.9404e-05' } }), 0.000019404);
});

test('errorsAreReadable', () => {
  assert.match(OpenRouter.error(402, ''), /credits are used up/);
  assert.equal(OpenRouter.error(400, ''), "OpenRouter couldn't run this request (HTTP 400).");
  assert.equal(OpenRouter.error(422, 'bad'), "OpenRouter couldn't run this request (HTTP 422): bad");
  assert.equal(OpenRouter.error(502, 'x'), 'The model provider had a problem (HTTP 502). The recording is kept; try again.');
  assert.ok(OpenRouter.error(400, 'x'.repeat(400)).endsWith('x…'));
  assert.equal(OpenRouter.decisionsUrl('http://127.0.0.1:1/api/v1'), 'http://127.0.0.1:1/api/alpha/decisions');
  assert.equal(OpenRouter.decisionsUrl('https://openrouter.ai/api/v1/'), 'https://openrouter.ai/api/alpha/decisions');
});

test('onlyRequestsThatNeverReachedOpenRouterAreTriedAgain', async () => {
  const refused = () => Object.assign(new TypeError('fetch failed'), { cause: Object.assign(new Error('connect ECONNREFUSED'), { code: 'ECONNREFUSED' }) });
  assert.ok(OpenRouter.unreached(refused()));
  assert.ok(OpenRouter.unreached(Object.assign(new TypeError('fetch failed'), { cause: { code: 'ENOTFOUND' } })));
  // A read timeout may have run (and cost): not tried again by itself.
  assert.ok(!OpenRouter.unreached(Object.assign(new TypeError('fetch failed'), { cause: { code: 'UND_ERR_HEADERS_TIMEOUT' } })));
  assert.ok(!OpenRouter.unreached(new Error('The model provider had a problem (HTTP 502).')));
  // Two tries without a connection, then it goes through.
  let calls = 0;
  const { MemoryVault } = require('../src/core/store');
  const vault = new MemoryVault();
  vault.set(OpenRouter.KEY, 'sk-or-test');
  const waits = [];
  const client = new OpenRouter.OpenRouter({
    vault,
    fetch: async () => {
      if (++calls <= 2) throw refused();
      return new Response(JSON.stringify({ choices: [{ message: { content: 'hi' } }], usage: { cost: 0.0001 } }), { status: 200, headers: { 'content-type': 'application/json' } });
    },
    sleep: async (ms) => waits.push(ms),
  });
  await client.call('/chat/completions', { model: 'x' });
  assert.equal(calls, 3);
  assert.deepEqual(waits, [2000, 5000]);
});

test('anAbortedTranscriptionStopsItsRequestAndIsntTriedAgain', async () => {
  const { MemoryVault } = require('../src/core/store');
  const vault = new MemoryVault();
  vault.set(OpenRouter.KEY, 'sk-or-test');
  let calls = 0;
  const client = new OpenRouter.OpenRouter({
    vault,
    fetch: (url, init) => {
      calls++;
      return new Promise((resolve, reject) => init.signal.addEventListener('abort', () => reject(init.signal.reason)));
    },
    sleep: async () => {},
  });
  const { waitFor } = require('../src/core/util');
  const abort = new AbortController();
  const r = client.transcribe(Buffer.alloc(100), 'm', [], { signal: abort.signal });
  await waitFor(() => calls === 1);
  abort.abort();
  await assert.rejects(r);
  assert.equal(calls, 1);
  // Given up while the audio is still being encoded: nothing is sent at all.
  const early = new AbortController();
  const e = client.transcribe(Buffer.alloc(100), 'm', [], { signal: early.signal });
  early.abort();
  await assert.rejects(e);
  assert.equal(calls, 1);
});

// ------------------------------------------------------------------ FLAC, and WAV where it's refused

const { MemoryPrefs, MemoryVault } = require('../src/core/store');
const AudioFiles = require('../src/core/audio-files');
const Flac = require('../src/core/flac');

/** A client whose host answers each request with answer(format, call number) → [status, body]. */
function speech(answer, { prefs = new MemoryPrefs(), version = '0.7.0' } = {}) {
  const sent = [];
  const client = new OpenRouter.OpenRouter({
    vault: new MemoryVault({ [OpenRouter.KEY]: 'k' }),
    prefs,
    version,
    retryMs: 0,
    sleep: async () => {},
    fetch: async (url, o) => {
      const audio = JSON.parse(o.body).input_audio;
      sent.push(audio);
      const [status, body] = await answer(audio.format, sent.length);
      return new Response(JSON.stringify(body), { status });
    },
  });
  return { client, sent, prefs, formats: () => sent.map((a) => a.format) };
}
const TONE = AudioFiles.wav(Buffer.from(Int16Array.from({ length: 16000 }, (_, i) => Math.round(Math.sin(i / 20) * 5000)).buffer));
const OK = [200, { text: 'hello', usage: { cost: 0.001 } }];

test('speechGoesAsFlacOfTheSameSamples', async () => {
  const s = speech(() => OK);
  const r = await s.client.transcribe(TONE, 'a/b');
  assert.deepEqual(r, { text: 'hello', cost: 0.001, format: 'flac', formatNote: '' });
  assert.deepEqual(s.formats(), ['flac']);
  assert.ok(Buffer.from(s.sent[0].data, 'base64').equals(Flac.fromWav(TONE)));
  assert.ok(s.sent[0].data.length < TONE.length);
});

test('aHostThatRefusesFlacGetsTheSameAudioAsWavAtOnceAndFromThenOn', async () => {
  for (const refusal of [[400, { error: { message: 'bad audio' } }], [415, {}], [422, {}], [200, { error: { code: 400, message: 'bad audio' } }]]) {
    const s = speech((format) => (format === 'flac' ? refusal : OK));
    const r = await s.client.transcribe(TONE, 'a/b');
    assert.equal(r.text, 'hello');
    assert.equal(r.format, 'wav');
    assert.match(r.formatNote, /^FLAC refused \(HTTP 4\d\d\), sent again as WAV$/);
    assert.deepEqual(s.formats(), ['flac', 'wav']);
    assert.ok(Buffer.from(s.sent[1].data, 'base64').equals(TONE));
    assert.equal((await s.client.transcribe(TONE, 'a/b')).formatNote, '');
    assert.deepEqual(s.formats(), ['flac', 'wav', 'wav']);
    // Another model, and the next version of the app, try FLAC again.
    await s.client.transcribe(TONE, 'c/d');
    assert.equal(s.formats()[3], 'flac');
    const updated = speech(() => OK, { prefs: s.prefs, version: '0.7.1' });
    await updated.client.transcribe(TONE, 'a/b');
    assert.deepEqual(updated.formats(), ['flac']);
  }
});

test('aRequestRefusedAsWavTooIsAFailureAndDoesntMarkTheModel', async () => {
  const s = speech(() => [400, { error: { message: 'no such model' } }]);
  await assert.rejects(s.client.transcribe(TONE, 'a/b'), (ex) => /no such model/.test(ex.message) && ex.audioFormat === 'wav');
  assert.deepEqual(s.formats(), ['flac', 'wav']);
  assert.deepEqual(s.prefs.all(), {});
});

test('otherAnswersNeverSwitchTheFormat', async () => {
  // Busy, no credit, a break: FLAC isn't the reason, and after a break the model may have run.
  const busy = speech((f, n) => (n < 3 ? [503, {}] : OK));
  assert.equal((await busy.client.transcribe(TONE, 'a/b')).format, 'flac');
  assert.deepEqual(busy.formats(), ['flac', 'flac', 'flac']);
  const credit = speech(() => [402, {}]);
  await assert.rejects(credit.client.transcribe(TONE, 'a/b'), (ex) => ex.audioFormat === 'flac');
  assert.deepEqual(credit.formats(), ['flac']);
  const broken = speech(() => {
    throw Object.assign(new TypeError('fetch failed'), { cause: { code: 'ECONNRESET' } });
  });
  await assert.rejects(broken.client.transcribe(TONE, 'a/b'));
  assert.deepEqual(broken.formats(), ['flac']);
  assert.deepEqual({ ...busy.prefs.all(), ...credit.prefs.all(), ...broken.prefs.all() }, {});
});

test('assemblyAiThroughOpenRouterTakesOnlyWavAndGetsItFromTheFirstRefusalOn', async () => {
  // Its docs: WAV only, FLAC is answered with HTTP 400.
  const model = 'assemblyai/universal-3-5-pro';
  const s = speech((format) => (format === 'wav' ? OK : [400, { error: { code: 400, message: 'Unsupported audio format: flac', metadata: { provider_name: 'AssemblyAI' } } }]));
  const first = await s.client.transcribe(TONE, model, ['Kubernetes'], { busyTries: 0 });
  assert.deepEqual([first.text, first.format, first.formatNote], ['hello', 'wav', 'FLAC refused (HTTP 400), sent again as WAV']);
  const second = await s.client.transcribe(TONE, model, ['Kubernetes'], { busyTries: 0 });
  assert.deepEqual([second.text, second.format, second.formatNote], ['hello', 'wav', '']);
  assert.deepEqual(s.formats(), ['flac', 'wav', 'wav']);
  // Also after a restart of the same version.
  const restarted = speech(() => OK, { prefs: s.prefs });
  await restarted.client.transcribe(TONE, model);
  assert.deepEqual(restarted.formats(), ['wav']);
});
