'use strict';
// Live transcript: the microphone and what the Mac plays, mixed into one stream, written down
// live by AssemblyAI with speaker labels ("Speaker A", "Speaker B"), and kept as a transcript to
// browse and export. Pausing closes the connection (AssemblyAI bills while it's open); a
// connection that drops opens again by itself. Speakers are told apart by voice only, so "me"
// and "them" aren't separate: labels are AssemblyAI's guess, and start afresh after a pause.

const fs = require('fs');
const path = require('path');
const { openSocket, StreamingSpeech } = require('./streaming-speech');
const netLog = require('./net-log');

/** AssemblyAI's streaming model for meetings and notes (November 2026), with speaker labels. */
const MODEL = 'assemblyai-stt-3-7-realtime';
/** What it costs an hour while connected: the model, plus speaker labels (AssemblyAI's list prices). */
const PER_HOUR = 0.3 + 0.12;
/** 100 ms of 16 kHz 16-bit mono audio: what goes out at a time. */
const CHUNK_BYTES = 3200;
/** Audio kept while the connection opens, sent first once it's open: 2 s. */
const RING_CHUNKS = 20;
/** A dropped or unreachable connection is tried again this long after. */
const RETRY_MS = 2000;
/** After Terminate, the last words are waited for this long at most. */
const TERMINATE_WAIT_MS = 3000;

/** Each transcript one JSON file in dir: { id, startedAt, endedAt, recordedMs, turns: [{ speaker, text, at }] }. */
class TranscriptStore {
  constructor(dir) {
    this.dir = dir;
    fs.mkdirSync(dir, { recursive: true });
  }

  file(id) {
    if (!/^[\w-]+$/.test(id)) throw new Error('Not a transcript: ' + id);
    return path.join(this.dir, id + '.json');
  }

  save(t) {
    const temp = this.file(t.id) + '.tmp';
    fs.writeFileSync(temp, JSON.stringify(t));
    fs.renameSync(temp, this.file(t.id));
  }

  load(id) {
    return JSON.parse(fs.readFileSync(this.file(id), 'utf8'));
  }

  ids() {
    return fs
      .readdirSync(this.dir)
      .filter((f) => f.endsWith('.json'))
      .map((f) => f.slice(0, -5));
  }

  /** Newest first, each without its turns: what the list shows. */
  list() {
    return this.ids()
      .map((id) => summary(this.load(id)))
      .sort((a, b) => b.startedAt - a.startedAt);
  }

  remove(id) {
    fs.rmSync(this.file(id), { force: true });
  }
}

function summary(t) {
  const said = t.turns.filter((x) => !x.kind || x.kind === 'line');
  const words = said.reduce((n, x) => n + x.text.split(/\s+/).filter(Boolean).length, 0);
  const preview = said.map((x) => x.text).join(' ').slice(0, 140);
  const s = { id: t.id, startedAt: t.startedAt, endedAt: t.endedAt, recordedMs: t.recordedMs, words, preview };
  return t.kind === 'conversation' ? { ...s, kind: t.kind, mine: t.mine, theirs: t.theirs } : s;
}

/** "20261203-140512": when it started, sortable and safe as a file name. */
function newId(ms) {
  const d = new Date(ms);
  const two = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}${two(d.getMonth() + 1)}${two(d.getDate())}-${two(d.getHours())}${two(d.getMinutes())}${two(d.getSeconds())}`;
}

function clockTime(ms) {
  const d = new Date(ms);
  return String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
}

function speakerName(label) {
  return label ? 'Speaker ' + label : 'Speaker';
}

/** The transcript as Markdown: a heading with its date, then each speaker's turns under their name. */
function toMarkdown(t) {
  const start = new Date(t.startedAt);
  const date = start.toLocaleDateString('en-GB', { day: 'numeric', month: 'long', year: 'numeric' });
  const body = t.kind === 'conversation' ? conversationMarkdown(t) : turnsMarkdown(t.turns);
  return `# ${t.kind === 'conversation' ? 'Conversation' : 'Transcript'}, ${date}, ${clockTime(t.startedAt)}–${clockTime(t.endedAt || t.startedAt)}\n` + (body ? '\n' + body + '\n' : '');
}

/** A translated conversation: each person's lines, the translation of each right under it. */
function conversationMarkdown(t) {
  const who = { me: 'You', them: 'Partner', unsure: 'Someone', src: '' };
  const out = [];
  let last = null;
  for (const x of t.turns) {
    if (x.kind === 'gap') {
      if (x.lostMs >= 500) out.push(`*(connection lost at ${clockTime(x.at)}, about ${Math.round(x.lostMs / 1000)} s missing)*`, '');
      continue;
    }
    if (x.greeting) continue;
    if (x.kind === 'note') {
      if (x.better) {
        out.push(`> ${x.said} → **${x.better}**` + (x.mine ? '  \n> ' + x.mine : ''), '');
        last = null;
        continue;
      }
      out.push('> ' + x.mine + (x.theirs && x.theirs !== x.mine ? '  \n> ' + x.theirs : ''), '');
      last = null;
      continue;
    }
    if (x.who !== last && who[x.who]) out.push(`**${who[x.who]}** (${clockTime(x.at)})`, '');
    last = x.who;
    out.push(x.text + (x.tr ? '  \n*' + x.tr + '*' : ''), '');
  }
  return out.join('\n').trimEnd();
}

