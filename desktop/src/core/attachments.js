'use strict';
// What the user adds to a dictation while recording: pasted text or files (images, PDFs, text).
// They wait in "pending" for the dictation being recorded (or the next one), then move to that
// note's folder, so a redo or "process again" has them too, and are kept as long as its audio.
// Jev sees a short summary; the text model gets the content; a dictation that asks for nothing
// ignores them. Same folder layout as Android: <dir>/<note>/items.json and the files.

const fs = require('fs');
const path = require('path');
const { tr } = require('./util');

const MAX_FILE = 10_000_000;
const MAX_TEXT = 60_000;
const MAX_ITEMS = 12;
const WEEK = 7 * 86_400_000;

/** What Android scales images to before its JPEG (85 %); a toJpeg on the Mac should do the same. */
const IMAGE_MAX_WIDTH = 1600;
const IMAGE_MAX_HEIGHT = 8000;
const JPEG_QUALITY = 85;
/** A computer's screen is wide and its letters small: a screenshot of it keeps more. */
const SCREEN_MAX_WIDTH = 2400;
/** A message waits this long for a screenshot that is being taken; it goes without one that takes longer. */
const TAKING_MS = 4_000;

const IMAGE_TYPES = {
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.png': 'image/png',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.heic': 'image/heic',
  '.heif': 'image/heif',
  '.tif': 'image/tiff',
  '.tiff': 'image/tiff',
  '.bmp': 'image/bmp',
};

const EXTENSIONS = {
  'image/jpeg': '.jpg',
  'image/png': '.png',
  'image/gif': '.gif',
  'image/webp': '.webp',
  'image/heic': '.heic',
  'image/heif': '.heif',
  'image/tiff': '.tiff',
  'image/bmp': '.bmp',
};

/**
 * What a file is, from its first bytes, else its extension (Android asks the content resolver):
 * { kind: "image" | "pdf" | "file", mime }.
 */
function sniff(name, data) {
  const head = data.subarray(0, 16);
  const ascii = head.toString('latin1');
  if (head[0] === 0xff && head[1] === 0xd8 && head[2] === 0xff) return { kind: 'image', mime: 'image/jpeg' };
  if (ascii.startsWith('\x89PNG')) return { kind: 'image', mime: 'image/png' };
  if (ascii.startsWith('GIF8')) return { kind: 'image', mime: 'image/gif' };
  if (ascii.startsWith('RIFF') && ascii.substring(8, 12) === 'WEBP') return { kind: 'image', mime: 'image/webp' };
  if (ascii.substring(4, 8) === 'ftyp' && /^(heic|heix|hevc|mif1|msf1|heim|heis)$/.test(ascii.substring(8, 12)))
    return { kind: 'image', mime: 'image/heic' };
  if (ascii.startsWith('%PDF')) return { kind: 'pdf', mime: 'application/pdf' };
  const ext = path.extname(name).toLowerCase();
  if (IMAGE_TYPES[ext]) return { kind: 'image', mime: IMAGE_TYPES[ext] };
  if (ext === '.pdf') return { kind: 'pdf', mime: 'application/pdf' };
  return { kind: 'file', mime: 'text/plain' };
}

/** A file for the assistant: its bytes (data), or a large one's path (file). */
class Binary {
  constructor(kind, name, mimeType, data, file = null) {
    this.kind = kind;
    this.name = name;
    this.mimeType = mimeType;
    this.data = data;
    this.file = file;
  }

  size() {
    return this.file ? fs.statSync(this.file).size : this.data.length;
  }

  image() {
    return this.kind === 'image';
  }

  /** The name with the extension its bytes have (images are stored as JPEG when converted). */
  fileName() {
    const ext = this.image() ? EXTENSIONS[this.mimeType] || '.jpg' : '.pdf';
    const base = this.name.replace(/[^A-Za-z0-9._-]/g, '_');
    if (this.kind === 'file') return base; // Named right already.
    return base.toLowerCase().endsWith(ext) ? base : base.replace(/\.[A-Za-z0-9]+$/, '') + ext;
  }
}

