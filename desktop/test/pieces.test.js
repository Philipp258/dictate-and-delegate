'use strict';
// Port of PiecesTest.java: speech written down in pieces, from the sound to the messages.
const test = require('node:test');
const assert = require('node:assert/strict');
const { Pieces, openPieces, FRAME } = require('../src/core/pieces');
const { Pieces: Speech } = require('../src/core/live-speech');

const LOUD = 6000, QUIET = 20;
let p, asked, said, ended, answer;

/** 100 ms of a tone, a voice when it is loud. */
function frame(loud) {
  const b = Buffer.alloc(FRAME + 1);
  b[FRAME] = loud === LOUD ? 1 : 0;
  for (let i = 0; i < FRAME; i += 2) b.writeInt16LE((i / 2) % 16 < 8 ? loud : -loud, i);
  return b;
}

/** All that can happen without more sound. */
const settle = async () => {
  for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r));
};

async function hear(seconds, loud) {
  for (let i = 0; i < Math.round(seconds * 10); i++) {
    p.send(frame(loud));
    await settle();
  }
}

const of = (type) => said.filter((m) => m.type === type);
const seconds = () => asked.map((pcm) => pcm.length / 32_000);

test.beforeEach(() => {
  [asked, said, ended] = [[], [], []];
  answer = (n) => ({ text: 'text ' + n, cost: 0.001 });
  p = new Pieces({
    ask: async (pcm) => {
      asked.push(pcm);
      return answer(asked.length);
    },
    listener: { message: (m) => said.push(JSON.parse(m)), ended: (code, why) => ended.push(why) },
    patience: [50, 50],
    late: 30,
  });
});
test.afterEach(() => p.close());

test('eachPauseBringsTheTextOfAllSoFar', async () => {
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(0.6, QUIET);
  assert.equal(asked.length, 0, 'not a pause yet');
  await hear(0.4, QUIET);
  assert.equal(asked.length, 1);
  assert.equal(seconds()[0], 3.1, '0.4 s before it and the pause behind it');
  await hear(2, LOUD);
  await hear(1, QUIET);
  assert.equal(seconds()[1], 6.1, 'with what came before');
  assert.deepEqual(of('text').map((m) => m.text), ['text 1', 'text 2']);
  assert.deepEqual(of('line'), []);
});

test('afterALongPauseTheTextIsALineAndTheNextBeginsAnew', async () => {
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(9, QUIET);
  assert.deepEqual(of('line'), [{ type: 'line', text: 'text 1', from: 600, to: 3700 }]);
  await hear(1, LOUD);
  await hear(1, QUIET);
  assert.equal(seconds()[1], 2.1);
});

test('noRequestHoldsMoreThan25SecondsAndNothingIsLeftOut', async () => {
  await hear(1, QUIET);
  for (let i = 0; i < 12; i++) {
    await hear(4, LOUD);
    await hear(1, QUIET);
  }
  p.send('finish');
  await settle();
  assert.ok(Math.max(...seconds()) <= 25);
  const lines = of('line');
  assert.ok(lines.length >= 2);
  for (let i = 1; i < lines.length; i++) assert.ok(lines[i].from - lines[i - 1].to <= 300, 'only quiet lies between two lines');
  assert.ok(lines.at(-1).to >= 60_000);
});

test('whoTalksWithoutAPauseIsWrittenDownAllTheSame', async () => {
  await hear(1, QUIET);
  await hear(30, LOUD);
  assert.ok(asked.length >= 2);
  p.send('finish');
  await settle();
  assert.equal(of('line').at(-1).to, 31_000);
});

test('askedForTheWordsItDoesntWaitForAPause', async () => {
  await hear(1, QUIET);
  await hear(1, LOUD);
  p.send('finish');
  await settle();
  assert.equal(of('line')[0].to, 2000);
  assert.deepEqual(of('nothing'), [{ type: 'nothing', to: 2000 }], 'it says that this was all');
  p.send('finish');
  await settle();
  assert.equal(of('line').length, 1, 'nothing was said since');
  assert.equal(of('nothing').length, 2);
});

// Send is pressed as the window gets full: what goes out must hold the last words too.
test('whatIsAskedForIsAllThereWhenItSaysSoAlsoOverTwoWindows', async () => {
  await hear(1, QUIET);
  await hear(11, LOUD);
  await hear(1, QUIET);
  await hear(11, LOUD);
  await hear(1, QUIET);
  await hear(3, LOUD);
  p.send('finish');
  await settle();
  const lines = of('line');
  assert.deepEqual([lines[0].from, lines.at(-1).to], [600, 28_000]);
  assert.equal(said.at(-1).type, 'nothing');
});

