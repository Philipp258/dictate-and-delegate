'use strict';
// Settings → Debugging → Send report: all the app knows about its problems, in one
// report. Only on the user's click, and only what the boxes say: call logs hold what was said, a
// recording is their voice. A port of Everything.java.
//
// What goes is written to a folder first (as it was at the click), then sent; without a network it
// waits there and is tried again by itself (delayMs). It keeps its request ID, so it never arrives
// twice.

const fs = require('fs');
const path = require('path');
const zlib = require('zlib');
const { tr, appName } = require('./util');
const flac = require('./flac');
const { BYTES_PER_SECOND, elapsed } = require('./audio-files');
const { delayMs } = require('./outbox');
const flow = require('./note-flow');
/** Said when a call is on: it isn't talked about there. */
const IN_CALL = " I'm in a call with you right now: nothing about this in the call.";
const CallWait = require('./call-wait');
const { ago, tag, error: telemetryError } = require('./telemetry');

const TECHNICAL = 'dictate-and-delegate-technical.txt.gz';
const CALLS = 'dictate-and-delegate-calls.txt.gz';

/** Longer recordings stay here, unread. */
const LONGEST = BYTES_PER_SECOND * 300;

/** A larger file isn't sent. */
const RECORDING_MAX = 90_000_000;

/** Not taken there, however often it's sent. */
class NotTaken extends Error {}

/** When it was recorded and why it isn't written down: an old one still lying there isn't today's failure. */
function recorded({ created, why }) {
  if (!created) return '';
  const said = String(why || '').replace(/\s+/g, ' ');
  const at = new Date(created).toLocaleString('en-GB', { day: 'numeric', month: 'short', year: 'numeric', hour: '2-digit', minute: '2-digit' });
  return ', recorded ' + at + (said ? ', last error: ' + (said.length > 200 ? said.slice(0, 200) + '…' : said) : '');
}

const length = (r) => elapsed((r.bytes * 1000) / BYTES_PER_SECOND);

/** The fields of a note that say how it went; a list, so no text slips in with a new field. */
const FIELDS = [
  'id', 'created', 'duration', 'model', 'status', 'offset', 'knownCost', 'processingMs', 'transcribeFailed', 'fallbackUsed', 'requests', 'interrupted', 'stoppedAt', 'handsFree',
  'chiefRequest', 'chiefTries', 'chiefFailed', 'chiefFailedAt', 'chiefNextTry', 'chiefQueued', 'silent', 'log',
];

/** A note as how it went: its steps, times and errors, never its text. */
function steps(note) {
  const out = {};
  for (const f of FIELDS) if (note && note[f] !== undefined) out[f] = note[f];
  return JSON.stringify(out);
}

/** The assistants a chat's parts were handed to, or are to be once they're written down. */
const chatWith = (note) => [...((note.chat && note.chat.items) || []).map((i) => i && i.handedTo), ...flow.asks(note).map((a) => a.to)].filter((a) => a >= 0);

/** All notes but those meant for another assistant, also in part: they aren't this one's business. */
function concerns(note, to) {
  const handed = chatWith(note);
  if (handed.length) return handed.every((a) => a === to);
  return (note.assistant === undefined && !flow.meantForAssistant(note)) || flow.assistant(note) === to;
}

class Everything {
  /**
   * dir: the folder that holds what waits; state: a small store of its own (FilePrefs); link(to): the
   * Link of that assistant, its at() the address behind it; technical(to) → the technical part's text; calls() → the call log's; recording(to) → {
   * id, bytes, read() } of the recording for it that couldn't be written down (read() → its audio), or null;
   * inCall(to): a call with that assistant is on; callWait(since, longest, to): how long what waits since
   * then still waits for it (CallWait; 0: it goes); onChange(): line() changed.
   */
  constructor({ dir, state, link, technical, calls = () => '', recording = async () => null, inCall = () => false, callWait = (since, longest, to) => (inCall(to) ? CallWait.AGAIN_MS : 0), requestId, onChange = () => {}, log = () => {}, clock = () => Date.now(), timers = { setTimeout: (f, ms) => setTimeout(f, ms), clearTimeout: (t) => clearTimeout(t) } }) {
    Object.assign(this, { dir, state, link, technical, calls, recording, inCall, callWait, requestId, onChange, log, clock, timers });
    this.timer = null;
    this.sending = null;
    this.preparing = null; // Whom one is being put together for: { to }.
    this.forgotten = 0;
    this.dropped = 0; // Counts Cancels: one put together meanwhile isn't sent after it.
  }

  /** One is on its way or waits for a network. */
  waiting() {
    return this.state.get('request', '') !== '';
  }

