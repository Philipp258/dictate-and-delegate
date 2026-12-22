'use strict';

// What you said in a call and the chief hasn't got yet: its sound in files as it's recorded (one
// per part of your turn, and one for the stretch going on), its words once it's written down. In
// memory only the last RECENT_BYTES of it, so a call that hears a TV for hours doesn't fill the
// app's memory; the rest is read back when it's written down. A file goes once its words went.
//
// What is left when the app was killed, or couldn't be written down at the call's end, becomes a
// note to retry (gather; CallNotes): nothing you said is lost, and nothing piles up unseen.
//
// A full disk is told (trouble): the sound is then kept in memory and written once there's room.
// Files are written one after the other, off the main process's thread. Mirrors Android's CallSounds.

const fs = require('fs');
const path = require('path');
const { tr } = require('./util');
const HandsFree = require('./handsfree');

/** The newest sound stays in memory too, up to this much (2 minutes). */
const RECENT_BYTES = 120 * HandsFree.BYTES_PER_SECOND;
/** While files can't be written: tried again this often. */
const RETRY_MS = 10_000;
/** The call's end waits this long for files; a disk that hangs doesn't hold it up for ever. */
const SETTLE_MS = 60_000;
const STATE = 'state.json';
const NOTE = 'note.pcm';

/** One part of your turn. Compared by identity. */
class Sound {
  constructor(number, pcm, follows) {
    this.number = number;
    this.pcm = pcm;
    this.length = pcm.length;
    /** It goes on where the part before it stopped (a long stretch was cut): no pause between them. */
    this.follows = follows;
    this.stored = false;
  }
}

class CallSounds {
  /** dir null: in memory only. */
  constructor(dir = null) {
    this.dir = dir;
    /** Told once why files can't be written, and null once they can again. */
    this.trouble = () => {};
    this.kept = [];
    /** Kept that can't be read back (setAside): they stay for the note, whatever happens to your turn. */
    this.aside = new Set();
    this.words = '';
    this.next = 0;
    /** The file of the stretch going on, null without one: its number, how much of it is in its file and what isn't yet. */
    this._going = null;
    /** The numbers of what went; their files are deleted once the state says so. */
    this.stale = [];
    /** The same for stretches going on that went with your turn, until keep() says what stands for them. */
    this.taken = [];
    /** The state file isn't what it should be yet. */
    this.stateDue = false;
    this._failing = false;
    this.triedAt = 0;
    /** When recover() failed last (0: it didn't). */
    this.recoveredAt = 0;
    this.closed = false;
    /** What there is to do with files, one after the other. */
    this.disk = Promise.resolve();
    this._lost = 0;
    this._wordsLost = false;
    this._hung = false;
  }

  onTrouble(told) {
    this.trouble = told;
  }

  /** A part of your turn; ends: it's the stretch going on (or the piece of it so far), so its file takes that one's place. */
  add(pcm, follows, ends) {
    const gone = ends && this._going ? this._going.number : -1;
    const s = new Sound(gone >= 0 ? gone : this.next++, pcm, follows);
    if (gone >= 0) this._going = null;
    this.kept.push(s);
    this.later(() => this.store(s));
    return s;
  }

  /** The stretch going on has this much more: appended to its file, so a kill loses a second at most. */
  going(more) {
    if (this.dir == null || this.closed || more.length === 0) return;
    if (!this._going) this._going = { number: this.next++, written: 0, missing: [] };
    const g = this._going;
    this.later(() => {
      g.missing.push(more);
      return this.grow(g);
    });
  }

  /** The stretch going on was nothing of yours. */
  dropGoing() {
    if (!this._going) return;
    const f = this.file(this._going.number, 'going');
    this._going = null;
    this.later(() => remove(f));
  }

  /**
   * What the stretch going on has so far went with your turn: its file goes with the next keep(), in
   * one step with the words that stand for it. What comes now gets a new one.
   */
  goingTaken() {
    if (!this._going) return;
    this.taken.push(this._going.number);
    this._going = null;
  }

  /**
   * Your turn is now these parts and these words (words written down already, or in a message on its
   * way): every other part's sound goes.
   */
  keep(parts, said) {
    const stay = new Set([...parts, ...this.aside]);
    const gone = [...this.taken, ...this.kept.filter((s) => !stay.has(s)).map((s) => s.number)];
    this.taken = [];
    if (gone.length === 0 && said === this.words && !this.stateDue) return;
    this.kept = this.kept.filter((s) => stay.has(s));
    this.stale.push(...gone);
    this.words = said;
    this.stateDue = true;
    this.later(() => this.tidy());
  }

