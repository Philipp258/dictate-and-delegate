'use strict';
// Port of ChatSession.java. A recording while it goes on, as a chat: what the live service hears
// becomes bubbles, what you switch on (translation, an assistant, reading aloud, sending by itself)
// works on them. The rules: only you end your turn or the recording; reading aloud never interrupts
// anyone, a voice pauses it and two words of anyone stop it; what wasn't heard is told to the assistant and never
// played later; sound that got to no live service is marked and written down afterwards. No Electron,
// no network and no clock in here (parts). Everything runs in order through parts.run.
//
// parts:
//   now()
//   run(fn)                               in order; at once or a moment later
//   later(ms, fn)
//   hearing(events, want)                 a SpeechLine; want(): { into, theirs, voices }, see below
//   voicesElsewhere()                     the chosen live service can't tell voices apart, so another one writes when other voices are expected (want's voices)
//   writeDown(from, to, maxMs, then)      then(text), null when that isn't possible (now)
//   translate(text, from, to, before, then)   then(translation, null), or then(null, why)
//   listen(from, to, then, held)          writes the end of the sound down with an ear for the send word: then(text, null), or then(null, why);
//                                         held(why) instead: OpenRouter has the credit set aside for another request, so it can be asked again in a moment
//   judge(before, word, then)             was the send word after this meant to send? then(verdict, null), or then(null, why)
//   hand(turn)
//   soon(pieces)                          optional: these come next, their sound can be fetched already
//   speak(piece, ended)                   ended(chars): how many of its characters were heard, -1 all of them
//   stopSpeaking()
//   pauseSpeaking()                       silent, but it can go on from there; false: this voice can't, and reads on
//   resumeSpeaking()
//   softer(on)                            what is read is quieter, or as loud as usual again
//   heard(from, number)                   its answer was read aloud to the end
//   changed(content)                      content: the chat itself changed, it's to be saved
//   over()                                everything that could be written down live is
//   log(line)
//   credits(left, low)                    optional: what the cloud says is left
//
// Its records, as plain objects:
//   want    { into, theirs }              a translation into a language ("" none), and of that into another ("" none)
//   turn    { request, assistant, text, several, auto, aloud, at, missed, screen, words }   auto: it went by itself, by the clock; screen: the recording of the screen it goes with ({ id, … }, null none), words: what was said in that, [{ at, text }]
//   missed  { from, number, upTo }        from: whose answer; upTo: the words that were heard, "" none
//   piece   { item, request, from, number, text, since }   a part of an answer to read aloud
//   live    { who, number, text, lang, tr, on }   words still being recognised; on: the bubble they go on in, 0 for one of their own
//   view    { phase, line, code, detail, chat, live, assistant, aloud, every, into, theirs, speaking, sending, notice }   theirs: the other language, "" until it was heard

const { Chat, Item, NOBODY, BUILT_IN, HEARD, PART, MISSED, said, english } = require('./chat');
const markdown = require('./markdown');
const sendWord = require('./send-word');
const words = require('./words');
const { SEND_AT } = require('./jev');
const { stretches, wordsOf, title } = require('./screen-recordings');
const { BYTES_PER_MS } = require('./live-speech');

/** What the window shows; its chat is a copy. phase: "RECORDING", "ENDING", "OVER"; line: SpeechLine's state. */
class View {
  constructor(values) {
    Object.assign(this, values);
  }

  /** The same, showing this instead. */
  with(chat, live) {
    return new View({ ...this, chat, live });
  }
}

/** The microphone may hear a tone: for so long nothing counts as somebody speaking. */
const TONE_MS = 300;
/** In a call a sound says that what you say isn't being written down, once it has been so for this long: shorter breaks are caught up before you notice. */
const BROKEN_MS = 3000;
/** It is written down again once words come, or the connection has held for this long: longer than a dead one takes to be noticed (SpeechLine.DEAD_MS). */
const WORKS_MS = 6000;
/** So much voice over what is read makes it quieter, and so much pauses it. */
const SOFTER_MS = 200,
  PAUSE_MS = 500;
/** After so long without one a voice counts anew: between syllables and words there is none. */
const GAP_MS = 300;
/** Without a voice for so long it is as loud as usual again. */
const LOUD_AGAIN_MS = 700;
/** A sound that brings no words holds it no longer than this, while there's a connection. Words can take 12 s to come when the live service is slow. */
const PAUSED_MS = 20_000;
/** The second listen for the send word: this much sound up to the last voice, and this much after it. */
const LISTEN_MS = 5000,
  LISTEN_AFTER_MS = 500,
  WORDS_AFTER_MS = 3000;
/** Voices in the room or a noise put it off no longer than this after your last word. */
const NOISE_HOLDS_MS = 5000;
/** OpenRouter refuses the second listen while the credit is set aside for a request that runs or has just ended (the live text's own, when that is written at pauses): asked again after these. */
const HELD_AGAIN_MS = [700, 1500, 2500];
/** So long the words said before a recording of the screen may take to come. */
const BEFORE_SCREEN_MS = 4000;
/** The words for a voice are there by then, also when it goes on without a pause (Pieces: cut after 12 s). */
const TALKED_ON_MS = 20_000;
/** For so long after a break the words may still be from before it. */
const HEARD_AGAIN_MS = 15_000;
/** A bubble goes on while the same person speaks: until this pause, or this many characters. */
const SAME_BUBBLE_MS = 8000,
  BUBBLE_CHARS = 600,
  TRANSLATED_CHARS = 160;

class ChatSession {
  /** mine: your language's code. chat: what was said before in it, when you go on; part: which recording of it this is. */
  constructor(id, part, mine, sendWords, translate, chat, parts) {
    this.id = id;
    /** Which recording of the chat this is: 0, and one more each time you went on. */
    this.part = part;
    this.mine = mine;
    this.sendWords = sendWords;
    this.chat = chat;
    this.parts = parts;
    this.phase = 'RECORDING';
    this.code = this.detail = this.notice = '';
    this.live = null;
    this.calm = this.mind = null; // The same words, as they stand on the screen (calmed).
    this.want = { into: translate ? mine : '', theirs: '' };
    this.assistant = NOBODY;
    this.isAloud = false;
    this.seconds = 0;
    this.theirs = '';
    /** The last other language heard and how often in a row, before it counts. */
    this.heardLang = '';
    this.heardTimes = 0;
    this.lastWordAt = this.lastLineAt = 0;
    /** Since when there has been sound without a pause, and when the last of it was: words, or only noise. */
    this.soundSince = 0;
    /** The last sound while something was read: only words count then. */
    this.soundOver = 0;
    /** The voice going on, and the one close by: its last sound, how much of it there was, and whether it began while something was read and wasn't acted on yet (on). */
    this.voiceRun = { at: 0, ms: 0, on: false };
    this.nearRun = { at: 0, ms: 0, on: false };
    /** Counts what is said, so a check knows whether it's still about the end. */
    this.version = 0;
    this.sendAsked = this.sendAuto = this.sendWord = false;
    this.sendAskedAt = 0;
    /** The recording of the screen that was asked to be sent, and to whom; null none. */
    this.sendScreen = null;
    /** Recordings of the screen made in this one: { id (held, in chat.js), from, to, at }, by the sound's ms. */
    this.screens = [];
    this.beforeScreen = 0; // When a recording of the screen began while words said before it were still on their way, 0: none are.
    /** About where the words being recognised began, ms. */
    this.liveFrom = 0;
    /** What was said up to here belongs to it, ms. */
    this.sendUpTo = 0;
    this.insteadOfIt = '';
    /** How much sound there was when something was last handed over. */
    this.handedMs = 0;
    this.handedText = '';
    /** When the connection last came back. */
    this.backAt = 0;
    /** Whether the live service says when its words were said. */
    this.timed = true;
    this.newest = '';
    this.people = new Map();
    this.myVoice = '';
    this.others = 1;
    this.phoneOn = false;
    /** The tenths of a second in which the computer itself made sound. */
    this.phoneSound = new Set();
    this.heardMs = 0;
    this.toSpeak = [];
    this.speaking = null;
    /** What is read, or was last, stopped because you went on talking. */
    this.talkedOver = false;
    /** What is read waits: somebody seems to speak, and words may come of it. pausedItem: an answer is paused only once, so noise can't chop it up. */
    this.paused = false;
    this.pausedAt = this.pausedItem = 0;
    /** What is read is quieter: a voice has begun over it. */
    this.soft = false;
    this.justRead = '';
    this.readUntil = 0;
    /** When a part was last read to its end: only from then on the next one waits. */
    this.readAt = 0;
    this.notHeard = [];
    /** Messages sent with the send word that haven't reached the assistant's side yet, as far as is known. */
    this.byWord = new Set();
    this.toneUntil = 0;
    /** Since when what you say isn't being written down, and since when there is a connection: 0 not so. */
    this.brokenSince = this.openSince = 0;
    /** A sound has said that it's broken; and it's being looked at whether it still is. */
    this.brokenSaid = this.watching = false;
    /** The parts of answers that are in: each assistant counts its own. */
    this.numbers = new Set();
    this.ticking = this.ended = false;
    for (const i of chat.items) if (i.who === 'OTHER') this.others = Math.max(this.others, i.number);
    this.turns = chat.items.filter((i) => i.request).length;
    this.lastHandAt = this.lastVoiceAt = parts.now();
    this.hearing = null;
    this.shown = this.make();
    this.hearing = parts.hearing(this, () => ({ ...this.want, voices: this.phoneOn }));
  }