  /** Which assistant the one that waits goes to, or the last one went to. */
  to() {
    return this.state.get(this.waiting() ? 'to' : 'sentTo', 0);
  }

  /** What could go along: { waiting, line, recording: "01:23" or "", stays: why the recording can't, or "" }. */
  async offer(to) {
    let recording = '';
    let stays = '';
    try {
      const r = await this.recording(to);
      if (r && r.bytes > LONGEST) stays = tr("The recording that couldn't be written down (%1$s) is longer than 5 minutes and stays here.", length(r));
      else if (r) recording = length(r);
    } catch {
      stays = tr("The recording that couldn't be written down can't be read and stays here.");
    }
    return { waiting: this.waiting(), line: this.line(), recording, stays };
  }

  /** Puts it together as it is now. */
  async prepare({ to, calls = false, audio = false }) {
    if (this.waiting() || this.preparing) throw new Error(tr('One is still on its way.'));
    const at = this.link(to).at();
    this.preparing = { to };
    const dropped = this.dropped;
    try {
      this.empty();
      fs.mkdirSync(this.dir, { recursive: true, mode: 0o700 });
      const about = [];
      const left = []; // What was asked for and stays here: told to the user too, once the rest went.
      const write = (name, data) => fs.writeFileSync(path.join(this.dir, name), data, { mode: 0o600 });
      write(TECHNICAL, zlib.gzipSync(this.technical(to)));
      about.push(TECHNICAL + ": network log, the recent notes' steps without their text, the technical data that hasn't gone yet, settings that matter");
      if (calls) {
        write(CALLS, zlib.gzipSync(String(this.calls())));
        about.push(CALLS + ': what the calls heard and did, with what was said');
      }
      if (audio) await this.addRecording(to, write, about, left);
      if (dropped !== this.dropped) throw new Error(tr('Cancelled.'));
      this.state.set('to', to);
      this.state.set('at', at); // Never to another one: the link can be replaced while this waits.
      this.state.set('about', about.join('\n'));
      this.state.set('left', left.join('; '));
      for (const k of ['error', 'tries', 'next', 'missing']) this.state.remove(k);
      this.state.set('asked', this.clock());
      this.state.set('request', this.requestId()); // Last: from here on it's on its way.
    } catch (ex) {
      this.empty();
      throw ex;
    } finally {
      this.preparing = null;
    }
  }

  async addRecording(to, write, about, left) {
    let small = null;
    let r = null;
    let name = 'recording';
    try {
      r = await this.recording(to);
      if (!r) return; // Written down or discarded meanwhile.
      name = 'recording-' + tag(r.id) + '.flac (' + length(r) + recorded(r) + ')';
      small = r.bytes > LONGEST ? null : await flac.encodeInBackground(await r.read());
    } catch (ex) {
      about.push(name + ": couldn't be read (" + telemetryError(ex) + '), so it stays in the app');
      left.push(r ? tr("a recording of %1$s, it couldn't be read", length(r)) : tr("a recording, it couldn't be read"));
      return;
    }
    if (!small || small.length > RECORDING_MAX) {
      about.push(name + ": too big to go along, it's still in the app");
      left.push(tr('a recording of %1$s', length(r)));
      return;
    }
    write('recording-' + tag(r.id) + '.flac', small);
    about.push(name + ": couldn't be written down");
  }

  empty() {
    fs.rmSync(this.dir, { recursive: true, force: true });
  }

  /** Cancel, Delete local data: nothing waits. What is being sent right now may still arrive. */
  drop(request = this.state.get('request', '')) {
    if (this.state.get('request', '') !== request) return;
    this.dropped++;
    for (const k of ['request', 'error', 'next', 'tries', 'about', 'left', 'at']) this.state.remove(k);
    this.empty();
    this.cancel();
    this.onChange();
  }

  /** An assistant's link was removed, or another service took its place: what waits for the old one never goes to a new one. */
  forgetAssistant(a) {
    const { state } = this;
    if (this.preparing ? this.preparing.to === a : this.waiting() && state.get('to', 0) === a) {
      this.forgotten++;
      this.drop();
    }
    if (state.get('sentTo', 0) === a) for (const k of ['sent', 'sentTo', 'missing']) state.remove(k);
  }

  /** Delete local data: also when the last one went. */
  forget() {
    this.forgotten++;
    this.drop();
    for (const k of Object.keys(this.state.all())) this.state.remove(k);
  }

  /** Sends what waits (now: at once, else when it's due). Resolves null when it went, else why not ("" when nothing waits, or Cancel came first). */
  send(now = false) {
    const request = this.state.get('request', '');
    if (this.sending && this.sending.request === request) return this.sending.done;
    // One cancelled while on its way ends first; this one follows.
    const before = this.sending ? this.sending.done : Promise.resolve();
    const mine = { request };
    mine.done = before.then(() => this.sendNow(now)).finally(() => {
      if (this.sending === mine) this.sending = null;
    });
    this.sending = mine;
    return mine.done;
  }

