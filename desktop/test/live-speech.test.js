'use strict';
// Port of LiveSpeechTest.java: the live services' protocols, with real answers to 36 s of made-up
// speech (German and Spanish, two voices); MAI's to 40 s of the AMI Meeting Corpus (CC BY 4.0).
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const { Soniox, Scribe, Mai, Inworld } = require('../src/core/live-speech');

function heard() {
  const h = { lines: [], partials: [], problems: [], more: [], nothings: 0, doneTo: -2, left: -1 };
  return Object.assign(h, {
    partial: (text) => h.partials.push(text),
    line: (l) => h.lines.push(l),
    moreTranslation: (text) => h.more.push(text),
    nothing: () => h.nothings++,
    done: (ms) => (h.doneTo = ms),
    problem: (code, _detail, again) => h.problems.push(code + ' ' + again),
    credits: (left) => (h.left = left),
  });
}

const answers = (service) => JSON.parse(fs.readFileSync(path.join(__dirname, '..', '..', 'app', 'src', 'test', 'resources', 'live', service + '.json'), 'utf8'));
const part = (type, key, text) => JSON.stringify({ type, [key]: text });
const token = (text, voice, fin) => JSON.stringify({ text, speaker: voice, language: 'de', is_final: fin, start_ms: 1, end_ms: 2 });

let clock = 0;
test.beforeEach(() => (clock = 0));
const mai = () => new Mai(() => clock);

test('scribeIsToldTheLanguageUnlessEachLinesIsWanted', () => {
  assert.ok(new Scribe('de').query().endsWith('&language_code=de'));
  assert.ok(!(new Scribe('').query().includes('language_code')));
});

test('sonioxRealAnswer', () => {
  const s = new Soniox('de', 'es', 2000);
  const h = heard();
  const a = answers('soniox');
  for (const [, m] of a) s.message(JSON.stringify(m), h);
  assert.ok(s.finished());
  assert.deepEqual(h.problems, []);
  let all = '';
  let end = -1;
  for (const l of h.lines) {
    all += l.text + ' ';
    assert.ok(l.startMs >= end && l.endMs > l.startMs, 'in order');
    end = l.endMs;
    assert.notEqual(l.tr, null, l.text);
  }
  for (const part of ['Bahnhof', 'puente', 'zu Fuß', '10 minutos', 'Koffer', 'ankommen', 'Okay', 'Danke', 'último tren']) assert.ok(all.includes(part), part);
  // Each piece has one voice, though the people follow quickly on each other.
  assert.equal(h.lines[0].voice, '1');
  assert.equal(h.lines[0].lang, 'de');
  assert.equal(h.lines[2].voice, '2');
  assert.equal(h.lines[2].lang, 'es');
  assert.equal(h.partials[h.partials.length - 1], '');
});

test('scribeRealAnswer', () => {
  const s = new Scribe('');
  const h = heard();
  const a = answers('scribe');
  for (const [, m] of a) s.message(JSON.stringify(m), h);
  assert.deepEqual(h.problems, []);
  let all = '';
  for (const l of h.lines) {
    all += l.text + ' ';
    assert.equal(l.tr, null);
    assert.equal(l.voice, '');
  }
  for (const part of ['Bahnhof', 'puente', 'Koffer', 'Danke', 'último tren']) assert.ok(all.includes(part), part);
});

test('sonioxCutsWhereTheVoiceChanges', () => {
  const s = new Soniox('de', 'es', 2000);
  const h = heard();
  s.message('{"tokens":[' + token('Ich', '1', true) + ',' + token(' gehe', '1', true) + ',' + token(' jetzt', '2', true) + ',' + token(' nach', '1', true) + ',' + token(' Hause.', '1', true) + ']}', h);
  assert.equal(h.lines.length, 0, "a stray word isn't a change");
  s.message('{"tokens":[' + token(' Warte', '2', true) + ',' + token(' noch', '2', true) + ']}', h);
  assert.equal(h.lines.length, 1, 'finished without waiting for a pause');
  assert.equal(h.lines[0].text, 'Ich gehe jetzt nach Hause.');
  s.message('{"tokens":[' + token('<end>', '', true) + ']}', h);
  assert.equal(h.lines[1].text, 'Warte noch');
  s.message('{"tokens":[' + token('<fin>', '', true) + ']}', h);
  assert.equal(h.nothings, 1);
});

