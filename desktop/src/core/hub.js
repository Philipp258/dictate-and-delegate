'use strict';
// Every recording as a chat, for the whole app (Android's ChatHub): the one going on (ChatSession)
// and the kept ones. The small window, the app's window, the microphone and the links to the
// assistants all work through it. A chat is kept in its note ("chat" beside the text), its sound in
// a file of its own while it's recorded and as long as something of it isn't written down.
//
// No Electron in here. What it needs is handed in (parts):
//   prefs, version, log(line), dir (the folder for the sound of recordings), tmp (a folder)
//   writer      writer.js: notes, writing down in the background, retries
//   links       link.js: links.need(a) / links.quietly(a), .accepts(a, what)
//   access      talk-access.js bound to this app: missing(), which(translating), title(which),
//               models(paid), service(what, speech, paid), socket(...)
//   openRouter  transcribe, ready()
//   judge(before, word), builtIn(chat, request, aloud, name), generation(id)
//   attachments, archive, soundFile, assistantName(a), offered(), robot(a)
//   screens (screen-recordings.js), stopScreen(id): the one being made in this chat comes to its end
//   makeSpeaker({log, trouble, paid}), playTone(which), microphone { reopen(), close() }
//   problem({id, title, text}), resolved(id), credits(left, low)

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { EventEmitter } = require('events');
const { Chat, Item, NOBODY, BUILT_IN, YOU } = require('./chat');
const { ChatSession } = require('./chat-session');
const { SpeechLine } = require('./speech-line');
const live = require('./live-speech');
const { openPieces } = require('./pieces');
const { openSocket } = require('./websocket');
const talkAccess = require('./talk-access');
const openrouter = require('./openrouter');
const { TalkText } = require('./talk-text');
const { Vad } = require('./vad');
const { VoiceNet } = require('./voice-net');
const { HistoryEntry } = require('./history-entry');
const NoteList = require('./note-list');
const flow = require('./note-flow');
const sendWord = require('./send-word');
const audioFiles = require('./audio-files');
const words = require('./words');
const languages = require('./languages');
const { withWhom } = require('./chat-row');
const { stretches, wordsOf, title, TYPE: VIDEO, WEEK, KEPT } = require('./screen-recordings');
const { SerialQueue, tr } = require('./util');

const BYTES_PER_MS = 32;
/** The second listen for the send word took 0.5 s, rarely 1 s: longer isn't worth waiting for. */
const LISTEN_MAX_MS = 3000;
/** Your language, for translations. */
const MINE = 'talkMine';
const NO_CREDIT_LEFT = 16 * 1024 * 1024;

const person = (i) => i.who === 'ME' || i.who === 'OTHER';
/** A voice counts as close by only so long after the sound was loud: what the microphone still gets of an answer read aloud is a voice too, but a soft one. */
const LOUD_MS = 300;
/** The model that writes speech down in pieces. */
const PIECES_MODEL = 'microsoft/mai-transcribe-2.5';
const blank = (t) => !String(t || '').trim();
/** No address but this computer's own. */
const offline = () => !Object.values(os.networkInterfaces()).flat().some((a) => a && !a.internal && !a.address.startsWith('fe80'));

class Hub extends EventEmitter {
  constructor(parts) {
    super();
    this.setMaxListeners(50);
    Object.assign(this, parts);
    this.p = parts;
    /** null: nothing is recorded. */
    this.now = null;
    /** The chat in the small window: the one going on, or the one just stopped. "" none. */
    this.shown = '';
    this.busy = [];
    this.fillingNow = new Set();
    /** Chats looked at right now: no notification for what comes in them. */
    this.seenNow = new Set();
    this.waiting = new Map();
    /** Ended, and not in their notes yet (a full disk): their chats, kept here until saving works. */
    this.unsaved = new Map();
    this.sends = new SerialQueue();
    this.prices = new SerialQueue();
    this.networkAt = 0;
    this.networks = 0; // How often it changed: the clock may be set back.
    /** How often stretches of a recording failed since the app's start, and those that are looked at again. */
    this.askLater = new Set(); // Messages whose longest wait for their words is being timed.
    this.fillTries = new Map();
    this.fillWaits = new Set();
    /** The last try by itself of each recording since the app's start, { at, tries }: also when its note can't be saved (a full disk). */
    this.tried = new Map();
    this.names = (x) => this.name(x);
  }

  mine() {
    const system = String((this.systemLanguage && this.systemLanguage()) || 'en').slice(0, 2);
    return this.prefs.get(MINE, languages.known(system) ? system : 'en');
  }

  sendWords() {
    return sendWord.words(this.prefs, sendWord.SEND_WORDS, sendWord.DEFAULT_SEND);
  }

  // ---------------------------------------------------------------- telling

  /** At most every 60 ms. */
  changed() {
    if (this.pushQueued) return;
    this.pushQueued = setTimeout(() => {
      this.pushQueued = null;
      this.emit('change');
    }, 60);
  }

  later(ms, fn) {
    const t = setTimeout(() => this.run(fn), ms);
    if (t.unref) t.unref();
    return t;
  }

  run(fn) {
    try {
      return fn();
    } catch (ex) {
      this.log('chat: an error in the app: ' + ((ex && ex.stack) || ex));
      this.problem({ id: '', title: tr('Something went wrong in the app'), text: String((ex && ex.message) || ex) });
      return undefined;
    }
  }

  /** Runs beside the rest; what it throws and nobody expected is told. */
  work(fn) {
    Promise.resolve().then(fn).catch((ex) => this.run(() => {
      throw ex;
    }));
  }

  networkChanged() {
    if (this.now) this.now.session.networkChanged();
    this.networkAt = Date.now();
    this.networks++;
    this.later(3000, () => this.fillAll());
  }

  // ---------------------------------------------------------------- what is shown

  /**
   * A chat as a window shows it, null when there is none (deleted): { id, chat, view (only while it's
   * recorded), writing, waits, problem, again (clicking the problem tries again), recordedMs, entry,
   * computerSound, computerWait, level }.
   */
  of(id) {
    const r = this.now;
    if (r && r.id === id) {
      const v = r.session.view();
      return { id, chat: v.chat, view: v, writing: false, waits: '', problem: r.problem(v), writes: r.service && r.service.writes(), instead: r.instead(v), again: v.line === 'REFUSED', screen: this.screen(id, v.chat, v), recordedMs: r.before + r.ms(), entry: null, computerSound: r.computerSound, computerWait: r.computerWait, level: r.vad.level, heard: r.bytes > 0, stopped: !!r.stopped };
    }
    const e = id ? this.writer.load(id) : null;
    if (!e) return null;
    const unsaved = this.unsaved.get(id), c = unsaved || this.chat(e), j = e.json, status = j.status || '';
    const writing = this.writer.transcribing(id) || status === 'pending';
    let problem = '';
    if (unsaved) problem = tr('Not saved yet. Its sound is kept, and saving is tried again.');
    else if (!writing && status === 'needs attention') problem = (j.transcribeFailed || tr('Not written down yet.')) + (flow.againAt(j) < 0 ? '' : ' ' + tr("It's tried again by itself."));
    else if (status === 'no speech') problem = j.silent || '';
    else if ('finalFailed' in j) problem = tr('This is the live text; writing it down more accurately failed: %1$s', j.finalFailed);
    const again = (status === 'needs attention' && fs.existsSync(this.writer.recording(id))) || 'finalFailed' in j;
    return { id, chat: c, view: null, writing, waits: writing ? this.waiting.get(id) || '' : '', problem, again: again && !writing, screen: this.screen(id, c, null), recordedMs: Math.round(e.duration() * 1000), entry: e };
  }

  static kept(e) {
    return e.json.chat && typeof e.json.chat === 'object' ? Chat.from(e.json.chat) : null;
  }

  /** What an older note, call or text becomes as a chat; a recording's own. */
  chat(own) {
    const kept = Hub.kept(own);
    if (kept) return kept;
    let e = own;
    try {
      const all = NoteList.group(this.writer.versions(own.recordingId()));
      if (all.length) e = all[0].shown;
    } catch {
      /* The note itself is shown then. */
    }
    const j = e.json, c = new Chat(), received = 'received' in j, said = j.original !== undefined ? j.original : e.text();
    const old = (from, text, at, insert, title = '') => {
      const i = new Item();
      Object.assign(i, { who: 'ASSISTANT', number: from, text, at, insert, title });
      return i;
    };
    if (!blank(said)) {
      const i = new Item();
      Object.assign(i, { who: received ? 'ASSISTANT' : 'ME', number: 0, insert: received, text: said, at: e.created() });
      if (flow.meantForAssistant(j) || flow.sent(j)) Object.assign(i, { handedTo: 0, request: 'note', sent: flow.sent(j) ? 'THERE' : 'chiefFailed' in j ? 'FAILED' : 'SENDING', why: j.chiefFailed || '' });
      c.add(i);
    }
    if (!blank(j.processed) && j.processed !== said) c.add(old(BUILT_IN, j.processed, e.created(), true));
    if (!blank(j.chiefReply)) c.add(old(0, j.chiefReply, Number(j.chiefReplyAt) || 0, true, j.chiefReplyTitle || ''));
    for (const r of Array.isArray(j.replies) ? j.replies : []) {
      const text = typeof r === 'string' ? r : (r && r.text) || '';
      if (!blank(text)) c.add(old(0, text, (r && r.at) || e.created(), false));
    }
    if (c.items.some((i) => i.who === 'ASSISTANT') || flow.sent(j)) for (const i of c.items) if (i.sent === 'THERE') i.sent = 'ANSWERED'; // Long over: nothing is waited for.
    return c;
  }

  /** "Me", "Person 2", "Ada": of a bubble, or of an assistant's number. */
  name(x) {
    if (typeof x === 'number') return x === YOU ? tr('Changed by you') : x === BUILT_IN ? tr('Built-in assistant') : this.assistantName(x);
    if (x.who === 'ME') return tr('Me');
    if (x.who === 'OTHER') return tr('Person %1$d', x.number);
    return x.who === 'ASSISTANT' ? this.name(x.number) : '';
  }

  /** What a recording is called: by what it is, "Chat with Ada", "Dictation", "Conversation". */
  kind(s) {
    const v = s.view, who = v && v.assistant !== NOBODY ? v.assistant : withWhom(s.chat);
    if (who !== NOBODY) return tr('Chat with %1$s', who === BUILT_IN ? tr('the assistant') : this.name(who));
    const kind = s.chat.kind();
    return Hub.kindName(v && v.into && kind === 'DICTATION' ? 'CONVERSATION' : kind);
  }

  static kindName(k) {
    return k === 'CHAT' ? tr('Chat') : k === 'CONVERSATION' ? tr('Conversation') : tr('Dictation');
  }

  /** The names of what went along with a message. */
  along(request) {
    return this.attachments.of(request).map((f) => (f.lost ? tr("%1$s (didn't get through)", f.name) : f.name)).join(', ');
  }

  filling(id, g) {
    return this.fillingNow.has(`${id}/${g.part}/${g.from}`);
  }