  view() {
    return this.shown;
  }

  start() {
    this.hearing.start();
  }

  changed(content) {
    this.shown = this.make();
    this.parts.changed(content);
  }

  make() {
    return new View({
      phase: this.phase,
      line: this.hearing ? this.hearing.state() : 'CONNECTING',
      code: this.code,
      detail: this.detail,
      chat: this.chat.copy(),
      live: this.live && this.calm,
      assistant: this.assistant,
      aloud: this.isAloud,
      every: this.seconds,
      into: this.want.into,
      theirs: this.otherSoFar(),
      speaking: this.speaking !== null,
      sending: this.sendAsked && !this.sendScreen,
      sendingScreen: this.sendAsked && !!this.sendScreen,
      notice: this.notice,
    });
  }

  // ------------------------------------------------------------------ what you do

  /** From the microphone. voice: someone speaks; phone: the computer itself is playing; perhaps: someone may speak (VoiceNet); near: someone does, and loud enough to be close by. */
  audio(pcm, length, voice, phone, perhaps, near = voice) {
    this.hearing.audio(pcm, length, perhaps);
    const ms = Math.trunc(length / BYTES_PER_MS);
    this.heardMs += ms;
    if (phone) this.phoneSound.add(Math.trunc(this.heardMs / 100));
    const now = this.parts.now();
    if (this.soft && !this.paused && now - this.nearRun.at >= LOUD_AGAIN_MS) this.parts.run(() => this.softer(false));
    if (!voice || now < this.toneUntil) return;
    const over = this.count(this.voiceRun, now, ms),
      close = near ? this.count(this.nearRun, now, ms) : 0;
    if (this.speaking) {
      this.soundOver = now;
      if (over >= PAUSE_MS) {
        this.voiceRun.on = false;
        this.parts.run(() => this.hearing.hurry());
      }
      if (close >= PAUSE_MS) {
        this.nearRun.on = false;
        this.parts.run(() => this.pause());
      } else if (close >= SOFTER_MS && !this.soft) this.parts.run(() => this.softer(true));
      return;
    }
    if (now - this.lastVoiceAt > 700) this.soundSince = now;
    this.lastVoiceAt = now;
  }

  /** ms of voice in this run, which a gap ends; 0 when it began before something was read, or was acted on already. */
  count(run, now, ms) {
    if (now - run.at > GAP_MS) Object.assign(run, { ms: 0, on: !!this.speaking });
    run.at = now;
    run.ms += ms;
    return run.on ? run.ms : 0;
  }

  /** The computer's sound is heard too, from now on, or no more. */
  phone(on) {
    this.parts.run(() => {
      if (this.phoneOn === on) return;
      this.phoneOn = on;
      if (this.phase === 'RECORDING' && !this.want.into && this.parts.voicesElsewhere()) this.hearing.renew();
    });
  }

  translate(on) {
    this.parts.run(() => {
      if (this.phase !== 'RECORDING' || on !== (this.want.into === '')) return;
      this.want = { into: on ? this.mine : '', theirs: on ? this.theirs : '' };
      this.hearing.renew();
      this.changed(false);
    });
  }

  /** NOBODY lets it go. */
  choose(which) {
    this.parts.run(() => {
      if (this.phase !== 'RECORDING' || this.assistant === which) return;
      this.assistant = which;
      this.notice = '';
      if (which === NOBODY) {
        if (!this.sendScreen) this.sendAsked = false;
        this.seconds = 0;
        this.quiet('');
      }
      this.lastHandAt = this.parts.now();
      this.changed(true);
      this.check();
    });
  }

  aloud(on) {
    this.parts.run(() => {
      this.isAloud = on;
      if (!on) this.quiet('');
      this.changed(true);
    });
  }

  /** Sends by itself every so many seconds; 0: only on Send. */
  every(seconds) {
    this.parts.run(() => {
      this.seconds = seconds;
      this.lastHandAt = this.parts.now();
      this.changed(true);
      this.tick();
    });
  }

  send() {
    this.parts.run(() => this.ask(false, false));
  }

  // The screen: what is said while it is recorded stays here until you send that recording.

  /** It is recorded since then. Returns where that is in the sound, ms. */
  screenBegins(id, at = this.parts.now()) {
    const from = Math.max(0, Math.trunc(this.hearing.length() - (this.parts.now() - at)));
    this.screens.push({ id, from, to: Infinity, at });
    this.parts.run(() => {
      if (this.phase === 'RECORDING' && (this.live || this.lastVoiceAt > this.lastLineAt)) {
        this.beforeScreen = at;
        if (this.hearing.state() === 'OPEN') this.hearing.finish(); // What was said before is a line of its own.
      }
      this.changed(true);
    });
    return from;
  }

  /** No more. Returns where that is. */
  screenEnds(id) {
    const s = this.screens.find((x) => x.id === id), to = Math.trunc(this.hearing.length());
    if (!s) return to;
    if (s.to === Infinity) s.to = to;
    this.parts.run(() => this.changed(true));
    return s.to;
  }

  /** What was said in it belongs to this from now on: "" goes along with what you send next, KEPT goes with nothing by itself. */
  screenIs(id, held) {
    this.parts.run(() => {
      for (const s of this.screens) if (s.id === id) s.id = held;
      if (this.live && this.live.held === id) this.live.held = held;
      for (const i of this.chat.items) if (i.held === id && !i.request) i.held = held;
      this.changed(true);
    });
  }

