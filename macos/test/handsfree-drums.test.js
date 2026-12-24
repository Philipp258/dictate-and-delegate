'use strict';
// Drums played while an answer is read aloud: the answer comes
// in pieces, and each hit that still rang as a piece ended held the next one for up to 3 s. A sound
// between two pieces is what it is over one: only words of yours stop the answer.
const test = require('node:test');
const assert = require('node:assert/strict');
const { sleep } = require('../src/core/util');
const { HandsFreeSession } = require('../src/core/handsfree-session');
const { Fake, FakeLive, until, reasons } = require('./support/handsfree-fakes');

const PIECES = ['The first shed costs about two thousand euros.', 'The second one comes in two weeks.', 'Jonas brings the gravel for its base.', 'You decide on Friday.'];

/** A drum pattern, sample by sample: hits every beatMs, each a loud burst of noise and a low tone dying away within about 0.2 s. */
function drums(beatMs = 400, peak = 14000) {
  let seed = 7;
  let i = 0;
  const every = Math.trunc(16 * beatMs);
  return () => {
    const f = Buffer.alloc(640);
    for (let k = 0; k < 320; k++, i++) {
      const t = i % every;
      seed = (seed * 1103515245 + 12345) & 0x7fffffff;
      const noise = seed / 0x40000000 - 1;
      const v = peak * Math.exp(-t / 900) * (0.6 * noise + 0.4 * Math.sin((2 * Math.PI * 90 * t) / 16000)) + 60 * noise;
      f.writeInt16LE(Math.max(-32768, Math.min(32767, Math.trunc(v))), 2 * k);
    }
    return f;
  };
}

/** The microphone hears this for ms; the clock goes with it. */
function hears(f, source, ms) {
  for (let i = 0; i < ms / 20; i++) {
    f.now.addAndGet(20);
    f.session.frame(source());
  }
}

async function answering(f, pieces = PIECES) {
  f.quiet(1000);
  for (const p of pieces) f.session.reply('r1', p);
  await until(() => f.spoken.length === 1);
}

/** The pieces play one after the other while the drums go on: how long each next one was kept waiting. */
async function gaps(f, source, pieces = PIECES) {
  const out = [];
  for (let n = 1; n < pieces.length; n++) {
    hears(f, source, 2000);
    f.done();
    let ms = 0;
    for (; f.spoken.length === n && ms < 8000; ms += 20) {
      hears(f, source, 20);
      await null;
    }
    out.push(ms);
  }
  return out;
}

for (const [name, beat] of [['fast', 200], ['steady', 500], ['sparse', 1900]])
  test(`drums (${name}) don't hold the next piece of an answer`, async () => {
    const f = new Fake();
    const live = new FakeLive(f);
    await answering(f);
    assert.deepEqual(await gaps(f, drums(beat)), [0, 0, 0], f.logText());
    assert.equal(f.stopped, false);
    assert.ok(!reasons(f).includes('Reply waits'), reasons(f));
    hears(f, drums(beat), 1000);
    f.done();
    assert.deepEqual(f.heardNumbers, [1, 2, 3, 4], 'each heard once, to its end');
    assert.ok(live.loud > 0, 'what the microphone heard went to live transcription');
  });

test('drums without live transcription don\'t hold the next piece either, words written down stop it', async () => {
  const f = new Fake(...Array(12).fill(''));
  await answering(f);
  assert.deepEqual(await gaps(f, drums(400)), [0, 0, 0], f.logText());
  f.transcripts = ['Wait, stop it.'];
  f.heard.clear();
  for (let i = 0; i < 40 && !f.stopped; i++) {
    hears(f, drums(300), 100);
    await sleep(2);
  }
  assert.ok(f.stopped, f.logText());
});