test('whatIsWorthAnotherTry', () => {
  const s = new Soniox('de', null, 2000);
  const h = heard();
  s.message('{"error_code":401,"error_type":"unauthenticated","error_message":"no"}', h);
  s.message('{"error_code":402,"error_message":"no"}', h);
  s.message('{"error_code":408,"error_message":"no"}', h);
  s.message('{"error_code":503,"error_message":"no"}', h);
  s.message('{"error_code":400,"error_message":"no"}', h);
  s.message('{"dd":"error","code":"no_credit","message":"Used up"}', h);
  s.message('{"dd":"error","code":"idle","message":"Quiet"}', h);
  s.message('{"dd":"credits","left":120,"low":true}', h);
  s.message('{"dd":"something new"}', h);
  s.message('no json', h);
  const e = new Scribe('');
  e.message('{"message_type":"error","error":{"code":401,"message":"no"}}', h);
  e.message('{"message_type":"quota_exceeded","error":"no"}', h);
  e.message('{"message_type":"transcriber_error","error":"no"}', h);
  assert.deepEqual(h.problems, ['key_refused false', 'service_no_credit false', 'provider_down true', 'provider_down true', 'provider_refused false', 'no_credit false', 'idle true', 'not_understood true', 'key_refused false', 'service_no_credit false', 'provider_down true']);
  assert.equal(h.left, 120);
});

test('whatSonioxIsAsked', () => {
  const two = JSON.parse(new Soniox('de', 'es', 2000).hello());
  assert.equal(two.translation.type, 'two_way');
  assert.ok(two.enable_speaker_diarization);
  assert.deepEqual(two.language_hints, ['de', 'es']);
  const listen = JSON.parse(new Soniox('de', null, 1000).hello());
  assert.equal(listen.translation.target_language, 'de');
  assert.ok(!('language_hints' in listen));
  const same = JSON.parse(new Soniox('de', 'de', 1000).hello());
  assert.ok(!('translation' in same));
  const written = JSON.parse(new Soniox(null, null, 1000).hello());
  assert.ok(!('translation' in written));
  assert.ok(written.enable_speaker_diarization);
  const one = JSON.parse(new Soniox(null, null, ['de'], 1000, false).hello());
  assert.deepEqual([one.enable_speaker_diarization, one.language_hints, one.max_endpoint_delay_ms], [false, ['de'], 1000]);
  for (const o of [two, listen, same, written, one]) assert.ok(!('api_key' in o), 'the key goes in the header, never in a message');
});

test('maiRealAnswer', () => {
  const s = mai();
  const h = heard();
  let all = '',
    sent = 0;
  for (const { at, m } of answers('mai')) {
    for (; sent < at; sent += 100) {
      clock = sent;
      s.audio(Buffer.alloc(3200));
      s.arrived(sent + 100);
    }
    clock = at;
    all += m.delta || '';
    s.message(JSON.stringify(m), h);
  }
  const lines = h.lines.length;
  assert.ok(lines >= 4, 'sentences are lines while it goes on: ' + lines);
  s.message(part('transcript-final', 'text', all + ' And its end.'), h);
  assert.ok(!s.finished());
  s.message('{"type":"finish"}', h);
  assert.ok(s.finished());
  let said = '',
    before = 0;
  for (const l of h.lines) {
    said += ' ' + l.text;
    assert.ok(l.endMs >= before && l.endMs <= sent);
    before = l.endMs;
  }
  assert.equal(said.trim(), (all + ' And its end.').trim(), 'not a word lost or twice');
  assert.deepEqual(h.problems, []);
});

test('maiCutsAtSentencesAndPauses', () => {
  const s = mai();
  const h = heard();
  s.audio(Buffer.alloc(3200));
  s.message(part('transcript-delta', 'delta', 'It costs 3.'), h);
  s.message(part('transcript-partial', 'text', '50 euros. Is'), h);
  assert.equal(h.lines.length, 0, "a number isn't an end");
  assert.equal(h.partials[0], 'It costs 3.50 euros. Is');
  s.message(part('transcript-delta', 'delta', '50 euros.'), h);
  s.message(part('transcript-partial', 'text', ' Is that much'), h);
  assert.equal(h.lines[0].text, 'It costs 3.50 euros.');
  assert.equal(h.partials[1], 'Is that much');
  s.message(part('transcript-delta', 'delta', ' Is that much'), h);
  s.message(part('transcript-partial', 'text', ''), h);
  assert.equal(h.lines.length, 1);
  s.message(part('transcript-partial', 'text', ''), h);
  assert.equal(h.lines[1].text, 'Is that much', 'quiet ends a line without a full stop');
});

test('maiKnowsAboutHowFarItHasHeard', () => {
  const s = mai();
  const h = heard();
  // 20 s from before a break, sent at once: it hasn't heard them yet.
  for (let i = 0; i < 200; i++) s.audio(Buffer.alloc(3200));
  s.arrived(20_000);
  clock = 1000;
  s.message(part('transcript-partial', 'text', ''), h);
  assert.equal(h.doneTo, 2000);
  clock = 9000;
  s.message(part('transcript-partial', 'text', ''), h);
  assert.equal(h.doneTo, 19_000);
  // 5 s that are still on their way, however long that takes.
  for (let i = 0; i < 50; i++) s.audio(Buffer.alloc(3200));
  clock = 60_000;
  s.message(part('transcript-partial', 'text', ''), h);
  assert.equal(h.doneTo, 19_000);
});