// Loudness says nothing: a clatter is as loud as a voice, and a voice can be soft.
test('onlyAVoiceIsSentHoweverLoudTheRestIs', async () => {
  const say = async (seconds, loud, voice) => {
    for (let i = 0; i < seconds * 10; i++) {
      const b = frame(loud);
      b[FRAME] = voice;
      p.send(b);
      await settle();
    }
  };
  await say(3, LOUD, 0);
  assert.equal(asked.length, 0);
  assert.equal(of('quiet').at(-1).to, 2900);
  await say(1, QUIET, 1);
  await say(0.7, LOUD, 0);
  assert.equal(asked.length, 1, 'the noise behind it is a pause');
});

test('whoeverWaitsGetsTheWordsSooner', async () => {
  await hear(1, QUIET);
  await hear(0.5, LOUD);
  p.send('hurry');
  await hear(1.5, LOUD);
  assert.equal(asked.length, 1);
  await hear(3, LOUD);
  assert.equal(asked.length, 1, 'once');
});

test('aRequestThatBreaksIsMadeAgainThenTheConnectionEndsAndWhatIsWrittenStays', async () => {
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(1, QUIET);
  answer = (n) => {
    if (n === 2) throw new Error('reset');
    return { text: 'text ' + n, cost: null };
  };
  await hear(2, LOUD);
  await hear(1, QUIET);
  assert.equal(of('text').at(-1).text, 'text 3', 'the second try got through');
  answer = () => {
    throw new Error('reset');
  };
  const to = of('text').at(-1).to;
  await hear(2, LOUD);
  await hear(0.7, QUIET);
  assert.equal(of('line').at(-1).to, to);
  assert.deepEqual(ended, ['reset']);
  assert.ok(!p.open());
});

test('whileTheCreditIsSetAsideItIsAskedAgainAndTheConnectionStays', async () => {
  answer = (n) => {
    if (n < 3) throw Object.assign(new Error('in flight'), { busy: true, status: 402 });
    return { text: 'text ' + n, cost: null };
  };
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(1, QUIET);
  await new Promise((r) => setTimeout(r, 1700));
  assert.equal(of('text').at(-1).text, 'text 3');
  assert.ok(p.open());
  assert.deepEqual(ended, []);
  assert.equal(of('error').length, 0);
});

test('aRequestWithoutAnAnswerIsGivenUp', async () => {
  answer = () => new Promise(() => {});
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(0.7, QUIET);
  await new Promise((r) => setTimeout(r, 200));
  assert.equal(asked.length, 2);
  assert.equal(of('late')[0].message, 'no answer for 0.03 s', 'said before it is given up');
  const [error] = of('error');
  assert.match(error.message, /no answer/);
  assert.deepEqual([error.code, error.again], ['provider_down', true]);
});

test('aRefusalSaysWhyAndIsntTriedAgain', async () => {
  answer = () => {
    throw Object.assign(new Error('No credit'), { status: 402 });
  };
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(0.7, QUIET);
  assert.equal(asked.length, 1);
  assert.deepEqual(of('error'), [{ type: 'error', code: 'service_no_credit', message: 'No credit', again: false }]);
  await assert.rejects(openPieces({ check: () => Promise.reject(Object.assign(new Error('Bad key'), { keyRefused: true })) }), { code: 'key_refused', fatal: true });
});

test('itSaysHowLongItHasBeenQuietBehindTheWords', async () => {
  const speech = new Speech(), out = { partial() {}, line() {}, done() {} };
  const read = () => said.splice(0).forEach((m) => speech.message(JSON.stringify(m), out));
  answer = () => ({ text: 'send it over', cost: 0.001 });
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(0.7, QUIET);
  read();
  assert.equal(speech.quietBehind(), 700);
  await hear(1, QUIET);
  read();
  assert.ok(speech.quietBehind() >= 1500);
  await hear(1, LOUD);
  read();
  const then = speech.quietBehind();
  await hear(0.5, LOUD);
  read();
  assert.equal(speech.quietBehind(), then, 'a sound: nobody knows yet');
  await hear(0.7, QUIET);
  read();
  assert.ok(speech.quietBehind() > then + 1500, 'it was no word');
  assert.equal(speech.price(), 0.002);
});

test('wordsItHadStayWhenALongerRequestBringsNone', async () => {
  answer = (n) => ({ text: ['hello there', '', 'and more'][n - 1], cost: 0.001 });
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(1, QUIET);
  await hear(2, LOUD);
  await hear(1, QUIET);
  assert.deepEqual(of('line'), [{ type: 'line', text: 'hello there', from: 600, to: 3700 }]);
  assert.equal(of('text').at(-1).text, 'and more', 'the rest is asked for alone');
  assert.equal(seconds()[2], 3);
  assert.equal(of('text').length + of('cost').length, 3, 'each request is paid');
});

// ------------------------------------------------------------------ through the line of a recording

const { SpeechLine } = require('../src/core/speech-line');
const { waitFor } = require('../src/core/util');