  /** You send this recording of the screen ({ id, ms … }), with everything you said and nobody has yet. */
  sendsScreen(rec, to) {
    this.parts.run(() => {
      if (this.phase !== 'RECORDING') return;
      this.sendScreen = { rec, to };
      this.ask(false, false);
    });
  }

  /** Asked to be sent, and not gone yet: it isn't. */
  keepsScreen() {
    if (!this.sendScreen) return;
    this.sendScreen = null;
    this.sendAsked = false;
    this.changed(false);
  }

  /** A service that doesn't tell when its words were said: the first line after a recording of the screen began is what was still on its way then. */
  saidBeforeScreen() {
    return this.beforeScreen > 0 && this.parts.now() - this.beforeScreen < BEFORE_SCREEN_MS;
  }

  /** The recording of the screen that a stretch of the sound belongs to, "" none. A word that begins as it starts or stops doesn't count. */
  heldAt(from, to) {
    const s = this.screens.filter((x) => Math.min(to, x.to) - Math.max(from, x.from) > Math.min(200, (to - from) / 2)).pop();
    return s ? s.id : '';
  }

  /** Where in the video a stretch that began there is, ms. By the clock: when the microphone stood still meanwhile, the sound is shorter than the video. */
  atInScreen(held, from) {
    const s = this.screens.find((x) => x.id === held);
    return s ? Math.max(0, Math.round(this.parts.now() - (this.hearing.length() - from) - s.at)) : 0;
  }

  stop() {
    this.parts.run(() => {
      if (this.phase !== 'RECORDING') return;
      this.phase = 'ENDING';
      this.quiet(MISSED);
      const s = this.hearing.state();
      this.changed(false);
      if (s === 'OPEN' || s === 'CONNECTING' || s === 'CLOSED') {
        this.hearing.drain();
        this.parts.later(ChatSession.END_MS, () => this.finish(false));
      } else this.finish(false);
    });
  }

  /** After stop(): it doesn't wait for the last words any longer; they're written down from the recording. */
  hurry() {
    this.parts.run(() => this.finish(false));
  }

  /** As if it had never begun. */
  drop() {
    this.parts.run(() => {
      this.ended = true;
      this.phase = 'OVER';
      this.hearing.close();
    });
  }

  networkChanged() {
    this.hearing.networkChanged();
  }

  /** The live service refused; once more. */
  again() {
    this.hearing.resume();
  }

  /** You have seen what's in it. */
  seen(texts, talk) {
    this.parts.run(() => {
      let any = false;
      for (const i of this.chat.items) {
        if (!i.fresh || !(i.insert ? texts : talk)) continue;
        any = true;
        i.fresh = false;
      }
      if (any) this.changed(false);
    });
  }

  /** In order (parts.run): the chat is changed from outside (sent again, edited). */
  change(fn) {
    fn(this.chat);
    this.changed(true);
  }

  // ------------------------------------------------------------------ what the live service says (SpeechLine's events)

  partial(text, lang, voice, tr) {
    this.parts.run(() => this.heardPartial(text, lang, voice, tr || ''));
  }

  heardPartial(text, lang, voice, tr) {
    if (this.phase === 'OVER') return;
    if (!text) {
      if (!this.live) return;
      this.live = null;
      this.changed(false);
      this.tryHand();
      return;
    }
    this.works();
    if (this.reading(this.saidAgo()) && words.echo(text, this.justRead, true)) {
      this.hearing.apart(); // What you say next doesn't come together with it.
      return;
    }
    const end = this.hearing.length();
    const person = this.whoIs(voice, lang, end - 1000, end, false),
      number = person === 1 ? 0 : person,
      who = person === 1 ? 'ME' : 'OTHER';
    const { live, chat } = this;
    const same = live !== null && live.who === who && live.number === number;
    if (live === null) this.liveFrom = Math.max(0, end - 1000);
    const held = !this.timed && this.saidBeforeScreen() ? '' : (live && live.held) || this.heldAt(this.liveFrom, end);
    // Services take back their last words and bring them again a moment later: on screen they stay meanwhile.
    if (same && !tr && !live.tr && words.begins(live.text, text)) text = live.text;
    let on = same ? (live.on === 0 ? null : chat.get(live.on)) : this.goesOn(who, number, this.parts.now() - this.lastWordAt);
    if (on && (on.held !== held || on !== chat.last() || !this.isOpen(on, who, number) || (this.want.into && (on.trWaits || on.trFailed || on.lang !== lang)))) on = null;
    const more = live === null || live.text !== text;
    this.live = { who, number, text, lang, tr, on: on ? on.id : 0, held };
    this.calm = this.calmed(live === null ? null : this.calm);
    if (more) this.wasSaid(text);
    this.changed(false);
  }

  /** The other language, for the screen: also once a few words of it stand there, before their line is finished. */
  otherSoFar() {
    if (!this.want.into || this.theirs) return this.want.into ? this.theirs : '';
    const l = this.live && this.calm;
    return l && l.lang && l.lang !== this.want.into && words.real(l.text) >= 3 ? l.lang : '';
  }

  /**
   * The words still being recognised, as somebody reads them along with their translation; only for the
   * screen. was: how they stood there. Taken back, they stay until others come. While they only go on
   * they keep their speaker and language, until the service has held on to another for three words.
   */
  calmed(was) {
    const l = this.live;
    if (!was || !this.want.into) return this.newMind(null);
    const back = words.begins(was.text, l.text);
    if (!back && !words.goesOn(was.text, l.text)) return this.newMind(null);
    const text = back ? was.text : l.text;
    if (was.who === l.who && was.number === l.number && was.lang === l.lang) {
      this.newMind(null);
      return { ...l, text, tr: was.tr && (!l.tr || words.begins(was.tr, l.tr)) ? was.tr : l.tr };
    }
    const n = words.real(l.text), m = this.mind;
    if (words.real(was.text) < 3) return this.newMind(null);
    if (!m || m.who !== l.who || m.number !== l.number || m.lang !== l.lang) this.newMind({ who: l.who, number: l.number, lang: l.lang, at: n });
    else if (n - m.at >= 3) return this.newMind(null);
    const last = this.chat.last();
    return { ...was, text, tr: words.goesOn(was.tr, l.tr) ? l.tr : was.tr, on: last && last.id === was.on ? was.on : 0 };
  }

  /** What the service thinks now about who speaks, and since how many words; null: the same as on screen. */
  newMind(mind) {
    this.mind = mind;
    return this.live;
  }

  /** The last bubble, when it's this speaker's and nobody has it yet. */
  isOpen(last, who, number) {
    return last !== null && last.who === who && last.part === this.part && last.number === number && (!last.held || last.at > this.lastHandAt) && !last.request && last.sent === 'NO' && last.at > 0 && this.lastLineAt > 0;
  }

  /** The bubble that words after such a pause go on in, null for a new one. */
  goesOn(who, number, pause) {
    const last = this.chat.last();
    return this.isOpen(last, who, number) && pause < SAME_BUBBLE_MS && last.text.length < (this.want.into || last.tr ? TRANSLATED_CHARS : BUBBLE_CHARS) ? last : null;
  }

  /** Words came: a check of the end starts anew, and who speaks has the floor. */
  wasSaid(text) {
    this.lastWordAt = this.parts.now();
    if (!this.saidOnScreen()) this.version++; // Said during a recording of the screen: what you sent with the send word before it still goes.
    if ((this.speaking || this.paused) && words.real(text) >= 2 && !words.isReaction(text)) this.quiet(PART);
    this.check();
  }

  line(l) {
    this.parts.run(() => this.heardLine(l));
  }