  async sendNow(now) {
    const { state } = this;
    const to = this.to();
    const link = this.link(to);
    const request = state.get('request', '');
    if (!request) return '';
    // At most delayMs ahead: with the clock set back it isn't waited for longer.
    const due = Math.min(state.get('next', 0) - this.clock(), delayMs(99));
    if (!now && due > 0) {
      this.schedule(due);
      return state.get('error', '');
    }
    // A call with the assistant is on (it would read it out): once it's quiet, or this waited long enough.
    const wait = now ? 0 : this.callWait(state.get('asked', 0), CallWait.MESSAGE_MS, to);
    if (wait > 0) {
      state.set('next', this.clock() + wait);
      this.schedule(wait);
      return state.get('error', '');
    }
    const forgotten = this.forgotten;
    const left = state.get('left', '');
    // Counted before the try: should the app quit in the middle, the next one knows it may have arrived.
    const tries = state.get('tries', 0) + 1;
    state.set('tries', tries);
    try {
      if (link.configured() && !link.accepts('report')) throw new Error(tr("%1$s doesn't take what an app sends about itself.", link.who(true)));
      const missing = left ? [left] : [];
      const files = [];
      for (const [i, name] of fs.readdirSync(this.dir).sort().entries())
        try {
          if (!link.accepts('files')) throw new NotTaken(tr("%1$s doesn't take files", link.who(true)));
          files.push(await link.upload(request + '-' + i, { name, type: name.endsWith('.flac') ? 'audio/flac' : 'application/gzip', data: fs.readFileSync(path.join(this.dir, name)) }));
        } catch (ex) {
          if (!(ex instanceof NotTaken)) throw ex;
          missing.unshift(name + ' (' + ex.message + ')');
        }
      const said = '[app data] I tapped "Send everything" in ' + appName() + ': what it knows about its problems. Look into what went wrong or was slow.' + (this.inCall(to) ? IN_CALL : '') + '\n\n' + state.get('about', '');
      const at = state.get('at', ''); // "": made by a version before 2.1.7.
      if (at && link.at() !== at) {
        this.log('send everything: not sent, its assistant has another link now');
        this.forgetAssistant(to);
        return '';
      }
      const there = await link.send({ t: 'report', id: request, text: said, files });
      missing.push(...((there && there.failed) || []));
      if (forgotten !== this.forgotten) return ''; // Everything was deleted meanwhile.
      this.drop(request);
      state.set('sentTo', to);
      state.set('sent', this.clock());
      state.set('missing', missing.join('; '));
      this.onChange();
      return null;
    } catch (ex) {
      if (state.get('request', '') !== request) return ''; // Cancelled meanwhile.
      const why = (ex && ex.message) || String(ex);
      state.set('error', why);
      state.set('next', this.clock() + delayMs(tries));
      this.log('send everything: not sent (' + why + ')');
      this.schedule(delayMs(tries));
      this.onChange();
      return why;
    }
  }

  schedule(wait) {
    this.cancel();
    this.timer = this.timers.setTimeout(() => {
      this.timer = null;
      this.send().catch((ex) => this.log('send everything: ' + ex.message));
    }, wait);
    if (this.timer && typeof this.timer.unref === 'function') this.timer.unref();
  }

  cancel() {
    if (this.timer) this.timers.clearTimeout(this.timer);
    this.timer = null;
  }

  /** The app started, the Mac woke up or the network is back: what waits goes now. */
  kick() {
    if (!this.waiting() || this.sending) return;
    this.state.set('next', 0);
    this.send().catch((ex) => this.log('send everything: ' + ex.message));
  }

  /** The line below the button: on its way, when it went, or why not; "" for none yet. */
  line() {
    const { state } = this;
    if (this.waiting()) {
      const error = state.get('error', '');
      return error ? tr('Not sent yet: %1$s It goes by itself when it can.', error) : tr('Sending…');
    }
    const sent = state.get('sent', 0);
    return sent ? tr('Sent %1$s.', ago(this.clock() - sent)) + this.missing() : '';
  }

  /** " Couldn't go along: …" for the last one sent, "" when all of it went. */
  missing() {
    const missing = this.state.get('missing', '');
    return missing ? ' ' + tr("Couldn't go along: %1$s", missing) : '';
  }
}

module.exports = { Everything, steps, concerns, TECHNICAL, CALLS, LONGEST, RECORDING_MAX, FIELDS };
