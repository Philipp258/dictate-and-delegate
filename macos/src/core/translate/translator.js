'use strict';
// A conversation going on: sound in, bubbles out. It puts the parts together: the speech service
// (live-speech.js), the turns (conversation.js), the text models (text.js), reading aloud, and the
// file it's kept in from the first words on. Settings are handed in; no Electron here.

const { Conversation } = require('./conversation');
const { LiveSpeech } = require('./live-speech');
const { Soniox, Scribe } = require('./protocols');
const { Sources, rms } = require('./levels');
const { question } = require('./text');
const { shareOf, realWords, GREETING } = require('./words');
const { newId } = require('../live-transcript');

const TICK_MS = 200;
/** Running, and no sound arrived for this many ticks (3 s): the microphone or the audio window is gone. */
const SILENT_TICKS = 15;
/** The service's own translation may come a moment after the words; then the text model does the line. */
const WAIT_TRANSLATION_MS = 1500;
const SAVE_MS = 1000;
/** At the end or a pause, lines still being cut into pieces get this long; then they stay whole. */
const PIECES_MS = 5000;
/** A line is the app's own voice when this much of it was read out just then, or up to this long before (rule 17). */
const OWN_SHARE = 0.6,
  OWN_AFTER_MS = 1500,
  OWN_READINGS = 20;

/** The microphone and the Mac's sound as one: what the speech service hears. */
function mixed(mic, sys) {
  if (!mic || !sys) return mic || sys;
  const out = Buffer.allocUnsafe(mic.length);
  for (let i = 0; i + 1 < mic.length; i += 2) out.writeInt16LE(Math.max(-32768, Math.min(32767, mic.readInt16LE(i) + sys.readInt16LE(i))), i);
  return out;
}

class Translator {
  /**
   * settings: { mode: "talk" | "listen", mic, system (which sources), mine, theirs, service: "soniox" |
   * "scribe", silenceMs, read, role: "" | "helper" | "teacher", muted }.
   * access(service): where to connect. text: TextModels. say(text, { lang, ended(played), fellBack(why) }) → { stop() }:
   * reads aloud. store: a TranscriptStore. recorder: { add(pcm), end() } or null.
   */
  constructor({ settings, access, text, say = null, store, recorder = null, explain, onCredits = () => {}, onChange = () => {}, log = () => {}, now = Date.now, open, retryMs, later = setTimeout }) {
    Object.assign(this, { settings: { ...settings }, access, text, say, store, recorder, onChange, log, now, later });
    const s = this.settings;
    this.state = 'starting';
    this.detail = {};
    /** What went wrong beside the conversation, newest last: { id, text, at }. */
    this.problems = [];
    this.told = new Set();
    this.sources = new Sources();
    this.both = !!(s.mic && s.system);
    this.read = [];
    this.asked = 0;
    this.byModel = new Set();
    /** Lines being cut into pieces by the text model, in order (Scribe): { line, text, pieces, ready }. */
    this.cutting = [];
    this.shownFrom = 0;
    const at = this.now();
    this.record = { id: newId(at), kind: 'conversation', startedAt: at, endedAt: at, recordedMs: 0, mode: s.mode, mine: s.mine, theirs: s.theirs, service: s.service, turns: [] };
    this.chat = new Conversation({
      mode: s.mode,
      mine: s.mine,
      theirs: s.theirs,
      silenceMs: s.silenceMs,
      own: (t, from, to) => this.isOwn(t, from, to),
      emit: (what, a, b) => this.heard(what, a, b),
    });
    const who = (from, to) => (this.both ? this.sources.who(from, to) : '');
    this.speech = new LiveSpeech({
      service: s.service,
      access: () => this.access(this.settings.service),
      config: this.config(),
      who,
      explain,
      now: this.now,
      pauseMs: Scribe.pauseMs(s.silenceMs),
      ...(open ? { open } : {}),
      ...(retryMs ? { retryMs } : {}),
      on: {
        live: (p) => this.live(p),
        line: (l) => this.line(l),
        more: (tr, lang) => this.more(tr, lang),
        nothing: () => (this.cutting.length ? this.live(null) : this.chat.nothing(this.now())),
        state: (state, d) => this.connection(state, d),
        // The mark for what never went out comes after the last words, not between them.
        gap: (g) => (g.last ? (this.missing = g) : this.chat.gap(g)),
        credits: onCredits,
      },
    });
  }

