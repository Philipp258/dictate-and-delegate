'use strict';
// The translator's logic without a network: who spoke (loudness of the two sources), turns, voices,
// how the services' messages become lines, and the cloud's links and refusals.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const { Activity, Sources } = require('../src/core/translate/levels');
const { Conversation } = require('../src/core/translate/conversation');
const { Soniox, Scribe, runs, shareTranslation } = require('../src/core/translate/protocols');
const { isReaction, language } = require('../src/core/translate/words');
const { question } = require('../src/core/translate/text');
const { parseLink, hostOf } = require('../src/core/cloud');

const room = () => 0.002 + Math.random() * 0.0005;

function chat(opts = {}) {
  const events = [];
  const c = new Conversation({ mine: 'en', theirs: 'es', ...opts, emit: (what, a, b) => what !== 'changed' && events.push(what === 'turnEnd' ? [what, b] : [what]) });
  return { c, events };
}
const texts = (c) => c.items.filter((i) => i.kind === 'line').map((i) => [i.who, i.group, i.reaction, i.text]);

test('quietIsCountedInSoundAndDigitalSilenceTeachesNothing', () => {
  const a = new Activity();
  for (let i = 0; i < 100; i++) a.push(room());
  for (let i = 0; i < 20; i++) assert.equal(a.push(0.1), true);
  assert.equal(a.quietMs(), 0);
  const noise = a.noise;
  for (let i = 0; i < 100; i++) a.push(0);
  assert.equal(a.noise, noise);
  assert.equal(a.quietMs(), 2000);
});

test('headphonesTheMicrophoneIsYouTheMacIsTheOther', () => {
  const s = new Sources();
  for (let i = 0; i < 100; i++) s.push(room(), 0);
  for (let i = 0; i < 100; i++) s.push(0.08, 0);
  for (let i = 0; i < 100; i++) s.push(room(), 0.1);
  for (let i = 0; i < 100; i++) s.push(0.08, 0.1);
  assert.equal(s.who(2000, 4000), 'me');
  assert.equal(s.who(4000, 6000), 'them');
  assert.equal(s.who(0, 2000), '', 'nobody spoke');
});

test('onSpeakersTheEchoInTheMicrophoneIsNotYou', () => {
  const s = new Sources();
  for (let i = 0; i < 100; i++) s.push(room(), 0);
  for (let i = 0; i < 300; i++) s.push(0.03 + Math.random() * 0.005, 0.1); // the other, heard again through the air
  for (let i = 0; i < 100; i++) s.push(room(), 0);
  for (let i = 0; i < 100; i++) s.push(0.12, 0); // you
  assert.equal(s.who(2000, 8000), 'them');
  assert.equal(s.who(10000, 12000), 'me');
});

test('reactionsAndLanguages', () => {
  for (const w of ['Sí.', 'Mhm', 'okay, ya', 'Genau!']) assert.ok(isReaction(w), w);
  for (const w of ['Sí, claro, me gusta mucho', 'gracias', '']) assert.ok(!isReaction(w), w);
  assert.equal(language('spa'), 'es');
  assert.equal(language('es-419'), 'es');
});

test('theSamePersonGoesOnInTheSameBubbleAnotherOpensANewOne', () => {
  const { c, events } = chat();
  c.line({ text: 'I went to the market yesterday', lang: 'en', source: 'me' }, 0);
  c.tick(2100, 2000);
  assert.deepEqual(events.filter((e) => e[0] === 'turnEnd'), [['turnEnd', 'silence']]);
  c.line({ text: 'and I bought some cheese', lang: 'en', source: 'me' }, 3000);
  c.line({ text: 'Sí', lang: 'es', source: 'them' }, 3500);
  c.line({ text: '¿Qué queso compraste ayer?', lang: 'es', source: 'them' }, 5000);
  assert.deepEqual(texts(c), [
    ['me', 1, false, 'I went to the market yesterday'],
    ['me', 1, false, 'and I bought some cheese'],
    ['them', 1, true, 'Sí'],
    ['them', 3, false, '¿Qué queso compraste ayer?'],
  ]);
});

test('youSpeakingTheirLanguageStaysYourBubbleAndIsTranslatedForYou', () => {
  const { c } = chat();
  const l = c.line({ text: 'Ayer fui al mercado con mi amigo', lang: 'es', source: 'me' }, 0);
  assert.equal(l.who, 'me');
  assert.equal(l.to, 'en');
});

test('aVoiceIsAPersonAfterEightWordsAndForGood', () => {
  const { c } = chat();
  c.line({ text: 'Hola buenas tardes', lang: 'es', voice: '1.1' }, 0);
  assert.equal(c.items[0].who, 'unsure');
  c.line({ text: 'hoy vamos hablar sobre comida', lang: 'es', voice: '1.1' }, 100);
  assert.equal(c.items[0].who, 'them', 'the earlier line is told too');
  c.line({ text: 'now let me say something in english for you', lang: 'en', voice: '1.1' }, 200);
  assert.equal(c.items[2].who, 'them');
  assert.equal(c.items[2].to, 'es');
});