class Attachments {
  /**
   * dir: the attachments folder; toJpeg(buffer) → buffer or Promise<buffer>: how images become
   * JPEG (Android scales them to IMAGE_MAX_* and compresses at JPEG_QUALITY); without it, images
   * are kept as they are, with their own type. clock for tests.
   */
  constructor({ dir, toJpeg = null, clock = () => Date.now() }) {
    this.dir = dir;
    this.toJpeg = toJpeg;
    this.clock = clock;
    /** Screenshots being taken: { note, over, ended }. */
    this.takes = new Set();
    /** The recording that began last: what belongs to another one doesn't wait for what is said in it. */
    this.current = '';
  }

  apart(chat) {
    return !!chat && !!this.current && chat !== this.current;
  }

  folder(note) {
    if (!/^[A-Za-z0-9._-]{1,120}$/.test(String(note)) || note === '.' || note === '..')
      throw new Error('Invalid note ID: ' + note);
    return path.join(this.dir, note);
  }

  /** The attachments waiting for the current or next dictation: [{ kind, name, file, size, mime? }]. */
  pending() {
    return read(this.folder('pending'));
  }

  of(note) {
    return read(this.folder(note));
  }

  addText(text) {
    let clean = text.trim();
    if (clean === '') throw new Error(tr('Nothing to paste: copy some text first.'));
    if (clean.length > MAX_TEXT) clean = clean.substring(0, MAX_TEXT);
    const first = clean.replace(/\n/g, ' ');
    this.add('text', first.length > 40 ? first.substring(0, 40) + '…' : first, Buffer.from(clean, 'utf8'), '.txt');
  }

  /** Copies a file the user picked (a path, where Android has a Uri); images become JPEG with toJpeg. */
  async addFile(file) {
    const name = path.basename(file);
    let size;
    try {
      size = fs.statSync(file).size;
    } catch (ex) {
      throw new Error(tr('Could not read this file.'), { cause: ex });
    }
    if (size > MAX_FILE) throw new Error(tr('This file is too large (at most 10 MB).'));
    let data;
    try {
      data = fs.readFileSync(file);
    } catch (ex) {
      throw new Error(tr('Could not read this file.'), { cause: ex });
    }
    const type = sniff(name, data);
    if (type.kind === 'image') {
      if (this.toJpeg) {
        let jpeg;
        try {
          jpeg = await this.toJpeg(data);
        } catch (ex) {
          throw new Error(tr('Could not read this image.'), { cause: ex });
        }
        if (!jpeg || jpeg.length === 0) throw new Error(tr('Could not read this image.'));
        this.add('image', name, Buffer.from(jpeg), '.jpg', 'image/jpeg');
      } else this.add('image', name, data, EXTENSIONS[type.mime] || path.extname(name).toLowerCase() || '.img', type.mime);
    } else if (type.kind === 'pdf') this.add('pdf', name, data, '.pdf');
    else this.add('file', name, data, '.txt');
  }

  /** A picture that is no file. */
  async addImage(name, data) {
    this.add('image', name, await this.jpeg(data), '.jpg', 'image/jpeg');
  }

  async jpeg(data, maxWidth) {
    let jpeg;
    try {
      jpeg = this.toJpeg ? await this.toJpeg(data, maxWidth) : data;
    } catch (ex) {
      throw new Error(tr('Could not read this image.'), { cause: ex });
    }
    if (!jpeg || jpeg.length === 0) throw new Error(tr('Could not read this image.'));
    return Buffer.from(jpeg);
  }

  // ---------------------------------------------------------------- screenshots

  /** One is being taken in this recording: it belongs to what is said when it was asked for, also when that goes before it is there. */
  taking(chat = '') {
    const t = { note: 'pending', over: false, chat };
    t.ended = new Promise((resolve) => (t.end = resolve));
    this.takes.add(t);
    return t;
  }

  /** It is there: 'waits' for the next message, went 'along' with the one sent meanwhile, came too 'late' for it, or stays 'apart' with its recording, as another one is going on. */
  async taken(t, name, data) {
    const jpeg = await this.jpeg(data, SCREEN_MAX_WIDTH);
    if (t.note === 'pending' && this.apart(t.chat)) {
      this.add('image', name, jpeg, '.jpg', 'image/jpeg', t.chat);
      return 'apart';
    }
    this.add('image', name, jpeg, '.jpg', 'image/jpeg', t.note, t.chat ? { chat: t.chat } : {});
    return t.note !== 'pending' ? 'along' : t.over ? 'late' : 'waits';
  }

