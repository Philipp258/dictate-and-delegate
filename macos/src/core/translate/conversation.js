'use strict';
// A conversation as it is shown and kept: lines, whose they are, and turns. It hears what the
// speech service finished and how long it has been quiet, and says what follows (emit): a turn
// ended, a line needs a translation, somebody cut in. No network and no clock of its own, so the
// phone and the Mac are held to the same cases (docs/translator-behaviour.md; the numbers in
// the comments are its rules).

const { isReaction, realWords, plain } = require('./words');

/** A voice is a person once it said this many words, this share of them in one language (rule 7). */
const VOICE_WORDS = 8,
  VOICE_SHARE = 0.85;
/** Asked to finish the words going on, the service gets this long; then the turn ends anyway (rule 1). */
const FINISH_MS = 2000;
/** Words that stopped changing, although something keeps making noise: the turn ends this much later (rule 4). */
const STUCK_MS = 3000;
/** A bubble this long isn't added to: a new one begins (rule 5). */
const BUBBLE_CHARS = 400;
/** No new words for this long: a pause (rule 19). */
const PAUSE_MS = 1000;

class Conversation {
  /**
   * mode "talk" or "listen"; mine, theirs: language codes; silenceMs: the pause that ends a turn.
   * emit(what, …): "changed" · "turnEnd", turn, why · "finish" (ask the service for the last words) ·
   * "translate", line · "cutIn", { same } (2 words of somebody: reading stops) · "pause".
   */
  constructor({ mode = 'talk', mine, theirs = '', silenceMs = 2000, emit = () => {}, own = () => false }) {
    /** own(text, from, to): is this the app's own voice, heard then? */
    Object.assign(this, { mode, mine, theirs: mode === 'talk' ? theirs : '', silenceMs, emit, own });
    /** What is shown, in order: { kind: "line" | "note" | "gap", … }. */
    this.items = [];
    this.partial = null;
    this.turn = null;
    this.turns = 0;
    this.lines = 0;
    this.voices = new Map();
    this.lastChange = 0;
    this.lastFinal = 0;
    this.pauseSaid = true;
    this.finishing = 0;
    this.speakingSince = 0;
    this.heldNotes = [];
    /** The oldest item changed since somebody looked (changedFrom()). */
    this.touched = Infinity;
  }

  get talk() {
    return this.mode === 'talk';
  }

  // ---------------------------------------------------------------- who

  /** Whose words: { who: "me" | "them" | "unsure" | "src", sure }. source: what the loudness of the Mac's two sources says. */
  whose({ source = '', voice = '', lang = '' }) {
    if (!this.talk) return { who: 'src', sure: true };
    if (source) return { who: source, sure: true };
    if (voice) {
      const v = this.voices.get(voice);
      // One language on both sides says nothing: the first voice is you, any other the partner.
      if (this.mine === this.theirs && !(v && v.who)) return { who: !this.firstVoice || this.firstVoice === voice ? 'me' : 'them', sure: true };
      return v && v.who ? { who: v.who, sure: true } : { who: 'unsure', sure: false };
    }
    if (this.mine !== this.theirs) {
      if (lang === this.mine) return { who: 'me', sure: false };
      if (lang === this.theirs) return { who: 'them', sure: false };
    }
    // In neither language: whoever has the turn, else whoever spoke last.
    if (this.turn && this.turn.who !== 'unsure') return { who: this.turn.who, sure: false };
    for (let i = this.items.length - 1; i >= 0; i--) if (this.items[i].kind === 'line' && this.items[i].who !== 'unsure') return { who: this.items[i].who, sure: false };
    return { who: 'them', sure: false };
  }

  /** Counts a voice's words by language and by source, until it's clear whose it is. */
  learn({ voice, lang, source, text }) {
    if (!voice || !this.talk) return;
    if (!this.firstVoice) this.firstVoice = voice;
    let v = this.voices.get(voice);
    if (!v) this.voices.set(voice, (v = { who: '', langs: {}, sources: {} }));
    const n = realWords(text);
    if (v.who || n < 3) return;
    if (source) v.sources[source] = (v.sources[source] || 0) + n;
    else if (lang === this.mine || lang === this.theirs) v.langs[lang] = (v.langs[lang] || 0) + n;
    const clear = (counts) => {
      const all = Object.values(counts).reduce((a, b) => a + b, 0);
      const best = Object.keys(counts).sort((a, b) => counts[b] - counts[a])[0];
      return best && counts[best] >= VOICE_WORDS && counts[best] / all >= VOICE_SHARE ? best : '';
    };
    const lang1 = this.mine === this.theirs ? '' : clear(v.langs);
    const who = clear(v.sources) || (lang1 ? (lang1 === this.mine ? 'me' : 'them') : '');
    if (!who) return;
    // The other person can't be this one too (voices are numbered anew with each connection).
    const connection = voice.split('.')[0];
    for (const [k, x] of this.voices) if (k !== voice && x.who === who && k.split('.')[0] === connection) return;
    v.who = who;
    for (const it of this.items) if (it.kind === 'line' && it.voice === voice && it.who === 'unsure') {
        it.who = who;
        this.touch(it);
      }
    if (this.turn && this.turn.voice === voice) this.turn.who = who;
  }