  config() {
    return this.settings.service === 'soniox' ? Soniox.config(this.settings) : null;
  }

  start() {
    const s = this.settings;
    // Only for somebody in the room: on a call nobody else sees this window.
    if (s.mode === 'talk' && s.greet && GREETING[s.theirs] && s.theirs !== s.mine) this.chat.note({ mine: GREETING[s.mine] || GREETING.en, theirs: GREETING[s.theirs], greeting: true }, this.now());
    this.running = true;
    this.silentTicks = 0;
    this.since = this.now();
    this.save(true);
    this.speech.start();
    this.timer = setInterval(() => this.tick(), TICK_MS);
    if (this.timer.unref) this.timer.unref();
  }

  // ---------------------------------------------------------------- sound

  /** 20 ms of each source (16 kHz 16-bit mono), null for one that isn't used. */
  audio(mic, sys) {
    if (!this.running) return;
    this.silentTicks = 0;
    const voice = this.sources.push(mic ? rms(mic) : 0, sys ? rms(sys) : 0);
    const pcm = mixed(mic, sys);
    if (this.recorder) this.record1(pcm);
    this.speech.audio(pcm, voice);
    if (this.sources.mic.began() || this.sources.sys.began()) this.chat.voiceBegan(this.now());
  }

  /** The sound file is an extra: when it can't be written, that is said, and the conversation goes on. */
  record1(pcm) {
    try {
      this.recorder.add(pcm);
    } catch (ex) {
      this.recorder = null;
      this.log('sound not kept: ' + ex.message);
      this.problem('recorder', "The sound can't be kept any more (" + ex.message + '). The text goes on.');
    }
  }

  /** How long no sound has come, ms. */
  silentMs() {
    return (this.silentTicks || 0) * TICK_MS;
  }

  /** The sound was away for a moment (the audio window had to start again). */
  soundGap(from) {
    this.chat.gap({ from, to: this.now(), lostMs: this.now() - from });
  }

  quietMs() {
    return Math.min(this.sources.mic.quietMs(), this.sources.sys.quietMs());
  }

  tick() {
    // Words that wait for being cut are still words being spoken: no turn ends over them.
    if (this.running && !this.cutting.length) this.chat.tick(this.now(), this.quietMs());
    // By ticks, not by the clock: a Mac that slept has a long pause, and no fault.
    if (this.running && ++this.silentTicks === SILENT_TICKS && this.onSilent) this.onSilent();
    this.readNext();
    if (this.dirty && this.now() - (this.savedAt || 0) >= SAVE_MS) this.save();
  }

  // ---------------------------------------------------------------- words

  live(p) {
    /** The words after the lines that wait for being cut. */
    this.tail = p && p.text ? p : null;
    if (!this.cutting.length) return this.chat.live(p, this.now());
    const waiting = this.cutting.map((c) => c.line.text).join(' ');
    this.chat.live({ tr: '', voice: '', source: '', lang: this.cutting[0].line.lang, ...(p || {}), text: p && p.text ? waiting + ' ' + p.text : waiting }, this.now());
  }

  line(l) {
    const { mode, mine, theirs } = this.settings;
    const several = (l.whole || l.langGuessed) && mode === 'talk' && mine !== theirs && (realWords(l.text) >= 3 || l.partOf > 1);
    if (!several && !this.cutting.length) return this.place(l);
    const c = { line: l, ready: !several };
    this.cutting.push(c);
    this.live(null);
    if (!several) return;
    const before = this.chat.items.filter((i) => i.kind === 'line' && !i.reaction).slice(-3);
    this.text
      .pieces(l.text, mine, theirs, before.map((i) => i.text))
      .then((r) => {
        c.pieces = r.pieces;
        this.slower(r.by);
      })
      .catch((ex) => this.log('pieces: ' + ex.message + '; the line stays whole')) // Its translation then says what's wrong.
      .then(() => {
        c.ready = true;
        this.placeCut();
      });
  }

