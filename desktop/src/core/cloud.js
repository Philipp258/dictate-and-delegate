'use strict';
// Cloud mode: the app works through a server with an account instead of your own keys. The server
// passes requests on to the providers and counts them in credits. This is the account (sign up, sign
// in, what is left) and where requests go.
//
// With your own keys (mode "keys") nothing here is ever contacted.

const netLog = require('./net-log');
const { tr } = require('./util');

/** Settings: "keys" or "cloud", the server's host, and who is signed in. */
const MODE = 'accessMode',
  HOST = 'cloudHost',
  NAME = 'cloudName';
/** The account's token, in the vault. */
const TOKEN = 'cloudToken';

/** What the server's codes mean, in words that say what to do; the ones Android's Cloud.java uses. said: what the server said itself. */
function words(code, said = '') {
  switch (code) {
    case 'invite_invalid':
      return tr("This invite code isn't known. Check that you copied all of it.");
    case 'invite_used':
      return tr('This invite code was used already. Sign in with your name and password, or ask for a new code.');
    case 'name_taken':
      return tr('This name is taken. Choose another one.');
    case 'login_wrong':
      return tr("That didn't fit. Check the name and the password, or ask for a new link.");
    case 'too_many_tries':
      return tr('Too many tries. Wait a few minutes, then try again.');
    case 'signed_out':
      return tr('This computer is signed out of the cloud. Sign in again in Settings → Models and keys.');
    case 'blocked':
      return tr('This account is blocked. Ask whoever invited you.');
    case 'no_credit':
      return tr("You don't have enough credits left for this. Ask whoever invited you for more, or use your own keys (Settings → Models and keys).");
    case 'cloud_limit':
      return tr("The cloud's limit for today is reached. Try again tomorrow; with your own keys it works now (Settings → Models and keys).");
    case 'too_many_live':
      return tr('Your account is already listening somewhere else. End that conversation, then try again.');
    case 'not_allowed':
      return tr("The cloud doesn't offer this (%1$s).", said || 'HTTP 403');
    case 'too_large':
      return tr('This is too large for the cloud.');
    case 'busy':
      return tr('The cloud is busy. Try again in a moment.');
    case 'provider_down':
      return tr("The service behind the cloud doesn't answer right now.");
    case 'provider_refused':
      return tr('The service behind the cloud had a problem.');
    case 'idle':
      return tr('Nobody spoke for a while.');
    default:
      return tr('The cloud had a problem (%1$s).', said || code);
  }
}

/** In a request: these don't go away by trying again. */
const fatal = (code) => !['', 'busy', 'provider_down', 'provider_refused', 'idle', 'cloud_error'].includes(code);

/** The server refused, or didn't answer as it should; its message says what to do. */
class CloudError extends Error {
  constructor(code, said, status = 0) {
    super(words(code || '', said || (code ? '' : 'HTTP ' + status)));
    this.code = code;
    this.status = status;
    this.fatal = fatal(code || '');
    /** What it said itself, for the log. */
    this.said = said || '';
  }
}

/** The code in an error answer of the cloud itself; "" for anything else (a service's own codes are numbers). */
function codeOf(body) {
  try {
    const e = (typeof body === 'string' ? JSON.parse(body) : body).error;
    return e && typeof e.code === 'string' ? e.code : '';
  } catch {
    return '';
  }
}

