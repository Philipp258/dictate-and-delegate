'use strict';

const fs = require('fs');
const crypto = require('crypto');
const { tr } = require('./util');
const netLog = require('./net-log');
const CallWait = require('./call-wait');

const KEEP = 1000;
const BATCH = 200;
const KEEP_MS = 14 * 24 * 3600_000;

/** A delivery's envelope at most, in characters: escaped in its snippet it stays under bb's 100,000. */
const BATCH_CHARS = 60_000;

/** The wait before a delivery: after an ordinary event, after a problem, while the app is busy. */
const SOON_MS = 10 * 60_000;
const PROBLEM_MS = 2 * 60_000;
const BUSY_MS = 2 * 60_000;

/** After a failed delivery (doubling, up to the last), and when this bb's Desk can't take it. */
const RETRY_MS = 15 * 60_000;
const RETRY_MAX_MS = 6 * 3600_000;
const UNSUPPORTED_MS = 24 * 3600_000;

/** After this many failed deliveries in a row the chief is told of the problems instead (delivers()). */
const FAILING = 3;

/** With nothing waiting it looks again after this, for the daily "alive". */
const IDLE_MS = 6 * 3600_000;
const ALIVE_MS = 20 * 3600_000;

/** Desk took a delivery within this: it hears of the problems (delivers()). */
const DELIVERS_MS = 3 * 24 * 3600_000;

/** Setting: whether technical data goes to the user's bb (on by default). */
const ON = 'telemetryOn';

const CODE = /^[A-Za-z0-9 ._:/~+-]{1,80}$/;
const PROBLEMS = new Set(['recording', 'message', 'call', 'live text', 'voice', 'skills', 'update', 'crash']);

// ------------------------------------------------------------------ events (pure)

/** A string as a code: punctuation of the app's own failure names smoothed, else "other". */
function code(s) {
  if (s == null || s === '') return '';
  const t = String(s).replace(/[(),]/g, ' ').replace(/ +/g, ' ').trim();
  return CODE.test(t) ? t : 'other';
}

/** The network's kind from its description ("wifi (en0), v4+v6" → "wifi"); of a change, the last. */
function net(described) {
  const d = String(described || '').split('→ ').pop();
  for (const kind of ['wifi', 'mobile', 'ethernet', 'vpn']) if (d.startsWith(kind)) return kind;
  return d.startsWith('offline') ? 'none' : 'other';
}

/** A request's name here from the network log's ("OpenRouter transcribe x/y" → "transcribe"); null: left out. */
function what(logged) {
  const is = (start) => String(logged).startsWith(start);
  if (is('bb telemetry')) return null; // Its own deliveries would never end.
  if (is('OpenRouter transcribe')) return 'transcribe';
  if (is('OpenRouter chat') || is('Anthropic')) return 'refine';
  if (is('Jev')) return 'jev';
  if (is('TTS')) return 'tts';
  if (is('live transcription')) return 'live connect';
  if (is('bb tell')) return 'bb tell';
  if (is('bb token')) return 'bb token';
  if (is('bb ')) return 'bb read';
  if (is('ntfy')) return 'ntfy';
  if (is('update')) return 'update';
  return 'other';
}

/** The model at the end of a logged name; "" without one. */
function model(logged) {
  const last = String(logged).split(' ').pop();
  return last.includes('/') ? code(last) : '';
}

/** What went wrong, from the error alone: the HTTP status, the kind of break, or where the app said no. */
function error(ex) {
  if (ex == null) return '';
  const seen = new Set();
  for (let e = ex; e && typeof e === 'object' && !seen.has(e); e = e.cause) {
    seen.add(e);
    const status = Number(e.refused || e.status);
    if (status >= 300 && status < 600) return 'HTTP ' + status;
  }
  const kind = netLog.classify(ex);
  if (!kind.startsWith('app error')) return code(kind);
  // A system error's code says more than its class ("ENOSPC": the disk is full).
  const name = /^[A-Z][A-Z0-9_]{2,30}$/.test(String(ex.code || '')) ? ex.code : (ex.constructor && ex.constructor.name) || 'Error';
  return code(name + at(ex));
}