  /** Lines whose pieces are there, in the order they were said. must: also the ones still waiting, whole. */
  placeCut(must = false) {
    let placed = false;
    while (this.cutting.length && (this.cutting[0].ready || must)) {
      const { line, pieces } = this.cutting.shift();
      placed = true;
      if (!pieces) {
        this.place(line);
        continue;
      }
      const all = pieces.reduce((n, p) => n + p.text.length, 0);
      let at = 0;
      for (const p of pieces) {
        const from = at / all;
        at += p.text.length;
        const source = line.source && line.partOf ? line.source : this.both ? this.sources.part(line.startMs, line.endMs, from, at / all) : '';
        this.place({ ...line, ...p, source, trLang: p.tr ? (p.lang === this.settings.mine ? this.settings.theirs : this.settings.mine) : '' });
      }
    }
    // The words said since are still there: placing a line took them off the screen.
    if (placed && (this.cutting.length || this.tail)) this.live(this.tail);
  }

  async cutAll() {
    const from = this.now();
    while (this.cutting.some((c) => !c.ready) && this.now() - from < PIECES_MS) await new Promise((r) => setTimeout(r, 50));
    this.placeCut(true);
  }

  place(l) {
    const n = this.now();
    // When it was said, by the clock.
    const when = (ms) => (l.endMs ? n - Math.max(0, this.speech.heard - ms) : n);
    this.last = this.chat.line({ ...l, at: when(l.startMs), from: when(l.startMs), to: when(l.endMs) }, n) || null;
  }

  /** More of the last line's translation. */
  more(tr, lang) {
    const l = this.last;
    if (!l || !l.to || this.byModel.has(l.id)) return;
    this.chat.translated(l.id, (l.tr ? l.tr + tr : tr).trim(), { lang });
  }

  heard(what, a, b) {
    switch (what) {
      case 'changed':
        this.dirty = true;
        return this.onChange();
      case 'finish':
        return this.speech.finish();
      case 'translate':
        if (this.settings.service !== 'soniox') return this.translate(a);
        return void this.later(() => !a.tr && this.translate(a), WAIT_TRANSLATION_MS);
      case 'turnEnd':
        if (this.settings.read) this.toRead(a, b);
        return void this.assist();
      case 'pause':
        return this.settings.read ? undefined : void this.assist(true);
      case 'cutIn':
        return this.cutIn(a.group);
    }
  }

  async translate(l) {
    if (l.busy) return;
    l.busy = true;
    this.byModel.add(l.id);
    l.state = 'waiting';
    this.chat.touch(l);
    this.onChange();
    const lines = this.chat.items.filter((i) => i.kind === 'line' && i.id < l.id && !i.reaction).slice(-3);
    try {
      const r = await this.text.translate(l.text, l.lang, l.to, lines.map((i) => i.text));
      this.chat.translated(l.id, r.text, { lang: l.to });
      this.slower(r.by);
      this.solved('translate');
    } catch (ex) {
      this.log('translate: ' + ex.message);
      this.chat.translated(l.id, '', { failed: true });
      this.problem('translate', 'A line couldn’t be translated: ' + ex.message);
    } finally {
      l.busy = false;
      if (this.state === 'over') this.save(true); // Tried again after the end.
    }
  }

  /** The fast model failed (why) and the careful one did it; '': the fast one did. */
  slower(why) {
    if (!why) return this.solved('careful');
    this.log('translate: the fast model failed (' + why + '), the careful one did it');
    this.problem('careful', 'The fast translation model doesn’t answer; a slower one translates meanwhile.');
  }