  // ---------------------------------------------------------------- recording

  /** Why nothing can be recorded now, "" when it can. */
  blocked() {
    return this.access.missing();
  }

  /** The files of recordings being made or not written down to the end yet. */
  files() {
    try {
      return fs.readdirSync(this.dir).filter((f) => f.endsWith('.pcm')).map((f) => path.join(this.dir, f));
    } catch {
      return [];
    }
  }

  file(id, part) {
    return path.join(this.dir, `${id}.${part}.pcm`);
  }

  /**
   * It begins; the caller opens the microphone for it. assistant: who it's for (NOBODY). goOn: the chat
   * it goes on in, "" a new one. Throws in words for you.
   */
  start(assistant = NOBODY, goOn = '', { aloud = false } = {}) {
    if (this.now) return this.now;
    const missing = this.blocked();
    if (missing) throw new Error(missing);
    fs.mkdirSync(this.dir, { recursive: true });
    if (goOn) this.saveAgain(goOn);
    let e = goOn ? this.writer.load(goOn) : null;
    if (e && e.json.status === 'recording') throw new Error(tr("What was said in it before couldn't be saved yet. Its sound is kept. Is the disk full?"));
    if (goOn && !e) throw new Error(tr('This was deleted.'));
    if (goOn && this.writer.transcribing(goOn)) throw new Error(tr("It's still being written down."));
    const more = !!goOn;
    if (!e) e = HistoryEntry.create(crypto.randomUUID(), this.writer.model(), 0);
    if (!more || !('parts' in e.json)) e.counted();
    const chat = this.chat(e), part = more ? Math.max(1, Number(e.json.parts) || 1) : 0;
    Object.assign(e.json, { status: 'recording', chat: chat.json(), parts: part + 1 });
    delete e.json.finalFailed;
    delete e.json.transcribeFailed;
    const r = new Recording(this, e.id(), part, Math.round(e.duration() * 1000), chat);
    try {
      this.writer.save(e);
    } catch (ex) {
      r.discard();
      throw ex;
    }
    try {
      this.attachments.keepApart(e.id());
    } catch (ex) { // They go to nobody else meanwhile; what you say goes on.
      this.log('attachments: from another recording, still waiting: ' + ex.message);
    }
    this.now = r;
    this.shown = r.id;
    if (assistant !== NOBODY) {
      r.session.choose(assistant);
      if (aloud) r.session.aloud(true);
    }
    r.session.start();
    this.links.warm();
    this.log(`chat: recording started, ${this.access.title(this.access.which(false))}${more ? ', going on' : ''}`);
    if (aloud) r.speaker();
    this.follow(r);
    this.changed();
    return r;
  }

  /** You stopped, or it can't go on (why): what was said is kept either way. */
  stop(why = '') {
    const r = this.now;
    if (!r || r.stopped) return;
    if (why) r.cut = why;
    r.stopped = true;
    this.stopScreen?.(r.id);
    r.session.stop();
    this.microphone.close(); // Nothing more is heard.
    this.changed();
  }

  /** The recording that was stopped comes to its end at once; resolves when another one can begin. */
  async next() {
    const r = this.now;
    if (!r) return;
    r.session.hurry();
    for (const until = Date.now() + 5000; this.now === r && Date.now() < until; ) await new Promise((go) => setTimeout(go, 30));
  }

  /** The window was closed: a recording that goes on ends and is kept, and goes to nobody. After Stop it goes where it was meant to. */
  close(id) {
    const r = this.now;
    if (r && r.id === id) {
      if (!r.stopped) r.closed = true;
      r.stopped = true;
      this.stopScreen?.(r.id);
      r.session.stop();
      this.microphone.close();
    }
    if (this.shown === id) this.shown = '';
    this.changed();
  }

  /** The microphone couldn't be opened: as if it hadn't begun. */
  never(r) {
    if (r.isOver) return;
    r.isOver = true;
    this.stopScreen?.(r.id);
    r.session.drop();
    r.closeSpeaker();
    this.now = null;
    if (this.shown === r.id) this.shown = '';
    try {
      fs.closeSync(r.out);
      if (r.part === 0 && r.bytes === 0) this.delete(r.id);
      else {
        fs.rmSync(r.pcm, { force: true });
        this.note(r.id, (e) => Object.assign(e.json, { status: 'complete', parts: r.part }));
        this.shown = r.id;
      }
    } catch (ex) {
      this.log('chat: ' + ex.message);
    }
    this.sends.run(() => r.endCall());
    this.links.cool();
    this.changed();
  }

  /** Something still runs that must not be cut off. */
  working() {
    return !!this.now || this.busy.length > 0;
  }

  // ---------------------------------------------------------------- what you switch while it goes on

  aloud(on) {
    const r = this.now;
    if (!r) return;
    r.session.aloud(on);
    if (on && !r.isOver) r.speaker();
    else r.closeSpeaker();
    this.follow(r);
  }

  every(seconds) {
    if (this.now) this.now.session.every(seconds);
  }

  choose(assistant) {
    const r = this.now;
    if (!r) return;
    r.session.choose(assistant);
    r.away = '';
    if (assistant === NOBODY) {
      r.session.aloud(false);
      r.closeSpeaker();
    }
    this.follow(r);
  }

  translate(on) {
    if (this.now) this.now.session.translate(on);
  }

  send() {
    if (this.now) this.now.session.send();
  }

  /** The service and the call follow who is chosen and whether it's read aloud. */
  follow(r) {
    if (this.now !== r) return;
    const v = r.session.view(), who = v.aloud && v.assistant >= 0 ? v.assistant : NOBODY;
    this.sends.run(() => r.call(who));
    this.microphone.reopen(v.aloud && v.assistant !== NOBODY);
  }

  // ---------------------------------------------------------------- after Stop

  /** Everything the live service could write down is in. */
  ended(r) {
    this.microphone.close();
    r.closeSpeaker();
    const v = r.session.view(), chat = v.chat;
    r.isOver = true;
    try {
      fs.fsyncSync(r.out);
      fs.closeSync(r.out);
    } catch (ex) {
      this.log("chat: the sound's file: " + ex.message);
    }
    this.sends.run(() => r.endCall());
    const asItWas = Chat.from(chat.json()); // finish() marks what is handed over, also when it can't be saved then.
    const rest = chat.items.filter((i) => i.part === r.part && !i.request && !i.held && (i.who === 'GAP' || person(i)));
    const to = !r.cut && !r.closed ? v.assistant : NOBODY; // Cut off without your Stop: it may be half a sentence.
    // What the live service wrote is the text. The recording is written down only where it heard nothing: all of it, or the gaps.
    // With a recording of the screen in it each stretch is written down for itself: what was said in that goes nowhere yet.
    const whole = !chat.anyWords() && r.part === 0 && !r.session.screens.length;
    this.log(`chat: recording ended, ${Math.floor(r.ms() / 1000)} s${r.cut ? ', cut off: ' + r.cut : ''}${whole ? '' : ', kept as it was written down live'}`);
    let saved, moved = true;
    if (whole) {
      const sound = this.writer.recording(r.id);
      saved = this.finish(r, 'pending', chat, rest.map((i) => i.id), to);
      if (saved) {
        try {
          fs.mkdirSync(path.dirname(sound), { recursive: true });
          fs.renameSync(r.pcm, sound);
        } catch (ex) {
          moved = false;
          this.log("chat: the sound couldn't be moved: " + ex.message);
        }
      }
    } else {
      saved = this.finish(r, 'complete', chat, [], to);
      if (saved) this.keepSound(r.id, r.part, r.pcm);
    }
    this.now = null;
    if (!saved) {
      this.keepUnsaved(r.id, asItWas);
      this.trouble(r.id, tr('Not saved'), tr("%1$s Its sound is kept, and saving is tried again.", r.saveError));
      this.saveLater(r.id);
    }
    else if (r.cut) this.trouble(r.id, tr('The recording ended by itself'), tr('%1$s What was said until then is kept.', r.cut));
    this.links.cool();
    if (saved && whole) {
      this.hold(r.id);
      try {
        if (!moved) throw new Error(tr("The sound couldn't be moved to where it's written down from."));
        this.writer.write(r.id);
      } catch (ex) {
        this.written(r.id, ex.message);
      }
      this.release(r.id);
    } else if (saved) this.tail(r.id, r.part, r.ms());
    if (saved) this.translateRest(r.id);
    this.screenLeft(r, v.assistant);
    this.emit('ended', r.id);
    this.changed();
  }

  /** The chat goes into its note, with what is still to be done for it. */
  finish(r, status, chat, jobs, to) {
    const ended = Date.now();
    return r.write(status, (e) => {
      for (const j of jobs) chat.get(j).job = true;
      const any = chat.items.some((i) => i.job || (!i.request && !i.held && ((person(i) && !blank(i.text)) || (i.who === 'GAP' && i.part === r.part))));
      // Its whole sound is still to be written down: nothing stands in the chat yet that could be handed over.
      if (to !== NOBODY && (any || status === 'pending')) {
        const request = next(e.id(), chat);
        this.attachments.claimPending(request);
        flow.ask(e.json, { to, request, at: ended });
        for (const i of chat.items) if (!i.request && !i.held && (person(i) || i.job || (i.who === 'GAP' && i.part === r.part))) handTo(i, request, to);
      } else if (any) this.attachments.claimPending(r.id);
      else if (this.attachments.waits(r.id)) setImmediate(() => this.tell(r.id, tr('Nothing was said, so the screenshot went to nobody. Say more, and it goes along.')));
      this.put(e, chat);
      e.json.endedAt = ended;
      if (r.cut) {
        e.json.interrupted = true;
        flow.event(e.json, ended, 'ended without Stop: ' + r.cut);
      }
    });
  }

  /** The chat into its note, with its words where everything else looks for them. */
  put(e, chat) {
    const said = Chat.said(chat.items, this.names, false), pending = e.json.status === 'pending';
    e.json.chat = chat.json();
    if (said || !pending) e.json.text = pending ? '' : said;
    e.json.original = said;
  }

  /** For playing and for a redo, as long as recordings are kept. */
  keepSound(id, part, pcm) {
    try {
      if (part === 0 ? this.archive.retain(id, pcm) : this.archive.append(id, pcm)) return;
      this.log('chat: no room to keep the sound');
    } catch (ex) {
      this.log("chat: the sound isn't kept for playing: " + ex.message);
    }
    this.note(id, (e) => (e.json.soundLeft = true));
  }

  /** What the live service didn't get is written down from the recording; then it's handed over. */
  tail(id, part, length) {
    this.hold(id);
    const e = this.writer.load(id), chat = e ? this.chat(e) : new Chat();
    let from = -1, to = -1;
    for (const i of chat.items)
      if (i.job && i.part === part) {
        if (from < 0) from = Math.max(0, i.from - 300);
        to = i.to;
      }
    const pcm = this.file(id, part), end = Math.min(length, to + 500);
    this.work(async () => {
      let text = null;
      if (from >= 0 && end > from && this.openRouter.ready())
        try {
          text = await this.transcribe(pcm, from, end, 30_000, (c) => this.cost(id, c));
        } catch (ex) {
          this.log("chat: its end wasn't written down once more, the live text stays: " + ex.message);
        }
      this.change(id, (c) => replaceJobs(c, text));
      this.fill(id);
      this.ask(id);
      this.release(id);
    });
  }