/** Turns as Markdown: each speaker's turns under their name and the time they began. */
function turnsMarkdown(turns) {
  const lines = [];
  let last = null;
  for (const turn of turns) {
    if (turn.speaker !== last) {
      lines.push(`**${speakerName(turn.speaker)}** (${clockTime(turn.at)})`, '');
      last = turn.speaker;
    }
    lines.push(turn.text, '');
  }
  return lines.join('\n').trimEnd();
}

class LiveTranscript {
  /**
   * key: the AssemblyAI key. store: a TranscriptStore. onChange(): the snapshot changed. url,
   * open: where and how to connect (tests point url at a fake AssemblyAI).
   */
  constructor({ key, store, log = () => {}, onChange = () => {}, url = StreamingSpeech.assemblyAiUrl, clock = () => Date.now(), open = openSocket, retryMs = RETRY_MS }) {
    this.key = key;
    this.store = store;
    this.log = log;
    this.onChange = onChange;
    this.url = url;
    this.clock = clock;
    this.open = open;
    this.retryMs = retryMs;
    /** 'idle' (nothing yet), 'recording' or 'paused'. */
    this.state = 'idle';
    /** 'closed', 'connecting', 'open' or 'retrying'. */
    this.connection = 'closed';
    this.error = '';
    this.transcript = null;
    /** The turn being spoken, not final yet: { key, speaker, text }. */
    this.partial = null;
    this.ws = null;
    /** Each connection's turns are numbered from 0: a turn is known by its session and number. */
    this.session = 0;
    this.finals = new Set();
    this.chunk = [];
    this.chunkBytes = 0;
    this.ring = [];
    this.recordingSince = 0;
    this.retryTimer = null;
  }

  /** Starts recording: a new transcript, or the paused one goes on. */
  start() {
    if (this.state === 'recording') return;
    if (!this.transcript) {
      const now = this.clock();
      this.transcript = { id: newId(now), startedAt: now, endedAt: now, recordedMs: 0, turns: [] };
      this.store.save(this.transcript);
      this.log('live transcript: started ' + this.transcript.id);
    } else this.log('live transcript: resumed ' + this.transcript.id);
    this.state = 'recording';
    this.error = '';
    this.recordingSince = this.clock();
    const ending = this.ws;
    if (ending) {
      // Started again while the last connection still waits for its last words: what it has is
      // kept, and a new connection starts.
      this.keepPartial(this.transcript);
      this.ws = null;
      this.session++;
      ending.close();
    }
    this.connect();
    this.onChange();
  }

  /** Pauses: the last words are written down, then the connection closes. */
  pause() {
    if (this.state !== 'recording') return;
    this.state = 'paused';
    this.transcript.recordedMs += this.clock() - this.recordingSince;
    this.recordingSince = 0;
    clearTimeout(this.retryTimer);
    this.chunk = [];
    this.chunkBytes = 0;
    this.ring = [];
    this.endSession();
    this.save();
    this.log('live transcript: paused ' + this.transcript.id);
    this.onChange();
  }

  /** The next start begins a new transcript; this one stays as it is. */
  finish() {
    this.pause();
    this.transcript = null;
    this.partial = null;
    this.state = 'idle';
    this.onChange();
  }

  /** Stopped, but its last words can still come. */
  closing() {
    return this.state !== 'recording' && !!this.ws;
  }

  /** A 20 ms frame of 16 kHz 16-bit mono PCM: sent in 100 ms chunks while recording. */
  audio(frame) {
    if (this.state !== 'recording') return;
    this.chunk.push(Buffer.from(frame.buffer, frame.byteOffset, frame.byteLength));
    this.chunkBytes += frame.byteLength;
    if (this.chunkBytes < CHUNK_BYTES) return;
    const c = Buffer.concat(this.chunk, this.chunkBytes);
    this.chunk = [];
    this.chunkBytes = 0;
    const ws = this.ws;
    if (ws && ws.open()) ws.send(c);
    else {
      this.ring.push(c);
      if (this.ring.length > RING_CHUNKS) this.ring.shift();
    }
  }

  snapshot() {
    const t = this.transcript;
    return {
      state: this.state,
      connection: this.connection,
      error: this.error,
      id: t ? t.id : '',
      startedAt: t ? t.startedAt : 0,
      recordedMs: t ? t.recordedMs + (this.recordingSince ? this.clock() - this.recordingSince : 0) : 0,
      turns: t ? t.turns : [],
      partial: this.partial ? { speaker: this.partial.speaker, text: this.partial.text } : null,
    };
  }

