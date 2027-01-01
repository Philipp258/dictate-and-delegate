'use strict';
// Port of ChatSessionTest.java: a recording as a chat while it goes on, with a clock that only moves when told.
const test = require('node:test');
const assert = require('node:assert/strict');
const { ChatSession, SAME_BUBBLE_MS } = require('../src/core/chat-session');
const { Chat, Item, BUILT_IN, english } = require('../src/core/chat');
const { BYTES_PER_MS } = require('../src/core/live-speech');

/** The live service: sound counts as written once a line came for it. */
function ear() {
  const e = { state: 'OPEN', length: 0, written: 0, renewed: 0, finished: 0, drained: 0, hurried: 0, apart: 0, quiet: -1, takes: 0, to: -1, closed: false };
  e.hearing = {
    start() {},
    audio: (_pcm, n) => void (e.length += n / BYTES_PER_MS),
    renew: () => e.renewed++,
    finish: () => e.finished++,
    drain: () => e.drained++,
    hurry: () => e.hurried++,
    apart: () => e.apart++,
    quietBehind: () => e.quiet,
    wordsTakeMs: () => e.takes,
    heardTo: () => e.to,
    resume() {},
    networkChanged() {},
    close: () => (e.closed = true),
    state: () => e.state,
    written: () => e.written,
    length: () => e.length,
  };
  return e;
}

class World {
  constructor() {
    Object.assign(this, { now: 1_000_000, due: [], ear: ear(), handed: [], spoken: [], heard: [], judged: [], translated: [], log: [], soon: [], sounds: 0, tones: [] });
    this.speaking = this.want = this.noVerdict = null;
    this.cutAt = this.written = 0;
    /** What the accurate model writes; null: it can't be asked. */
    this.better = null;
    this.verdict = { send: 0.9, cost: null };
    /** What the second listen for the send word writes; noSound: why it can't. */
    this.sound = '';
    this.noSound = null;
    /** So many times OpenRouter has the credit set aside. */
    this.heldFor = 0;
    this.listened = [];
    this.translation = 'translated';
    this.over = false;
    this.canPause = true;
    this.parts = {
      now: () => this.now,
      run: (f) => f(),
      later: (ms, f) => void this.due.push({ at: this.now + ms, f }),
      hearing: (_events, want) => ((this.want = want), this.ear.hearing),
      writeDown: (_from, _to, _maxMs, then) => (this.written++, then(this.better)),
      translate: (text, from, to, _before, then) => (this.translated.push(from + '>' + to + ' ' + text), then(this.translation, this.translation === null ? 'no credit' : null)),
      listen: (from, to, then, held) => (this.listened.push([from, to]), this.heldFor > 0) ? (this.heldFor--, held('the credit is set aside')) : then(this.noSound === null ? this.sound : null, this.noSound),
      judge: (before, _word, then) => (this.judged.push(before), then(this.noVerdict === null ? this.verdict : null, this.noVerdict)),
      hand: (t) => this.handed.push(t),
      soon: (next) => this.soon.push(next.map((p) => p.text)),
      speak: (p, ended) => (this.spoken.push(p), (this.speaking = ended)),
      stopSpeaking: () => {
        const ended = this.speaking;
        this.speaking = null;
        ended(this.cutAt);
      },
      pauseSpeaking: () => (this.silent = this.canPause),
      resumeSpeaking: () => (this.silent = false),
      softer: (on) => (this.soft = on),
      tone: (which) => (which === 'SENT' ? this.sounds++ : this.tones.push(which)),
      heard: (_from, number) => this.heard.push(number),
      changed() {},
      over: () => (this.over = true),
      voicesElsewhere: () => !!this.elsewhere,
      log: (line) => this.log.push(line),
    };
  }

  pass(ms) {
    const end = this.now + ms;
    for (;;) {
      const next = this.due.reduce((a, b) => (a && a.at <= b.at ? a : b), null); // The first of those due at the same time.
      if (!next || next.at > end) break;
      this.due.splice(this.due.indexOf(next), 1);
      this.now = Math.max(this.now, next.at);
      next.f();
    }
    this.now = end;
  }
}

let w, s;
const session = (translate, mine = 'de') => new ChatSession('rec', 0, mine, ['over'], translate, new Chat(), w.parts);
function begin(translate = false, mine = 'de') {
  w = new World();
  s = session(translate, mine);
}
test.beforeEach(() => begin());

function say(text, voice = '1.1', lang = 'de', tr = null) {
  const from = w.ear.length;
  s.audio(Buffer.alloc(1000 * BYTES_PER_MS), 1000 * BYTES_PER_MS, true, false);
  w.pass(1000);
  w.ear.written = w.ear.length;
  s.line({ text, lang, voice, tr, startMs: from, endMs: w.ear.length });
}

const items = () => s.view().chat.items;
const all = () => s.view().chat.text(english);
/** On which bubble the words being recognised are shown: 0 one of their own. */
const on = () => s.view().live.on;
const answer = (request, n, text) => s.answer(request, 0, n, text, false, '', false);
const rl = (text, lang) => ({ text, lang, voice: '', tr: null, startMs: 0, endMs: 1000 });

function ask(text) {
  say(text);
  s.send();
  w.pass(10);
}

function told(text) {
  ask(text);
  return w.handed[w.handed.length - 1].missed;
}

function noise(ms) {
  for (let i = 0; i < ms; i += 100) {
    s.audio(Buffer.alloc(100 * BYTES_PER_MS), 100 * BYTES_PER_MS, true, false);
    w.pass(100);
  }
}

test('nobodyGetsAnythingWithoutBeingChosen', () => {
  say('Das ist nur für mich, over.');
  w.pass(60_000);
  s.send();
  s.every(60);
  w.pass(200_000);
  s.stop();
  s.drained(true);
  assert.deepEqual(w.handed, []);
  assert.deepEqual(w.judged, [], 'not even the check of the send word goes out');
  assert.ok(w.over);
});

test('sendHandsOverWhatWasSaidOnce', () => {
  say('Erster Satz.');
  s.choose(0);
  say('Zweiter Satz.');
  s.send();
  w.pass(2000);
  assert.equal(w.handed.length, 1);
  assert.equal(w.handed[0].request, 'rec-1');
  assert.equal(w.handed[0].assistant, 0);
  assert.equal(w.handed[0].text, 'Erster Satz. Zweiter Satz.');
  assert.ok(!w.handed[0].several);
  s.send();
  w.pass(2000);
  assert.equal(w.handed.length, 1, 'nothing new, nothing sent');
  say('Dritter.');
  s.send();
  w.pass(2000);
  assert.equal(w.handed[1].text, 'Dritter.');
});

test('whatTheLiveServiceWroteGoesAtOnceAndNothingIsWrittenDownTwice', () => {
  s.choose(0);
  w.better = 'Something else.';
  say('Treffen wir uns am Rudolfplatz?');
  s.send();
  assert.equal(w.handed[0].text, 'Treffen wir uns am Rudolfplatz?');
  assert.equal(w.written, 0);
});

test('whatYouSayGrowsInItsBubbleAndStaysWhereItWasShown', () => {
  s.partial('Wir', 'de', '1.1', null);
  assert.equal(on(), 0);
  say('Wir fahren morgen.');
  const first = items()[0].id;
  w.pass(5000);
  s.partial('Erst', 'de', '1.1', null);
  assert.equal(on(), first, 'after a short pause it goes on in the same one from its first word');
  s.partial('Erst nach Hamburg', 'de', '1.1', null);
  say('Erst nach Hamburg.');
  assert.equal(items()[0].text, 'Wir fahren morgen. Erst nach Hamburg.');
  w.pass(SAME_BUBBLE_MS + 500);
  s.partial('Und', 'de', '1.1', null);
  assert.equal(on(), 0, 'after a long one in a new one');
  say('Und dann heim.');
  assert.equal(items().length, 2);
  s.partial('Hello', 'en', '1.2', null);
  assert.equal(on(), 0, 'somebody else has their own');
});

test('aBubbleThatWasSentTakesNothingMore', () => {
  s.choose(0);
  say('Das geht raus.');
  s.partial('Und noch', 'de', '1.1', null);
  assert.equal(on(), items()[0].id);
  s.partial('', '', '', null);
  s.send();
  w.pass(2000);
  s.partial('Und noch was', 'de', '1.1', null);
  assert.equal(on(), 0);
  say('Und noch was.');
  assert.equal(items().length, 2);
});

test('wordsTheServiceTakesBackForAMomentStay', () => {
  s.partial('We need four tables for the', 'en', '1.1', null);
  s.partial('We need four tab', 'en', '1.1', null);
  assert.equal(s.view().live.text, 'We need four tables for the');
  s.partial('We need five tables', 'en', '1.1', null);
  assert.equal(s.view().live.text, 'We need five tables', 'other words count');
  s.partial('', '', '', null);
  assert.equal(s.view().live, null);
});

