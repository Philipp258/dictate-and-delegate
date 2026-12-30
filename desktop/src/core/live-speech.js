'use strict';
// Port of LiveSpeech.java. A live speech service in its own protocol: what is sent to it, and what
// its messages mean. One object per connection. The same for own keys and the cloud, which only
// relays (TalkAccess says where to and with what). No network in here.
//
// A line is { text, lang, voice, tr, startMs, endMs }: a finished piece of speech. voice "" when the
// service tells none apart; tr null when it didn't translate; times in ms of this connection's sound,
// -1 unknown.
//
// out, whom it tells:
//   partial(text, lang, voice, tr)   words still being recognised, whole each time ("" when there are none any more)
//   line(line)
//   moreTranslation(text, voice)     more of the translation of the last line this voice said
//   nothing()                        asked to finish, there was nothing to finish
//   done(ms)                         every word up to here is in finished lines (ms of this connection's sound)
//   problem(code, detail, again)     the service said no, or had a problem; again: worth another try
//   credits(left, low)               cloud mode: credits left

const words = require('./words');

const RATE = 16_000,
  BYTES_PER_MS = 32;

const SONIOX = 'soniox',
  SCRIBE = 'scribe',
  MAI = 'mai',
  INWORLD = 'inworld';

const obj = (v) => (v !== null && typeof v === 'object' && !Array.isArray(v) ? v : null);
const str = (v) => (v === undefined || v === null ? '' : typeof v === 'object' ? JSON.stringify(v) : String(v));
const long = (v, fallback = 0) => (Number.isFinite(Number(v)) && v !== null && v !== '' ? Math.trunc(Number(v)) : fallback);
/** Dollars, to the eighth digit. */
const dollars = (d) => Math.round(d * 1e8) / 1e8;

/** Refusals of the cloud that trying again by itself doesn't change. */
const NO = new Set(['no_credit', 'cloud_limit', 'too_many_live', 'signed_out', 'not_allowed', 'too_large', 'provider_refused', 'blocked', 'bad_request']);
const again = (code) => !NO.has(code);

/** Words arrive at least SHOWN_AFTER_MS after they were said. Silence in the last NEWS_MS may still turn out to be a word. */
const SHOWN_AFTER_MS = 700,
  NEWS_MS = 1000;
/** Sound from before a break is sent at once: a service hears it faster than it was said, MAI about five times as fast. */
const CATCHES_UP = 3;

class LiveSpeech {
  constructor(clock = Date.now) {
    this.clock = clock;
    /** ms of this connection's sound: surely at the service, and about heard by it. */
    this.there = this.heard = 0;
    this.heardAt = clock();
  }

  /** So much of the sound is surely at the service: on a stalled connection less than was sent. */
  arrived(ms) {
    this.hears();
    this.there = Math.max(this.there, ms);
  }

  /** About how much of the sound it has heard by now. */
  hears() {
    const now = this.clock();
    this.heard = Math.min(this.there, this.heard + (now - this.heardAt) * CATCHES_UP);
    this.heardAt = now;
    return this.heard;
  }

  /** For a service that gives no times: roughly where in the sound the words arriving now end. late: ms from a word being said to its text arriving. Rather too early than too late: too early repeats a word after a break, too late loses it. */
  upTo(late) {
    return Math.max(0, this.hears() - late);
  }

  /** Which service it is (TalkAccess's names). */
  service() {
    throw new Error('not here');
  }

  /** What goes behind the address. */
  query() {
    return '';
  }

  /** The first message on a new connection, null without one. */
  hello() {
    return null;
  }

  /** Sound as this service takes it: a Buffer, or a string message. */
  audio(pcm) {
    return pcm;
  }

  /** Asks it to finish the words it has heard; null: it only does at its end, so it is ended and a new connection goes on. */
  finish() {
    return null;
  }

  /** Whether words may still come that aren't in a line yet. False only when the service wouldn't answer finish(). */
  open() {
    return true;
  }

  /** What this service means by not taking a connection (HTTP status and body), null when it is what everybody means. */
  refused() {
    return null;
  }

  /** Keeps the connection open without sound, null if nothing is needed. */
  keepAlive() {
    return null;
  }

