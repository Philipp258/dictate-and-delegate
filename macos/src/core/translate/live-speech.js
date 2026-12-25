'use strict';
// The connection to a live speech service (Soniox, or Scribe over OpenRouter) for a conversation
// that may last hours: sound goes in, lines come out, and speech isn't lost when the connection is.
//
// The sound since the last finished words is kept (up to 90 s). When the connection breaks, a new
// one is tried after 1, 2, 4, then every 8 s, and gets that sound first. A refusal (key, credit,
// not allowed) isn't repeated: "refused" says why, and resume() tries again with the kept sound.
// The end waits for sound not written down yet, until it is or giveUp(); what is lost is marked.

const { openSocket } = require('../streaming-speech');
const { Soniox, Scribe } = require('./protocols');
const { FRAME_MS, rms } = require('./levels');

const KEEP_MS = 90_000;
/** Without a voice since the last line, only this much is kept: the start of the next word. */
const QUIET_KEEP_MS = 2000;
/** Sound goes out in pieces of this much. */
const SEND_FRAMES = 5;
const RETRY_MS = [1000, 2000, 4000, 8000];
/** Nobody spoke for this long: the connection is closed (it's billed by the minute) until a voice. The cloud closes a silent one after 3 min. */
const SLEEP_MS = 150_000;
/** Louder than any quiet room. */
const LOUD = 0.02;
/** Sounds shorter than this are no words. */
const CLICK_MS = 160;
/** Scribe refuses a request to finish with less sound than 0.3 s since the last line, and drops what it had. */
const ASK_MS = 500;
/** A line without times is about sound at least this old. */
const LINE_LATE_MS = 1000;
const PING_MS = 5000,
  DEAD_MS = 15_000;

/** What a service's own error means: { fatal, message } (the message is the service's, for the log). */
function sonioxError(m) {
  if (!m.error_code) return null;
  const code = Number(m.error_code);
  return { status: code, fatal: code >= 400 && code < 500 && code !== 408 && code !== 429, message: `${m.error_type || ''} ${m.error_message || ''}`.trim() };
}

function scribeError(m) {
  const type = String(m.message_type || '');
  if (!m.error && !/error|exceeded|unaccepted|limited|overflow/.test(type)) return null;
  const fatal = /auth_error|quota_exceeded|unaccepted_terms/.test(type);
  return { status: /quota/.test(type) ? 402 : /auth/.test(type) ? 401 : 0, fatal, message: String(m.error || m.message || type) };
}