  /** The writer: another try, why the last one failed. */
  writing(id, why) {
    this.waiting.set(id, why || '');
    this.changed();
  }

  /**
   * The writer: a recording is written down (failed null), or not. Returns whether somebody hears of it
   * here; false for what no window shows.
   */
  written(id, failed) {
    this.waiting.delete(id);
    const e = this.writer.load(id);
    if (!e || !e.json.chat) {
      this.changed();
      return this.shown === id || this.seenNow.has(id);
    }
    const before = this.chat(e), live = before.anyWords() && !before.items.some((i) => i.who === 'GAP');
    const text = failed === null ? e.text() : null, now = Date.now();
    try {
      this.writer.update(id, (x) => {
        const c = this.chat(x);
        if (failed === null) {
          replaceJobs(c, text);
          if (blank(text)) c.items = c.items.filter((i) => i.who !== 'GAP');
          // No live word and no mark stood there: what it is for it says itself.
          for (const a of flow.asks(x.json)) if (!c.items.some((i) => i.request === a.request)) for (const i of c.unsent()) handTo(i, a.request, a.to);
          delete x.json.finalFailed;
          if (blank(text) && live) x.json.status = 'complete'; // The live service heard words: they stay.
          this.put(x, c);
        } else if (live) {
          // Everything was written down live already: that's the text, and it goes on with it.
          replaceJobs(c, null);
          Object.assign(x.json, { status: 'complete', finalFailed: failed });
          delete x.json.transcribeFailed;
          this.put(x, c);
          x.json.raw = x.text();
          flow.event(x.json, now, 'the live text stays');
          const sound = this.writer.recording(id);
          if (fs.existsSync(sound)) {
            this.archive.retain(id, sound);
            fs.rmSync(sound, { force: true });
          }
        } else if (x.json.status === 'pending') {
          x.json.status = 'needs attention'; // Its job couldn't save that.
          flow.speechFailed(x.json, failed, now);
        }
      });
    } catch (ex) {
      this.log("chat: what was written down couldn't be saved: " + ex.message);
      this.trouble(id, tr('Not saved'), ex.message);
    }
    if (failed === null || live) this.run(() => this.ask(id));
    this.changed();
    return this.shown === id || this.seenNow.has(id) || live;
  }

  /** What the chat was meant for when it was stopped, and what you sent meanwhile: now it can go. */
  ask(id) {
    const e = this.writer.load(id);
    if (e) for (const a of flow.asks(e.json)) this.askOne(id, e, a);
  }

  askOne(id, e, ask) {
    const { to, request } = ask, late = Date.now() - ask.at > flow.AUTO_MS;
    // A part of it is still being written down: it goes when that's there too (fill).
    if (!late && this.chat(e).items.some((i) => i.who === 'GAP' && i.request === request && fs.existsSync(this.file(id, i.part)))) {
      // The next try can be hours away: when it has waited long enough, that is said then.
      if (this.askLater.has(request)) return;
      this.askLater.add(request);
      return void this.later(Math.max(0, ask.at + flow.AUTO_MS - Date.now()) + 1000, () => {
        this.askLater.delete(request);
        this.ask(id);
      });
    }
    let now = null;
    this.change(id, (c) => {
      if (late) ChatSession.mark(c, request, 'FAILED', tr("It wasn't written down until now, so it didn't go by itself."));
      now = c.copy();
    }, (x) => flow.ask(x.json, null, [request]));
    // You record on in this chat: change() left its note alone, and it would go once more after Stop.
    if (now && this.now && this.now.id === id) this.note(id, (x) => flow.ask(x.json, null, [request]));
    if (late || !now) return;
    const of = now.items.filter((i) => person(i) && i.request === request), text = Chat.said(of, Chat.english, true), marker = of.find((i) => i.screen);
    if (marker) return this.video(null, id, request, to, text, of[0].at, marker.screen, of, false);
    if (blank(text)) return this.nothingSaid(id, request);
    this.hand(null, id, request, to, text, 0, of[0].at, [], false);
  }

  /** It was written down, and there is nothing: what was to go along with it waits again. */
  nothingSaid(id, request) {
    try {
      const { picture, waits } = this.attachments.back(id, request);
      if (picture) this.tell(id, waits ? tr('Nothing was said, so the screenshot went to nobody. Say more, and it goes along.') : tr('The screenshot stays with the recording it was taken in.'));
    } catch (ex) {
      this.log('attachments: they stay with the message that had no words: ' + ex.message);
      this.tell(id, tr('The screenshot stays with the recording it was taken in.'));
    }
  }

  /** Something about what is attached in this chat: where you see it, else as a notification. */
  tell(id, text, bad = true, title = tr('Picture not sent')) {
    if (this.seenNow.has(id)) this.emit('told', { id, text, bad });
    else if (bad) this.trouble(id, title, text);
    this.changed();
  }

  // ---------------------------------------------------------------- recordings of the screen

  /** The connected assistants that can take one. */
  takers() {
    return this.offered && this.links.accepts ? this.offered().filter((a) => a >= 0 && this.links.accepts(a, 'recording')) : [];
  }

  /**
   * The one of this chat, as a window shows it; null when there is none and none can be made.
   * offer: one can be begun. there, going, ms, why: of the one there is, which waits for Delete or Send once it isn't going.
   * to: who can get it: the one chosen, else all that take one; named: it isn't the one chosen, so the button says who.
   */
  screen(id, chat, v) {
    if (!this.screens) return null;
    const takers = this.takers(), chosen = v ? v.assistant : withWhom(chat), offer = !!v && v.phase === 'RECORDING' && (chosen === NOBODY ? takers.length > 0 : takers.includes(chosen));
    const r = this.screens.of(id), to = takers.includes(chosen) ? [chosen] : r && takers.includes(r.for) ? [r.for] : takers;
    // Once it is on its way its message says how it stands; it is back when that failed.
    const message = r && chat.items.find((i) => i.screen === r.id), there = !!r && (!message || message.sent === 'FAILED' || message.sent === 'NO');
    if (!there) return offer ? { offer, there: false } : null;
    return { offer, there, id: r.id, going: r.going, ms: r.going ? Date.now() - r.at : r.ms, why: r.why, failed: !!message, to, named: to[0] !== chosen, sending: !!v && (v.sendingScreen || this.now.sendsAfter !== undefined) };
  }

  /** It began at that moment, in the recording going on. */
  screenBegins(r, at = Date.now()) {
    const { session } = r, { assistant } = session.view();
    const rec = this.screens.begin({ chat: r.id, part: r.part, from: r.ms(), at });
    rec.for = assistant;
    rec.from = session.screenBegins(rec.id, at);
    this.screens.save(rec);
    this.log('screen recording: begun');
    this.changed();
    return rec;
  }

  /** Its last piece is written. at: when it stopped. */
  screenEnded(rec, { to, ms, why = '' }) {
    const made = this.screens.end(rec.id, { to, ms, why });
    this.log(`screen recording: ${Math.round(ms / 1000)} s, ${Math.round((made ? this.screens.bytes(rec.id) : 0) / 1000)} kB${why ? ', ended by itself: ' + why : ''}`);
    if (!made) this.freeWords(rec, '');
    this.changed();
    return made;
  }

  /** What was said in it: "" goes along with what is sent next, KEPT stays here. */
  freeWords(rec, held) {
    const r = this.now;
    if (r && r.id === rec.chat && !r.isOver) return void r.session.screenIs(rec.id, held);
    this.change(rec.chat, (c) => {
      for (const i of c.items) if (i.held === rec.id && !i.request) i.held = held;
    });
  }

  /** You don't want it: the video goes, your words stay in the chat and go nowhere by themselves. */
  deleteScreen(id) {
    const rec = this.screens.of(id);
    if (!rec || rec.going) return;
    if (this.now && this.now.id === id) {
      this.now.session.keepsScreen();
      delete this.now.sendsAfter;
    }
    const s = this.of(id), message = s && s.chat.items.find((i) => i.screen === rec.id);
    const words = !!s && s.chat.items.some((i) => person(i) && !i.screen && (i.held === rec.id || (message && i.request === message.request)));
    // Its message that didn't get through: the words in it are as never sent.
    this.change(id, (c) => {
      const m = c.items.find((i) => i.screen === rec.id);
      if (!m) return;
      const { request } = m;
      c.remove(m);
      for (const i of c.items) if (i.request === request && i.who !== 'ASSISTANT') Object.assign(i, { request: '', handedTo: NOBODY, sent: 'NO', why: '', held: KEPT });
    });
    this.freeWords(rec, KEPT);
    this.screens.remove(rec.id);
    this.log('screen recording: deleted');
    this.tell(id, words ? tr('Screen recording deleted. What you said during it stays here, unsent.') : tr('Screen recording deleted.'), false);
    this.changed();
  }

  /** You send it, with everything you said that nobody has yet. to: one of those who can get it, null the only one. */
  sendScreen(id, to = null) {
    const rec = this.screens.of(id), s = rec && !rec.going ? this.of(id) : null;
    if (!s || !s.screen || !s.screen.there || s.screen.sending) return;
    const who = to ?? (s.screen.to.length ? s.screen.to[0] : NOBODY), message = s.chat.items.find((i) => i.screen === rec.id);
    if (who === NOBODY) return this.tell(id, tr('No connected assistant takes screen recordings. It stays here.'), true, tr('Screen recording not sent'));
    if (message) return this.sendAgain(id, message.request);
    if (s.view && s.view.phase === 'RECORDING') return this.now.session.sendsScreen(rec, who);
    if (this.now && this.now.id === id) return void (this.now.sendsAfter = who); // Its last words are still coming.
    if (!this.savedFirst(id)) return;
    let request = '', of = [];
    // A stretch that is being written down belongs to it: it goes once that is there (ask).
    const later = s.chat.items.some((i) => i.who === 'GAP' && !i.request && i.held !== KEPT && fs.existsSync(this.file(id, i.part)));
    const ok = this.change(id, (c) => {
      of = c.withScreen(rec.id);
      request = next(id, c);
      const m = new Item();
      Object.assign(m, { text: title(rec), sound: true, screen: rec.id, at: Date.now() });
      of.push(c.add(m));
      for (const i of of) handTo(i, request, who);
      for (const i of c.items) if (i.who === 'GAP' && !i.request && i.held !== KEPT) {
        if (later) handTo(i, request, who);
        else if (i.held === rec.id) i.held = '';
      }
    }, (x) => {
      if (later) flow.ask(x.json, { to: who, request, at: Date.now() });
    });
    if (!ok) return this.changeLost(id);
    try {
      this.attachments.claimPending(request);
    } catch (ex) {
      this.log("attachments: they don't go along: " + ex.message);
      this.tell(id, tr("What was attached couldn't be read: %1$s", ex.message));
    }
    if (later) this.fill(id); // When it wasn't begun yet.
    else this.video(null, id, request, who, Chat.said(of, Chat.english, true), of[0].at, rec.id, of, false);
  }