  /** Nothing was said with them: whether pictures taken in this recording still wait. */
  waits(chat) {
    return this.pending().some((i) => i.chat === chat);
  }

  /** A recording begins: what was taken in another one stays with that, and goes to nobody by surprise. */
  keepApart(chat) {
    this.current = chat;
    const from = this.folder('pending'), all = read(from), go = all.filter((i) => i.chat && i.chat !== chat), at = (i) => path.join(from, path.basename(i.file));
    if (!go.length) return;
    for (const { chat: other, from: _, ...i } of go) {
      const to = this.folder(other), there = read(to);
      if (!fs.existsSync(at(i)) || there.some((x) => x.file === i.file)) continue; // Broken off in the middle of this before.
      fs.mkdirSync(to, { recursive: true });
      fs.copyFileSync(at(i), path.join(to, path.basename(i.file)));
      write(to, there.concat(i));
    }
    write(from, all.filter((i) => !go.includes(i)));
    for (const i of go) fs.rmSync(at(i), { force: true });
  }

  /**
   * What belonged to this message waits again, as there were no words to go with. Returns whether a picture
   * is among it, and whether it waits (else it is with its recording).
   */
  back(chat, note) {
    const to = this.apart(chat) ? chat : 'pending', items = this.of(note), picture = items.some((i) => i.kind === 'image');
    for (const t of this.takes) if (t.note === note) t.note = 'pending';
    for (const i of items) this.add(i.kind, i.name, fs.readFileSync(path.join(this.folder(note), path.basename(i.file))), path.extname(i.file), i.mime, to, { chat });
    fs.rmSync(this.folder(note), { recursive: true, force: true });
    return { picture, waits: to === 'pending' };
  }

  /** Taken or not: nobody waits for it any more. */
  end(t) {
    this.takes.delete(t);
    t.end();
  }

  /** Before a message goes: until the screenshots that belong to it are there. */
  async settled(note, ms = TAKING_MS) {
    const mine = [...this.takes].filter((t) => t.note === note);
    if (!mine.length) return;
    let timer;
    await Promise.race([Promise.all(mine.map((t) => t.ended)), new Promise((resolve) => (timer = setTimeout(resolve, ms)))]);
    clearTimeout(timer);
    for (const t of mine) if (this.takes.has(t) && t.note === note) Object.assign(t, { note: 'pending', over: true });
  }

  /**
   * These pictures of a message didn't get through: its chat says so. again: they go along with what is
   * said next in this chat. Returns whether they do.
   */
  lost(chat, note, names, again) {
    try {
      const wait = !this.apart(chat); // Another recording is going on: then it stays with its own, for when that is given to an assistant.
      let all = again && wait;
      const items = this.of(note);
      for (const i of items) {
        if (i.kind !== 'image' || !names.includes(i.name)) continue;
        i.lost = true;
        if (again)
          try {
            this.add('image', i.name, fs.readFileSync(path.join(this.folder(note), path.basename(i.file))), path.extname(i.file), imageType(i), wait ? 'pending' : chat, wait ? { chat, from: note } : {});
          } catch {
            all = false;
          }
      }
      write(this.folder(note), items);
      return all;
    } catch {
      return false;
    }
  }

  remove(item) {
    const f = this.folder('pending');
    const list = read(f).filter((i) => i.file !== item.file);
    fs.rmSync(path.join(f, path.basename(item.file)), { force: true });
    write(f, list);
  }

  clearPending() {
    fs.rmSync(this.folder('pending'), { recursive: true, force: true });
  }