  heardLine(l) {
    if (this.phase === 'OVER' || !l.text.trim()) return;
    this.works();
    this.timed = l.endMs >= 0;
    const was = this.live;
    this.live = null;
    if (this.reading(this.saidAgo()) && words.echo(l.text, this.justRead)) {
      this.parts.log('chat: what the computer read aloud was heard again and left out');
      this.changed(false);
      return;
    }
    const to = l.endMs >= 0 ? l.endMs : this.hearing.length(),
      from = l.startMs >= 0 ? l.startMs : -1;
    // Without times: it came about a second after its last word (as in SpeechLine). What is behind it may not be written down yet.
    const surely = l.endMs >= 0 ? to : Math.max(0, to - 1000);
    const person = this.whoIs(l.voice, l.lang, from, surely, true),
      who = person === 1 ? 'ME' : 'OTHER',
      number = person === 1 ? 0 : person;
    const text = l.text.trim(),
      tr = l.tr ? l.tr.trim() : '';
    const last = this.chat.last(),
      now = this.parts.now(),
      translating = this.want.into !== '';
    // Where its words were shown while they came, there the line stays.
    const seen = was !== null && was.who === who && was.number === number;
    const since = from >= 0 ? from : was ? this.liveFrom : Math.max(0, surely - 1000);
    const before = l.endMs < 0 && this.saidBeforeScreen();
    this.beforeScreen = 0;
    const held = before ? '' : (from < 0 && was && was.held) || this.heldAt(since, Math.max(surely, since + 1));
    const goesOn =
      !!last && last.held === held &&
      (seen
        ? this.isOpen(last, who, number) && last.id === was.on
        : this.goesOn(who, number, !last || last.to < 0 || l.startMs < 0 ? now - this.lastWordAt : from - last.to) !== null) &&
      ((!translating && !last.tr) || (last.lang === l.lang && !last.tr === !tr && !last.trWaits && !last.trFailed));
    let item;
    if (goesOn) {
      item = last;
      item.text += ' ' + text;
      if (tr) item.tr += ' ' + tr;
      item.to = Math.max(item.to, surely);
    } else item = this.chat.add(new Item({ who, number, text, lang: l.lang, tr, at: now, from, part: this.part, to: surely, held }));
    if (held) item.lines = [...(goesOn ? item.lines || [] : []), { at: this.atInScreen(held, since), text }];
    this.lastLineAt = now;
    if (translating) this.translated(item, l.lang, text);
    this.wasSaid(l.text);
    this.changed(true);
    this.tryHand();
  }

  moreTranslation(text) {
    this.parts.run(() => {
      for (let i = this.chat.items.length - 1; i >= 0; i--) {
        const x = this.chat.items[i];
        if (!x.person()) continue;
        if (!x.trWaits) {
          x.tr = (x.tr + text).trim();
          x.trLang = this.into(x.lang);
          this.changed(true);
        }
        return;
      }
    });
  }

  nothing() {
    this.parts.run(() => {
      this.live = null;
      this.changed(false);
      this.tryHand();
    });
  }

  state(s, c, d) {
    this.parts.run(() => {
      this.code = s === 'RETRYING' || s === 'REFUSED' ? c : '';
      this.detail = this.code ? d : '';
      if (s !== 'OPEN') this.live = null;
      else if (this.sendAsked) {
        this.sendAskedAt = this.parts.now();
        this.lastWords(Math.trunc((this.hearing.length() - this.hearing.written()) / 2));
      }
      this.openSince = s === 'OPEN' ? this.parts.now() : 0;
      if (!this.openSince && !this.brokenSince) this.brokenSince = this.parts.now();
      this.watch();
      if (s === 'REFUSED' && this.phase === 'ENDING') this.finish(false);
      this.changed(false);
    });
  }

  /** The words don't come, though the connection isn't given up yet: as if it were broken, but what there is of them stays. */
  late(code, detail) {
    this.parts.run(() => {
      this.code = code;
      this.detail = detail;
      this.openSince = 0;
      if (!this.brokenSince) this.brokenSince = this.parts.now();
      this.watch();
      this.changed(false);
    });
  }

  watch() {
    if (this.watching || !this.brokenSince) return;
    this.watching = true;
    this.parts.later(500, () => {
      this.watching = false;
      if (this.phase !== 'RECORDING' || !this.brokenSince) return;
      const now = this.parts.now();
      if (this.openSince && now - this.openSince >= WORKS_MS) this.works();
      else if (!this.openSince && !this.brokenSaid && now - this.brokenSince >= BROKEN_MS && this.call()) {
        this.brokenSaid = true;
        this.tone('LOST');
      }
      this.watch();
    });
  }

  /** The connection does what it's there for. */
  works() {
    if (!this.openSince) return; // These words came before the break.
    this.brokenSince = 0;
    if (this.brokenSaid && this.call()) this.tone('BACK');
    this.brokenSaid = false;
  }

  /** You talk with an assistant that is heard, so you may not be looking. */
  call() {
    return this.phase === 'RECORDING' && this.isAloud && this.assistant !== NOBODY;
  }

  back() {
    this.parts.run(() => {
      this.backAt = this.parts.now();
      this.live = null;
      this.changed(false);
    });
  }

  /** No connection got this sound: it's marked, and written down in one go as soon as that works. */
  lost(from, to) {
    this.parts.run(() => {
      const gaps = this.gap(from, to);
      this.changed(true);
      this.parts.log('chat: ' + Math.trunc((to - from) / 1000) + ' s of sound had no live service; written down from the recording');
      for (const g of gaps) this.parts.writeDown(g.from, g.to, 120_000, (text) => this.parts.run(() => this.filled(g.id, text)));
    });
  }

  /** One for what belongs to a recording of the screen, and one for the rest. */
  gap(from, to) {
    return stretches(from, to, this.screens).map((s) => this.chat.add(new Item({ who: 'GAP', at: this.parts.now(), part: this.part, ...s })));
  }

  filled(gap, text) {
    const g = this.chat.get(gap);
    if (!g || text === null || text === undefined || this.phase === 'OVER') return; // Left for the end of the recording.
    if (!text.trim()) this.chat.remove(g);
    else {
      g.who = 'ME';
      g.text = text.trim();
    }
    this.changed(true);
  }

  credits(left, low) {
    if (this.parts.credits) this.parts.credits(left, low);
  }

  drained(complete) {
    this.parts.run(() => this.finish(complete));
  }

  log(line) {
    this.parts.log(line);
  }

  finish(complete) {
    if (this.phase !== 'ENDING' || this.ended) return;
    this.ended = true;
    const heardTo = this.hearing.heardTo();
    // The service says what these words cover: they stay, and only the rest is a gap.
    if (!complete && this.live && heardTo >= 0) this.asHeard(heardTo);
    const written = Math.max(this.hearing.written(), heardTo),
      end = this.hearing.length();
    this.hearing.close();
    // Unfinished words and sound nobody heard: the recording holds them, they're written down from it.
    if (!complete && (end - written > 400 || (this.live !== null && end > written))) this.gap(written, end);
    this.live = null;
    this.phase = 'OVER';
    this.changed(true);
    this.parts.over();
  }

  // ------------------------------------------------------------------ who speaks