  /** The same person as in the turn? By person when both are known, else by voice, else by language. */
  same(turn, x) {
    const known = (w) => w === 'me' || w === 'them';
    if (x.sure && turn.sure && known(x.who) && known(turn.who)) return x.who === turn.who;
    if (x.voice && turn.voice) return x.voice === turn.voice;
    const pair = [this.mine, this.theirs];
    if (pair.includes(x.lang) && pair.includes(turn.lang)) return x.lang === turn.lang;
    return true;
  }

  // ---------------------------------------------------------------- words

  /** Words still being spoken: { text, tr, lang, voice, source }, or no text: they're over. */
  live(p, now) {
    if (!p || !p.text) {
      if (!this.partial) return;
      this.partial = null;
      this.releaseNotes();
      return this.emit('changed');
    }
    if (this.own(p.text, now, now)) return; // The app's own voice.
    const w = this.whose(p);
    const x = { ...p, ...w };
    const apart = !!this.turn && !this.same(this.turn, x);
    const aside = apart && this.aside(x);
    if (!this.partial || this.partial.text !== p.text) {
      this.lastChange = now;
      this.pauseSaid = false;
    }
    this.speakingSince = 0;
    this.partial = { text: p.text, tr: p.tr || '', lang: p.lang || '', voice: p.voice || '', who: w.who, reaction: aside, joins: !apart || aside ? (this.turn ? this.turn.group : this.goesOn(x)) : 0 };
    if (!aside && realWords(p.text) >= 2) this.emit('cutIn', { group: this.partial.joins });
    this.emit('changed');
  }

  /**
   * A finished line: { text, lang, voice, source, tr, trLang, startMs, endMs }. Returns the line, or
   * null when it was the app's own voice.
   */
  line(l, now) {
    this.partial = null;
    this.speakingSince = 0;
    if (this.own(l.text, l.from || now, l.to || now)) {
      this.releaseNotes();
      this.emit('changed');
      return null;
    }
    this.learn(l);
    const w = this.whose(l);
    const x = { ...l, ...w };
    let reaction = false;
    if (this.talk && this.turn && !this.same(this.turn, x)) {
      if (this.aside(x)) reaction = true;
      else this.endTurn('other');
    }
    if (this.talk && !this.turn) {
      const id = ++this.turns;
      this.turn = { id, group: this.goesOn(x) || id, who: w.who, sure: w.sure, voice: l.voice || '', lang: l.lang || '', ids: [], reactionsOnly: false };
    }
    const to = this.target(l.lang, w.who);
    const item = {
      kind: 'line',
      id: ++this.lines,
      turn: this.turn ? this.turn.id : 0,
      group: this.turn ? this.turn.group : 0,
      who: w.who,
      voice: l.voice || '',
      lang: l.lang || '',
      text: l.text,
      to: to || '',
      tr: to ? l.tr || '' : '',
      trLang: l.trLang || to || '',
      /** "none" (nothing to translate), "waiting", "done" or "failed". */
      state: !to ? 'none' : l.tr ? 'done' : 'waiting',
      reaction,
      at: l.at || now,
    };
    if (this.turn) {
      this.turn.ids.push(item.id);
      if (!this.turn.lang) this.turn.lang = item.lang;
      if (!this.turn.sure && w.sure && !reaction) Object.assign(this.turn, { who: w.who, sure: true });
    }
    this.items.push(item);
    this.releaseNotes();
    this.lastFinal = now;
    if (item.state === 'waiting') this.emit('translate', item);
    this.emit('changed');
    if (this.finishing) {
      this.finishing = 0;
      this.endTurn('silence');
    }
    return item;
  }

  /** Which language a line goes into, '' when there's nothing to translate (rule 9: the language decides, not the voice). */
  target(lang, who) {
    if (!this.talk) return lang === this.mine ? '' : this.mine;
    if (this.mine === this.theirs) return '';
    if (lang === this.mine) return this.theirs;
    if (lang === this.theirs) return this.mine;
    return who === 'me' ? this.theirs : this.mine;
  }

  /** A line's translation, or more of it; '' and failed: it couldn't be translated. */
  translated(id, tr, { lang = '', failed = false } = {}) {
    const l = this.byId(id);
    if (!l) return null;
    if (failed) l.state = l.tr ? 'done' : 'failed';
    else {
      l.tr = tr;
      if (lang) l.trLang = lang;
      l.state = 'done';
    }
    this.touch(l);
    this.emit('changed');
    return l;
  }

  touch(item) {
    this.touched = Math.min(this.touched, this.items.lastIndexOf(item));
  }

  /** From which item on something changed since the last time; Infinity: only new ones. */
  changedFrom() {
    const from = this.touched;
    this.touched = Infinity;
    return from;
  }

  byId(id) {
    for (let i = this.items.length - 1; i >= 0; i--) if (this.items[i].kind === 'line' && this.items[i].id === id) return this.items[i];
    return null;
  }

  // ---------------------------------------------------------------- turns

