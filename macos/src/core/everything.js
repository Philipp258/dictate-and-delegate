'use strict';

const fs = require('fs');
const path = require('path');
const zlib = require('zlib');
const { tr } = require('./util');
const flac = require('./flac');
const { BYTES_PER_SECOND, elapsed } = require('./audio-files');
const { delayMs } = require('./outbox');
const { ago, tag } = require('./telemetry');

const TECHNICAL = 'dictate-and-delegate-technical.txt.gz';
const CALLS = 'dictate-and-delegate-calls.txt.gz';

/** A recording larger than this doesn't fit bb's text channel (BbBridge's BASE64_MAX): it's named instead. */
const RECORDING_MAX = 2_900_000;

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

class Everything {
  /**
   * dir: the folder that holds what waits; state: a small store of its own (FilePrefs); bb: the
   * BbBridge; technical() → the technical part's text; calls() → the call log's; recording() → {
   * id, pcm } of the recording that couldn't be written down, or null; onChange(): line() changed.
   */
  constructor({ dir, state, bb, technical, calls = () => '', recording = async () => null, requestId, onChange = () => {}, log = () => {}, clock = () => Date.now(), timers = { setTimeout: (f, ms) => setTimeout(f, ms), clearTimeout: (t) => clearTimeout(t) } }) {
    Object.assign(this, { dir, state, bb, technical, calls, recording, requestId, onChange, log, clock, timers });
    this.timer = null;
    this.sending = null;
    this.preparing = false;
    this.dropped = 0; // Counts Cancels: one put together meanwhile isn't sent after it.
  }

  /** One is on its way or waits for a network. */
  waiting() {
    return this.state.get('request', '') !== '';
  }

  /** What could go along: { waiting, line, recording: "1:23" or "" }. */
  async offer() {
    const r = await this.recording().catch(() => null);
    return { waiting: this.waiting(), line: this.line(), recording: r ? elapsed((r.pcm.length * 1000) / BYTES_PER_SECOND) : '' };
  }

  /** Puts it together as it is now. */
  async prepare({ calls = false, audio = false } = {}) {
    if (this.waiting() || this.preparing) throw new Error(tr('One is still on its way.'));
    this.preparing = true;
    const dropped = this.dropped;
    try {
      this.empty();
      fs.mkdirSync(this.dir, { recursive: true, mode: 0o700 });
      const about = [];
      const write = (name, data) => fs.writeFileSync(path.join(this.dir, name), data, { mode: 0o600 });
      write(TECHNICAL, zlib.gzipSync(this.technical()));
      about.push(TECHNICAL + ": network log, the recent notes' steps without their text, what Desk hasn't got yet, settings that matter");
      if (calls) {
        write(CALLS, zlib.gzipSync(String(this.calls())));
        about.push(CALLS + ': what the calls heard and did, with what was said');
      }
      const r = audio ? await this.recording() : null;
      if (r) {
        const name = 'recording-' + tag(r.id) + '.flac';
        const length = elapsed((r.pcm.length * 1000) / BYTES_PER_SECOND);
        const small = await flac.encodeInBackground(r.pcm);
        if (small.length > RECORDING_MAX) about.push(name + ' (' + length + "): too big to go along, it's still in the app");
        else {
          write(name, small);
          about.push(name + ' (' + length + "): couldn't be written down");
        }
      }
      if (dropped !== this.dropped) throw new Error(tr('Cancelled.'));
      this.state.set('about', about.join('\n'));
      for (const k of ['error', 'tries', 'next', 'missing']) this.state.remove(k);
      this.state.set('request', this.requestId()); // Last: from here on it's on its way.
    } catch (ex) {
      this.empty();
      throw ex;
    } finally {
      this.preparing = false;
    }
  }

  empty() {
    fs.rmSync(this.dir, { recursive: true, force: true });
  }

  /** Cancel, Delete local data: nothing waits. What is being sent right now may still arrive. */
  drop(request = this.state.get('request', '')) {
    if (this.state.get('request', '') !== request) return;
    this.dropped++;
    for (const k of ['request', 'error', 'next', 'tries', 'about']) this.state.remove(k);
    this.empty();
    this.cancel();
    this.onChange();
  }

  /** Delete local data: also when the last one went. */
  forget() {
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
    const { state, bb } = this;
    const request = state.get('request', '');
    if (!request) return '';
    // At most delayMs ahead: with the clock set back it isn't waited for longer.
    const due = Math.min(state.get('next', 0) - this.clock(), delayMs(99));
    if (!now && due > 0) {
      this.schedule(due);
      return state.get('error', '');
    }
    // Counted before the try: should the app quit in the middle, the next one knows it may have arrived.
    const tries = state.get('tries', 0) + 1;
    state.set('tries', tries);
    try {
      if (!bb.connected() || !bb.chiefId()) throw new Error(tr('No chief of staff is set up. Set one up in Settings → bb.'));
      const files = fs.readdirSync(this.dir).sort().map((name) => ({
        kind: 'file',
        name,
        fileName: name,
        mimeType: name.endsWith('.flac') ? 'audio/flac' : 'application/gzip',
        data: fs.readFileSync(path.join(this.dir, name)),
      }));
      const said = '[app data] I tapped "Send everything" in Dictate & Delegate: what it knows about its problems. Look into what went wrong or was slow.\n\n' + state.get('about', '');
      const sent = await bb.sendRequest(bb.chiefId(), said, [], files, request, tries > 1);
      this.drop(request);
      state.set('sent', this.clock());
      state.set('missing', (sent.failed || []).join('; '));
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
    if (this.waiting() && !this.sending) this.send(true).catch((ex) => this.log('send everything: ' + ex.message));
  }

  /** The line below the button: on its way, when it went, or why not; "" for none yet. */
  line() {
    const { state } = this;
    if (this.waiting()) {
      const error = state.get('error', '');
      return error ? tr('Not sent yet: %1$s It goes by itself when it can.', error) : tr('Sending…');
    }
    const sent = state.get('sent', 0);
    if (!sent) return '';
    const missing = state.get('missing', '');
    return tr('Sent %1$s.', ago(this.clock() - sent)) + (missing ? ' ' + tr("Couldn't go along: %1$s", missing) : '');
  }
}

module.exports = { Everything, steps, TECHNICAL, CALLS, RECORDING_MAX, FIELDS };