test('aBreakInTheMiddleLosesNothingAndRepeatsNothing', async (t) => {
  const normal = { ...SpeechLine }, events = [], got = [];
  Object.assign(SpeechLine, { RETRY_MS: [10] });
  let broken = false, used = 0;
  const line = new SpeechLine(
    { speech: () => new Speech(), url: () => '', headers: () => ({}), used: (_s, d) => (used += d) },
    { partial() {}, line: (l) => events.push(l), moreTranslation() {}, nothing() {}, state: (s) => events.push(s), back() {}, lost: () => events.push('lost'), credits() {}, drained: (c) => events.push('drained ' + c), log() {} },
    (_url, _headers, listener) =>
      openPieces({
        listener,
        patience: [50, 50],
        check: async () => {
          if (broken) throw new Error('no network');
        },
        ask: async (pcm) => {
          if (broken) throw new Error('no network');
          got.push(pcm.length / 32_000);
          return { text: got.length + '', cost: 0.001 };
        },
      }),
  );
  t.after(() => (line.close(), Object.assign(SpeechLine, normal)));
  const speak = async (s, loud) => {
    for (let i = 0; i < s * 10; i++) {
      line.audio(frame(loud), FRAME, loud === LOUD);
      await settle();
    }
  };
  line.start();
  await waitFor(() => line.state() === 'OPEN');
  await speak(1, QUIET);
  await speak(3, LOUD);
  await speak(9, QUIET);
  const first = events.find((e) => e.text);
  broken = true;
  await speak(3, LOUD);
  await speak(1, QUIET);
  await waitFor(() => line.state() === 'RETRYING');
  await speak(2, LOUD);
  broken = false;
  await waitFor(() => line.state() === 'OPEN');
  await speak(1, QUIET);
  line.drain();
  await waitFor(() => events.includes('drained true'));
  const lines = events.filter((e) => e.text);
  assert.equal(lines[0], first);
  assert.equal(lines.length, 2);
  assert.ok(lines[1].startMs > first.endMs && lines[1].startMs <= 13_000 && lines[1].endMs >= 19_000, JSON.stringify(lines));
  assert.ok(!events.includes('lost'));
  line.close();
  assert.ok(Math.abs(used - got.length * 0.001) < 1e-9, 'what the requests cost');
});

/** A line at a service in pieces that answers after ms, the first `fails` requests with an error; log: what it writes down and says. */
function lineOf(t, quietMs, ms = 0, fails = 0) {
  const normal = { ...SpeechLine }, log = [];
  Object.assign(SpeechLine, { QUIET_MS: quietMs, IDLE_MS: 100, RETRY_MS: [10] });
  const line = new SpeechLine(
    { speech: () => new Speech(), url: () => '', headers: () => ({}), used() {} },
    { partial() {}, line: (l) => log.push(l), moreTranslation() {}, nothing() {}, state: (s) => log.push(s), back() {}, lost: () => log.push('lost'), late() {}, credits() {}, drained: (c) => log.push('drained ' + c), log() {} },
    (_url, _headers, listener) => openPieces({ listener, check: async () => {}, ask: async () => {
      await new Promise((r) => setTimeout(r, ms));
      if (fails-- > 0) throw new Error('no network');
      return { text: 'words', cost: 0 };
    } }),
  );
  t.after(() => (line.close(), Object.assign(SpeechLine, normal)));
  line.start();
  return { line, log };
}

test('whenTheSoundStopsInAPieceItIsWrittenDownBeforeTheLineRests', async (t) => {
  const { line, log } = lineOf(t, 400, 1500);
  await waitFor(() => line.state() === 'OPEN');
  for (let i = 0; i < 30; i++) line.audio(frame(LOUD), FRAME, true);
  await waitFor(() => log.some((e) => e.text === 'words'));
  assert.ok(!log.includes('CLOSED'));
});

test('afterABreakWithoutSoundTheWordsAreAskedForAgain', async (t) => {
  const { line, log } = lineOf(t, 60_000, 0, 3);
  await waitFor(() => line.state() === 'OPEN');
  for (let i = 0; i < 30; i++) line.audio(frame(LOUD), FRAME, true);
  await waitFor(() => log.some((e) => e.text === 'words'));
});

test('aSoftVoiceKeepsTheLineFromRestingAndWakesIt', async (t) => {
  const { line } = lineOf(t, 1000);
  await waitFor(() => line.state() === 'OPEN');
  const soft = async (s, voice) => {
    for (let i = 0; i < s * 10; i++) (line.audio(frame(QUIET), FRAME, voice), await settle());
  };
  await soft(3, true);
  assert.equal(line.state(), 'OPEN');
  await soft(12, false);
  await waitFor(() => line.state() === 'CLOSED');
  await soft(0.3, true);
  await waitFor(() => line.state() === 'OPEN');
});