test('words between the hits stop the answer at once, in any piece', async () => {
  const f = new Fake();
  const live = new FakeLive(f);
  await answering(f);
  const d = drums(400);
  hears(f, d, 2000);
  f.done();
  assert.equal(f.spoken.length, 2);
  hears(f, d, 600);
  f.heardChars = 14;
  live.say('Hold on, which');
  assert.ok(f.stopped, f.logText());
  hears(f, d, 5000);
  f.session.tick();
  await sleep(50);
  assert.equal(f.spoken.length, 2, 'your turn: nothing plays through the drums');
  assert.match(f.toldAtEnd(), /heard up to: "The second/);
});

test('words begun as one piece ends stop the next: none of them is lost', async () => {
  const f = new Fake();
  const live = new FakeLive(f);
  await answering(f);
  const d = drums(400);
  hears(f, d, 2000);
  live.say('Wait');
  assert.equal(f.stopped, false, 'one word plays on');
  hears(f, d, 200);
  f.done();
  assert.equal(f.spoken.length, 2);
  assert.equal(live.discards, 0, 'its beginning stays');
  f.heardChars = 0;
  live.say('Wait, stop');
  assert.ok(f.stopped, f.logText());
  assert.equal(f.session.pending(), 'Wait, stop');
});

test('a word misheard in the drums long before doesn\'t add up with the next one', async () => {
  const f = new Fake();
  const live = new FakeLive(f);
  await answering(f);
  const d = drums(400);
  hears(f, d, 500);
  live.say('Boom.');
  hears(f, d, 4000);
  f.done();
  assert.equal(f.spoken.length, 2);
  live.say('Boom. Tick.');
  assert.equal(f.stopped, false, f.logText());
  live.say('Boom. Tick. Stop.');
  assert.ok(f.stopped, 'two new ones do stop it');
});

test('the echo of the piece before, heard late, isn\'t you', async () => {
  const f = new Fake();
  const live = new FakeLive(f);
  await answering(f);
  hears(f, drums(400), 2000);
  f.done();
  f.heardChars = 0;
  live.say('two thousand euros');
  assert.equal(f.stopped, false, f.logText());
});

test('a piece that comes late plays at once too, when the drums have gone on for long', async () => {
  const f = new Fake();
  new FakeLive(f);
  await answering(f, PIECES.slice(0, 1));
  const d = drums(400);
  hears(f, d, 4000);
  f.done();
  hears(f, d, 1200);
  f.session.reply('r1', PIECES[1]);
  await sleep(20);
  hears(f, d, 300);
  assert.equal(f.spoken.length, 2, f.logText());
});

test('another answer still leaves a sound its 3 s to become words', async () => {
  const f = new Fake();
  new FakeLive(f);
  await answering(f, PIECES.slice(0, 1));
  const d = drums(400);
  hears(f, d, 1000);
  f.done();
  f.session.reply('r2', 'Another answer.');
  await sleep(20);
  hears(f, d, 1000);
  assert.equal(f.spoken.length, 1, 'it may still be your first words');
  hears(f, d, HandsFreeSession.LIVE_LAG_MS - 500);
  assert.equal(f.spoken.length, 2, f.logText());
});

test('a first word heard before a late piece and the second over it stop the answer', async () => {
  for (const before of [1000, 5000]) {
    const f = new Fake();
    const live = new FakeLive(f);
    await answering(f, PIECES.slice(0, 1));
    const d = drums(400);
    hears(f, d, before);
    f.done();
    hears(f, d, 600);
    live.say('Wait');
    f.session.reply('r1', PIECES[1]);
    await sleep(20);
    hears(f, d, 400);
    live.say('Wait, stop');
    hears(f, d, 200);
    assert.ok(f.stopped || f.spoken.length === 1, f.logText());
    assert.equal(f.session.pending(), 'Wait, stop');
  }
});

test('a late piece doesn\'t start over words begun in the silence before it', async () => {
  const f = new Fake();
  new FakeLive(f);
  await answering(f, PIECES.slice(0, 1));
  f.quiet(500);
  f.done();
  f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
  f.quiet(1000);
  f.speak();
  f.now.addAndGet(1200);
  f.session.reply('r1', PIECES[1]);
  await sleep(20);
  f.speak();
  assert.equal(f.spoken.length, 1, f.logText());
});

test('the echo of the piece before doesn\'t stop a late one', async () => {
  const f = new Fake();
  const live = new FakeLive(f);
  await answering(f, PIECES.slice(0, 1));
  const d = drums(400);
  hears(f, d, 4000);
  f.done();
  hears(f, d, 300);
  f.session.reply('r1', PIECES[1]);
  await sleep(20);
  hears(f, d, 300);
  assert.equal(f.spoken.length, 2);
  live.say('two thousand euros');
  assert.equal(f.stopped, false, f.logText());
});

test('words written down slower than a piece lasts still stop the answer', async () => {
  const f = new Fake();
  await answering(f);
  let waiting = [];
  f.session.transcriber = () => new Promise((ok) => waiting.push([f.now.get() + 1500, ok]));
  const d = drums(300);
  for (let ms = 0; ms < 6000 && !f.stopped; ms += 20) {
    hears(f, d, 20);
    for (const w of waiting) if (w[0] <= f.now.get()) w[1]('Wait, stop it.');
    waiting = waiting.filter((w) => w[0] > f.now.get());
    for (let i = 0; i < 5; i++) await null;
    if (ms > 0 && ms % 2000 === 0 && !f.stopped) f.done();
  }
  assert.ok(f.stopped, f.logText());
  assert.ok(f.spoken.length <= 2, 'in the second piece at the latest');
});

test('the same first word heard again after it was forgotten is a new one', async () => {
  const f = new Fake();
  const live = new FakeLive(f);
  await answering(f);
  const d = drums(400);
  hears(f, d, 500);
  live.say('Wait');
  f.quiet(1500);
  f.now.addAndGet(5000);
  hears(f, d, 1000); // A new sound: the first "Wait" is forgotten.
  assert.equal(live.discards, 1);
  live.say('Wait');
  hears(f, d, 200);
  f.done();
  assert.equal(f.spoken.length, 2);
  live.say('Wait, stop');
  assert.ok(f.stopped, f.logText());
});

test('a word of yours from before the answer stays in your turn, though drums go on into a late piece', async () => {
  const f = new Fake('', '', '', '');
  const live = new FakeLive(f);
  f.quiet(1000);
  f.speak();
  live.say('Tomorrow');
  f.quiet(1500);
  await sleep(100);
  f.now.addAndGet(5000);
  f.session.reply('r1', PIECES[0]);
  await sleep(50);
  f.session.tick();
  await until(() => f.spoken.length === 1);
  const d = drums(400);
  hears(f, d, 4000);
  f.done();
  hears(f, d, 1200);
  f.session.reply('r1', PIECES[1]);
  await sleep(50);
  hears(f, d, 300);
  assert.equal(f.spoken.length, 2);
  f.quiet(2000);
  f.done();
  await sleep(50);
  assert.equal(live.text(), 'Tomorrow', f.logText());
  assert.equal(live.discards, 0);
});

test('words still being written down as a hit carries the answer on are in your turn when they stop it', async () => {
  const f = new Fake();
  await answering(f);
  const waiting = [];
  f.session.transcriber = () => new Promise((ok) => waiting.push(ok));
  f.speak();
  f.quiet(1500);
  const said = f.session.overParts[0];
  assert.ok(said);
  hears(f, drums(400), 300);
  f.done();
  assert.equal(f.spoken.length, 2);
  waiting.splice(0).forEach((ok) => ok('Wait, stop it.'));
  await sleep(30);
  assert.ok(f.stopped, f.logText());
  assert.ok(f.session.turnAudio.some((p) => p.length === said.length), f.logText());
});

test('a word near the end of a piece that became your turn stays in it, though a hit goes on into a late one', async () => {
  const f = new Fake('', '', '', '', '');
  const live = new FakeLive(f);
  await answering(f, PIECES.slice(0, 1));
  const quiet = (ms) => {
    for (let i = 0; i < ms / 20; i++) {
      f.now.addAndGet(20);
      f.quiet(20);
    }
  };
  f.speak();
  live.say('Tomorrow');
  quiet(600);
  f.done();
  quiet(700); // Its pause is over: it's your turn's.
  await sleep(50);
  assert.equal(f.session.turnAudio.length, 1, f.logText());
  hears(f, drums(1900), 80);
  f.session.reply('r1', PIECES[1]);
  await sleep(50);
  hears(f, drums(1900), 300);
  await sleep(20);
  quiet(3000);
  f.session.tick();
  await sleep(20);
  assert.equal(f.spoken.length, 2, f.logText());
  quiet(1500);
  f.done();
  await sleep(50);
  assert.equal(live.text(), 'Tomorrow', f.logText());
});

test('news of many pieces has one sound, in a quiet room and over drums', async () => {
  for (const room of [() => Buffer.alloc(640), drums(400)]) {
    const f = new Fake();
    new FakeLive(f);
    const cues = [];
    f.session.cues = (c) => {
      cues.push(c);
      return true;
    };
    f.quiet(1000);
    // As the call does with news: it goes under the last message.
    for (let i = 0; i < 8; i++) f.session.reply(f.session.lastRequest(), `Piece ${i} of what the assistant tells you.`);
    for (let n = 1; n <= 8; n++) {
      await until(() => f.spoken.length === n);
      hears(f, room, 2000);
      if (n < 8) f.done(); // As the last one ends, a sound still going on is yours, and says so.
    }
    assert.equal(cues.length, 1, String(cues));
  }
});