  /** 1: you; else the number of another person. keep: it's certain enough to be remembered. */
  whoIs(voice, lang, from, to, keep) {
    if (this.phoneOn && this.phonePlays(from, to)) return this.other('phone:' + voice, keep);
    if (this.want.into && lang) {
      // In two languages the language says more than the voice does.
      if (lang === this.mine) {
        if (keep && voice) this.myVoice = voice;
        return 1;
      }
      if (!voice || voice === this.myVoice) return Math.max(2, this.others);
      return this.other(voice, keep);
    }
    if (!voice || voice === this.myVoice) return 1;
    // A new connection counts its voices anew: the first one is taken for you again.
    const connection = voice.substring(0, Math.max(0, voice.indexOf('.')));
    if (!this.myVoice || !this.myVoice.startsWith(connection + '.')) {
      if (keep) this.myVoice = voice;
      return 1;
    }
    return this.other(voice, keep);
  }

  other(voice, keep) {
    let n = this.people.get(voice);
    if (n !== undefined) return n;
    // On a new connection the same voice number is taken for the same person: as good as can be told.
    const bare = (v) => v.substring(v.indexOf('.') + 1);
    for (const [known, number] of this.people) if (bare(known) === bare(voice) && known.startsWith('phone:') === voice.startsWith('phone:')) n = number;
    if (n === undefined) n = this.others + 1;
    if (keep) {
      this.people.set(voice, n);
      this.others = Math.max(this.others, n);
    }
    return n;
  }

  /** The computer itself made sound for most of this stretch. */
  phonePlays(from, to) {
    if (from < 0) from = Math.max(0, to - 1500);
    const a = Math.trunc(from / 100),
      b = Math.max(a + 1, Math.trunc(to / 100));
    let n = 0;
    for (let i = a; i < b; i++) if (this.phoneSound.has(i)) n++;
    return n * 2 >= b - a;
  }

  // ------------------------------------------------------------------ translating

  into(lang) {
    return lang === this.mine ? this.theirs : this.mine;
  }

  /** The line's translation, when the live service brought none; and which language the other person speaks. */
  translated(item, lang, text) {
    if (lang && lang !== this.mine && lang !== this.theirs && words.real(text) >= 2) {
      this.heardTimes = lang === this.heardLang ? this.heardTimes + 1 : 1;
      this.heardLang = lang;
      if (!this.theirs || this.heardTimes >= 2) {
        this.parts.log('chat: the other language is ' + lang);
        this.theirs = lang;
      }
    } else if (lang === this.theirs) this.heardTimes = 0;
    // Both ways as soon as both languages are there: until then nobody could say what yours goes into.
    if (this.theirs && this.want.theirs !== this.theirs && this.chat.items.some((i) => i.person() && i.lang === this.mine)) {
      this.want = { into: this.mine, theirs: this.theirs };
      this.hearing.renew();
    }
    item.trLang = this.into(item.lang || lang);
    if (!item.tr && item.trLang && item.trLang !== item.lang) this.byModel(item);
    // What you said before the other language was known.
    if (!this.theirs) return;
    for (const i of this.chat.items)
      if (i !== item && i.person() && i.part === this.part && !i.tr && !i.trWaits && !i.trFailed && i.lang === this.mine && i.sent === 'NO') {
        i.trLang = this.theirs;
        this.byModel(i);
      }
  }

  translateAgain(item) {
    this.parts.run(() => {
      const i = this.chat.get(item);
      if (!i || !i.trFailed) return;
      i.trFailed = '';
      this.byModel(i);
      this.changed(false);
    });
  }

  byModel(item) {
    item.trWaits = true;
    const which = item.id,
      text = item.text,
      at = this.chat.index(which);
    const before = this.chat.items.slice(Math.max(0, at - 3), at).filter((i) => i.person()).map((i) => i.text);
    this.parts.translate(text, item.lang, item.trLang, before, (tr, why) =>
      this.parts.run(() => {
        const i = this.chat.get(which);
        if (!i) return;
        const none = tr === null || tr === undefined;
        i.trWaits = false;
        if (none) i.trFailed = why || '?';
        // Said again unchanged: it was in that language already.
        else if (words.of(tr).join(' ') !== words.of(text).join(' ')) i.tr = tr;
        if (i.text.length > text.length && !none) this.byModel(i); // More was said meanwhile.
        this.changed(true);
      }),
    );
  }

  // ------------------------------------------------------------------ handing over

  unsentText() {
    const all = this.chat.unsent().map((i) => i.text);
    if (this.live && !this.live.held) all.push(this.live.text);
    return all.join(' ');
  }

  /** What was said last belongs to a recording of the screen, also once that is over: its "over" doesn't send what was said before it. */
  saidOnScreen() {
    if (this.live) return !!this.live.held;
    const last = this.chat.items.filter((i) => i.person() && !i.screen).pop();
    return !!last && !!last.held && !last.request;
  }

  /** The screen is being recorded, or what was said last belongs to that: what was said before it is over. */
  cutByScreen() {
    return this.saidOnScreen() || this.screens.some((s) => s.to === Infinity);
  }

  /** Did what was said just now end with the send word? Asked once it's quiet; it only ever sends. */
  check() {
    if (this.assistant === NOBODY || this.phase !== 'RECORDING' || !this.sendWords.length || this.saidOnScreen()) return;
    const text = this.unsentText();
    if (!text.trim()) return;
    const asked = this.version,
      before = sendWord.endsWith(text, this.sendWords),
      repeated = sendWord.endings(text, this.sendWords) >= 2;
    this.onceQuiet(asked, repeated ? ChatSession.REPEATED_QUIET_MS : ChatSession.SEND_QUIET_MS, () => {
      if (this.heardTwice(text)) this.cantSend('the last message was heard again after a break and is not sent twice');
      else if (repeated) this.ask(false, true);
      else if (before !== null) this.meant(asked, before, text, '');
      else this.listenAgain(asked, text);
    }, before !== null);
  }

  /** Once no words have come for so long. A service that says how far it has heard counts from the last word itself, and while its connection is broken nobody knows. waits: somebody is waiting for the result, so the service is asked to hurry. */
  onceQuiet(asked, ms, then, waits) {
    const quiet = this.hearing.quietBehind();
    this.parts.later(quiet < 0 ? ms : Math.max(50, ms - quiet), () => {
      if (!this.stillTheEnd(asked)) return;
      const now = this.hearing.quietBehind();
      // Recording the screen ends what was said before it, whatever is said then.
      if (this.cutByScreen() || (now < 0 ? quiet < 0 : now >= ms)) return void then();
      if (waits && now >= 0 && now <= quiet) this.hearing.hurry(); // There was a sound: whether it was words shows soon.
      this.onceQuiet(asked, ms, then, waits);
    });
  }

  /** Nothing was said since, and it can still be sent. */
  stillTheEnd(asked) {
    return asked === this.version && this.assistant !== NOBODY && this.phase === 'RECORDING' && !this.sendAsked;
  }

  /** After a break in the connection its sound is sent again: the last message can come once more, "over" and all. */
  heardTwice(text) {
    const old =
      (this.live ? this.hearing.written() < this.handedMs : this.chat.unsent().every((i) => i.to <= this.handedMs)) ||
      (!this.timed && this.backAt > this.lastHandAt && this.parts.now() - this.backAt < HEARD_AGAIN_MS); // Not every service tells the time of its words.
    let said = text;
    for (let t = text; t !== null; t = t === '' ? null : sendWord.endsWith(t, sendWord.sendCandidates(this.sendWords))) said = t;
    return old && words.echo(said, this.handedText);
  }

