'use strict';
// The videos of the screen, from the first second until you deleted them or an assistant answered to
// them: <dir>/<id>.webm with <id>.json beside it. The video is written as it comes, so what was recorded
// is there also when the app is closed in the middle of it. Nothing in here sends anything.
//
// One: { id, chat, part (which recording of the chat), from, to (where it lies in that recording's sound, ms;
// to -1: it goes on), at (when it began), ms (how long), name, why (why it ended, when you didn't end it), going }

const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { clock } = require('./chat-row');
const { tr } = require('./util');

const TYPE = 'video/webm';
/** What an assistant's service takes: at the limit it stops by itself, and says so. */
const MOST_MS = 10 * 60_000, MOST_BYTES = 85_000_000;
/** Room for the piece that is still on its way then. */
const LAST_BYTES = 1_500_000;
const WEEK = 7 * 86_400_000;
/** On an item in the chat (held): its video was deleted, and nothing but your click gives these words to anybody. */
const KEPT = '-';

/** The stretch of sound from..to, cut where a screen recording begins or ends: [{ from, to, held }]. screens: [{ id, from, to }]. */
function stretches(from, to, screens) {
  const at = new Set([from, to]);
  for (const s of screens) for (const x of [s.from, s.to]) if (x > from && x < to) at.add(x);
  const all = [...at].sort((a, b) => a - b), out = [];
  for (let n = 0; n + 1 < all.length; n++) {
    const s = screens.find((x) => x.from <= all[n] && x.to >= all[n + 1]), held = s ? s.id : '', last = out[out.length - 1];
    if (last && last.held === held) last.to = all[n + 1];
    else out.push({ from: all[n], to: all[n + 1], held });
  }
  return out.length ? out : [{ from, to, held: '' }];
}

/** What was said while it recorded, each with its time in the video: [{ at, text }]. of: the items that go along. */
function wordsOf(rec, of) {
  const out = [], within = (ms) => Math.round(Math.min(Math.max(0, ms), rec.ms));
  for (const i of of) {
    if (i.held !== rec.id || i.screen || !i.text.trim()) continue;
    const lines = i.lines || [];
    // Changed by hand, or written down afterwards: then its beginning is what is known.
    if (lines.length && lines.map((l) => l.text).join(' ') === i.text) for (const l of lines) out.push({ at: within(l.at), text: l.text });
    else out.push({ at: within(lines.length ? lines[0].at : i.from >= 0 ? i.from - rec.from : 0), text: i.text.trim() });
  }
  return out;
}

const title = (rec) => tr('Screen recording · %1$s', clock(rec.ms));

class ScreenRecordings {
  constructor({ dir, now = () => Date.now(), log = () => {} }) {
    Object.assign(this, { dir, now, log, all: new Map() });
    let files = [];
    try {
      files = fs.readdirSync(dir);
    } catch {
      /* None was ever made. */
    }
    for (const f of files) if (f.endsWith('.json')) this.read(f);
    // A video whose description is gone or damaged belongs to no chat any more; it is left where it is, and said in the log.
    for (const f of files) if (f.endsWith('.webm') && !this.all.has(f.slice(0, -5))) log(`screen recording: ${f} has no readable description; it is left in its folder`);
  }

  read(f) {
    try {
      const r = JSON.parse(fs.readFileSync(path.join(this.dir, f), 'utf8'));
      if (!r || typeof r.chat !== 'string' || r.id + '.json' !== f) throw new Error('not one');
      this.all.set(r.id, r);
    } catch (ex) {
      this.log(`screen recording: ${f} can't be read: ${ex.message}`);
    }
  }

  file(id) {
    return path.join(this.dir, id + '.webm');
  }

  get(id) {
    return this.all.get(id) || null;
  }

  /** A chat has one at a time. */
  of(chat) {
    for (const r of this.all.values()) if (r.chat === chat) return r;
    return null;
  }

  /** Where the ones of this recording lie in its sound. */
  ranges(chat, part) {
    return [...this.all.values()].filter((r) => r.chat === chat && r.part === part).map((r) => ({ id: r.id, from: r.from, to: r.to < 0 ? Infinity : r.to }));
  }

  bytes(id) {
    try {
      return fs.statSync(this.file(id)).size;
    } catch {
      return 0;
    }
  }

  save(r) {
    const f = path.join(this.dir, r.id + '.json');
    fs.writeFileSync(f + '.new', JSON.stringify(r), { mode: 0o600 });
    fs.renameSync(f + '.new', f);
  }

  /** It begins. Throws when it can't be kept. */
  begin({ chat, part, from, at = this.now() }) {
    const d = new Date(at), two = (n) => String(n).padStart(2, '0');
    const r = { id: crypto.randomUUID(), chat, part, from, to: -1, at, ms: 0, name: `Screen recording ${two(d.getHours())}-${two(d.getMinutes())}-${two(d.getSeconds())}.webm`, why: '', going: true };
    fs.mkdirSync(this.dir, { recursive: true });
    fs.writeFileSync(this.file(r.id), '', { mode: 0o600 });
    this.save(r);
    this.all.set(r.id, r);
    return r;
  }

  /** The next piece of the video. Returns why it has to end now, "" when it can go on. Throws when it can't be written. */
  add(id, bytes) {
    const r = this.get(id);
    if (!r || r.full) return '';
    // A piece that would make it too large to be taken is left out, and all after it; the ones before it stay a whole video.
    const size = this.bytes(id) + bytes.length;
    if (size > MOST_BYTES) r.full = true;
    if (r.full) return tr('%1$d MB are the most.', Math.round(MOST_BYTES / 1e6));
    fs.appendFileSync(this.file(id), bytes);
    if (!r.going) return '';
    r.ms = Math.max(r.ms, this.now() - r.at);
    if (size > MOST_BYTES - LAST_BYTES) return tr('%1$d MB are the most.', Math.round(MOST_BYTES / 1e6));
    return r.ms >= MOST_MS ? tr('%1$d minutes are the most.', MOST_MS / 60_000) : '';
  }

  /** It is over, and waits for Delete or Send. null: nothing was recorded, so there is none. */
  end(id, { to, ms, why = '' }) {
    const r = this.get(id);
    if (!r) return null;
    Object.assign(r, { to, ms: Math.min(ms, MOST_MS), why, going: false });
    if (!this.bytes(id)) {
      this.remove(id);
      return null;
    }
    this.save(r);
    return r;
  }

  remove(id) {
    this.all.delete(id);
    for (const f of [this.file(id), path.join(this.dir, id + '.json')]) fs.rmSync(f, { force: true });
  }

  deleteChat(chat) {
    for (const r of [...this.all.values()]) if (r.chat === chat) this.remove(r.id);
  }

  /** At the app's start: those it was closed in. Returns { kept, empty }: the ones there is something of, and those there is nothing of. */
  recover() {
    const kept = [], empty = [];
    for (const r of [...this.all.values()]) {
      if (!r.going) continue;
      let until = r.at;
      try {
        until = fs.statSync(this.file(r.id)).mtimeMs; // When its last piece was written.
      } catch {
        /* Its video is gone. */
      }
      const ms = Math.max(0, Math.round(until - r.at));
      (this.end(r.id, { to: r.from + ms, ms, why: tr('The app was closed.') }) ? kept : empty).push(r);
    }
    return { kept, empty };
  }
}

module.exports = { ScreenRecordings, stretches, wordsOf, title, TYPE, MOST_MS, MOST_BYTES, WEEK, KEPT };