  /** The bubble this person's words go on in after their turn ended by silence (rule 5); 0: a new one. */
  goesOn(x) {
    const last = [...this.items].reverse().find((i) => i.kind === 'line' && !i.reaction);
    if (!last || last.ended !== 'silence') return 0;
    if (this.items.reduce((n, i) => (i.group === last.group ? n + i.text.length : n), 0) > BUBBLE_CHARS) return 0;
    const lastOf = { who: last.who, sure: last.who !== 'unsure', voice: last.voice, lang: last.lang };
    if (!x.voice && !x.sure && !(x.lang && x.lang === last.lang)) return 0;
    return this.same(lastOf, x) ? last.group : 0;
  }

  /** Too little to take the floor: a reaction, or one word of somebody who isn't known yet (rules 2 and 3). */
  aside(x) {
    return isReaction(x.text) || (realWords(x.text) < 2 && !x.sure);
  }

  /** The connection is away: no turn ends until it's back, and quiet counts from then on (rule 27). */
  away(on, now) {
    this.offline = on;
    this.backAt = now;
    this.finishing = 0;
  }

  endTurn(why) {
    const t = this.turn;
    if (!t) return;
    this.turn = null;
    this.finishing = 0;
    for (const i of this.items.slice(-60)) if (i.kind === 'line' && i.turn === t.id) i.ended = why;
    this.emit('turnEnd', t, why);
    this.emit('changed');
  }

  /** The lines of a turn. */
  linesOf(turnId) {
    return this.items.filter((i) => i.kind === 'line' && i.turn === turnId);
  }

  /** Time passes: how long the sound has been quiet (ms). */
  tick(now, quietMs) {
    if (this.speakingSince && now - this.speakingSince > 4000) {
      this.speakingSince = 0; // A voice, but no words within 4 s.
      this.emit('changed');
    }
    if (this.partial && !this.pauseSaid && now - this.lastChange >= PAUSE_MS) {
      this.pauseSaid = true;
      this.emit('pause');
    }
    if (!this.talk || this.offline) return;
    if (this.backAt) quietMs = Math.min(quietMs, now - this.backAt);
    if (this.finishing && now - this.finishing > FINISH_MS) {
      this.finishing = 0;
      this.live(null, now);
      return this.endTurn('silence');
    }
    if (!this.finishing && quietMs >= this.silenceMs && (this.turn || this.partial)) {
      if (!this.partial) return this.endTurn('silence');
      if (now - (this.askedAt || -1e9) > 3000) {
        this.finishing = this.askedAt = now;
        this.emit('finish');
      }
      return;
    }
    if (this.turn && !this.partial && now - Math.max(this.lastFinal, this.lastChange, this.backAt || 0) > this.silenceMs + STUCK_MS) this.endTurn('silence');
  }

  /** The service finished without words (a filler, noise). */
  nothing(now) {
    if (this.partial) this.live(null, now);
    if (this.finishing) {
      this.finishing = 0;
      this.endTurn('silence');
    }
  }

  /** Somebody began to speak; the words come a moment later (rule 25). */
  voiceBegan(now) {
    if (!this.talk || this.partial) return;
    this.speakingSince = now;
    this.emit('changed');
  }

  // ---------------------------------------------------------------- beside the lines

  /** A note of the helper or teacher: after the sentence being spoken, never above it (rule 21). */
  note(n, now) {
    if (this.known(n)) return null;
    const item = { kind: 'note', said: n.said || '', better: n.better || '', betterLang: n.betterLang || '', mine: n.mine, theirs: n.theirs || '', for: n.for || 'both', greeting: !!n.greeting, at: now };
    if (this.partial) this.heldNotes.push(item);
    else this.items.push(item);
    this.emit('changed');
    return item;
  }

  /** The same thing was said before: the same better words, or, without any, about the same words. */
  known({ said = '', better = '' }) {
    const bare = (s) => ' ' + plain(s).join(' ') + ' ';
    return [...this.items, ...this.heldNotes].some((i) => {
      if (i.kind !== 'note') return false;
      if (better && i.better && (bare(i.better).includes(bare(better)) || bare(better).includes(bare(i.better)))) return true;
      return !!said && !!i.said && bare(i.said) === bare(said);
    });
  }

  releaseNotes() {
    this.items.push(...this.heldNotes.splice(0));
  }

  /** The connection was away (rule 27). lostMs: speech that couldn't be kept. */
  gap({ from, to, lostMs = 0, paused = false }) {
    this.items.push({ kind: 'gap', at: from, to, lostMs, paused });
    this.emit('changed');
  }

  /** Words still being spoken become a line as they are: nobody finishes them any more. */
  keep(now) {
    const p = this.partial;
    if (p && p.text) this.line({ text: p.text, tr: p.tr, lang: p.lang, voice: p.voice, source: p.who === 'me' || p.who === 'them' ? p.who : '' }, now);
  }

  /** Everything is over: words still being spoken are kept, an open turn ends. */
  close(now) {
    this.keep(now);
    this.releaseNotes();
    this.endTurn('closed');
  }
}

module.exports = { Conversation, PAUSE_MS, FINISH_MS };