  /**
   * The live text ends with another word, but it often writes "or", "hold on" or a name for "over",
   * and the text alone can't tell: the accurate model listens to the last seconds once more.
   */
  listenAgain(asked, text) {
    if (this.cutByScreen()) { // Up to where the recording of the screen began: what came then belongs to that.
      const s = this.screens[this.screens.length - 1], began = s ? s.from : 0;
      if (began > this.handedMs) this.listenTo(asked, text, Math.max(this.handedMs, began - LISTEN_MS), began, this.parts.now(), this.lastSpoke(), 0);
      return;
    }
    const now = this.parts.now(),
      quiet = now - Math.max(this.lastVoiceAt, this.soundOver);
    // The live text comes later than the voice: "over" may be on its way. A noise doesn't hold it for long.
    if (quiet < ChatSession.SEND_QUIET_MS && now - this.lastWordAt < NOISE_HOLDS_MS) {
      this.parts.later(ChatSession.SEND_QUIET_MS - quiet, () => this.stillTheEnd(asked) && this.listenAgain(asked, text));
      return;
    }
    // In a noise, or with a voice too quiet to be noticed, only the words say when it was.
    const voiceUnknown = quiet < ChatSession.SEND_QUIET_MS || now - quiet <= this.lastHandAt;
    const length = this.hearing.length(),
      voiceEnd = length - (voiceUnknown ? now - this.lastWordAt : quiet),
      // Words come within about 3 s: when they are later than that, there was a voice nobody noticed.
      to = Math.min(length, Math.max(voiceEnd, length - (now - this.lastWordAt) - WORDS_AFTER_MS) + LISTEN_AFTER_MS);
    if (this.heldAt(voiceEnd - 1000, voiceEnd)) return; // That voice belongs to a recording of the screen; its words are on their way.
    // Never from before the last message: its "over" is there.
    this.listenTo(asked, text, Math.max(this.handedMs, voiceEnd - LISTEN_MS), to, now, this.lastSpoke(), 0);
  }

  /**
   * from..to: the stretch, the same at each try; now, voice: when the first try was, and the last voice then. held: how
   * often it was refused so far. When somebody has spoken since, it isn't asked again and a late answer doesn't count: the
   * words for that voice may still be on their way (written at pauses, they come only after one), and what is sent now
   * would end in the middle of them.
   */
  listenTo(asked, text, from, to, now, voice, held) {
    this.parts.listen(from, to, (heard, why) =>
      this.parts.run(() => {
        if (!this.stillTheEnd(asked)) return;
        if (heard === null) {
          this.cantSend(why);
          return;
        }
        if (this.notice) {
          this.notice = ''; // It works again.
          this.changed(false);
        }
        if (sendWord.endsWith(heard, this.sendWords) === null) return;
        if (held > 0 && this.lastSpoke() !== voice) {
          this.talkedOn(text, 'somebody spoke before it could be checked');
          return;
        }
        if ((this.speaking || now - this.readUntil < LISTEN_MS) && words.echo(heard, this.justRead)) {
          this.parts.log('chat: the send word at the end was read aloud by the computer');
          return;
        }
        this.parts.log('chat: the live text ends with another word, but the sound with the send word');
        const extra = sendWord.extraWords(text, heard, this.sendWords);
        this.meant(asked, sendWord.cut(text, extra), heard, sendWord.lastWords(text, extra));
      }),
      (why) =>
        this.parts.run(() => {
          if (!this.stillTheEnd(asked)) return;
          if (held >= HELD_AGAIN_MS.length) {
            this.cantSend(why);
            return;
          }
          this.parts.log(`chat: the send word can't be listened for yet, again in ${HELD_AGAIN_MS[held]} ms: ${why}`);
          this.parts.later(HELD_AGAIN_MS[held], () => {
            if (!this.stillTheEnd(asked)) return;
            if (this.lastSpoke() !== voice) this.talkedOn(text, why);
            else this.listenTo(asked, text, from, to, now, voice, held + 1);
          });
        }),
    );
  }

  /** When somebody spoke last, also over an answer that is read aloud (soundOver). */
  lastSpoke() {
    return Math.max(this.lastVoiceAt, this.soundOver);
  }

  /**
   * More words are checked anew. When none come it was only a sound, and the send word has done nothing: that is said, also
   * when the same words were written once more meanwhile (a finished line) and the check of those no longer had it in its sound.
   */
  talkedOn(text, why) {
    const handed = this.lastHandAt;
    this.parts.log('chat: somebody spoke since: the send word before that sends nothing');
    this.parts.later(TALKED_ON_MS, () => {
      const now = this.unsentText();
      if (this.assistant === NOBODY || this.phase !== 'RECORDING' || this.sendAsked || handed !== this.lastHandAt || !now.trim()) return;
      if (words.of(now).length <= words.of(text).length) this.cantSend(why);
    });
  }

  /**
   * The send word came last: to send, or as a word of the sentence ("until the show is over")?
   * ending: the text that ends with it; insteadOfIt: what the live text wrote for it, "" nothing else.
   */
  meant(asked, before, ending, insteadOfIt) {
    if (!before.trim()) {
      this.ask(false, true, insteadOfIt);
      return;
    }
    const word = this.sendWords.find((w) => sendWord.endsWith(ending, [w]) !== null);
    this.parts.judge(before, word, (v, why) =>
      this.parts.run(() => {
        if (!this.stillTheEnd(asked)) return;
        if (!v) {
          this.cantSend(why);
          return;
        }
        this.parts.log('chat: send word? ' + Math.round(v.send * 100) + ' %');
        if (v.send >= SEND_AT) this.ask(false, true, insteadOfIt);
      }),
    );
  }

  /** The send word didn't send, or nobody can tell whether it was said: why. */
  cantSend(why) {
    this.notice = 'send word: ' + why;
    this.parts.log('chat: nothing is sent by the send word: ' + why);
    this.changed(false);
  }

  /**
   * The words still being recognised are finished first; without a connection it goes once it's back.
   * word: the send word did it; insteadOfIt: what the live text wrote for it, "" nothing else.
   */
  ask(auto, word, insteadOfIt = '') {
    if (this.phase !== 'RECORDING' || (this.assistant === NOBODY && !this.sendScreen)) return;
    this.notice = '';
    this.sendAsked = true;
    this.sendAuto = auto;
    this.sendWord = word;
    this.insteadOfIt = insteadOfIt;
    this.sendAskedAt = this.parts.now();
    this.sendUpTo = this.hearing.length();
    if (this.hearing.state() === 'OPEN') {
      if (!this.live && this.hearing.length() - this.hearing.written() < 700) {
        this.tryHand();
        return;
      }
      this.lastWords();
    } else this.tryHand();
    this.changed(false);
  }

  /** Asks for the words still being recognised. A service that takes its time for them always answers; another one is waited for only so long. */
  lastWords(more = 0) {
    const asked = this.sendAskedAt;
    this.hearing.finish();
    if (!this.slow()) this.parts.later(ChatSession.FINISH_MS + more, () => asked === this.sendAskedAt && this.tryHand());
  }

  /** The service takes its time for the words, and says how far they go. */
  slow() {
    return this.hearing.wordsTakeMs() > 0;
  }

  /** The service takes its time for the words, and hasn't said yet what was heard then. False without a connection: nothing can come. */
  awaited(at) {
    const to = this.slow() ? this.hearing.heardTo() : -1;
    return to >= 0 && this.hearing.length() - (this.parts.now() - at) > to;
  }

  /** How long ago the words that come now were said: a service that takes its time tells. */
  saidAgo() {
    return this.slow() ? this.hearing.length() - this.hearing.heardTo() + this.hearing.quietBehind() : 0;
  }