  /** Try again on a line that couldn't be translated. */
  retryLine(id) {
    const l = this.chat.byId(id);
    if (l && l.state === 'failed') this.translate(l);
  }

  // ---------------------------------------------------------------- problems, said once until they're over

  problem(id, text) {
    const p = this.problems.find((x) => x.id === id);
    if (p) p.text = text;
    else this.problems.push({ id, text });
    this.onChange();
  }

  solved(id) {
    const n = this.problems.length;
    this.problems = this.problems.filter((p) => p.id !== id);
    if (n !== this.problems.length) this.onChange();
  }

  // ---------------------------------------------------------------- the helper and the teacher

  /** open: also the words of the sentence going on (somebody paused in it). */
  async assist(open = false) {
    const role = this.settings.role;
    if (!role || this.settings.mode !== 'talk') return;
    // One question at a time: the next is put together when this one's note is there, else it says the same again.
    if (this.assisting) return void (this.askNext = { open });
    const q = question([...this.chat.items, ...this.chat.heldNotes], this.askedLine, open ? this.chat.partial : null);
    if (!q.fresh.trim() || q.fresh === this.askedText) return;
    this.assisting = true;
    const { mine, theirs } = this.settings;
    let answered = false;
    try {
      const n = (await this.text.decide(role, q.recent, mine, theirs)) && (await this.text.note(role, q.all, q.fresh, mine, theirs));
      answered = true;
      if (n && this.settings.role === role && !this.over) this.addNote(n, q.after);
    } catch (ex) {
      this.log('notes: ' + ex.message);
      // Once more at once, with the same lines. Only a second miss in a row is said.
      this.noteMisses = (this.noteMisses || 0) + 1;
      if (this.noteMisses === 1) this.askNext = this.askNext || { open };
      else this.problem('notes', `The ${role} can’t answer right now: ${ex.message}`);
    }
    if (answered) {
      this.askedLine = q.after;
      this.askedText = q.fresh;
      this.noteMisses = 0;
      this.solved('notes'); // Also when there was nothing to add.
    }
    this.assisting = false;
    this.onChange();
    const next = this.askNext;
    this.askNext = null;
    if (next && !this.over) return this.assist(next.open);
  }

  addNote(n, after) {
    const { mine, theirs, system, read, muted } = this.settings;
    // On a call nobody but you sees this window.
    const item = this.chat.note(system ? { ...n, theirs: '' } : n, this.now());
    if (!item) return this.log('a note about the same thing again, not shown');
    const since = this.chat.items.some((i) => i.kind === 'line' && i.id > after) || !!this.chat.partial;
    if (!read || muted || since) return;
    if (n.better) return void this.read.push({ note: true, items: [item], text: n.better, lang: n.betterLang });
    // On a call for you alone; in the room for whoever it's meant for.
    const whom = system ? ['mine'] : n.for === 'both' || !n.for ? ['mine', 'theirs'] : [n.for];
    for (const w of whom) if (n[w]) this.read.push({ note: true, items: [item], text: n[w], lang: w === 'mine' ? mine : theirs });
  }

  // ---------------------------------------------------------------- reading aloud

  isOwn(text, from, to) {
    this.said = (this.said || []).slice(-OWN_READINGS);
    return this.said.some((s) => to >= s.from && from <= s.until + OWN_AFTER_MS && shareOf(text, s.text) >= OWN_SHARE);
  }

  /** A turn is over: its translation is read once all of it is there. */
  toRead(turn, why) {
    const all = this.chat.items.filter((i) => i.kind === 'line' && i.group === turn.group);
    const main = all.filter((i) => !i.reaction);
    const lines = (main.length ? main : all).filter((i) => i.read !== 'done' && i.read !== 'stopped');
    // On a call only what the other person said, for you: nobody there hears this Mac.
    const mine = lines.filter((i) => i.to && (!this.settings.system || i.to === this.settings.mine));
    if (!mine.length || why === 'closed') return;
    if (why === 'other') return this.mark(mine, 'other');
    if (this.settings.muted || !this.running) return this.mark(mine, this.running ? 'muted' : 'paused');
    this.read = this.read.filter((r) => r.group !== turn.group);
    this.read.push({ group: turn.group, items: mine });
    this.readNext();
  }

