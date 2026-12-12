'use strict';
// The vault on the Mac: API keys, bb tokens and the ntfy topic, in secrets.json in the app's data
// folder, readable only by your macOS user (file mode 600). Not in the Keychain: Philipp, 12
// December 2026, after macOS's Keychain dialog had frozen a new version's start: "ok remove it for
// now". The app has no Apple Team ID, so macOS asked again after every update (and at every start
// after "Allow" rather than "Always Allow"). What this gives up: any program running as you can
// read these keys, as it can your notes in the same folder; FileVault still protects a stolen Mac.
//
// Versions up to 0.5.8 kept them encrypted with Electron's safeStorage (vault.json, its key in the
// Keychain item "Dictate & Delegate Safe Storage"). The first start without the Keychain moves
// them over once: the last time macOS asks (keychain-notice.js says so on screen). Then vault.json
// goes (kept as vault-keychain-unmoved.json if some couldn't be moved), and the Keychain isn't
// touched again.
//
// The core reads secrets synchronously (as Android's Vault does), so load() reads everything once
// at start; set() updates memory at once and writes the file right after.

const fs = require('fs');
const path = require('path');

const PLAIN = 'secrets.json';
const OLD = 'vault.json';
const UNMOVED = 'vault-keychain-unmoved.json';

class FileVault {
  /** dir: the app's data folder. keychain(): electron's safeStorage, only for the one-time move. */
  constructor(dir, { log = () => {}, keychain = () => require('electron').safeStorage } = {}) {
    this.dir = dir;
    this.file = path.join(dir, PLAIN);
    this.log = log;
    this.keychain = keychain;
    this.values = new Map();
    this.writes = Promise.resolve();
    this.unmoved = []; // Keys from the Keychain era that couldn't be moved (shown at start).
    this.moved = 0;
  }

  async load() {
    let plain = null;
    try {
      plain = JSON.parse(fs.readFileSync(this.file, 'utf8'));
    } catch (e) {
      if (e.code !== 'ENOENT') {
        // Shown at start, and kept aside (never overwritten by the next save).
        this.broken = e.message;
        const aside = path.join(this.dir, `secrets-unreadable-${Date.now()}.json`);
        try {
          fs.renameSync(this.file, aside);
        } catch {}
        this.log(`vault: ${PLAIN} couldn't be read (${e.message}); kept as ${path.basename(aside)}; starting without saved keys`);
      }
    }
    if (plain && typeof plain === 'object') {
      for (const [k, v] of Object.entries(plain)) if (typeof v === 'string') this.values.set(k, v);
      return;
    }
    this.moveFromKeychain();
  }

  /** The one-time move from the Keychain-encrypted vault.json. */
  moveFromKeychain() {
    const old = path.join(this.dir, OLD);
    let sealed;
    try {
      sealed = JSON.parse(fs.readFileSync(old, 'utf8'));
    } catch {
      return; // None (a new install), or unreadable: nothing to move.
    }
    const names = Object.keys(sealed || {});
    const since = Date.now();
    let keychain = null;
    let available = false;
    if (names.length) {
      try {
        keychain = this.keychain();
        available = keychain.isEncryptionAvailable(); // macOS asks here (synchronous, so it can).
      } catch {}
    }
    for (const name of names) {
      if (!available) {
        this.unmoved.push(name);
        continue;
      }
      try {
        this.values.set(name, keychain.decryptString(Buffer.from(sealed[name], 'base64')));
        this.moved++;
      } catch (e) {
        this.unmoved.push(name);
        this.log(`vault: ${name} couldn't be read from the Keychain (${e.message})`);
      }
    }
    this.askedMs = Date.now() - since;
    try {
      this.save();
      // Moved (or given up): vault.json goes, so macOS isn't asked again. What couldn't be moved
      // is kept aside, never read automatically.
      if (this.unmoved.length) fs.renameSync(old, path.join(this.dir, UNMOVED));
      else fs.rmSync(old, { force: true });
    } catch (e) {
      // vault.json stays, so the next start tries again; shown at start (moveFailed).
      this.log(`vault: the moved keys couldn't be saved (${e.message})`);
      this.moveFailed = e.message;
    }
    if (names.length)
      this.log(`vault: moved ${this.moved} of ${names.length} saved key(s) out of the Keychain into ${PLAIN} (macOS took ${Math.round(this.askedMs / 1000)} s)${this.unmoved.length ? `; not moved: ${this.unmoved.join(', ')}` : ''}`);
  }

  get(name) {
    return this.values.has(name) ? this.values.get(name) : null;
  }

  set(name, value) {
    if (value === null || value === undefined || value === '') return this.remove(name);
    this.values.set(name, String(value));
    this.queue(`${name} not saved`);
  }

  remove(name) {
    this.values.delete(name);
    this.queue(`${name} not removed`);
  }

  names() {
    return [...this.values.keys()];
  }

  clear() {
    this.values.clear();
    this.queue('not cleared');
  }

  queue(what) {
    this.writes = this.writes
      .then(() => {
        this.save();
        this.failure = null; // On disk now, whatever failed before.
      })
      .catch((e) => {
        this.log(`vault: ${what} (${e.message})`);
        this.failure = e;
      });
  }

  /** Resolves once everything set so far is on disk; rejects (once) when a write failed. */
  async flush() {
    await this.writes;
    const failure = this.failure;
    this.failure = null;
    if (failure) throw new Error('The key could not be saved: ' + failure.message);
  }

  save() {
    fs.mkdirSync(this.dir, { recursive: true });
    const tmp = this.file + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(Object.fromEntries(this.values)), { mode: 0o600 });
    fs.chmodSync(tmp, 0o600);
    fs.renameSync(tmp, this.file);
  }
}

module.exports = { FileVault, PLAIN, OLD, UNMOVED };