test('whileTranslatingWordsThatOnlyGoOnStayWhoseTheyAre', () => {
  begin(true);
  assert.equal(s.view().theirs, '');
  s.partial('We need four', 'en', '1.1', 'Wir brauchen vier');
  s.partial('We need four tables', 'de', '1.2', 'Wir brauchen vier Tische');
  const { who, lang, text, tr } = s.view().live;
  assert.deepEqual({ who, lang, text, tr }, { who: 'OTHER', lang: 'en', text: 'We need four tables', tr: 'Wir brauchen vier Tische' });
  s.partial('We need four tables for the', 'de', '1.2', 'Wir brauchen vier Tische');
  assert.equal(s.view().live.lang, 'en', 'two words more');
  s.partial('We need four tables for the garden party', 'de', '1.2', 'x');
  assert.equal(s.view().live.lang, 'de', 'it holds on to it');
  s.partial('Genau, morgen früh', 'de', '1.2', null);
  assert.equal(s.view().live.lang, 'de', 'other words count anew');
  assert.equal(s.view().live.who, 'ME');
});

test('aTranslationTakenBackForAMomentStays', () => {
  begin(true);
  s.partial('We need four tables', 'en', '1.1', 'Wir brauchen vier Tische');
  s.partial('We need four tables for', 'en', '1.1', '');
  assert.equal(s.view().live.tr, 'Wir brauchen vier Tische');
  s.partial('We need four', 'en', '1.1', 'Wir brauchen');
  assert.deepEqual([s.view().live.text, s.view().live.tr], ['We need four tables for', 'Wir brauchen vier Tische']);
  s.partial('We need five', 'en', '1.1', 'Wir brauchen fünf');
  assert.deepEqual([s.view().live.text, s.view().live.tr], ['We need five', 'Wir brauchen fünf']);
});

test('aSendWordTakenBackStaysOnScreenButSendsNothing', () => {
  begin(true);
  s.choose(0);
  s.partial('Schick ihm die Datei over', 'de', '1.1', 'Send him the file over');
  w.pass(300);
  s.partial('Schick ihm die Datei', 'de', '1.1', 'Send him the file');
  w.pass(6000);
  assert.equal(w.judged.length, 0);
  assert.equal(w.handed.length, 0);
  assert.equal(s.view().live.text, 'Schick ihm die Datei over');
});

test('theOtherLanguageIsKnownOnceItWasHeard', () => {
  begin(true);
  say('Guten Morgen.', '1.1', 'de');
  assert.equal(s.view().theirs, '');
  s.partial('Good morning', 'en', '1.2', 'Guten Morgen');
  assert.equal(s.view().theirs, '', 'two words can be a mistake');
  s.partial('Good morning everybody', 'en', '1.2', 'Guten Morgen');
  assert.equal(s.view().theirs, 'en');
  say('Good morning everybody.', '1.2', 'en', 'Guten Morgen.');
  assert.equal(s.view().theirs, 'en');
  s.translate(false);
  assert.equal(s.view().theirs, '');
});

test('theSendWordSendsAndIsntPartOfTheMessageAndTheRecordingGoesOn', () => {
  s.choose(0);
  say('Wann fährt der Bus? Over.');
  w.pass(ChatSession.SEND_QUIET_MS - 1);
  assert.equal(w.handed.length, 0);
  w.pass(3000);
  assert.equal(w.handed[0].text, 'Wann fährt der Bus?');
  assert.equal(s.view().phase, 'RECORDING');
});

test('sentWithoutWordsItIsSaid', () => {
  let said = 0;
  w.parts.noWords = () => said++;
  s.choose(0);
  s.send();
  w.pass(3000);
  assert.equal(said, 1);
  say('Over.');
  w.pass(5000);
  assert.equal(said, 2);
  say('Hello. Over.');
  w.pass(5000);
  assert.deepEqual([said, w.handed.length], [2, 1]);
});

test('aSendWordThatWasntMeantSendsNothing', () => {
  s.choose(0);
  w.verdict = { send: 0.2, cost: null };
  say('The game is over.');
  w.pass(5000);
  assert.equal(w.judged.length, 1);
  assert.equal(w.handed.length, 0);
  w.noVerdict = 'no connection';
  say('Und jetzt over.');
  w.pass(5000);
  assert.equal(w.handed.length, 0);
  assert.ok(s.view().notice.includes('no connection'), 'it is said');
  say('Over. Over.');
  w.pass(3000);
  assert.equal(w.handed.length, 1, 'said twice it needs no check');
});

test('aSendWordTheLiveTextMisheardSendsWhenTheSoundHasIt', () => {
  s.choose(0);
  w.sound = 'Wann fährt der Bus? Over.';
  say('Wann fährt der Bus? Hold on.');
  w.pass(3000);
  assert.equal(w.handed[0].text, 'Wann fährt der Bus?');
  assert.deepEqual(w.judged, ['Wann fährt der Bus?'], 'and it is asked whether it was meant');
  w.sound = 'Das ist gut. Over.';
  say('Das ist gut, Oliver.');
  w.pass(3000);
  assert.equal(w.handed[1].text, 'Das ist gut', 'whatever was written for it');
  w.sound = 'Und der Zug? Over.';
  say('Und der Zug?');
  w.pass(3000);
  assert.equal(w.handed[2].text, 'Und der Zug?', 'or nothing');
});

test('aSendWordInOtherLettersSendsWhenTheSoundHasItAndIsntPartOfTheMessage', () => {
  s.choose(0);
  w.sound = 'Das passt so. Over.';
  for (const word of ['Ова.', 'オーバー。', 'ओवर', 'ഓവർ.', 'Ovar.', 'Ова. Ова.']) {
    say('Das passt so. ' + word);
    w.pass(3000);
    assert.equal(w.handed.at(-1).text, 'Das passt so.', word);
  }
  assert.equal(w.handed.length, 6);
  // A hum in other letters: the sound has no send word.
  w.sound = 'Und noch etwas. Mhm.';
  say('Und noch etwas. ممم');
  w.pass(5000);
  assert.equal(w.handed.length, 6);
});

test('anotherWordAtTheEndSendsNothing', () => {
  s.choose(0);
  w.sound = 'Fahren wir heute or';
  say('Fahren wir heute or');
  w.pass(10_000);
  assert.equal(w.listened.length, 1);
  assert.equal(w.judged.length, 0, 'the sound has no send word: nothing to ask');
  w.sound = 'Es klingelt. Hold on.';
  say('Es klingelt. Hold on.');
  w.pass(10_000);
  w.sound = 'Bis das Konzert over';
  w.verdict = { send: 0.2, cost: null };
  say('Bis das Konzert offer');
  w.pass(10_000);
  assert.deepEqual(w.judged.map((x) => x.split(' ').at(-1)), ['Konzert'], 'the word is there, but belongs to the sentence');
  assert.equal(w.handed.length, 0);
});

test('whileTheCreditIsSetAsideTheSecondListenIsAskedAgain', () => {
  s.choose(0);
  w.sound = 'Wann fährt der Bus? Over.';
  w.heldFor = 2;
  say('Wann fährt der Bus? Hold on.');
  w.pass(2000);
  assert.equal(s.view().notice, '', 'not an error yet');
  w.pass(6000);
  assert.equal(w.listened.length, 3);
  assert.equal(w.handed[0].text, 'Wann fährt der Bus?');
  // Always: said in the end.
  w.heldFor = 100;
  say('Und der Zug?');
  w.pass(20_000);
  assert.equal(w.listened.length, 3 + 1 + 3);
  assert.equal(w.handed.length, 1);
  assert.equal(s.view().notice, 'send word: the credit is set aside');
});

test('whoTalksOnIsntListenedToAgain', () => {
  s.choose(0);
  w.heldFor = 100;
  say('Wann fährt der Bus?');
  w.pass(1800);
  assert.equal(w.listened.length, 1);
  s.partial('Und wann', 'de', '1.1', null);
  w.pass(1000);
  assert.equal(w.listened.length, 1, 'the words since then are what counts');
  assert.equal(s.view().notice, '');
});

test('aVoiceSinceTheRefusalSendsNothingAlsoBeforeItsWordsAreThere', () => {
  const sound = (ms, voice) => {
    s.audio(Buffer.alloc(ms * BYTES_PER_MS), ms * BYTES_PER_MS, voice, false);
    w.pass(ms);
  };
  s.choose(0);
  for (const refused of [1, 2]) {
    const said = refused === 1 ? 'Wann fährt der Bus?' : 'Bring bitte Brot mit.';
    w.sound = said + ' Over.';
    w.listened = [];
    w.heldFor = refused;
    sound(1000, true);
    s.partial(said + ' Hold on.', 'de', '1.1', null);
    for (let i = 0; i < 100 && w.listened.length < refused; i++) sound(100, false);
    for (let i = 0; i < 120; i++) sound(100, true); // He talks on, and its words come only after a pause.
    assert.equal(w.listened.length, refused, 'not asked again');
    assert.equal(w.handed.length, 0);
    assert.equal(s.view().notice, '');
    w.heldFor = 0;
    w.sound = 'Und wann der Zug? Over.';
    s.partial(said + ' Hold on. Und wann der Zug? Hold on.', 'de', '1.1', null);
    for (let i = 0; i < 40; i++) sound(100, false);
    assert.equal(w.handed.length, 1, 'what he says then is checked anew');
    w.handed.length = 0;
  }
  // Only a sound, no words: said in the end.
  w.listened = [];
  w.heldFor = 1;
  sound(1000, true);
  s.partial('Noch etwas. Hold on.', 'de', '1.1', null);
  for (let i = 0; i < 100 && !w.listened.length; i++) sound(100, false);
  sound(300, true);
  for (let i = 0; i < 80; i++) sound(100, false);
  w.sound = ''; // The line is finished, and what is listened to then has only the noise.
  s.line({ text: 'Noch etwas. Hold on.', lang: 'de', voice: '1.1', tr: null, startMs: 0, endMs: 1000 });
  for (let i = 0; i < 170; i++) sound(100, false);
  assert.equal(w.handed.length, 0);
  assert.equal(s.view().notice, 'send word: the credit is set aside');
});

