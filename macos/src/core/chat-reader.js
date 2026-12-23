'use strict';
// Reads the chief's answers from its chat in bb (chat-answers.js: what an answer is and how it's
// read), and only while somebody is there for them:
//   - during a call: each text goes to the call as soon as it's written, which reads it aloud;
//   - for text to insert, while something sent from here is unanswered and its panel or the app's
//     window is open: it goes to the panel and into the note it answers.
// Otherwise nothing is read, and nothing is ever shown as a notification: who isn't in a call hears
// of an answer through bb or through whatever their own agent does.
//
// It counts only answers to messages this Mac sent itself, and in a call what the agent marks with
// <tell>. Each reading has a place in the chat, kept after every event: "call" from shortly before
// the call, "notes" from shortly before the oldest message unanswered. Text to insert that comes
// while nobody looks (a closed window, a restart, no bb) is read from there the next time.

const { tr } = require('./util');
const chat = require('./chat-answers');
const netLog = require('./net-log');
const telemetry = require('./telemetry');

/** Reading starts this long before the call or the message: a turn already going on, clocks that differ. */
const BACK_MS = 5 * 60_000;
/** An answer is looked for closely this long after its message went; then about every 17 s. */
const AWAIT_MS = 10 * 60_000;
/** One held request, in seconds: bb stops a snippet after 25, starting its commands included. */
const HOLD_S = 17;
/** A look without an answer for this long has failed (bb takes 25 s at most). */
const TIMEOUT_MS = 30_000;
/** The waits after a failed look; in a call never longer than the second. */
const AGAIN_MS = [3_000, 10_000, 30_000, 60_000, 300_000];
/** What was sent longer ago isn't looked for any more: its answer is in the chat. */
const OUTSTANDING_MS = 2 * 3600_000;
/** The messages remembered as this Mac's own. */
const OWN_MAX = 500;

