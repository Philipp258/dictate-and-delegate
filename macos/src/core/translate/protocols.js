'use strict';
// What the speech services say, turned into the same few events: words still changing (live), a
// finished line (line), more of the last line's translation (more). No network here: LiveSpeech
// (live-speech.js) has the connection and the sound.
//
// Both write into a Pieces: the words of the line going on, with their times, voice and language.

const { language, realWords, isReaction } = require('./words');

/**
 * Cuts a line where another person or voice begins, when both sides have at least 2 real words or
 * are a reaction (another single word is too little to tell; rule 10a). words: { text, start, end, voice, lang }; who(from, to): what
 * the Mac's two sources say ("me", "them", "").
 */
function runs(words, who) {
  const out = [];
  for (const w of words) {
    const source = w.end > w.start ? who(w.start - 40, w.end + 40) : '';
    const last = out[out.length - 1];
    const other = last && ((source && last.source && source !== last.source) || (!(source && source === last.source) && w.voice && last.voice && w.voice !== last.voice));
    if (last && !other) {
      last.words.push(w);
      if (!last.source) last.source = source;
      if (!last.voice) last.voice = w.voice;
    } else out.push({ words: [w], source, voice: w.voice });
  }
  const text = (r) => r.words.map((w) => w.text).join('');
  for (let i = 0; out.length > 1 && i < out.length; ) {
    if (realWords(text(out[i])) >= 2 || isReaction(text(out[i]))) {
      i++;
      continue;
    }
    if (i > 0) out[i - 1].words.push(...out.splice(i, 1)[0].words);
    else out[1].words.unshift(...out.splice(0, 1)[0].words);
    i = Math.max(0, i - 1);
  }
  // Two neighbours that are the same after all (a word between them was put to one side).
  for (let i = 1; i < out.length; ) {
    const a = out[i - 1],
      b = out[i];
    if ((a.source && a.source === b.source) || (!a.source && !b.source && a.voice === b.voice)) a.words.push(...out.splice(i, 1)[0].words);
    else i++;
  }
  return out.map((r) => {
    const start = r.words[0].start,
      end = r.words[r.words.length - 1].end;
    return { text: text(r).trim(), start, end, voice: most(r.words, 'voice'), lang: most(r.words, 'lang'), source: who(start, end) };
  });
}

/** The value most of the text has. */
function most(words, key) {
  const counts = {};
  for (const w of words) if (w[key]) counts[w[key]] = (counts[w[key]] || 0) + w.text.length;
  return Object.keys(counts).sort((a, b) => counts[b] - counts[a])[0] || '';
}

/** Shares a line's translation out to its runs: by the language it was translated from, else in proportion, at a mark. */
function shareTranslation(parts, tr) {
  const whole = tr.map((t) => t.text).join('').trim();
  if (parts.length === 1) return [whole];
  const langs = new Set(parts.map((p) => p.lang));
  if (langs.size === parts.length && tr.every((t) => !t.from || langs.has(t.from)) && tr.some((t) => t.from))
    return parts.map((p) => tr.filter((t) => t.from === p.lang).map((t) => t.text).join('').trim());
  const total = parts.reduce((n, p) => n + p.text.length, 0) || 1;
  const out = [];
  let at = 0,
    said = 0;
  parts.forEach((p, i) => {
    said += p.text.length;
    if (i === parts.length - 1) return out.push(whole.slice(at).trim());
    const want = (said / total) * whole.length;
    let best = -1,
      score = Infinity;
    for (const m of whole.matchAll(/\s/g)) {
      if (m.index <= at) continue;
      const mark = /[.!?…]/.test(whole[m.index - 1]) ? 0.25 : /[,;:]/.test(whole[m.index - 1]) ? 0.1 : 0;
      const s = Math.abs(m.index - want) / whole.length - mark;
      if (s < score) [best, score] = [m.index, s];
    }
    if (best < 0) best = whole.length;
    out.push(whole.slice(at, best).trim());
    at = best;
  });
  return out;
}

/** Soniox tokens may be parts of words; a new word starts with a space. */
class Soniox {
  /** emit: { live(p), line(l), more(tr, lang), nothing() }; who(from, to) in the connection's own time. */
  constructor(emit, who = () => '', voices = true) {
    Object.assign(this, { emit, who, voices });
    this.translates = true;
    this.reset();
    this.after = false;
  }

  reset() {
    this.words = [];
    this.tr = [];
  }

  /**
   * A line of what is final so far (the connection broke). The rest is heard again, and stays shown
   * until then; all: it isn't, so what is shown becomes a line too.
   */
  cut(all = false) {
    if (all) this.words.push(...(this.rest || []).splice(0));
    const rest = this.rest || [];
    if (this.words.some((w) => w.text.trim())) {
      this.finish(true);
      const text = rest.map((w) => w.text).join('').trim();
      if (text) this.emit.live({ text, tr: '', lang: most(rest, 'lang'), voice: most(rest, 'voice'), source: this.who(rest[0].start, rest[rest.length - 1].end) });
    }
    this.rest = [];
    this.reset();
    this.after = false;
  }