for (const speaks of [false, true])
  test('whileAnAnswerIsReadAloudARefusedListen' + (speaks ? 'IsntAskedAgainOnceSomebodySpeaks' : 'IsAskedAgain'), () => {
    const sound = (ms, voice) => {
      s.audio(Buffer.alloc(ms * BYTES_PER_MS), ms * BYTES_PER_MS, voice, false);
      w.pass(ms);
    };
    s.choose(0);
    s.aloud(true);
    ask('Wie steht es?');
    w.pass(3000);
    const [sent, listened] = [w.handed.length, w.listened.length];
    w.sound = 'Ja. Over.';
    w.heldFor = 1;
    sound(1000, true); // One word: more than that would keep the answer from being read.
    s.line({ text: 'Ja.', lang: 'de', voice: '1.1', tr: null, startMs: 4000, endMs: 5000 });
    answer('rec-1', 1, 'Eine lange Antwort.');
    for (let i = 0; i < 100 && w.listened.length === listened; i++) sound(100, false);
    assert.ok(w.speaking);
    if (speaks) sound(300, true);
    for (let i = 0; i < 50; i++) sound(100, false);
    assert.equal(w.handed.length - sent, speaks ? 0 : 1);
  });

test('theSecondListenGetsTheLastSecondsOnceItIsQuiet', () => {
  s.choose(0);
  const voice = (ms) => {
    s.audio(Buffer.alloc(ms * BYTES_PER_MS), ms * BYTES_PER_MS, true, false);
    w.pass(ms);
  };
  for (let i = 0; i < 10; i++) voice(1000);
  s.partial('Schreib das auf', 'de', '1.1', null);
  // The live text is late: the voice goes on.
  for (let i = 0; i < 10; i++) voice(200);
  s.audio(Buffer.alloc(1200 * BYTES_PER_MS), 1200 * BYTES_PER_MS, false, false);
  w.pass(1200);
  assert.equal(w.listened.length, 0);
  s.audio(Buffer.alloc(400 * BYTES_PER_MS), 400 * BYTES_PER_MS, false, false);
  w.pass(400);
  assert.equal(w.listened.length, 1);
  const [from, to] = w.listened[0];
  assert.equal(to - from, 5500);
  assert.ok(to > 12_000 && to < 13_000, 'just after the last voice: ' + to);
});

test('wordsSaidAfterTheSendWordStay', () => {
  s.choose(0);
  w.sound = 'Schreib das auf. Over.';
  s.partial('Schreib das auf or', 'de', '1.1', null);
  w.pass(ChatSession.SEND_QUIET_MS + 100);
  assert.equal(w.handed.length, 0, 'it waits for the final text');
  s.partial('Schreib das auf or Warte, hold on.', 'de', '1.1', null);
  w.pass(3000);
  assert.equal(w.handed[0].text, 'Schreib das auf or Warte, hold on.');
});

test('aMessageHeardAgainAfterABreakIsNotSentTwice', () => {
  s.choose(0);
  say('Kauf Milch und Brot. Over.');
  w.pass(3000);
  assert.equal(w.handed.length, 1);
  const again = (text) => s.line({ text, lang: 'de', voice: '1.1', tr: null, startMs: 0, endMs: 1000 });
  w.ear.written = 0; // The new connection starts from there.
  s.partial('Kauf Milch und Brot over', 'de', '1.1', null);
  w.pass(3000);
  again('Kauf Milch und Brot. Over.');
  w.pass(5000);
  assert.equal(w.handed.length, 1);
  assert.equal(items().length, 2, 'it stays where you see it');
  again('Und Eier. Over.');
  w.pass(5000);
  assert.equal(w.handed.length, 2, 'words that were never sent go');
});

test('aMessageHeardAgainWithoutTimesIsNotSentTwice', () => {
  s.choose(0);
  say('Kauf Milch und Brot. Over.');
  w.pass(3000);
  s.back(true);
  w.pass(2000);
  w.ear.length += 5000;
  s.line({ text: 'Kauf Milch und Brot. Over.', lang: '', voice: '', tr: null, startMs: -1, endMs: -1 });
  w.pass(5000);
  assert.equal(w.handed.length, 1);
  say('Und Eier. Over.');
  w.pass(3000);
  assert.equal(w.handed.length, 2);
});

test('theSameMessageSaidAgainIsSentAgain', () => {
  s.choose(0);
  for (let n = 1; n <= 2; n++) {
    if (n === 2) s.back(true);
    say('Nächster Punkt. Over.');
    w.pass(3000);
    assert.equal(w.handed.length, n);
  }
});

test('theSoundOfTheLastMessageIsNotListenedToAgain', () => {
  s.choose(0);
  w.sound = 'Kauf Milch. Over.';
  say('Kauf Milch or');
  w.pass(3000);
  assert.equal(w.handed.length, 1);
  const handed = w.ear.length;
  w.sound = '';
  s.partial('Und vielleicht', 'de', '1.1', null); // A voice too quiet to be noticed.
  w.pass(5000);
  assert.ok(w.listened[1][0] >= handed);
});

test('anOverTheComputerReadAloudSendsNothing', () => {
  s.choose(0);
  s.aloud(true);
  ask('Wie steht es?');
  answer('rec-1', 1, 'The meeting is over.');
  w.pass(3000);
  w.sound = 'The meeting is over.';
  w.speaking(-1);
  s.partial('Mhm', 'de', '1.1', null);
  w.pass(5000);
  assert.equal(w.listened.length, 1, 'nor is what was sent already listened to');
  assert.equal(w.handed.length, 1);
});

test('noiseHoldsTheSecondListenOnlyForAMoment', () => {
  s.choose(0);
  say('Schreib das auf, ober');
  for (let i = 0; i < 40; i++) {
    s.audio(Buffer.alloc(200 * BYTES_PER_MS), 200 * BYTES_PER_MS, true, false);
    w.pass(200);
  }
  assert.equal(w.listened.length, 1);
  assert.ok(w.listened[0][0] < 1000 && w.listened[0][1] >= 1000, 'where the words were, not where the noise is');
});

test('aSecondListenThatFailsSendsNothingAndSaysSo', () => {
  s.choose(0);
  w.noSound = 'no connection';
  say('Schreib das auf, ober');
  w.pass(5000);
  assert.equal(w.handed.length, 0);
  assert.ok(s.view().notice.includes('no connection'));
  w.noSound = null;
  say('Und das auch.');
  w.pass(5000);
  assert.equal(s.view().notice, '', 'it works again');
});

test('noWordOfYoursIsLostWithASendWordMisheard', () => {
  s.choose(0);
  const sent = (sound, ...texts) => {
    const n = w.handed.length;
    w.sound = sound;
    texts.forEach((t) => say(t));
    w.pass(3000);
    return w.handed.length > n ? w.handed.at(-1).text : null;
  };
  assert.equal(sent('Schreib an Oliver. Over.', 'Schreib an Oliver. Oliver.'), 'Schreib an Oliver.');
  assert.equal(sent('Ruf Oliver an, ruf Oliver, over.', 'Ruf Oliver an, ruf Oliver'), 'Ruf Oliver an, ruf Oliver');
  assert.equal(sent('', 'Oliver. Over. Over.'), 'Oliver. Over.');
  assert.equal(sent('Das ist gut. Over.', 'Das ist gut.', 'Hold on.'), 'Das ist gut.', 'heard as a text of its own');
  assert.equal(sent('Ganz andere Worte. Over.', 'Das war der Plan ober'), 'Das war der Plan ober', 'nothing says where it begins: it stays');
  assert.equal(sent('Wer war das, Oliver? Over.', 'Wer war das, Oliver?'), 'Wer war das, Oliver?');
  assert.equal(sent('Over.', 'Or.'), null, 'says nothing by itself');
  assert.equal(sent('', 'Und der Zug? Over.'), 'Und der Zug?', "and isn't left in front of the next one");
});

test('whoGoesOnSpeakingAfterTheSendWordIsntSent', () => {
  s.choose(0);
  say('Das kostet zwanzig over');
  w.pass(500);
  s.partial('und dann', 'de', '1.1', null);
  w.pass(5000);
  assert.equal(w.handed.length, 0);
});

