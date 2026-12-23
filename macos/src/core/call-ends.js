'use strict';
// The end of a call always reaches the chief. Without it the chief takes the call for going on, and
// what it writes for the user reaches nobody. So a call is written down before its start goes, and
// crossed out once its end was told. What is left (the app stopped in the call, or bb couldn't be
// reached after hanging up) goes as soon as bb can be reached, and says "[told late: …]", so that
// what came up in between isn't taken for heard. It never goes during a newer call, whose end it would
// seem to be: it's tried before that call's start, else it waits until that call is over. The same as CallEnds.java on Android.

const HandsFree = require('./handsfree');
const chat = require('./chat-answers');
const netLog = require('./net-log');

const OPEN = 'callOpen';
const AGAIN_MS = [60_000, 5 * 60_000, 15 * 60_000, 30 * 60_000];
/** The last words are in a note of their own then (CallNotes): not twice. */
const LAST_WORDS = /\n\n\[my last words, not sent before the end:[\s\S]*?"\]/g;
const END_ID = /\n\n\[request: end[0-9a-f]+\]$/;

class CallEnds {
  /** bb: the BbBridge; state: a FilePrefs, written at once; reader: the ChatReader, for what a stopped call left unanswered. */
  constructor({ bb, state, reader = null, log = () => {}, clock = () => Date.now(), timers = { setTimeout: (f, ms) => setTimeout(f, ms), clearTimeout: (t) => clearTimeout(t) } }) {
    Object.assign(this, { bb, state, reader, log, clock, timers });
    this.current = ''; // The latest call started since the app did.
    this.live = new Set(); // Calls going on, or telling their end themselves.
    this.going = Promise.resolve(); // The end being told: a new call's start waits for it.
    this.timer = null;
  }

  /** The calls whose end wasn't told yet, oldest first: { chat, call, at, way, end?, ended?, tries?, next? }. */
  open() {
    return this.state.get(OPEN, []);
  }

  of(call) {
    return this.open().find((o) => o.call === call);
  }

  change(call, how) {
    this.state.set(OPEN, this.open().map((o) => (o.call === call ? { ...o, ...how } : o)));
  }

  /** Its end was told. */
  done(call) {
    const left = this.open().filter((o) => o.call !== call);
    if (left.length) this.state.set(OPEN, left);
    else this.state.remove(OPEN);
  }

  /** Before a call's start goes (resolves when it may): ends still owed for earlier ones go first, tried once. */
  async starting(chatId, call) {
    this.current = call;
    this.live.add(call);
    await this.going;
    // What a stopped call left open is settled now: the new call's messages aren't its own.
    for (const o of this.open()) if (!o.end) this.change(o.call, { end: this.endOf(o) });
    await (this.going = this.sendAll(this.open().filter((o) => o.call !== call)));
    if (this.live.has(call)) this.state.set(OPEN, [...this.open(), { chat: chatId, call, at: this.clock(), way: this.bb.way() }]);
  }

  /** Hung up: from here on the end is known, should the app stop before it was told. */
  ending(chatId, call, end) {
    this.change(call, { chat: chatId, end: withoutLastWords(end), ended: this.clock() });
  }

  /** Has a newer call started? Then this one's end waits until that one is over. */
  over(call) {
    return this.current !== call;
  }

  /** Tells a call's end (tell() does it → did the chief get it?), unless a newer call has started (false): that one's start waits until this is through. */
  async tell(call, tell) {
    await this.going;
    if (this.over(call)) return false;
    await (this.going = tell().then((told) => {
      if (told) this.done(call);
    }));
    return true;
  }

  /** The call is through with its end: told, or owed from now on. */
  settled(call, told, end = '') {
    this.live.delete(call);
    const o = this.of(call);
    if (told) this.done(call);
    else if (o) this.change(call, { ended: o.ended || this.clock(), ...(end && { end: withoutLastWords(end) }), next: this.clock() + AGAIN_MS[0] });
    if (told) this.flush(true); // bb can be reached: an earlier call's end that waited goes too.
    else this.schedule();
  }

  /** Tells the ends that are owed and due; now: all, as bb may be reachable again (the start, the network, the sign-in, the Mac woke up). */
  flush(now = false) {
    const due = () => (this.live.size ? [] : this.open().filter((o) => now || !(o.next > this.clock())));
    if (!this.bb.connected() || !due().length) {
      this.schedule();
      return Promise.resolve();
    }
    if (!this.flushing) {
      // Asked again once it's its turn: they may be told by now, or a call may have started.
      this.flushing = (this.going = this.going.then(() => this.sendAll(due()))).finally(() => {
        this.flushing = null;
        this.schedule();
      });
    }
    return this.flushing;
  }

  /** The app's next try by itself; during a call none, its end sees to it. */
  schedule() {
    if (this.timer) this.timers.clearTimeout(this.timer);
    this.timer = null;
    const open = this.open();
    if (!open.length || this.live.size) return;
    // Signed out, or a clock set back: looked at again after the longest wait at the latest.
    const longest = AGAIN_MS.at(-1);
    const next = Math.min(...open.map((o) => o.next || 0));
    const wait = this.bb.connected() ? Math.min(longest, Math.max(1000, next - this.clock())) : longest;
    this.timer = this.timers.setTimeout(() => this.flush(), wait);
    if (this.timer && typeof this.timer.unref === 'function') this.timer.unref();
  }

  /** All at the same time: one whose chat is gone holds up no other. */
  async sendAll(owed) {
    await Promise.all(owed.map((o) => this.send(o)));
  }

  endOf(o) {
    return o.end || HandsFree.CALL_ENDED + chat.unanswered(this.reader ? this.reader.openSince(o.chat, o.at) : []);
  }

  /** Never rejects. */
  async send(o) {
    const late = o.ended ? 'the call ended at ' + new Date(o.ended).toISOString().replace(/\.\d+Z$/, 'Z') : 'the app was stopped during the call';
    try {
      await this.bb.tell(o.chat, this.endOf(o) + '\n\n[told late: ' + late + ']', [], false, o.way);
      netLog.event("a call's end, told late", '', 'ok', '', '');
      this.done(o.call);
    } catch (ex) {
      const why = (ex && ex.message) || String(ex);
      netLog.event("a call's end, told late", '', 'failed', '', why);
      this.log("a call's end couldn't be told yet: " + why);
      const tries = o.tries || 0;
      this.change(o.call, { tries: tries + 1, next: this.clock() + AGAIN_MS[Math.min(tries, AGAIN_MS.length - 1)] });
    }
  }
}

function withoutLastWords(end) {
  return end.replace(END_ID, '').replace(LAST_WORDS, '');
}

module.exports = { CallEnds, withoutLastWords, AGAIN_MS };
