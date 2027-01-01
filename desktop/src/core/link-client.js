'use strict';
// Port of LinkClient.java. One link: the app's one connection to whatever is behind an address,
// without knowing what that is (protocol version 1 of dd-link). It opens a WebSocket while something
// needs it (holds, messages on their way, answers awaited), keeps what goes out until the other side
// has it on its disk ("got"), sends it again with the same ID after a drop, and reads what comes back
// by number, so nothing is lost and nothing comes twice.
//
// Java's threads are one here: a change says notify(), and in a moment pass() looks at everything (what
// the keeper, the writer and those who wait did there). What comes is taken in order, one at a time (line).

const crypto = require('crypto');
const fs = require('fs');
const http = require('http');
const https = require('https');
const { SerialQueue } = require('./util');
const netLog = require('./net-log');
const { openSocket } = require('./websocket');

/** Why no connection is tried by itself any more, or only a slow one. */
const Block = {
  NONE: 'NONE',
  /** The key isn't accepted (HTTP 401). */
  KEY: 'KEY',
  /** The other side speaks another version. */
  VERSION: 'VERSION',
  /** Another device took this link over. */
  REPLACED: 'REPLACED',
  /** Something else answers there. */
  NOT_IT: 'NOT_IT',
};

/** It isn't there yet and stays kept: it goes by itself once the connection is back. */
class Later extends Error {
  constructor(why) {
    super(why);
    this.name = 'Later';
    this.later = true;
  }
}

/** It was refused: it isn't there, and doesn't go again by itself. */
class Refused extends Error {
  constructor(why, again) {
    super(why);
    this.name = 'LinkRefused';
    this.again = again;
  }
}

/** The other side answered, but didn't take a file. */
class FileRefused extends Error {
  constructor(status) {
    super('HTTP ' + status);
    this.name = 'FileRefused';
    this.status = status;
  }
}

const VERSION = 1,
  REPLACED_CODE = 4409,
  VERSION_CODE = 4400;

/** Lowered by tests. */
const T = {
  AGAIN_MS: [0, 1_000, 2_000, 5_000, 10_000],
  PING_MS: 20_000,
  SILENT_MS: 45_000,
  CONNECT_MS: 15_000,
  /** Something went out and nothing at all came since: the connection is dead (longer each time in a row). */
  ANSWER_MS: [5_000, 10_000, 20_000],
  /** What couldn't be kept is tried again after this. */
  KEEP_AGAIN_MS: 60_000,
  /** A drop shorter than this isn't worth a word. */
  GONE_MS: 2_000,
  /** Answers are waited for on the open connection this long. */
  AWAIT_MS: 10 * 60_000,
  /** With no call on, what you said goes by itself only this long (NoteFlow.AUTO_MS). */
  FRESH_MS: 15 * 60_000,
  /** A file that makes no progress this long is given up. */
  STALL_MS: 25_000,
};

/** The slowest line that still counts as one: 4 KB a second. */
const SLOW_BYTES_PER_MS = 4;

/** The other side keeps nothing longer than this: nobody needs to hear then what became of it. */
const GONE_FOR_GOOD_MS = 14 * 24 * 60 * 60_000;

/** The hold a call has on the connection. */
const CALL = 'call';

const newId = () => 'm' + crypto.randomBytes(12).toString('base64url');

/** An address and its key, from the one link the user gets. */
class Address {
  constructor(base, key) {
    this.base = base;
    this.key = key;
  }

