'use strict';
// A call that hears a TV for half an hour: what it keeps in memory (measured), and that no word is
// lost, doubled or out of order, also after a kill. Each second of the sound has its number in it,
// and the fake speech model reads those numbers back ("w0 w1 w2"). Android's LongCallTest.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
require('v8').setFlagsFromString('--expose-gc');
const gc = require('vm').runInNewContext('gc');
const HandsFree = require('../src/core/handsfree');
const { HandsFreeSession, State, Live } = require('../src/core/handsfree-session');
const CallSounds = require('../src/core/call-sounds');
const CallWait = require('../src/core/call-wait');
const { CallNotes } = require('../src/core/call-notes');
const { Dictation, FilePendingAudio } = require('../src/core/dictation');
const flow = require('../src/core/note-flow');
const { MemoryPrefs } = require('../src/core/store');

const MINUTES = Number(process.env.LONG_CALL_MINUTES || 30);
const LOUD = 3000;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const turn = () => new Promise((r) => setImmediate(r));

/** 20 ms of a tone; with a number: it's in there (between two samples that say so). */
function frame(amp, number = -1) {
  const f = Buffer.alloc(640);
  for (let i = 0; i < 320; i++) f.writeInt16LE(Math.trunc(amp * Math.sin(i * 0.0864)), 2 * i);
  if (number >= 0) {
    f.writeInt16LE(12345, 0);
    f.writeInt16LE(number, 2);
    f.writeInt16LE(-12345, 4);
  }
  return f;
}

const MARK = Buffer.from([0x39, 0x30]);

function words(pcm) {
  const out = [];
  for (let i = pcm.indexOf(MARK); i >= 0; i = pcm.indexOf(MARK, i + 1)) if (i % 2 === 0 && i + 6 <= pcm.length && pcm.readInt16LE(i + 4) === -12345) out.push('w' + pcm.readInt16LE(i + 2));
  return out.join(' ');
}

const upTo = (n) => Array.from({ length: n }, (_, i) => 'w' + i).join(' ');
const LOUD_FRAME = frame(LOUD);
const QUIET_FRAME = frame(50);

async function usedMb() {
  // What V8 let go of is freed a moment later, off its thread.
  for (let i = 0; i < 4; i++) {
    gc();
    await sleep(30);
  }
  const m = process.memoryUsage();
  return Math.round((m.heapUsed + m.external) / (1 << 20));
}

class TvCall {
  constructor(t) {
    const c = this;
    Object.assign(this, { now: 1_000_000, sent: [], log: [], biggest: 0, second: 0, frames: 0, modelDown: false, down: false, diskFull: false, room: 0, writing: null });
    this.root = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-long-'));
    this.dir = path.join(this.root, 'c1');
    this.s = new HandsFreeSession({
      pauseMs: 1000, takeMs: 400, gate: 3, detector: HandsFree.LEVEL, sendWords: ['over'], endWords: ['goodbye'],
      transcriber: async (wav) => {
        if (c.writing) await c.writing;
        if (c.modelDown) throw new Error('the model is down');
        if (c.downFor && words(Buffer.from(wav.subarray(44))).includes(c.downFor)) throw new Error('the model is down');
        c.biggest = Math.max(c.biggest, wav.length);
        return words(Buffer.from(wav.subarray(44)));
      },
      sender: {
        send: async (said) => {
          if (c.down) throw new Error("not reachable");
          c.sent.push(said);
        },
      },
      speaker: { prepare: (r, text) => text, play: (r, text, p, b) => b.started(3_600_000), playing: () => true, heardChars: () => 0, stop() {}, drop() {} },
      changed: () => {},
    });
    this.s.clock = () => c.now;
    this.s.onEvent((e) => this.log.push(e));
    this.sounds = new CallSounds.CallSounds(this.dir);
    const write = this.sounds.write;
    this.sounds.write = async (file, bytes, flag) => {
      if (!c.diskFull || bytes.length <= c.room) return write(file, bytes, flag);
      if (c.room >= 0) fs.writeFileSync(file, bytes.subarray ? bytes.subarray(0, bytes.length / 2) : '', { flag });
      throw new Error('ENOSPC: no space left on device');
    };
    this.s.keepIn(this.sounds);
    for (let i = 0; i < 50; i++) this.s.frame(frame(50));
    t.after(() => {
      this.s.end(false);
      fs.rmSync(this.root, { recursive: true, force: true });
    });
  }

  /** A TV: with pauses, 1.2 s after every 20 s; endless, only little gaps of 100 ms. */
  async tv(seconds, pauses) {
    for (let i = 0; i < seconds * 50; i++, this.frames++) {
      const quiet = pauses ? this.frames % 1060 >= 1000 : this.frames % 100 >= 95;
      this.s.frame(this.frames % 50 === 0 && !quiet ? frame(LOUD, this.second++) : quiet ? QUIET_FRAME : LOUD_FRAME);
      this.now += 20;
      if (i % 50 === 0) this.s.tick();
      if (i % 500 === 0) await turn();
      // The speech model keeps up, as it does with a real clock.
      if (pauses ? this.frames % 1060 === 1059 : i % 3000 === 2999) await this.settle();
    }
  }

  quiet(ms) {
    for (let i = 0; i < ms / 20; i++) {
      this.s.frame(QUIET_FRAME);
      this.now += 20;
      if (i % 50 === 0) this.s.tick();
    }
  }

  async settle() {
    await turn();
    for (let i = 0; i < 5000 && this.s.liveState() === Live.WRITING; i++) await sleep(1);
    await this.s.sounds.settle();
  }

  async until(c) {
    for (let i = 0; i < 1000 && !c(); i++) await sleep(10);
    assert.ok(c(), this.log.slice(-30).join('\n'));
  }

  /** The app says so aloud; what that sounds like isn't taken for you. */
  noInternet() {
    this.s.connection(false);
    this.quiet(5000);
  }

  soundFiles() {
    return fs.existsSync(this.dir) ? fs.readdirSync(this.dir).filter((n) => !n.startsWith('state')).length : 0;
  }

  /** The app is gone: nothing is tidied up. */
  async kill() {
    await this.sounds.settle();
    this.s.sounds = new CallSounds.CallSounds(null);
  }
}

/** Live transcription that hears the numbers. */
class LiveText {
  constructor(c) {
    Object.assign(this, { t: [], away: false, failed: false, deaf: false });
    c.s.live = this;
  }
  audio(f) {
    if (this.away || this.deaf) return;
    const w = words(f);
    if (w) this.t.push(w);
  }
  speech() {}
  text() {
    return this.t.join(' ');
  }
  async take() {
    const t = this.text();
    this.t = [];
    return t;
  }
  discard() {
    this.t = [];
  }
  gapBeforeLastWord() {
    return null;
  }
  working() {
    return !this.failed;
  }
  failure() {
    return this.failed ? 'gone' : '';
  }
  reconnecting() {
    return this.away;
  }
  close() {}
}

