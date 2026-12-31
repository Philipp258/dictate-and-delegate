'use strict';
// Port of Pieces.java. Writes down speech while it is said, without a live connection: the sound is
// cut at pauses, and each piece goes out as an ordinary request to a model for finished recordings.
// To SpeechLine it is a socket like any other (openSocket), so breaks, kept sound and the services
// that take over work as they do for the live ones; LiveSpeech.Pieces reads what it says.
//
// A piece alone is written down badly, as the model doesn't know what it is about. So each request
// has all the sound since the last fixed point (the window), and its text replaces the one before.
// The window is fixed, and becomes a line, when it would get longer than WINDOW, after a long pause,
// or when somebody asks for the words (finish).
//
// ask(pcm, { signal }) → Promise of { text, cost }: writes a stretch of sound down.
// check() → Promise: is the service there, and does it take the key? Rejects like a refused socket.
//
// The sound comes in frames of 100 ms, each with one more byte: 1 when somebody may speak in it (VoiceNet.perhaps).

const { setTimeout: sleep } = require('timers/promises');
const { held } = require('./openrouter');

/** Everything here counts in frames of 100 ms, as SpeechLine sends them. */
const FRAME_MS = 100,
  FRAME = 3200;
/** A window of sound is at most this long. */
const WINDOW = 250;
/** So long without a voice is a pause; a piece begins a little before its first frame with one, for a soft beginning. */
const PAUSE = 7,
  BEFORE = 4;
/** Without a pause (someone talks on, or a television does) it is cut after LONGEST, at the quietest frame of the last LOOK. */
const LONGEST = 120,
  LOOK = 40;
/** After so long without a voice what comes next is a new thought: the window is fixed. */
const SILENCE = 80;
/** Asked to hurry (somebody waits for the words), it cuts after so much sound without waiting for a pause, at the quietest frame of the last LOOK_SOON; for at most HURRY_FOR. */
const HURRY = 15,
  LOOK_SOON = 8,
  HURRY_FOR = 100;
/** How long a request may take, the first try and the second. */
const PATIENCE_MS = [8000, 15_000];
/** OpenRouter has the credit set aside for another request (the second listen for the send word, a voice): asked again after these. Together shorter than LATE_MS. */
const HELD_MS = [500, 1000, 2000];
/** Without an answer for so long the connection counts as broken for whoever looks, while the request goes on: as with a live one (SpeechLine.DEAD_MS). */
const LATE_MS = 5000;

class Pieces {
  constructor({ ask, listener, patience = PATIENCE_MS, late = LATE_MS }) {
    Object.assign(this, { ask, listener, patience, late });
    /** The sound from frame `base` on, and how many frames came. */
    this.sound = [];
    this.base = this.frames = 0;
    /** How loud the last ones were. */
    this.levels = [];
    /** The piece going on begins here (-1: none), the last frame with a voice, and what is cut already ends here. */
    this.begin = this.last = -1;
    this.free = 0;
    this.fixed = true;
    /** Somebody waits for the words: since when, and until when that counts. */
    this.hurryAt = this.hurryTo = 0;
    /** What is to be done, in order: { cut: [from, to], said }, { fix }, { finish: frame }, { end }, { quiet: frame }. */
    this.todo = [];
    this.working = false;
    /** The window: where it begins (-1: none), how far its text goes, and the text. */
    this.start = -1;
    this.to = 0;
    this.text = '';
    this.pinged = 0;
    this.over = false;
    this.abort = new AbortController();
  }

  // ---------------------------------------------------------------- as a socket

  send(what) {
    if (this.over) throw new Error('closed');
    if (Buffer.isBuffer(what)) this.hear(what);
    else if (what === 'hurry') {
      if (this.hurryTo <= this.frames) this.hurryAt = this.frames;
      this.hurryTo = this.frames + HURRY_FOR;
    } else if (what === 'fix') this.add({ fix: true });
    else {
      this.rest();
      this.add({ [what]: this.frames }); // "finish" or "end"
    }
  }

  open() {
    return !this.over;
  }

  close() {
    this.over = true;
    this.abort.abort();
  }

  buffered() {
    return 0;
  }