  /**
   * The finished dictation keeps what was attached while it was recorded, beside what it had already; a
   * picture from another recording isn't for it.
   * Returns how many it has now.
   */
  claimPending(note) {
    for (const t of this.takes) if (t.note === 'pending' && belongs(t.chat, note)) t.note = note;
    const from = this.folder('pending'), to = this.folder(note);
    const waiting = read(from), more = waiting.filter((i) => belongs(i.chat, note)), all = read(to);
    if (!more.length) return all.length;
    if (!all.length && more.length === waiting.length) {
      fs.rmSync(to, { recursive: true, force: true });
      fs.mkdirSync(this.dir, { recursive: true });
      fs.renameSync(from, to); // When that fails they stay, for the next message.
    } else {
      fs.mkdirSync(to, { recursive: true });
      for (const i of more) fs.copyFileSync(path.join(from, path.basename(i.file)), path.join(to, path.basename(i.file)));
      write(to, all.concat(more));
      if (more.length === waiting.length) fs.rmSync(from, { recursive: true, force: true });
      else {
        write(from, waiting.filter((i) => !more.includes(i)));
        for (const i of more) fs.rmSync(path.join(from, path.basename(i.file)), { force: true });
      }
    }
    return all.length + more.length;
  }

  /** What was attached to a recording goes along with a message of it, too. */
  share(note, other) {
    const from = this.folder(note), to = this.folder(other);
    for (const t of this.takes) if (t.note === note) t.note = other;
    const more = read(from), there = read(to).filter((i) => !more.some((m) => m.file === i.file));
    if (from === to || !more.length) return;
    if (!there.length) fs.rmSync(to, { recursive: true, force: true });
    fs.cpSync(from, to, { recursive: true });
    if (there.length) write(to, there.concat(more)); // Two messages that waited go as one: with what belongs to either.
    // Sent again with the message they belong to: they needn't wait for another one, and aren't lost any more.
    const all = read(to), wait = this.pending(), stay = wait.filter((i) => i.from !== note);
    if (all.some((i) => i.lost)) write(to, all.map(({ lost, ...i }) => i));
    if (stay.length < wait.length) write(this.folder('pending'), stay);
  }

  /** Its messages' too. */
  deleteNote(note) {
    this.folder(note); // Throws for one that is none.
    let all = [];
    try {
      all = fs.readdirSync(this.dir);
    } catch {
      /* Nothing was ever attached. */
    }
    for (const n of all) if (n === note || n.startsWith(note + '-')) fs.rmSync(path.join(this.dir, n), { recursive: true, force: true });
  }

  deleteAll() {
    fs.rmSync(this.dir, { recursive: true, force: true });
  }

  /** Same time limit as saved audio: a week, then only the note's text stays (keep: recordings of notes still queued for the assistant). */
  prune(keep = new Set()) {
    let notes;
    try {
      notes = fs.readdirSync(this.dir);
    } catch {
      return;
    }
    const weekAgo = this.clock() - WEEK;
    for (const n of notes) {
      if (n === 'pending' || keep.has(n)) continue;
      const f = path.join(this.dir, n);
      try {
        if (fs.statSync(f).mtimeMs < weekAgo) fs.rmSync(f, { recursive: true, force: true });
      } catch {
        /* Gone meanwhile. */
      }
    }
  }

  /** "The user attached:\n- pasted text (1234 characters): "…"\n- an image (photo.jpg)\n- a PDF (offer.pdf)" */
  summary(note) {
    const items = this.of(note);
    if (items.length === 0) return '';
    let s = 'The user attached:';
    for (const i of items) {
      s += '\n- ';
      switch (i.kind) {
        case 'text': {
          const text = this.readText(note, i);
          s += 'pasted text (' + text.length + ' characters): "' + (text.length > 300 ? text.substring(0, 300) + '…' : text) + '"';
          break;
        }
        case 'image':
          s += 'an image (' + i.name + ')';
          break;
        case 'pdf':
          s += 'a PDF (' + i.name + ')';
          break;
        default:
          s += 'a file (' + i.name + ')';
      }
    }
    return s;
  }

  /** The pasted texts, for the assistant. */
  pasted(note) {
    return this.of(note).filter((i) => i.kind === 'text').map((i) => this.readText(note, i));
  }

  /** Pasted text and text files: [[name, text]]. */
  texts(note) {
    const out = [];
    for (const i of this.of(note)) {
      if (i.kind === 'text') out.push(['pasted text', this.readText(note, i)]);
      else if (i.kind === 'file') out.push([i.name, this.readText(note, i)]);
    }
    return out;
  }