  /** What is being recognised counts as finished, the way it was heard. */
  asHeard(to) {
    const l = this.live;
    this.heardLine({ text: l.text, lang: l.lang, voice: '', tr: l.tr || null, startMs: -1, endMs: to });
  }

  tryHand() {
    if (!this.sendAsked || this.phase !== 'RECORDING') return;
    if (this.hearing.state() !== 'OPEN' && this.hearing.length() - this.hearing.written() > 700) return; // Once it's back.
    if (this.slow()) {
      if (this.hearing.written() < this.sendUpTo - 700) return; // They are on their way. What is being recognised behind them was said later.
    } else if (this.live) {
      if (this.parts.now() - this.sendAskedAt < ChatSession.FINISH_MS) return;
      this.asHeard(this.hearing.length()); // It didn't finish them: they go as they were heard.
      if (!this.sendAsked) return;
    }
    this.sendAsked = false;
    if (this.sendScreen) this.handScreen();
    else this.handOver(this.sendAuto);
  }

  handOver(auto) {
    this.lastHandAt = this.parts.now();
    this.handedMs = this.slow() ? Math.max(this.sendUpTo, this.hearing.written()) : this.hearing.length();
    this.version++; // A check under way was about this.
    const of = this.chat.unsent();
    if (this.sendWord && !auto && of.length) {
      const end = of[of.length - 1];
      end.text = this.withoutWord(end.text);
      if (!end.text.trim() || sendWord.onlySendWords(end.text, this.sendWords)) {
        this.chat.remove(end);
        of.pop();
      }
    }
    if (!of.length) {
      if (!auto && this.parts.noWords) this.parts.noWords();
      this.changed(true);
      return;
    }
    this.handedText = of.map((i) => i.text).join(' ');
    const request = this.id + '-' + ++this.turns,
      to = this.assistant;
    for (const i of of) Object.assign(i, { request, handedTo: to, sent: 'SENDING' });
    this.newest = request;
    if (this.sendWord && !auto) this.byWord.add(request);
    this.changed(true);
    this.hand(request, to, of, auto);
    if (to === BUILT_IN) this.there(request); // It's in the app itself: handed over is there.
  }

  /** The recording of the screen, with what you said: also when that is nothing. */
  handScreen() {
    const { rec, to } = this.sendScreen, now = this.parts.now();
    this.sendScreen = null;
    this.lastHandAt = now;
    this.handedMs = this.slow() ? Math.max(this.sendUpTo, this.hearing.written()) : this.hearing.length();
    this.version++;
    const of = this.chat.withScreen(rec.id), request = this.id + '-' + ++this.turns;
    this.handedText = of.map((i) => i.text).join(' ');
    of.push(this.chat.add(new Item({ text: title(rec), sound: true, screen: rec.id, at: now, part: this.part })));
    for (const i of of) Object.assign(i, { request, handedTo: to, sent: 'SENDING' });
    this.newest = request;
    const words = wordsOf(rec, of);
    this.screenIs(rec.id, ''); // What of it isn't written down yet goes along with what you send next.
    this.hand(request, to, of, false, rec, words);
  }

  /**
   * The send word isn't part of the message, nor is what the live text wrote for it: insteadOfIt.
   * Anything else at the end was said after it.
   */
  withoutWord(text) {
    const without = sendWord.endsWith(text, this.sendWords);
    // Said twice, both go; "it's over. Over." keeps its sentence.
    if (without !== null) return sendWord.onlySendWords(without, this.sendWords) ? '' : without;
    return sendWord.endsWith(text, [this.insteadOfIt]) ?? text.trim();
  }

  hand(request, to, of, auto, screen = null, words = []) {
    const missed = this.notHeard.filter((m) => m.from === to);
    this.notHeard = this.notHeard.filter((m) => m.from !== to);
    this.changed(true);
    this.parts.hand({ request, assistant: to, text: said(of, english, true), several: of.some((i) => i.who === 'OTHER'), auto, aloud: this.isAloud, at: of[0].at, missed, screen, words });
  }

  // ------------------------------------------------------------------ what comes back

  /** In order (parts.run). A part of an answer (request "" news nobody asked for). insert: a text to insert. title may be left out. */
  answer(request, from, number, text, insert, title, more) {
    if (more === undefined) [title, more] = ['', title];
    if (number > 0) {
      const key = from + ':' + number;
      if (this.numbers.has(key)) return;
      this.numbers.add(key);
    }
    this.there(request);
    const i = put(this.chat, request, from, number, text, insert, title, more, this.parts.now());
    if (this.isAloud && !insert && this.phase === 'RECORDING' && text.trim()) {
      this.toSpeak.push({ item: i.id, request, from, number, text, since: this.parts.now() });
      this.soon();
      this.tick();
    }
    this.changed(true);
  }

  /** In order (parts.run). How far a message is; why: what it waits for, or why it failed. */
  sent(request, state, why) {
    if (state === 'THERE' && !why) this.there(request);
    if (mark(this.chat, request, state, why)) this.changed(true);
  }

  /** It's on the assistant's side. No sound once you've gone on talking: it can take minutes without a connection. */
  there(request) {
    if (!this.byWord.delete(request) || this.phase !== 'RECORDING' || this.live || this.chat.unsent().length) return;
    this.tone('SENT');
  }

  tone(which) {
    this.toneUntil = this.parts.now() + TONE_MS;
    this.parts.tone(which);
  }

  // ------------------------------------------------------------------ reading aloud

  /** Something is being read, or was a moment ago: the microphone may hear it. ago: or was so many ms ago. */
  reading(ago = 0) {
    return this.speaking !== null || this.parts.now() - ago < this.readUntil;
  }

  tick() {
    if (this.ticking) return;
    this.ticking = true;
    this.parts.later(200, () => this.ticked());
  }

  ticked() {
    this.ticking = false;
    if (this.phase !== 'RECORDING') return;
    if (this.paused && this.noWords()) this.goOn();
    this.speakNext();
    const every = this.seconds * 1000;
    if (every > 0 && this.assistant !== NOBODY && !this.sendAsked && this.parts.now() - this.lastHandAt >= every) {
      // In the middle of a sentence it waits a little for its end.
      if (!this.chat.unsent().length && (!this.live || this.live.held)) this.lastHandAt = this.parts.now();
      else if (!this.live || this.parts.now() - this.lastHandAt >= every + Math.min(10_000, every / 2)) this.ask(true, false);
    }
    if (this.seconds > 0 || this.toSpeak.length || this.speaking || this.paused) this.tick();
  }

  /** Only into silence, only for your newest message, never later. */
  speakNext() {
    if (this.paused) return;
    const now = this.parts.now();
    while (!this.speaking && this.toSpeak.length) {
      const p = this.toSpeak[0];
      // With the clock on, a new part goes out while the answer to the last one is still on its way: that one is read all the same.
      const older = this.seconds === 0 && p.request !== '' && p.request !== this.newest;
      const saidMore = this.seconds === 0 && this.wordsSince() >= 2;
      if (older || saidMore || now - Math.max(p.since, this.readAt) > ChatSession.WAIT_FOR_QUIET_MS) {
        this.toSpeak.shift();
        this.unheard(p, '', older || saidMore);
        this.changed(true);
        continue;
      }
      // A sound holds it until it's clear whether words come of it (they show a while later); noise doesn't.
      // Without a connection no words can come, so any sound may be somebody speaking.
      const sound = now - this.lastVoiceAt < ChatSession.QUIET_MS && (this.lastVoiceAt - this.soundSince < ChatSession.NOISE_MS || this.hearing.state() !== 'OPEN');
      if (sound) this.hearing.hurry();
      // Its words are still being fetched.
      if (this.live && this.slow() && this.hearing.quietBehind() >= ChatSession.QUIET_MS) this.hearing.apart(); // Nothing was said for long enough, but the service keeps its line open for longer: closed, it doesn't hold the answer.
      if (this.live || sound || this.awaited(this.soundSince) || now < this.toneUntil || now - this.lastWordAt < ChatSession.QUIET_MS) return;
      this.toSpeak.shift();
      this.speaking = p;
      this.talkedOver = false;
      this.justRead = this.justRead.slice(-600) + ' ' + p.text;
      this.changed(false);
      this.parts.speak(p, (chars) => this.parts.run(() => this.spoke(p, chars)));
      this.soon();
    }
  }