  /** It is here, whatever the network does: a request that fails says so itself. */
  lastFrameAt() {
    return Date.now();
  }

  ping(number = 0) {
    this.pinged = number;
  }

  ponged() {
    return this.pinged;
  }

  // ---------------------------------------------------------------- cutting

  hear(frame) {
    const i = this.frames++,
      pcm = Buffer.from(frame.subarray(0, FRAME));
    this.sound.push(pcm);
    this.levels.push(level(pcm));
    if (this.levels.length > LOOK) this.levels.shift();
    if (frame[FRAME]) {
      this.last = i;
      if (this.begin < 0) this.begin = Math.max(this.free, i - BEFORE);
    }
    if (this.begin >= 0) {
      if (i - this.last >= PAUSE) {
        if (this.last >= this.begin) this.cut(this.begin, i + 1);
        else this.begin = -1; // Cut without a pause, and then nothing more was said.
      } else if (i + 1 - this.begin >= LONGEST) this.cut(this.begin, this.quietest(LOOK) + 1, true);
      else if (i < this.hurryTo && i + 1 - this.begin >= HURRY && !this.working) this.cut(this.begin, this.quietest(LOOK_SOON) + 1, true);
    } else {
      if (!this.fixed && i + 1 - this.free >= SILENCE) {
        this.fixed = true;
        this.add({ fix: true });
      }
      if (i % 2 === 0) this.add({ quiet: i + 1 });
    }
    this.forget();
  }

  /** Sound that no window can begin with any more. */
  forget() {
    if (this.start >= 0 || this.working || this.todo.some((t) => t.cut)) return;
    const from = this.begin < 0 ? this.frames - BEFORE : this.begin;
    if (from <= this.base) return;
    this.sound.splice(0, from - this.base);
    this.base = from;
  }

  /** goesOn: the speech does, right behind it. */
  cut(from, to, goesOn = false) {
    this.add({ cut: [from, to], said: goesOn ? to : this.last + 1 });
    this.free = to;
    this.begin = goesOn ? to : -1;
    this.fixed = false;
  }

  /** What was said so far is a piece, without waiting for the pause behind it. */
  rest() {
    if (this.begin >= 0 && this.begin < this.frames) this.cut(this.begin, this.frames);
    this.begin = -1;
    this.fixed = true; // Whoever asks fixes the window.
  }

  quietest(look) {
    const last = this.levels.slice(-look);
    return this.frames - last.length + last.lastIndexOf(Math.min(...last));
  }

  // ---------------------------------------------------------------- writing down

  add(what) {
    const last = this.todo.at(-1);
    if (what.quiet && last && last.quiet) last.quiet = what.quiet;
    else this.todo.push(what);
    if (!this.working) this.work();
  }

  /** One request at a time: what was cut meanwhile goes together in the next one. */
  async work() {
    this.working = true;
    try {
      await null; // What is asked for together with a piece is there, too.
      while (this.todo.length && !this.over) await this.next(this.todo.shift());
    } catch (ex) {
      if (this.over) return;
      this.fix(); // What is written down stays; the rest is heard again.
      this.over = true;
      const { code, final } = problem(ex);
      if (code === 'offline') this.listener.ended(1006, String((ex && ex.message) || ex));
      else this.say({ type: 'error', code, message: String((ex && ex.message) || ex), again: !final });
    } finally {
      this.working = false;
    }
  }

  async next(what) {
    if (what.cut) return this.write(what);
    if (what.quiet) return this.say({ type: 'quiet', to: what.quiet * FRAME_MS, done: this.start < 0 ? Math.max(0, what.quiet - BEFORE) * FRAME_MS : -1 });
    this.fix();
    if (what.finish) this.say({ type: 'nothing', to: what.finish * FRAME_MS });
    if (what.end) this.say({ type: 'finished' });
  }