/** " at dictation:1842": the app's own line it came from, "" for none. */
function at(ex) {
  const m = /[\\/]src[\\/](?:core|main)[\\/]([A-Za-z0-9-]+)\.js:(\d+)/.exec(String((ex && ex.stack) || ''));
  return m ? ' at ' + m[1] + ':' + m[2] : '';
}

/** How a note is named here: the start of its random ID, as in the network log. */
const tag = (noteId) => String(noteId || '').substring(0, 8);

/** An event's fields: strings pass code(), numbers are whole; empty and unknown ones are left out. */
function clean(fields) {
  const out = {};
  for (const [k, v] of Object.entries(fields)) {
    if (typeof v === 'number') {
      if (Number.isFinite(v)) out[k] = Math.round(v);
    } else if (typeof v === 'boolean') out[k] = v;
    else if (code(v)) out[k] = code(v);
  }
  return out;
}

const since = (began, now) => Math.max(0, now - began); // A clock set back meanwhile gives no negative time.

/** Within the bounds at now: the newest KEEP, none older than KEEP_MS; one from "tomorrow" (a clock set back) stays. */
function bounded(lines, now) {
  const out = lines.filter((l) => {
    try {
      return now - Number(JSON.parse(l).at) <= KEEP_MS;
    } catch {
      return false; // A line cut off when the app was killed.
    }
  });
  return out.length <= KEEP ? out : out.slice(out.length - KEEP);
}

/** What a delivery asks bb: Desk's intake, with what it answered or why it couldn't. */
function snippet(envelope) {
  return (
    'const r = await bb.cli(["desk","voice","ingest","--events", ' +
    JSON.stringify(envelope) +
    ']);\nreturn {code: r.exitCode, answer: r.json || null, error: r.exitCode === 0 ? "" : String(r.stderr || r.stdout || "").slice(0, 300)};'
  );
}

/** The first lines that fit one delivery, as its snippet: { lines, code }. */
function batch(head, lines) {
  for (let n = Math.min(BATCH, lines.length); ; n = Math.floor(n / 2)) {
    const some = lines.slice(0, n);
    const envelope = JSON.stringify(head).slice(0, -1) + ',"events":[' + some.join(',') + ']}';
    if (n <= 1 || envelope.length <= BATCH_CHARS) return { lines: some, code: snippet(envelope) };
  }
}

/** This bb has no Desk, or one without the command. */
function unknownCommand(said) {
  return /unknown command|unknown option|no such command|not a bb command|is disabled|not enabled/i.test(String(said));
}

/** "just now", "5 min ago", "3 h ago", "2 days ago". */
function ago(ms) {
  const min = Math.floor(Math.max(0, ms) / 60_000);
  if (min < 1) return tr('just now');
  if (min < 60) return tr('%1$d min ago', min);
  if (min < 48 * 60) return tr('%1$d h ago', Math.floor(min / 60));
  return tr('%1$d days ago', Math.floor(min / 1440));
}

// ------------------------------------------------------------------ on the Mac

/** When the oldest problem in these events happened; 0 when there's none. */
function oldestProblem(lines) {
  let oldest = 0;
  for (const l of lines) {
    if (!l.includes('"problem"')) continue;
    try {
      const e = JSON.parse(l);
      if (e.kind === 'problem' && e.at > 0 && (!oldest || e.at < oldest)) oldest = e.at;
    } catch (ex) {
      /* A line cut off by a kill. */
    }
  }
  return oldest;
}

class Telemetry {
  /**
   * file: the events; state: a small store of its own (FilePrefs), so its counters don't count as
   * changed settings; prefs: the settings (ON); bb: { connected(), telemetry(code) }; network() → the
   * network's description; busy() → something the user waits for is going on; callWait(since,
   * longest) → how long what waits since then still waits for a call (CallWait; 0: it goes);
   * counts() → { waiting, queued }; os, app: versions.
   */
  constructor({ file, state, prefs, bb, network = () => '', busy = () => false, callWait = () => 0, counts = async () => ({}), os = '', app = '', clock = () => Date.now(), timers = { setTimeout: (f, ms) => setTimeout(f, ms), clearTimeout: (t) => clearTimeout(t) }, log = () => {} }) {
    Object.assign(this, { file, state, prefs, bb, network, busy, callWait, counts, os, app, clock, timers, log });
    this.counter = 0;
    this.appended = 0;
    /** When bb took each request, for how long the answer takes; the last ones, of this run. */
    this.accepted = new Map();
    this.timer = null;
    this.due = 0;
    this.delivering = null;
    /** Counts clear(): a delivery on its way when everything was deleted leaves nothing behind. */
    this.cleared = 0;
    /** The outbox: has() everything reached Desk; lost() what waited here is gone; stuck() Desk can't take it for now. */
    this.desk = { has() {}, lost() {}, stuck() {} };
  }