test('byItselfEverySoManyMinutesAndNothingWithoutWords', () => {
  s.choose(0);
  s.every(60);
  say('Die Besprechung beginnt.');
  w.pass(61_000);
  assert.equal(w.handed.length, 1);
  assert.ok(w.handed[0].auto);
  w.pass(300_000);
  assert.equal(w.handed.length, 1);
  s.choose(Chat.NOBODY);
  say('Das hört niemand.');
  w.pass(300_000);
  assert.equal(w.handed.length, 1, "with nobody chosen it's off");
  assert.equal(s.view().every, 0);
});

test('everyTenSecondsEachPartGoesOnceAndTheAnswersInBetweenAreReadAll', () => {
  s.choose(0);
  s.aloud(true);
  s.every(10);
  say('Erstens.');
  w.pass(10_500);
  say('Zweitens.');
  w.pass(10_500);
  assert.deepEqual(w.handed.map((x) => x.text), ['Erstens.', 'Zweitens.']);
  answer('rec-1', 1, 'Zum ersten.');
  answer('rec-2', 2, 'Zum zweiten.');
  w.pass(3000);
  w.speaking(-1);
  w.pass(3000);
  assert.deepEqual(w.spoken.map((x) => x.text), ['Zum ersten.', 'Zum zweiten.']);
  assert.deepEqual(items().map((i) => i.who === 'ASSISTANT' ? 'ANSWER' : i.request), ['rec-1', 'ANSWER', 'rec-2', 'ANSWER']);
  // In the middle of a sentence it waits a little for its end.
  s.partial('Und drittens', 'de', '1.1', null);
  w.pass(6000);
  assert.equal(w.handed.length, 2);
  w.pass(8_000);
  assert.equal(w.handed[2].text, 'Und drittens');
});

test('whatComesNextIsFetchedWhileTheSentenceBeforeIsRead', () => {
  s.choose(0);
  s.aloud(true);
  ask('Und?');
  for (let i = 1; i <= 4; i++) answer('rec-1', i, 'Satz ' + i + '.');
  w.pass(3000);
  assert.deepEqual(w.soon[w.soon.length - 1], ['Satz 2.', 'Satz 3.']);
  w.speaking(-1);
  assert.equal(w.spoken.length, 2, 'the next one follows at once');
  assert.deepEqual(w.soon[w.soon.length - 1], ['Satz 3.', 'Satz 4.']);
});

test('anAnswerIsReadIntoSilenceAndOnlyWithReadingOn', () => {
  s.choose(0);
  ask('Wie spät ist es?');
  answer('rec-1', 1, 'Zehn Uhr.');
  w.pass(5000);
  assert.equal(w.spoken.length, 0);
  s.aloud(true);
  w.pass(5000);
  assert.equal(w.spoken.length, 0, 'not what came before it was switched on');
  ask('Und wo?');
  assert.ok(w.handed[1].aloud);
  s.partial('mhm', 'de', '1.1', null);
  answer('rec-2', 2, 'In Hamburg.');
  w.pass(3000);
  assert.equal(w.spoken.length, 0, 'somebody speaks');
  s.partial('', '', '', null);
  w.pass(3000);
  assert.equal(w.spoken.length, 1);
  assert.ok(s.view().speaking);
  w.speaking(-1);
  assert.deepEqual(w.heard, [2]);
  assert.ok(!s.view().speaking);
});

test('twoWordsStopItAndTheAssistantIsToldWhatWasHeard', () => {
  s.choose(0);
  s.aloud(true);
  ask('Erzähl.');
  answer('rec-1', 7, 'Also, das ist eine lange Geschichte.');
  w.pass(3000);
  w.cutAt = 5;
  s.partial('hm', 'de', '1.1', null);
  assert.ok(s.view().speaking, "a sound of agreement doesn't");
  s.partial('hm warte mal kurz', 'de', '1.1', null);
  assert.ok(!s.view().speaking);
  ask('Warte mal kurz.');
  assert.deepEqual(w.handed[1].missed, [{ from: 0, number: 7, upTo: 'Also,' }]);
  assert.equal(items().find((i) => i.who === 'ASSISTANT').heard, Chat.PART);
  assert.deepEqual(told('Danke.'), [], 'told once');
});

test('anAnswerYouTalkedOverIsntOfferedAnyMore', () => {
  s.choose(0);
  s.aloud(true);
  const offered = () => items().filter((i) => i.who === 'ASSISTANT' && i.fresh).map((i) => i.text);
  ask('Erzähl.');
  answer('rec-1', 7, 'Also, das ist eine lange Geschichte.');
  w.pass(3000);
  w.cutAt = 5;
  assert.deepEqual(offered(), ['Also, das ist eine lange Geschichte.']);
  s.partial('warte mal kurz', 'de', '1.1', null);
  assert.deepEqual(offered(), [], 'talked over');
  ask('Warte mal kurz.');
  s.partial('und noch etwas', 'de', '1.1', null);
  answer('rec-2', 8, 'Gut.');
  w.pass(3000);
  assert.deepEqual(offered(), [], 'came while you were talking');
  assert.deepEqual(told('Und noch etwas.').map((m) => m.number), [8], 'the assistant knows');
  s.aloud(false);
  answer('rec-3', 9, 'Bitte.');
  assert.deepEqual(offered(), ['Bitte.'], 'without reading aloud it is');
});

test('anAnswerThatStoppedForAnotherReasonIsStillOffered', () => {
  s.choose(0);
  s.aloud(true);
  const fresh = () => items().find((i) => i.who === 'ASSISTANT').fresh;
  ask('Erzähl.');
  answer('rec-1', 7, 'Also, das ist eine lange Geschichte.');
  w.pass(3000);
  w.cutAt = 5;
  s.aloud(false);
  assert.equal(items().find((i) => i.who === 'ASSISTANT').heard, Chat.PART);
  assert.ok(fresh(), 'reading aloud was switched off');
});

test('whatNeverFoundSilenceIsNotReadLater', () => {
  s.choose(0);
  s.aloud(true);
  ask('Erzähl.');
  answer('rec-1', 7, 'Also.');
  for (let i = 0; i < 40; i++) {
    s.partial('ja' + i, 'de', '1.1', null);
    w.pass(1000);
  }
  s.partial('', '', '', null);
  w.pass(5000);
  assert.equal(w.spoken.length, 0);
  assert.deepEqual(told('Weiter.'), [{ from: 0, number: 7, upTo: '' }]);
});

test('aLongAnswerThatCameAtOnceIsReadToItsEnd', () => {
  s.choose(0);
  s.aloud(true);
  ask('Erzähl.');
  for (let i = 1; i <= 8; i++) answer('rec-1', i, 'Satz ' + i + '.');
  w.pass(2000);
  for (let i = 1; i <= 8; i++) {
    assert.equal(w.spoken.length, i, 'sentence ' + i);
    w.pass(7000);
    w.speaking(-1);
  }
  assert.deepEqual(w.heard, [1, 2, 3, 4, 5, 6, 7, 8]);
  assert.deepEqual(told('Danke.'), []);
});

test('noiseHoldsAnAnswerOnlyUntilItsClearThatItIsNoise', () => {
  s.choose(0);
  s.aloud(true);
  ask('Wie lange noch?');
  w.pass(5000);
  noise(500);
  answer('rec-1', 1, 'Zehn Minuten.');
  noise(1500);
  assert.equal(w.spoken.length, 0, 'words could still come of it');
  noise(3000);
  assert.equal(w.spoken.length, 1, "drums don't keep it from being read");
  noise(3000);
  assert.ok(s.view().speaking, 'nor stop it');
  answer('rec-1', 2, 'Vielleicht elf.');
  w.speaking(-1);
  noise(400);
  assert.equal(w.spoken.length, 2, 'nor hold the next part');
});

function answerIsRead() {
  s.choose(0);
  s.aloud(true);
  ask('Wo treffen wir uns?');
  answer('rec-1', 1, 'Am Rudolfplatz um acht.');
  w.pass(3000);
  assert.ok(s.view().speaking);
}

test('aVoicePausesAnAnswerAndWordsThatComeLateStopIt', () => {
  answerIsRead();
  noise(300);
  assert.ok(w.soft, 'quieter as soon as a voice begins');
  w.pass(100); // Speech has gaps between its syllables.
  noise(100);
  assert.ok(!w.silent, 'not yet');
  noise(200);
  assert.ok(w.silent);
  assert.equal(items().at(-1).heard, '', 'it may go on yet');
  for (let i = 0; i < 9; i++) {
    noise(400);
    w.pass(600);
  }
  assert.ok(w.silent, 'while somebody speaks it stays silent, however late the words are');
  w.cutAt = 9;
  say('Nein, lieber am Neumarkt.');
  assert.ok(!s.view().speaking);
  assert.ok(!w.silent, 'the next answer is heard');
  assert.deepEqual(told('Um neun.'), [{ from: 0, number: 1, upTo: 'Am Rudolf' }]);
});

