'use strict';
// The end of a call always reaches the chief. Without it the chief takes the call for going on, and
// what it writes for the user reaches nobody. So a call is written down before its start goes, and
// crossed out once its end was told. What is left (the app stopped in the call, or bb couldn't be
// reached after hanging up) goes as soon as bb can be reached, and says "[told late: …]", so that
// what came up in between isn't taken for heard. Once a newer call has started, an older one's end
// never goes any more: it would read as the new one's. The same as CallEnds.java on Android.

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

  open() {
    return this.state.get(OPEN, null);
  }

  /** Before a call's start goes (resolves when it may): an end still owed for an earlier one goes first, tried once. */
  async starting(chatId, call) {
    this.current = call;
    this.live.add(call);
    await this.going;
    const o = this.open();
    if (o && o.call !== call) await (this.going = this.send(o));
    if (this.current === call && this.live.has(call)) this.state.set(OPEN, { chat: chatId, call, at: this.clock(), way: this.bb.way() });
  }

  /** Hung up: from here on the end is known, should the app stop before it was told. */
  ending(chatId, call, end) {
    const o = this.open();
    if (o && o.call === call) this.state.set(OPEN, { ...o, chat: chatId, end: withoutLastWords(end), ended: this.clock() });
  }

  /** Has a newer call started? Then this one's end stays untold. */
  over(call) {
    return this.current !== call;
  }

  /** Tells a call's end (tell() does it → did the chief get it?), unless a newer call has started (false): that one's start waits until this is through. */
  async tell(call, tell) {
    await this.going;
    if (this.over(call)) return false;
    await (this.going = tell().then((told) => {
      if (told && (this.open() || {}).call === call) this.state.remove(OPEN);
    }));
    return true;
  }

  /** The call is through with its end: told, or owed from now on. */
  settled(call, told, end = '') {
    this.live.delete(call);
    const o = this.open();
    if (!o || o.call !== call) return; // The next call has started.
    if (told) return this.state.remove(OPEN);
    this.state.set(OPEN, { ...o, ended: o.ended || this.clock(), ...(end && { end: withoutLastWords(end) }), next: this.clock() + AGAIN_MS[0] });
    this.schedule();
  }

  /** Tells an end that is owed, if it's due; now: bb may be reachable again (the start, the network, the sign-in, the Mac woke up). */
  flush(now = false) {
    const o = this.open();
    if (!o || this.live.has(o.call)) return Promise.resolve();
    if (!this.bb.connected() || (!now && o.next > this.clock())) {
      this.schedule();
      return Promise.resolve();
    }
    if (!this.flushing) {
      this.flushing = (this.going = this.going.then(() => {
        const due = this.open(); // It may be told by now, or a call may have started.
        return due && !this.live.has(due.call) && this.live.size === 0 ? this.send(due) : undefined;
      })).finally(() => {
        this.flushing = null;
        this.schedule();
      });
    }
    return this.flushing;
  }

  /** The app's next try by itself. */
  schedule() {
    if (this.timer) this.timers.clearTimeout(this.timer);
    this.timer = null;
    const o = this.open();
    if (!o || this.live.has(o.call)) return;
    // Signed out, or a clock set back: looked at again after the longest wait at the latest.
    const longest = AGAIN_MS.at(-1);
    const wait = this.bb.connected() ? Math.min(longest, Math.max(1000, (o.next || 0) - this.clock())) : longest;
    this.timer = this.timers.setTimeout(() => this.flush(), wait);
    if (this.timer && typeof this.timer.unref === 'function') this.timer.unref();
  }

  /** Never rejects. */
  async send(o) {
    const late = o.end ? 'the call ended at ' + new Date(o.ended).toISOString().replace(/\.\d+Z$/, 'Z') : 'the app was stopped during the call';
    const end = o.end || HandsFree.CALL_ENDED + chat.unanswered(this.reader ? this.reader.openSince(o.chat, o.at) : []);
    const mine = () => (this.open() || {}).call === o.call;
    try {
      await this.bb.tell(o.chat, end + '\n\n[told late: ' + late + ']', [], false, o.way);
      netLog.event("a call's end, told late", '', 'ok', '', '');
      if (mine()) this.state.remove(OPEN);
    } catch (ex) {
      const why = (ex && ex.message) || String(ex);
      netLog.event("a call's end, told late", '', 'failed', '', why);
      this.log("a call's end couldn't be told yet: " + why);
      const tries = o.tries || 0;
      if (mine()) this.state.set(OPEN, { ...o, tries: tries + 1, next: this.clock() + AGAIN_MS[Math.min(tries, AGAIN_MS.length - 1)] });
    }
  }
}

function withoutLastWords(end) {
  return end.replace(END_ID, '').replace(LAST_WORDS, '');
}

module.exports = { CallEnds, withoutLastWords, AGAIN_MS };