  on() {
    return this.prefs.get(ON, true) !== false;
  }

  /** The switch in Settings: off, nothing waits any more. */
  turn(on) {
    this.prefs.set(ON, !!on);
    if (on) this.schedule(5_000);
    else this.clear();
  }

  /** Switched off, or Delete local data (forget: this installation's name too). */
  clear(forget = false) {
    this.cancel();
    this.cleared++;
    this.desk.lost();
    this.accepted.clear();
    fs.rmSync(this.file, { force: true });
    for (const k of forget ? Object.keys(this.state.all()) : ['dropped', 'lastError', 'tries', 'open']) this.state.remove(k);
  }

  /** This installation's random name for Desk; not derived from the Mac. */
  device() {
    let id = this.state.get('device', '');
    if (!id) {
      id = crypto.randomUUID();
      this.state.set('device', id);
    }
    return id;
  }

  // ---------------------------------------------------------------- collecting

  /** Keeps an event (at: when it happened) and makes sure it's delivered within waitMs. Never throws; returns whether it's kept. */
  add(kind, fields, waitMs = SOON_MS, { at: when = this.clock(), network = this.network() } = {}) {
    if (!this.on()) return false;
    let kept = false;
    try {
      const now = this.clock();
      // Unique for good, also after a restart or with a clock set back.
      const id = this.device().substring(0, 8) + '-' + Math.abs(now).toString(36) + '-' + (++this.counter).toString(36) + crypto.randomBytes(3).toString('hex');
      const line = JSON.stringify({ kind, ...clean(fields), id, at: Math.round(when), net: net(network) });
      // A line cut off by a kill mustn't swallow this one: each starts on a line of its own.
      fs.appendFileSync(this.file, '\n' + line, { mode: 0o600 });
      kept = true;
      if (++this.appended % 50 === 0) this.trim();
    } catch (ex) {
      this.log('telemetry: an event couldn\'t be kept (' + error(ex) + ')'); // The app itself says so where it matters.
    }
    this.soon(waitMs);
    return kept;
  }

  lines() {
    let text = '';
    try {
      text = fs.readFileSync(this.file, 'utf8');
    } catch (ex) {
      if (ex.code !== 'ENOENT') throw ex;
    }
    return text.split('\n').filter((l) => l.trim());
  }

  write(lines) {
    const temp = this.file + '.tmp';
    fs.writeFileSync(temp, lines.join('\n'), { mode: 0o600 });
    fs.renameSync(temp, this.file);
  }

  /** Drops what's over the bounds (counted, for Desk); returns what's left. */
  trim() {
    const all = this.lines();
    const kept = bounded(all, this.clock());
    if (kept.length < all.length) {
      this.write(kept);
      this.state.set('dropped', this.state.get('dropped', 0) + all.length - kept.length);
    }
    return kept;
  }

  /** Every request the network log writes comes here too, as numbers and codes. */
  request({ what: logged, result, status, failed, started, ms, retry, up, down, network, noteId, request }) {
    const kind = what(logged);
    if (kind === null) return;
    const ok = !failed && ((status >= 100 && status < 300) || status === 304);
    if (ok && ['ntfy', 'update', 'bb read'].includes(kind)) return; // Noise.
    if (/(closed by the app|cancelled)$/.test(result)) return; // What the user or the app stopped is no failure.
    const size = (n) => (n >= 0 ? n : null);
    this.add(
      'request',
      { what: kind, model: model(logged), result: ok ? 'ok' : result, ms, status: status || null, retry: retry || null, up: size(up), down: size(down), flow: tag(noteId), request },
      SOON_MS,
      { at: started, network },
    );
  }