  /**
   * It can't be read: your turn goes on without it, its file stays for the call's note (what is
   * readable of it). False: there is no file with anything in it.
   */
  setAside(s) {
    if (!this.has(s) || size(this.file(s.number, 'pcm')) === 0) return false;
    this.aside.add(s);
    this.stateDue = true; // It says how long it should be: the note then says what is missing.
    this.later(() => this.tidy());
    return true;
  }

  /** It couldn't be written down: your turn goes on without it, its sound stays for the call's note. False: it can't be stored now. */
  leaveForNote(s) {
    if (this.dir == null || !this.has(s)) return false;
    this.aside.add(s);
    return !this._failing;
  }

  /** Still kept (not gone with a message meanwhile). */
  has(s) {
    return this.kept.includes(s);
  }

  /** Its sound (from its file when it is no longer in memory); throws when its file is gone or can't be read. */
  read(s) {
    if (s.pcm) return s.pcm;
    let all = null;
    try {
      all = fs.readFileSync(this.file(s.number, 'pcm'));
    } catch (ex) {
      /* Said below. */
    }
    if (all == null || all.length !== s.length) throw new Error(tr('its sound can\'t be read from storage'));
    return all;
  }

  file(number, kind) {
    return path.join(this.dir, String(number).padStart(8, '0') + '.' + kind);
  }

  /** Something to do with files; a failure is told, and what it was for is made up for (recover). */
  later(work) {
    if (this.dir == null || this.closed) return;
    this.disk = this.disk.then(async () => {
      if (this.closed) return; // It hung until the call was over: what is left is a note's now.
      try {
        await work();
      } catch (ex) {
        this.failed(ex);
        return;
      }
      // It could be written: what couldn't before is written now.
      if (this._failing) await this.recover(false);
    });
  }

  async store(s) {
    if (s.stored || !this.has(s)) return; // Went already.
    const temp = this.file(s.number, 'part');
    try {
      await this.append(temp, s.pcm, true);
      await fs.promises.rename(temp, this.file(s.number, 'pcm'));
    } catch (ex) {
      remove(temp);
      throw ex;
    }
    remove(this.file(s.number, 'going'));
    s.stored = true;
    // The newest stay in memory; older ones are read back from their files.
    let recent = 0;
    for (let i = this.kept.length - 1; i >= 0; i--) {
      const k = this.kept[i];
      if (!k.pcm) continue;
      recent += k.length;
      if (recent > RECENT_BYTES && k.stored) k.pcm = null;
    }
  }

  /** Appends what isn't in its file yet, after what surely is (a write that failed may have left half of it). */
  async grow(g) {
    const f = this.file(g.number, 'going');
    if (size(f) > g.written) fs.truncateSync(f, g.written);
    const more = g.missing.length === 1 ? g.missing[0] : Buffer.concat(g.missing);
    await this.append(f, more, g.written === 0);
    g.written += more.length;
    g.missing = [];
  }

  /** The words and what sound belongs to them, in one step; then the files of what went are deleted: a kill in between doubles nothing. */
  async tidy() {
    if (!this.stateDue) return;
    const gone = this.stale.slice();
    const words = this.words;
    const parts = [...this.kept.map((s) => s.number), ...this.taken];
    if (this._going) parts.push(this._going.number);
    const lengths = Object.fromEntries(this.kept.map((s) => [s.number, s.length]));
    const from = this.next;
    this.stateDue = false;
    let failed = null;
    try {
      await this.state(words, parts, lengths, from);
    } catch (ex) {
      this.stateDue = true;
      if (words !== '') throw ex; // Better twice than lost: its files stay until the next time.
      remove(path.join(this.dir, STATE)); // They went: their files go also with the disk full.
      failed = ex;
    }
    for (const number of gone) {
      remove(this.file(number, 'pcm'));
      remove(this.file(number, 'going')); // It went before its own file was written.
    }
    this.stale = this.stale.filter((n) => !gone.includes(n));
    if (failed) throw failed;
  }

  async append(file, pcm, first) {
    fs.mkdirSync(this.dir, { recursive: true, mode: 0o700 });
    await this.write(file, pcm, first ? 'w' : 'a');
  }

  /** Off the main process's thread, so a slow disk holds nothing up. Tests make it fail (a full disk). */
  async write(file, bytes, flag) {
    await fs.promises.writeFile(file, bytes, { flag, mode: 0o600 });
  }

  /** The words, the parts that are left and how long each is (so a damaged file shows), and the first number given out after this. */
  async state(words, parts, lengths, from) {
    fs.mkdirSync(this.dir, { recursive: true, mode: 0o700 });
    const temp = path.join(this.dir, STATE + '.part');
    await this.write(temp, JSON.stringify({ words, parts, lengths, from }), 'w');
    await fs.promises.rename(temp, path.join(this.dir, STATE));
  }