test('aShortVoiceOnlyMakesAnAnswerQuieterForAMoment', () => {
  answerIsRead();
  noise(300);
  assert.ok(w.soft);
  for (let i = 0; i < 8; i++) (s.audio(Buffer.alloc(3200), 3200, false, false), w.pass(100));
  assert.ok(!w.soft);
  assert.ok(!w.silent);
  noise(300);
  assert.ok(w.soft, 'again the next time');
  w.speaking(-1);
  assert.ok(!w.soft, 'the next answer is as loud as usual');
});

test('withoutWordsAPausedAnswerGoesOnAndIsntPausedAgain', () => {
  answerIsRead();
  noise(1200);
  assert.ok(w.silent);
  w.pass(2600);
  assert.ok(w.silent, 'words could still come');
  w.pass(700);
  assert.ok(!w.silent);
  noise(3000);
  assert.ok(!w.silent, "a television can't chop it up");
  assert.ok(!w.soft, 'nor keep it quiet to its end');
  assert.ok(s.view().speaking);
  w.speaking(-1);
  assert.deepEqual(w.heard, [1]);
  w.pass(5000);
  ask('Und wann?');
  answer('rec-2', 2, 'Um acht.');
  w.pass(3000);
  noise(1200);
  assert.ok(w.silent, 'the next answer can be paused');
});

test('endlessNoiseHoldsAPausedAnswerFor20SecondsAtMost', () => {
  answerIsRead();
  noise(20_000);
  assert.ok(w.silent);
  noise(1500);
  assert.ok(!w.silent);
});

test('withoutAConnectionAPausedAnswerWaitsForQuiet', () => {
  answerIsRead();
  w.ear.state = 'RETRYING';
  noise(25_000);
  assert.ok(w.silent, "it can't be known that there are no words");
  w.pass(3200);
  assert.ok(!w.silent);
});

test('nothingNewIsReadWhileAnAnswerIsPaused', () => {
  answerIsRead();
  answer('rec-1', 2, 'Am Brunnen.');
  noise(1200);
  w.speaking(-1); // Its last sound was out already.
  w.pass(2000);
  assert.equal(w.spoken.length, 1);
  w.pass(1500);
  assert.equal(w.spoken.length, 2);
  assert.ok(!w.silent);
});

test('wordsEndThePauseAlsoWhenThePartHasEndedMeanwhile', () => {
  answerIsRead();
  answer('rec-1', 2, 'Am Brunnen.');
  noise(1200);
  w.speaking(-1);
  assert.deepEqual(told('Nein, lieber am Neumarkt.'), [{ from: 0, number: 2, upTo: '' }]);
  assert.ok(!w.silent);
});

test('aVoiceThatCantPauseReadsOnToTheEndOfTheAnswer', () => {
  w.canPause = false;
  answerIsRead();
  answer('rec-1', 2, 'Am Brunnen.');
  noise(1200); // Also its own echo.
  w.speaking(-1);
  assert.equal(w.spoken.length, 2);
  const before = items().length;
  say('Am Rudolfplatz um acht.');
  assert.ok(s.view().speaking, 'its echo stops nothing');
  assert.equal(items().length, before, 'nor is it taken for yours');
});

test('scatteredClicksDontPauseAnAnswer', () => {
  answerIsRead();
  for (let i = 0; i < 40; i++) {
    noise(100);
    w.pass(500);
  }
  assert.ok(!w.silent);
});

test('stoppingWhileAnAnswerIsPausedLeavesNothingPaused', () => {
  answerIsRead();
  noise(1200);
  s.stop();
  assert.ok(!w.silent);
  assert.ok(!s.view().speaking);
});

test('itsOwnVoiceIsntTakenForSomebodys', () => {
  s.choose(0);
  s.aloud(true);
  ask('Wo treffen wir uns?');
  answer('rec-1', 1, 'Ihr trefft euch am Rudolfplatz um acht.');
  w.pass(3000);
  assert.ok(s.view().speaking);
  say('trefft euch am Rudolfplatz', '1.2', 'de', null);
  assert.ok(s.view().speaking);
  assert.equal(items().length, 2);
});

/** An answer is being read; heard: what the microphone brings meanwhile. */
function readingOver(heard, read = 'The blue bicycle is ready, and you can pick it up at the shop on Friday.') {
  begin(false, 'en');
  s.choose(0);
  s.aloud(true);
  ask('What is new?');
  answer('rec-1', 1, read);
  w.pass(3000);
  assert.ok(s.view().speaking);
  s.partial(heard, 'en', '1.1', null);
}

test('yourWordsStopItAlsoWhenTheyOccurInWhatIsRead', () => {
  for (const heard of ['is it ready on Friday', 'can you pick it up', 'you can pick it up at the shop no no', 'no no the blue bicycle is ready']) {
    readingOver(heard);
    assert.ok(!s.view().speaking, heard);
    say(heard);
    assert.equal(items().at(-1).text, heard, 'the words that stopped the answer are written down');
  }
});

test('itsOwnVoiceHeardALittleWrongDoesntStopIt', () => {
  for (const heard of ['the blue bicycle is ready and you can', 'the blue icicle is ready and you can pick it up', 'you can pick it up at a shop on Friday']) {
    readingOver(heard);
    assert.ok(s.view().speaking, heard);
  }
});

test('itsOwnVoiceDoesntStopItWithHalfAWordOrANumberWrittenOtherwise', () => {
  const cases = [
    ['you can pick it up at a sh', 'The blue bicycle is ready, and you can pick it up at the shop on Friday.', true],
    ['the new version for your phone is five point six point three and the old one stays', 'The new version for your phone is 5.6.3 and the old one stays there for a while.'],
    ['the lamp costs about twenty five euros in the shop on the corner', 'The lamp costs about 25 € in the shop on the corner of the street.', true],
  ];
  for (const [heard, read, goesOn] of cases) {
    readingOver(heard, read);
    if (goesOn) assert.ok(s.view().speaking, heard);
    if (heard === cases[0][0]) continue; // half a word is only in live text
    s.line({ text: heard, lang: 'en', voice: '', tr: null, startMs: 0, endMs: 1000 });
    assert.equal(items().length, 2, 'not written down as yours: ' + heard);
  }
});

test('noAnswerStartsWhileTheSentSoundMayHideThatYouBegin', () => {
  s.choose(0);
  s.aloud(true);
  over('Wann fährt der Bus?');
  s.sent('rec-1', 'THERE', '');
  answer('rec-1', 1, 'Um acht.');
  noise(1000);
  assert.equal(w.spoken.length, 0);
});

test('severalVoicesAreSeveralPeople', () => {
  say('Hallo zusammen, schön dass ihr da seid.');
  say('Danke für die Einladung, wir freuen uns.', '1.2', 'de', null);
  say('Setzt euch.');
  assert.equal(all(), 'Me: Hallo zusammen, schön dass ihr da seid.\n\nPerson 2: Danke für die Einladung, wir freuen uns.\n\nMe: Setzt euch.');
  s.choose(0);
  s.send();
  w.pass(2000);
  assert.ok(w.handed[0].several);
  assert.ok(w.handed[0].text.startsWith('Me: Hallo'));
});

/** One second of speech, by the computer or into the microphone. Its line comes a second later and, as from ElevenLabs, without times. */
function untimed(text, byComputer) {
  for (const [voice, phone] of [[true, byComputer], [false, false]]) {
    for (let i = 0; i < 50; i++) s.audio(Buffer.alloc(20 * BYTES_PER_MS), 20 * BYTES_PER_MS, voice, phone);
    w.pass(1000);
  }
  w.ear.written = w.ear.length;
  s.line({ text, lang: 'de', voice: '', tr: null, startMs: -1, endMs: -1 });
}

test('whatTheComputerPlaysIsSomebodyElseAlsoWithoutTimes', () => {
  s.phone(true);
  s.choose(0);
  untimed('Hallo, hört ihr mich?', true);
  untimed('Ja, sehr gut.', false);
  untimed('Dann fangen wir an.', true);
  s.send();
  w.pass(2000);
  assert.equal(w.handed[0].text, 'Person 2: Hallo, hört ihr mich?\n\nMe: Ja, sehr gut.\n\nPerson 2: Dann fangen wir an.');
  assert.ok(w.handed[0].several);
});

test('withTwoLanguagesEachIsTranslatedIntoTheOther', () => {
  s = session(true);
  assert.deepEqual(w.want(), { into: 'de', theirs: '', voices: false });
  say('¿Dónde está la estación?', '1.1', 'es', 'Wo ist der Bahnhof?');
  assert.equal(items()[0].who, 'OTHER', 'the other person, though the first voice');
  assert.equal(items()[0].tr, 'Wo ist der Bahnhof?');
  assert.equal(w.ear.renewed, 0);
  w.translation = 'Todo recto.';
  say('Geradeaus.', '1.2', 'de', null);
  assert.deepEqual(w.want(), { into: 'de', theirs: 'es', voices: false });
  assert.equal(w.ear.renewed, 1);
  assert.deepEqual(w.translated, ['de>es Geradeaus.']);
  assert.equal(items()[1].tr, 'Todo recto.');
  assert.equal(items()[1].who, 'ME');
});