  async write({ cut: [from, to], said }) {
    if (this.start >= 0 && to - this.start > WINDOW) this.fix();
    if (this.start < 0) {
      this.start = from;
      this.sound.splice(0, from - this.base);
      this.base = from;
    }
    while (this.todo.length && (this.todo[0].quiet || (this.todo[0].cut && this.todo[0].cut[1] - this.start <= WINDOW))) {
      const more = this.todo.shift();
      if (more.cut) ({ cut: [, to], said } = more);
    }
    const pcm = Buffer.concat(this.sound.slice(this.start - this.base, to - this.base));
    const late = setTimeout(() => this.isLate(`no answer for ${this.late / 1000} s`), this.late);
    const { text, cost } = await this.twice(pcm).finally(() => clearTimeout(late));
    if (this.over) return;
    const words = String(text || '').trim();
    if (!words && this.text) {
      // It had words for the first part of this sound already: they stay, and the rest is asked for alone.
      const heard = this.to;
      this.say({ type: 'cost', cost: cost || 0 });
      this.fix();
      return this.write({ cut: [heard, to], said });
    }
    this.to = to;
    this.text = words;
    if (to > this.hurryAt) this.hurryTo = 0;
    this.say({ type: 'text', text: words, to: to * FRAME_MS, said: said * FRAME_MS, cost: cost || 0 });
  }

  /** A request that breaks is made again at once: on a phone network that happens, and the next one usually gets through. */
  async twice(pcm) {
    try {
      for (let i = 0; ; i++)
        try {
          return await this.once(pcm, this.patience[0]);
        } catch (ex) {
          if (this.over || i >= HELD_MS.length || !held(ex)) throw ex;
          await sleep(HELD_MS[i], undefined, { signal: this.abort.signal }); // Closed meanwhile: it ends here.
        }
    } catch (ex) {
      if (this.over || problem(ex).final) throw ex;
      this.isLate(String((ex && ex.message) || ex));
      return await this.once(pcm, this.patience[1]);
    }
  }

  async once(pcm, ms) {
    const late = AbortSignal.timeout(ms);
    const signal = AbortSignal.any([this.abort.signal, late]);
    let stop;
    const stopped = new Promise((_, no) => {
      stop = () => no(late.aborted ? Object.assign(new Error(`no answer for ${ms / 1000} s`), { late: true }) : new Error('closed'));
      signal.addEventListener('abort', stop, { once: true });
    });
    try {
      return await Promise.race([this.ask(pcm, { signal }), stopped]);
    } finally {
      signal.removeEventListener('abort', stop);
    }
  }

  /** The window's text won't change any more. */
  fix() {
    if (this.start < 0) return;
    const { text } = this,
      from = this.start * FRAME_MS,
      to = this.to * FRAME_MS;
    this.start = -1;
    this.text = '';
    if (to <= from) return; // Nothing came back for it yet.
    if (text) this.say({ type: 'line', text, from, to });
    else this.say({ type: 'quiet', to, done: to });
  }

  /** The words take longer than they should; they may still come. */
  isLate(message) {
    if (!this.over) this.say({ type: 'late', message });
  }

  say(message) {
    this.listener.message(JSON.stringify(message));
  }
}

/** How loud a frame is, in dB below full. */
function level(pcm) {
  let s = 0;
  for (let i = 0; i + 1 < pcm.length; i += 2) s += (pcm.readInt16LE(i) / 32768) ** 2;
  return 10 * Math.log10(s / (pcm.length / 2) + 1e-9);
}

/** What a failed request means to SpeechLine. */
function problem(ex) {
  const status = ex && ex.status;
  if (ex && ex.keyLimit) return { code: 'key_limit', final: true };
  if (ex && ex.keyRefused) return { code: 'key_refused', final: true };
  if (ex && ex.busy) return { code: 'provider_down', final: false };
  if (status === 402) return { code: 'service_no_credit', final: true };
  if (status === 403) return { code: 'key_refused', final: true };
  if (status >= 400 && status < 500 && status !== 408) return { code: 'provider_refused', final: true };
  return { code: status || (ex && ex.late) ? 'provider_down' : 'offline', final: false };
}

/** Like openSocket: resolves once the service is there. */
async function openPieces({ ask, check, listener, patience }) {
  try {
    await check();
  } catch (ex) {
    const { code, final } = problem(ex);
    throw code === 'offline' ? ex : Object.assign(new Error(ex.message, { cause: ex }), { code, fatal: final });
  }
  return new Pieces({ ask, listener, patience });
}

module.exports = { Pieces, openPieces, problem, FRAME, FRAME_MS, PATIENCE_MS };