test('wordsStillComingAreFinishedFirstAndATurnEndsAnyway', () => {
  const { c, events } = chat();
  c.live({ text: 'I think that', lang: 'en', source: 'me' }, 0);
  c.tick(2500, 2000);
  assert.ok(events.some((e) => e[0] === 'finish'));
  c.line({ text: 'I think that', lang: 'en', source: 'me' }, 2700);
  assert.deepEqual(events.at(-1), ['turnEnd', 'silence']);
});

test('aNoteWaitsForTheSentenceAndEndingKeepsUnfinishedWords', () => {
  const { c } = chat();
  c.live({ text: 'Yo soy muy', lang: 'es', source: 'me' }, 0);
  c.note({ mine: 'estoy cansado', theirs: 'estoy cansado' }, 10);
  assert.equal(c.items.length, 0);
  c.close(20);
  assert.deepEqual(c.items.map((i) => i.kind), ['line', 'note']);
  assert.equal(c.items[0].text, 'Yo soy muy');
});

test('sonioxLinesTranslationsAndWhatComesLate', () => {
  const out = [];
  const p = new Soniox({ live: (x) => out.push(['live', x && x.text, x && x.tr]), line: (l) => out.push(['line', l.text, l.tr, l.voice, l.lang]), more: (t) => out.push(['more', t]), nothing: () => out.push(['nothing']) });
  const o = (text, start, fin, speaker = '1') => ({ text, start_ms: start, end_ms: start + 200, is_final: fin, speaker, language: 'es', translation_status: 'original' });
  const t = (text, fin) => ({ text, is_final: fin, language: 'en', source_language: 'es', translation_status: 'translation' });
  p.message({ tokens: [o('Buenos', 0, true), o(' dí', 200, false)] });
  p.message({ tokens: [o(' días', 200, true), t('Good', true), t(' morning', false)] });
  p.message({ tokens: [t(' morning', true), { text: '<end>', is_final: true }] });
  p.message({ tokens: [t(' to you', true)] });
  p.message({ tokens: [{ text: '<fin>', is_final: true }] });
  assert.deepEqual(out, [['live', 'Buenos dí', ''], ['live', 'Buenos días', 'Good morning'], ['line', 'Buenos días', 'Good morning', '1', 'es'], ['more', ' to you'], ['nothing']]);
});

test('aLineWithTwoPeopleIsCutWhereTheSecondBegins', () => {
  const words = 'I like it very much. Me alegro mucho de eso.'.split(/(?= )/).map((text, i) => ({ text, start: i * 300, end: i * 300 + 250, voice: '1', lang: i < 5 ? 'en' : 'es' }));
  const parts = runs(words, (from) => (from < 1400 ? 'me' : 'them'));
  assert.deepEqual(parts.map((p) => [p.source, p.lang, p.text]), [['me', 'en', 'I like it very much.'], ['them', 'es', 'Me alegro mucho de eso.']]);
  assert.deepEqual(shareTranslation(parts, [{ text: 'Me gusta mucho.', from: 'en' }, { text: " I'm glad.", from: 'es' }]), ['Me gusta mucho.', "I'm glad."]);
  // One word alone is no change of person.
  assert.equal(runs(words.slice(0, 6), (from) => (from < 1400 ? 'me' : 'them')).length, 1);
});

test('scribeLines', () => {
  const out = [];
  const p = new Scribe({ live: (x) => out.push(x && x.text), line: (l) => out.push([l.text, l.lang]), more() {}, nothing: () => out.push('nothing') });
  p.message({ message_type: 'partial_transcript', text: 'Hola' });
  p.message({ message_type: 'committed_transcript', text: 'Hola a todos' });
  p.message({ message_type: 'committed_transcript_with_timestamps', text: 'Hola a todos', language_code: 'spa', words: [{ text: 'Hola', start: 0, end: 0.3 }, { text: 'a', start: 0.4, end: 0.5 }, { text: 'todos', start: 0.6, end: 1 }] });
  assert.deepEqual(out, ['Hola', ['Hola a todos', 'es']]);
});

test('theDecisionSeesTheConversationCutBack', () => {
  const items = Array.from({ length: 300 }, (_, i) => ({ kind: 'line', id: i + 1, who: 'me', lang: 'en', text: `line ${i} one two three four five six` }));
  const { recent, all, after } = question(items, 299, { text: 'and' });
  assert.ok(recent.split(/\s+/).length < 540);
  assert.ok(all.split(/\s+/).length > 2000);
  assert.equal(after, 300);
  assert.match(recent, /NEW:\n\[Person A, in English\] line 299/);
  assert.match(recent, /\[still speaking\] and$/);
});

test('cloudLinks', () => {
  assert.deepEqual(parseLink('dictate-delegate-beta://cloud?host=cloud.example&invite=AB-12'), { host: 'cloud.example', invite: 'AB-12', code: '' });
  assert.deepEqual(parseLink('https://cloud.example/signin#99'), { host: 'cloud.example', code: '99' });
  assert.equal(parseLink('dictate-delegate://example.com/#key'), null);
  assert.equal(hostOf('https://Cloud.Example/x'), 'cloud.example');
  assert.throws(() => hostOf('not a host'));
});