test('aTranslationThatFailsIsShownAndCanBeAskedAgain', () => {
  s = session(true);
  w.translation = null;
  say('Where is the station?', '1.1', 'en', null);
  assert.equal(items()[0].trFailed, 'no credit');
  w.translation = 'Wo ist der Bahnhof?';
  s.translateAgain(items()[0].id);
  assert.equal(items()[0].tr, 'Wo ist der Bahnhof?');
  assert.equal(items()[0].trFailed, '');
});

test('soundWithoutALiveServiceIsMarkedAndWrittenDownFromTheRecording', () => {
  say('Davor.');
  s.lost(1000, 61_000);
  assert.equal(items()[1].who, 'GAP');
  w.better = 'Dazwischen.';
  s.lost(61_000, 70_000);
  assert.equal(items()[2].text, 'Dazwischen.');
  assert.equal(items()[1].who, 'GAP');
});

test('stoppedWithoutAConnectionTheRestIsAGapAndNothingGoesByItself', () => {
  s.choose(0);
  say('Hallo.');
  w.ear.state = 'RETRYING';
  s.audio(Buffer.alloc(9000 * BYTES_PER_MS), 9000 * BYTES_PER_MS, true, false);
  s.send();
  w.pass(20_000);
  assert.equal(w.handed.length, 0, 'it waits for the connection');
  s.stop();
  assert.ok(w.over);
  const gap = items()[1];
  assert.equal(gap.who, 'GAP');
  assert.equal(gap.from, 1000);
  assert.equal(gap.to, 10_000);
  assert.ok(w.ear.closed);
});

test('backOnlineWhatWasSentMeanwhileGoes', () => {
  s.choose(0);
  say('Hallo.');
  w.ear.state = 'RETRYING';
  s.audio(Buffer.alloc(3000 * BYTES_PER_MS), 3000 * BYTES_PER_MS, true, false);
  s.send();
  w.pass(20_000);
  w.ear.state = 'OPEN';
  s.state('OPEN', '', '');
  w.ear.written = w.ear.length;
  s.line({ text: 'Ich bin im Tunnel.', lang: 'de', voice: '2.1', tr: null, startMs: 1000, endMs: 4000 });
  w.pass(5000);
  assert.equal(w.handed[0].text, 'Hallo. Ich bin im Tunnel.');
});

test('stopWaitsForTheLastWordsButNotForever', () => {
  say('Eins.');
  s.stop();
  assert.equal(w.ear.drained, 1);
  assert.ok(!w.over);
  s.line({ text: 'Zwei.', lang: 'de', voice: '1.1', tr: null, startMs: 1000, endMs: 1500 });
  s.drained(true);
  assert.ok(w.over);
  assert.equal(all(), 'Eins. Zwei.');
});

test('stopEndsWhenTheServiceSaysNothing', () => {
  say('Eins.');
  s.stop();
  w.pass(ChatSession.END_MS + 1);
  assert.ok(w.over);
});

test('anAnswerStandsBehindItsMessageAndMarksIt', () => {
  s.choose(0);
  ask('Frage eins.');
  s.sent('rec-1', 'THERE', '');
  say('Ich rede weiter.');
  s.answer('rec-1', 0, 1, 'Antwort,', false, true);
  s.answer('rec-1', 0, 2, 'zweiter Teil.', false, false);
  s.answer('rec-1', 0, 2, 'zweiter Teil.', false, false);
  assert.equal(all(), 'Me: Frage eins.\n\nAssistant: Antwort, zweiter Teil.\n\nMe: Ich rede weiter.');
  assert.equal(items()[0].sent, 'ANSWERED');
  s.sent('rec-1', 'THERE', '');
  assert.equal(items()[0].sent, 'ANSWERED');
});

function over(text) {
  say(text + ' Over.');
  w.pass(3000);
}

test('aSoundSaysOnceThatWhatYouEndedWithTheSendWordIsThere', () => {
  s.choose(0);
  over('Wann fährt der Bus?');
  s.sent('rec-1', 'SENDING', 'no connection');
  assert.deepEqual([w.handed.length, w.sounds], [1, 0], 'on its way');
  s.sent('rec-1', 'THERE', 'not reached');
  assert.equal(w.sounds, 0, 'the assistant waits');
  s.sent('rec-1', 'THERE', '');
  s.sent('rec-1', 'THERE', '');
  answer('rec-1', 1, 'Um acht.');
  assert.equal(w.sounds, 1);
  over('Und der Zug?');
  answer('rec-2', 2, 'Um neun.');
  assert.equal(w.sounds, 2, 'its answer came first');
});

test('noSoundForSendFailuresAndAfterStop', () => {
  s.choose(0);
  ask('Mit dem Knopf.');
  s.sent('rec-1', 'THERE', '');
  over('Das geht schief.');
  s.sent('rec-2', 'FAILED', 'refused');
  over('Und das Letzte.');
  s.stop();
  s.sent('rec-3', 'THERE', '');
  assert.deepEqual([w.handed.length, w.sounds], [3, 0]);
});

test('noSentSoundOnceYouHaveGoneOnTalking', () => {
  s.choose(0);
  over('Wann fährt der Bus?');
  say('Und noch etwas.');
  s.sent('rec-1', 'THERE', '');
  assert.equal(w.sounds, 0);
});

test('theBuiltInAssistantHasItAtOnce', () => {
  s.choose(BUILT_IN);
  over('Schreib eine Mail.');
  assert.equal(w.sounds, 1);
});

const lineIs = (state) => s.state(state, state === 'OPEN' ? '' : 'offline', '');

const inACall = () => (s.choose(0), s.aloud(true));

test('inACallASoundSaysThatNothingIsWrittenDownAndWhenItIsAgain', () => {
  inACall();
  lineIs('RETRYING');
  w.pass(2900);
  assert.deepEqual(w.tones, []);
  w.pass(200);
  lineIs('RETRYING');
  w.pass(60_000);
  assert.deepEqual(w.tones, ['LOST'], 'once, however long it takes');
  lineIs('OPEN');
  w.pass(1000);
  assert.deepEqual(w.tones, ['LOST'], 'a connection alone writes nothing down');
  say('Da bin ich wieder.');
  assert.deepEqual(w.tones, ['LOST', 'BACK']);
  lineIs('REFUSED');
  w.pass(3500);
  assert.deepEqual(w.tones, ['LOST', 'BACK', 'LOST']);
});

test('whenNobodySpeaksAConnectionThatHoldsIsBack', () => {
  inACall();
  lineIs('RETRYING');
  w.pass(4000);
  lineIs('OPEN');
  w.pass(7000);
  assert.deepEqual(w.tones, ['LOST', 'BACK']);
});

test('aServiceThatConnectsButWritesNothingIsLostOnceAndNeverBack', () => {
  inACall();
  for (let i = 0; i < 10; i++) {
    lineIs('OPEN');
    w.pass(5000);
    lineIs('RETRYING');
    w.pass(2000);
  }
  assert.deepEqual(w.tones, ['LOST']);
});

test('aBreakFromBeforeTheCallIsSaidInIt', () => {
  lineIs('RETRYING');
  w.pass(10_000);
  assert.deepEqual(w.tones, []);
  inACall();
  w.pass(600);
  assert.deepEqual(w.tones, ['LOST']);
});

test('breaksThatAreOverSoonMakeNoSound', () => {
  inACall();
  for (let i = 0; i < 5; i++) {
    lineIs('RETRYING');
    w.pass(1000);
    lineIs('OPEN');
    w.pass(10_000);
  }
  assert.deepEqual(w.tones, []);
});

test('withoutReadingAloudABreakMakesNoSound', () => {
  s.choose(0);
  lineIs('RETRYING');
  w.pass(5000);
  lineIs('OPEN');
  w.pass(10_000);
  assert.deepEqual(w.tones, []);
});

test('theSentSoundIsNotSomebodySpeaking', () => {
  s.choose(0);
  s.aloud(true);
  over('Wann fährt der Bus?');
  s.sent('rec-1', 'THERE', '');
  noise(200);
  answer('rec-1', 1, 'Um acht.');
  w.pass(300);
  assert.equal(w.spoken.length, 1);
});

test('aChatIsKeptAsItWas', () => {
  s = session(true);
  say('¿Dónde está?', '1.1', 'es', 'Wo ist es?');
  s.lost(1000, 2000);
  s.choose(1);
  s.send();
  w.pass(3000);
  s.answer('rec-1', 1, 4, 'Da.', true, false);
  const kept = JSON.stringify(s.view().chat.json());
  assert.equal(JSON.stringify(Chat.from(JSON.parse(kept)).json()), kept);
});