  /** The recording is over: who it was for, and whether you had sent it while its last words were still coming. */
  screenLeft(r, assistant) {
    const rec = this.screens && this.screens.of(r.id);
    if (!rec) return;
    if (assistant >= 0) {
      rec.for = assistant;
      this.run(() => this.screens.save(rec));
    }
    const asked = r.session.sendScreen ? r.session.sendScreen.to : r.sendsAfter;
    if (asked !== undefined) this.sendScreen(r.id, asked);
  }

  /**
   * A message with a recording of the screen. That takes a while to get there, so it goes beside the others, and its words
   * with it: what you say meanwhile doesn't wait. of: its items.
   */
  video(r, id, request, to, text, at, which, of, aloud, missed = [], words = null) {
    const rec = this.screens.get(which);
    this.hold(id);
    this.work(async () => {
      try {
        if (!rec) throw new Error(tr("The recording of the screen isn't on this computer any more."));
        const link = this.links.need(to), said = words || wordsOf(rec, of);
        const way = (why) => this.sent(id, request, 'SENDING', why);
        const video = await link.recording(request, { name: rec.name, type: VIDEO, file: this.screens.file(rec.id), recording: { ms: Math.round(rec.ms), words: said } }, way);
        way('');
        const parts = [], earlier = this.earlier(id, request, to);
        if (earlier) context(parts, 'What was said in this recording before, not sent to you until now:\n\n' + earlier);
        await this.attachments.settled(request);
        const inCall = !!r && aloud && r.callWith === to;
        await link.turn(request, inCall ? r.callId : '', text, at, inCall ? missed.map((m) => ({ n: m.number, upTo: m.upTo })) : [], parts, this.attachments.pasted(request), this.attachments.binaries(request), (names, refused) => this.lost(id, request, names, refused), () => {}, [video]);
      } catch (ex) {
        if (ex && ex.later) this.sent(id, request, 'SENDING', ex.message);
        else {
          const why = this.writer.withDetail(this.writer.friendly(ex), ex);
          this.log('screen recording: not sent: ' + why);
          this.sent(id, request, 'FAILED', why);
        }
      } finally {
        this.release(id);
      }
    });
  }

  /** The videos an assistant has answered to aren't needed any more, nor those that are with it for a week. */
  settleScreens(chat = '') {
    if (!this.screens) return;
    for (const rec of [...this.screens.all.values()]) {
      if (rec.going || (chat && rec.chat !== chat)) continue;
      const live = this.now && this.now.id === rec.chat ? this.now.session.view().chat : null, e = live ? null : this.writer.load(rec.chat);
      if (!live && !e) {
        if (!this.writer.exists(rec.chat)) this.screens.remove(rec.id); // Its chat was deleted.
        continue;
      }
      const m = (live || this.chat(e)).items.find((i) => i.screen === rec.id);
      if (m && (m.sent === 'ANSWERED' || (m.sent === 'THERE' && Date.now() - m.at > WEEK))) this.screens.remove(rec.id);
    }
  }

  /** The app was closed while the screen was recorded: what there is of it waits. Before the chats themselves (recoverFile). */
  recoverScreens() {
    if (!this.screens) return;
    const { kept, empty } = this.screens.recover();
    for (const r of kept) this.trouble(r.chat, tr('A screen recording ended by itself'), tr('The app was closed while it was made. What was recorded until then is kept: open it to delete or send it.'));
    for (const r of empty) this.trouble(r.chat, tr('Nothing of a screen recording is there'), tr('The app was closed before anything of it was recorded.'));
  }

  // ---------------------------------------------------------------- handing over

  /** Said to an assistant. r: the recording it's from, null after Stop. every: sent by itself every so many seconds. */
  hand(r, id, request, to, text, every, at, missed, aloud) {
    this.hold(id);
    const fail = (ex, what) => {
      const why = this.writer.withDetail(this.writer.friendly(ex), ex);
      this.log(`chat: ${what}: ${why}`);
      this.sent(id, request, 'FAILED', why);
    };
    if (to === BUILT_IN) {
      this.work(async () => {
        try {
          await this.attachments.settled(request);
          const s = this.of(id);
          if (!s) return;
          const a = await this.builtIn(s.chat, request, aloud, this.names);
          this.record(id, a);
          if (!a.parts.length) throw new Error(tr('The text model returned nothing. Try again.'));
          for (const p of a.parts) this.answer(id, request, BUILT_IN, 0, p.text, p.insert, p.title, false);
        } catch (ex) {
          fail(ex, 'the built-in assistant failed');
        } finally {
          this.release(id);
        }
      });
      return;
    }
    this.sends.run(async () => {
      try {
        const parts = [];
        if (every > 0) context(parts, `Sent by itself, as every ${every % 60 ? every + ' seconds' : every === 60 ? 'minute' : every / 60 + ' minutes'}: the user asked for that while they talk. It isn't necessarily addressed to you; answer when there is something to say.`);
        const earlier = this.earlier(id, request, to);
        if (earlier) context(parts, 'What was said in this recording before, not sent to you until now:\n\n' + earlier);
        const inCall = !!r && r.callWith === to;
        await this.attachments.settled(request);
        await this.links.need(to).turn(request, inCall ? r.callId : '', text, at, inCall ? missed.map((m) => ({ n: m.number, upTo: m.upTo })) : [], parts, this.attachments.pasted(request), this.attachments.binaries(request), (names, refused) => this.lost(id, request, names, refused), () => this.sent(id, request, 'SENDING', tr('The screenshot is still on its way.')));
      } catch (ex) {
        // It's kept, and goes by itself once there's a connection.
        if (ex && ex.later) this.sent(id, request, 'SENDING', ex.message);
        else fail(ex, 'not sent');
      } finally {
        this.release(id);
      }
    });
  }

  /** Pictures that didn't get through: the words go without them, and you are told. */
  lost(id, request, names, refused) {
    const which = names.join(', '), again = this.attachments.lost(id, request, names, !refused);
    const text = again ? tr("%1$s didn't get through. Your words go without it; it goes along with what you say next here.", which) : refused ? tr("%1$s wasn't taken there. Your words go without it.", which) : tr("%1$s didn't get through. Your words go without it.", which);
    this.log(`chat: ${names.length} picture(s) didn't get through`);
    this.tell(id, text);
  }

  /** What was handed to others before an assistant's first message in this chat, "" when it isn't its first or there is nothing. */
  earlier(id, request, to) {
    const s = this.of(id), before = [];
    if (!s) return '';
    for (const i of s.chat.items) {
      if (person(i) && i.request === request) break;
      if ((i.who === 'ASSISTANT' && i.number === to) || (person(i) && i.handedTo === to)) return '';
      if (i.who !== 'GAP' && (!i.held || i.request) && !i.screen && !blank(i.text)) before.push(i); // What belongs to a recording of the screen goes only with that.
    }
    return before.map((i) => `${i.who === 'ASSISTANT' ? this.name(i) : Chat.english(i)}: ${i.text.trim()}`).join('\n\n');
  }

  /** What an answer of the built-in one cost, on the chat's note. */
  record(id, a) {
    const by = a.by;
    this.note(id, (e) => {
      e.beginRequest();
      e.json.unconfirmed = Math.max(0, (Number(e.json.unconfirmed) || 0) - 1);
      e.json.requests = (Number(e.json.requests) || 0) + 1;
      if (by.anthropic) e.addCost('anthropicCost', by.cost);
      else {
        e.charge(by.cost);
        e.addCost('textCost', by.cost);
        e.json.textModel = by.model;
      }
      if (a.jev !== null && a.jev !== undefined) {
        e.charge(a.jev);
        e.addCost('jevCost', a.jev);
      }
      e.step('refine', by.model, 0, by.cost, null);
      if (a.template) flow.event(e.json, Date.now(), 'template: ' + a.template);
      if (by.fallback) flow.event(e.json, Date.now(), `Anthropic failed (${by.fallback}); OpenRouter answered`);
    });
  }

  /** Something was read aloud: counted at list price at once, and as what OpenRouter charged once it says so. */
  read(id, by, characters, generation) {
    if (!by.model) return; // The computer's own voice is free.
    const about = by.perCharacter() * characters;
    const noted = this.note(id, (e) => e.chargeVoice(by.model, about));
    this.prices.run(async () => {
      const g = await this.generation(generation).catch(() => null);
      if (!noted && !this.note(id, (e) => e.chargeVoice(by.model, about))) return;
      if (g && g.cost !== null) this.note(id, (e) => e.voiceIs(about, g.cost));
    });
  }

  /** Whether a request given up is billed only OpenRouter knows; when it doesn't say, the sum is marked as incomplete. */
  givenUp(id, by, generation) {
    if (!by.model || !this.note(id, (e) => e.charge(null)) || !generation) return;
    this.prices.run(async () => {
      const g = await this.generation(generation).catch(() => null);
      if (!g || g.cost === null) return;
      this.note(id, (e) => {
        e.json.unpriced = Math.max(0, (Number(e.json.unpriced) || 0) - 1);
        if (!g.cost) return;
        e.charge(g.cost);
        e.addCost('voiceCost', g.cost);
        e.json.voiceModel = by.model;
      });
    });
  }

  cost(id, c) {
    this.note(id, (e) => e.charge(c));
  }

  note(id, what) {
    try {
      this.writer.update(id, what);
      return true;
    } catch (ex) {
      this.log("chat: its note couldn't be changed: " + ex.message);
      return false;
    }
  }