  /** A recording's way to text: ms from stop (or from Retry: again) to the text or the end. */
  dictation({ noteId, model: used, format, audioMs, began, parts, tries, again = false, result, why = null }) {
    this.add('dictation', { flow: tag(noteId), model: used, format, audioMs, ms: since(began, this.clock()), parts, tries, result, error: error(why), again: again || null });
  }

  /**
   * A message to the chief: ms from this try's start to bb's yes (or no); waitedFrom: since when the
   * user waits (their stop, their turn's end), over all tries: waitMs. 0 unknown.
   */
  message({ noteId = '', request, ms, waitedFrom = 0, tries = 1, handsFree = false, why = null }) {
    if (why == null) {
      this.accepted.set(request, this.clock());
      if (this.accepted.size > 50) this.accepted.delete(this.accepted.keys().next().value);
    }
    const waitMs = waitedFrom > 0 ? this.clock() - waitedFrom : -1; // Below 0: the clock was set back.
    this.add('message', { flow: tag(noteId), request, ms: Math.max(0, ms), waitMs: waitMs >= 0 ? waitMs : null, tries, result: why == null ? 'ok' : 'failed', error: error(why), handsFree: handsFree || null });
  }

  /** The first message for a request came from ntfy (published there at, unix ms, whole seconds; 0 unknown). */
  answered(request, published = 0) {
    const taken = this.accepted.get(request);
    if (taken === undefined) return;
    this.accepted.delete(request);
    const now = this.clock();
    // Read late (a reconnect fetches what was missed): when it was sent counts, not when it got here.
    const came = published > 0 && now - published > 2_000 ? Math.max(taken, published) : now;
    this.add('answer', { request, ms: since(taken, came) });
  }

  call({ ms, turns, ended, reconnects, liveModel }) {
    this.add('call', { ms: Math.max(0, ms), turns, ended, reconnects, liveModel });
  }

  /** Something went wrong that the user would want known; key names it (a random ID, never text) until settled(key). Returns whether Desk will hear of it. */
  problem(key, kind, why) {
    if (!this.on()) return false;
    const now = this.clock();
    const open = { ...this.state.get('open', {}) };
    const o = open[key] || { first: now, count: 0 };
    // Kept across a restart: a retry tomorrow still closes the same problem. A crash is over once
    // it happened: nothing settles it.
    if (kind !== 'crash') {
      delete open[key];
      open[key] = { first: o.first, count: o.count + 1 };
      for (const k of Object.keys(open).slice(0, Math.max(0, Object.keys(open).length - 50))) delete open[k];
      this.keep('open', open);
    }
    return this.add('problem', { key, what: PROBLEMS.has(kind) ? kind : 'other', error: code(why) || 'other', count: o.count + 1, first: o.first, last: now }, PROBLEM_MS);
  }

  /** The problem with this key, if there was one, is over: it went through, or (letGo) the user let it go. */
  settled(key, kind, letGo = false) {
    const open = { ...this.state.get('open', {}) };
    if (!this.on() || !open[key]) return;
    const { first } = open[key];
    delete open[key];
    this.keep('open', open);
    const now = this.clock();
    this.add('problem', { key, what: PROBLEMS.has(kind) ? kind : 'other', first, last: now, resolved: now, letGo: letGo || null }, PROBLEM_MS);
  }

  /** The open problems whose key starts so. */
  open(start) {
    return Object.keys(this.state.get('open', {})).filter((k) => k.startsWith(start));
  }

  /** State that must never break what the app is doing (a full disk). */
  keep(key, value) {
    try {
      this.state.set(key, value);
    } catch (ex) {
      this.log('telemetry: not saved (' + error(ex) + ')');
    }
  }

  /** An uncaught error, written at once: the app may be about to end. */
  crash(ex) {
    let root = ex;
    for (let i = 0; i < 10 && root && root.cause; i++) root = root.cause;
    const name = (root && root.constructor && root.constructor.name) || typeof root;
    this.problem('crash:' + this.clock(), 'crash', name + at(root));
  }

  /**
   * Desk gets the problems, so the chief needn't be told in the chat as well: monitoring is on, a
   * delivery worked in the last days, Desk didn't say since that it can't, and no FAILING
   * deliveries in a row failed.
   */
  delivers() {
    const last = this.state.get('lastOk', 0);
    return this.on() && !this.state.get('unsupported', 0) && this.state.get('tries', 0) < FAILING && this.state.get('lastError', '') !== 'not connected' && last > 0 && Math.abs(this.clock() - last) < DELIVERS_MS;
  }