test('twoAssistantsCountTheirAnswersEachForItself', () => {
  begin(false, 'en');
  s.start();
  s.choose(0);
  s.line(rl('ask the first one something', 'en'));
  s.send();
  s.answer(w.handed[0].request, 0, 5, 'Answer of the first', false, false);
  s.choose(Chat.NOBODY);
  s.choose(1);
  s.line(rl('ask the second one something', 'en'));
  s.send();
  s.answer(w.handed[1].request, 1, 5, 'Answer of the second', false, false);
  assert.ok(all().includes('Answer of the second'), all());
});

test('withoutAConnectionAnySoundHoldsReadingAloud', () => {
  begin(false, 'en');
  s.start();
  s.choose(0);
  s.aloud(true);
  s.line(rl('what is the plan', 'en'));
  s.send();
  w.ear.state = 'RETRYING';
  s.state('RETRYING', 'offline', '');
  const b = Buffer.alloc(640), from = w.now;
  let told = false;
  while (w.now < from + 15_000) {
    s.audio(b, 640, true, false);
    w.pass(20);
    if (!told && w.now - from > 5000) { told = true; s.answer(w.handed[0].request, 0, 1, 'The plan is this.', false, false); }
  }
  assert.equal(w.spoken.length, 0, 'reads aloud while someone talks without a pause');
});

test('theNewestAnswerIsTheLastWhenYouAskAgain', () => {
  const c = new Chat();
  const me = new Item();
  me.text = 'Tell him I come at four';
  me.request = 'r-1';
  me.sent = 'SENDING';
  c.add(me);
  assert.equal(c.awaited().text, 'Tell him I come at four');
  ChatSession.put(c, 'r-1', 0, 1, 'First', false, '', false, 1);
  assert.equal(c.awaited(), null);
  me.request = 'r-2';
  ChatSession.put(c, 'r-2', 1, 1, 'Second', false, '', false, 2);
  assert.equal(c.last().text, 'Second');
  me.trWaits = true;
  assert.ok(Chat.from(c.json()).items[0].trWaits, 'a translation on its way is still awaited after the app was closed');
});

test('shortWordsAtTheEndAreLeftForTheRecordingToo', () => {
  say('Eins.');
  s.audio(Buffer.alloc(300 * 32), 300 * 32, true, false);
  s.partial('ja', 'de', '1.1', null);
  s.stop();
  s.drained(false);
  assert.equal(items()[1].who, 'GAP');
  assert.equal(items()[1].to - items()[1].from, 300);
});

// ------------------------------------------------------------------ speech written down in pieces: its words come at a pause, all at once

test('theSendWordCountsFromTheWordItselfWhenTheServiceSaysHowFarItHeard', () => {
  s.choose(0);
  w.ear.quiet = 700;
  s.partial('Schick das ab, over.', '', '', null);
  w.pass(700);
  w.ear.quiet = 1500;
  assert.deepEqual(w.judged, []);
  w.pass(150);
  assert.equal(w.judged.length, 1, '0.8 s after its text came, 1.5 s after it was said');
});

test('whoGoesOnBehindTheSendWordIsntSentThoughTheWordsAreNotThereYet', () => {
  s.choose(0);
  w.ear.quiet = 700;
  s.partial('Bis die Show over', '', '', null);
  w.pass(3000);
  assert.deepEqual(w.judged, []);
  assert.ok(w.ear.hurried > 0, 'it asks for them');
  s.partial('Bis die Show over ist und dann', '', '', null);
  w.ear.quiet = 2000;
  w.pass(3000);
  assert.deepEqual(w.judged, []);
  assert.deepEqual(w.handed, []);
});

test('sendWaitsForWordsThatTakeLonger', () => {
  s.choose(0);
  w.ear.takes = 23_000;
  noise(1000);
  s.partial('Der Anfang', '', '', null);
  s.send();
  w.pass(5000);
  assert.deepEqual(w.handed, []);
  s.line({ text: 'Der Anfang', lang: '', voice: '', tr: null, startMs: 0, endMs: 200 });
  w.pass(30_000);
  assert.deepEqual(w.handed, [], 'the rest is on its way');
  w.ear.written = 1000;
  s.line({ text: 'und das Ende.', lang: '', voice: '', tr: null, startMs: 200, endMs: 1000 });
  w.pass(10);
  assert.equal(w.handed[0].text, 'Der Anfang und das Ende.');
});

// Each press has its own words to wait for: the time of an earlier one says nothing about them.
test('anEarlierSendDoesntEndTheWaitOfALaterOne', () => {
  s.choose(0);
  noise(1000);
  s.partial('Erstens', '', '', null);
  s.send();
  w.pass(1000);
  s.line({ text: 'Erstens.', lang: '', voice: '', tr: null, startMs: 0, endMs: 1000 });
  assert.equal(w.handed.length, 1);
  noise(1000);
  s.send();
  w.pass(600); // The first one's time is up; no word of the second is there yet.
  s.partial('Zweitens', '', '', null);
  w.pass(1000);
  assert.equal(w.handed[1].text, 'Zweitens');
});

test('stoppedWhileWordsAreFetchedWhatIsThereStays', () => {
  w.ear.takes = 23_000;
  noise(3000);
  w.ear.to = 2000;
  s.partial('Das steht schon da', '', '', null);
  s.late('offline', 'no answer');
  s.stop();
  w.pass(7000);
  const [there, gap] = s.view().chat.items;
  assert.equal(there.text, 'Das steht schon da');
  assert.deepEqual([gap.who, gap.from, gap.to], ['GAP', 2000, 3000]);
});

// The words of the last answer's end come seconds after it was read.
test('anAnswerHeardAgainIsLeftOutHoweverLateItsWordsCome', () => {
  s.choose(0);
  s.aloud(true);
  ask('Frage?');
  w.pass(2000);
  answer('rec-1', 1, 'Der lange Bericht ist over');
  w.pass(1500);
  assert.equal(w.spoken.length, 1);
  noise(1000);
  w.ear.takes = 23_000;
  w.ear.to = w.ear.length;
  w.ear.quiet = 0;
  w.speaking(-1);
  for (let i = 0; i < 50; i++) (s.audio(Buffer.alloc(3200), 3200, false, false), w.pass(100));
  s.partial('Der lange Bericht ist over', '', '', null);
  w.pass(5000);
  assert.equal(w.handed.length, 1);
  assert.equal(s.unsentText(), '');
});

test('whileTheConnectionIsBrokenNobodyKnowsWhetherTheSendWordCameLast', () => {
  s.choose(0);
  noise(1000);
  w.ear.quiet = 700;
  s.line({ text: 'Schick das over', lang: '', voice: '', tr: null, startMs: 0, endMs: 1000 });
  Object.assign(w.ear, { quiet: 0, state: 'RETRYING' });
  s.state('RETRYING', 'offline', '');
  w.pass(5000);
  assert.deepEqual(w.handed, []);
  assert.deepEqual(w.judged, []);
  Object.assign(w.ear, { quiet: -1, state: 'OPEN' }); // Another service takes over, which doesn't say.
  s.state('OPEN', '', '');
  w.pass(500);
  assert.deepEqual(w.judged, []);
  s.line({ text: 'da drüben hin.', lang: '', voice: '', tr: null, startMs: 1000, endMs: 2000 });
  w.pass(5000);
  assert.deepEqual(w.handed, []);
});

test('aVoiceOverAnAnswerAsksForItsWords', () => {
  s.choose(0);
  s.aloud(true);
  ask('Frage?');
  w.pass(2000);
  answer('rec-1', 1, 'Eine lange Antwort.');
  w.pass(1500);
  assert.equal(w.spoken.length, 1);
  const before = w.ear.hurried;
  noise(1300);
  assert.ok(w.ear.hurried > before);
  w.pass(3500);
  assert.ok(!w.silent, 'no words came');
  const again = w.ear.hurried;
  noise(1300);
  assert.ok(!w.silent, 'paused only once');
  assert.ok(w.ear.hurried > again, 'but asked for the words each time');
});

test('aSoftVoiceAsksForItsWordsButOnlyOneCloseByPausesAnAnswer', () => {
  answerIsRead();
  const before = w.ear.hurried;
  const soft = (ms) => {
    for (let i = 0; i < ms; i += 100) (s.audio(Buffer.alloc(3200), 3200, true, false, true, false), w.pass(100));
  };
  soft(2000);
  assert.ok(!w.soft && !w.silent);
  assert.equal(w.ear.hurried, before + 1);
  noise(600);
  assert.ok(w.silent, 'somebody close by, over it');
});

test('aSoftVoiceHoldsBackAnAnswerThatWaits', () => {
  s.choose(0);
  s.aloud(true);
  ask('Frage?');
  w.pass(2000);
  for (let i = 0; i < 20; i++) {
    s.audio(Buffer.alloc(3200), 3200, true, false, true, false);
    w.pass(100);
    if (i === 3) answer('rec-1', 1, 'Eine Antwort.');
  }
  assert.equal(w.spoken.length, 0);
  w.pass(3000);
  assert.equal(w.spoken.length, 1);
});