  /**
   * After Stop you click an assistant: what wasn't handed over yet goes to it; when all of it was, the
   * whole of what was said, once more.
   */
  give(id, to) {
    if (this.now && this.now.id === id) return; // Then choose() is meant.
    if (!this.savedFirst(id)) return;
    const e = this.writer.load(id);
    if (!e) return;
    // Its final text, or a part of it, is a moment away: it goes when that's there (ask).
    let later = e.json.status === 'pending' || this.chat(e).items.some((i) => i.job || (i.who === 'GAP' && this.filling(id, i)));
    // Messages that still wait for their words: this one gets them, but for recordings of the screen, which were sent as such.
    const recorded = (request) => this.chat(e).items.some((i) => i.request === request && i.screen);
    const waiting = flow.asks(e.json).map((a) => a.request), stay = waiting.filter(recorded), taken = waiting.filter((r) => !stay.includes(r));
    // Between two tries to write it down, too: it waited for that before.
    later ||= this.chat(e).items.some((i) => i.who === 'GAP' && taken.includes(i.request) && fs.existsSync(this.file(id, i.part)));
    let request = '', text = '', at = 0;
    this.change(id, (c) => {
      // You deleted the video they belonged to, and click now: they go too. Those of one that waits don't.
      let of = c.items.filter((i) => person(i) && i.sent === 'NO' && !i.request && (!i.held || i.held === KEPT) && !blank(i.text));
      if (of.length && taken.length) of = c.items.filter((i) => of.includes(i) || (person(i) && !blank(i.text) && taken.includes(i.request)));
      if (!of.length) of = c.items.filter((i) => person(i) && !i.sound && !blank(i.text) && (i.request ? !stay.includes(i.request) : !i.held));
      const waits = (i) => (i.job || i.who === 'GAP') && (!i.held || i.held === KEPT) && (!i.request || taken.includes(i.request));
      if (!of.length && !(later && (e.json.status === 'pending' || c.items.some(waits)))) return;
      request = next(id, c);
      for (const i of of) {
        if (!i.request && !i.dictated) i.dictated = request;
        if (i.held === KEPT) i.held = '';
        handTo(i, request, to);
      }
      // A stretch that isn't written down yet belongs to that text, also when it can't go along.
      for (const i of c.items) if (i.who === 'GAP' && !i.request && !i.dictated && (!i.held || i.held === KEPT)) i.dictated = request;
      if (later) for (const i of c.items) if ((i.job || i.who === 'GAP') && (!i.held || i.held === KEPT) && (!i.request || taken.includes(i.request))) handTo(i, request, to);
      text = Chat.said(of, Chat.english, true);
      at = of.length ? of[0].at : Date.now();
    }, (x) => {
      // Another one was clicked before it went: only that one gets it.
      if (request) flow.ask(x.json, later ? { to, request, at: Date.now() } : null, taken);
    });
    if (!request) {
      const left = this.screens && this.screens.of(id);
      if (left) this.tell(id, tr('What you said belongs to the screen recording: it goes when you send that.'), true, tr('Screen recording not sent'));
      return;
    }
    try {
      for (const from of taken.length ? taken : [id]) this.attachments.share(from, request);
      this.attachments.claimPending(request);
    } catch (ex) {
      this.sent(id, request, 'FAILED', this.writer.friendly(ex));
      return;
    }
    if (!later) this.hand(null, id, request, to, text, 0, at, [], false);
  }

  /** Nothing goes to anybody that isn't in its note: it couldn't be followed there. */
  savedFirst(id) {
    if (this.unsaved.has(id)) this.saveAgain(id);
    if (!this.unsaved.has(id)) return true;
    this.trouble(id, tr('Not sent'), tr("This recording isn't saved yet. Is the disk full? Click again once it is saved."));
    return false;
  }

  /** The recording's sound goes to an assistant, as a message of its own in its chat. */
  giveSound(id, to) {
    if (!this.writer.load(id) || (this.now && this.now.id === id)) return;
    if (!this.savedFirst(id)) return;
    const text = tr('The sound of this recording (%1$s)', this.soundFile.length(id));
    let request = '';
    this.change(id, (c) => {
      const i = new Item();
      Object.assign(i, { text, sound: true, at: Date.now() });
      c.add(i);
      handTo(i, (request = next(id, c)), to);
    });
    if (request) this.sound(id, request, to, text);
  }

  sound(id, request, to, text) {
    this.hold(id);
    this.work(async () => {
      let made = null;
      try {
        if (!this.links.accepts(to, 'files')) throw new Error(tr("%1$s doesn't take files.", this.name(to)));
        made = await this.soundFile.make(id);
        const size = fs.statSync(made).size;
        if (size > this.soundFile.MOST) throw new Error(tr('The sound is too large to send: %1$d MB, at most %2$d MB.', Math.round(size / 1e6), Math.round(this.soundFile.MOST / 1e6)));
        const parts = [], earlier = this.earlier(id, request, to);
        if (earlier) context(parts, 'What was said in this recording:\n\n' + earlier);
        await this.links.need(to).turn(request, '', text, Date.now(), [], parts, [], [{ kind: 'file', name: path.basename(made), type: this.soundFile.TYPE, bytes: null, file: made }]);
      } catch (ex) {
        if (ex && ex.later) this.sent(id, request, 'SENDING', ex.message);
        else {
          this.log("chat: the sound didn't go: " + ex.message);
          this.sent(id, request, 'FAILED', this.writer.withDetail(this.writer.friendly(ex), ex));
        }
      } finally {
        this.soundFile.done(made);
        this.release(id);
      }
    });
  }

  /** A message that didn't get there, or got no answer: once more, as a new one. */
  sendAgain(id, request) {
    const s = this.of(id);
    const of = s ? s.chat.items.filter((i) => person(i) && i.request === request) : [];
    if (!of.length || of[0].sent !== 'FAILED') return;
    const to = of[0].handedTo, again = next(id, s.chat), text = Chat.said(of, Chat.english, true);
    this.change(id, (c) => {
      for (const i of c.items) if (person(i) && i.request === request) handTo(i, again, to);
    });
    const screen = of.find((i) => i.screen);
    if (of[0].sound && !screen) return void this.sound(id, again, to, text);
    try {
      this.attachments.share(request, again);
    } catch (ex) {
      this.log("chat: what was attached couldn't be read: " + ex.message);
      return this.sent(id, again, 'FAILED', tr("What was attached couldn't be read: %1$s", ex.message));
    }
    const r = this.now, aloud = !!r && r.id === id && r.session.view().aloud;
    if (screen) return this.video(aloud ? r : null, id, again, to, text, of[0].at, screen.screen, of, aloud);
    this.hand(aloud ? r : null, id, again, to, text, 0, of[0].at, [], aloud);
  }

  // ---------------------------------------------------------------- what comes back

  /** The chat a message is from: everything before its number. "" when it's no chat's. */
  static chatOf(request) {
    const m = /^(.{36})-\d+$/.exec(String(request || ''));
    return m ? m[1] : '';
  }

  knows(request) {
    const id = Hub.chatOf(request), e = id ? this.writer.load(id) : null;
    return !!e && !!e.json.chat;
  }

  /** From a link: a part of an answer (request "": news in the call), or a text to insert. Returns whether it's kept. */
  came(from, number, request, ofCall, text, insert, title, more) {
    const r = this.now;
    if (!request) {
      if (!r || !r.callId || ofCall !== r.callId) return false;
      return this.answer(r.id, '', from, number, text, insert, title, false);
    }
    return this.knows(request) ? this.answer(Hub.chatOf(request), request, from, number, text, insert, title, more) : false;
  }

  answer(id, request, from, number, text, insert, title, more) {
    const r = this.now;
    if (r && r.id === id && !r.isOver) {
      r.session.answer(request, from, number, text, insert, title || '', more);
      return true;
    }
    if (this.unsaved.has(id)) this.saveAgain(id);
    if (insert && number > 0 && this.unsaved.has(id)) return false; // The link keeps a text to insert and brings it again.
    const kept = this.change(id, (c) => {
      if (number > 0 && c.items.some((i) => i.who === 'ASSISTANT' && i.lastNumber === number && i.number === from)) return; // Again.
      ChatSession.put(c, request, from, number, text, insert, title || '', more, Date.now());
    });
    if (kept) this.emit('answer', id);
    return kept;
  }

  /** How far a message is. */
  sent(id, request, state, why = '') {
    const r = this.now;
    if (r && r.id === id && !r.isOver) r.session.sent(request, state, why);
    else this.change(id, (c) => ChatSession.mark(c, request, state, why));
    if (state === 'ANSWERED') this.settleScreens(id);
    if (state === 'FAILED' && !this.seenNow.has(id)) this.trouble(id, tr('Not sent or not answered'), why);
  }

  /** The window goes away by itself, and a message in it didn't get there: that isn't lost sight of. */
  leftFailed(id) {
    const e = this.writer.load(id), bad = e && this.chat(e).items.find((i) => person(i) && i.sent === 'FAILED');
    if (bad) this.trouble(id, tr('Not sent or not answered'), bad.why);
  }

  /** The assistant's connection, for the chat going on: trouble "" while it's there. */
  connection(assistant, trouble) {
    const r = this.now;
    if (!r || r.session.view().assistant !== assistant || r.awayWhy === trouble) return;
    r.awayWhy = trouble;
    r.away = trouble ? tr('No connection to %1$s: %2$s', this.name(assistant), trouble) : '';
    this.changed();
  }

  /** You took an assistant's text (inserted or copied it): it's told. */
  took(i) {
    if (!i || i.who !== 'ASSISTANT' || i.number < 0 || !(i.lastNumber > 0)) return;
    this.sends.run(() => {
      const l = this.links.quietly(i.number);
      if (l) l.heard(i.lastNumber);
    });
  }

  /** You saw what assistants put there: the texts, the chat. */
  seen(id, texts, talk) {
    const r = this.now;
    if (r && r.id === id) return r.session.seen(texts, talk);
    const s = this.of(id), mine = (i) => i.fresh && (i.insert ? texts : talk);
    if (s && s.chat.items.some(mine)) this.change(id, (c) => c.items.forEach((i) => mine(i) && (i.fresh = false)));
    this.resolved(id);
  }

  translateAgain(id, item) {
    if (this.now && this.now.id === id) return this.now.session.translateAgain(item);
    const s = this.of(id), i = s && s.chat.get(item);
    if (i) this.translateItem(id, i);
  }

  /** Translations that were still on their way when the recording (or the app) ended. */
  translateRest(id) {
    const e = this.writer.load(id);
    if (e) for (const i of this.chat(e).items) if (i.trWaits) this.translateItem(id, i);
  }

  translateItem(id, i) {
    const models = this.access.models((c) => this.note(id, (e) => {
      e.charge(c);
      e.addCost('translateCost', c);
    }));
    this.change(id, (c) => {
      const x = same(c, i);
      if (!x) return;
      x.trFailed = models ? '' : tr('no key for translating');
      x.trWaits = !!models;
    });
    if (!models) return;
    this.hold(id);
    this.work(async () => {
      let got = '', why = '';
      try {
        got = await new TalkText(models).translate(i.text, i.lang, i.trLang, []);
      } catch (ex) {
        why = this.writer.friendly(ex);
      }
      if (words.of(got).join(' ') === words.of(i.text).join(' ')) got = '';
      this.change(id, (c) => {
        const x = same(c, i);
        if (!x) return;
        x.trWaits = false;
        if (!why) x.tr = got;
        x.trFailed = why;
      });
      this.release(id);
    });
  }

  /** Puts a text into the text's own place: from a bubble, or changed by you. What was there stays as another version. */
  text(id, from, title, text, over) {
    if (!this.change(id, (c) => c.text(from, title, text, over, Date.now()))) this.changeLost(id);
  }

  edit(id, item, text) {
    const kept = this.change(id, (c) => {
      const i = c.get(item);
      if (i) i.text = text;
    });
    if (!kept) this.changeLost(id);
  }

  changeLost(id) {
    this.trouble(id, tr('Not saved'), tr("Your change couldn't be saved. Is the disk full?"));
  }

  // ---------------------------------------------------------------- changing a kept chat