  /** Images, then the other files: what goes to the assistant as files ([Binary]). */
  binaries(note) {
    const images = [];
    const others = [];
    for (const i of this.of(note)) {
      if (i.kind === 'text') continue;
      const data = fs.readFileSync(path.join(this.folder(note), path.basename(i.file)));
      if (i.kind === 'image') images.push(new Binary('image', i.name, imageType(i), data));
      else others.push(i.kind === 'pdf' ? new Binary('pdf', i.name, 'application/pdf', data) : new Binary('file', i.name, 'text/plain', data));
    }
    return images.concat(others);
  }

  /** Message parts for the model: text inline, images and PDFs as base64 data URLs. */
  parts(note) {
    const parts = [];
    for (const i of this.of(note)) {
      const f = path.join(this.folder(note), path.basename(i.file));
      switch (i.kind) {
        case 'image':
          parts.push({
            type: 'image_url',
            image_url: { url: 'data:' + imageType(i) + ';base64,' + fs.readFileSync(f).toString('base64') },
          });
          break;
        case 'pdf':
          parts.push({
            type: 'file',
            file: { filename: i.name, file_data: 'data:application/pdf;base64,' + fs.readFileSync(f).toString('base64') },
          });
          break;
        default:
          parts.push({
            type: 'text',
            text: '<attachment name="' + i.name.replace(/"/g, "'") + '">\n' + this.readText(note, i) + '\n</attachment>',
          });
      }
    }
    return parts;
  }

  readText(note, i) {
    try {
      const text = fs.readFileSync(path.join(this.folder(note), path.basename(i.file)), 'utf8');
      return text.length > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
    } catch {
      return '';
    }
  }

  /**
   * Adds bytes to the pending attachments (also for tests). mime: images kept unconverted carry
   * their type (a Mac-only field; Android's images are always JPEG).
   */
  add(kind, name, data, suffix, mime, note = 'pending', more = {}) {
    if (data.length > MAX_FILE) throw new Error(tr('This file is too large (at most 10 MB).'));
    const f = this.folder(note);
    const list = read(f);
    if (list.length >= MAX_ITEMS) throw new Error(tr('At most %1$d attachments at once.', MAX_ITEMS));
    fs.mkdirSync(f, { recursive: true });
    const file = this.clock() + '-' + list.length + suffix;
    fs.writeFileSync(path.join(f, file), data);
    let called = name.trim() === '' ? kind : name;
    for (let n = 2; kind === 'image' && list.some((i) => i.name === called); n++) called = `${name} ${n}`; // What didn't get through is told by name.
    const item = { kind, name: called, file, size: data.length, ...more };
    if (kind === 'image' && mime && mime !== 'image/jpeg') item.mime = mime;
    list.push(item);
    write(f, list);
  }
}

/** Whether what was taken in this recording may go along with this message (or note). */
function belongs(chat, note) {
  return !chat || note === chat || note.startsWith(chat + '-');
}

function imageType(item) {
  return item.mime || 'image/jpeg';
}

function read(folder) {
  try {
    const a = JSON.parse(fs.readFileSync(path.join(folder, 'items.json'), 'utf8'));
    if (!Array.isArray(a)) return [];
    return a.map((o) => {
      const item = {
        kind: String(o.kind ?? ''),
        name: String(o.name ?? ''),
        file: String(o.file ?? ''),
        size: Number(o.size) || 0,
      };
      if (o.mime) item.mime = String(o.mime);
      if (o.lost) item.lost = true;
      // While it waits: the recording it was taken in, the message it didn't get through with.
      for (const k of ['chat', 'from']) if (o[k]) item[k] = String(o[k]);
      return item;
    });
  } catch {
    return []; // No attachments.
  }
}

function write(folder, list) {
  fs.mkdirSync(folder, { recursive: true });
  fs.writeFileSync(path.join(folder, 'items.json'), JSON.stringify(list));
}

module.exports = {
  Attachments,
  Binary,
  sniff,
  MAX_FILE,
  MAX_TEXT,
  MAX_ITEMS,
  TAKING_MS,
  WEEK,
  IMAGE_MAX_WIDTH,
  IMAGE_MAX_HEIGHT,
  JPEG_QUALITY,
};