// The cases the phone runs too (docs/translator-cases.json), once they're there.
const CASES = path.join(__dirname, '..', '..', 'docs', 'translator-cases.json');
test('sharedCasesFileIsReadable', { skip: !fs.existsSync(CASES) }, () => assert.ok(JSON.parse(fs.readFileSync(CASES, 'utf8'))));

test('andBelongsToAnd', () => {
  const { splitPair } = require('../src/renderer/bubbles');
  const p = splitPair('Sí, claro. Siga esta calle hasta el puente y después gire a la izquierda.', 'Ja, natürlich. Gehen Sie diese Straße bis zur Brücke und biegen Sie dann links ab.', { o: 46, t: 60 });
  assert.deepEqual(p[0], ['Sí, claro. Siga esta calle hasta el puente', 'Ja, natürlich. Gehen Sie diese Straße bis zur Brücke']);
});

test('aThirdLanguageGoesToWhoeverDidntSayIt', async () => {
  const { TextModels } = require('../src/core/translate/text');
  const { Conversation } = require('../src/core/translate/conversation');
  const answer = { pieces: [{ text: 'It is up there.', language: 'English', translation: 'Está arriba.' }, { text: 'Aber der Aufzug ist kaputt.', language: 'other', translation: 'But the lift is broken.' }] };
  const t = new TextModels({ client: () => ({}) });
  t.ask = async () => JSON.stringify(answer);
  const { pieces } = await t.pieces('It is up there. Aber der Aufzug ist kaputt.', 'en', 'es');
  assert.deepEqual(pieces.map((p) => [p.lang, p.tr]), [['en', 'Está arriba.'], ['', '']]);
  const c = new Conversation({ mode: 'talk', mine: 'en', theirs: 'es', silenceMs: 1000, own: () => false, emit() {} });
  assert.equal(c.target('', 'me'), 'es');
  assert.equal(c.target('', 'them'), 'en');
});

test('aTranslationInTheSameLanguageIsNone', async () => {
  const { TextModels } = require('../src/core/translate/text');
  const t = new TextModels({ client: () => ({}) });
  t.ask = async () => JSON.stringify({ pieces: [{ text: 'Sí, claro. Siga esta calle.', language: 'Spanish', translation: 'Sí, claro. Siga por esta calle.' }, { text: 'Wo ist das Hotel Valencia?', language: 'German', translation: '¿Dónde está el Hotel Valencia?' }] });
  const { pieces } = await t.pieces('Sí, claro. Siga esta calle. Wo ist das Hotel Valencia?', 'de', 'es');
  assert.deepEqual(pieces.map((p) => p.tr), ['', '¿Dónde está el Hotel Valencia?']);
});

test('aCorrectionIsCheckedByTheAppToo', async () => {
  const { TextModels } = require('../src/core/translate/text');
  const fresh = 'Y mi hermano ha comido todo la sopa.\nWas heißt Regenschirm?';
  const ok = { kind: 'mistake', speaker: 'learner', said: '"todo la sopa"', better: 'toda la sopa.', better_language: 'Spanish', why_mine: 'Suppe ist weiblich', why_theirs: 'sopa es femenino' };
  let body;
  const ask = async (change, role = 'teacher') => {
    const t = new TextModels({ client: () => ({}) });
    t.ask = async (_k, b) => ((body = b), JSON.stringify({ ...ok, ...change }));
    return t.note(role, 'x', fresh, 'de', 'es');
  };
  assert.deepEqual(await ask({}), { mine: 'Suppe ist weiblich', theirs: 'sopa es femenino', for: 'both', said: 'todo la sopa', better: 'toda la sopa', betterLang: 'es' });
  assert.deepEqual(Object.keys(body.response_format.json_schema.schema.properties), ['kind', 'speaker', 'said', 'better', 'better_language', 'why_mine', 'why_theirs']);
  assert.equal(await ask({ kind: 'nothing' }), null);
  assert.equal(await ask({ speaker: 'native' }), null);
  assert.equal(await ask({ said: 'tengo médico' }), null, 'not said just now');
  assert.equal(await ask({ better: 'Todo la sopa' }), null, 'changes nothing');
  assert.equal(await ask({ better: 'x'.repeat(61) }), null);
  assert.equal((await ask({ why_mine: 'weil '.repeat(20) })).mine, '');
  assert.equal((await ask({ why_mine: 'gut\n\nMoment' })).mine, '');
  assert.equal((await ask({ kind: 'missing_word', speaker: 'native', said: 'Regenschirm', better: 'paraguas' })).mine, '');
  assert.equal((await ask({ worth_saying: true, mine: 'Der letzte fährt um acht.', theirs: 'El último sale a las ocho.', about: '' }, 'helper')).better, '');
  assert.equal(await ask({ worth_saying: true, mine: 'x'.repeat(131), theirs: '' }, 'helper'), null);
});