  /** The one going on is changed in its session. Returns whether it's kept. */
  change(id, what, note = null) {
    const r = this.now;
    if (r && r.id === id && !r.isOver) {
      r.session.change(what);
      return true;
    }
    if (this.unsaved.has(id)) {
      what(this.unsaved.get(id)); // It's in what will be saved.
      this.changed();
      return true;
    }
    try {
      this.writer.update(id, (e) => {
        const c = this.chat(e);
        what(c);
        this.put(e, c);
        if (note) note(e);
      });
      this.changed();
      return true;
    } catch (ex) {
      this.log("chat: a change couldn't be saved: " + ex.message);
      return false;
    }
  }

  hold(id) {
    this.busy.push(id);
    this.changed();
  }

  release(id) {
    const at = this.busy.indexOf(id);
    if (at >= 0) this.busy.splice(at, 1);
    this.changed();
  }

  // ---------------------------------------------------------------- stretches that aren't written down

  /** A stretch of a recording's sound, by the accurate model. "" when it's only silence. soniox: the recording on which it's noted when your own key for Soniox does what OpenRouter can't; '': it doesn't. */
  async transcribe(pcm, from, to, maxMs, cost, signal, model = this.writer.model(), hints = this.writer.hintWords(), soniox = '') {
    const part = path.join(this.tmp, `part-${crypto.randomUUID()}.pcm`);
    try {
      cut(pcm, part, from * BYTES_PER_MS, to * BYTES_PER_MS);
      const size = fs.statSync(part).size;
      if (size < audioFiles.BYTES_PER_SECOND / 5 || audioFiles.silent(part)) return '';
      const text = [], budget = this.openRouter.control(maxMs, signal);
      for (let at = 0; at < size - (size % 2); ) {
        const chunk = audioFiles.readChunk(part, at);
        let r;
        const began = Date.now();
        try {
          r = await this.openRouter.transcribe(chunk.wav, model, hints, budget);
        } catch (ex) {
          if (!soniox || ex.name === 'Cancelled' || budget.cancelled() || !this.soniox || !this.soniox.ready()) throw ex;
          this.log("chat: OpenRouter couldn't write a part down, now with Soniox: " + ex.message);
          const why = this.writer.withDetail(this.writer.friendly(ex), ex), then = Date.now();
          try {
            r = await this.soniox.transcribe(chunk.wav, hints, budget);
          } catch (no) {
            if (no.name === 'Cancelled') throw no;
            throw new Error(this.soniox.both(why, no), { cause: ex });
          }
          // It says which service had the sound, and what that cost.
          this.note(soniox, (e) => {
            flow.log(e.json, began, 'speech', model + ' · a stretch', then - began, why);
            flow.log(e.json, then, 'speech', this.soniox.MODEL + ' · a stretch', Date.now() - then, null);
            e.json.fallbackUsed = this.soniox.MODEL;
            e.addCost('sonioxCost', r.cost);
          });
        }
        cost(r.cost);
        if (!blank(r.text)) text.push(r.text.trim());
        at = chunk.nextOffset;
      }
      return text.join(' ');
    } finally {
      fs.rmSync(part, { force: true });
    }
  }

  /** Writes down what no live service heard; what fails stays marked, with a retry. */
  fill(id) {
    if ((this.now && this.now.id === id) || this.writer.transcribing(id)) return;
    const e = this.writer.load(id);
    if (!e || e.json.status === 'pending') return;
    let any = false;
    for (const g of this.chat(e).items) {
      if (g.who !== 'GAP') continue;
      any = true;
      const pcm = this.file(id, g.part), key = `${id}/${g.part}/${g.from}`;
      if (!fs.existsSync(pcm) || this.fillingNow.has(key)) continue;
      this.fillingNow.add(key);
      this.hold(id);
      const { from, to, part } = g, { networks } = this;
      this.work(async () => {
        let text = null, why = '';
        try {
          if (!this.openRouter.ready()) throw new Error(tr('Writing it down afterwards needs an OpenRouter key or the cloud.'));
          text = await this.transcribe(pcm, from, to, 60_000, (c) => this.cost(id, c), undefined, undefined, undefined, id);
        } catch (ex) {
          why = this.writer.withDetail(this.writer.friendly(ex), ex);
        }
        const kept = this.change(id, (c) => {
          for (const i of [...c.items]) {
            if (i.who !== 'GAP' || i.part !== part || i.from !== from) continue;
            if (text === null) {
              i.why = why;
              if (i.request && i.sent === 'SENDING') ChatSession.mark(c, i.request, 'SENDING', why); // It waits for this.
            } else if (blank(text)) c.items.splice(c.items.indexOf(i), 1);
            else Object.assign(i, { who: 'ME', text, why: '' });
          }
        });
        this.fillingNow.delete(key);
        this.release(id);
        if (!kept) return;
        this.settleSound(id);
        this.ask(id);
        // The network changed while this was still trying over the old one.
        if (text === null && this.networks !== networks) this.fill(id);
        else if (text === null) this.fillLater(id);
        else this.fillTries.delete(id);
      });
    }
    if (!any) this.settleSound(id);
  }

  /** What failed is tried again by itself, later each time, also when the network stays the same. */
  fillLater(id) {
    if (this.fillWaits.has(id)) return;
    this.fillWaits.add(id);
    this.fillTries.set(id, (this.fillTries.get(id) || 0) + 1);
    this.later(flow.againMs(this.fillTries.get(id)), () => {
      this.fillWaits.delete(id);
      this.fill(id);
    });
  }

  /** The recording's own file goes once everything in it is written down. */
  settleSound(id) {
    const e = this.writer.load(id), c = e ? this.chat(e) : new Chat();
    if (!e && this.writer.exists(id)) return; // Its note can't be read: the sound is all there is.
    if (e && e.json.status === 'recording' && !(this.now && this.now.id === id)) return; // Its end isn't saved yet.
    for (const f of this.files()) {
      const name = path.basename(f);
      if (!name.startsWith(id + '.') || (this.now && this.now.pcm === f)) continue;
      if (!c.items.some((i) => (i.who === 'GAP' || i.job) && name === `${id}.${i.part}.pcm`)) fs.rmSync(f, { force: true });
    }
  }

  /** A recording that couldn't be saved when it ended (a full disk): its note says it's still going on. */
  saveAgain(id) {
    if (this.now && this.now.id === id) return;
    const e = this.writer.load(id);
    if (!e || e.json.status !== 'recording') return;
    const chat = this.unsaved.get(id);
    if (chat) {
      try {
        this.writer.update(id, (x) => this.put(x, chat));
        this.unsaved.delete(id);
      } catch (ex) {
        this.log("chat: a recording still couldn't be saved: " + ex.message);
        return this.saveLater(id);
      }
    }
    const f = this.file(id, Math.max(0, Number(e.json.parts || 1) - 1));
    if (fs.existsSync(f) && this.recoverFile(f, true)) this.run(() => this.fill(id));
  }

  /** What was said, as it stood when the recording ended: shown and changed here until there's room for it. */
  keepUnsaved(id, chat) {
    this.unsaved.set(id, chat);
  }

  saveLater(id) {
    this.later(20_000, () => this.saveAgain(id));
  }

  /**
   * Recordings that couldn't be written down are tried again by themselves, one after the other, the newest
   * first: when it's time (note-flow's againAt), which is looked at from the app's start on, and at once when
   * the network changed since the last try. Only written down: what is old goes to no assistant by itself. Not while
   * something is being recorded, and not without a network. notBefore: ms from now.
   */
  writeAgain(notBefore = 0) {
    clearTimeout(this.again);
    this.again = null;
    const look = (ms) => (this.again = this.later(ms, () => this.writeAgain()));
    if (notBefore > 0) return void look(notBefore);
    const waits = this.writer.unfinished();
    if (this.writer.busy()) return; // Its end comes here.
    let next = Infinity;
    for (const id of waits) {
      const e = this.writer.load(id), at = Date.now(), t = this.tried.get(id);
      let due = e ? flow.againAt(e.json) : -1;
      if (due < 0) continue;
      let last = Number(e.json.speechLastTry) || 0;
      if (t && t.at > last) due = (last = t.at) + flow.againMs(t.tries); // How it went couldn't be saved.
      this.networkAt = Math.min(this.networkAt, at); // Once for each change, also with the clock set back since.
      // The network is another one, or the clock was set back. Not what the app was stopped in: it may be why.
      if (last > at || (last < this.networkAt && !e.json.speechCut)) due = at;
      const wait = due - at;
      if (wait > 0) {
        next = Math.min(next, wait);
        continue;
      }
      if (this.now) {
        next = Math.min(next, 60_000);
        break;
      }
      if (offline() || !this.openRouter.ready()) return; // The network's return comes here, and the next start.
      this.tried.set(id, { at, tries: Math.max(t ? t.tries : 0, Number(e.json.speechTries) || 0) + 1 });
      try {
        this.writer.write(id, true);
      } catch (ex) {
        if (t) this.tried.set(id, t); // That was no try.
        else this.tried.delete(id);
        this.log("chat: a recording isn't tried again now: " + ex.message);
        look(15 * 60_000);
      }
      return;
    }
    if (next < Infinity) look(next);
  }

  fillAll() {
    this.writeAgain();
    for (const id of new Set(this.files().map((f) => path.basename(f).split('.')[0]))) {
      this.saveAgain(id);
      this.fill(id);
    }
  }

  /** One recording of yours, and nothing of it went anywhere: it can be written down as a whole again. */
  redoable(id) {
    const e = this.writer.load(id);
    if (!e || (this.now && this.now.id === id) || Number(e.json.parts || 1) > 1) return false;
    return this.chat(e).items.every((i) => i.sound || (i.who === 'ME' && !i.request && !i.tr && !i.held));
  }

  /** The more accurate pass once more, with another model if one is given: its sound is in the archive. */
  finalAgain(id, model = '') {
    try {
      const e = this.writer.load(id);
      if (!e) return;
      const sound = this.writer.recording(id);
      if (!fs.existsSync(sound)) {
        const kept = this.archive.get(id);
        if (!kept) throw new Error(tr('Audio has expired or was deleted. Text is still saved.'));
        fs.mkdirSync(path.dirname(sound), { recursive: true });
        fs.copyFileSync(kept, sound);
        const ok = this.change(id, (c) => {
          for (const i of c.items) if (i.who === 'ME' && !i.sound) i.job = true;
        }, (x) => {
          Object.assign(x.json, { status: 'pending', text: '', offset: 0 });
          if (model) x.json.model = model;
          delete x.json.finalFailed;
        });
        if (!ok) throw new Error(tr("Its note couldn't be changed."));
      }
      this.writer.write(id);
    } catch (ex) {
      this.note(id, (x) => (x.json.finalFailed = this.writer.friendly(ex)));
      this.changed();
    }
  }

  // ---------------------------------------------------------------- the app's start

  /** A recording the app was closed in is there with what was said; nothing of it goes anywhere by itself. */
  recover() {
    this.run(() => this.recoverScreens());
    for (const f of this.files()) this.run(() => this.recoverFile(f));
    this.run(() => this.writeOn());
    this.run(() => this.settleMessages());
    this.run(() => this.settleScreens());
    this.run(() => this.fillAll());
  }