  /** Somebody begins to speak over it, or it was only a moment. An answer that has paused once doesn't get quieter any more: a television would keep it quiet to its end. */
  softer(on) {
    if (this.soft === on || (on && (!this.speaking || this.paused || this.speaking.item === this.pausedItem))) return;
    this.soft = on;
    if (on) this.parts.log('chat: a voice over the answer: quieter');
    this.parts.softer(on);
  }

  /** Somebody seems to speak over it: words show it for sure, but seconds later. */
  pause() {
    if (!this.speaking) return;
    this.hearing.hurry();
    if (this.speaking.item === this.pausedItem) return;
    this.pausedItem = this.speaking.item;
    this.paused = this.parts.pauseSpeaking();
    this.pausedAt = this.parts.now();
    this.parts.log('chat: a voice over the answer: ' + (this.paused ? 'it pauses' : "the system's own voice can't pause and reads on"));
  }

  /** Nothing came of the sound that paused it. Without a connection no words can come, so then only quiet says so. */
  noWords() {
    const now = this.parts.now();
    if (this.awaited(this.soundOver) && now - this.pausedAt < PAUSED_MS) return false;
    return now - Math.max(this.lastVoiceAt, this.soundOver) >= ChatSession.NOISE_MS || (now - this.pausedAt >= PAUSED_MS && this.hearing.state() === 'OPEN');
  }

  goOn() {
    this.paused = false;
    this.softer(false);
    this.parts.log('chat: no words came: the answer goes on');
    this.parts.resumeSpeaking();
  }

  soon() {
    if (this.speaking && this.toSpeak.length && this.parts.soon) this.parts.soon(this.toSpeak.slice(0, 2));
  }

  /** Your words since you last handed something over. */
  wordsSince() {
    let n = 0;
    // What is kept for a recording of the screen counts as long as it is the newest: later answers are to be heard.
    for (const i of this.chat.items) if (i.who === 'ME' && !i.sound && i.sent === 'NO' && !i.request && (!i.held || i.at > this.lastHandAt)) n += words.real(i.text);
    if (this.live && this.live.who === 'ME') n += words.real(this.live.text);
    return n;
  }

  spoke(p, chars) {
    if (this.speaking !== p) return;
    this.speaking = null;
    this.softer(false);
    const now = this.parts.now();
    this.readAt = now;
    this.readUntil = now + 1500;
    // A sound still going on as one part ends doesn't hold the next.
    if (now - this.soundOver < 700) {
      this.soundSince = now - this.nearRun.at < 700 ? now - ChatSession.NOISE_MS : 0; // A soft one is most likely what was read itself: its words needn't be awaited.
      this.lastVoiceAt = now;
    }
    const i = this.chat.get(p.item);
    if (chars < 0 || chars >= p.text.length) {
      if (i && !i.heard) i.heard = HEARD;
      if (p.number > 0) this.parts.heard(p.from, p.number);
    } else this.unheard(p, p.text.substring(0, chars), this.talkedOver);
    this.changed(true);
    this.speakNext();
    this.tick();
  }

  /** talkedOver: because you went on talking; else it is still offered to read. */
  unheard(p, upTo, talkedOver) {
    const i = this.chat.get(p.item);
    if (i) {
      i.heard = !upTo.trim() && i.heard !== HEARD && i.heard !== PART ? MISSED : PART;
      if (talkedOver && p.number > 0) i.fresh = false; // The assistant is told it wasn't heard and says it again if it still matters. The built-in one (number 0) isn't told: its answers stay offered.
    }
    if (p.number > 0) this.notHeard.push({ from: p.from, number: p.number, upTo });
  }

  /** Stops reading. why "": you switched it off, so nothing counts as missed. */
  quiet(why) {
    this.talkedOver = why === PART;
    if (why) for (const p of this.toSpeak) this.unheard(p, '', this.talkedOver);
    this.toSpeak = [];
    if (this.speaking) this.parts.stopSpeaking(); // It tells how far it got (spoke).
    if (this.paused) this.parts.resumeSpeaking(); // Silent now, but the next answer is to be heard.
    this.paused = false;
  }

  /** What wasn't heard by the end. After over(). */
  missed() {
    return this.notHeard;
  }
}

/** Puts it behind what it answers, so what you're saying meanwhile stays the newest. */
function put(chat, request, from, number, text, insert, title, more, now) {
  let after = -1,
    same = null;
  if (request)
    for (const i of chat.items) {
      if (i.request !== request) continue;
      after = i.id;
      if (i.who === 'ASSISTANT') same = i;
      else {
        i.sent = 'ANSWERED';
        i.why = '';
      }
    }
  if (same && same.open && !same.insert && !insert) {
    same.text = markdown.join(same.text, text);
    same.open = more;
    same.fresh = true;
    same.lastNumber = Math.max(same.lastNumber, number);
    return same;
  }
  // What you said may have been answered before, by it or another one: the newest answer is the last.
  if (after >= 0) for (let n = chat.index(after) + 1; n < chat.items.length && earlier(chat, chat.items[n], request); n++) after = chat.items[n].id;
  const i = new Item({
    who: 'ASSISTANT',
    number: from,
    request,
    text: insert ? text.trim() : text.trimEnd(),
    insert,
    title: (title || '').trim(),
    open: more && !insert,
    fresh: true,
    at: now,
    lastNumber: number,
  });
  return after < 0 ? chat.add(i) : chat.addAfter(after, i);
}

/** An answer to what has been handed over anew since. */
function earlier(chat, a, request) {
  if (a.who !== 'ASSISTANT' || a.request === request) return false;
  if (!a.request) return a.lastNumber === 0; // Of a version before 5.0; news has a number.
  return !chat.items.some((i) => i.person() && i.request === a.request);
}

function mark(chat, request, state, why) {
  let any = false;
  for (const i of chat.items) {
    if (i.request !== request) continue;
    any = true;
    if (i.who === 'ASSISTANT') {
      if (state === 'ANSWERED' || state === 'FAILED') i.open = false;
      continue;
    }
    // "There" can come after its first answer.
    if (i.sent === 'ANSWERED' && state !== 'FAILED') continue;
    i.sent = state;
    i.why = why;
  }
  return any;
}

// Lowered by tests.
Object.assign(ChatSession, { SEND_QUIET_MS: 1500, REPEATED_QUIET_MS: 700, FINISH_MS: 1500, QUIET_MS: 1100, NOISE_MS: 3000, WAIT_FOR_QUIET_MS: 30_000, END_MS: 6000 });
Object.assign(ChatSession, { put, mark, View });

module.exports = { ChatSession, View, put, mark, SAME_BUBBLE_MS, BUBBLE_CHARS, TRANSLATED_CHARS };