/** Markdown out, for the voice; code goes: nobody wants it read aloud. */
function plain(text) {
  const s = String(text)
    .replace(/```[\s\S]*?(```|$)/g, ' ')
    .replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1')
    .replace(/^[ \t]*(?:[-*+]|#+|>)[ \t]+/gm, '')
    .replace(/\*\*(\S.*?)\*\*/g, '$1')
    .replace(/(?<![\w*])\*(\S[^*\n]*?)\*(?![\w*])/g, '$1')
    .replace(/`/g, '')
    .trim();
  return s || String(text).trim();
}

class ChatReader {
  /**
   * bb: the BbBridge; state: a small store of its own (FilePrefs); there() → is the app's window
   * open; keep(request, text) keeps text to insert with its note; onStatus(): status() changed.
   */
  constructor({ bb, state, there = () => false, keep = () => {}, onStatus = () => {}, log = () => {}, clock = () => Date.now(), timers = { setTimeout: (f, ms) => setTimeout(f, ms), clearTimeout: (t) => clearTimeout(t) }, holdS = HOLD_S, againMs = AGAIN_MS }) {
    Object.assign(this, { bb, state, there, keep, onStatus, log, clock, timers, holdS, againMs });
    this.ear = null; // The call going on: { say(request, text, at) → taken, trouble(why | null), since }.
    this.wants = null; // The open panel: { request, found(text) }.
    this.problem = '';
    this.failures = 0;
    this.look = null; // The look going on: { eager, controller }.
    this.hurried = false;
    this.wake_ = null;
    this.stopped = true;
    this.running = null;
  }

  // ---------------------------------------------------------------- what the app tells it

  start() {
    this.stopped = false;
    if (!this.running) this.running = this.run().finally(() => (this.running = null));
    return this;
  }

  /** Quitting: what is read but not kept is read again next time. */
  stop() {
    this.stopped = true;
    this.hurry(true);
    return this.running || Promise.resolve();
  }

  /** A message is about to go: its answer is this Mac's, however soon it comes. */
  sending(request) {
    if (!request) return;
    if (!this.outstanding()) this.state.set('notes', this.here());
    const own = { ...this.state.get('own', {}) };
    own[request] = { ...own[request], at: this.clock(), chat: this.bb.chiefId() };
    delete own[request].done; // Tried again.
    const ids = Object.keys(own);
    for (const id of ids.slice(0, Math.max(0, ids.length - OWN_MAX))) delete own[id];
    this.state.set('own', own);
  }

  /** It went. */
  sent(request) {
    if (!request) return;
    const own = this.state.get('own', {});
    this.state.set('own', { ...own, [request]: { ...own[request], at: this.clock(), went: true } });
    this.hurry();
  }

  /** Did this Mac send this one, with its answer coming from the chat? */
  has(request) {
    return !!(request && this.state.get('own', {})[request]);
  }

  /** Of these messages, those whose answer hasn't been read to its end. */
  unanswered(requests) {
    const own = this.state.get('own', {});
    return requests.filter((id) => own[id] && !own[id].done);
  }

  /** The explanation goes along when this chat hasn't had it for a while. */
  noteDue(id) {
    const last = this.state.get('noted', {});
    return last.chat !== id || !(this.clock() - last.at < chat.NOTE_EVERY_MS) || last.at > this.clock();
  }

  noted(id) {
    this.state.set('noted', { chat: id, at: this.clock() });
  }

  /**
   * What HandsFreeCall asks of its replies: its own go to it, and what the chief marks with <tell>
   * (that answers the latest message). onTrouble(why): they can't be read; null: they can again.
   */
  replies({ ours, untagged, onReply, onTrouble = () => {} }) {
    const older = this.outstanding() > 0; // From before the call: its place stays where it is.
    const ear = {
      since: this.clock(),
      explainedTo: '', // The chat that got the call's explanation (BbBridge.tell).
      say: (request, text, at) => {
        const to = request || untagged();
        if (!to || !ours(to)) return false;
        onReply(to, text, at, !request);
        return true;
      },
      trouble: onTrouble,
    };
    this.state.set('call', this.here());
    this.ear = ear;
    this.failures = 0;
    this.hurry(true);
    return {
      unanswered: (requests) => this.unanswered(requests),
      close: () => {
        if (this.ear !== ear) return;
        this.ear = null;
        // Text to insert may still come for one of its messages: that goes on where the call was.
        if (!older && this.state.get('call', {}).seq !== undefined) this.state.set('notes', this.state.get('call'));
        this.state.remove('call');
        this.hurry(true);
      },
    };
  }

  /** The open panel waits for text to insert for this request, until stop(). */
  want(request, found) {
    const w = { request, found };
    this.wants = w;
    this.hurry();
    return {
      stop: () => {
        if (this.wants === w) this.wants = null;
      },
    };
  }

  /** Something changed (the chief, the sign-in, the network, the Mac woke up, the window opened): it looks at once. */
  refresh() {
    this.failures = 0;
    this.hurry(true);
  }

  /** Delete local data. */
  forget() {
    for (const k of Object.keys(this.state.all())) this.state.remove(k);
    this.hurry(true);
  }

  /** Looks now: wakes a pause and takes the place of an idle look; all: also of a close one. */
  hurry(all = false) {
    this.hurried = true;
    if (this.wake_) this.wake_();
    if (this.look && (all || !this.look.eager)) this.look.controller.abort();
  }

  // ---------------------------------------------------------------- how it stands

  /** Messages of this Mac to this chief still without an answer; longest: only those sent since. */
  outstanding(longest = OUTSTANDING_MS) {
    const [now, id] = [this.clock(), this.bb.chiefId()];
    return Object.values(this.state.get('own', {})).filter((o) => o.went && !o.done && o.chat === id && now - o.at < longest).length;
  }

  /** Is somebody there for an answer? */
  reads() {
    if (!this.bb.connected() || !this.bb.chiefId()) return false;
    if (this.ear) return true;
    return this.outstanding() > 0 && (this.wants !== null || !!this.there());
  }

  /** Why the last look failed, "" when it didn't: for Settings and the call's screen. */
  status() {
    return this.problem ? { ok: false, text: tr("The answers couldn't be read the last time: %1$s", this.problem) } : { ok: true, text: '' };
  }

  eager() {
    return this.ear !== null || this.outstanding(AWAIT_MS) > 0;
  }

  /** Where a new reading begins: where the last one stopped a moment ago, else BACK_MS back, which bb is asked for. */
  here() {
    const [id, since, known] = [this.bb.chiefId(), this.clock() - BACK_MS, this.state.get('known', {})];
    if (known.chat !== id) return { chat: id, since };
    return known.at > since && known.at <= this.clock() ? { chat: id, seq: known.seq } : { chat: id, since, lo: known.seq };
  }

  // ---------------------------------------------------------------- reading

  /** Waits (Infinity: until hurried). */
  pause(ms) {
    if (this.hurried || this.stopped) return Promise.resolve();
    return new Promise((resolve) => {
      let timer = null;
      this.wake_ = () => {
        this.wake_ = null;
        if (timer) this.timers.clearTimeout(timer);
        resolve();
      };
      if (ms !== Infinity) {
        timer = this.timers.setTimeout(() => this.wake_ && this.wake_(), ms);
        if (timer && typeof timer.unref === 'function') timer.unref();
      }
    });
  }

  async run() {
    for (let now = true; !this.stopped; ) {
      this.hurried = false;
      if (!this.reads()) {
        await this.pause(Infinity);
        now = true;
        continue;
      }
      // After a failed look a short one: that bb is back is known at once.
      const look = { eager: this.eager() && this.failures === 0, controller: new AbortController() };
      this.look = look;
      const hold = now ? 0 : this.holdS;
      const began = this.clock();
      try {
        const did = await this.once(hold, look);
        now = did.more;
        this.fine();
        if (hold === 0 && !look.eager && this.eager()) now = true; // Back to looking closely.
        // A bb that doesn't hold the request as asked isn't asked without a break.
        if (!now && !did.news && (hold > 0 || look.eager) && this.clock() - began < this.holdS * 500) await this.pause(this.holdS * 1000);
      } catch (ex) {
        now = true;
        if (look.controller.signal.aborted) continue; // Taken by a closer look, or the app is quitting.
        await this.failed((ex && ex.message) || String(ex), this.clock() - began > 20_000);
      } finally {
        if (this.look === look) this.look = null;
      }
    }
  }

  fine() {
    this.failures = 0;
    if (!this.problem) return;
    this.problem = '';
    netLog.event('answers', '', 'can be read again', '', '');
    if (this.ear) this.safely(() => this.ear.trouble(null));
    this.onStatus();
  }

  async failed(why, long) {
    const n = this.failures++;
    if (this.problem !== why) {
      if (!this.problem) netLog.event('answers', '', "can't be read", '', why);
      this.log("answers: can't be read (" + why + ')');
      this.problem = why;
      this.onStatus();
    }
    // One failed look is made up for three seconds later; from the second on the call says so, or
    // at once when it took long (a connection that hangs).
    if ((n >= 1 || long) && this.ear) this.safely(() => this.ear.trouble(why));
    await this.pause(this.againMs[Math.min(n, this.ear ? 1 : this.againMs.length - 1)]);
  }

  safely(fn) {
    try {
      return fn();
    } catch (ex) {
      this.log('answers: ' + ((ex && ex.stack) || ex));
      return undefined;
    }
  }

  /** One look; more: there's more to read at once, news: something had been written. */
  async once(holdS, { eager, controller: { signal } }) {
    const { bb, state } = this;
    const ask = (code) => bb.read(code, { quiet: true, once: true, signal, timeoutMs: TIMEOUT_MS });
    const ear = this.ear;
    const slot = ear ? 'call' : 'notes';
    let s = state.get(slot, {});
    if (s.chat !== bb.chiefId()) state.set(slot, (s = this.here())); // Another chief since.
    // The call ended or another chief was set meanwhile: what was read is read again where it belongs.
    const current = () => !signal.aborted && this.ear === ear && bb.chiefId() === s.chat;
    const odd = () => new Error(tr('bb sent something unexpected. Update bb, then try again.'));
    if (s.seq === undefined) {
      const r = (await ask(chat.locate(s.chat, s.since, s.lo || 0, s.hi || 0))) || {};
      if (typeof r.hi !== 'number') throw odd();
      if (current()) state.set(slot, r.done ? { chat: s.chat, seq: r.lo } : { ...s, lo: r.lo, hi: r.hi });
      return { more: true, news: true };
    }
    const began = this.clock();
    const r = (await ask(chat.read(s.chat, s.seq, eager ? this.holdS : holdS, eager))) || {};
    if (typeof r.last !== 'number' || !Array.isArray(r.out)) throw odd();
    if (!current()) return { more: true, news: true };
    const news = r.last !== s.seq;
    if (news) {
      const answers = new chat.Answers(JSON.parse(JSON.stringify(s)), this.listener(ear));
      for (const e of r.out) {
        this.at = e.at || 0;
        this.safely(() => answers.take(e));
        state.set(slot, this.tidy(answers.state));
      }
      state.set(slot, { ...this.tidy(answers.state), seq: r.last });
    }
    if (!r.more) state.set('known', { chat: s.chat, seq: r.last, at: began });
    return { more: !!r.more, news };
  }

  /** Turns bb never ended and messages it never took don't pile up. */
  tidy(s) {
    const newest = (o, n) => Object.fromEntries(Object.entries(o).slice(-n));
    return { ...s, asked: newest(s.asked, 100), turns: newest(s.turns, 50) };
  }

  // ---------------------------------------------------------------- what was read

  /** Where what Answers finds goes; only answers to this Mac's own messages, not the phone's. */
  listener(ear) {
    return {
      mine: (request) => this.has(request),
      say: (own, text, at) => {
        if (!ear) return;
        if (!own && at < ear.since - 60_000) return; // Marked for the user, but from before this call.
        if (own) telemetry.answered(own, at);
        const taken = !!this.safely(() => ear.say(own, plain(text), at));
        netLog.event('answer from the chat', '', taken ? 'to the call' : 'not for this call', own, text.length + ' characters' + this.late(at));
      },
      insert: (own, text) => {
        const w = this.wants && this.wants.request === own ? this.wants : null;
        netLog.event('text to insert from the chat', '', w ? 'to the panel and its note' : 'to its note', own, text.length + ' characters' + this.late(this.at));
        this.safely(() => this.keep(own, text));
        if (w) this.safely(() => w.found(text));
      },
      broke: (own, why) => {
        netLog.event('answer from the chat', '', 'its turn broke off', own, why);
        if (ear) this.safely(() => ear.say(own, tr("Your message isn't answered yet: your chief of staff was cut off.") + (why ? ' ' + why : ''), 0));
      },
      done: (requests) => {
        const own = { ...this.state.get('own', {}) };
        for (const id of requests) if (own[id]) own[id] = { ...own[id], done: true };
        this.state.set('own', own);
      },
    };
  }

  late(at) {
    const ms = this.clock() - at;
    return at && ms > 5_000 ? ', ' + Math.round(ms / 1000) + ' s after it was written' : '';
  }
}

module.exports = { ChatReader, plain, BACK_MS, AWAIT_MS, HOLD_S, AGAIN_MS, OUTSTANDING_MS };