  /** f: the sound of a recording that never came to its end. here: it was this run of the app that couldn't save it. */
  recoverFile(f, here = false) {
    const [id, number] = path.basename(f).split('.');
    if (this.now && this.now.pcm === f) return;
    const e = this.writer.load(id), stat = fs.statSync(f);
    if (!e) {
      // Its chat was deleted, or its note is unreadable: only the first may lose its sound.
      if (this.writer.exists(id)) this.trouble(id, tr("A recording can't be read"), tr('Its sound is kept: %1$s', f));
      else fs.rmSync(f, { force: true });
      return;
    }
    if (e.json.status !== 'recording') return;
    const part = Math.max(0, Number(e.json.parts || 1) - 1);
    if (Number(number) !== part) return; // An earlier part's, kept for a stretch that still waits: it was over.
    const length = Math.floor(stat.size / BYTES_PER_MS), closedAt = Math.round(stat.mtimeMs);
    const saved = this.change(id, (c) => {
      let heard = 0;
      for (const i of c.items) {
        if (i.part === part) heard = Math.max(heard, i.to);
        i.open = false;
      }
      if (length - heard < 800) return;
      for (const s of stretches(heard, length, this.screens ? this.screens.ranges(id, part) : [])) {
        const g = new Item();
        Object.assign(g, { who: 'GAP', at: closedAt, part, ...s });
        c.add(g);
      }
    }, (x) => {
      Object.assign(x.json, { status: 'complete', interrupted: true, endedAt: closedAt, duration: Math.max(x.duration(), length / 1000) });
      flow.event(x.json, Date.now(), here ? "it couldn't be saved when it ended; saved now" : 'the app was closed while it was recorded');
    });
    if (!saved) {
      if (!here) this.trouble(id, tr('Not saved'), tr("What was recorded when the app was closed couldn't be saved. Its sound is kept, and saving is tried again."));
      this.saveLater(id);
      return false;
    }
    this.keepSound(id, part, f);
    if (here) {
      this.log('chat: a recording that could not be saved is saved now');
      return true;
    }
    this.trouble(id, tr('A recording ended by itself'), tr('The app was closed around %1$s. What was said until then is kept.', new Date(closedAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })));
  }

  /** Recordings the app was closed in while their final text was being made: it goes on, or says that it waits for you. */
  writeOn() {
    for (const id of this.writer.markOrphans()) {
      const e = this.writer.load(id);
      if (!e) continue;
      try {
        if (e.json.interrupted || Date.now() - flow.recordedAt(e.json) > flow.AUTO_MS) throw new Error('too old to go on by itself');
        this.writer.write(id);
      } catch (ex) {
        this.log('chat: a recording whose writing down was cut off waits: ' + ex.message);
        this.trouble(id, tr('Not written down yet.'), tr('The app was closed before it was done.'));
      }
    }
  }

  /** What says it's on its way though nothing sends it any more (the app was closed): it's in your hands. */
  settleMessages() {
    for (const e of this.writer.recent()) {
      const j = e.json, id = e.id();
      if (!j.chat || (this.now && this.now.id === id)) continue;
      this.translateRest(id);
      if (j.status === 'recording') {
        if (fs.existsSync(this.file(id, Math.max(0, Number(j.parts || 1) - 1)))) continue; // It couldn't be saved a moment ago: that's tried again (saveLater).
        this.note(id, (x) => (x.json.status = 'complete')); // Its sound is gone.
      }
      // Those that wait for their words go, or say that they didn't. The others beside them: nobody is at them any more.
      const waiting = flow.asks(j).map((a) => a.request), lost = new Set();
      if (waiting.length && j.status !== 'pending' && j.status !== 'needs attention') this.ask(id);
      for (const i of this.chat(e).items) {
        if (!person(i) || i.sent !== 'SENDING' || waiting.includes(i.request)) continue;
        const l = i.handedTo >= 0 ? this.links.quietly(i.handedTo) : null;
        if (!l || !l.has(i.request)) lost.add(i.request);
      }
      for (const request of lost) this.sent(id, request, 'FAILED', tr('The app was closed before it was done.'));
    }
  }

  /** The assistant a call is going on with (its link can't be changed then), NOBODY without one. */
  callWith() {
    return this.now ? this.now.callWith : NOBODY;
  }

  // ---------------------------------------------------------------- deleting

  delete(id) {
    if (this.now && this.now.id === id) throw new Error(tr("It's being recorded. Stop it first."));
    if (this.writer.transcribing(id)) this.writer.discard(id);
    this.writer.delete(id);
    this.archive.delete(id);
    fs.rmSync(this.writer.recording(id), { force: true });
    this.attachments.deleteNote(id);
    if (this.screens) this.screens.deleteChat(id);
    this.unsaved.delete(id);
    for (const f of this.files()) if (path.basename(f).startsWith(id + '.')) fs.rmSync(f, { force: true });
    this.resolved(id);
    if (this.shown === id) this.shown = '';
    this.changed();
  }

  /** What went wrong, for whoever isn't looking at it. An answer isn't told (docs/PRINCIPLES.md, 16): it's in the chat. */
  trouble(id, title, text) {
    this.problem({ id, title, text: String(text || '').slice(0, 400) });
  }
}

/** The recording going on: the session's connection to everything around it. */
class Recording {
  constructor(hub, id, part, before, chat) {
    this.hub = hub;
    this.id = id;
    this.part = part;
    /** Recorded before in this chat, ms. */
    this.before = before;
    this.startedAt = Date.now();
    /** How loud it is, when it was last as loud as a voice close by (ms), and whether somebody speaks. */
    this.vad = new Vad();
    this.loudAt = -LOUD_MS;
    this.net = new VoiceNet();
    this.pcm = hub.file(id, part);
    this.out = fs.openSync(this.pcm, 'w');
    this.bytes = 0;
    /** What's wrong with the sound, the computer's sound, reading aloud, saving, the assistant's connection: "" nothing. */
    this.warning = this.computerNote = this.voiceNote = this.saveError = this.away = this.awayWhy = '';
    /** Why it ended without your Stop, "" when it didn't. */
    this.cut = '';
    this.closed = this.stopped = this.isOver = false;
    this.computerSound = this.computerWait = false;
    this.input = '';
    this.speaks = null;
    /** Not in the note yet: by the part of the cost it belongs to ("" writing down), and by live service. */
    this.costs = new Map();
    this.lives = new Map();
    this.unpriced = 0;
    /** The call with an assistant that goes with reading aloud. */
    this.callWith = NOBODY;
    this.callId = '';
    this.calls = 0;
    this.session = new ChatSession(id, part, hub.mine(), hub.sendWords(), false, chat, this);
  }

  ms() {
    return Math.floor(this.bytes / BYTES_PER_MS);
  }

  discard() {
    this.isOver = true;
    this.session.drop();
    try {
      fs.closeSync(this.out);
      fs.rmSync(this.pcm, { force: true });
    } catch {
      /* Nothing was in it. */
    }
  }

  /** A frame of 20 ms. The file and the session get the same sound, so times fit both. computer: it plays something in it. */
  audio(b, computer) {
    if (this.isOver || this.stopped) return;
    try {
      fs.writeSync(this.out, b);
      if (Math.floor(this.bytes / 640) % 250 === 0 && fs.statfsSync) {
        const s = fs.statfsSync(this.hub.dir);
        if (s.bavail * s.bsize < NO_CREDIT_LEFT) throw new Error(tr('the disk is nearly full'));
      }
    } catch (ex) {
      if (!this.saveError) {
        this.saveError = tr("The sound can't be kept: %1$s", ex.message);
        this.hub.log('chat: ' + this.saveError);
        this.hub.stop(this.saveError);
      }
      return;
    }
    this.bytes += b.length;
    const ms = this.bytes / BYTES_PER_MS;
    this.vad.add(b, b.length, (loud) => loud && (this.loudAt = ms));
    const voice = this.net.add(b, b.length);
    this.session.audio(b, b.length, voice, !!computer, this.net.perhaps, voice && ms - this.loudAt < LOUD_MS);
  }