  // ---------------------------------------------------------------- delivery

  /** Delivers what waits, a batch at a time. Resolves ms until the next try, or -1 for none (switched off). */
  deliver() {
    if (!this.delivering)
      this.delivering = this.deliverNow().finally(() => {
        this.delivering = null;
      });
    return this.delivering;
  }

  /** How long what waits here stays: something of the user's goes first, or a call (at most PROBLEM_MS once there's a problem in it). */
  waits() {
    if (this.busy()) return BUSY_MS;
    let problem = 0;
    try {
      problem = oldestProblem(this.lines());
    } catch (ex) {
      /* Delivering finds out. */
    }
    return this.callWait(problem, problem ? CallWait.PROBLEM_MS : Infinity);
  }

  async deliverNow() {
    if (!this.on()) return -1;
    const wait = this.waits();
    if (wait > 0) return wait;
    const { state } = this;
    const now = this.clock();
    const paused = Math.abs(now - state.get('unsupported', 0));
    if (state.get('unsupported', 0) && paused < UNSUPPORTED_MS) return UNSUPPORTED_MS - paused;
    const cleared = this.cleared;
    const gone = () => this.cleared !== cleared; // Switched off or deleted meanwhile: nothing is kept.
    await this.alive();
    if (gone()) return this.on() ? IDLE_MS : -1;
    if (!this.bb.connected()) {
      state.set('lastError', 'not connected');
      this.desk.stuck();
      return UNSUPPORTED_MS; // connectionChanged() comes before that.
    }
    for (let round = 0; round < 10; round++) {
      const waiting = this.trim();
      if (!waiting.length) {
        this.desk.has();
        return IDLE_MS;
      }
      const wait = this.waits();
      if (wait > 0) return wait;
      const dropped = state.get('dropped', 0);
      state.set('lastTry', this.clock());
      const head = { v: 1, device: this.device(), label: 'Mac', platform: 'mac', os: code(this.os), app: code(this.app), sentAt: this.clock(), dropped };
      const { lines, code: ask } = batch(head, waiting);
      let said;
      try {
        const r = await this.bb.telemetry(ask);
        if (gone()) return this.on() ? IDLE_MS : -1;
        if (r.code === 0 && r.answer && r.answer.ok === true) {
          if (r.answer.refused > 0) this.log('telemetry: Desk refused ' + r.answer.refused + ' of ' + lines.length + ' events'); // They're gone; the rest counts.
          this.delivered(lines, dropped);
          continue;
        }
        said = String(r.error || '');
        if (unknownCommand(said)) {
          state.set('unsupported', this.clock());
          state.set('lastError', 'unsupported');
          this.desk.stuck();
          return UNSUPPORTED_MS;
        }
        said = said || tr('bb gave no answer');
      } catch (ex) {
        if (gone()) return this.on() ? IDLE_MS : -1;
        said = (ex && ex.message) || 'failed';
      }
      const tries = state.get('tries', 0) + 1;
      state.set('tries', tries);
      if (tries === FAILING) this.desk.stuck();
      state.set('lastError', said); // For Settings only; it never goes into an event.
      this.log('telemetry: not delivered (' + said + ')');
      return Math.min(RETRY_MAX_MS, RETRY_MS * 2 ** Math.min(tries - 1, 6));
    }
    return BUSY_MS; // A lot had piled up: on in a moment.
  }

  /** Desk has these: exactly they go; what came meanwhile stays. */
  delivered(gone, dropped) {
    const out = new Set(gone);
    this.write(this.lines().filter((l) => !out.has(l)));
    this.state.set('dropped', Math.max(0, this.state.get('dropped', 0) - dropped));
    this.state.set('lastOk', this.clock());
    for (const k of ['lastError', 'tries', 'unsupported']) if (this.state.has(k)) this.state.remove(k);
  }

  /** Once a day: the app is there, with what waits in it. A silent app would look like a healthy one. */
  async alive() {
    const now = this.clock();
    if (Math.abs(now - this.state.get('alive', 0)) < ALIVE_MS) return;
    this.state.set('alive', now);
    this.add('alive', await this.counts());
  }

