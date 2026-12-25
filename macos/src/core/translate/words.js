'use strict';
// The languages the translator offers, and what it needs to know about words: short reactions
// ("sí", "mhm") that don't take the floor, and where a long line may be cut.

/** [code, flag, its own name, English name]; the first ones are shown, the rest behind More. */
const LANGUAGES = [
  ['en', '🇬🇧', 'English', 'English'],
  ['de', '🇩🇪', 'Deutsch', 'German'],
  ['es', '🇪🇸', 'Español', 'Spanish'],
  ['fr', '🇫🇷', 'Français', 'French'],
  ['it', '🇮🇹', 'Italiano', 'Italian'],
  ['pt', '🇵🇹', 'Português', 'Portuguese'],
  ['tr', '🇹🇷', 'Türkçe', 'Turkish'],
  ['ar', '🌐', 'العربية', 'Arabic'],
  ['pl', '🇵🇱', 'Polski', 'Polish'],
  ['ru', '🇷🇺', 'Русский', 'Russian'],
  ['uk', '🇺🇦', 'Українська', 'Ukrainian'],
  ['nl', '🇳🇱', 'Nederlands', 'Dutch'],
  ['el', '🇬🇷', 'Ελληνικά', 'Greek'],
  ['ro', '🇷🇴', 'Română', 'Romanian'],
  ['zh', '🇨🇳', '中文', 'Chinese'],
  ['ja', '🇯🇵', '日本語', 'Japanese'],
  ['hi', '🇮🇳', 'हिन्दी', 'Hindi'],
].map(([code, flag, name, english]) => Object.freeze({ code, flag, name, english }));

const byCode = new Map(LANGUAGES.map((l) => [l.code, l]));
const english = (code) => (byCode.get(code) || {}).english || code || 'an unknown language';

/** Scribe names languages with three letters. */
const THREE = { eng: 'en', deu: 'de', ger: 'de', spa: 'es', fra: 'fr', fre: 'fr', ita: 'it', por: 'pt', tur: 'tr', ara: 'ar', pol: 'pl', rus: 'ru', ukr: 'uk', nld: 'nl', dut: 'nl', ell: 'el', gre: 'el', ron: 'ro', rum: 'ro', zho: 'zh', chi: 'zh', cmn: 'zh', jpn: 'ja', hin: 'hi' };

/** "spa", "es-419" → "es"; "" when it isn't said. */
function language(code) {
  const c = String(code || '').toLowerCase().split(/[-_]/)[0];
  return THREE[c] || c;
}

const REACTIONS = new Set(
  `sí si ah aha ajá aja ahá mhm mmhm mmhmm mhmm mm mmm hm hmm hmmm uh uhm um umm huh uh-huh mm-hmm mhm-hmm okay ok oke okey okei
  vale claro ya yeah yes yep yup ja jaja jo joa genau achso ach so oh oh-oh eh ehm äh ähm öhm aha ahja ahh ohh oui ouais
  d'accord daccord evet tamam hı hıhı right sure exacto exactamente bueno vale-vale cierto verdad stimmt klar gut`
    .split(/\s+/)
    .filter(Boolean),
);

/** A short word of someone listening: 1 to 3 words, all of them reactions. */
function isReaction(text) {
  const words = String(text || '').toLowerCase().match(/[\p{L}\p{N}_'’-]+/gu) || [];
  return words.length >= 1 && words.length <= 3 && words.every((w) => REACTIONS.has(w.replace(/’/g, "'")));
}

/** Words longer than one letter. */
function realWords(text) {
  return String(text || '')
    .split(/\s+/)
    .filter((w) => w.replace(/[.,!?¿¡…—-]/g, '').length > 1).length;
}

const plain = (text) =>
  String(text || '')
    .toLowerCase()
    .replace(/[^\p{L}\p{N} ]/gu, '')
    .split(/\s+/)
    .filter(Boolean);

/** How much of a is in b, 0 to 1 (is this the app's own voice, heard again?). */
function shareOf(a, b) {
  const words = plain(a);
  if (!words.length) return 0;
  const there = new Set(plain(b));
  return words.filter((w) => there.has(w)).length / words.length;
}

/** What the first bubble says to each, in their language. */
const GREETING = {
  en: 'Hi. This app translates what we say. Just talk normally.',
  de: 'Hallo. Diese App übersetzt, was wir sagen. Sprich einfach ganz normal.',
  es: 'Hola. Esta app traduce lo que decimos. Habla con normalidad.',
  fr: 'Bonjour. Cette appli traduit ce que nous disons. Parle normalement.',
  it: 'Ciao. Questa app traduce quello che diciamo. Parla normalmente.',
  pt: 'Olá. Esta app traduz o que dizemos. Fala normalmente.',
  tr: 'Merhaba. Bu uygulama söylediklerimizi çeviriyor. Normal konuşabilirsin.',
};

module.exports = { plain, LANGUAGES, language, english, isReaction, realWords, shareOf, GREETING };