/** Half an hour of it; then Send: one message with every word once, in order, and nothing kept. */
async function hears(t, pauses, before = () => {}, back = () => {}) {
  const c = new TvCall(t);
  await c.tv(40, pauses); // Warm: what the code itself takes isn't counted.
  const was = await usedMb();
  before(c);
  await c.tv(MINUTES * 60, pauses);
  await c.settle();
  const more = (await usedMb()) - was;
  const how = `${pauses ? 'with pauses' : 'endless'}: +${more} MB after ${MINUTES} min, biggest request ${c.biggest >> 20} MB`;
  t.diagnostic('MEASURE ' + how);
  assert.ok(more < 20, how);
  assert.ok(c.sounds.inMemory() <= 2 * CallSounds.RECENT_BYTES);
  assert.ok(c.biggest <= 301 * HandsFree.BYTES_PER_SECOND, 'a request of ' + c.biggest);
  back(c);
  await c.settle();
  c.s.sendNow();
  await c.until(() => c.sent.length === 1);
  assert.equal(c.sent[0], upTo(c.second));
  await c.settle();
  assert.equal(c.soundFiles(), 0);
}

const live = (c) => new LiveText(c);
const away = (c) => (new LiveText(c).away = true);
const again = (c) => {
  c.s.live.away = false;
  c.s.liveOpened();
};

for (const pauses of [true, false]) {
  const how = pauses ? 'WithPauses' : 'WithoutAPause';
  test('withoutLiveTranscription' + how, (t) => hears(t, pauses));
  test('withLiveTranscription' + how, async (t) => {
    const c = new TvCall(t);
    live(c);
    await c.tv(40, pauses);
    const was = await usedMb();
    await c.tv(MINUTES * 60, pauses);
    const more = (await usedMb()) - was;
    t.diagnostic(`MEASURE ${how}: +${more} MB after ${MINUTES} min`);
    assert.ok(more < 20, '+' + more + ' MB');
    c.s.sendNow();
    await c.until(() => c.sent.length === 1);
    assert.equal(c.sent[0], upTo(c.second));
    await c.settle();
    assert.equal(c.soundFiles(), 0);
  });
  test('withLiveTranscriptionAway' + how, (t) => hears(t, pauses, away, again));
  test('withoutInternet' + how, (t) => hears(t, pauses, (c) => c.noInternet(), (c) => c.s.connection(true)));
}

test('hangingUpSendsAllOfALongTurn', async (t) => {
  const c = new TvCall(t);
  await c.tv(8 * 60, false);
  c.s.end();
  await c.until(() => c.sent.length === 1);
  assert.equal(c.sent[0], upTo(c.second));
  assert.ok(await c.s.awaitSettled(5000));
  assert.equal(await c.sounds.close(), false);
  assert.ok(!fs.existsSync(c.dir));
});

test('aSendWordInTheMiddleOfALongStretchSplitsItOnce', async (t) => {
  const c = new TvCall(t);
  const l = live(c);
  await c.tv(100, false);
  const before = c.second;
  c.quiet(400);
  l.t.push('over');
  c.s.liveText(l.text());
  for (let i = 0; i < 400 && c.sent.length === 0; i++) {
    c.quiet(20);
    await sleep(5);
  }
  await c.until(() => c.sent.length === 1);
  assert.equal(c.sent[0], upTo(before));
  // It goes on in the same breath; live transcription is gone from here, so its sound counts.
  await c.tv(200, false);
  l.failed = true;
  c.s.liveFailed('gone');
  await c.settle();
  c.s.sendNow();
  await c.until(() => c.sent.length === 2);
  assert.equal(c.sent.join(' '), upTo(c.second));
});

test('talkingOverAReplyForMinutesKeepsAllOfIt', async (t) => {
  const c = new TvCall(t);
  const l = live(c);
  l.deaf = true;
  c.s.reply('r1', 'A long reply about the weather in Lisbon.');
  await c.until(() => c.s.state() === State.READING);
  await c.tv(200, false);
  assert.equal(c.s.state(), State.READING);
  l.t.push('stop please now');
  c.s.liveText('stop please now');
  await c.until(() => c.s.state() === State.LISTENING);
  await c.tv(10, false);
  l.failed = true;
  c.s.liveFailed('gone');
  await c.settle();
  c.s.sendNow();
  await c.until(() => c.sent.length === 1);
  assert.ok(c.sent[0].startsWith(upTo(c.second)), c.sent[0]);
});

// ------------------------------------------------------------------ a kill, a full disk, words not written down

test('aKillInTheMiddleLeavesAllButTheLastSecond', async (t) => {
  const c = new TvCall(t);
  await c.tv(7 * 60, false);
  await c.settle();
  await c.kill();
  const left = await CallSounds.gather(c.dir);
  const all = (left.words + ' ' + words(fs.readFileSync(left.sound))).trim();
  assert.ok(upTo(c.second).startsWith(all));
  assert.ok(all.endsWith('w' + (c.second - 1)) || all.endsWith('w' + (c.second - 2)), all.slice(-40));
  const size = fs.statSync(left.sound).size;
  assert.equal(fs.statSync((await CallSounds.gather(c.dir)).sound).size, size, 'asked again: the same');
});

test('gatheringCutOffAnywhereGoesOnWhereItWas', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-gather-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const parts = [Buffer.alloc(400, 1), Buffer.alloc(600, 2), Buffer.alloc(200, 3)];
  fs.writeFileSync(path.join(dir, '00000001.pcm.at-400'), parts[1]);
  fs.writeFileSync(path.join(dir, '00000002.going'), parts[2]);
  fs.writeFileSync(path.join(dir, CallSounds.NOTE), Buffer.concat([parts[0], parts[1].subarray(0, 300)]));
  assert.deepEqual(fs.readFileSync((await CallSounds.gather(dir)).sound), Buffer.concat(parts));
});