  failed(ex) {
    const tell = !this._failing;
    this._failing = true;
    this.triedAt = Date.now();
    if (tell) this.trouble(ex && ex.message ? ex.message : String(ex));
  }

  /** What couldn't be written is written now, all of it, or it stays a failure (told once). */
  async recover(now) {
    // Room for a second of sound isn't room for all: not tried with every second of it.
    if (!now && this.recoveredAt !== 0 && Date.now() - this.recoveredAt < RETRY_MS) return;
    const due = this.kept.filter((s) => !s.stored);
    const g = this._going;
    const probe = path.join(this.dir, 'probe');
    try {
      await this.tidy();
      for (const s of due) await this.store(s);
      if (g && g.missing.length) await this.grow(g);
      await this.append(probe, Buffer.alloc(HandsFree.BYTES_PER_SECOND), true); // There's room for more, too.
    } catch (ex) {
      this.failed(ex);
      this.recoveredAt = Date.now();
      return;
    } finally {
      remove(probe);
    }
    this.recoveredAt = 0;
    if (!this._failing) return;
    this._failing = false;
    this.trouble(null);
  }

  /** Now and then during the call: after a failure, tries again. */
  tick() {
    if (!this._failing || Date.now() - this.triedAt < RETRY_MS) return;
    this.triedAt = Date.now();
    this.later(() => this.recover(true));
  }

  /** What couldn't be written is tried once more, now, and waited for (the call's end); false: a file still hangs. */
  async save() {
    if (!(await this.settle())) return false; // The disk hangs: not waited for twice.
    // What was being written may have failed only now.
    if (!this._failing) return true;
    this.later(() => this.recover(true));
    return this.settle();
  }

  /** How much of these isn't in a file, in bytes. */
  unstored(parts) {
    // Not stored as a part, it may still have some of it from when it went on.
    return parts.filter((s) => !s.stored).reduce((n, s) => n + (this.dir == null ? s.length : Math.max(0, s.length - size(this.file(s.number, 'going')))), 0);
  }

  /** Files can't be written right now. */
  failing() {
    return this._failing;
  }

  /** The sound in memory, in bytes. */
  inMemory() {
    return this.kept.reduce((n, s) => n + (s.pcm ? s.length : 0), 0);
  }

  /** Waits until everything so far is on disk, at most SETTLE_MS; false: a file still hangs. */
  async settle() {
    let timer;
    const late = new Promise((done) => (timer = setTimeout(() => done(false), CallSounds.SETTLE_MS)));
    try {
      return await Promise.race([this.disk.then(() => true), late]);
    } finally {
      clearTimeout(timer);
    }
  }

  /**
   * The call is over and its words went: true when something is left (it stays in dir, for a note),
   * else the folder goes. What couldn't be written is tried once more; lost() is what still couldn't.
   */
  async close() {
    if (this.dir == null || this.closed) return false;
    this.dropGoing();
    const settled = await this.save();
    this._hung = !settled;
    this.closed = true;
    this._lost = this.unstored(this.kept);
    this._wordsLost = this.stateDue && this.words !== '';
    const left = !settled || this._lost < this.kept.reduce((n, s) => n + s.length, 0) || (this.words !== '' && fs.existsSync(path.join(this.dir, STATE)));
    this.kept = [];
    if (!left) deleteDir(this.dir);
    return left;
  }

  /** After close(): the sound that couldn't be stored, in bytes. */
  lost() {
    return this._lost;
  }

  /** After close(): what is lost is lost because the storage didn't respond, not because it was full. */
  hung() {
    return this._hung;
  }

  /** After close(): words that weren't sent couldn't be stored. */
  wordsLost() {
    return this._wordsLost;
  }
}

CallSounds.SETTLE_MS = SETTLE_MS;

/** A file's length, 0 without one. */
function size(file) {
  try {
    return fs.statSync(file).size;
  } catch (ex) {
    return 0;
  }
}

function remove(file) {
  fs.rmSync(file, { force: true });
}

function deleteDir(dir) {
  fs.rmSync(dir, { recursive: true, force: true });
}

/**
 * Puts what a call left in its folder in one recording, in order, needing no room of its own (each
 * file is appended, then deleted): { words, sound: its file or null, damaged: what to say when some of
 * it couldn't be read, else '' }. It may be cut off and run again: a file's name says where it was appended, so it's never
 * there twice.
 */