  /** null when it isn't a complete link. */
  static parse(link) {
    const l = String(link || '').trim().replace(/^dictate-delegate(-beta)?:\/\//i, 'https://');
    const m = /^(https?):\/\/([^\s#?@]+)#([\x21-\x7e]+)$/i.exec(l);
    if (!m) return null;
    const base = m[1].toLowerCase() + '://' + m[2].replace(/\/+$/, '');
    try {
      if (!new URL(base).hostname) return null;
    } catch {
      return null;
    }
    return new Address(base, m[3]);
  }

  host() {
    return new URL(this.base).hostname;
  }

  /** Without encryption only to this device itself. */
  safe() {
    return this.base.startsWith('https://') || ['127.0.0.1', 'localhost'].includes(this.host());
  }

  socket() {
    return 'ws' + this.base.substring(4) + '/v1/ws';
  }

  file(id) {
    return this.base + '/v1/files/' + id;
  }

  toString() {
    return this.base + '/#' + this.key;
  }
}

/** Something on its way out, until "got" or "refused". */
class Frame {
  constructor(json, made, keep) {
    this.json = json;
    this.id = json.id || '';
    this.made = made;
    /** Kept on the disk (else whoever sends it keeps it). */
    this.keep = keep;
    /** It went out on some connection: it may have arrived. */
    this.went = false;
    /** Someone waits for its outcome (await). */
    this.waiters = 0;
    this.got = false;
    this.refused = null;
    /** Not again before then (a refusal that says trying later helps). */
    this.notBefore = 0;
    /** Whoever sent it waits for its outcome (await) and, if it's refused, decides about it: back or leaveIt. */
    this.mine = false;
    /** Nobody could keep it elsewhere (stays): asked again then. */
    this.keptUntil = 0;
    /** Its size, once it went out. */
    this.size = 0;
  }

  said() {
    return this.json.t === 'said';
  }

  /** Somebody's words, a meeting's too. */
  words() {
    return this.said() || this.json.t === 'transcript';
  }

  /** The meeting it belongs to, "" for none. */
  meeting() {
    return this.json.meeting || '';
  }

  /** Large and in no hurry: nothing you said waits behind it. */
  extra() {
    return this.json.t === 'data' || this.json.t === 'report';
  }
}

const str = (o, name) => (o[name] === undefined || o[name] === null ? '' : String(o[name]));
const num = (v) => Number(v) || 0;

/** The largest an ordered map may get; the oldest goes. */
function keepAtMost(map, most) {
  if (map.size > most) map.delete(map.keys().next().value);
}

/** Why a connection failed, in few words (Link.words says them to you). */
function reason(ex) {
  const code = String((ex && ex.code) || (ex && ex.cause && ex.cause.code) || '');
  const m = String((ex && ex.message) || '');
  if (code === 'ENOTFOUND' || code === 'EAI_AGAIN') return 'address not found';
  if (code === 'ECONNREFUSED') return 'connection refused';
  if (code === 'ETIMEDOUT' || /handshake has timed out|timed out/i.test(m)) return 'no answer';
  if (code === 'ENETUNREACH' || code === 'EHOSTUNREACH' || code === 'ENETDOWN' || code === 'EADDRNOTAVAIL') return 'no network';
  if (/^(ERR_TLS|ERR_SSL|CERT_|DEPTH_ZERO|SELF_SIGNED|UNABLE_TO|EPROTO)/.test(code)) return 'no secure connection';
  if (/^E(CONNRESET|PIPE|CONNABORTED)$/.test(code) || !m) return 'the connection was lost';
  return m;
}

/** The time for waits: it counts on, also when the clock is set back. */
function steady() {
  let last = Date.now(),
    add = 0;
  return () => {
    const now = Date.now();
    if (now < last) add += last - now;
    last = now;
    return now + add;
  };
}

/** One connection. */
class Conn {
  constructor(client, now) {
    this.client = client;
    this.began = now;
    this.socket = null;
    this.ready = this.wantsPing = this.over = false;
    /** When it was open and hello went out; 0: not yet. */
    this.greeted = 0;
    this.readyAt = this.pinged = 0;
    /** The newest item when it opened: up to this one they are from before it. */
    this.newest = 0;
    /** When the first thing still unanswered went out (wall clock). */
    this.asked = 0;
    /** The number of the last ping: one goes with everything that wants an answer. */
    this.pings = 0;
    this.out = new Set();
    this.past = 0;
  }

  /** The last ping isn't answered: the other side hasn't read what went before it. */
  unanswered() {
    return this.ready && this.socket.ponged() < this.pings;
  }

  /** Since when nothing at all came though something is unanswered (wall clock). */
  silentSince() {
    return Math.max(this.asked, this.socket.lastFrameAt());
  }

  close() {
    this.over = true;
    if (this.socket) this.socket.close();
  }

  async begin() {
    const c = this.client;
    try {
      const s = await openSocket(
        c.address.socket(),
        { Authorization: 'Bearer ' + c.address.key },
        // In order, one at a time, its end last.
        { message: (text) => void c.line.run(() => this.message(text)).catch((ex) => c.oops('message', ex)), ended: (code, why) => void c.line.run(() => this.ended(code, why)) },
        T.CONNECT_MS,
        'link',
      );
      this.socket = s;
      if (this.over) return s.close();
      this.past = c.past();
      this.greeted = c.clock();
      s.send(JSON.stringify({ t: 'hello', v: VERSION, app: c.app, version: c.version, device: c.device, box: c.box || null, after: c.past() }));
      c.notify(); // Watched for the welcome.
    } catch (ex) {
      this.failed(ex);
    }
  }

  failed(ex) {
    const c = this.client,
      m = String(ex && ex.message);
    if (c.conn !== this) return;
    if (m.startsWith('HTTP 401')) c.blocked = Block.KEY;
    else if (/^(HTTP (2|3|400|404|405|426)|not a WebSocket)/.test(m)) {
      // Once it was the right one, a wrong answer is a passing fault.
      if (!c.box) c.blocked = Block.NOT_IT;
    }
    c.drop(m.startsWith('HTTP ') ? m.replace(/^(HTTP \d{3})[^]*/, '$1') : reason(ex));
  }

  /** Writes what is to go, in order. */
  write() {
    const c = this.client;
    if (this.over || !this.ready) return;
    const now = Date.now();
    try {
      for (;;) {
        let go = null;
        for (const f of c.frames.values()) {
          if (f.got || f.refused || f.notBefore > now || this.out.has(f.id)) continue;
          if (go === null || (go.extra() && !f.extra())) go = f;
          if (!go.extra()) break;
        }
        if (go !== null) {
          this.out.add(go.id);
          if (!go.went) {
            go.went = true;
            if (go.keep) c.change();
            if (go.keep && go.json.t === 'call') c.writeNow(); // Whether its end must be told hangs on it.
          }
          const text = JSON.stringify(go.json);
          go.size = text.length;
          this.ask();
          this.socket.send(text);
          this.socket.ping(this.pings); // Answered at once, also while the other side is busy with it.
          continue;
        }
        if (this.past < c.past()) {
          this.past = c.past();
          this.socket.send(JSON.stringify({ t: 'past', n: this.past }));
        }
        if (!this.wantsPing) return;
        this.wantsPing = false;
        this.ask();
        this.socket.ping(this.pings);
      }
    } catch {
      /* Closed meanwhile: its end is on its way. */
    }
  }

  ask() {
    if (!this.unanswered()) this.asked = Date.now();
    this.pings++;
  }

  ended(code, why) {
    const c = this.client;
    if (c.conn !== this) return;
    if (code === REPLACED_CODE) c.blocked = Block.REPLACED;
    if (code === VERSION_CODE) c.blocked = Block.VERSION;
    c.drop(c.blocked === Block.VERSION && c.reason ? c.reason : c.blocked === Block.REPLACED ? 'another device uses this link now' : why || 'the connection was lost');
  }

  async message(text) {
    const c = this.client;
    let m;
    try {
      m = JSON.parse(text);
      if (m === null || typeof m !== 'object') throw new Error('not an object');
    } catch {
      return netLog.event('link: not understood', '', "a frame that isn't JSON", '', '');
    }
    if (c.conn !== this) return;
    c.answers(this);
    switch (m.t) {
      case 'welcome':
        return c.welcomed(this, m);
      case 'got':
        return c.gotIt(str(m, 'id'));
      case 'refused':
        return c.refusedIt(this, m);
      case 'state':
        return c.stateIs(str(m, 'to'), str(m, 'what'), str(m, 'why'));
      case 'say':
      case 'insert':
      case 'done':
      case 'failed':
      case 'page':
        return c.item(this, m);
      default:
        netLog.event('link: unknown', '', String(m.t).replace(/[^\w-]/g, '').slice(0, 40), '', '');
    }
  }
}

class LinkClient {
  /**
   * address: an Address. disk: { load() → text, save(text, hard) }, one JSON text across restarts; hard:
   * also safe from a power cut (your words). listener, called in order, one at a time (insert, key and
   * welcome may return promises):
   *   key(key) → true once stored: the link was an invitation, which works once; this key counts now.
   *   welcome(name, open, accepts)
   *   connection(up, why)         it's there again, or gone for longer than a moment
   *   say(n, to, call, text, at, late)   late: news from while there was no connection, and you have said
   *                               something since that the other side didn't have yet
   *   insert(n, to, title, text, at) → false: it couldn't be kept, so it's handed over again later
   *   done(to), failed(to, why, again), state(to, what, why)
   *   arrived(said, made)         a message nobody waits for any more (await) arrived after all
   *   stays(said, made, why) → false: it couldn't be kept elsewhere. A message kept here that doesn't go
   *                               by itself any more: refused, or too old
   *   meeting(id, why), page(meeting, file, open)   what a 1.2.0 left of a meeting
   */
  constructor(address, app, version, device, disk, listener, clock = steady()) {
    Object.assign(this, { address, app, version, device, disk, listener, clock });
    this.box = '';
    /** The newest item taken; and those before it that couldn't be kept (null after a restart: it comes again). */
    this.seen = 0;
    this.keepAgain = 0;
    this.unkept = new Map();
    this.frames = new Map();
    /** The latest messages that are there: "got" may come before whoever sent one waits for it. */
    this.there = new Map();
    /** The latest messages answered to the end: sent again (their "got" was lost), nothing more is to come. Kept over a restart. */
    this.answered = new Set();
    /** Messages you let go that had gone out already: if an answer comes, they were there after all. */
    this.letGo = new Map();
    /** Messages the other side has, whose answer isn't complete: ID → when (wall clock). */
    this.open = new Map();
    /** Those of them whose answer waits, as the other side last said: why. */
    this.waiting_ = new Map();
    /** The call going on ("" none), and earlier ones whose end wasn't told yet (its last words are on their way). */
    this.call = '';
    this.ending = new Set();
    /** The items of those calls that weren't heard to the end nor reported: n → { call, upTo } ("" nothing, null not known). */
    this.says = new Map();
    this.holds = new Map();
    this.conn = null;
    this.running = this.stopped = false;
    this.told = true;
    /** Counts the changes of the state: how many there were, are on the disk, and were tried. */
    this.changed = this.stored = this.tried = 0;
    this.tries = this.dead = 0;
    this.nextTry = 0;
    this.up = false;
    this.reason = '';
    this.blocked = Block.NONE;
    this.downSince = clock();
    this.line = new SerialQueue();
    this.watchers = new Set();
    this.soon = false;
    this.timer = null;
    this.busy = false;
    /** Why the stored state couldn't be read: what had waited in it is gone. null: it was. */
    this.broken = null;
    const saved = disk.load();
    if (saved)
      try {
        this.read(JSON.parse(saved));
      } catch (ex) {
        // Rather a link that begins anew than one that never works again.
        this.broken = String(ex.message);
        netLog.event('link: state not readable', '', 'begins anew', '', '');
        this.box = this.call = '';
        this.seen = 0;
        for (const m of [this.answered, this.there, this.unkept, this.frames, this.open, this.waiting_, this.ending, this.says]) m.clear();
      }
  }

  read(o) {
    if (o === null || typeof o !== 'object') throw new Error('not a state');
    this.box = str(o, 'box');
    this.seen = Math.max(num(o.after), num(o.seen));
    for (const id of o.answered || []) {
      this.answered.add(id);
      this.there.set(id, true);
    }
    for (const n of o.unkept || []) this.unkept.set(n, null);
    for (const id of o.ending || []) this.ending.add(id);
    this.call = str(o, 'call');
    for (const x of o.frames || []) {
      const f = new Frame(x.f, num(x.made), true);
      if (!f.id) throw new Error('a frame without an ID');
      f.went = !!x.went;
      if (x.refused !== undefined) f.refused = new Refused(String(x.refused), true);
      this.frames.set(f.id, f);
    }
    for (const [id, at] of Object.entries(o.open || {})) this.open.set(id, num(at));
    for (const [id, why] of Object.entries(o.waits || {})) this.waiting_.set(id, String(why));
    for (const s of o.says || []) this.says.set(s.n, { call: s.call === undefined ? this.call : s.call, upTo: s.upTo === undefined ? null : s.upTo });
  }

  /** The number everything before and with it is done with. */
  past() {
    return this.unkept.size ? Math.min(...this.unkept.keys()) - 1 : this.seen;
  }

  state() {
    const frames = [];
    for (const f of this.frames.values()) if (f.keep) frames.push({ f: f.json, made: f.made, went: f.went, ...(f.refused && { refused: f.refused.message }) });
    return JSON.stringify({
      box: this.box,
      after: this.past(),
      seen: this.seen,
      unkept: [...this.unkept.keys()].sort((a, b) => a - b),
      call: this.call,
      ending: [...this.ending],
      frames,
      open: Object.fromEntries(this.open),
      waits: Object.fromEntries(this.waiting_),
      answered: [...this.answered],
      says: [...this.says].sort((a, b) => a[0] - b[0]).map(([n, s]) => ({ n, call: s.call, upTo: s.upTo })),
    });
  }

  /** Writes the state, if it isn't on the disk as it is. Throws when it couldn't be. */
  write() {
    if (this.stopped || this.stored >= this.changed) return;
    this.tried = this.changed;
    let words = false; // What you said must survive a power cut too, in every file that replaces the last.
    for (const f of this.frames.values()) if (f.keep && f.words()) words = true;
    this.disk.save(this.state(), words);
    this.stored = this.changed;
  }

  /** The same, where what isn't written now is written with the next change (it's only read again after a restart). */
  writeNow() {
    try {
      this.write();
    } catch (ex) {
      netLog.event('link: state not stored', '', String(ex.message), '', '');
    }
  }

  /** The state changed. Written in a moment, unless write is called sooner. */
  change() {
    this.changed++;
    this.notify();
  }

  oops(what, ex) {
    netLog.event('link: ' + what + ' went wrong', '', String((ex && ex.message) || ex), '', '');
  }

  // ------------------------------------------------------------------ who needs the connection

  /** Something needs the connection for ms (0: until release). It's something you did: a stopped connection starts again. */
  hold(who, ms) {
    this.holds.set(who, ms === 0 ? Infinity : this.clock() + ms);
    this.act();
  }

  release(who) {
    this.holds.delete(who);
    this.notify();
  }

  /** You did something that needs it now. */
  act() {
    if (this.stopped) return;
    if (!this.up && !this.reason) this.downSince = this.clock(); // Nobody missed it until now.
    if (this.blocked !== Block.NONE || this.conn === null) {
      this.blocked = Block.NONE;
      this.tries = 0;
      this.nextTry = 0;
    }
    this.running = true;
    this.notify();
  }

  /** The network is another one now, or the computer slept: the connection from before is no good any more. */
  networkChanged() {
    if (!this.running || this.stopped) return;
    if (this.conn) this.drop('the network changed');
    this.tries = 0;
    this.nextTry = 0;
    this.notify();
  }

  /** Stops for good (the link was changed or forgotten). From here on nothing is written any more: its file can go. */
  stop() {
    this.stopped = true;
    if (this.conn) this.drop('closed');
    clearTimeout(this.timer);
    this.timer = null;
    for (const look of [...this.watchers]) look();
  }

  connected() {
    return this.up;
  }

  /** Why there's no connection right now; "" while there is one. */
  why() {
    return this.up ? '' : this.reason;
  }

  block() {
    return this.blocked;
  }

  /** A connection was tried and didn't come about, or broke, and isn't back. */
  gone() {
    return !this.up && (this.blocked !== Block.NONE || (!!this.reason && this.clock() - this.downSince >= T.GONE_MS));
  }

  /** Messages whose answers aren't complete, as far as the app knows, or a text that couldn't be kept. */
  awaits() {
    return this.open.size > 0 || this.unkept.size > 0;
  }

  /** Something kept here hasn't arrived yet. */
  pending() {
    for (const f of this.frames.values()) if (!f.refused) return true;
    return false;
  }

  /** Something of this meeting is still on its way. */
  going(meeting) {
    for (const f of this.frames.values()) if (f.meeting() === meeting) return true;
    return false;
  }

  /** How long the newest of it has waited, ms: an old leftover doesn't set the pace for what you just said. */
  waiting() {
    let newest = 0;
    for (const f of this.frames.values()) if (!f.refused) newest = Math.max(newest, f.made);
    return Math.max(0, Date.now() - newest);
  }

  /** It went out and wasn't confirmed: it may be there. */
  mayBeThere(id) {
    const f = this.frames.get(id);
    return !!f && f.went;
  }

  /** It's here to go by itself, or arrived since the app started. */
  has(id) {
    return this.frames.has(id) || this.there.has(id);
  }

  wanted(now) {
    for (const [who, until] of this.holds) if (until <= now) this.holds.delete(who);
    if (this.holds.size) return true;
    const wall = Date.now();
    for (const f of this.frames.values()) if (!f.refused && (f.waiters > 0 || wall - f.made < T.FRESH_MS)) return true;
    for (const at of this.open.values()) if (wall - at < T.AWAIT_MS) return true;
    return false;
  }

  /** Something changed: everything is looked at in a moment (not in the middle of what changes it). */
  notify() {
    if (this.soon || this.stopped) return;
    this.soon = true;
    queueMicrotask(() => {
      this.soon = false;
      if (this.stopped) return;
      if (this.conn) this.conn.write();
      if (this.running) this.pass();
      for (const look of [...this.watchers]) look();
    });
  }

  /** Tries, watches and ends connections; and what waits too long. */
  pass() {
    if (this.changed > this.tried) this.writeNow();
    for (const f of this.tooOld()) this.leave(f, '');
    if (this.stopped) return;
    const now = this.clock();
    if (this.unkept.size && now >= this.keepAgain) {
      this.keepAgain = now + T.KEEP_AGAIN_MS;
      for (const x of this.unkept.values())
        if (x)
          void this.line.run(async () => {
            if (this.unkept.has(x.n) && (await this.insert(x))) this.kept(x.n);
          });
    }
    let next = Infinity;
    if (!this.wanted(now)) {
      if (this.conn) this.drop(''); // Nobody needs it any more: no failure.
      this.reason = '';
      this.told = true; // Nobody has to hear that.
    } else if (this.conn === null) {
      if (this.blocked === Block.NONE || (this.blocked === Block.KEY && this.call)) {
        if (now >= this.nextTry) {
          this.nextTry = now + T.AGAIN_MS[Math.min(++this.tries, T.AGAIN_MS.length - 1)];
          this.conn = new Conn(this, now);
          void this.conn.begin();
        } else next = this.nextTry;
      }
    }
    const c = this.conn;
    if (c) {
      const wall = Date.now(),
        most = T.ANSWER_MS[Math.min(this.dead, T.ANSWER_MS.length - 1)];
      if (!c.ready) {
        // Open, and no welcome: as dead as one that goes silent later.
        const until = c.greeted === 0 ? c.began + T.CONNECT_MS : c.greeted + most;
        if (now >= until) {
          if (c.greeted !== 0) this.dead++;
          this.drop('no answer');
        } else next = until;
      } else {
        const quiet = wall - c.socket.lastFrameAt();
        this.answers(c);
        const answer = most + this.underWay(c);
        if (quiet >= T.SILENT_MS || (c.unanswered() && wall - c.silentSince() >= answer)) {
          this.dead++;
          this.drop('no answer');
        } else {
          if (now - c.pinged >= T.PING_MS) {
            c.pinged = now;
            c.wantsPing = true;
            c.write();
          }
          next = Math.min(c.pinged + T.PING_MS, now + Math.max(1, T.SILENT_MS - quiet));
          if (c.unanswered()) next = Math.min(next, now + Math.max(1, answer - (wall - c.silentSince())));
        }
      }
    }
    if (this.conn === null && next === Infinity && this.blocked === Block.NONE && this.wanted(now)) next = Math.max(now, this.nextTry);
    if (this.up !== this.told && (this.up || this.gone())) {
      this.told = this.up;
      const up = this.up,
        why = this.reason;
      void this.line.run(() => this.listener.connection(up, why)).catch((ex) => this.oops('connection', ex));
    } else if (!this.up && this.told && this.reason) next = Math.min(next, Math.max(now + 1, this.downSince + T.GONE_MS));
    // Holds, awaited answers and messages run out: looked at again now and then.
    if (this.wanted(now)) next = Math.min(next, now + 30_000, ...this.holds.values());
    const wall = Date.now();
    if ([...this.unkept.values()].some((x) => x)) next = Math.min(next, Math.max(now + 1, this.keepAgain));
    for (const f of this.frames.values())
      for (const at of [f.notBefore, f.keptUntil]) if (at > wall) next = Math.min(next, now + at - wall);
    clearTimeout(this.timer);
    this.timer = null;
    if (next === Infinity) return;
    this.timer = setTimeout(() => this.notify(), Math.max(1, next - now));
    if (this.timer.unref) this.timer.unref(); // An app that ends isn't held up by it.
  }

  /** Everything asked on this connection was answered, so it isn't a dead one. */
  answers(c) {
    if (c.ready && c.pings > 0 && !c.unanswered()) this.dead = 0;
  }

  /** How much longer an answer may take for what is on its way on a slow line. What you said doesn't wait that long for the rest. */
  underWay(c) {
    let words = 0,
      extra = 0,
      waiting = false;
    for (const f of this.frames.values()) {
      if (f.refused || f.notBefore > Date.now()) continue;
      if (!f.extra()) waiting = true;
      if (!c.out.has(f.id)) continue;
      if (f.extra()) extra += f.size;
      else words += f.size;
    }
    return Math.min(35_000, (waiting ? words : words + extra) / SLOW_BYTES_PER_MS);
  }

  /** What you said that was refused with nobody waiting for it, or has waited too long, unless its call is still on. */
  tooOld() {
    const out = [],
      now = Date.now(),
      on = this.holds.has(CALL);
    for (const f of [...this.frames.values()]) {
      const forGood = now - f.made >= GONE_FOR_GOOD_MS;
      if (f.keep && !f.said() && !f.meeting() && forGood) {
        this.frames.delete(f.id);
        this.change();
      } else if (f.meeting()) {
        if (forGood) out.push(f);
      } else if (f.keep && f.said() && f.waiters === 0 && !f.mine && now >= f.keptUntil && (f.refused || (!(on && (f.json.call || '') === this.call) && now - f.made >= T.FRESH_MS))) out.push(f);
    }
    return out;
  }

  /** It doesn't go by itself any more: whoever listens keeps it, then it's let go here. */
  leave(f, why) {
    const meeting = !!f.meeting();
    let taken = meeting;
    if (!meeting)
      try {
        taken = this.listener.stays(f.json, f.made, f.refused ? f.refused.message : why);
      } catch (ex) {
        this.oops('stays', ex);
      }
    if (!taken) {
      f.keptUntil = Date.now() + T.KEEP_AGAIN_MS;
      return;
    }
    this.frames.delete(f.id);
    if (!meeting) this.untell(f);
    this.change();
    this.writeNow();
    if (meeting) this.listener.meeting(f.id, why);
  }

  /** This connection is over. */
  drop(why) {
    const c = this.conn;
    this.conn = null;
    if (this.up || this.downSince === 0) this.downSince = this.clock();
    if (this.up && this.clock() - c.readyAt > 5_000) {
      // It worked: again at once. One that only just opened waits its turn.
      this.tries = 0;
      this.nextTry = 0;
    }
    this.up = false;
    if (why) this.reason = why;
    if (c) c.close();
    this.notify();
  }

  // ------------------------------------------------------------------ what comes

  async welcomed(c, m) {
    const key = str(m, 'key');
    if (key) {
      // Before anything else. When it can't be stored the invitation stays in use: it works until the new key does.
      const a = Address.parse(this.address.base + '/#' + key);
      let stored = false;
      try {
        stored = a !== null && (await this.listener.key(key));
      } catch (ex) {
        this.oops('key', ex);
      }
      if (stored) this.address = a;
      else netLog.event('link: new key', '', a === null ? 'not a key' : 'not stored', '', '');
    }
    if (this.conn !== c || c.ready) return;
    const lost = [],
      texts = []; // Of the old mailbox, not stored yet: a last try.
    const now = str(m, 'box');
    if (now !== this.box) {
      // Another mailbox: what was awaited from the old one never comes.
      lost.push(...this.open.keys());
      this.says.clear();
      this.box = now;
      this.seen = num(m.n);
      for (const x of this.unkept.values()) if (x) texts.push(x);
      this.unkept.clear();
      this.change();
    }
    c.newest = num(m.n);
    c.past = this.past();
    this.writeNow();
    await this.listener.welcome(str(m, 'name'), str(m, 'open'), Array.isArray(m.accepts) ? m.accepts.map(String) : []);
    for (const x of texts) if (!(await this.insert(x))) netLog.event('link: a text not stored', '', 'its mailbox is gone', '', '');
    for (const id of lost) await this.failed(id, 'it was set up anew and no longer has this message', true);
    if (this.conn !== c) return;
    c.ready = true;
    c.readyAt = c.pinged = this.clock();
    this.up = true;
    this.blocked = Block.NONE;
    this.reason = '';
    this.notify();
  }

  /** How far a message is: one that waits may get its answer hours from now. */
  async stateIs(to, what, why) {
    if (this.open.has(to)) {
      if (what === 'waiting') {
        if (this.waiting_.get(to) !== why) {
          this.waiting_.set(to, why);
          this.change();
        }
      } else if (this.waiting_.delete(to)) {
        this.open.set(to, Date.now()); // It goes on: from now on an answer can come.
        this.change();
      }
    }
    await this.listener.state(to, what, why);
  }

  /** Why the answer to this message waits, as last heard ("" without a reason); null when it doesn't. */
  waits(id) {
    return this.waiting_.has(id) ? this.waiting_.get(id) : null;
  }

  async failed(id, why, again) {
    await this.listener.failed(id, why, again);
    this.open.delete(id);
    this.waiting_.delete(id);
    this.change();
    this.writeNow();
  }

  async gotIt(id) {
    const f = this.frames.get(id);
    if (!f || f.refused) return;
    f.got = true;
    this.frames.delete(id);
    this.isThere(id);
    if (f.said() && !this.answered.has(id)) this.open.set(id, Date.now());
    this.change();
    const waited = f.waiters > 0 || f.mine;
    this.writeNow();
    sent(f, 'there');
    if (!waited && f.said()) await this.listener.arrived(f.json, f.made);
    if (f.meeting()) await this.listener.meeting(id, null);
  }

  isThere(id) {
    this.there.delete(id);
    this.there.set(id, true);
    keepAtMost(this.there, 100);
  }

  async refusedIt(c, m) {
    const id = str(m, 'id'),
      why = str(m, 'why'),
      again = m.again === true;
    if (!id) {
      // Not a message: this app as it is. Its close follows.
      if (!again) this.blocked = Block.VERSION;
      this.reason = why;
      if (this.conn === c) this.drop(why);
      return;
    }
    const f = this.frames.get(id);
    if (!f) return;
    sent(f, 'refused' + (why ? ': ' + why : ''));
    // What was said in a meeting goes again with its next part, not by itself.
    const retry = again && !f.said() && f.keep && f.json.t !== 'transcript';
    if (retry) {
      f.notBefore = Date.now() + 30_000;
      c.out.delete(id);
    } else {
      f.refused = new Refused(why || 'refused', again);
      // What you said stays till someone has it (back, stays); the rest is over.
      // What isn't kept has someone waiting for it (await), who takes it away.
      if (f.keep && !f.said()) this.frames.delete(id);
      else f.went = false;
      this.change();
    }
    this.notify();
    this.writeNow();
    if (!retry && f.meeting()) await this.listener.meeting(id, why || 'refused');
  }

  async item(c, m) {
    const n = num(m.n),
      to = str(m, 'to'),
      of = str(m, 'call'),
      say = m.t === 'say';
    let late = false;
    if (this.conn !== c || (n <= this.seen && !this.unkept.has(n))) return;
    if (say) {
      // Written down before it can play: what the app is stopped over isn't taken for heard.
      if (of && (of === this.call || this.ending.has(of))) this.says.set(n, { call: of, upTo: '' });
      this.seen = Math.max(this.seen, n);
      this.change();
      if (!to && n <= c.newest) for (const f of this.frames.values()) if (f.said() && !f.refused && (f.json.call || '') === of) late = true;
      this.writeNow();
    }
    if (to) {
      await this.gotIt(to); // What is answered is there: its "got" was lost with a connection.
      this.isThere(to); // Also one nobody waits for here any more: not sent again.
      const gone = this.letGo.get(to);
      this.letGo.delete(to);
      if (gone) await this.listener.arrived(gone.json, gone.made);
    }
    let kept = true;
    try {
      if (say) await this.listener.say(n, to, of, str(m, 'text') + str(m, 'sep'), num(m.at), late);
      else if (m.t === 'insert') kept = await this.insert(m);
      else if (m.t === 'done') await this.listener.done(to);
      else if (m.t === 'page') await this.listener.page(str(m, 'meeting'), str(m, 'file'), str(m, 'open'));
      else await this.listener.failed(to, str(m, 'why'), m.again === true);
    } catch (ex) {
      this.oops(String(m.t), ex);
    }
    if (m.t === 'done' || m.t === 'failed') {
      this.open.delete(to);
      this.waiting_.delete(to);
      if (to && !this.answered.has(to)) {
        this.answered.add(to);
        keepAtMost(this.answered, 50);
      }
    }
    // After it was taken: rather twice than never (those who take it know it by n). One that
    // couldn't be kept holds up nothing behind it.
    if (!kept) {
      this.unkept.set(n, m);
      this.keepAgain = this.clock() + T.KEEP_AGAIN_MS;
    }
    this.seen = Math.max(this.seen, n);
    this.change();
    if (kept) this.kept(n);
    this.writeNow();
  }

  async insert(m) {
    try {
      return (await this.listener.insert(num(m.n), str(m, 'to'), str(m, 'title'), str(m, 'text'), num(m.at))) !== false;
    } catch (ex) {
      this.oops('insert', ex);
      return false;
    }
  }

  /** A text that couldn't be kept before is now. */
  kept(n) {
    if (this.unkept.delete(n)) this.change();
  }

  // ------------------------------------------------------------------ what goes

  /** From here on it goes by itself; one that is kept also after a restart, once it's written (write). */
  put(f) {
    this.frames.set(f.id, f);
    if (this.conn) this.conn.out.delete(f.id); // Refused or given up before, on this very connection: it goes again.
    if (f.keep) this.change();
    this.act();
  }

  /** Those of the call that aren't told yet ([{ n, upTo }]); they're told with this. */
  tell(missed) {
    const out = [];
    for (const { n, upTo } of missed) if (this.says.delete(n)) out.push({ n, upTo: upTo === undefined ? null : upTo });
    return out;
  }

  /** You finished: it's kept until the other side has it. The same id again is the same message. Throws when it couldn't be kept. */
  said(id, from, ofCall, text, at, missed, parts, files, keep) {
    if (this.there.has(id)) return;
    if (this.frames.has(id)) return this.act();
    const f = { t: 'said', id, from, call: ofCall || null, text, at };
    const m = this.tell(missed);
    if (m.length) f.missed = m;
    if (parts && parts.length) f.parts = parts;
    if (files && files.length) f.files = files;
    const frame = new Frame(f, Date.now(), keep);
    frame.mine = true;
    this.put(frame);
    if (!keep) return;
    try {
      this.write();
    } catch (ex) {
      this.frames.delete(id);
      this.untell(frame);
      throw ex;
    }
  }

  report(id, text, files) {
    if (this.frames.has(id)) return;
    this.put(new Frame({ t: 'report', id, text, ...(files && files.length && { files }) }, Date.now(), false));
  }

  /** What a 1.2.0 left of a meeting: a frame of it, kept until it's there. Throws when it couldn't be kept nor went. */
  meeting(frame) {
    const f = new Frame(frame, Date.now(), true);
    this.put(f);
    try {
      this.write();
    } catch (ex) {
      if (!f.went && this.frames.delete(f.id)) throw ex;
      // On its way already: it isn't told as lost, or it would be there twice.
    }
  }

  /** Technical data, in the app's envelope: its fields go beside "events". */
  data(id, envelope) {
    if (this.frames.has(id)) return;
    this.put(new Frame({ ...envelope, t: 'data', id }, Date.now(), false));
  }

  /** A call begins. One the app was stopped in ends first; one whose end is still being told goes on ending. */
  callStarted(id, at) {
    if (!this.holds.has(CALL)) this.lost();
    else if (this.call) this.ending.add(this.call);
    this.call = id;
    const f = new Frame({ t: 'call', id: newId(), call: id, state: 'started', at }, Date.now(), true);
    this.put(f);
    this.hold(CALL, 0);
    try {
      this.write();
    } catch (ex) {
      if (this.frames.delete(f.id) && !f.went) this.call = '';
      this.holds.delete(CALL);
      throw ex;
    }
  }

  /**
   * The call is over. missed: how far the items not heard to the end were heard; the others of the
   * call weren't at all. If the other side never heard it start, it needn't hear of its end. Returns
   * the frame's ID to wait for, "" when there is nothing to tell.
   */
  callEnded(id, at, missed) {
    if (this.call !== id && !this.ending.has(id)) return '';
    for (const m of missed) if (this.says.has(m.n)) this.says.set(m.n, { call: id, upTo: m.upTo === undefined ? null : m.upTo });
    const frame = this.endCall(id, at);
    this.writeNow(); // Not written, it's told again at the next start.
    return frame;
  }

  /** At the app's start: a call it was stopped in is over. */
  callLost() {
    if (this.holds.has(CALL)) return;
    this.lost();
    this.writeNow();
  }

  lost() {
    if (this.call) this.ending.add(this.call);
    for (const id of [...this.ending]) this.endCall(id, 0);
  }

  /** The app reads this item aloud now: how far it came isn't known, should the app be stopped meanwhile. */
  reading(n) {
    const s = this.says.get(n);
    if (!s) return;
    this.says.set(n, { call: s.call, upTo: null });
    this.change();
  }

  endCall(id, at) {
    let started = null,
      said = false;
    for (const f of this.frames.values()) {
      if (f.json.t === 'call' && f.json.call === id && f.json.state === 'started') started = f;
      if (f.said() && f.json.call === id) said = true;
    }
    const all = [...this.says].filter(([, s]) => s.call === id).sort((a, b) => a[0] - b[0]).map(([n, s]) => ({ n, upTo: s.upTo }));
    if (this.call === id) this.call = '';
    this.ending.delete(id);
    this.change();
    const missed = this.tell(all);
    if (started && !started.went && !said) {
      this.frames.delete(started.id);
      return '';
    }
    const f = new Frame({ t: 'call', id: newId(), call: id, state: 'ended', at: at || null, missed }, Date.now(), true);
    this.put(f);
    return f.id;
  }

  /** Read aloud to the end, or you took it. */
  heard(n) {
    if (!(n > 0)) return;
    this.says.delete(n);
    this.put(new Frame({ t: 'heard', id: newId(), ns: [n] }, Date.now(), true));
  }

  /**
   * Waits until the other side has it. Throws Refused, or, when that takes longer (goneMs without a
   * connection, ms in all), Later: kept, it goes by itself; not kept, it doesn't go any more.
   */
  await(id, goneMs, ms) {
    const f = this.frames.get(id);
    if (!f) return Promise.resolve(); // It went meanwhile.
    const until = this.clock() + ms;
    f.waiters++;
    return new Promise((resolve, reject) => {
      let timer = null;
      const over = (then, value) => {
        clearTimeout(timer);
        this.watchers.delete(look);
        f.waiters--;
        this.notify();
        then(value);
      };
      const look = () => {
        clearTimeout(timer);
        if (f.got) return over(resolve);
        if (f.refused) {
          if (!f.keep) this.frames.delete(id);
          return over(reject, f.refused);
        }
        const now = this.clock();
        let left = until - now;
        if (!this.up) {
          const stuck = this.blocked !== Block.NONE && this.conn === null;
          left = stuck ? 0 : Math.min(left, !this.reason ? left : Math.max(this.downSince, until - ms) + goneMs - now);
        }
        if (left <= 0 || this.stopped) {
          if (!f.keep) this.frames.delete(id);
          f.mine = false;
          return over(reject, new Later(this.up || !this.reason ? 'no answer' : this.reason));
        }
        timer = setTimeout(look, Math.min(left, 1_000));
      };
      this.watchers.add(look);
      look();
    });
  }

  /** A refused message is in your hands again (its words are kept there): what it told of items not heard is untold. */
  back(id) {
    const f = this.frames.get(id);
    if (!f || !f.refused) return;
    this.frames.delete(id);
    this.untell(f);
    this.change();
    this.writeNow();
  }

  /** A message didn't arrive, so neither did what it told of items not heard. */
  untell(f) {
    const of = f.json.call;
    if (of && (of === this.call || this.ending.has(of))) for (const m of f.json.missed || []) this.says.set(m.n, { call: of, upTo: m.upTo });
  }

  /** A refused message whose words nobody has any more: the listener keeps it (stays). */
  leaveIt(id) {
    const f = this.frames.get(id);
    if (!f) return;
    f.mine = false;
    this.untell(f);
    delete f.json.missed;
    this.change();
  }

  /** You don't want it sent any more. */
  take(id) {
    const f = this.frames.get(id);
    if (!f) return;
    this.frames.delete(id);
    if (f.went) {
      this.letGo.set(id, f);
      keepAtMost(this.letGo, 20);
    }
    this.untell(f);
    this.change();
    this.writeNow();
  }

  /**
   * The link is given up: what you said and hasn't arrived is handed to the listener (stays) first;
   * then that no answer comes any more to what did (failed). A text that couldn't be stored gets a last
   * try. False: something couldn't be kept.
   */
  async giveUp(why, unanswered) {
    const left = [...this.frames.values()].filter((f) => f.keep && f.said()),
      meetings = [...this.frames.values()].filter((f) => f.meeting());
    for (const f of left) this.leave(f, why);
    if (left.some((f) => this.frames.has(f.id))) return false;
    for (const x of [...this.unkept.values()]) {
      if (!x) continue;
      if (!(await this.insert(x))) return false;
      this.kept(x.n);
    }
    for (const id of [...this.open.keys()]) await this.failed(id, unanswered, false);
    for (const f of meetings) this.listener.meeting(f.id, why);
    return true;
  }

  /** Waits until everything kept went, or ms are over. */
  flush(ms) {
    this.hold('flush', ms);
    const until = this.clock() + ms;
    return new Promise((resolve) => {
      let timer = null;
      const look = () => {
        clearTimeout(timer);
        const left = until - this.clock();
        if (!this.pending() || this.stopped || this.blocked !== Block.NONE || left <= 0) {
          this.watchers.delete(look);
          this.release('flush');
          return resolve();
        }
        timer = setTimeout(look, Math.min(left, 1_000));
      };
      this.watchers.add(look);
      look();
    });
  }

  // ------------------------------------------------------------------ files

  /**
   * Stores a file on the other side, for a message that names it. data: a Buffer, or a file's path. One
   * that stands still is broken off, however long a slow line takes for the whole of it. progress(bytes sent).
   */
  upload(id, data, type, progress = () => {}) {
    const url = this.address.file(id),
      size = typeof data === 'string' ? fs.statSync(data).size : data.length;
    return netLog.request('link file', 'PUT', url, (net) =>
      new Promise((resolve, reject) => {
        const req = (url.startsWith('https:') ? https : http).request(url, {
          method: 'PUT',
          headers: { Authorization: 'Bearer ' + this.address.key, 'Content-Type': type, 'Content-Length': size },
        });
        let timer = null,
          over = false; // Answered or failed: the answer may come before the last piece is said to be written.
        const alive = (ms) => {
          clearTimeout(timer);
          if (over) return;
          timer = setTimeout(() => req.destroy(Object.assign(new Error('no answer'), { code: 'ETIMEDOUT' })), ms);
        };
        const fail = (ex) => {
          over = true;
          clearTimeout(timer);
          reject(ex);
        };
        net.sent(size);
        alive(T.STALL_MS);
        req.on('response', (res) => {
          res.resume();
          over = true;
          clearTimeout(timer);
          net.status(res.statusCode);
          if (res.statusCode >= 300) {
            req.destroy();
            return reject(new FileRefused(res.statusCode));
          }
          res.on('error', () => {});
          resolve();
        });
        req.on('error', fail);
        (async () => {
          let sent = 0;
          const source = typeof data === 'string' ? fs.createReadStream(data, { highWaterMark: 65_536 }) : pieces(data);
          for await (const piece of source) {
            if (req.destroyed) return;
            await new Promise((ok, no) => req.write(piece, (ex) => (ex ? no(ex) : ok())));
            alive(T.STALL_MS);
            progress((sent += piece.length));
          }
          req.end();
          alive(60_000);
        })().catch((ex) => {
          req.destroy();
          fail(ex);
        });
      }),
    );
  }
}

function* pieces(data) {
  for (let at = 0; at < data.length; at += 65_536) yield data.subarray(at, at + 65_536);
}

/** What became of something sent, in the technical log: its kind, ID and time, never its words. */
function sent(f, result) {
  netLog.event('link send', '', result, f.id, f.json.t + ', ' + (Date.now() - f.made) + ' ms');
}

module.exports = { LinkClient, Address, Block, Later, Refused, FileRefused, CALL, GONE_FOR_GOOD_MS, T, newId, reason, steady };