  /** ms of silence that keepAlive() sends and the service counts in its word times. */
  quietMs() {
    return 0;
  }

  /**
   * About what this connection has cost so far, in dollars, at the service's list price of December
   * 2026: none of them says it by itself. ms of sound sent (quiet that keeps it open too), and since it opened.
   */
  price() {
    return 0;
  }

  /** Nothing more comes: the last words, then it closes. */
  end() {
    return '';
  }

  /** Sent right behind end() by a service that needs asking twice, else null. */
  endAgain() {
    return null;
  }

  /** The service answered end(): everything is said. */
  finished() {
    return false;
  }

  /** A message as it came: the cloud's own first (dd), then the service's (read). */
  message(text, out) {
    let m = null;
    try {
      m = obj(JSON.parse(text));
    } catch {
      /* Said below. */
    }
    if (!m) return out.problem('not_understood', text.slice(0, 200), true);
    const dd = str(m.dd);
    if (dd === '') this.read(m, out);
    else if (dd === 'error') out.problem(str(m.code), m.message === undefined ? str(m.code) : str(m.message), again(str(m.code)));
    else if (dd === 'credits') out.credits(long(m.left), m.low === true);
    // Anything else is from a newer cloud.
  }
}

// ------------------------------------------------------------------ Soniox

/** Soniox stt-rt-v6: words, their language and voice, and their translation, in one stream. */
class Soniox extends LiveSpeech {
  /**
   * mine, theirs: language codes; theirs null: listening, translated into mine; both null: only written down.
   * hints: languages to expect; speech in another one is still written down in that one. voices: tell them apart.
   */
  constructor(mine, theirs, hints, silenceMs, voices = true) {
    super();
    if (silenceMs === undefined) [hints, silenceMs] = [[], hints];
    /** Words that won't change any more, not in a line yet, in the order they came. */
    this.fixed = [];
    this.over = false;
    /** Text that came back for good, which is billed beside the sound. */
    this.texts = 0;
    const all = [...hints];
    // Listening: nobody said what language comes, so it gets no hint.
    if (theirs !== null) for (const l of [mine, theirs]) if (l !== null && !all.includes(l)) all.push(l);
    this.config = {
      model: Soniox.MODEL,
      audio_format: 'pcm_s16le',
      sample_rate: RATE,
      num_channels: 1,
      enable_language_identification: true,
      enable_endpoint_detection: true,
      max_endpoint_delay_ms: Math.max(500, Math.min(3000, silenceMs)),
      enable_speaker_diarization: voices,
    };
    if (all.length) this.config.language_hints = all;
    if (mine !== null && theirs === null) this.config.translation = { type: 'one_way', target_language: mine };
    else if (mine !== null && mine !== theirs) this.config.translation = { type: 'two_way', language_a: mine, language_b: theirs };
  }

  service() {
    return SONIOX;
  }

  hello() {
    return JSON.stringify(this.config);
  }

  /** $2 a million for the sound (8.35 tokens a second of the longer of sound and connection), $4 for the text; checked against its usage log. */
  price(sentMs, openMs) {
    return dollars((Math.max(sentMs, openMs) / 1000) * 8.35 * 2e-6 + (60 + this.texts * 1.5) * 4e-6);
  }

  finish() {
    return '{"type":"finalize"}';
  }

  keepAlive() {
    return '{"type":"keepalive"}';
  }

  finished() {
    return this.over;
  }

