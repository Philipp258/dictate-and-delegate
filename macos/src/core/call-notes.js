'use strict';

// What hands-free calls left that the chief never got (the app quit during one, or your last words
// couldn't be written down or sent): each becomes a note of its own, with its own sound beside it, to
// retry or discard on that note. It says it came from a call, when and how long. Never sent by
// itself, and never in the dictation's place: a new dictation starts as ever. Mirrors Android's
// CallLeftovers and the retry of its notes.

const fs = require('fs');
const path = require('path');
const { tr } = require('./util');
const flow = require('./note-flow');
const netLog = require('./net-log');
const telemetry = require('./telemetry');
const { gather, deleteDir } = require('./call-sounds');
const { FilePendingAudio, createEntry, friendly, peakOf, BYTES_PER_SECOND, SILENT_PEAK } = require('./dictation');

const KIND = '.pcm';

class CallNotes {
  /** dir: the sound of these notes; leftovers: CallLeftovers; dictation: its notes and its speech model (writeAll). */
  constructor({ dir, leftovers, dictation, fileOf = (file) => new FilePendingAudio(file) }) {
    this.dir = dir;
    this.leftovers = leftovers;
    this.dictation = dictation;
    this.fileOf = fileOf;
    this.writing = new Set();
    this.queue = Promise.resolve();
    leftovers.adopt = (ended) => this.adopt(ended);
    leftovers.lost = (id, noted, why) => this.lost(id, noted, why);
    let names = [];
    try {
      names = fs.readdirSync(dir);
    } catch (ex) {
      if (ex.code !== 'ENOENT') throw ex;
    }
    this.ids = new Set(names.filter((n) => n.endsWith(KIND)).map((n) => n.slice(0, -KIND.length)));
  }

  file(id) {
    if (!/^[A-Za-z0-9-]{1,80}$/.test(String(id))) throw new Error(tr('Invalid recording ID'));
    return path.join(this.dir, id + KIND);
  }

  /** The notes whose sound is kept, and those being written down now. */
  kept() {
    return [...this.ids];
  }

  has(id) {
    return this.ids.has(id);
  }

  busy(id) {
    return id == null ? this.writing.size > 0 : this.writing.has(id);
  }

  /** The newest one's sound, for Send everything: { id, bytes, read }, or null. */
  newest() {
    const all = this.kept().map((id) => ({ id, at: fs.statSync(this.file(id)).mtimeMs, bytes: fs.statSync(this.file(id)).size }));
    const last = all.sort((a, b) => b.at - a.at)[0];
    return last ? { id: last.id, bytes: last.bytes, read: () => fs.promises.readFile(this.file(last.id)) } : null;
  }

  // ---------------------------------------------------------------- what a call left

  /**
   * Every folder a call left becomes a note; ended: the call that just ended (else the app quit
   * during it). May be cut off anywhere and run again: the note has the call's ID, its sound moves
   * last. One that fails holds up no other.
   */
  adopt(ended = '') {
    this.queue = this.queue.then(async () => {
      try {
        await this.tidy();
        for (const w of this.leftovers.waiting())
          try {
            await this.adoptOne(w, ended === w.id ? tr('part of what you said couldn\'t be written down.') : tr('the app stopped before these words went.'));
          } catch (ex) {
            this.failed(w.id, ex);
          }
      } catch (ex) {
        this.failed('calls', ex);
      }
    });
    return this.queue;
  }

  failed(id, ex) {
    const d = this.dictation;
    d.log('call leftovers: ' + friendly(ex));
    d.outbox.failure('recording:' + id, 'recording', "Hands-free call: what it left couldn't be made a note", friendly(ex), ex);
    d.emit('problem', { id: '', title: tr('A call\'s last words need attention'), text: tr('What a call left couldn\'t be made a note: %1$s. It\'s kept, and tried again at the next start.', friendly(ex)) });
  }

  async adoptOne(w, why) {
    const d = this.dictation;
    const left = await gather(w.dir);
    let entry = await d.loadNote(w.id);
    if (left.damaged) why += ' ' + left.damaged;
    if (!left.sound && (entry || left.words === '')) {
      deleteDir(w.dir); // Nothing, or its sound was moved before a kill.
      if (left.damaged) this.lost(w.id, !!entry, why); // Nothing of it could be read.
      return;
    }
    const seconds = left.sound ? fs.statSync(left.sound).size / BYTES_PER_SECOND : 0;
    if (!entry) {
      entry = this.entry(w.id, seconds, w.at, why);
      entry.text = left.words;
      flow.event(entry, d.clock(), 'left from a hands-free call: ' + (left.words ? 'words not sent, ' : '') + Math.round(seconds) + ' s of sound not written down');
      if (!left.sound) {
        delete entry.transcribeFailed;
        Object.assign(entry, { status: 'complete', raw: left.words, original: left.words });
      }
      await d.saveNote(entry);
    }
    if (left.sound) {
      fs.mkdirSync(this.dir, { recursive: true, mode: 0o700 });
      fs.renameSync(left.sound, this.file(w.id));
      this.ids.add(w.id);
    }
    deleteDir(w.dir);
    if (left.sound) {
      d.outbox.failure('recording:' + w.id, 'recording', 'Hands-free call: sound not written down before it ended', why);
      d.emit('problem', { id: w.id, title: tr('From a hands-free call: not written down'), text: tr('%1$s of a call: %2$s The audio is kept: open it to retry or discard.', length(seconds), why) });
    } else {
      d.emit('problem', { id: w.id, title: tr('Words from a call not sent'), text: tr('Your last words in a call didn\'t reach your chief of staff. Open the note to read and send them.') });
      if (left.damaged) this.lost(w.id, true, why); // Its sound isn't in the note.
    }
    d.emit('notes', w.id);
  }