async function gather(dir) {
  const { readFile, readdir, rename, open } = fs.promises;
  let words = '';
  let from = 0;
  let stay = new Set();
  let lengths = {};
  try {
    const o = JSON.parse(await readFile(path.join(dir, STATE), 'utf8'));
    words = o.words || '';
    from = o.from || 0;
    stay = new Set(o.parts || []);
    lengths = o.lengths || {};
  } catch (ex) {
    /* None, or not readable: all its sound is there. */
  }
  const parts = new Map();
  // A part's own file (pcm) sorts after the one written while it went on (going): it's whole, and
  // both are there if a kill came between the two.
  for (const name of (await readdir(dir)).sort()) {
    const m = /^(\d{8})\.(pcm|going)(\.at-\d+)?$/.exec(name);
    if (!m) continue;
    const number = Number(m[1]);
    if (number < from && !stay.has(number)) remove(path.join(dir, name));
    else {
      if (parts.has(number)) remove(path.join(dir, parts.get(number)));
      parts.set(number, name);
    }
  }
  const out = path.join(dir, NOTE);
  let damaged = false;
  let missing = 0; // How much of it, in bytes (0: not known).
  for (const number of [...parts.keys()].sort((a, b) => a - b)) {
    let name = parts.get(number);
    const at = name.indexOf('.at-');
    let start;
    if (at >= 0) start = Number(name.slice(at + 4));
    else {
      start = size(out);
      await rename(path.join(dir, name), path.join(dir, name + '.at-' + start));
      name += '.at-' + start;
    }
    let pcm;
    try {
      pcm = await readFile(path.join(dir, name));
    } catch (ex) {
      damaged = true; // The rest of the call mustn't wait for it.
      pcm = Buffer.alloc(0);
    }
    // Not the one written while it went on: a kill may leave it short.
    const due = name.includes('.pcm') ? lengths[number] || 0 : 0;
    if (pcm.length < due) {
      damaged = true;
      missing += due - pcm.length;
    }
    const fd = await open(out, fs.existsSync(out) ? 'r+' : 'w', 0o600);
    try {
      await fd.truncate(start);
      const even = pcm.length & ~1; // Whole samples.
      for (let done = 0; done < even; ) done += (await fd.write(pcm, done, even - done, start + done)).bytesWritten;
    } finally {
      await fd.close();
    }
    remove(path.join(dir, name));
  }
  const damage = missing > 0 ? tr('%1$d s of it can\'t be read from storage and are missing.', Math.max(1, Math.round(missing / HandsFree.BYTES_PER_SECOND))) : tr('Some of it can\'t be read from storage.');
  return { words, sound: size(out) > 0 ? out : null, damaged: damaged ? damage : '' };
}

/**
 * The folders of calls (one each): a call going on, or still being ended, has its own; any other is
 * what a call left. adopt(the call that just ended, or ''): turns those into notes; lost(its ID,
 * whether the rest is in a note, why): what couldn't be stored (both CallNotes).
 */
class CallLeftovers {
  constructor({ root, adopt = async () => {}, lost = () => {} }) {
    this.root = root;
    this.adopt = adopt;
    this.lost = lost;
    this.live = new Set();
  }

  /** Where a call that starts keeps what you say. */
  open(id) {
    this.live.add(id);
    return new CallSounds(path.join(this.root, id));
  }

  /** The call is over, everything of it that could go went: what is left becomes a note. */
  async close(sounds) {
    const id = path.basename(sounds.dir);
    let left = false;
    try {
      left = await sounds.close();
    } finally {
      this.live.delete(id);
    }
    if (left) await this.adopt(id);
    const gone = [];
    if (sounds.lost() > 0) {
      const text = sounds.hung() ? '%1$d s of what you said in a call couldn\'t be stored, storage didn\'t respond: they\'re lost.' : '%1$d s of what you said in a call couldn\'t be stored, storage was full: they\'re lost.';
      gone.push(tr(text, Math.max(1, Math.round(sounds.lost() / HandsFree.BYTES_PER_SECOND))));
    }
    if (sounds.wordsLost()) gone.push(tr('Words that hadn\'t reached your chief of staff couldn\'t be stored either.'));
    if (gone.length) this.lost(id, left, gone.join(' '));
  }

  /** What calls left, the oldest first: [{ id, dir, at }]. */
  waiting() {
    let names = [];
    try {
      names = fs.readdirSync(this.root);
    } catch (ex) {
      if (ex.code !== 'ENOENT') throw ex;
    }
    return names
      .filter((id) => !this.live.has(id))
      .map((id) => ({ id, dir: path.join(this.root, id), at: Math.trunc(fs.statSync(path.join(this.root, id)).mtimeMs) }))
      .sort((a, b) => a.at - b.at);
  }

  /** Delete local data: a call going on keeps its own, and deletes it at its end. */
  deleteAll() {
    for (const w of this.waiting()) deleteDir(w.dir);
  }
}

module.exports = { CallLeftovers, CallSounds, Sound, gather, deleteDir, RECENT_BYTES, RETRY_MS, STATE, NOTE };
