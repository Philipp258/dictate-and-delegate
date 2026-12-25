'use strict';
// The app's one way out: a WebSocket to the service the user's link names. What you say goes there,
// what is said back comes from there, and the app knows nothing else about it (the protocol, version 1:
// docs/PROTOCOL.md of dd-link). This file is the whole of the protocol; the call, the
// notes and the settings use what is below:
//
//   parse(text)                      a pasted link → { address, key }
//   probe(link, hello)               does somebody answer there? → the service's welcome,
//                                    with the key to use from then on: a link is an invitation that works once
//   new Link({ state, … })
//     send(frame, …) → promise       one frame, resolved once the service has it
//     callStarted / callEnding / callEnded, heard    a call, and what of it you heard
//     hold() / warm() / look()       when the connection is wanted besides that
//     events: say, insert, done, failed, page, progress (what comes), arrived, withdrawn, dropped
//     (what became of a kept frame nobody waits for any more), status
//
// What must not get lost is in a file before it goes (keep) and stays there until the service says
// it has it, across cuts and restarts, always under the same id. So does the place in the service's
// mailbox, and which answers of a call you haven't heard: the end of the call names them, also after
// the app was killed.

const { EventEmitter } = require('events');
const crypto = require('crypto');
const net = require('net');
const os = require('os');
const { tr } = require('./util');
const netLog = require('./net-log');

const VERSION = 1;

/** Where the pieces of the state are kept (a FilePrefs of its own). */
const KEY = 'link';

const TIMES = {
  /** The first try after a cut goes at once; then these, the last one again and again. */
  again: [1_000, 2_000, 5_000, 10_000],
  /** Outside a call it tries that closely for this long, then this seldom. */
  closely: 10 * 60_000,
  seldom: 5 * 60_000,
  /** A connection that broke sooner than this didn't really stand: the next try waits. */
  stood: 5_000,
  handshake: 10_000,
  welcome: 10_000,
  beat: 1_000,
  ping: 20_000,
  silent: 45_000,
  /** Something was sent and nothing at all came back for this long: the connection is dead, however open it looks. */
  deaf: 8_000,
  /** An answer is waited for this long with an open connection; after it the app only looks now and then. */
  await: 10 * 60_000,
  /** Older ones aren't looked for: the service keeps nothing longer. */
  forget: 14 * 24 * 3600_000,
  warm: 2 * 60_000,
  look: 5_000,
  linger: 2_000,
  /** What you said goes by itself this long; then, with no call on, only you send it. */
  fresh: 15 * 60_000,
};

/** A file larger than this isn't taken. */
const FILE_MAX = 90_000_000;

const ALPHABET = 'abcdefghijkmnpqrstuvwxyz23456789';
/** An id for a frame: twelve letters and digits nobody misreads. */
function newId() {
  let s = '';
  for (let i = 0; i < 12; i++) s += ALPHABET[crypto.randomInt(ALPHABET.length)];
  return s;
}

// ------------------------------------------------------------------ the link

const LOCAL = new Set(['127.0.0.1', 'localhost', '[::1]']);