  entry(id, seconds, at, why) {
    const e = createEntry(id, this.dictation.fixedModel(), seconds, at);
    return Object.assign(e, { fromCall: true, interrupted: true, status: 'needs attention', transcribeFailed: why });
  }

  /** The app quit between a note's last step and its sound: written down, the sound goes; without its note, it gets one again. */
  async tidy() {
    for (const id of this.kept()) {
      if (this.busy(id)) continue;
      const e = await this.dictation.loadNote(id);
      if (!e) {
        const st = fs.statSync(this.file(id));
        await this.dictation.saveNote(this.entry(id, st.size / BYTES_PER_SECOND, Math.trunc(st.mtimeMs), tr('its note was gone, its sound wasn\'t.')));
      } else if (['complete', 'no speech', 'audio discarded'].includes(e.status)) this.remove(id);
    }
  }

  /** What a call couldn't store before it ended is in no note: said. */
  lost(id, noted, why) {
    const d = this.dictation;
    d.log('call leftovers: ' + why);
    d.outbox.failure('recording:' + id + ':lost', 'recording', 'Hands-free call: sound not stored before it ended', why);
    d.emit('problem', { id: noted ? id : '', title: tr('Part of a call is lost'), text: why });
  }

  // ---------------------------------------------------------------- Retry, Discard

  /** Writes it down, going on where it stopped. The words stay in the note: not on the panel, not sent. */
  async retry(id) {
    if (!this.has(id) || this.busy(id)) return;
    this.writing.add(id);
    this.dictation.emit('notes', id);
    try {
      await netLog.forNote(id, () => this.writeDown(id));
    } finally {
      this.writing.delete(id);
      this.dictation.emit('notes', id);
    }
  }

  async writeDown(id) {
    const d = this.dictation;
    const sound = this.fileOf(this.file(id));
    const began = d.clock();
    const took = { noteId: id, model: '', format: '', audioMs: (sound.length() * 1000) / BYTES_PER_SECOND, began, parts: 0, tries: 0, again: true };
    try {
      const entry = await d.loadNote(id);
      if (!entry) throw new Error(tr('This note was deleted.'));
      entry.status = 'pending';
      delete entry.transcribeFailed;
      if (!(entry.offset > 0) && (await peakOf(sound)) <= SILENT_PEAK) {
        flow.event(entry, d.clock(), 'only silence: not sent to the speech model');
        entry.offset = sound.length() - (sound.length() % 2);
      }
      if (!(await d.writeAll(entry, sound, d.fixedModel(), took))) return; // Quitting: it goes on with the next Retry.
      const empty = !(entry.text || '').trim();
      if (!empty) Object.assign(entry, { raw: entry.text, original: entry.text });
      entry.status = empty ? 'no speech' : 'complete';
      flow.speechDone(entry);
      entry.processingMs = (entry.processingMs || 0) + d.clock() - began;
      await d.saveMerged(entry);
      d.emit('resolved', id);
      d.outbox.resolved('recording:' + id);
      telemetry.dictation({ ...took, result: empty ? 'no speech' : 'ok' });
      try {
        await d.archiveAudio(id, sound);
      } catch (ex) {
        d.log('archive: ' + friendly(ex));
      }
      this.remove(id);
    } catch (ex) {
      if (d.destroyed) return;
      const why = friendly(ex);
      await d.update(id, (e) => {
        if (e.status === 'complete' || e.status === 'no speech') return;
        e.status = 'needs attention';
        flow.speechFailed(e, why, d.clock());
      });
      telemetry.dictation({ ...took, result: 'failed', why: ex });
      d.outbox.failure('recording:' + id, 'recording', 'Recording (writing it down)', why, ex);
      d.emit('problem', { id, title: tr('From a hands-free call: not written down'), text: why + ' ' + tr('The audio is kept: open it to retry.') });
    }
  }

  /** Throws its sound away; the words it had stay in the note. */
  async discard(id) {
    if (!this.has(id)) return;
    if (this.busy(id)) throw new Error(tr('Wait until this note finishes'));
    await this.dictation.update(id, (e) => {
      flow.event(e, this.dictation.clock(), 'you discarded its sound');
      delete e.transcribeFailed;
      if ((e.text || '').trim()) Object.assign(e, { status: 'complete', raw: e.text, original: e.text });
      else e.status = 'audio discarded';
    });
    this.remove(id);
    this.dictation.outbox.letGo('recording:' + id, 'recording'); // No longer a problem.
    this.dictation.emit('resolved', id);
    this.dictation.emit('notes', id);
  }

  remove(id) {
    fs.rmSync(this.file(id), { force: true });
    this.ids.delete(id);
  }

  /** Delete local data. */
  deleteAll() {
    this.leftovers.deleteAll();
    for (const id of this.kept()) this.remove(id);
  }
}

/** "45 s", "3 min 20 s". */
function length(seconds) {
  const s = Math.max(1, Math.round(seconds));
  return s < 60 ? tr('%1$d s', s) : tr('%1$d min %2$d s', Math.floor(s / 60), s % 60);
}

module.exports = { CallNotes };