test('aFullDiskIsSaidKeepsEveryWordAndIsMadeUpForOnceThereIsRoom', async (t) => {
  const c = new TvCall(t);
  c.noInternet();
  await c.tv(30, true);
  c.diskFull = true;
  await c.tv(200, true);
  assert.match(c.s.trouble(), /can't be stored/);
  assert.equal(c.log.filter((e) => e.startsWith("what you say can't be stored (ENOSPC")).length, 1);
  c.diskFull = false;
  await c.tv(30, true);
  assert.doesNotMatch(c.s.trouble(), /can't be stored/);
  assert.ok(c.log.includes('what you say is stored again'));
  c.s.connection(true);
  await c.settle();
  c.s.sendNow();
  await c.until(() => c.sent.length === 1);
  assert.equal(c.sent[0], upTo(c.second));
});

/** The app's notes in memory, its dictation, and what calls left (CallNotes) as notes beside it. */
function app(c, t) {
  const notes = new Map();
  const problems = [];
  const recording = c.root + '-recording.pcm';
  const recordings = c.root + '-recordings';
  t.after(() => [recording, recordings].forEach((f) => fs.rmSync(f, { recursive: true, force: true })));
  const x = { notes, problems, modelDown: false, wait: null };
  const leftovers = new CallSounds.CallLeftovers({ root: c.root });
  const d = new Dictation({
    prefs: new MemoryPrefs(),
    pending: new FilePendingAudio(recording),
    microphone: { start: async () => {}, stop: async () => {} },
    hasKey: () => true,
    transcribe: async (wav) => {
      if (x.wait) await x.wait;
      if (x.modelDown) throw new Error('the model is down');
      return { text: words(Buffer.from(wav.subarray(44))), cost: '0' };
    },
    loadNote: async (id) => (notes.has(id) ? structuredClone(notes.get(id)) : null),
    saveNote: async (n) => void notes.set(n.id, structuredClone(n)),
  });
  d.on('problem', (p) => problems.push(p));
  t.after(() => (d.destroyed = true));
  const again = () => new CallNotes({ dir: recordings, leftovers, dictation: d });
  return Object.assign(x, { d, leftovers, recording, calls: again(), again });
}

/** Where a note is, in its own words. */
const line = (x, id) => flow.status(x.notes.get(id), Date.now(), x.calls.busy(id), x.calls.has(id), 'your assistant');

test('afterAKillTheRestIsANoteToRetryWithTheWordsBeforeIt', async (t) => {
  const c = new TvCall(t);
  c.down = true;
  await c.tv(60, false);
  c.s.sendNow();
  await c.until(() => c.log.some((e) => e.startsWith('not sent')));
  c.frames = 0;
  await c.tv(30, false);
  await c.kill();
  const x = app(c, t);
  await x.calls.adopt();
  assert.equal(x.notes.get('c1').status, 'needs attention');
  assert.ok(x.notes.get('c1').text.startsWith('w0 w1 '));
  assert.ok(Math.abs(x.notes.get('c1').duration - 30) < 2, 'how long: ' + x.notes.get('c1').duration);
  assert.match(line(x, 'c1').line, /^From a hands-free call \(\d\d:\d\d\): not written down: the app stopped before these words went\. The audio is kept\./);
  assert.equal(x.problems.length, 1);
  assert.equal(x.problems[0].id, 'c1');
  assert.ok(!fs.existsSync(c.dir));
  x.modelDown = true;
  await x.calls.retry('c1');
  assert.match(line(x, 'c1').line, /^From a hands-free call .*the model is down/i);
  assert.ok(line(x, 'c1').problem);
  x.modelDown = false;
  await x.calls.retry('c1');
  const note = x.notes.get('c1');
  assert.equal(note.status, 'complete');
  assert.ok(upTo(c.second).startsWith(note.text.replace(/\s+/g, ' ')), note.text);
  assert.ok(note.text.endsWith('w' + (c.second - 1)) || note.text.endsWith('w' + (c.second - 2)));
  assert.equal(x.calls.has('c1'), false);
});

test('whatCallsLeftNeverHoldsUpADictation', async (t) => {
  const c = new TvCall(t);
  c.modelDown = true;
  await c.tv(20, false);
  await c.kill();
  // A second call's, only words.
  fs.mkdirSync(path.join(c.root, 'c2'));
  fs.writeFileSync(path.join(c.root, 'c2', CallSounds.STATE), JSON.stringify({ words: 'only words', from: 0 }));
  const x = app(c, t);
  // A dictation's own recording waits, too: each is a note of its own.
  x.d.pending.create();
  x.d.pending.append(Buffer.alloc(64000, 5));
  x.d.pending.close();
  await x.calls.adopt();
  assert.equal(x.notes.get('c1').status, 'needs attention');
  assert.equal(x.notes.get('c2').text, 'only words');
  assert.equal(fs.statSync(x.recording).size, 64000, 'the recording is as it was');
  await x.d.discard();
  assert.equal(x.notes.get('c1').status, 'needs attention', 'discarding that one is not discarding this one');
  assert.ok(x.calls.has('c1'));
  assert.equal(x.d.hasSavedRecording(), false);
  await x.d.start();
  assert.equal(x.d.state, 'recording', x.d.detail);
  // Written down while a dictation records: the dictation doesn't notice.
  await x.calls.retry('c1');
  assert.equal(x.notes.get('c1').status, 'complete');
  assert.equal(x.d.state, 'recording');
});

test('aCallsNoteIsDiscardedWithItsSoundAndKeepsTheWordsItHad', async (t) => {
  const c = new TvCall(t);
  c.modelDown = true;
  await c.tv(20, false);
  await c.kill();
  const x = app(c, t);
  await x.calls.adopt();
  await x.calls.discard('c1');
  assert.equal(x.notes.get('c1').status, 'audio discarded');
  assert.equal(line(x, 'c1').problem, false);
  assert.deepEqual(x.again().kept(), []);
  // One with words: they stay, as a note like any other.
  fs.mkdirSync(path.join(c.root, 'c3'));
  fs.writeFileSync(path.join(c.root, 'c3', '00000001.pcm'), Buffer.alloc(32000, 5));
  fs.writeFileSync(path.join(c.root, 'c3', CallSounds.STATE), JSON.stringify({ words: 'some words', from: 0 }));
  await x.calls.adopt();
  await x.calls.discard('c3');
  assert.equal(x.notes.get('c3').status, 'complete');
  assert.equal(x.notes.get('c3').original, 'some words');
});

test('aCallsNoteSurvivesTheAppStoppingAtAnyStep', async (t) => {
  const c = new TvCall(t);
  c.modelDown = true;
  await c.tv(20, false);
  await c.kill();
  const x = app(c, t);
  await x.calls.adopt();
  // Quit while it's written down: still there to retry, after the restart too.
  let goOn;
  x.wait = new Promise((r) => (goOn = r));
  const writing = x.calls.retry('c1');
  await sleep(20);
  assert.ok(x.calls.busy('c1'));
  await assert.rejects(x.calls.discard('c1'), /Wait until/);
  await x.calls.retry('c1'); // Tapped again: nothing twice.
  x.calls = x.again();
  await x.calls.adopt();
  assert.ok(line(x, 'c1').problem);
  x.wait = null;
  goOn();
  await writing;
  assert.equal(x.notes.get('c1').status, 'complete');
  // Written down, then stopped before its sound was deleted: tidied up at the next start.
  x.calls = x.again();
  fs.mkdirSync(path.dirname(x.calls.file('c1')), { recursive: true });
  fs.writeFileSync(x.calls.file('c1'), Buffer.alloc(3200));
  x.calls = x.again();
  await x.calls.adopt();
  assert.equal(x.calls.has('c1'), false);
  assert.equal(x.notes.get('c1').status, 'complete');
});

test('lastWordsThatCouldNotBeWrittenDownStayForANote', async (t) => {
  const c = new TvCall(t);
  c.modelDown = true;
  await c.tv(90, false);
  c.s.end();
  await c.until(() => c.log.some((e) => e.includes("couldn't be written down: not sent")));
  assert.ok(c.s.reasons().some((r) => r.text.includes('Their recording is in your notes, to retry')));
  assert.ok(await c.s.awaitSettled(5000));
  assert.equal(await c.sounds.close(), true);
  const left = await CallSounds.gather(c.dir);
  assert.equal(left.words, '');
  assert.equal(words(fs.readFileSync(left.sound)), upTo(c.second));
});

// ------------------------------------------------------------------ what the independent review found

/** The words before the sound and those of the sound, as the call's note has them. */
async function note(dir) {
  const left = await CallSounds.gather(dir);
  return (left.words + ' ' + (left.sound ? words(fs.readFileSync(left.sound)) : '')).trim();
}

async function hangUp(c) {
  c.s.end();
  await c.until(() => c.log.some((e) => e.includes("couldn't be written down: not sent")));
  await c.s.awaitSettled(5000);
}

const said = (c, what) => c.s.reasons().some((r) => r.text.includes(what));

test('aFullDiskAtHangUpIsTriedOnceMoreSoItIsInTheNote', async (t) => {
  const c = new TvCall(t);
  c.modelDown = true;
  await c.tv(125, false);
  await c.settle();
  c.diskFull = true;
  await c.tv(130, false);
  await c.settle();
  await hangUp(c);
  c.diskFull = false; // Room again, and nothing has been written since.
  assert.equal(await c.sounds.close(), true);
  assert.equal(await note(c.dir), upTo(c.second));
});

test('aDiskStillFullAtHangUpSaysWhatIsInTheNotesAndWhatIsNot', async (t) => {
  const c = new TvCall(t);
  c.modelDown = true;
  await c.tv(125, false);
  await c.settle();
  c.diskFull = true;
  await c.tv(130, false);
  await hangUp(c);
  assert.ok(!said(c, 'Their recording is in your notes, to retry'), 'not all of it is');
  const m = /Storage is full: (\d+) s of their recording are in your notes, to retry; (\d+) s couldn't be stored/.exec(c.s.reasons().map((r) => r.text).join('\n'));
  assert.ok(m, c.s.reasons().map((r) => r.text).join('\n'));
  assert.ok(Math.abs(Number(m[1]) + Number(m[2]) - 255) <= 2);
  assert.equal(await c.sounds.close(), true);
  assert.ok(Math.abs(c.sounds.lost() / HandsFree.BYTES_PER_SECOND - Number(m[2])) <= 1);
  assert.ok(Math.abs((await note(c.dir)).split(' ').length - Number(m[1])) <= 2);
});

test('aDiskFullFromTheStartSaysNothingIsInTheNotes', async (t) => {
  const c = new TvCall(t);
  const x = app(c, t);
  c.modelDown = true;
  c.diskFull = true;
  c.room = -1; // Not a byte.
  await c.tv(90, false);
  await hangUp(c);
  assert.ok(!said(c, 'is in your notes, to retry'));
  assert.ok(said(c, "Storage is full: their recording (90 s) couldn't be stored, it isn't in your notes"));
  await x.leftovers.close(c.sounds);
  assert.equal(x.notes.size, 0);
  assert.deepEqual(x.problems.map((p) => p.text), ["90 s of what you said in a call couldn't be stored, storage was full: they're lost."]);
});

test('aKillRightAfterASendWordLeavesNoneOfTheWordsSent', async (t) => {
  const c = new TvCall(t);
  const l = live(c);
  c.s.segmenter.pauseFrames = 250; // The pause that ends the stretch is 5 s, as in the app.
  await c.tv(6, false);
  c.quiet(400);
  l.t.push('over');
  c.s.liveText(l.text());
  for (let i = 0; i < 150 && c.sent.length === 0; i++) {
    c.quiet(20);
    await sleep(10);
  }
  await c.until(() => c.log.some((e) => e.startsWith('sent ')));
  await c.sounds.settle();
  const gone = c.second;
  const copy = c.root + '-copy';
  t.after(() => fs.rmSync(copy, { recursive: true, force: true }));
  fs.cpSync(c.dir, copy, { recursive: true });
  assert.equal(await note(copy), '', 'still the same stretch, and all of it went');
  // More in the same breath, then the kill: only that is left.
  c.frames = 0;
  await c.tv(5, false);
  await c.kill();
  const rest = await note(c.dir);
  assert.ok(rest.startsWith('w' + gone + ' ') && !rest.includes('w' + (gone - 1) + ' '), rest);
});

test('aStoredPartThatCannotBeReadHoldsNothingUpAndIsKept', async (t) => {
  const c = new TvCall(t);
  c.modelDown = true;
  await c.tv(400, false);
  await c.settle();
  const first = path.join(c.dir, fs.readdirSync(c.dir).filter((n) => n.endsWith('.pcm')).sort()[0]);
  const lost = words(fs.readFileSync(first)).split(' ').length;
  fs.truncateSync(first, 5 * HandsFree.BYTES_PER_SECOND);
  c.modelDown = false;
  c.s.sendNow();
  await c.until(() => c.sent.length === 1);
  assert.equal(c.sent[0], upTo(c.second).slice(upTo(lost).length + 1));
  assert.ok(said(c, "of what you said can't be read from storage: the rest goes without it. Its recording comes to your notes after the call"));
  // The next message goes as ever, and says nothing of it again.
  c.frames = 0;
  const before = c.second;
  await c.tv(20, false);
  c.s.sendNow();
  await c.until(() => c.sent.length === 2);
  assert.ok(c.sent[1].startsWith('w' + before + ' '), c.sent[1]);
  assert.equal(c.s.reasons().filter((r) => r.text.includes("can't be read from storage")).length, 1);
  c.s.end();
  await c.s.awaitSettled(5000);
  assert.equal(await c.sounds.close(), true);
  assert.equal(await note(c.dir), upTo(5), 'what can be read of it');
});

test('afterAFullDiskTheWordsAndTheStretchGoingOnAreMadeUpFor', async (t) => {
  const c = new TvCall(t);
  c.sounds.going(Buffer.alloc(6400, 1));
  await c.sounds.settle();
  c.diskFull = true;
  c.sounds.going(Buffer.alloc(6400, 2)); // Half of it is written.
  c.sounds.keep([], 'words that wait');
  await c.sounds.settle();
  c.diskFull = false;
  c.sounds.going(Buffer.alloc(6400, 3));
  await c.sounds.settle();
  // A kill now: no gap, nothing twice, and the words are there.
  const left = await CallSounds.gather(c.dir);
  assert.equal(left.words, 'words that wait');
  assert.deepEqual(fs.readFileSync(left.sound), Buffer.concat([1, 2, 3].map((n) => Buffer.alloc(6400, n))));
});

test('aKillWhilePartsFromTheMiddleAreRemovedBringsNoneBack', async (t) => {
  const c = new TvCall(t);
  const [one, , three] = [1, 2, 3].map((n) => c.sounds.add(Buffer.alloc(400, n), false, false));
  await c.sounds.settle();
  const second = path.join(c.dir, '00000001.pcm');
  const was = fs.readFileSync(second);
  c.sounds.keep([one, three], 'two');
  await c.sounds.settle();
  fs.writeFileSync(second, was); // The kill came before its file was deleted.
  const left = await CallSounds.gather(c.dir);
  assert.equal(left.words, 'two');
  assert.deepEqual(fs.readFileSync(left.sound), Buffer.concat([Buffer.alloc(400, 1), Buffer.alloc(400, 3)]));
});

test('roomForALittleIsNotSaidAsRoomForAll', async (t) => {
  const c = new TvCall(t);
  c.diskFull = true;
  c.sounds.add(Buffer.alloc(64000, 1), false, false);
  await c.sounds.settle();
  c.room = 3200;
  for (let i = 0; i < 5; i++) c.sounds.going(Buffer.alloc(3200, 2));
  await c.sounds.settle();
  assert.ok(c.sounds.failing());
  assert.equal(c.log.filter((e) => e.startsWith("what you say can't be stored")).length, 1, 'said once');
  assert.ok(!c.log.includes('what you say is stored again'));
});

test('aSlowDiskHoldsUpNothing', async (t) => {
  const c = new TvCall(t);
  let goOn;
  const slow = new Promise((r) => (goOn = r));
  const write = c.sounds.write;
  c.sounds.write = async (...a) => (await slow, write(...a));
  await c.tv(3, false);
  c.quiet(1200);
  c.s.sendNow(); // Its files aren't written yet; the message goes all the same.
  await c.until(() => c.sent.length === 1);
  assert.equal(c.sent[0], 'w0 w1 w2');
  goOn();
  await c.sounds.settle();
  assert.equal(c.soundFiles(), 0);
});

// ------------------------------------------------------------------ what waits for the call

test('whatWaitsGoesOnceTheCallIsQuietOrAfterItsLongest', () => {
  assert.equal(CallWait.ms(CallWait.QUIET_MS * 2, true, true, 0, CallWait.MESSAGE_MS), CallWait.AGAIN_MS);
  assert.equal(CallWait.ms(CallWait.QUIET_MS, false, false, 0, CallWait.MESSAGE_MS), 0);
  assert.equal(CallWait.ms(0, false, false, CallWait.MESSAGE_MS, CallWait.MESSAGE_MS), 0);
  assert.equal(CallWait.ms(0, false, false, 0, Infinity), CallWait.QUIET_MS);
  assert.equal(CallWait.ms(0, false, false, CallWait.PROBLEM_MS - 60_000, CallWait.PROBLEM_MS), 60_000);
  assert.equal(CallWait.ms(0, true, true, CallWait.MESSAGE_MS * 2, CallWait.MESSAGE_MS), CallWait.SOON_MS, 'a message on its way comes first');
});

test('aCallIsQuietOnlyWithNothingSaidSentOrWaitedFor', async (t) => {
  const c = new TvCall(t);
  c.quiet(60_000);
  assert.ok(c.s.quietMs() >= 58_000, String(c.s.quietMs()));
  await c.tv(20, false);
  assert.equal(c.s.quietMs(), 0);
  c.quiet(1200);
  await c.settle();
  c.s.sendNow();
  await c.until(() => c.sent.length === 1);
  c.quiet(5000);
  assert.ok(c.s.isWorking(), 'its reply is waited for');
  assert.equal(c.s.quietMs(), 0);
});

/** A TV without live transcription: something of it is always being written down. */
test('soundAlwaysBeingWrittenDownHoldsNothingPastItsLongest', async (t) => {
  const c = new TvCall(t);
  let goOn;
  c.writing = new Promise((r) => (goOn = r));
  await c.tv(355, false);
  await c.tv(10, false);
  await c.until(() => c.s.isWorking());
  const wait = (waited) => CallWait.ms(c.s.quietMs(), c.s.isWorking(), c.s.onItsWay(), waited, CallWait.MESSAGE_MS);
  assert.equal(c.s.onItsWay(), false);
  assert.equal(wait(0), CallWait.AGAIN_MS);
  assert.equal(wait(CallWait.MESSAGE_MS), 0);
  c.s.sendNow();
  assert.equal(c.s.onItsWay(), true, 'now a message is');
  c.writing = null;
  goOn();
  await c.until(() => c.sent.length === 1);
});

// ------------------------------------------------------------------ hanging up while a check is at it

/** Its final text comes only once it's let go; asked again meanwhile, it has nothing (as the real ones). */
class SlowLive extends LiveText {
  constructor(c) {
    super(c);
    this.more = '';
    this.asked = false;
    this.comes = new Promise((r) => (this.letGo = r));
  }
  async take() {
    const t = await super.take();
    if (this.asked) return t;
    this.asked = true;
    await this.comes;
    return t + this.more + (this.toTheEnd ? ' ' + (await super.take()) : '');
  }
}

/** Three seconds of words ending with last, and then what makes a check take the final text; back while it's still coming. */
async function takes(t, last, then) {
  const c = new TvCall(t);
  const { sendQuietMs, endQuietMs } = HandsFreeSession;
  Object.assign(HandsFreeSession, { sendQuietMs: 0, endQuietMs: 0 });
  t.after(() => Object.assign(HandsFreeSession, { sendQuietMs, endQuietMs }));
  c.s.judge = async (said) => (said.endsWith('goodbye') ? { choice: 'end', send: 0, end: 0.99 } : { choice: 'over', send: 0.99, end: 0 });
  const l = new SlowLive(c);
  await c.tv(3, false);
  c.quiet(400);
  l.t.push(...last);
  then(c, l);
  await c.until(() => l.asked);
  return c;
}

const phrase = (c, l) => c.s.liveText(l.text());
const texts = (c) => c.s.reasons().map((r) => r.text);
const saidSent = (c) => texts(c).some((r) => r.startsWith('Sent'));

/** You hang up now, the final text comes after it: all of it goes, once, and only then is it said. */
async function hangsUp(c, expected) {
  c.s.end();
  await sleep(50);
  assert.ok(!saidSent(c), texts(c).join('\n'));
  c.s.live.letGo();
  await c.s.awaitSettled(5000);
  await c.settle();
  assert.ok(await c.s.sendLeftover(c.now));
  assert.deepEqual(c.sent, [expected], c.log.join('\n'));
  assert.ok(texts(c).includes('Sent ✓ before the call ended'));
  assert.equal(await c.sounds.close(), false, 'nothing left');
}

for (const [name, last, then, more, expected] of [
  ['overThenHangingUpSendsItOnce', ['over'], phrase, '', 'w0 w1 w2'],
  ['anEndWordThenHangingUpSendsItOnce', ['goodbye'], phrase, '', 'w0 w1 w2'],
  ['aPhraseThatWasNoEndingThenHangingUpSendsItOnce', ['over'], phrase, ' and then', 'w0 w1 w2 over and then'],
  ['sendThenHangingUpSendsItOnce', [], (c) => c.s.sendNow(), '', 'w0 w1 w2'],
  ['aSendWordFoundAtAPauseThenHangingUpSendsItOnce', ['over'], (c) => c.quiet(1500), '', 'w0 w1 w2'],
])
  test(name, async (t) => {
    const c = await takes(t, last, then);
    c.s.live.more = more;
    await hangsUp(c, expected);
  });

test('onlyOverThenHangingUpSendsNothing', async (t) => {
  const c = await takes(t, ['over'], (x, l) => {
    l.t = ['over'];
    phrase(x, l);
  });
  c.s.end();
  c.s.live.letGo();
  await c.s.awaitSettled(5000);
  assert.deepEqual(c.sent, []);
});

test('overThenACancelledCallSendsAndKeepsNothing', async (t) => {
  const c = await takes(t, ['over'], phrase);
  c.s.end(false);
  c.s.live.letGo();
  await c.s.awaitSettled(5000);
  await sleep(50);
  assert.deepEqual(c.sent, []);
  assert.equal(await c.sounds.close(), false);
});

test('overThenHangingUpThatDoesntArriveIsANote', async (t) => {
  const was = HandsFreeSession.leftoverRetryMs;
  HandsFreeSession.leftoverRetryMs = 10;
  t.after(() => (HandsFreeSession.leftoverRetryMs = was));
  const c = await takes(t, ['over'], phrase);
  const x = app(c, t);
  c.down = true;
  c.s.end();
  c.s.live.letGo();
  await c.s.awaitSettled(5000);
  assert.equal(await c.s.sendLeftover(c.now), false);
  assert.ok(!saidSent(c), texts(c).join('\n'));
  await x.leftovers.close(c.sounds);
  assert.deepEqual([...x.notes.values()].map((n) => n.text), ['w0 w1 w2']);
});

test('aKillWhileTheFinalTextComesAfterHangingUpKeepsItOnce', async (t) => {
  const c = await takes(t, ['over'], phrase);
  const copy = async () => {
    await c.sounds.settle();
    const to = fs.mkdtempSync(path.join(c.root, 'copy-'));
    for (const n of fs.readdirSync(c.dir)) fs.copyFileSync(path.join(c.dir, n), path.join(to, n));
    return CallSounds.gather(to);
  };
  c.s.end();
  const before = await copy();
  assert.equal((before.words + ' ' + words(fs.readFileSync(before.sound))).trim(), 'w0 w1 w2', 'its sound');
  let answers;
  const service = new Promise((r) => (answers = r));
  const send = c.s.sender.send;
  c.s.sender.send = async (...a) => {
    await service;
    return send(...a);
  };
  c.s.live.letGo();
  await c.until(() => c.log.some((e) => e.includes("it goes with the call's end")));
  await sleep(30);
  const after = await copy();
  answers();
  assert.equal(after.words, 'w0 w1 w2', 'its words');
  assert.equal(after.sound, null);
  await c.s.awaitSettled(5000);
});

test('hangingUpWhileWhatLiveTranscriptionMissedIsWrittenDownSendsItOnce', async (t) => {
  const c = new TvCall(t);
  new LiveText(c).deaf = true;
  let goOn;
  c.writing = new Promise((r) => (goOn = r));
  await c.tv(3, false);
  c.s.sendNow();
  await c.until(() => c.log.some((e) => e.startsWith('no live text for')));
  c.s.end();
  await sleep(20);
  goOn();
  await c.s.awaitSettled(5000);
  await c.settle();
  assert.ok(await c.s.sendLeftover(c.now));
  assert.deepEqual(c.sent, ['w0 w1 w2']);
});

test('hangingUpDuringACatchUpSendsItOnce', async (t) => {
  const c = new TvCall(t);
  away(c);
  await c.tv(5, false);
  c.quiet(1200);
  await c.settle();
  let goOn;
  c.writing = new Promise((r) => (goOn = r));
  again(c);
  c.quiet(200); // The turn is cut at a frame.
  await c.until(() => c.s.transcribing > 0);
  await sleep(20);
  c.s.end();
  await sleep(20);
  goOn();
  await c.s.awaitSettled(5000);
  await c.settle();
  assert.ok(await c.s.sendLeftover(c.now));
  assert.deepEqual(c.sent, [upTo(c.second)]);
});

/** The real live transcription: "over", then End while its final text is on the way. */
test('overThenHangingUpWithTheRealProtocols', async (t) => {
  const SS = require('../src/core/streaming-speech');
  for (const model of [SS.AAI_PRO, SS.ELEVEN]) {
    const c = new TvCall(t);
    c.s.segmenter.pauseFrames = 250;
    let asked = 0;
    const l = SS.create(model, 'k', []);
    l.socket = { open: () => true, buffered: () => 0, send: () => asked++, close() {} };
    l.audio = l.speech = l.close = () => {};
    l.changed = (w) => c.s.liveText(w);
    c.s.live = l;
    const say = (text, end) =>
      l.message(JSON.stringify(model === SS.ELEVEN ? { message_type: end ? 'committed_transcript' : 'partial_transcript', text } : { type: 'Turn', turn_order: 0, end_of_turn: end, transcript: text }));
    await c.tv(3, false);
    c.quiet(200);
    say('Please book the table. Over', false);
    for (let i = 0; i < 300 && !asked; i++) {
      c.quiet(20);
      await sleep(10);
    }
    c.s.end();
    await sleep(60);
    say('Please book the table. Over.', true);
    await c.s.awaitSettled(8000);
    assert.deepEqual(c.sent, ['Please book the table.'], c.log.slice(-20).join('\n'));
  }
});

// ------------------------------------------------------------------ the note says what is true

test('roomAgainAfterHangingUpIsSaid', async (t) => {
  const c = new TvCall(t);
  Object.assign(c, { modelDown: true, diskFull: true, room: -1 });
  await c.tv(90, false);
  await hangUp(c);
  assert.ok(said(c, "it isn't in your notes"));
  c.diskFull = false;
  assert.equal(await c.sounds.close(), true);
  c.s.soundsClosed();
  assert.ok(said(c, 'It could be stored after all: the recording of your last words is in your notes, to retry'));
  assert.equal(await note(c.dir), upTo(c.second));
});

test('aDamagedPartSaysHowMuchIsMissing', async (t) => {
  const c = new TvCall(t);
  const x = app(c, t);
  const s = c.sounds.add(Buffer.alloc(10 * HandsFree.BYTES_PER_SECOND, 1), false, false);
  await c.sounds.settle();
  fs.truncateSync(path.join(c.dir, '00000000.pcm'), 3 * HandsFree.BYTES_PER_SECOND);
  assert.ok(c.sounds.setAside(s));
  await x.leftovers.close(c.sounds);
  const [n] = x.notes.values();
  assert.equal(n.duration, 3);
  assert.match(n.transcribeFailed, /7 s of it can't be read from storage and are missing\./);
  assert.match(x.problems[0].text, /7 s of it can't be read/);
});

test('aDiskThatHangsHoldsTheEndUpForALimitedTime', async (t) => {
  const c = new TvCall(t);
  const x = app(c, t);
  const was = CallSounds.CallSounds.SETTLE_MS;
  CallSounds.CallSounds.SETTLE_MS = 100;
  t.after(() => (CallSounds.CallSounds.SETTLE_MS = was));
  c.modelDown = true;
  await c.tv(3, false);
  await c.sounds.settle();
  c.sounds.write = () => new Promise(() => {}); // For ever.
  await c.tv(3, false);
  const start = Date.now();
  const done = (async () => {
    await hangUp(c);
    await x.leftovers.close(c.sounds);
    return true;
  })();
  assert.equal(await Promise.race([done, sleep(5000)]), true, 'the end goes on');
  assert.ok(Date.now() - start < 5000);
  assert.ok(said(c, "Storage doesn't respond: ") && !said(c, 'Storage is full'), texts(c).join('\n'));
  assert.ok(x.problems.some((p) => p.text.includes("storage didn't respond: they're lost")) && !x.problems.some((p) => p.text.includes('full')), JSON.stringify(x.problems));
});

// ------------------------------------------------------------------ a part without live words that couldn't be written down

/** Three seconds live transcription has no words for and the model fails on, then three it hears. */
async function missesAPart(t, last) {
  const c = new TvCall(t);
  const { sendQuietMs, endQuietMs } = HandsFreeSession;
  Object.assign(HandsFreeSession, { sendQuietMs: 0, endQuietMs: 0 });
  t.after(() => Object.assign(HandsFreeSession, { sendQuietMs, endQuietMs }));
  c.s.judge = async (said) => (said.endsWith('goodbye') ? { choice: 'end', send: 0, end: 0.99 } : { choice: 'over', send: 0.99, end: 0 });
  const l = new LiveText(c);
  l.deaf = true;
  c.downFor = 'w0';
  await c.tv(3, false);
  c.quiet(1500);
  await c.until(() => texts(c).some((r) => r.startsWith("Couldn't write down")));
  await c.settle();
  l.deaf = false;
  c.frames = 0;
  await c.tv(3, false);
  c.quiet(400);
  l.t.push(...last);
  return c;
}

async function ends(c) {
  if (c.s.state() !== State.ENDED) c.s.end();
  await c.s.awaitSettled(5000);
  return c.sounds.close();
}

for (const [how, last, then] of [
  ['over', ['over'], (c) => phrase(c, c.s.live)],
  ['send', [], (c) => c.s.sendNow()],
  ['overFoundAtAPause', ['over'], (c) => c.quiet(1500)],
  ['anEndWord', ['goodbye'], (c) => phrase(c, c.s.live)],
]) {
  test(how + 'SendsAPartThatCouldNotBeWrittenDownInItsPlace', async (t) => {
    const c = await missesAPart(t, last);
    c.downFor = null; // The model is back.
    then(c);
    await c.until(() => c.sent.length > 0);
    await c.settle();
    assert.equal(await ends(c), false, 'nothing left');
    assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4 w5']);
  });

  test(how + 'WithAPartThatStillCannotBeWrittenDownSendsTheRest', async (t) => {
    const c = await missesAPart(t, last);
    then(c);
    await c.until(() => c.sent.length > 0);
    await c.settle();
    assert.ok(said(c, " s of what you said couldn't be written down: the rest goes without it. Its recording comes to your notes after the call"), texts(c).join('\n'));
    assert.equal(await ends(c), true, 'a note');
    assert.deepEqual(c.sent, ['w3 w4 w5']);
    assert.equal(await note(c.dir), 'w0 w1 w2');
  });
}

test('hangingUpWhileTheMissedPartIsTriedOnceMoreSendsAllOnceInOrder', async (t) => {
  const c = await missesAPart(t, ['over']);
  c.downFor = null;
  let goOn;
  c.writing = new Promise((r) => (goOn = r));
  phrase(c, c.s.live);
  await c.until(() => c.s.live.text() === ''); // Its final text was taken.
  await sleep(20);
  c.s.end();
  await sleep(20);
  goOn();
  await c.s.awaitSettled(5000);
  await c.settle();
  assert.ok(await c.s.sendLeftover(c.now));
  assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4 w5']);
});

test('hangingUpWithAPartThatStillCannotBeWrittenDownSendsTheRest', async (t) => {
  const c = await missesAPart(t, []);
  assert.equal(await ends(c), true);
  assert.deepEqual(c.sent, ['w3 w4 w5']);
  assert.ok(said(c, "Some of your last words couldn't be written down: their recording is in your notes, to retry"));
  assert.equal(await note(c.dir), 'w0 w1 w2');
});

// ------------------------------------------------------------------ hanging up: only what you said, once

function noise(c, ms) {
  for (let i = 0; i < ms / 20; i++) {
    c.s.frame(LOUD_FRAME);
    c.now += 20;
  }
}

async function endsNow(c) {
  await ends(c);
  await c.settle();
}

// A tap or a cough before End: too short to count as speech, so no model is asked what it "says".
test('aNoiseBeforeHangingUpIsNotWrittenDown', async (t) => {
  const c = new TvCall(t);
  new LiveText(c);
  noise(c, 100);
  c.quiet(60);
  await endsNow(c);
  assert.equal(c.biggest, 0, 'no request');
  assert.deepEqual(c.sent, []);
  assert.ok(said(c, "Didn't count as speech: too short"), texts(c).join('\n'));
});

/** 100 ms with a word in it. */
function shortWord(c) {
  c.s.frame(frame(LOUD, c.second++));
  c.now += 20;
  noise(c, 80);
  c.quiet(60);
}

// Without live transcription nothing else heard it: a very short last word is written down.
for (const [name, live] of [
  ['aShortLastWordWithoutLiveTranscriptionIsWrittenDown', null],
  ['aShortLastWordGoesWhenLiveTranscriptionIsAway', { away: true }],
  ['aShortLastWordGoesWhenLiveTranscriptionFailsAtTheEnd', { deaf: true }],
])
  test(name, async (t) => {
    const c = new TvCall(t);
    if (live) {
      const l = Object.assign(new LiveText(c), live);
      l.take = async () => {
        l.failed = true;
        throw new Error('the connection is gone');
      };
    }
    shortWord(c);
    await endsNow(c);
    assert.deepEqual(c.sent, ['w0'], c.log.join('\n'));
  });

/** Too short to count, but live transcription heard a word in it: that goes. */
test('aShortWordLiveTranscriptionHeardGoesWhenHangingUp', async (t) => {
  const c = new TvCall(t);
  const l = new LiveText(c);
  noise(c, 100);
  l.t.push('yes');
  c.quiet(60);
  await endsNow(c);
  assert.deepEqual(c.sent, ['yes']);
  assert.equal(c.biggest, 0, 'no request');
});

test('speechLiveTranscriptionMissedIsWrittenDownWhenHangingUp', async (t) => {
  const c = new TvCall(t);
  new LiveText(c).deaf = true;
  await c.tv(2, false);
  await endsNow(c);
  assert.deepEqual(c.sent, ['w0 w1']);
});

/** Send, and you talk on while its final text comes: that text has those words too. */
async function talksOn(t, last, then) {
  const c = await takes(t, last, then);
  c.s.live.toTheEnd = true;
  c.frames = 0;
  await c.tv(2, false);
  c.s.live.letGo();
  return c;
}

const send = (c) => c.s.sendNow();

async function sentOnce(c) {
  await c.until(() => c.sent.length > 0);
  await c.settle();
  assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4']);
}

test('sendWhileTalkingOnThenHangingUpSendsItOnce', async (t) => {
  const c = await talksOn(t, [], send);
  await sentOnce(c);
  await endsNow(c);
  assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4'], c.log.join('\n'));
});

test('aPauseWhileTheFinalTextComesDoesNotSendItTwice', async (t) => {
  const c = await takes(t, [], send);
  c.s.live.toTheEnd = true;
  c.frames = 0;
  await c.tv(2, false);
  c.quiet(1500); // That stretch ends before the final text is there.
  c.s.live.letGo();
  await sentOnce(c);
  await endsNow(c);
  assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4'], c.log.join('\n'));
});

test('sendWhileTalkingOnAndHangingUpBeforeTheFinalTextSendsItOnce', async (t) => {
  const c = await takes(t, [], send);
  c.s.live.toTheEnd = true;
  c.frames = 0;
  await c.tv(2, false);
  await hangsUp(c, 'w0 w1 w2 w3 w4');
});

test('overAtAPauseAndTalkingOnThenHangingUpSendsItOnce', async (t) => {
  const c = await talksOn(t, ['over'], (x) => x.quiet(1500));
  await c.until(() => c.log.some((e) => e.startsWith('you went on talking')));
  await c.settle();
  await endsNow(c);
  assert.deepEqual(c.sent, ['w0 w1 w2 over w3 w4'], c.log.join('\n'));
});

test('whatIsSaidAfterSendGoesOnceWhenHangingUp', async (t) => {
  const c = await talksOn(t, [], send);
  await sentOnce(c);
  await c.tv(2, false);
  await endsNow(c);
  assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4', 'w5 w6'], c.log.join('\n'));
});

test('whatIsSaidAfterSendGoesOnceWithTheNextSend', async (t) => {
  const c = await talksOn(t, [], send);
  await sentOnce(c);
  await c.tv(2, false);
  c.quiet(1500);
  await c.settle();
  send(c);
  await c.until(() => c.sent.length === 2);
  await c.settle();
  await endsNow(c);
  assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4', 'w5 w6'], c.log.join('\n'));
});

/** The words after Send are in no live text: they're in the sound after it, and only that is written down. */
test('whatIsSaidAfterSendAndMissedByLiveTranscriptionGoesOnce', async (t) => {
  for (const pause of [true, false]) {
    const c = await talksOn(t, [], send);
    await sentOnce(c);
    c.s.live.deaf = true;
    await c.tv(2, false);
    if (pause) c.quiet(1500);
    await c.settle();
    await endsNow(c);
    assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4', 'w5 w6'], c.log.join('\n'));
  }
});

/** The model failed on a part without live words, and then its live words came after all. */
test('liveWordsThatComeAfterTheFailureStandForThePart', async (t) => {
  const c = new TvCall(t);
  const l = new LiveText(c);
  l.deaf = true;
  c.downFor = 'w0';
  await c.tv(3, false);
  c.quiet(1500);
  await c.until(() => said(c, "Couldn't write down"));
  await c.settle();
  l.deaf = false;
  l.t.push('w0 w1 w2');
  c.s.liveText('w0 w1 w2');
  c.downFor = null;
  c.frames = 0;
  await c.tv(3, false);
  send(c);
  await c.until(() => c.sent.length > 0);
  await c.settle();
  await endsNow(c);
  assert.deepEqual(c.sent, ['w0 w1 w2 w3 w4 w5'], c.log.join('\n'));
});

/** What live transcription hears over a reply and that doesn't stop it (its echo, an "okay") isn't your message. */
test('hangingUpDuringAReplySendsNothingHeardOverIt', async (t) => {
  const c = await takes(t, ['over'], phrase);
  const l = c.s.live;
  l.letGo();
  await c.until(() => c.sent.length > 0);
  c.quiet(1500); // The stretch with "over" ends.
  await c.settle();
  c.s.reply(c.s.lastRequest(), 'The answer is long.');
  await c.until(() => c.s.state() === State.READING);
  l.t.push('the answer');
  c.s.liveText('the answer');
  await endsNow(c);
  assert.deepEqual(c.sent, ['w0 w1 w2'], c.log.join('\n'));
});