  read(m, out) {
    const error = long(m.error_code);
    if (error !== 0) {
      const why = error + ' ' + str(m.error_type) + ': ' + str(m.error_message);
      // Refused is refused; busy, a time limit or a fault of its own is worth another try.
      const more = error === 408 || error === 429 || error >= 500;
      out.problem(error === 402 ? 'service_no_credit' : error === 401 || error === 403 ? 'key_refused' : more ? 'provider_down' : 'provider_refused', why.trim(), more);
      return;
    }
    const open = [];
    let ended = false;
    for (const t of Array.isArray(m.tokens) ? m.tokens : []) {
      if (!obj(t)) continue;
      const text = str(t.text);
      if (text === '<end>' || text === '<fin>') {
        if (!joined(this.fixed, false).trim()) out.nothing();
        else flush(this.fixed, out);
        this.fixed = [];
        ended = true;
        continue;
      }
      const final = t.is_final === true;
      if (final) this.texts++;
      const x = { text, lang: str(t.language), voice: str(t.speaker), translation: t.translation_status === 'translation', start: long(t.start_ms, -1), end: long(t.end_ms, -1) };
      if (!final) open.push(x);
      else if (x.translation && !joined(this.fixed, false).trim()) out.moreTranslation(text, x.voice);
      else this.fixed.push(x);
    }
    if (m.finished === true) {
      if (joined(this.fixed, false).trim()) flush(this.fixed, out);
      this.fixed = [];
      this.over = ended = true;
    }
    if (!ended) this.early(out);
    // Nothing open: everything up to here is in lines, or was quiet.
    if (!this.fixed.length && !open.length) out.done(Math.max(0, long(m.final_audio_proc_ms)));
    const now = [...this.fixed, ...open];
    const all = runs(now),
      last = all.length ? all[all.length - 1] : now;
    // Several people in the words still open: all of the text, as the one who talks now.
    out.partial(joined(now, false).trim(), most(last, 'lang'), most(last, 'voice'), joined(now, true).trim());
  }

  /** Someone else has taken over in the middle: what was said before is finished, without waiting for a pause. */
  early(out) {
    const all = runs(this.fixed);
    if (all.length < 2) return;
    const last = all.pop();
    if (words.real(joined(last, false)) < 2) return;
    flush(all.flat(), out);
    this.fixed = last;
  }
}
Soniox.MODEL = 'stt-rt-v6';

function flush(tokens, out) {
  for (const r of runs(tokens)) {
    const text = joined(r, false).trim(),
      tr = joined(r, true).trim();
    if (!text) continue;
    let startMs = -1,
      endMs = -1;
    for (const t of r) {
      if (t.translation) continue;
      if (startMs < 0) startMs = t.start;
      if (t.end >= 0) endMs = t.end;
    }
    out.line({ text, lang: most(r, 'lang'), voice: most(r, 'voice'), tr: tr || null, startMs, endMs });
  }
}

/**
 * The tokens cut where the voice changes. A single stray word of another voice stays where it is
 * (telling voices apart wavers), unless it's a reaction ("Sí").
 */
function runs(tokens) {
  const cut = [];
  for (const t of tokens) {
    const last = cut[cut.length - 1];
    if (last && last[0].voice === t.voice) last.push(t);
    else cut.push([t]);
  }
  const out = [];
  for (const r of cut) {
    const text = joined(r, false),
      last = out[out.length - 1];
    const stands = words.real(text) >= 2 || words.isReaction(text);
    if (last && (!stands || last[0].voice === r[0].voice)) last.push(...r);
    // A stray first word belongs to what follows.
    else if (last && out.length === 1 && words.real(joined(last, false)) < 2 && !words.isReaction(joined(last, false))) last.push(...r);
    else out.push([...r]);
  }
  return out;
}

const joined = (tokens, translation) =>
  tokens
    .filter((t) => t.translation === translation)
    .map((t) => t.text)
    .join('');

/** The voice, or the language, of most of the spoken words. */
function most(tokens, what) {
  const n = new Map();
  let best = '';
  for (const t of tokens) {
    const k = t[what];
    if (t.translation || !k) continue;
    n.set(k, (n.get(k) || 0) + t.text.trim().length);
    if (!best || n.get(k) > n.get(best)) best = k;
  }
  return best;
}

// ------------------------------------------------------------------ Scribe, over OpenRouter

/** Scribe finishes a line after half a second of quiet; the rest is travel time. */
const ENDS_MS = 700;

/** ElevenLabs Scribe v3 live over OpenRouter: words and the language of each line; no voices, no translation. */
class Scribe extends LiveSpeech {
  /**
   * spoken: the language to expect, "" when each line's language is to be told. Left to guess, it
   * takes a hum for a word of any language, in that language's script (Japanese in a test).
   * Sentences in another language are still written in theirs.
   */
  constructor(spoken) {
    super();
    this.spoken = spoken;
    this.ending = this.over = false;
  }

  service() {
    return SCRIBE;
  }