test('aPausedAnswerWaitsForWordsThatAreOnTheirWay', () => {
  answerIsRead();
  w.ear.takes = 23_000;
  w.ear.to = w.ear.length;
  noise(600);
  assert.ok(w.silent);
  for (let i = 0; i < 80; i++) (s.audio(Buffer.alloc(3200), 3200, false, false), w.pass(100));
  assert.ok(w.silent, 'what was heard is not known yet');
  w.ear.to = w.ear.length;
  w.pass(300);
  assert.ok(!w.silent, 'no words');
});

test('aWordStillOpenLongAfterItWasSaidDoesntHoldAnAnswer', () => {
  s.choose(0);
  s.aloud(true);
  ask('Frage?');
  w.pass(2000);
  Object.assign(w.ear, { takes: 23_000, quiet: 300 });
  w.ear.to = w.ear.length;
  s.partial('Hm', '', '', null);
  answer('rec-1', 1, 'Eine Antwort.');
  w.pass(300);
  assert.equal(w.ear.apart, 0, 'it may go on');
  w.ear.quiet = 1500;
  w.pass(300);
  assert.ok(w.ear.apart > 0);
});

test('withTheComputersSoundAnotherServiceTakesOverWhenTheChosenOneLeavesVoicesToIt', () => {
  s.phone(true);
  assert.equal(w.ear.renewed, 0);
  s.phone(false);
  w.elsewhere = true;
  s.phone(true);
  assert.equal(w.want().voices, true);
  assert.equal(w.ear.renewed, 1);
  s.phone(true);
  assert.equal(w.ear.renewed, 1, 'nothing changed');
  s.phone(false);
  assert.equal(w.ear.renewed, 2);
});

// ---------------------------------------------------------------- while the screen is recorded
// What is said then belongs to the recording of the screen: it goes when you send that, and never by itself.

const video = (ms = 60_000) => ({ id: 'v', ms, from: 0 });

test('whatIsSaidWhileTheScreenIsRecordedGoesNowhereByItself', () => {
  s.choose(0);
  say('Before it.');
  s.screenBegins('v');
  say('Here, this one, over.');
  w.pass(60_000);
  assert.deepEqual(w.handed, [], 'the send word sends nothing of it');
  s.send();
  w.pass(10);
  assert.deepEqual(w.handed.map((t) => t.text), ['Before it.'], 'Send takes what was said before');
  s.every(30);
  say('And this.');
  w.pass(120_000);
  assert.equal(w.handed.length, 1, 'nor does the clock');
  s.screenEnds('v');
  w.pass(120_000);
  s.stop();
  s.drained(true);
  w.pass(60_000);
  assert.equal(w.handed.length, 1, 'nor Stop');
  assert.deepEqual(items().filter((i) => i.held).map((i) => i.text), ['Here, this one, over.', 'And this.']);
});

test('anOverSaidWhileTheScreenIsRecordedDoesntSendWhatWasSaidBefore', () => {
  s.choose(0);
  w.sound = 'I have two questions.';
  say('I have two questions.');
  w.pass(5000);
  s.screenBegins('v');
  w.sound = 'And it stays there until the show is over.';
  say('And it stays there until the show is over.');
  w.pass(5000);
  s.screenEnds('v');
  w.pass(60_000);
  assert.deepEqual(w.handed, [], 'also once the recording is over');
  w.sound = 'That was it. Over.';
  w.pass(5000);
  say('That was it, over.');
  w.pass(5000);
  assert.equal(w.handed.length, 1, 'the next one does');
  assert.match(w.handed[0].text, /^I have two questions\. That was it/);
});

for (const [how, live] of [['written', 'This one is done, over.'], ['misheard', 'This one is done, or']])
  test(`anOverSaidJustBeforeTheScreenIsRecordedStillSends, ${how}`, () => {
    s.choose(0);
    w.sound = 'This one is done. Over.';
    say(live);
    w.pass(300);
    s.screenBegins('v');
    for (let i = 0; i < 6; i++) say('Now look at this.');
    w.pass(5000);
    assert.equal(w.handed.length, 1);
    assert.match(w.handed[0].text, /^This one is done/);
    assert.doesNotMatch(w.handed[0].text, /over|look/i);
    assert.ok(w.listened.every(([, to]) => to <= 1300), 'nothing of the recording is listened to for it');
    s.screenEnds('v');
    w.pass(60_000);
    assert.equal(w.handed.length, 1, 'what was said in it waits for its own Send');
  });

for (const late of [300, 1200, 2500])
  test(`aServiceWithoutTimesWritesTheOverBeforeTheRecordingLate, ${late} ms`, () => {
    s.choose(0);
    const voice = (ms) => {
      for (let i = 0; i < ms; i += 100) {
        s.audio(Buffer.alloc(100 * BYTES_PER_MS), 100 * BYTES_PER_MS, true, false);
        w.pass(100);
      }
    };
    const line = (text) => {
      w.ear.written = w.ear.length;
      s.line({ text, lang: 'de', voice: '', tr: null, startMs: -1, endMs: -1 });
    };
    w.sound = 'This one is done. Over.';
    voice(1500);
    s.screenBegins('v');
    voice(late); // He talks on at once.
    line('This one is done, over.');
    voice(2000);
    line('Now look at this, over.');
    w.pass(5000);
    assert.equal(w.handed.length, 1);
    assert.match(w.handed[0].text, /^This one is done/);
    assert.equal(items().at(-1).held, 'v');
    assert.equal(items().at(-1).sent, 'NO', 'what was said in it waits for its own Send');
  });

test('sendingTheRecordingTakesItsWordsWithTheirTimes', () => {
  s.choose(0);
  say('Look.');
  s.screenBegins('v');
  say('Here.');
  w.pass(5000);
  say('And here.');
  s.screenEnds('v');
  say('That was it.');
  s.sendsScreen(video(), 0);
  w.pass(10);
  const [t] = w.handed;
  assert.equal(t.text, 'Look. Here. And here. That was it.');
  assert.equal(t.screen.id, 'v');
  assert.deepEqual(t.words, [{ at: 0, text: 'Here.' }, { at: 6000, text: 'And here.' }], 'by the clock: no sound came in between');
  assert.equal(items().filter((i) => i.screen === 'v' && i.request === t.request).length, 1);
  say('What now?');
  s.send();
  w.pass(10);
  assert.equal(w.handed[1].text, 'What now?', 'the talk goes on as before');
});

test('theTimesCountFromTheVideosFirstPicture', () => {
  s.choose(0);
  noise(3000);
  s.screenBegins('v', w.now - 2000); // It took that long to hear of it.
  say('Here.');
  s.screenEnds('v');
  s.sendsScreen(video(), 0);
  w.pass(10);
  assert.deepEqual(w.handed[0].words, [{ at: 2000, text: 'Here.' }]);
});

test('aRecordingWithoutAWordIsSentToo', () => {
  s.choose(0);
  s.screenBegins('v');
  noise(2000);
  s.screenEnds('v');
  s.sendsScreen(video(), 0);
  w.pass(10_000); // It waits for words of the sound that isn't written down.
  assert.deepEqual([w.handed.length, w.handed[0].text, w.handed[0].words], [1, '', []]);
});

test('withNobodyChosenItGoesToTheOneOnTheButton', () => {
  s.screenBegins('v');
  say('Here.');
  s.screenEnds('v');
  s.sendsScreen(video(), 1);
  w.pass(10);
  assert.deepEqual([w.handed[0].assistant, w.handed[0].text], [1, 'Here.']);
});

test('theTalkGoesOnWhileItWaits', () => {
  s.choose(0);
  s.screenBegins('v');
  say('Here.');
  s.screenEnds('v');
  say('What time is it, over.');
  w.pass(5000);
  assert.deepEqual(w.handed.map((t) => t.text), ['What time is it']);
  s.sendsScreen(video(), 0);
  w.pass(10);
  assert.equal(w.handed[1].text, 'Here.');
});

test('deletedItsWordsStayAndGoNowhereByThemselves', () => {
  s.choose(0);
  s.screenBegins('v');
  say('Here.');
  s.screenEnds('v');
  s.screenIs('v', '-');
  say('Something else.');
  s.send();
  w.pass(10);
  assert.deepEqual(w.handed.map((t) => t.text), ['Something else.']);
  assert.match(all(), /Here\./);
});

test('aStretchWithoutALiveServiceIsSplitWhereTheScreenRecordingBegins', () => {
  s.choose(0);
  w.better = 'Written down.';
  noise(3000);
  s.screenBegins('v');
  noise(3000);
  s.screenEnds('v');
  s.lost(1000, 6000);
  assert.equal(w.written, 2);
  assert.deepEqual(items().map((i) => [i.from, i.to, i.held]), [[1000, 3000, ''], [3000, 6000, 'v']]);
});

test('anAnswerIsStillReadAloudAfterWordsThatAreKept', () => {
  s.choose(0);
  s.aloud(true);
  s.screenBegins('v');
  say('Here, this one.');
  s.screenEnds('v');
  ask('And what time is it?');
  answer(w.handed[0].request, 1, 'Six.');
  w.pass(3000);
  assert.deepEqual(w.spoken.map((p) => p.text), ['Six.']);
});