/** "https://host/path/#key", or the same as dictate-delegate://, → { address, key }; throws what is wrong with it. */
function parse(text) {
  const s = String(text || '').trim().replace(/^<|>$/g, '');
  const incomplete = () => new Error(tr("That isn't a complete link: it starts with https:// and has a # and a key at the end."));
  let u;
  try {
    u = new URL(s.replace(/^dictate-delegate(-beta)?:\/\//i, 'https://'));
  } catch {
    throw incomplete();
  }
  const key = u.hash.slice(1);
  if (!/^https?:$/.test(u.protocol) || !u.hostname || !/^[\x21-\x7e]+$/.test(key)) throw incomplete();
  if (u.protocol === 'http:' && !LOCAL.has(u.hostname)) throw new Error(tr('Only https:// works, except for an address on this device.'));
  return { address: u.origin + u.pathname.replace(/\/+$/, ''), key };
}

/** The host as you see it. */
function hostOf(address) {
  try {
    return new URL(address).host;
  } catch {
    return '';
  }
}

/** The service won't take it: why, in its words; again: trying later can help. */
class Refused extends Error {
  constructor(why, again = false) {
    super(why || tr('refused without a reason'));
    this.name = 'Refused';
    this.again = again === true;
  }
}

/** No connection. kind: "key" (not accepted), "version", "replaced" (another app has the link now) or "gone". */
class NotConnected extends Error {
  constructor(message, kind = 'gone', cause) {
    super(message, cause ? { cause } : undefined);
    this.name = 'NotConnected';
    this.kind = kind;
    if (cause && cause.status) this.status = cause.status;
  }
}

/** Why a connection failed, short, in words. */
function why(ex) {
  if (ex && ex.status) return 'HTTP ' + ex.status;
  const kind = netLog.classify(ex);
  const words = { 'DNS failure': tr('its address is unknown right now'), 'connect timeout': tr('no answer in time'), timeout: tr('no answer in time'), 'network unreachable': tr('no network') };
  return words[kind] || (kind.startsWith('app error') ? String((ex && ex.message) || ex) : kind);
}

/** What a failed connection is, said in full. */
function explain(address, ex) {
  if (ex instanceof NotConnected) return ex;
  const host = hostOf(address);
  if (ex && ex.status === 401) return new NotConnected(tr("%1$s doesn't accept this link. It may have been taken back: ask for a new one.", host), 'key', ex);
  if (ex instanceof Refused) return new NotConnected(tr('%1$s needs another version of the app: %2$s', host, ex.message), 'version', ex);
  if (ex && ex.status === 404) return new NotConnected(tr("Something answers at %1$s, but it isn't a service for this app.", host), 'gone', ex);
  return unreachable(host, why(ex), ex);
}

const unreachable = (host, reason, ex) => Object.assign(new NotConnected(tr("%1$s can't be reached: %2$s", host, reason), 'gone', ex), { reason });

/**
 * One connection: resolves { ws, welcome, early } once the service welcomed the app, else rejects
 * with why. early: what came right behind the welcome, before anybody listened.
 */
function connect({ address, key }, hello, { WebSocket = require('ws'), times = TIMES, onSocket = () => {} } = {}) {
  const url = address.replace(/^http/, 'ws') + '/v1/ws';
  return netLog.request('link connect', 'GET', url, (log) => new Promise((ok, no) => {
    const ws = new WebSocket(url, { headers: { Authorization: 'Bearer ' + key }, handshakeTimeout: times.handshake, maxPayload: 16_000_000 });
    onSocket(ws);
    let timer = null;
    const fail = (ex) => {
      clearTimeout(timer);
      ws.terminate();
      no(ex);
    };
    ws.on('unexpected-response', (_req, res) => {
      log.status(res.statusCode);
      res.resume();
      fail(Object.assign(new Error('HTTP ' + res.statusCode), { status: res.statusCode }));
    });
    ws.on('error', fail);
    ws.on('close', (code) => fail(Object.assign(new Error('closed (' + code + ')'), { closed: code })));
    ws.on('open', () => {
      log.status(101);
      timer = setTimeout(() => fail(Object.assign(new Error('no welcome in time'), { name: 'TimeoutError' })), times.welcome);
      ws.send(JSON.stringify({ t: 'hello', v: VERSION, app: 'mac', ...hello }));
    });
    ws.on('message', function first(raw) {
      let m = null;
      try {
        m = JSON.parse(raw);
      } catch {
        /* Not the protocol: said below. */
      }
      if (m && m.t === 'refused') return fail(new Refused(m.why, m.again));
      if (!m || m.t !== 'welcome') return fail(Object.assign(new Error('not the protocol'), { status: 404 }));
      if (m.key != null && !/^[\x21-\x7e]+$/.test(m.key)) return fail(Object.assign(new Error('a key that is none'), { status: 404 }));
      if (m.v !== VERSION) return fail(new Refused(tr('it speaks version %1$s', m.v)));
      clearTimeout(timer);
      ws.off('message', first);
      ws.off('error', fail);
      ws.removeAllListeners('close');
      ws.on('error', () => {}); // Its close follows.
      const early = [];
      const keep = (r) => early.push(r);
      ws.on('message', keep);
      ok({ ws, welcome: m, early, keep });
    });
  })).catch((ex) => {
    throw explain(address, ex);
  });
}

/**
 * Is there a service behind this link, and does it take the key? Its welcome; key in it is the one to
 * keep from now on, which isn't the link's if that was an invitation. Nothing is kept here.
 */
async function probe(link, hello, opts) {
  const { ws, welcome } = await connect(link, { ...hello, box: null, after: 0 }, opts).catch((ex) => {
    if (ex.kind !== 'key') throw ex;
    throw new NotConnected(tr("%1$s doesn't accept this link. A link works only once, and only for a day: ask for a new one.", hostOf(link.address)), 'key', ex.cause);
  });
  ws.close(1000);
  return { ...welcome, key: welcome.key || link.key };
}

const clip = (s, n = 40) => {
  const t = String(s || '').replace(/\s+/g, ' ').trim();
  return t.length > n ? t.slice(0, n - 1).trimEnd() + '…' : t;
};

// ------------------------------------------------------------------ the connection

class Link extends EventEmitter {
  /**
   * state: a FilePrefs, written at once; key() → the device key ("" for none); newKey(key): the service
   * gave another one, resolves once it's saved; hadBefore(): an assistant was set up before there were
   * links, and none was connected since; hello: { version,
   * device }; times: other TIMES (tests).
   */
  constructor({ state, key, newKey = async () => {}, hadBefore = () => false, hello = {}, log = () => {}, clock = () => Date.now(), times = {}, WebSocket, fetch: f = (...a) => globalThis.fetch(...a), addresses = () => Object.values(os.networkInterfaces()).flat().map((a) => a.address) }) {
    super();
    Object.assign(this, { state, key, newKey, hadBefore, hello, log, clock, WebSocket, fetch: f, addresses });
    this.times = { ...TIMES, ...times };
    const saved = state.get(KEY, {});
    /** address, box, after, name, open, accepts; queue: frames kept; awaited: { id: { at, call, waits } } (waits: why the answer waits); calls: { id: { at, says, ended? } }. */
    this.s = { address: '', box: null, after: 0, name: '', open: '', accepts: [], awaited: {}, calls: {}, ...saved };
    /** What goes, in order: { frame, at, keep, note, sentAt, resolve, reject, done }; a kept one is in the file too. */
    this.queue = (saved.queue || []).map((e) => ({ ...e, keep: true, old: true }));
    delete this.s.queue;
    this.live = new Set(); // The calls going on.
    this.holds = new Set();
    this.warmTill = this.lookTill = 0;
    this.ws = null;
    this.ready = false;
    this.connecting = false;
    this.fails = 0;
    this.trying = 0; // Since when it tries without success.
    this.trouble = null; // The NotConnected of the last try, while there is no connection.
    this.replaced = false;
    this.timer = this.tender = null;
    this.stopped = true;
  }

  // ---------------------------------------------------------------- what the app asks

  configured() {
    return !!(this.s.address && this.key());
  }

  /** You had an assistant before the update to links, and it isn't reached until you paste one: said wherever you'd use it. */
  needsLink() {
    return !this.configured() && this.hadBefore();
  }

  host() {
    return hostOf(this.s.address);
  }

  /** Which link it is: another one from the same address is another device there. */
  which() {
    return this.host() + ' ' + (this.s.mark || '');
  }

  /** What is behind it, as the service calls it; "" before it said so. */
  name() {
    return clip(this.s.name);
  }

  /** The same in a sentence; start: at its beginning. */
  who(start = false) {
    return this.name() || (start ? tr('Your assistant') : tr('your assistant'));
  }

  /** Where the conversation can be read, "" for nowhere. */
  open() {
    return this.s.open;
  }

  /** Which mailbox the numbers of what came belong to. */
  box() {
    return this.s.box;
  }

  /** Something you said in a call that is over hasn't got through yet. */
  unsent() {
    return this.queue.some((e) => e.frame.t === 'said' && e.frame.call && !this.live.has(e.frame.call));
  }

  /** Why the answer to this message waits: the assistant can't be reached, or it pauses (a usage limit); "" when it doesn't. */
  waits(id) {
    return (this.s.awaited[id] || {}).waits || '';
  }

  accepts(what) {
    return this.configured() && this.s.accepts.includes(what);
  }

  /**
   * { configured, needsLink, ready, why, kind, reason }: why there's no connection right now although one is
   * wanted ("" there is, or none is wanted); reason: the same in a few words.
   */
  status() {
    const t = this.ready || !this.trouble ? null : this.trouble;
    return { configured: this.configured(), needsLink: this.needsLink(), ready: this.ready, why: t ? t.message : '', kind: t ? t.kind : '', reason: t ? t.reason || t.message : '' };
  }

  /** The app started: what a killed app left goes on its way. */
  start() {
    this.stopped = false;
    // A call that was on: you can't have heard more of it, and how far you heard the last one isn't known.
    for (const [call, c] of Object.entries(this.s.calls)) this.callEnded(call, c.ended || null, null);
    this.look();
    return this;
  }

  /** Quitting. What didn't go is kept. */
  stop() {
    this.stopped = true;
    clearTimeout(this.timer);
    clearTimeout(this.tender);
    this.timer = this.tender = null;
    this.drop();
  }

  /** From now on with this link: { address, key } from parse(), after probe(). The key is the caller's to keep. */
  use({ address }, welcome = null) {
    if (address !== this.s.address) this.leave();
    this.s.address = address;
    this.s.mark = newId();
    if (welcome) this.take(welcome, true);
    this.save();
    this.replaced = false;
    this.renew();
    this.emit('status', this.status());
  }

  /** Forgets the link. What you said and nobody got yet becomes notes; the rest has nowhere to go any more. */
  forget() {
    this.leave();
    this.s = { address: '', box: null, after: 0, name: '', open: '', accepts: [], awaited: {}, calls: {} };
    this.save();
    this.trouble = null;
    this.drop();
    this.emit('status', this.status());
  }

  leave() {
    for (const e of [...this.queue]) {
      this.queue.splice(this.queue.indexOf(e), 1);
      this.withdraw(e, tr('the link was changed before it went'));
    }
    Object.assign(this.s, { box: null, after: 0, awaited: {}, calls: {} });
  }

  /** Keeps the connection until the returned function is called (a call). */
  hold() {
    const h = {};
    this.holds.add(h);
    this.wanted();
    return () => {
      this.holds.delete(h);
      this.tend();
    };
  }

  /** Something will be sent soon (a recording started): the connection is made now, so that nothing waits for it then. */
  warm() {
    this.warmTill = this.clock() + this.times.warm;
    this.wanted();
  }

  /** Somebody is there (a window opened, the Mac woke): is there an answer that came after it stopped waiting? */
  look() {
    if (!Object.keys(this.s.awaited).length) return this.tend();
    this.lookTill = this.clock() + this.times.welcome;
    this.wanted();
  }

  /** The Mac woke up or the network changed: the connection from before is worth nothing. */
  renew() {
    this.fails = 0;
    this.trying = 0;
    this.drop();
    this.tend();
  }

  /** Does it work right now? Resolves once it's connected (anew, unless a call is on), rejects with why not. */
  test() {
    if (!(this.ready && this.holds.size)) this.renew();
    this.warm();
    if (this.ready) return Promise.resolve();
    return new Promise((ok, no) => {
      const look = () => {
        if (!this.ready && !this.trouble) return;
        this.off('status', look);
        if (this.ready) ok();
        else no(this.trouble);
      };
      this.trouble = null;
      this.on('status', look);
    });
  }

  // ---------------------------------------------------------------- what goes

  /**
   * One frame ({ t, … }; its id is made here unless it has one). Resolves once the service has it;
   * rejects with Refused, or NotConnected.
   *   keep: it is in the file from here on, and goes sooner or later whatever happens (the promise
   *     may take as long). kept() is called at once if it could be written.
   *   note: anything (JSON) that goes along for arrived and withdrawn, never over the wire.
   *   within: one that isn't kept is given up after this (ms), or as soon as it's clear that no try helps.
   */
  send(frame, { keep = false, note = null, kept = () => {}, within = 20_000 } = {}) {
    if (!this.configured()) return Promise.reject(new NotConnected(this.needsLink() ? tr('Your assistant needs a new link (Settings → Assistant).') : tr('No assistant is connected. Paste its link in Settings → Assistant.'), 'none'));
    const f = { ...frame, id: frame.id || newId() };
    const before = this.queue.find((e) => e.frame.id === f.id);
    if (before && before.promise) return before.promise;
    if (before) this.queue.splice(this.queue.indexOf(before), 1); // Left from before a restart: now somebody waits for it.
    const e = { frame: f, at: this.clock(), keep, note };
    e.promise = new Promise((resolve, reject) => Object.assign(e, { resolve, reject }));
    e.promise.catch(() => {}); // Whoever cares has it too.
    this.queue.push(e);
    if (keep && this.save()) kept();
    if (!keep) e.timer = setTimeout(() => this.giveUp(e, this.trouble || unreachable(this.host(), tr('no answer in time'), Object.assign(new Error('no answer in time'), { name: 'TimeoutError' }))), within);
    if (this.ready) this.push(e);
    else this.wanted();
    return e.promise;
  }

  /** What waits and matches(frame) doesn't go any more. */
  takeBack(matches) {
    const out = this.queue.filter((e) => matches(e.frame));
    if (!out.length) return;
    this.queue = this.queue.filter((e) => !out.includes(e));
    for (const e of out) this.withdraw(e, tr('taken back'));
    this.save();
    this.tend();
  }

  giveUp(e, ex) {
    const i = this.queue.indexOf(e);
    if (i < 0) return;
    this.queue.splice(i, 1);
    clearTimeout(e.timer);
    e.reject(ex);
    this.tend();
  }

  push(e) {
    e.sentAt = this.clock();
    const text = JSON.stringify(e.frame);
    if (!e.log) e.log = netLog.begin('link ' + e.frame.t, 'SEND', this.s.address + '/v1/ws').request(e.frame.id);
    e.log.retry(e.pushed || 0).sent(Buffer.byteLength(text));
    e.pushed = (e.pushed || 0) + 1;
    this.ws.send(text);
  }

  /** A call begins: from here on its answers are counted. Resolves once the service knows. */
  callStarted(call) {
    this.live.add(call);
    this.s.calls[call] = { at: this.clock(), says: [] };
    return this.send({ t: 'call', call, state: 'started', at: this.clock() }, { keep: true });
  }

  /** You hung up: should the app stop before the end went (your last words are still written down), it says when. */
  callEnding(call, at) {
    if (!this.s.calls[call]) return;
    this.s.calls[call].ended = at;
    this.save();
  }

  /**
   * The end of a call, after your last words. upTo: Map n → what you heard of an answer you didn't hear
   * to its end; null: the app was killed, nobody knows. Resolves once the service knows.
   */
  callEnded(call, at, upTo) {
    const c = this.s.calls[call] || { says: [] };
    this.live.delete(call);
    delete this.s.calls[call];
    const missed = c.says.map((n) => ({ n, upTo: upTo ? upTo.get(n) || '' : null }));
    return this.send({ t: 'call', call, state: 'ended', at, missed }, { keep: true });
  }

  /** What you said. missed: [{ n, upTo }] of its call that you didn't hear. */
  said(frame, opts) {
    this.count(frame.call, frame.missed);
    return this.send({ t: 'said', at: this.clock(), ...frame }, opts);
  }

  /** You heard these to their end, or took them. */
  heard(ns, call = '') {
    if (!ns.length) return Promise.resolve();
    this.count(call, ns.map((n) => ({ n })));
    return this.send({ t: 'heard', ns }, { keep: true });
  }

  /** These are told of: the end of the call won't name them. */
  count(call, items) {
    const c = this.s.calls[call];
    if (c && items) c.says = c.says.filter((n) => !items.some((m) => m.n === n));
  }

  /** Puts a file where a frame can name it; resolves its { file, name, type }. */
  async upload(id, { name, type, data }) {
    const url = this.s.address + '/v1/files/' + id;
    if (data.length > FILE_MAX) throw new Refused(tr("it's larger than 90 MB"));
    // As long as a slow line needs, but never forever.
    const signal = AbortSignal.timeout(30_000 + Math.round(data.length / 30));
    await netLog.request('link file', 'PUT', url, async (log) => {
      log.sent(data.length);
      const r = await this.fetch(url, { method: 'PUT', headers: { Authorization: 'Bearer ' + this.key(), 'Content-Type': type || 'application/octet-stream' }, body: data, signal });
      log.status(r.status);
      await r.arrayBuffer().catch(() => {});
      if (r.ok) return;
      const ex = Object.assign(new Error('HTTP ' + r.status), { status: r.status });
      // What it won't take, it won't take the next time either; the rest is a failed try.
      if ([400, 413, 415].includes(r.status)) throw Object.assign(new Refused('HTTP ' + r.status), { status: r.status });
      throw ex;
    }).catch((ex) => {
      throw ex instanceof Refused ? ex : explain(this.s.address, ex);
    });
    return { file: id, name, type };
  }

  /** Fetches a file the service named, as text, beside the connection; null: it isn't there (any more). */
  async download(id, max) {
    const url = this.s.address + '/v1/files/' + id;
    // As long as a slow line needs, but never forever.
    const signal = AbortSignal.timeout(30_000 + Math.round(max / 30));
    return netLog.request('link file', 'GET', url, async (log) => {
      log.sent(0);
      // No other page in its place, like the login of something in between.
      const r = await this.fetch(url, { headers: { Authorization: 'Bearer ' + this.key() }, redirect: 'error', signal });
      log.status(r.status);
      if (!r.ok) {
        await r.arrayBuffer().catch(() => {});
        if (r.status === 404) return null;
        throw Object.assign(new Error('HTTP ' + r.status), { status: r.status });
      }
      const parts = [];
      let size = 0;
      for await (const part of r.body) {
        size += part.length;
        if (size > max) throw new Refused(tr('it is larger than %1$d MB', Math.round(max / 1048576)));
        parts.push(part);
      }
      return Buffer.concat(parts).toString('utf8');
    }).catch((ex) => {
      throw ex instanceof Refused ? ex : explain(this.s.address, ex);
    });
  }

  // ---------------------------------------------------------------- when it's connected

  /** You do something that needs it: also one another app took over is made again. */
  wanted() {
    this.replaced = false;
    this.tend();
  }

  needed() {
    if (this.stopped || !this.configured() || this.replaced) return false;
    const now = this.clock();
    if (this.holds.size || this.queue.length || this.warmTill > now || this.lookTill > now) return true;
    // One that waits comes at a time nobody here knows, maybe hours from now.
    return Object.values(this.s.awaited).some((a) => a.waits || now - a.at < this.times.await);
  }

  /** Brings the connection to what is needed now, and comes back when that changes by itself. */
  tend() {
    clearTimeout(this.tender);
    this.tender = null;
    this.stale();
    if (this.stopped) return;
    if (this.needed()) {
      if (!this.ws && !this.connecting && !this.timer) this.join();
    } else {
      clearTimeout(this.timer);
      this.timer = null;
      this.fails = 0;
      this.trying = 0;
      if (this.trouble && !this.replaced) this.trouble = null;
    }
    const now = this.clock();
    const soon = [this.warmTill, this.lookTill].filter((till) => till > now).map((till) => till - now + 1);
    const wait = this.ws && !this.needed() ? this.times.linger : Math.min(30_000, this.times.await, ...soon);
    if (!this.ws && !this.needed()) return;
    this.tender = setTimeout(() => {
      if (this.ws && !this.needed()) this.drop();
      this.tend();
    }, wait);
    if (this.tender.unref) this.tender.unref();
  }

  async join() {
    this.connecting = true;
    const token = (this.token = {});
    let socket = null;
    try {
      const link = { address: this.s.address, key: this.key() };
      const c = await connect(link, { ...this.hello, box: this.s.box, after: this.s.after }, { WebSocket: this.WebSocket, times: this.times, onSocket: (ws) => (this.pending = socket = ws) });
      if (c.welcome.key && c.welcome.key !== link.key)
        await this.newKey(c.welcome.key).catch((ex) => {
          c.ws.terminate(); // The one it has still works.
          throw new NotConnected(ex.message, 'gone', ex);
        });
      if (this.token !== token) return c.ws.terminate();
      this.joined(c);
    } catch (ex) {
      if (this.token !== token) return; // Given up meanwhile (drop).
      this.connecting = false;
      this.gone(ex);
    } finally {
      if (this.pending === socket) this.pending = null;
    }
  }

  joined({ ws, welcome, early, keep }) {
    this.connecting = false;
    this.ws = ws;
    this.since = this.lastHeard = this.lastPing = this.lastBeat = this.clock();
    const alive = () => (this.lastHeard = this.clock());
    ws.on('ping', alive);
    ws.on('pong', alive);
    ws.off('message', keep);
    ws.on('message', (raw) => {
      alive();
      if (this.ws === ws) this.came(raw);
    });
    ws.on('close', (code) => {
      if (this.ws !== ws) return;
      this.ws = null;
      const replaced = code === 4409;
      this.gone(replaced ? new NotConnected(tr('Another device or app uses this link now.'), 'replaced') : code === 4400 ? explain(this.s.address, new Refused(tr('it closed the connection'))) : unreachable(this.host(), tr('the connection was cut')));
    });
    this.take(welcome);
    this.save();
    this.ready = true;
    this.trying = 0;
    this.trouble = null;
    if (this.lookTill) this.lookTill = this.clock() + this.times.look;
    this.emit('status', this.status());
    this.stale();
    for (const e of this.queue) this.push(e);
    for (const raw of early) this.came(raw);
    clearInterval(this.beats);
    this.beats = setInterval(() => this.beat(ws), this.times.beat);
    if (this.beats.unref) this.beats.unref();
    this.tend();
  }

  /** What the service says of itself. Its mailbox isn't the one known: from now on, nothing old. */
  take(m, first = false) {
    const s = this.s;
    s.name = String(m.name || '');
    s.open = /^https?:\/\//.test(m.open || '') ? m.open : '';
    s.accepts = Array.isArray(m.accepts) ? m.accepts.map(String) : [];
    const n = Number(m.n) || 0;
    if (first || (m.box === s.box && s.after <= n)) return;
    if (s.box !== null) {
      this.log('link: a new mailbox: what was still to come from the last one is gone');
      // Its numbers mean nothing in this one.
      for (const c of Object.values(s.calls)) c.says = [];
      const lost = Object.keys(s.awaited);
      s.awaited = {};
      setImmediate(() => lost.forEach((to) => this.emit('failed', { t: 'failed', to, why: tr('the service lost its memory of it'), again: true })));
    }
    s.box = m.box;
    s.after = n;
  }

  /** The connection is over, or a try failed. */
  gone(ex) {
    const stood = this.ready && this.clock() - this.since >= this.times.stood;
    this.ready = false;
    clearInterval(this.beats);
    this.trouble = ex;
    if (ex.kind === 'replaced') this.replaced = true;
    if (!this.trying) this.trying = this.clock();
    this.log('link: ' + ex.message);
    // Who waits for a try that can't help is told at once; what is kept waits on.
    if (ex.kind !== 'gone') for (const e of this.queue.filter((x) => !x.keep)) this.giveUp(e, ex);
    const n = stood ? 0 : ++this.fails;
    if (stood) this.fails = 0;
    this.emit('status', this.status());
    if (!this.needed()) return this.tend();
    const { again, closely, seldom } = this.times;
    let wait = n === 0 ? 0 : again[Math.min(n, again.length) - 1];
    if (!this.holds.size && this.clock() - this.trying > closely) wait = seldom;
    clearTimeout(this.timer);
    this.timer = setTimeout(() => {
      this.timer = null;
      this.tend();
    }, wait);
  }

  /** Lets go of the connection without a word. */
  drop() {
    clearTimeout(this.timer);
    this.timer = null;
    clearInterval(this.beats);
    this.token = null;
    this.connecting = false;
    if (this.pending) this.pending.terminate();
    this.pending = null;
    const ws = this.ws;
    this.ws = null;
    if (ws) {
      ws.close(1000);
      setTimeout(() => ws.terminate(), 1000).unref();
    }
    if (!this.ready) return;
    this.ready = false;
    this.emit('status', this.status());
  }

  /** Once a second: is it still there? A dead line looks open for minutes; asleep, no time passed for it. */
  beat(ws) {
    if (this.ws !== ws) return;
    const { times } = this;
    const now = this.clock();
    const slept = now - this.lastBeat > times.beat + times.silent / 3;
    this.lastBeat = now;
    const waiting = this.queue.some((e) => e.sentAt && now - e.sentAt > times.deaf && this.lastHeard < e.sentAt);
    const from = ws._socket && ws._socket.localAddress;
    // The address it was made from is gone: another network, or none.
    const moved = from && net.isIP(from) && !this.addresses().some((a) => a === from || '::ffff:' + a === from);
    if (slept || waiting || moved || now - this.lastHeard > times.silent) {
      this.log('link: ' + (slept ? 'the Mac slept' : moved ? 'the network changed' : 'no sign of life') + ': connecting again');
      this.fails = 0;
      ws.terminate(); // Its close follows, and the next try at once.
      this.since = now - times.stood;
      return;
    }
    if (now - this.lastPing < times.ping && !(waiting || this.queue.some((e) => e.sentAt && e.sentAt > this.lastPing && now - e.sentAt > times.deaf / 2))) return;
    this.lastPing = now;
    ws.ping();
  }

  // ---------------------------------------------------------------- what comes

  came(raw) {
    let m;
    try {
      m = JSON.parse(raw);
    } catch {
      return this.log('link: something unreadable came');
    }
    if (m.t === 'got' || m.t === 'refused') return this.answered(m);
    if (m.t === 'state') {
      const a = this.s.awaited[m.to];
      if (a && (a.waits || m.what === 'waiting')) {
        delete a.waits;
        if (m.what === 'waiting') a.waits = String(m.why || tr('it goes on by itself'));
        else a.at = this.clock(); // It goes on: from now on an answer can come.
        this.save();
        this.tend();
      }
      return void this.emit('progress', m);
    }
    if (!(m.n > 0)) return this.log('link: unknown: ' + clip(m.t));
    const { s } = this;
    if (m.n <= s.after) return; // Had it.
    if (['say', 'insert', 'done', 'failed', 'page'].includes(m.t)) this.item(m);
    else this.log('link: unknown item: ' + clip(m.t));
    s.after = m.n;
    this.save();
    if (!this.past)
      this.past = setImmediate(() => {
        this.past = null;
        if (this.ready) this.ws.send(JSON.stringify({ t: 'past', n: s.after }));
      });
  }

  item(m) {
    const { s } = this;
    netLog.event('link ' + m.t, '', m.t === 'say' && !this.live.has(m.call) ? 'its call is over' : 'came', m.to || '', m.text ? String(m.text).length + ' characters' : '');
    if (m.t === 'say') {
      if (!this.live.has(m.call)) return; // Nobody hears it: the service knows.
      if (s.calls[m.call]) s.calls[m.call].says.push(m.n);
    }
    if ((m.t === 'done' || m.t === 'failed') && m.to) {
      delete s.awaited[m.to];
      const e = this.queue.find((x) => x.frame.id === m.to);
      if (e) e.over = true; // Its got was lost in a cut: it still comes, but no answer does.
      this.tend();
    }
    try {
      this.emit(m.t, m);
    } catch (ex) {
      this.log('link: ' + m.t + ': ' + ((ex && ex.stack) || ex));
    }
  }

  answered(m) {
    if (m.t === 'refused' && !m.id) return this.log('link: refused: ' + clip(m.why, 200));
    const i = this.queue.findIndex((e) => e.frame.id === m.id);
    if (i < 0) return;
    const [e] = this.queue.splice(i, 1);
    clearTimeout(e.timer);
    if (e.log) {
      if (m.t === 'got') e.log.status(200);
      else e.log.fail(new Refused(m.why)).body(m.why);
      e.log.end();
    }
    if (m.t === 'got') {
      if (e.frame.t === 'said' && !e.over) this.s.awaited[m.id] = { at: this.clock(), ...(e.frame.call && { call: e.frame.call }) };
      if (e.note) this.tell('arrived', e);
      if (e.resolve) e.resolve(e.frame.id);
    } else {
      const { call, missed } = e.frame;
      if (e.frame.t === 'said' && missed && this.s.calls[call]) this.s.calls[call].says.push(...missed.map((x) => x.n)); // Not told of after all.
      const ex = new Refused(m.why, m.again);
      // Nobody is in that call any more to say it again: it becomes a note.
      if (!e.reject || (e.keep && e.frame.t === 'said' && !this.live.has(call))) this.withdraw(e, ex.message);
      else e.reject(ex);
    }
    this.save();
    this.tend();
  }

  tell(event, ...args) {
    try {
      this.emit(event, ...args);
    } catch (ex) {
      this.log('link: ' + event + ': ' + ((ex && ex.stack) || ex));
    }
  }

  /** What you said a while ago, with no call on, doesn't go by surprise: it waits for you. */
  stale() {
    const now = this.clock();
    const old = this.queue.filter((e) => e.keep && e.frame.t === 'said' && !this.live.has(e.frame.call) && Math.abs(now - e.frame.at) > this.times.fresh);
    if (!old.length) return;
    for (const e of old) {
      this.queue.splice(this.queue.indexOf(e), 1);
      this.withdraw(e, this.trouble ? this.trouble.message : tr("%1$s couldn't be reached", this.host()));
    }
    this.save();
  }

  /** It doesn't go: whoever keeps notes makes one of it, then nobody waits for it here. */
  withdraw(e, reason) {
    clearTimeout(e.timer);
    if (e.frame.t === 'said' && e.keep) this.tell('withdrawn', e, reason);
    else if (e.keep) this.log('link: not sent any more: ' + e.frame.t + ' (' + reason + ')');
    if (e.reject) e.reject(Object.assign(new NotConnected(reason), { withdrawn: e.keep }));
    else if (e.frame.t !== 'said') this.tell('dropped', e, reason);
  }

  /** In one write: false when it couldn't be (a full disk); then it's in memory only. */
  save() {
    const now = this.clock();
    for (const [id, a] of Object.entries(this.s.awaited)) if (now - a.at > this.times.forget) delete this.s.awaited[id];
    const queue = this.queue.filter((e) => e.keep).map(({ frame, at, note }) => ({ frame, at, note }));
    try {
      this.state.set(KEY, { ...this.s, queue });
      return true;
    } catch (ex) {
      this.log("link: couldn't be saved: " + ((ex && ex.message) || ex));
      return false;
    }
  }
}

module.exports = { Link, Refused, NotConnected, parse, probe, hostOf, newId, TIMES, FILE_MAX };