  query() {
    return '?model=' + Scribe.MODEL + '&audio_format=pcm_16000&commit_strategy=vad&vad_silence_threshold_secs=0.5&include_language_detection=true' + (this.spoken ? '&language_code=' + this.spoken : '');
  }

  /** $0.22 an hour, by the time it is open. */
  price(sentMs, openMs) {
    return dollars(((openMs / 1000 + 1) * 0.22) / 3600);
  }

  static chunk(pcm, commit) {
    return JSON.stringify({ message_type: 'input_audio_chunk', audio_base_64: Buffer.from(pcm).toString('base64'), commit, sample_rate: RATE });
  }

  audio(pcm) {
    return Scribe.chunk(pcm, false);
  }

  /** With quiet before it: asked with under 0.3 s of sound since its last line, it refuses and the open sentence never comes. */
  finish() {
    return Scribe.chunk(Buffer.alloc(500 * BYTES_PER_MS), true);
  }

  keepAlive() {
    return Scribe.chunk(Buffer.alloc(100 * BYTES_PER_MS), false);
  }

  end() {
    this.ending = true;
    return this.finish();
  }

  endAgain() {
    return this.finish();
  }

  finished() {
    return this.over;
  }

  read(m, out) {
    const type = str(m.message_type),
      text = str(m.text).trim();
    switch (type) {
      case 'partial_transcript':
        return out.partial(text, '', '', '');
      case 'committed_transcript_with_timestamps':
        if (!text) out.nothing();
        else out.line({ text, lang: this.spoken ? '' : str(m.language_code), voice: '', tr: null, startMs: -1, endMs: -1 });
        out.done(this.upTo(ENDS_MS));
        out.partial('', '', '', '');
        // Lines may still wait behind this one; asked twice, an empty one comes after the last.
        if (this.ending && !text) this.over = true;
        return;
      case 'session_started':
      case 'committed_transcript':
      case 'warning':
        return; // The one with the language says the same.
      default: {
        const e = m.error;
        if ((e === undefined || e === null) && !type.includes('error') && !type.includes('exceeded')) return;
        const o = obj(e),
          status = o ? long(o.code) : 0;
        const why = (type + ' ' + (o ? status + ' ' + str(o.message) : String(e))).trim();
        const key = type === 'auth_error' || status === 401 || status === 403,
          credit = type === 'quota_exceeded' || status === 402;
        const refused = key || credit || status === 400 || status === 404 || type === 'unaccepted_terms' || type === 'input_error';
        out.problem(key ? 'key_refused' : credit ? 'service_no_credit' : refused ? 'provider_refused' : 'provider_down', why, !refused);
      }
    }
  }
}
Scribe.MODEL = 'elevenlabs/scribe-v3-live';

// ------------------------------------------------------------------ MAI, over Vercel