test('maiSaysWhyItStops', () => {
  const h = heard();
  const s = mai();
  for (const e of [
    '{"message":"Authentication failed. Check your credential.","type":"authentication_error"}',
    '{"message":"No positive credit balance","type":"whatever"}',
    '{"message":"Rate limit exceeded","type":"rate_limit_exceeded"}',
    '{"message":"x","type":"internal_server_error"}',
    '{"message":"x","type":"invalid_request_error"}',
    '"just words"'
  ]) s.message('{"type":"error","error":' + e + '}', h);
  assert.deepEqual(h.problems, ['key_refused false', 'vercel_no_credit false', 'provider_down true', 'provider_down true', 'provider_refused false', 'provider_down true']);
  assert.equal(s.refused(402, 'HTTP 402'), 'vercel_no_credit');
  assert.equal(s.refused(402, '{"type":"quota_for_entity_exceeded"}'), 'vercel_budget');
  assert.equal(s.refused(403, '{"type":"customer_verification_required"}'), 'vercel_unverified');
  assert.equal(s.refused(401, ''), null);
  assert.ok(!s.hello().includes('auth'), 'the key goes in the header, never in a message');
});

// The first line after Send sends: the last words may not come in two.
test('maisLastWordsAreOneLine', () => {
  const s = mai();
  const h = heard();
  s.message(part('transcript-partial', 'text', 'Yes. Do'), h);
  assert.equal(s.finish(), null);
  s.message(part('transcript-delta', 'delta', 'Yes.'), h);
  s.message(part('transcript-partial', 'text', ' Do it.'), h);
  s.message(part('transcript-delta', 'delta', ' Do it.'), h);
  s.message(part('transcript-partial', 'text', ''), h);
  assert.equal(h.lines.length, 0);
  assert.ok(!h.partials.includes(''), 'nothing looks finished yet');
  s.message(part('transcript-final', 'text', 'Yes. Do it.'), h);
  assert.equal(h.lines.length, 1);
  assert.equal(h.lines[0].text, 'Yes. Do it.');
});

// ------------------------------------------------------------------ Inworld: its documented messages

const inworld = (transcript, isFinal, times = []) => JSON.stringify({ result: { transcription: { transcript, isFinal, wordTimestamps: times.map(([word, startTimeMs, endTimeMs]) => ({ word, startTimeMs, endTimeMs })) } } });

test('inworldWritesLinesWithTheirTimes', () => {
  const s = new Inworld('de', ['over', 'send it!', 'so & so'], () => clock), h = heard();
  assert.deepEqual(JSON.parse(s.hello()).transcribeConfig, { audioEncoding: 'LINEAR16', sampleRateHertz: 16000, numberOfChannels: 1, language: 'de', includeWordTimestamps: true, prompts: ['over', 'send it!'] });
  assert.equal(JSON.parse(s.audio(Buffer.from([1, 2]))).audioChunk.content, 'AQI=');
  assert.ok(!s.open());
  s.message('{"result":{"speechStarted":{"startTimeMs":0,"confidence":0}}}', h);
  assert.ok(s.open());
  s.message(inworld('Wir treffen', false), h);
  s.message(inworld('Wir treffen uns', false), h);
  assert.deepEqual(h.partials, ['Wir treffen', 'Wir treffen uns']);
  s.message(inworld('Wir treffen uns um acht.', true, [['Wir', 120, 300], ['acht.', 1500, 1900]]), h);
  assert.ok(!s.open());
  assert.deepEqual(h.lines, [{ text: 'Wir treffen uns um acht.', lang: '', voice: '', tr: null, startMs: 120, endMs: 1900 }]);
  assert.equal(h.partials.at(-1), '');
  s.message(inworld('', true), h);
  assert.equal(h.nothings, 1, 'asked to finish, there was nothing');
  assert.ok(!s.finished());
  assert.equal(s.end(), '{"closeStream":{}}');
  s.message(inworld('Bis dann.', true), h);
  assert.ok(!s.finished(), 'its last words can still come');
  s.message('{"result":{"usage":{"transcribedAudioMs":2400,"modelId":"inworld/inworld-stt-1.5"}}}', h);
  assert.ok(s.finished());
  assert.equal(h.lines[1].endMs, -1);
  assert.deepEqual(h.problems, []);
});

test('inworldSaysWhyItStops', () => {
  const h = heard();
  for (const [code, message] of [[3, 'invalid transcribe config'], [16, 'x'], [8, 'Too many streams'], [8, 'Out of credits'], [14, 'unavailable'], [402, 'x'], [502, 'x']])
    new Inworld('de').message(JSON.stringify({ error: { code, message } }), h);
  assert.deepEqual(h.problems, ['provider_refused false', 'key_refused false', 'provider_down true', 'service_no_credit false', 'provider_down true', 'service_no_credit false', 'provider_down true']);
});