  /** A delivery within wait ms, unless one is due sooner already. */
  soon(wait) {
    // While deliveries fail or can't be taken, new events don't bring the next try forward.
    // Not being connected is no failure: the next event finds out whether bb is there again.
    if (this.timer && (this.due <= this.clock() + wait || !['', 'not connected'].includes(this.state.get('lastError', '')))) return;
    this.schedule(wait);
  }

  schedule(wait) {
    this.cancel();
    this.due = this.clock() + wait;
    const timer = this.timers.setTimeout(async () => {
      if (this.timer === timer) this.timer = null;
      let next = RETRY_MS;
      try {
        next = await this.deliver();
      } catch (ex) {
        this.log('telemetry: ' + error(ex)); // A full disk, say: tried again later.
      }
      if (next >= 0) this.schedule(next);
    }, wait);
    this.timer = timer;
    if (timer && typeof timer.unref === 'function') timer.unref();
  }

  cancel() {
    if (this.timer) this.timers.clearTimeout(this.timer);
    this.timer = null;
  }

  /** The app started or came to the front, the Mac woke up, the network is back: soon, but at most every SOON_MS. */
  kick() {
    if (!this.on()) return;
    const quiet = Math.abs(this.clock() - this.state.get('lastTry', 0));
    const wait = quiet >= SOON_MS ? 5_000 : SOON_MS - quiet;
    if (!this.timer || this.due > this.clock() + wait) this.schedule(wait);
  }

  /** Another bb, or signed in again: what the last one couldn't do says nothing about it. */
  connectionChanged() {
    for (const k of ['unsupported', 'lastError', 'tries']) if (this.state.has(k)) this.state.remove(k);
    if (this.on()) this.schedule(5_000);
  }

  /** The events that wait, as they are: for Send everything. */
  read() {
    try {
      return this.lines().join('\n');
    } catch {
      return "(couldn't be read)";
    }
  }

  /** Settings → Data: how many events wait, when they last went, and why not. */
  line() {
    if (!this.on()) return tr('Off. Nothing technical is sent by itself.');
    let waiting = 0;
    try {
      waiting = bounded(this.lines(), this.clock()).length;
    } catch {
      waiting = 0;
    }
    const last = this.state.get('lastOk', 0);
    const said = this.state.get('lastError', '');
    const why = !said
      ? ''
      : said === 'unsupported'
        ? tr('This bb has no Desk that takes it; tried again once a day.')
        : said === 'not connected'
          ? tr("bb isn't connected.")
          : tr('The last try failed: %1$s', said);
    return [last ? tr('Last sent %1$s.', ago(this.clock() - last)) : tr('Nothing sent yet.'), tr('%1$d waiting.', waiting), why].filter(Boolean).join(' ');
  }
}

// ------------------------------------------------------------------ the app's one

let app = null;

/** From the app's start: collects from now on. Returns it (null: back to none, for tests). */
function install(telemetry) {
  if (app) app.cancel();
  app = telemetry;
  netLog.observe(app ? (r) => app.request(r) : null);
  return app;
}

/** The rest of the app reports through these; without one installed they do nothing. */
const forward = (name) => (...args) => {
  if (!app) return undefined;
  try {
    return app[name](...args);
  } catch (ex) {
    app.log('telemetry: ' + error(ex)); // Monitoring never breaks what it watches.
    return undefined;
  }
};

module.exports = {
  oldestProblem,
  KEEP,
  KEEP_MS,
  BATCH,
  SOON_MS,
  PROBLEM_MS,
  BUSY_MS,
  RETRY_MS,
  RETRY_MAX_MS,
  UNSUPPORTED_MS,
  IDLE_MS,
  BATCH_CHARS,
  FAILING,
  ON,
  code,
  net,
  what,
  model,
  error,
  at,
  tag,
  bounded,
  snippet,
  batch,
  unknownCommand,
  ago,
  Telemetry,
  install,
  dictation: forward('dictation'),
  message: forward('message'),
  answered: forward('answered'),
  call: forward('call'),
  problem: forward('problem'),
  settled: forward('settled'),
  crash: forward('crash'),
  open: (start) => forward('open')(start) || [],
  delivers: () => !!forward('delivers')(),
};