  problem(v) {
    const hub = this.hub;
    let l = '';
    // While it is tried again it is connecting, with the reason of the break still there.
    if (v.line === 'RETRYING' || (v.line === 'CONNECTING' && v.code)) l = tr("No connection: it goes on recording, and is written down once it's back.");
    if (v.code === SpeechLine.HELD) l = tr("No live text: OpenRouter needs about $1 of credit that isn't in use. It goes on recording and keeps trying; what's missing is written down after Stop.");
    if (v.line === 'REFUSED') {
      const no = this.service.refusals(), { SERVICES, title } = talkAccess;
      const why = no.length > 1 ? no.map((r) => title(r.service) + ': ' + hub.access.words(r.code, r.detail)).join(' ') : hub.access.words(v.code, v.detail);
      l = v.code.startsWith('vercel_') ? why + ' ' + tr('It goes on recording.') : tr('Not written down live: %1$s It goes on recording.', why);
      // Another service writes it down then: said before it does.
      const sameKey = no.some((r) => SERVICES[r.service].key === openrouter.KEY && ['key_refused', 'key_limit', 'no_key'].includes(r.code)); // It would refuse that, too.
      if (hub.openRouter.ready() && !sameKey) l += ' ' + tr('After Stop, %1$s writes down what is missing (through OpenRouter).', hub.writer.model().replace(/^.*\//, ''));
    }
    return [this.saveError, this.warning, l, this.computerNote, v.assistant >= 0 ? this.away : '', this.voiceNote, v.notice].find(Boolean) || '';
  }

  /** Another live service than the chosen one writes: { chosen, now, code, detail }, else null. */
  standIn() {
    return this.service ? this.service.standIn() : null;
  }

  /** The same in words, while it writes; not a problem, so what is one stands before it. */
  instead(v) {
    const s = v.line === 'OPEN' && this.standIn(), { title } = talkAccess;
    return s ? tr('%1$s writes this down instead of %2$s: %3$s', title(s.now), title(s.chosen), this.hub.access.why(s.code, s.detail)) : '';
  }

  // ---------------- the session's parts

  now() {
    return Date.now();
  }

  run(fn) {
    this.hub.run(fn);
  }

  later(ms, fn) {
    this.hub.later(ms, fn);
  }

  hearing(events, want) {
    const { hub } = this;
    const speech = (service) => {
      const w = want();
      if (service === talkAccess.MAI) return new live.Mai();
      if (service === talkAccess.PIECES) return new live.Pieces();
      if (service === talkAccess.INWORLD) return new live.Inworld(hub.mine(), hub.sendWords());
      if (service === talkAccess.SCRIBE) return new live.Scribe(w.into ? '' : hub.mine());
      return new live.Soniox(w.into || null, w.theirs || null, 1500);
    };
    this.service = hub.access.service('chat', () => !!want().into || (want().voices && this.voicesElsewhere()), speech, (service, c) => this.live(service, c));
    const socket = hub.access.socket || ((url, headers, listener, ms) => openSocket(url, headers, listener, ms, 'live speech'));
    return new SpeechLine(this.service, events, (url, headers, listener, ms) => (url === '' ? this.pieces(listener, ms) : socket(url, headers, listener, ms)));
  }

  voicesElsewhere() {
    return this.hub.access.leavesVoices();
  }

  /** What stands for the connection when speech is written down in pieces. */
  pieces(listener, ms) {
    const { openRouter, writer } = this.hub;
    return openPieces({
      listener,
      check: () => openRouter.there(ms),
      ask: async (pcm, { signal }) => {
        // Tried again by whoever asks: only it knows whether the words are still waited for.
        const r = await openRouter.transcribe(audioFiles.wav(pcm), PIECES_MODEL, writer.hintWords(), openRouter.control(0, signal));
        return { text: blank(r.text) ? '' : r.text, cost: r.cost };
      },
    });
  }

  writeDown(from, to, maxMs, then) {
    if (!this.hub.openRouter.ready()) return then(null);
    this.accurate(from, to, maxMs, undefined, undefined, (text, why) => {
      if (why !== null) this.hub.log("chat: a part wasn't written down by the accurate model; it is after Stop: " + why);
      then(text);
    });
  }

  listen(from, to, then, held) {
    if (!this.hub.openRouter.ready()) return then('', null); // Without a key a misheard send word does nothing; one in the live text says why (judge).
    this.accurate(from, to, LISTEN_MAX_MS, sendWord.LISTENS, this.hub.sendWords(), then, held);
  }

  /** What the accurate model writes for a stretch of the sound: then(text, null), or then(null, why), after maxMs at the latest. held, when given: called with why instead when OpenRouter has the credit set aside. */
  accurate(from, to, maxMs, model, hints, then, held = null) {
    const { hub } = this;
    let told = false;
    const abort = new AbortController();
    const tell = (text, why) => {
      if (told) return;
      told = true;
      clearTimeout(timer);
      then(text, why);
    };
    const timer = setTimeout(() => {
      tell(null, `it took longer than ${maxMs} ms`);
      abort.abort();
    }, maxMs);
    hub.work(async () => {
      try {
        tell(await hub.transcribe(this.pcm, from, to, maxMs, (c) => this.charge('', c), abort.signal, model, hints), null);
      } catch (ex) {
        const why = hub.writer.friendly(ex);
        if (!held || !openrouter.held(ex)) return tell(null, why);
        if (told) return;
        told = true;
        clearTimeout(timer);
        held(why);
      }
    });
  }

  translate(text, from, to, before, then) {
    const models = this.hub.access.models((c) => this.charge('translateCost', c));
    if (!models) return then(null, tr('no key for translating'));
    new TalkText(models).translate(text, from, to, before).then((t) => then(t, null), (ex) => then(null, this.hub.writer.friendly(ex)));
  }

  judge(before, word, then) {
    this.hub.judge(before, word).then(
      (v) => {
        this.charge('jevCost', v.cost);
        then(v, null);
      },
      (ex) => then(null, this.hub.writer.friendly(ex)),
    );
  }

  hand(t) {
    this.hub.attachments.claimPending(t.request);
    if (t.screen) return this.hub.video(this, this.id, t.request, t.assistant, t.text, t.at, t.screen.id, [], t.aloud, t.missed, t.words);
    this.hub.hand(this, this.id, t.request, t.assistant, t.text, t.auto ? this.session.view().every : 0, t.at, t.missed, t.aloud);
  }

  noWords() {
    const waits = this.session.screens.some((s) => this.hub.screens && this.hub.screens.get(s.id));
    if (waits) return this.hub.tell(this.id, tr('What you said belongs to the screen recording: it goes when you send that.'), false);
    if (this.hub.attachments.pending().length) this.hub.tell(this.id, tr('No words yet: what you attached goes along with them'), false);
  }

  speak(p, ended) {
    this.speaker().read(p.text, ended);
  }

  soon(next) {
    this.speaker().soon(next.map((p) => p.text));
  }

  /** Ready from when reading aloud is switched on, so the first answer doesn't wait for it. */
  speaker() {
    if (!this.speaks)
      this.speaks = this.hub.makeSpeaker({
        log: this.hub.log,
        trouble: (what) => {
          this.voiceNote = what === 'device' ? tr("The chosen voice doesn't answer: the computer's own voice reads.") : what === 'none' ? tr("Reading aloud doesn't work right now: the voice doesn't answer, and this computer has no voice of its own.") : '';
          this.hub.changed();
        },
        paid: {
          read: (by, characters, generation) => this.hub.read(this.id, by, characters, generation),
          givenUp: (by, generation) => this.hub.givenUp(this.id, by, generation),
        },
      });
    return this.speaks;
  }

  stopSpeaking() {
    if (this.speaks) this.speaks.stop();
  }

  pauseSpeaking() {
    return this.speaker().pause();
  }

  resumeSpeaking() {
    this.speaker().resume();
  }

  softer(on) {
    this.speaker().softer(on);
  }

  closeSpeaker() {
    const s = this.speaks;
    this.speaks = null;
    this.voiceNote = '';
    if (s) s.close();
  }

  tone(which) {
    this.hub.playTone(which);
  }

  heard(from, number) {
    this.hub.sends.run(() => {
      const l = from < 0 ? null : this.hub.links.quietly(from);
      if (l) l.heard(number);
    });
  }

  changed(content) {
    if (content) this.save();
    this.hub.changed();
  }

  log(line) {
    this.hub.log(line);
  }

  over() {
    this.hub.ended(this);
  }

  // ---------------- keeping it

  charge(part, c) {
    if (c === null || c === undefined) this.unpriced++;
    else this.costs.set(part, (this.costs.get(part) || 0) + c);
    this.late();
  }

  /** What the live text costs. */
  live(service, c) {
    this.lives.set(service, (this.lives.get(service) || 0) + c);
    this.save(); // Also while nobody speaks: little is missing if the app is killed.
    this.late();
  }

  /** It ended meanwhile: nothing else writes this down any more. */
  late() {
    if (!this.isOver) return;
    const t = this.take();
    if (!this.hub.note(this.id, (e) => into(t, e))) this.back(t);
  }

  /** What it cost since the last time, on its way into the note. */
  take() {
    const t = { costs: this.costs, lives: this.lives, unpriced: this.unpriced };
    this.costs = new Map();
    this.lives = new Map();
    this.unpriced = 0;
    return t;
  }

  /** The note couldn't be saved: they go with the next try. */
  back(t) {
    for (const [k, c] of t.costs) this.costs.set(k, (this.costs.get(k) || 0) + c);
    for (const [k, c] of t.lives) this.lives.set(k, (this.lives.get(k) || 0) + c);
    this.unpriced += t.unpriced;
  }

  /** At most every two seconds. */
  save() {
    if (this.isOver || this.saveQueued) return;
    this.saveQueued = true;
    this.hub.later(2000, () => {
      this.saveQueued = false;
      if (!this.isOver) this.write('recording');
    });
  }

  /** The chat and what is known about the recording, into its note. */
  write(status, more = null) {
    const { chat } = this.session.view();
    const t = this.take();
    try {
      this.hub.writer.update(this.id, (e) => {
        this.hub.put(e, chat);
        Object.assign(e.json, { status, duration: (this.before + this.ms()) / 1000 });
        if (this.part === 0) e.json.created = this.startedAt;
        if (this.input) e.json.input = this.input;
        into(t, e);
        if (more) more(e);
      });
      if (!this.isOver) this.saveError = '';
      return true;
    } catch (ex) {
      this.back(t);
      this.saveError = tr("What is said couldn't be saved on this computer: %1$s", ex.message);
      this.hub.log('chat: ' + this.saveError);
      return false;
    }
  }

  // ---------------- the call that goes with reading aloud

  /** With reading aloud on, the assistant knows it's in a call: it answers short, and may say something by itself. */
  async call(who) {
    if (who === this.callWith) return;
    await this.endCall();
    if (who < 0 || this.isOver) return;
    try {
      const c = `${this.id.slice(0, 30)}-c${this.part}-${++this.calls}`;
      await this.hub.links.need(who).call(c);
      this.callId = c;
      this.callWith = who;
    } catch (ex) {
      this.hub.log("chat: the call couldn't be told: " + ex.message);
    }
  }

  async endCall() {
    if (this.callWith < 0) return;
    const l = this.hub.links.quietly(this.callWith), who = this.callWith, id = this.callId;
    this.callWith = NOBODY;
    this.callId = '';
    const missed = this.session.missed().filter((m) => m.from === who).map((m) => ({ n: m.number, upTo: m.upTo }));
    if (l) await l.callEnded(id, Date.now(), missed);
  }
}

function into(t, e) {
  for (const [k, c] of t.costs) {
    e.charge(c);
    if (k) e.addCost(k, c);
  }
  for (const [k, c] of t.lives) e.addLive(k, c);
  for (let i = 0; i < t.unpriced; i++) e.charge(null);
}

function handTo(i, request, to) {
  Object.assign(i, { request, handedTo: to, sent: 'SENDING', why: '' });
}

/** The next message's ID in this chat. */
function next(id, chat) {
  let n = 0;
  for (const i of chat.items) if (i.request.startsWith(id + '-')) n = Math.max(n, Number.parseInt(i.request.slice(id.length + 1), 10) || 0);
  return `${id}-${n + 1}`;
}

function context(parts, text) {
  parts.push({ kind: 'context', from: 'Dictate & Delegate', text });
}

/** text null or empty: the live text stays. */
function replaceJobs(c, text) {
  let first = null;
  const use = !blank(text);
  for (const i of [...c.items]) {
    if (!i.job) continue;
    i.job = false;
    if (!use) continue;
    if (!first) {
      first = i;
      first.who = 'ME';
      first.text = text.trim();
    } else {
      first.to = i.to;
      c.items.splice(c.items.indexOf(i), 1);
    }
  }
  if (use && !first && !c.anyWords()) {
    const i = new Item();
    Object.assign(i, { text: text.trim(), at: Date.now() });
    c.items = c.items.filter((x) => x.who !== 'GAP');
    c.add(i);
  }
}

/** The same bubble in another copy of the chat, whose IDs may differ. */
function same(c, i) {
  return c.items.find((x) => x.who === i.who && x.at === i.at && x.from === i.from && x.part === i.part && x.text === i.text) || null;
}

function cut(from, to, start, end) {
  const input = fs.openSync(from, 'r'), out = fs.openSync(to, 'w');
  try {
    const last = Math.min(fs.fstatSync(input).size, end), b = Buffer.alloc(64 * 1024);
    for (let at = start; at < last; ) {
      const n = fs.readSync(input, b, 0, Math.min(b.length, last - at), at);
      if (n <= 0) break;
      fs.writeSync(out, b, 0, n);
      at += n;
    }
  } finally {
    fs.closeSync(input);
    fs.closeSync(out);
  }
}

module.exports = { Hub, Recording, replaceJobs, MINE };