/** "https://cloud.example/join#x" → "cloud.example"; throws when it isn't a host. */
function hostOf(text) {
  const m = /^(?:https?:\/\/)?([a-z0-9](?:[a-z0-9.-]*[a-z0-9])?(?::\d+)?)(?:[/?#].*)?$/i.exec(String(text || '').trim());
  if (!m) throw new Error(tr("This isn't an address of a cloud."));
  return m[1].toLowerCase();
}

const local = (host) => /^(127\.0\.0\.1|localhost)(:|$)/.test(host);

class Cloud {
  /** host: the build's own server, '' when it has none. */
  constructor({ prefs, vault, host = '', device = 'Computer', fetch: f, log = () => {} }) {
    Object.assign(this, { prefs, vault, device, log });
    this.builtIn = host;
    this.fetch = f || ((...a) => globalThis.fetch(...a));
    /** The last account answer, and what the live connection said since: { left, granted }. */
    this.credits = null;
    this.listeners = new Set();
  }

  mode() {
    return this.prefs.get(MODE, '') === 'cloud' ? 'cloud' : 'keys';
  }

  /** Requests go through the cloud. */
  on() {
    return this.mode() === 'cloud';
  }

  token() {
    try {
      return this.vault.get(TOKEN) || '';
    } catch {
      return '';
    }
  }

  signedIn() {
    return !!this.token() && !!this.host();
  }

  host() {
    return this.prefs.get(HOST, '') || this.builtIn;
  }

  /** Plain http only for a test server on this computer. */
  url(path, scheme = 'http', host = this.host()) {
    if (!host) throw new Error(tr('No cloud is set. Open the invitation link you were sent.'));
    return scheme + (local(host) ? '' : 's') + '://' + host + path;
  }

  /** What openrouter.js asks for each request: null with your own keys. */
  access() {
    if (!this.on()) return null;
    return { base: this.url('/v1/openrouter'), key: this.token() };
  }

  /** A live connection's address. service: "soniox" or "openrouter" (with its query). */
  live(service, kind, query = '') {
    if (!this.token()) throw new CloudError('signed_out');
    return { url: this.url('/v1/live/' + service + query, 'ws'), headers: this.headers(kind) };
  }

  headers(kind) {
    return { Authorization: 'Bearer ' + this.token(), 'X-DD-Kind': kind };
  }

  async call(method, path, body = null, { signed = true, host } = {}) {
    const url = this.url(path, 'http', host || undefined);
    const headers = {};
    if (body) headers['Content-Type'] = 'application/json';
    if (signed) {
      if (!this.token()) throw new CloudError('signed_out');
      headers.Authorization = 'Bearer ' + this.token();
    }
    let res, text;
    try {
      res = await netLog.request('cloud ' + path.replace(/\?.*/, ''), method, url, async (net) => {
        const r = await this.fetch(url, { method, headers, body: body ? JSON.stringify(body) : undefined, redirect: 'error', signal: AbortSignal.timeout(20_000) });
        net.status(r.status);
        text = await r.text();
        return r;
      });
    } catch (ex) {
      throw new Error(tr("The cloud can't be reached. Check your internet connection, then try again."), { cause: ex });
    }
    let json = null;
    try {
      json = JSON.parse(text);
    } catch {
      /* Not its answer. */
    }
    if (res.status >= 200 && res.status < 300) return json || {};
    const e = (json && json.error) || {};
    const ex = new CloudError(codeOf(json), typeof e.message === 'string' ? e.message : '', res.status);
    this.log(`cloud: ${method} ${path} HTTP ${res.status} ${ex.code} ${ex.said}`);
    throw ex;
  }

  /** Signed in: the token first, then the mode, so no request goes out half configured. */
  async signedInWith(answer, host) {
    if (!answer || typeof answer.token !== 'string' || !answer.token) throw new Error(tr("The cloud's answer wasn't understood. Try again."));
    if (host && host !== this.host()) {
      // No token is ever there together with another server's address, not even for a moment or after a crash.
      this.vault.remove(TOKEN);
      if (this.vault.flush) await this.vault.flush();
      this.prefs.set(HOST, host);
    }
    this.vault.set(TOKEN, answer.token);
    if (this.vault.flush) await this.vault.flush();
    this.prefs.set(NAME, answer.name || (answer.account && answer.account.name) || '');
    this.prefs.set(MODE, 'cloud');
    this.tell();
    return true;
  }

  /** A sign-in, at another server when one is named: only this request goes there, and only success changes the server. */
  async enter(path, body, host) {
    const to = host ? hostOf(host) : '';
    const answer = await this.call('POST', path, { ...body, device: this.device }, { signed: false, host: to });
    return this.signedInWith({ name: body.name || '', ...answer }, to);
  }

  signup({ invite, name, password, host = '' }) {
    return this.enter('/v1/signup', { invite: String(invite || '').trim(), name: String(name || '').trim(), password }, host);
  }

  login({ name, password, host = '' }) {
    return this.enter('/v1/login', { name: String(name || '').trim(), password }, host);
  }

  /** The code another device of the account shows. */
  link({ code, host = '' }) {
    return this.enter('/v1/link', { code: String(code || '').trim() }, host);
  }

  linkCode() {
    return this.call('POST', '/v1/account/link', {});
  }

  /** { name, credits: { left, granted }, live, usage: { today, month }, hoursLeft }. */
  async account() {
    const a = await this.call('GET', '/v1/account');
    if (a.credits) this.credits = { ...a.credits };
    if (a.name) this.prefs.set(NAME, a.name);
    return a;
  }

  usage(days = 30) {
    return this.call('GET', '/v1/account/usage?days=' + days);
  }

  devices() {
    return this.call('GET', '/v1/account/devices');
  }

  removeDevice(id) {
    return this.call('DELETE', '/v1/account/devices/' + encodeURIComponent(id));
  }

  /** Signs this computer out: the server's token ends too, and when it can't be reached that is said. */
  async logout() {
    let problem = '';
    try {
      await this.call('POST', '/v1/account/logout', {});
    } catch (ex) {
      if (ex.code !== 'signed_out') problem = ex.message;
    }
    this.vault.remove(TOKEN);
    this.credits = null;
    this.tell();
    return problem;
  }

  async deleteAccount(password) {
    await this.call('DELETE', '/v1/account', { password });
    this.vault.remove(TOKEN);
    this.credits = null;
    this.tell();
  }

  useKeys() {
    this.prefs.set(MODE, 'keys');
    this.tell();
  }

  useCloud() {
    if (!this.signedIn()) throw new CloudError('signed_out');
    this.prefs.set(MODE, 'cloud');
    this.tell();
  }

  /** What a live connection says about the credits meanwhile. */
  heard(left, low) {
    if (left && typeof left === 'object') ({ left, low } = left);
    if (typeof left !== 'number') return;
    this.credits = { ...(this.credits || {}), left, low: !!low };
    this.tell();
  }

  onChange(fn) {
    this.listeners.add(fn);
  }

  tell() {
    for (const fn of this.listeners) fn();
  }
}

/** dictate-delegate://cloud?host=…&invite=… or &code=… (the beta: dictate-delegate-beta://), also https://…/join#CODE; null: something else. */
function parseLink(text) {
  let u;
  try {
    u = new URL(String(text).trim());
  } catch {
    return null;
  }
  if (/^https?:$/.test(u.protocol)) {
    const what = { '/join': 'invite', '/signin': 'code' }[u.pathname];
    // Plain http only for a test server on this computer.
    if (!what || u.hash.length < 2 || u.username || (u.protocol === 'http:' && !local(u.host))) return null;
    return { host: u.host, [what]: decodeURIComponent(u.hash.slice(1)) };
  }
  if (!/^dictate-delegate/.test(u.protocol) || (u.host || u.pathname.replace(/\//g, '')) !== 'cloud') return null;
  const get = (k) => u.searchParams.get(k) || '';
  if (!get('host') || !get('invite') === !get('code')) return null;
  // Exactly a host: what comes after a slash or an @ would be another server than the one it seems to be.
  if (!/^[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:\d{1,5})?$/i.test(get('host'))) throw new Error(tr("This isn't an address of a cloud."));
  return { host: get('host').toLowerCase(), invite: get('invite'), code: get('code') };
}

module.exports = { Cloud, CloudError, words, fatal, codeOf, hostOf, parseLink, MODE, HOST, NAME, TOKEN };