const SENTENCE = /[.!?…。？！]["'”“’»«)]*(?=\s|$)/g;

/**
 * Microsoft's MAI-Transcribe-2 live over Vercel's AI Gateway: only words, no languages, no voices, no
 * times. One text grows from the first word to the last: its end still changes (partial), what comes
 * as delta stays, two to three seconds after it was said. Lines are cut out of it here, at the ends
 * of sentences and at pauses.
 */
class Mai extends LiveSpeech {
  constructor(clock = Date.now) {
    super(clock);
    /** Words that stay, not in a line yet; the item's words in lines before them, in characters. */
    this.fixed = '';
    this.before = 0;
    /** How long the text was when, in ms of the sound: tells roughly when a line ended. */
    this.grew = [];
    this.empty = 0;
    this.over = false;
    /** Asked for its last words: they come as one line, and nothing looks finished before. */
    this.last = false;
  }

  service() {
    return MAI;
  }

  query() {
    return '?ai-model-id=' + Mai.MODEL;
  }

  hello() {
    return JSON.stringify({ type: 'transcription-stream.start', inputAudioFormat: { type: 'audio/pcm', rate: RATE } });
  }

  /** $0.54 an hour of sound; measured once: 30.1 s were billed as that. */
  price(sentMs) {
    return dollars(((sentMs / 1000) * 0.54) / 3600);
  }

  finish() {
    this.last = true;
    return null;
  }

  keepAlive() {
    return Buffer.alloc(100 * BYTES_PER_MS);
  }

  end() {
    return '{"type":"transcription-stream.audio-done"}';
  }

  finished() {
    return this.over;
  }

  refused(status, body) {
    if (status === 402) return body.includes('quota_for_entity_exceeded') ? Mai.BUDGET : Mai.NO_CREDIT;
    if (status === 403 && body.includes('verification_required')) return Mai.UNVERIFIED;
    return null;
  }

  read(m, out) {
    switch (str(m.type)) {
      case 'transcript-delta':
        this.fixed += str(m.delta);
        return;
      case 'transcript-partial': {
        const tail = str(m.text),
          at = this.upTo(SHOWN_AFTER_MS);
        const length = this.before + this.fixed.length + tail.trimEnd().length;
        if (!this.grew.length || length > this.grew[this.grew.length - 1].length) this.grew.push({ length, at });
        if (this.last) {
          if ((this.fixed + tail).trim()) out.partial((this.fixed + tail).trim(), '', '', null);
          return;
        }
        this.empty = tail.trim() ? 0 : this.empty + 1;
        this.sentences(tail, out);
        // Quiet, and what was said has no full stop: it is a line all the same.
        if (this.empty >= 2) this.cut(this.fixed.length, out);
        if (!this.fixed.trim() && !tail.trim()) out.done(this.upTo(NEWS_MS));
        out.partial((this.fixed + tail).trim(), '', '', null);
        return;
      }
      case 'transcript-final': {
        // Everything once more: a piece that had not come by itself is taken from here.
        const all = str(m.text),
          have = this.before + this.fixed.length;
        if (all.length > have && (!this.fixed || all.startsWith(this.fixed, this.before))) this.fixed += all.substring(have);
        this.cut(this.fixed.length, out);
        this.before = 0;
        this.grew = [];
        out.partial('', '', '', null);
        return;
      }
      case 'finish':
        this.cut(this.fixed.length, out);
        this.over = true;
        return;
      case 'error':
        this.problem(m.error, out);
        return;
      default: // stream-start and what may come new.
    }
  }

  /** What it says in the middle: about credit by its words, as no kind is documented for it. */
  problem(e, out) {
    const o = obj(e);
    const type = o ? (o.type === undefined ? str(o.name) : str(o.type)) : '';
    const why = (type + ' ' + (o ? str(o.message) : String(e))).trim(),
      low = why.toLowerCase();
    const code = low.includes('quota_for_entity_exceeded')
      ? Mai.BUDGET
      : low.includes('verification_required')
        ? Mai.UNVERIFIED
        : (low.includes('credit') && !low.includes('credential')) || (low.includes('insufficient') && low.includes('fund')) || low.includes('payment required')
          ? Mai.NO_CREDIT
          : type === 'authentication_error' || type === 'forbidden'
            ? 'key_refused'
            : type === 'invalid_request_error' || type === 'model_not_found'
              ? 'provider_refused'
              : 'provider_down';
    out.problem(code, why, code === 'provider_down');
  }

  sentences(tail, out) {
    let end = 0;
    for (const s of this.fixed.matchAll(SENTENCE)) {
      const to = s.index + s[0].length;
      if (to < this.fixed.length || !tail || /\s/.test(tail[0])) end = to;
    }
    if (end > 0) this.cut(end, out);
  }

  /** The first characters of what stays are a line. */
  cut(length, out) {
    const text = this.fixed.substring(0, length),
      line = text.trim();
    this.fixed = this.fixed.substring(length);
    let upTo = this.before + text.length;
    while (upTo > this.before && !/[\p{L}\p{Nd}]/u.test(text[upTo - this.before - 1])) upTo--; // Its full stop comes later.
    this.before += length;
    let end = -1;
    while (this.grew.length && end < 0) {
      if (this.grew[0].length >= upTo) end = this.grew[0].at;
      else this.grew.shift();
    }
    if (line) out.line({ text: line, lang: '', voice: '', tr: null, startMs: -1, endMs: end >= 0 ? end : this.upTo(NEWS_MS) });
  }
}
Mai.MODEL = 'microsoft/mai-transcribe-2-streaming';
/** Its account has no credit left; it wants a payment method first; the key's budget is used up. */
Mai.NO_CREDIT = 'vercel_no_credit';
Mai.UNVERIFIED = 'vercel_unverified';
Mai.BUDGET = 'vercel_budget';

// ------------------------------------------------------------------ Inworld, over OpenRouter

/** Status codes of gRPC, which Inworld's own errors carry. EXHAUSTED: no credit, or too many requests; only its message says which. */
const INVALID = 3, NOT_FOUND = 5, DENIED = 7, UNKNOWN_KEY = 16, EXHAUSTED = 8;

/** Inworld STT 1.5 live over OpenRouter: words with their times; no languages, no voices, no translation. */
class Inworld extends LiveSpeech {
  /** spoken: the language to lean to; others are still written in theirs. hints: words to expect. */
  constructor(spoken, hints = [], clock = Date.now) {
    super(clock);
    this.spoken = spoken;
    this.hints = hints.filter((w) => Inworld.TAKES.test(w));
    this.over = this.talking = false;
  }

  service() {
    return INWORLD;
  }

  query() {
    return '?model=' + Inworld.MODEL;
  }

  hello() {
    return JSON.stringify({ transcribeConfig: { audioEncoding: 'LINEAR16', sampleRateHertz: RATE, numberOfChannels: 1, language: this.spoken, includeWordTimestamps: true, prompts: this.hints } });
  }

  /** $0.10 an hour of sound. */
  price(sentMs) {
    return dollars(((sentMs / 1000) * 0.1) / 3600);
  }

  audio(pcm) {
    return JSON.stringify({ audioChunk: { content: Buffer.from(pcm).toString('base64') } });
  }

  finish() {
    return '{"endTurn":{}}';
  }

  /** It says when someone begins to talk, and answers endTurn only from then until the line. */
  open() {
    return this.talking;
  }

  keepAlive() {
    return this.audio(Buffer.alloc(this.quietMs() * BYTES_PER_MS));
  }

  quietMs() {
    return 100;
  }

  end() {
    return '{"closeStream":{}}';
  }

  finished() {
    return this.over;
  }

  read(m, out) {
    if (m.error !== undefined) return this.problem(m.error, out);
    const result = obj(m.result) || {},
      heard = obj(result.transcription);
    // How much it wrote down comes last, after every word.
    if (obj(result.usage)) this.over = true;
    if (obj(result.speechStarted)) this.talking = true;
    if (!heard) return undefined;
    const text = str(heard.transcript).trim();
    this.talking = heard.isFinal !== true;
    if (heard.isFinal !== true) return out.partial(text, '', '', null);
    const times = (Array.isArray(heard.wordTimestamps) ? heard.wordTimestamps : []).map(obj).filter(Boolean);
    const startMs = times.length ? long(times[0].startTimeMs, -1) : -1,
      endMs = times.length ? long(times[times.length - 1].endTimeMs, -1) : -1;
    if (!text) out.nothing();
    else out.line({ text, lang: '', voice: '', tr: null, startMs, endMs });
    if (endMs < 0) out.done(this.upTo(NEWS_MS));
    return out.partial('', '', '', null);
  }

  /** OpenRouter's own errors carry HTTP's numbers, Inworld's those of gRPC. */
  problem(e, out) {
    const o = obj(e),
      code = o ? long(o.code) : 0,
      why = o ? code + ' ' + str(o.message) : String(e);
    const key = [401, 403, DENIED, UNKNOWN_KEY].includes(code),
      credit = code === 402 || (code === EXHAUSTED && /credit|balance|budget/i.test(why)),
      refused = key || credit || [400, 404, INVALID, NOT_FOUND].includes(code);
    out.problem(key ? 'key_refused' : credit ? 'service_no_credit' : refused ? 'provider_refused' : 'provider_down', why.trim(), !refused);
  }
}
Inworld.MODEL = 'inworld/inworld-stt-1.5-realtime';
/** The characters a hint may have: with any other one the whole connection is refused. */
Inworld.TAKES = /^[\p{L}\p{M}\p{N} .,'():!?;-]+$/u;

Object.assign(LiveSpeech, { Soniox, Scribe, Mai, Inworld, RATE, BYTES_PER_MS, again });

module.exports = { LiveSpeech, Soniox, Scribe, Mai, Inworld, RATE, BYTES_PER_MS, SONIOX, SCRIBE, MAI, INWORLD, again };