  mark(items, read) {
    for (const i of items) i.read = read;
    this.chat.emit('changed');
  }

  readNext() {
    if (this.reading || !this.read.length || !this.say) return;
    const r = this.read[0];
    if (!r.note && r.items.some((i) => i.state === 'waiting')) return;
    this.read.shift();
    const text = r.text || r.items.map((i) => i.tr).filter(Boolean).join(' ');
    if (!text) return;
    this.mark(r.items, 'now');
    const said = { text, from: this.now(), until: Infinity };
    (this.said = this.said || []).push(said);
    r.said = said;
    this.reading = r;
    const over = (played, problem) => {
      said.until = this.now();
      if (this.reading !== r) return;
      this.reading = null;
      this.mark(r.items, played ? 'done' : 'failed');
      if (problem) this.problem('voice', problem);
      this.readNext();
    };
    r.playing = this.say(text, { lang: r.lang || r.items[0].to, ended: over, fellBack: (why) => this.problem('voice', 'The chosen voice doesn’t answer (' + why + '); the Mac’s own voice reads.') });
  }

  /** Somebody speaks: reading stops at once, and what waits is dropped. */
  cutIn(group) {
    const r = this.reading;
    const drop = this.read.splice(0);
    if (r) {
      this.reading = null;
      r.said.until = this.now();
      r.playing.stop();
    }
    for (const x of [r, ...drop].filter(Boolean)) {
      // The same person going on: it's read again together with the new words.
      this.mark(x.items, x.group && x.group === group ? 'cut' : 'stopped');
    }
  }

  // ---------------------------------------------------------------- the connection

  connection(state, detail) {
    if (this.over) {
      // Ending: only the last words are still on their way.
      this.detail = detail;
      return this.onChange();
    }
    this.state = state;
    this.detail = detail;
    if (state === 'reconnecting' && !this.chat.offline) this.chat.away(true, this.now());
    if (state === 'listening' && this.chat.offline) this.chat.away(false, this.now());
    if (detail.error) this.log(`speech: ${state}: ${detail.error.message}${detail.error.said ? ' [' + detail.error.said + ']' : ''}`);
    if (state === 'refused') {
      this.stopClock();
      this.running = false;
      this.chat.endTurn('paused');
      this.onStopped && this.onStopped();
    }
    this.dirty = true;
    this.onChange();
  }

  stopClock() {
    if (this.since) this.record.recordedMs += this.now() - this.since;
    this.since = 0;
  }

  pause() {
    if (!this.running) return this.pausing || Promise.resolve();
    return (this.pausing = this.pauseNow().finally(() => (this.pausing = null)));
  }

  async pauseNow() {
    this.running = false;
    this.stopClock();
    this.state = 'pausing';
    this.cutIn(0);
    this.onChange();
    await this.speech.pause();
    await this.cutAll();
    // Words the lost connection didn't finish are heard again after Resume; until then they stay.
    if (!this.speech.unheard()) this.chat.keep(this.now());
    this.chat.endTurn('paused');
    this.save(true);
    this.onChange();
  }

  async resume() {
    await this.pausing;
    if (this.running || this.over) return;
    this.running = true;
    this.silentTicks = 0;
    this.since = this.now();
    this.speech.resume();
  }

  /** Changes while it runs; other languages take a new connection. */
  change(patch) {
    const s = this.settings;
    const langs = ['mine', 'theirs'].some((k) => k in patch && patch[k] !== s[k]);
    Object.assign(s, patch);
    if ('silenceMs' in patch) this.chat.silenceMs = s.silenceMs;
    if (!s.read || s.muted) this.cutIn(0);
    if (langs) {
      this.chat.endTurn('other');
      Object.assign(this.chat, { mine: s.mine, theirs: s.mode === 'talk' ? s.theirs : '', voices: new Map() });
      Object.assign(this.record, { mine: s.mine, theirs: s.theirs });
      this.speech.reconfigure(this.config());
    }
    this.onChange();
  }