  address() {
    return this.url + '?sample_rate=16000&encoding=pcm_s16le&speech_model=' + MODEL + '&speaker_labels=true';
  }

  connect() {
    if (this.connection === 'connecting' || (this.ws && this.ws.open())) return;
    const session = ++this.session;
    // Its words go to the transcript it was opened for, also when they come after New.
    const t = this.transcript;
    this.connection = 'connecting';
    this.open(
      this.address(),
      { Authorization: this.key },
      {
        message: (text) => session === this.session && this.message(text, session, t),
        ended: (code, why) => session === this.session && this.ended(code, why, t),
      },
      10_000,
      'live transcript',
    ).then(
      (ws) => {
        if (session !== this.session || this.state !== 'recording') {
          ws.close();
          return;
        }
        this.ws = ws;
        this.connection = 'open';
        this.error = '';
        while (this.ring.length) ws.send(this.ring.shift());
        this.onChange();
      },
      (ex) => {
        if (session !== this.session) return;
        this.connection = 'closed';
        if (this.state !== 'recording') return;
        if (netLog.unreached(ex)) this.retry('no connection to AssemblyAI (' + ex.message + ')');
        else this.stopWith(`AssemblyAI refused the connection (${ex.message}). Check your key in Settings → Hands-free → Streaming transcription, then press Start.`);
      },
    );
    this.onChange();
  }

  /** Tried again in a moment, recording on: a dropped connection or no internet. */
  retry(why) {
    this.connection = 'retrying';
    this.error = why;
    this.log('live transcript: ' + why + '; trying again in ' + this.retryMs / 1000 + ' s');
    clearTimeout(this.retryTimer);
    this.retryTimer = setTimeout(() => this.state === 'recording' && this.connect(), this.retryMs);
    this.onChange();
  }

  /** It can't go on (a bad key, no credit): paused, saying why. */
  stopWith(why) {
    this.log('live transcript: ' + why);
    this.pause();
    this.error = why;
    this.onChange();
  }

  /** Asks AssemblyAI for the last words (Terminate), and closes once they came or after a while. */
  endSession() {
    const ws = this.ws;
    if (!ws) {
      this.session++; // A connection still opening is closed when it opens.
      this.connection = 'closed';
      return;
    }
    try {
      ws.send('{"type":"Terminate"}');
    } catch {
      /* Closed already. */
    }
    const session = this.session;
    const t = this.transcript;
    setTimeout(() => {
      if (session === this.session && this.ws === ws) {
        this.keepPartial(t);
        this.ws = null;
        this.connection = 'closed';
        ws.close();
        this.onChange();
      }
    }, TERMINATE_WAIT_MS);
  }

  ended(code, why, t) {
    this.ws = null;
    this.keepPartial(t);
    if (this.state !== 'recording') {
      this.connection = 'closed';
      this.onChange();
      return;
    }
    if (code === 1000 || code === 1005 || code === 1006) this.retry('the connection to AssemblyAI ended' + (why ? ' (' + why + ')' : ''));
    else this.stopWith(`AssemblyAI closed the connection: ${why || 'no reason given'} (${code})`);
  }

  message(text, session, t) {
    const m = JSON.parse(text);
    if (m.type === 'Begin') {
      const used = m.configuration && m.configuration.model;
      this.log('live transcript: AssemblyAI uses ' + (used || 'an unnamed model') + (used && used !== MODEL ? ', not ' + MODEL + ' as asked' : ''));
      return;
    }
    if (m.type === 'Error' || m.error != null) {
      this.stopWith('AssemblyAI: ' + (m.error != null ? String(m.error) : text));
      return;
    }
    if (m.type !== 'Turn') return;
    const key = session + ':' + m.turn_order;
    const words = String(m.transcript || '').trim();
    const speaker = m.speaker_label ? String(m.speaker_label) : '';
    if (this.finals.has(key)) return;
    if (m.end_of_turn && m.turn_is_formatted !== false) {
      this.finals.add(key);
      if (this.partial && this.partial.key === key) this.partial = null;
      if (words) {
        t.turns.push({ speaker, text: words, at: this.clock() });
        this.save(t);
      }
    } else this.partial = words ? { key, speaker, text: words } : null;
    this.onChange();
  }

  /** The words of a turn the connection ended in are kept, not lost. */
  keepPartial(t) {
    const p = this.partial;
    this.partial = null;
    if (!p) return;
    this.finals.add(p.key);
    t.turns.push({ speaker: p.speaker, text: p.text, at: this.clock() });
    this.save(t);
  }

  save(t = this.transcript) {
    t.endedAt = this.clock();
    this.store.save(t);
  }
}

module.exports = { LiveTranscript, TranscriptStore, toMarkdown, turnsMarkdown, clockTime, summary, speakerName, newId, MODEL, PER_HOUR, RETRY_MS, TERMINATE_WAIT_MS };