  static config({ mode, mine, theirs, silenceMs, translate = true, voices = mode === 'talk' }) {
    const c = {
      model: 'stt-rt-v6',
      audio_format: 'pcm_s16le',
      sample_rate: 16000,
      num_channels: 1,
      enable_language_identification: true,
      enable_endpoint_detection: true,
    };
    const hints = [...new Set([mine, theirs].filter(Boolean))];
    if (mode === 'talk' && hints.length) c.language_hints = hints;
    if (voices) c.enable_speaker_diarization = true;
    if (mode === 'talk') c.max_endpoint_delay_ms = Math.min(3000, Math.max(500, silenceMs));
    if (translate && mode === 'talk' && mine !== theirs) c.translation = { type: 'two_way', language_a: mine, language_b: theirs };
    if (translate && mode === 'listen') c.translation = { type: 'one_way', target_language: mine };
    return c;
  }

  message(m) {
    const live = [],
      liveTr = [];
    let ended = false;
    for (const t of Array.isArray(m.tokens) ? m.tokens : []) {
      const text = String(t.text || '');
      if (text === '<end>' || text === '<fin>') {
        ended = true;
        if (this.words.length) this.finish();
        else this.emit.nothing();
        this.after = true;
        continue;
      }
      if (t.translation_status === 'translation') {
        const piece = { text, lang: language(t.language), from: language(t.source_language) };
        if (!t.is_final) liveTr.push(piece);
        // The rest of the last line's translation, after its end.
        else if (this.after && !this.words.length) this.emit.more(text, piece.lang);
        else this.tr.push(piece);
        continue;
      }
      const w = { text, start: t.start_ms || 0, end: t.end_ms || t.start_ms || 0, voice: this.voices && t.speaker ? String(t.speaker) : '', lang: language(t.language) };
      if (t.is_final) this.words.push(w);
      else live.push(w);
    }
    this.rest = live;
    const all = [...this.words, ...live];
    if (all.some((w) => w.text.trim())) {
      const tr = [...this.tr, ...liveTr];
      const tail = all.slice(-12); // Who speaks right now, not who began the line.
      this.emit.live({
        text: all.map((w) => w.text).join('').trim(),
        tr: tr.map((t) => t.text).join('').trim(),
        lang: most(all, 'lang'),
        voice: most(tail, 'voice'),
        source: this.who(tail[0].start, tail[tail.length - 1].end),
        endMs: all[all.length - 1].end,
      });
    } else if (!ended && this.showed) this.emit.live(null);
    this.showed = all.length > 0;
  }

  finish(broken = false) {
    const words = this.words.filter((w, i, a) => w.text.trim() || (i > 0 && i < a.length - 1));
    const tr = this.tr;
    this.reset();
    this.showed = false;
    if (!words.length) return this.emit.nothing();
    const parts = runs(words, this.who);
    // Cut off by a break: its translation may be half; the text model does the whole line.
    const shares = broken ? parts.map(() => '') : shareTranslation(parts, tr);
    parts.forEach((p, i) => this.emit.line({ text: p.text, lang: p.lang, voice: p.voice, source: p.source, tr: shares[i], trLang: shares[i] ? most(tr, 'lang') : '', startMs: p.start, endMs: p.end, broken }));
  }
}

/** ElevenLabs Scribe (over OpenRouter): committed transcripts are the lines; no voices, no translation. */
class Scribe {
  constructor(emit, who = () => '') {
    Object.assign(this, { emit, who });
    this.translates = false;
  }

  /** The quiet after which Scribe ends a line by itself, ms. */
  static pauseMs(silenceMs) {
    return Math.min(1500, Math.max(500, silenceMs / 2));
  }

  cut() {}

  message(m) {
    const type = m.message_type;
    const text = String(m.text || '').trim();
    if (type === 'partial_transcript') return this.emit.live(text ? { text, tr: '', lang: language(m.language_code), voice: '', source: this.who(null, null) } : null);
    // With timestamps comes right after the same line without: only the first of them is asked for.
    if (type !== 'committed_transcript_with_timestamps') return;
    if (!text) return this.emit.nothing();
    const lang = language(m.language_code);
    // Over OpenRouter it says no word times; the line is then judged by when it was said (LiveSpeech).
    const words = (Array.isArray(m.words) ? m.words : [])
      .filter((w) => w && w.text != null)
      .map((w) => ({ text: String(w.text), start: (w.start || 0) * 1000, end: (w.end || w.start || 0) * 1000, voice: '', lang }));
    if (!words.length) return this.emit.line({ text, lang, voice: '', source: '', tr: '', trLang: '', startMs: 0, endMs: 0, whole: true });
    // Words may come without the spaces between them.
    if (!words.some((w) => /\s/.test(w.text))) words.forEach((w, i) => i && (w.text = ' ' + w.text));
    const parts = runs(words, this.who);
    // It names one language for the whole line, also when two people spoke: only a guess for each part.
    for (const p of parts) this.emit.line({ text: p.text, lang, voice: '', source: p.source, tr: '', trLang: '', startMs: p.start, endMs: p.end, langGuessed: true, partOf: parts.length });
  }
}

module.exports = { Soniox, Scribe, runs, shareTranslation };