function parsed(text) {
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

class LiveSpeech {
  /**
   * access(): { service: "soniox" | "scribe", url, headers } for a new connection (throws with a
   * plain message when there's no key). config: Soniox's first message. who(from, to): see Sources.
   * on: { live, line, more, nothing, state(state, detail), gap(g), credits(c) }.
   * pauseMs: the quiet after which Scribe ends a line.
   * States: connecting, listening, sleeping, reconnecting { attempt, inMs, why }, refused { error }, closed.
   */
  constructor({ service, access, config = null, who = () => '', on, explain = (e) => e, open = openSocket, now = Date.now, retryMs = RETRY_MS, sleepMs = SLEEP_MS, pauseMs = 1000 }) {
    Object.assign(this, { service, access, config, sourceOf: who, on, explain, openSocket: open, now, retryMs, sleepMs, pauseMs });
    /** Sound so far, ms; times given out are in this. */
    this.heard = 0;
    this.ring = [];
    this.lost = 0;
    this.quiet = 0;
    /** The pause that ends a line, as our own voice detection sees it. */
    this.lineMs = 0.8 * pauseMs;
    this.socket = null;
    this.state = '';
    this.attempt = 0;
    this.pending = [];
    /** Seconds the service listened (what it bills), for own keys. */
    this.openMs = 0;
    this.timers = new Set();
  }

  set(state, detail = {}) {
    this.state = state;
    this.on.state(state, detail);
  }

  start() {
    this.stopped = false;
    this.connect();
  }

  // ---------------------------------------------------------------- sound

  /** 20 ms of 16 kHz 16-bit mono sound, and whether there's a voice in it. */
  audio(pcm, voice) {
    if (this.stopped) return;
    this.heard += FRAME_MS;
    this.ring.push({ pcm, end: this.heard, voice });
    this.quiet = voice ? 0 : this.quiet + FRAME_MS;
    this.trim();
    if (this.socket) {
      this.pending.push(pcm);
      if (this.pending.length >= SEND_FRAMES) this.flush();
      if (this.quiet >= this.sleepMs) this.sleep();
    } else if (this.state === 'sleeping' && voice) this.connect();
  }

  trim() {
    // While the connection is away all is kept: in loud noise a voice may not be heard as one.
    const away = !this.socket && this.state !== 'sleeping';
    if (!away && !this.ring.some((f) => f.voice)) {
      const extra = this.ring.length - QUIET_KEEP_MS / FRAME_MS;
      if (extra > 0) this.ring.splice(0, extra);
      return;
    }
    const extra = this.ring.length - KEEP_MS / FRAME_MS;
    if (extra <= 0) return;
    for (const f of this.ring.splice(0, extra)) if (f.voice && !this.socket) this.lost += FRAME_MS;
  }

  /** Speech kept that nobody has written down yet, ms. */
  unheard() {
    return this.ring.reduce((n, f) => (f.voice ? n + FRAME_MS : n), 0);
  }

  /**
   * What may still have to be written down, ms. Sound no service got also counts when it's only loud: in noise as loud
   * as the speech, ours isn't heard as a voice.
   */
  open() {
    if (!this.unsent) return this.unheard();
    return this.ring.reduce((n, f) => (f.voice || rms(f.pcm) > LOUD ? n + FRAME_MS : n), 0);
  }

  /** The longest quiet in the sound kept, ms: while the service goes through it, nothing new comes. */
  longestQuiet() {
    let quiet = 0,
      most = 0;
    for (const f of this.ring) most = Math.max(most, (quiet = f.voice ? 0 : quiet + FRAME_MS));
    return most;
  }

  /**
   * The end of the sound up to the last pause of at least ms after a voice; null: there is none. Its last ms stay
   * with the words after it.
   */
  lastPause(ms) {
    let quiet = 0;
    const first = this.ring.findIndex((f) => f.voice);
    for (let i = this.ring.length - 1; i > first && first >= 0; i--) {
      quiet = this.ring[i].voice ? 0 : quiet + FRAME_MS;
      if (quiet >= ms) return this.ring[i].end;
    }
    return null;
  }

  /** Where the first stretch of speech kept ends: at a pause after which Scribe ends a line. A click isn't speech. */
  firstStretch() {
    let quiet = 0,
      run = 0,
      open = false;
    for (const f of this.ring) {
      run = f.voice ? run + FRAME_MS : 0;
      if (run >= CLICK_MS) {
        open = true;
        quiet = 0;
      } else quiet += FRAME_MS;
      if (open && quiet >= this.lineMs) return f.end;
    }
    return null;
  }

  /** Sound sent again after a break, not all of it written down yet: lines are for the oldest of it. */
  behind() {
    return this.ring.length > 0 && this.ring[0].end <= this.resentTo;
  }

  /**
   * Up to where a line without times goes, as far as the pauses tell: words begun since are not in
   * it. No pause at all (a noisy room): what came while the line was on its way may not be either.
   */
  covered() {
    if (this.behind()) return this.firstStretch() || this.heard;
    return this.lastPause(this.lineMs) || this.lastPause(300) || this.heard - LINE_LATE_MS;
  }

  /** The connection's time in ours: without the quiet that went along with requests to finish. */
  ours(ms) {
    return this.base + this.added.reduce((n, a) => n - Math.min(a.ms, Math.max(0, ms - a.at)), ms);
  }

  /** Everything up to here is written down: it needn't be heard again. */
  done(ms) {
    let n = 0;
    while (n < this.ring.length && this.ring[n].end <= ms) n++;
    if (n) this.ring.splice(0, n);
  }

  flush() {
    if (!this.pending.length || !this.socket) return;
    this.send(Buffer.concat(this.pending.splice(0)));
  }

  send(pcm, commit = false) {
    if (!this.socket) return;
    this.sentMs += pcm.length / 32;
    if (this.service === 'soniox') this.out(pcm);
    else this.out(JSON.stringify({ message_type: 'input_audio_chunk', audio_base_64: pcm.toString('base64'), commit, sample_rate: 16000 }));
  }

  out(data) {
    try {
      this.socket.send(data);
    } catch {
      /* Just closed: broke() comes, and the sound is still in the ring. */
    }
  }

  // ---------------------------------------------------------------- the connection

  async connect() {
    if (this.connecting || this.socket || this.stopped) return;
    this.connecting = true;
    const run = (this.run = { early: [] });
    if (!this.attempt) this.set('connecting', {});
    let socket;
    try {
      const to = await this.access();
      socket = await this.openSocket(
        to.url,
        to.headers || {},
        { message: (t) => run === this.run && (run.early ? run.early.push(t) : this.message(t)), ended: (code, why) => run === this.run && this.socket && this.broke({ message: why || 'closed', status: 0 }) },
        15_000,
        this.service === 'soniox' ? 'Soniox' : 'Scribe',
      );
    } catch (ex) {
      this.connecting = false;
      if (run !== this.run || this.stopped) return;
      return this.broke(ex);
    }
    this.connecting = false;
    if (run !== this.run || this.stopped) return socket.close();
    /** Requests to finish not surely answered yet: how much was heard at each. */
    this.asks = [];
    this.sentMs = 0;
    this.added = [];
    this.proc = null;
    // Closed between opening and now: "ended" came before there was anything to end. It may have said why.
    if (!socket.open()) return this.broke(run.early.map((t) => this.errorIn(parsed(t))).find(Boolean) || { message: 'closed as it opened', status: 0 });
    this.socket = socket;
    this.unsent = false;
    this.openedAt = this.now();
    // The connection's own time starts with the first sound it gets.
    this.base = this.ring.length ? this.ring[0].end - FRAME_MS : this.heard;
    this.resentTo = this.unheard() || this.ring.length > QUIET_KEEP_MS / FRAME_MS ? this.heard : 0;
    this.number = (this.number || 0) + 1;
    const n = this.number;
    const who = (from, to) => (from === null ? this.sourceOf(this.heard - 1500, this.heard) : this.sourceOf(this.ours(from), this.ours(to)));
    const voiced = (p) => (p && p.voice ? { ...p, voice: n + '.' + p.voice } : p);
    const Protocol = this.service === 'soniox' ? Soniox : Scribe;
    this.protocol = new Protocol(
      {
        live: (p) => {
          this.showing = !!(p && p.text);
          this.shownAt = this.heard;
          this.on.live(voiced(p));
        },
        line: (l) => {
          this.showing = false;
          if (l.whole) {
            // No times came with it: it's what was said since the last one.
            const startMs = this.ring.length ? this.ring[0].end - FRAME_MS : this.heard;
            const endMs = this.covered();
            this.on.line({ ...l, source: this.sourceOf(startMs, endMs), startMs, endMs });
            return this.done(endMs);
          }
          const end = this.ours(l.endMs);
          this.on.line({ ...voiced(l), startMs: this.ours(l.startMs), endMs: end });
          this.done(l.endMs ? end : this.heard);
        },
        more: (tr, lang) => this.on.more(tr, lang),
        nothing: () => {
          this.showing = false;
          this.on.nothing();
          this.settle();
        },
      },
      who,
      !this.config || !!this.config.enable_speaker_diarization,
    );
    if (this.service === 'soniox') this.out(JSON.stringify(this.config));
    this.pending = [];
    const held = this.ring.map((f) => f.pcm);
    for (let i = 0; i < held.length; i += 50) this.send(Buffer.concat(held.slice(i, i + 50)));
    if (this.brokeAt) {
      this.on.gap({ from: this.brokeAt, to: this.now(), lostMs: this.lost });
      this.brokeAt = 0;
    }
    this.lost = 0;
    this.refused = false;
    this.set('listening', {});
    this.watch(run);
    // What the service said while the connection opened.
    for (const t of run.early.splice(0)) if (run === this.run) this.message(t);
    run.early = null;
  }

  /** Nothing comes back any more, not even an answer to a ping: the connection is dead. */
  watch(run) {
    const t = setInterval(() => {
      if (run !== this.run || !this.socket) return this.untimer(t);
      if (this.now() - this.socket.lastFrameAt() > DEAD_MS) {
        this.untimer(t);
        return this.broke({ message: 'nothing came back for ' + DEAD_MS / 1000 + ' s', status: 0 });
      }
      // Connected and working for a while: the next break starts again with a short wait.
      if (this.now() - this.openedAt > 10_000) this.attempt = 0;
      this.socket.ping();
    }, PING_MS);
    this.timers.add(t);
    if (t.unref) t.unref();
  }

  untimer(t) {
    clearInterval(t);
    clearTimeout(t);
    this.timers.delete(t);
  }

  message(text) {
    const m = parsed(text);
    if (!m) return;
    if (m.dd === 'credits') return this.on.credits && this.on.credits(m);
    const error = this.errorIn(m);
    if (error) return this.broke(error);
    if (this.goesOn && text !== this.lastText) this.goesOn();
    this.lastText = text;
    if (typeof m.total_audio_proc_ms === 'number') this.proc = m.total_audio_proc_ms;
    this.protocol.message(m);
    if (this.service === 'soniox') {
      // Each request to finish is answered: only the answer to the last one is about all the sound.
      const fins = Array.isArray(m.tokens) ? m.tokens.filter((t) => t.text === '<fin>').length : 0;
      this.asks.splice(0, fins);
      if (this.hungUp && (m.finished || (fins && !this.asks.length))) this.hungUp(true);
    } else if (m.message_type === 'committed_transcript_with_timestamps' && !String(m.text || '').trim()) {
      // Answers come in order, and an empty one says that nothing was left: all sound before that request is written down.
      // A request answered with words can't be told from a line; so the oldest one is taken, which is never too much.
      const ask = this.asks.shift();
      if (this.hungUp && --this.empties <= 0) this.hungUp(true);
      else if (ask) this.done(ask.to);
    }
  }

  /** The error in a message, or null. */
  errorIn(m) {
    if (!m) return null;
    if (m.dd === 'error') return { code: m.code, message: m.message || m.code, status: 0 };
    return this.service === 'soniox' ? sonioxError(m) : scribeError(m);
  }

  /** The service finished without words: what it heard until now is over, but not sound it hasn't come to yet. */
  settle() {
    if (this.proc !== null) return this.done(Math.min(this.ours(this.proc), this.heard - QUIET_KEEP_MS));
    if (this.service === 'scribe' || this.behind()) return; // message() knows how far.
    this.ring = this.ring.slice(-QUIET_KEEP_MS / FRAME_MS);
  }

  drop() {
    const s = this.socket;
    this.run = null;
    this.connecting = false;
    this.socket = null;
    if (!s) return;
    this.openMs += this.now() - this.openedAt;
    try {
      s.close();
    } catch {
      /* Gone already. */
    }
  }

  broke(ex) {
    if (this.stopped && !this.hanging) return;
    // The cloud ended a silent connection: nothing is wrong, it opens again with the next voice.
    if (ex.code === 'idle' && this.socket && !this.hanging) return this.sleep();
    const was = this.socket;
    const error = this.explain(ex);
    if (this.protocol && was) this.protocol.cut();
    this.drop();
    if (this.hanging) return this.hungUp && this.hungUp(false);
    if (was && !this.brokeAt) this.brokeAt = this.now();
    if (error.fatal) {
      this.stopped = this.refused = true;
      this.attempt = 0;
      return this.set('refused', { error });
    }
    const inMs = this.retryMs[Math.min(this.attempt, this.retryMs.length - 1)];
    this.attempt++;
    if (!this.brokeAt) this.brokeAt = this.now();
    this.set('reconnecting', { attempt: this.attempt, inMs, error });
    this.again = setTimeout(() => {
      this.timers.delete(this.again);
      this.connect();
    }, inMs);
    this.timers.add(this.again);
  }

  /** Try now instead of waiting (the user's tap, or the network is back). */
  retryNow() {
    if (this.state !== 'reconnecting' || this.connecting) return;
    this.untimer(this.again);
    this.connect();
  }

  /** Other languages: a new connection, with the sound not written down yet. */
  reconfigure(config) {
    this.config = config;
    if (this.stopped || !this.socket) return;
    this.protocol.cut();
    this.drop();
    this.connect();
  }

  sleep() {
    this.protocol.cut();
    this.drop();
    this.set('sleeping', {});
  }

  /** Ask for the words going on to be finished now. */
  finish() {
    if (!this.socket) return this.on.nothing();
    this.flush();
    this.ask();
  }

  ask() {
    this.asks.push({ to: this.heard, at: this.now() });
    if (this.service === 'soniox') return this.out(JSON.stringify({ type: 'finalize' }));
    // Scribe may end the line by itself in the middle of this quiet; then too, enough must follow.
    const past = this.quiet + ASK_MS - this.pauseMs;
    const ms = ASK_MS + (past > -150 && past < 400 ? 500 : 0);
    this.added.push({ at: this.sentMs, ms });
    this.send(Buffer.alloc(ms * 32), true);
  }

  /** Asks so that the last answer is known for sure: hungUp(true) once all the sound is written down. */
  askAll() {
    this.flush();
    if (this.service === 'soniox') return this.ask();
    // A request answered with words says nothing about the rest; one more finds nothing left and says so. Older requests
    // may still get their empty answer first: as many more are waited for.
    const older = this.asks.filter((a) => this.now() - a.at < 10_000).length;
    this.empties = older + 1;
    for (let i = 0; i < older + 2; i++) this.ask();
  }

  /**
   * No more sound for now; the last words are still written down. Resolves once they are, or after
   * waitMs. What the service didn't get stays kept, for resume() or close().
   */
  pause(waitMs = 3000) {
    if (!this.pausing) {
      if (this.stopped) return Promise.resolve();
      this.pausing = this.hangUp(waitMs).finally(() => (this.pausing = null));
    }
    return this.pausing;
  }

  async hangUp(waitMs) {
    let heard = !!this.socket;
    this.unsent = !heard && this.state !== 'sleeping';
    // Also without a voice in it: words may be too quiet for our detection, or as loud as the noise.
    if (this.socket && this.ring.length) {
      this.hanging = true;
      heard = await new Promise((resolve) => {
        // Sound sent again takes the service about as long as saying it: it's waited for while new answers come.
        let t;
        this.goesOn = () => {
          clearTimeout(t);
          t = setTimeout(() => this.hungUp && this.hungUp(false), this.given ? 0 : waitMs + (this.behind() ? this.longestQuiet() : 0));
        };
        this.goesOn();
        this.hungUp = (answered) => {
          clearTimeout(t);
          this.hungUp = this.goesOn = null;
          setTimeout(() => resolve(answered), answered ? 300 : 0); // Its translation comes right behind.
        };
        this.askAll();
      });
      this.hungUp = null;
      // The connection broke meanwhile, or it's there and says nothing.
      this.brokeOff = !heard && !this.socket;
      // Not answered in time: what is shown is a line as it is, and only the sound after it is still open.
      if (this.protocol && this.socket) this.protocol.cut(!heard);
      this.hanging = false;
    }
    this.stopped = true;
    for (const t of [...this.timers]) this.untimer(t);
    this.drop();
    if (heard) this.ring = [];
    this.set('paused', {});
  }

  resume() {
    if (!this.stopped) return;
    this.stopped = this.refused = false;
    this.attempt = 0;
    if (!this.lost) this.brokeAt = 0; // Else the mark says what is missing.
    this.connect();
  }

  /** The end doesn't wait any longer, neither for a connection that stays away nor for an answer. */
  giveUp() {
    this.given = true;
    if (this.hungUp) this.hungUp(false);
  }

  /** Until that is so, ms passed, or giveUp(). */
  waitFor(so, ms = Infinity) {
    const from = Date.now();
    return new Promise((resolve) => {
      const t = setInterval(() => {
        if (!so() && !this.given && Date.now() - from < ms) return;
        clearInterval(t);
        resolve();
      }, 20);
    });
  }

  /** The end: sound not written down yet is sent first, however long the connection stays away. */
  async close(waitMs = 3000) {
    this.late = this.behind();
    await this.pause(waitMs);
    const open = () => this.open() >= 300 && !this.refused && !this.given;
    for (let n = 0; open(); n++) {
      this.late = true;
      if (n) await this.waitFor(() => false, this.retryMs[Math.min(n - 1, this.retryMs.length - 1)]);
      if (this.given) break;
      this.resume();
      await this.waitFor(() => this.socket || this.refused);
      if (!this.socket) break;
      await this.pause(waitMs);
      if (!this.brokeOff) break; // It's there and doesn't answer: asking the same again changes nothing.
    }
    this.stopped = true;
    for (const t of [...this.timers]) this.untimer(t);
    this.drop();
    // Scribe's words on screen have no times: they are about the sound until shortly before they came. After sound was
    // sent again nobody knows how far they go: rather a second too much marked as missing than a word lost in silence.
    if (this.service === 'scribe' && this.showing && !this.behind()) this.done(this.shownAt - LINE_LATE_MS / 2);
    const lostMs = this.lost + this.open();
    if (lostMs >= 300) this.on.gap({ from: this.brokeAt || this.now(), to: this.now(), lostMs, last: true });
    this.ring = [];
    this.lost = 0;
    this.state = 'closed';
  }
}

module.exports = { LiveSpeech, KEEP_MS };
