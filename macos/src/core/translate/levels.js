'use strict';
// What the translator reads from loudness alone: when somebody speaks (Voice activity, which ends
// turns) and, on the Mac, which of the two sources it came from (Sources): the microphone or what
// the Mac plays. Everything is counted in 20 ms frames of the sound itself, not by the clock, so
// sound that arrives in bursts is judged the same.

const FRAME_MS = 20;
/** Louder than the background by this much, and above this share of full scale: a voice. */
const OVER_NOISE = 2.5,
  FLOOR = 0.006;
/** Exact digital silence (a muted microphone, nothing playing) says nothing about the room. */
const DIGITAL_SILENCE = 1e-4;

/** Loudness (0..1, root mean square) of 16-bit little-endian PCM. */
function rms(pcm) {
  const n = pcm.length >> 1;
  if (!n) return 0;
  let sum = 0;
  for (let i = 0; i < n; i++) {
    const s = pcm.readInt16LE(i * 2);
    sum += s * s;
  }
  return Math.sqrt(sum / n) / 32768;
}

/** One stream's voice detection: the background adapts, down at once and up slowly. */
class Activity {
  constructor() {
    this.noise = 0.003;
    /** Frames so far, and the number of the last one with a voice in it. */
    this.frames = 0;
    this.lastVoice = 0;
    this.run = 0;
    this.quietBefore = 0;
  }

  /** The next frame's loudness; true: a voice. */
  push(level) {
    this.frames++;
    if (level < DIGITAL_SILENCE) {
      this.run = 0;
      return false;
    }
    if (level < this.noise) this.noise = Math.max(0.0005, 0.9 * this.noise + 0.1 * level);
    else this.noise = Math.min(this.noise * 1.01, 0.05);
    if (level <= Math.max(OVER_NOISE * this.noise, FLOOR)) {
      this.run = 0;
      return false;
    }
    if (this.run === 0) this.quietBefore = this.frames - this.lastVoice;
    this.run++;
    this.lastVoice = this.frames;
    return true;
  }

  quietMs() {
    return (this.frames - this.lastVoice) * FRAME_MS;
  }

  /** Somebody just began: 0.12 s of steady voice after at least 0.5 s of quiet. */
  began() {
    return this.run === 6 && this.quietBefore > 25;
  }
}

/** Frames remembered: a line is judged soon after it was said, or after a break of up to a minute. */
const KEEP = (120 * 1000) / FRAME_MS;
/** The Mac's sound reaches the microphone through the speakers up to this much later. */
const ECHO_TAIL = 15;
/** The microphone counts as you when it's this much louder than the echo would be. */
const OVER_ECHO = 2.5;

/**
 * Who spoke when, from two sources: "me" is the microphone, "them" what the Mac plays.
 *
 * With headphones the microphone hears only you. On speakers it hears both, but how much of the
 * Mac's sound comes back is about the same all the time: it is measured while the Mac plays (the
 * lower part of the microphone's loudness against the Mac's), and only what is clearly louder than
 * that is you.
 */
class Sources {
  constructor() {
    this.mic = new Activity();
    this.sys = new Activity();
    this.frames = 0;
    this.marks = new Uint8Array(KEEP);
    this.recent = [];
    this.ratios = [];
    /** How loud the Mac's sound comes back in the microphone (1: as loud); null: not known yet. */
    this.echo = null;
  }

  push(micLevel, sysLevel) {
    const mic = this.mic.push(micLevel);
    const sys = this.sys.push(sysLevel);
    this.recent.push(sysLevel);
    if (this.recent.length > ECHO_TAIL) this.recent.shift();
    const near = Math.max(...this.recent);
    const plays = near > Math.max(OVER_NOISE * this.sys.noise, FLOOR);
    if (sys) {
      this.ratios.push(micLevel / near);
      if (this.ratios.length > 1500) this.ratios.shift();
      if (this.ratios.length >= 50 && this.ratios.length % 25 === 0) {
        const sorted = [...this.ratios].sort((a, b) => a - b);
        this.echo = sorted[Math.floor(sorted.length * 0.4)];
      }
    }
    const me = mic && (!plays || (this.echo !== null && micLevel > OVER_ECHO * this.echo * near));
    this.marks[this.frames % KEEP] = (me ? 1 : 0) | (sys ? 2 : 0);
    this.frames++;
    return mic || sys;
  }

  /**
   * The same for one part of a longer stretch whose words have no times: from and to are shares
   * (0..1) of what was spoken in it, pauses left out.
   */
  part(fromMs, toMs, from, to) {
    const spoken = [];
    for (let i = Math.max(0, this.frames - KEEP, Math.floor(fromMs / FRAME_MS)); i < Math.min(this.frames, Math.ceil(toMs / FRAME_MS)); i++) if (this.marks[i % KEEP]) spoken.push(i);
    if (!spoken.length) return '';
    const at = (share) => spoken[Math.min(spoken.length - 1, Math.floor(share * spoken.length))] * FRAME_MS;
    return this.who(at(from), at(to) + FRAME_MS);
  }

  /** Who spoke between these times (ms of sound since the start): "me", "them", or "" when it isn't clear. */
  who(fromMs, toMs) {
    const from = Math.max(0, this.frames - KEEP, Math.floor(fromMs / FRAME_MS));
    const to = Math.min(this.frames, Math.ceil(toMs / FRAME_MS));
    let me = 0,
      them = 0,
      any = 0;
    for (let i = from; i < to; i++) {
      const m = this.marks[i % KEEP];
      if (m) any++;
      if (m & 1) me++;
      if (m & 2) them++;
    }
    if (any < 3) return '';
    if (me / any >= 0.6 && them / any < 0.4) return 'me';
    if (them / any >= 0.6 && me / any < 0.4) return 'them';
    return '';
  }
}

module.exports = { Activity, Sources, rms, FRAME_MS };