  /** The end: the last words are waited for, then it's saved. Asked again, it's the same end. */
  finish() {
    return (this.finishing = this.finishing || this.finishNow());
  }

  async finishNow() {
    this.over = true;
    this.cutIn(0);
    this.state = 'ending';
    this.stopClock();
    this.running = false;
    this.onChange();
    await this.speech.close();
    await this.cutAll();
    this.chat.close(this.now());
    if (this.missing) this.chat.gap(this.missing);
    clearInterval(this.timer);
    this.save(true); // First as it is now.
    try {
      if (this.recorder) this.recorder.end();
    } catch (ex) {
      this.problem('recorder', "The end of the sound couldn't be kept: " + ex.message);
    }
    // Lines still without a translation: given a moment, so the saved conversation has them.
    for (let i = 0; i < 20 && this.chat.items.some((x) => x.kind === 'line' && x.state === 'waiting'); i++) await new Promise((r) => setTimeout(r, 250));
    this.state = 'over';
    this.save(true);
    this.onChange();
    return this.record;
  }

  // ---------------------------------------------------------------- what is kept and shown

  turns() {
    const out = this.chat.items.map((i) => {
      if (i.kind === 'note') return { kind: 'note', speaker: '', text: i.better ? `${i.said} → ${i.better}` : i.mine, said: i.said, better: i.better, mine: i.mine, theirs: i.theirs, for: i.for, greeting: i.greeting || undefined, at: i.at };
      if (i.kind === 'gap') return { kind: 'gap', speaker: '', text: '', at: i.at, to: i.to, lostMs: i.lostMs };
      const { kind, busy, turn, ended, ...rest } = i;
      return { speaker: '', ...rest };
    });
    const p = this.chat.partial;
    // Also the words just being spoken: a crash loses none of it.
    if (p && p.text) out.push({ speaker: '', who: p.who, lang: p.lang, text: p.text, tr: p.tr, group: p.joins || -1, at: this.now() });
    return out;
  }

  save(must = false) {
    const t = this.record;
    t.endedAt = this.now();
    this.savedAt = this.now();
    this.dirty = false;
    try {
      this.store.save({ ...t, recordedMs: t.recordedMs + (this.since ? this.now() - this.since : 0), turns: this.turns() });
      this.solved('save');
    } catch (ex) {
      this.log('conversation not saved: ' + ex.message);
      this.problem('save', 'This conversation can’t be saved right now: ' + ex.message);
      this.dirty = !must;
    }
  }

  /** What the windows show. since: only items from there on (the rest they have). */
  snapshot(since = 0) {
    const { items, partial, speakingSince } = this.chat;
    const from = Math.min(since, items.length);
    return {
      id: this.record.id,
      settings: this.settings,
      state: this.state,
      running: !!this.running,
      attempt: this.detail.attempt || 0,
      error: this.detail.error ? { message: this.detail.error.message, code: this.detail.error.code || '' } : null,
      problems: this.problems,
      startedAt: this.record.startedAt,
      recordedMs: this.record.recordedMs + (this.since ? this.now() - this.since : 0),
      listenedMs: this.speech.openMs + (this.speech.socket ? this.now() - this.speech.openedAt : 0),
      cost: this.text ? this.text.cost : 0,
      reading: !!this.reading,
      assisting: !!this.assisting,
      /** Speech kept that isn't written down yet; while the service writes along, that's nothing to say. */
      unheardMs: this.speech.socket && !this.speech.late ? 0 : this.speech.open(),
      openTurn: this.chat.turn ? this.chat.turn.group : 0,
      from,
      items: items.slice(from),
      partial,
      speaking: !!speakingSince && !partial,
    };
  }
}

module.exports = { Translator, mixed };
