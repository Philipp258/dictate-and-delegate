'use strict';
// Port of HandsFreeSession.java.
//
// One hands-free call, without the platform: microphone frames go in, your messages and
// replies to read aloud come out. It's strictly turn-based, with an open floor: when nobody holds
// the turn, whoever starts first gets it.
//
//  - You take the floor by speaking (the segmenter's three layers decide what counts). You hold
//    it while you talk, while your words are written down, and while you have unsent text,
//    until the message goes or your turn comes to nothing. Only the send word (Jev checks it was
//    meant; it acts after sendQuietMs of quiet with no word added), Send now or the call's end
//    send it: a pause never does, however long, since you may only be thinking. A silence doesn't
//    end the call either: only your end words or hanging up do.
//  - Never over you: a reply plays only on an open floor. Your turn starts with BARGE_WORDS words
//    of yours; a sound before that holds a reply LIVE_LAG_MS at most. Once your turn has words,
//    every reply not played yet is dropped (also one arriving meanwhile); it doesn't wait to play
//    later. A sound over a reply stops it only once BARGE_WORDS words of yours are heard in it,
//    and the same between the pieces of one answer: a sound doesn't hold the next one. Only replies to your newest message play. Your next message (or the call's end) carries
//    how far you heard and what didn't play, so what still matters is said again.
//  - Every decision it makes is a reason on screen (reasons()), in plain words, and in the log;
//    a few moments get a quiet sound (Cue).
//
// handsfree-call.js wires it to the microphone, the link and the voice.
//
// Java → JS: the Java's threads become async work. The work queue (writing down, checks) and the
// outbox (handing messages over) are SerialQueues, so their order holds; the voices and the speech
// pool are plain concurrent promises. Methods that blocked in Java and that callers wait on
// (sendLeftover, awaitDelivered) return promises; everything else returns at once, as in Java.
//
// Names that clash in JS (a Java field and a method of the same name): live() → liveState(),
// reply() (the text being read) → replyText(); the LiveText stays the `live` property.
//
// Injected interfaces (all may return promises where marked async):
//   transcriber: (wav: Buffer, signal: AbortSignal or null) → async string, or
//     { transcribe(wav, signal) }. Throws when it fails; the signal aborts a try that was given up.
//   judge (property): (said, context) → async Verdict { choice, send, end, cost (Number|null) },
//     or { judge(said, context) }; context: { candidate, pauseBeforeMs, quietAfterMs } about a
//     send word at the end ({} without one). null: the send and end words decide. Throws when it
//     can't tell.
//   sender: { newRequest?() → string, async send(text, request, wait, { missed, kept }) } — the
//     message is on its way in order as soon as send returns; it resolves once it arrived and throws
//     when it won't. missed: [{ n, upTo }], the replies you didn't hear to their end; kept(): to be
//     called once the message can't be lost any more. An error with withdrawn: true: its words are
//     in a note.
//   speaker: { async prepare(request, text) → prepared (never throws), play(request, text,
//     prepared, playback {started(durationMs), ended(played)}), playing?() → boolean,
//     heardChars?() → int, drop?(prepared), stop() }.
//   live (property): LiveText { audio(frame), speech(), text() → string, async take(waitMs),
//     discard(), working() → boolean, failure() → string, close() }.
//   changed: () → void, called after anything changes.

const HandsFree = require('./handsfree');
const { Segmenter } = HandsFree;
const { format, tr, sleep, withTimeout, TimeoutError, SerialQueue } = require('./util');
const { CallSounds } = require('./call-sounds');
const crypto = require('crypto');

const State = Object.freeze({ LISTENING: 'LISTENING', READING: 'READING', ENDED: 'ENDED' });

/**
 * What the screen shows, and nothing else: you can talk, your message is on its way, it's
 * there and being answered, or a reply is read.
 */
const Phase = Object.freeze({ LISTENING: 'LISTENING', SENDING: 'SENDING', WORKING: 'WORKING', READING: 'READING' });

/** Who holds the turn. */
const Floor = Object.freeze({ OPEN: 'OPEN', YOU: 'YOU', REPLY: 'REPLY' });

/** What's happening right now, in more detail than Phase: the live line on screen. */
const Live = Object.freeze({
  LISTENING: 'LISTENING',
  HEARING: 'HEARING',
  WRITING: 'WRITING',
  WAITING_SEND: 'WAITING_SEND',
  SENDING: 'SENDING',
  SENT: 'SENT',
  WAITING_REPLY: 'WAITING_REPLY',
  REPLY_WAITING: 'REPLY_WAITING',
  REPLY_COMING: 'REPLY_COMING',
  PLAYING: 'PLAYING',
  MUTED: 'MUTED',
  ENDED: 'ENDED',
});

/** The moments that get a quiet sound. */
const Cue = Object.freeze({ HEARD: 'HEARD', SENT: 'SENT', REPLY: 'REPLY', FAILED: 'FAILED' });

/**
 * What the microphone hears right now, for the meter on screen: quiet, a sound that doesn't count
 * as your speech (too quiet against the background, or too short so far), or your voice.
 */
const Hearing = Object.freeze({ QUIET: 'QUIET', SOUND: 'SOUND', VOICE: 'VOICE' });

/** A new request ID: characters nobody misreads. */
function requestId() {
  const alphabet = 'abcdefghijkmnpqrstuvwxyz23456789';
  let s = '';
  for (let i = 0; i < 12; i++) s += alphabet[crypto.randomInt(alphabet.length)];
  return s;
}

/** BigDecimal.stripTrailingZeros().toPlainString() for a Number: 0.00002, never 2e-5. */
function plain(n) {
  if (!Number.isFinite(n)) return String(n);
  const [m0, e0] = n.toExponential(12).split('e');
  const neg = m0.startsWith('-');
  const digits = m0.replace('-', '').replace('.', '').replace(/0+$/, '') || '0';
  const point = Number(e0) + 1;
  let s;
  if (digits === '0') s = '0';
  else if (point <= 0) s = '0.' + '0'.repeat(-point) + digits;
  else if (point >= digits.length) s = digits + '0'.repeat(point - digits.length);
  else s = digits.slice(0, point) + '.' + digits.slice(point);
  return (neg && s !== '0' ? '-' : '') + s;
}

/** An exception's message as Java's String.valueOf(ex.getMessage()) gives it. */
function message(ex) {
  if (ex instanceof Error) return String(ex.message);
  return String(ex);
}

/** A single-thread executor that can be shut down: run() after shutdown is refused (false). */
class Queue {
  constructor(onError) {
    this.queue = new SerialQueue();
    this.shut = false;
    this.onError = onError;
  }

  /** Runs task in order; false when shut down (it doesn't run). */
  execute(task) {
    if (this.shut) return false;
    this.queue.run(task).catch((ex) => this.onError(ex));
    return true;
  }

  shutdown() {
    this.shut = true;
  }

  /** Shut down and everything handed in has run. */
  terminated() {
    return this.shut && this.queue.pending === 0;
  }
}

const SILENCE = Buffer.alloc(640);

/** Filler sounds that aren't words of yours, for BARGE_WORDS. */
/** What speech models write for noise: not words of yours. */
const NOISE_TEXTS = new Set(['thanks for watching', 'thank you for watching', 'thank you', 'you', 'bye']);
const FILLERS = new Set(['um', 'umm', 'uh', 'uhh', 'uhm', 'hm', 'hmm', 'mm', 'mmm', 'mhm', 'ah', 'ahh', 'oh', 'er', 'erm', 'eh', 'huh']);

/** A reply waiting to be read: being prepared until ready. */
class Held {
  constructor(request, text, arrived, n) {
    this.request = request;
    this.text = text;
    /** Its number, for what is told of it (0: the app's own words, nothing is told). */
    this.n = n;
    this.prepared = null;
    this.ready = false;
    /** Why it waited was shown (once per reason): told, and the last reason shown. */
    this.told = false;
    this.toldWhy = null;
    /** The seconds its voice has been fetched for, as last shown (0: not shown). */
    this.voiceShown = 0;
    /** Tries to play it that failed before (its voice fetched afresh each time). */
    this.failures = 0;
    /** When it arrived and when its voice was ready, for the timings in the log. */
    this.arrived = arrived;
    this.readyAt = 0;
    /** Not to be played (an outdated reply, or the call ended): its voice, when it comes, is let go. */
    this.dropped = false;
    /** The number of the message it answers (0: none). */
    this.answers = 0;
  }
}

/**
 * A reply you didn't hear to its end (upTo: the words you heard of it), for your next message;
 * claimedBy is the number of the message on its way with it (0: none): removed once that one is
 * delivered, free again if it couldn't be sent.
 */
class Missed {
  constructor(n, upTo) {
    this.n = n;
    this.upTo = upTo;
    this.claimedBy = 0;
  }
}

/**
 * Words taken from live transcription. phrase: the send or end words that ended the turn (null: none
 * did); audio: the parts they were said in; all: everything of the turn (the call ended while they
 * were on their way).
 */
class Taken {
  constructor(text, phrase, audio, all) {
    this.text = text;
    this.phrase = phrase;
    this.audio = audio;
    this.all = all;
  }

  /** Without the send or end word. */
  words() {
    const cut = this.phrase == null ? null : HandsFree.endsWith(this.text, this.phrase);
    return (cut == null ? this.text : cut).trim();
  }
}

/** Waits for it, at most ms: true once it's done. */
function within(promise, ms) {
  let timer;
  return Promise.race([promise.then(() => true), new Promise((done) => (timer = setTimeout(() => done(false), ms)))]).finally(() => clearTimeout(timer));
}

/** A pass over a turn's parts in one, running in the background. */
class Whole {
  constructor(parts, started) {
    this.parts = parts;
    this.started = started;
    this.done = 0;
    this.text = null; // A promise of the text.
  }
}

const bytesOf = (parts) => parts.reduce((n, p) => n + p.length, 0);

const secondsOf = (bytes) => Math.max(1, Math.round(bytes / HandsFree.BYTES_PER_SECOND));

/** The last few words, for the log. */
function tail(text) {
  const w = String(text).trim().split(/\s+/);
  return (w.length > 6 ? '…' : '') + w.slice(Math.max(0, w.length - 6)).join(' ');
}

const quote = (word) => '"' + word + '"';

const isLetterOrDigit = (c) => /[\p{L}\p{N}]/u.test(c);

class HandsFreeSession {
  /**
   * options: { pauseMs, takeMs = DEFAULT_TAKE_MS, gate = DEFAULT_GATE,
   * detector = LEVEL, sendWords, endWords, transcriber, sender, speaker, changed }.
   */
  constructor({
    pauseMs,
    takeMs = HandsFree.DEFAULT_TAKE_MS,
    gate = HandsFree.DEFAULT_GATE,
    detector = HandsFree.LEVEL,
    sendWords,
    endWords,
    transcriber,
    sender,
    speaker,
    changed = () => {},
  }) {
    this.pauseFrames = Math.max(1, Math.trunc(pauseMs / Segmenter.FRAME_MS));
    this.gate = gate;
    this.sendWords = sendWords;
    /** The send words as the speech model may write them ("or" for "over"): candidates Jev judges. */
    this.sendHeard = HandsFree.sendCandidates(sendWords);
    this.endWords = endWords;
    this.transcriber = typeof transcriber === 'function' ? transcriber : (wav, signal) => transcriber.transcribe(wav, signal);
    this.sender = sender;
    this.speaker = speaker;
    this.changedListener = changed;
    /** The time; tests set their own. */
    this.clock = () => Date.now();
    /**
     * Two queues, so nothing waits on what it doesn't need: work writes down what you say (in
     * order) and checks barge-ins; outbox hands your messages over (in order), so writing down
     * your next words never waits for the network and a message never waits for transcription of words
     * that came after it. Voices (each reply's audio) and speech (the speech model, Jev) run at once.
     */
    const internal = (ex) => this.log('internal error: ' + (ex && ex.stack ? ex.stack : message(ex)));
    this.work = new Queue(internal);
    this.outbox = new Queue(internal);
    this.voicesOpen = true;
    this.speechOpen = true;
    /** Live transcription, if it's on (set before the call starts). */
    this.live = null;
    /** This turn is written down from its audio: its live text looked stalled. */
    this.batchTurn = false;
    /**
     * The turn has audio live transcription missed (its connection was lost, there was no internet,
     * or it was connecting again when you started): kept, and nothing is decided on it (no send word
     * acts, a pause decides nothing) until a clean connection is open again; then the turn so far is
     * written down from its audio (catchUpNow) and live text goes on after it.
     */
    this.catchUp = false;
    this.catchUpSince = 0;
    /** When the catch-up was last tried: a failed one is tried again while you're quiet (tick). */
    this.catchUpTriedAt = 0;
    /** The catch-up's writing down failed (said once per catch-up, with a sound). */
    this.catchUpFailed = false;
    this.catchUpFailedSaid = false;
    /** A clean connection opened: the turn is cut there at the next frame (catchUpNow follows). */
    this.cutPending = false;
    /** When the clean connection opened (liveOpened): the cut waits for a gap in your words. */
    this.cutPendingSince = 0;
    /** Quiet frames in a row while a cut waits (CUT_GAP_FRAMES make a gap between words). */
    this.cutQuietFrames = 0;
    /** The check running on the work queue: since when (0: none), why, the step it awaits (stuckCheck). */
    this.checkSince = 0;
    this.stuckSaid = 0;
    this.checkWhy = '';
    this.checkAt = '';
    /** The catch-up's end put its judgement off for the stretch going on (you were talking). */
    this.judgeAfterStretch = false;
    /** The stretch ended by the cut: it ends the audio catchUpNow writes down. */
    this.cutting = false;
    /** The clean connection opened and the turn was cut: the parts before it are written down. */
    this.cut = false;
    /** How many of the turn's parts lie before the cut (live text has what's after it). */
    this.cutParts = 0;
    /** Counts catch-ups and their restarts (lost again): a cut is only made for the current one. */
    this.catchUpGen = 0;
    /** The catchUpGen the open clean connection (cutPending) is for. */
    this.cutGen = 0;
    /** The last sound for a lost connection outside your turn: not more than one per DROP_CUE_MS. */
    this.dropCuedAt = -1e15;
    /** The live text was taken for stuck this turn and proved right: not judged stuck again. */
    this.stallCleared = false;
    /** A send phrase heard in the live text is being acted on (and when it was heard, for the log). */
    this.keyword = false;
    this.phraseAgain = false;
    this.keywordAt = 0;
    /** When Send was pressed, and when your voice stopped before the check running now. */
    this.pressedAt = 0;
    this.quietAt = 0;
    /** The words of failed messages at the start of your turn: { from: the first one's turn end, tries }; null for none. */
    this.carried = null;
    /** The stretch of speech going on when a send phrase sent the turn: its audio was in that message. */
    this.dropStretch = false;
    /** Sound went with words taken from live transcription; more of its words may still come, only there (takeRest). */
    this.restDue = false;
    /** Parts without live words that couldn't be written down, and how many sounds there were then. */
    this.lateFor = [];
    this.lateAt = 0;
    /** When you started speaking in this turn, and whether its first live words were logged. */
    this.turnSpeechAt = 0;
    /** When the stretch of speech going on started (each one). */
    this.stretchAt = 0;
    /**
     * You started talking since your latest message was handed over (a new turn): every reply not
     * played yet is dropped, and one arriving now is too. Cleared when your message goes or your
     * turn comes to nothing.
     */
    this.newTurn = false;
    /** Replies handOff dropped, their voices to let go. */
    this.letGoList = [];
    /** When the latest message was handed over. */
    this.handedAt = -Infinity;
    this.firstWordsLogged = false;
    /**
     * Your turn: nothing is written down while you talk. Its audio is collected part by part (a
     * part ends at a longer pause, so in silence); at each such pause only the parts that are new
     * since the last check are written down, and the judge (Jev) is asked about the whole turn so
     * far: whether you're done. Null judge: the send and end words.
     */
    this.judge = null;
    /** The audio of this turn's parts, in order, and what changes it counts. */
    this.turnAudio = [];
    this.turnVersion = 0;
    /** Where it's kept: in files too in a real call (keepIn, before the first frame). */
    this.sounds = new CallSounds(null);
    /** The pieces of the stretch going on that are in the turn already. */
    this.stretchParts = [];
    /** After the end: the sound of your last words until their text is known. */
    this.endAudio = [];
    /** The texts of messages on their way, until they can't be lost any more. */
    this.goingTexts = [];
    /** Words that couldn't be sent at the end: a note is made of them. */
    this.endWordsLeft = '';
    this.sinceSaved = 0;
    /** When something last went on in the call (quietMs); null before the first tick. */
    this.activeAt = null;
    /** Writing down a turn going on failed (said once, until it works again). */
    this.piecesFailed = false;
    /**
     * What each part said, once written down (by identity): a later check only writes down the
     * parts that are new. Parts written down together have their text on the last of them ("" on
     * the others).
     */
    this.written = new Map();
    /**
     * The whole turn written down in one pass, started at a check alongside the new part: what's
     * sent. A part written down on its own misses the words around it; the parts' text is only for
     * the screen and for Jev.
     */
    this.whole = null;
    /** Words of your turn said over a reply (written down then): they come before its audio. */
    this.turnPrefix = '';
    /**
     * Words taken from live transcription that are in no message and not in the turn yet (Taken).
     * Whoever takes it from here has the words, once: the check that took them (into the message or
     * the turn), or, once the call ended (endTook), its end (sendUnsent).
     */
    this.taken = null;
    /** The call's end has the turn now (discarded: and what is taken later isn't needed). */
    this.endTook = false;
    this.discarded = false;
    /** Live transcription is being asked for its final text: resolves once that's done. */
    this.taking = null;
    /** Parts live transcription brought no words for. */
    this.notLive = new Set();
    /** What the end said couldn't be stored, in bytes (soundsClosed). */
    this.unstoredSaid = 0;
    /** What a running check is doing: "writing" (the speech model) or "asking" (Jev); "" none. */
    this._checkStep = '';
    /** A check (writing down, then Jev) started (for the live line's seconds), 0 when none runs. */
    this.writingSince = 0;
    /** Messages handed to the outbox and not delivered yet. */
    this.outgoing = 0;
    /** Of those, the ones the sender keeps itself (their numbers): the call needn't. */
    this.keptBySender = new Set();
    /** Replies waiting to be read: once their voice is ready, the one playing ends, or your message went. */
    this._held = [];
    /** Replies you didn't hear to their end, not yet told in a delivered message. */
    this._unheard = [];
    /** Tells of replies heard to their end (their numbers). */
    this.onHeard = () => {};
    /**
     * Messages handed to the outbox so far (each one's number), the numbers on their way, the
     * latest delivered, and each sent request's number. A reply to an older message than the
     * latest handed over is dropped.
     */
    this.handedOff = 0;
    /** What ended the call: "end words"; "" while it runs or when you hung up. */
    this.endedBy = '';
    this.latestSent = 0;
    this.onTheWay = new Set();
    this.requestNumber = new Map();
    /** The latest decisions with their reasons, oldest first. */
    this._reasons = [];
    /** The English of the last reason shown. */
    this.lastReason = '';
    this.requests = [];
    /** Request → when it was delivered, until its answer is complete (answered): for "waiting for the reply". */
    this.working = new Map();
    this.answeredEarly = new Set();
    /** Checks of your turn (writing down, Jev) queued or running. */
    this.transcribing = 0;
    this._state = State.LISTENING;
    this._pending = '';
    this._status = '';
    this._error = '';
    this._reply = '';
    this.sendAfterFlush = false;
    this.takenByYou = false;
    /**
     * Send was pressed and your message hasn't gone yet (what you said may still be written down):
     * the screen says Sending… at once, and pressing again does nothing.
     */
    this.sendPressed = false;
    /** When your last message went: a press right after it belongs to it, not to what follows. */
    this.sentAt = Number.MIN_SAFE_INTEGER / 2;
    this.mutedUntil = 0;
    this.deliveredAt = Number.MIN_SAFE_INTEGER / 2;
    /** Until when a sound of ours may be in the microphone's frames. */
    this.cueUntil = 0;
    /** A sound was heard while the microphone was paused after a reply (said once per reply). */
    this.tailHeard = false;
    this.sinceCheck = 0;
    this.events = () => {};
    /** Plays a sound, true if it did; handsfree-call's are quiet and short, and may be off. */
    this.cues = () => false;
    /** Says a short notice aloud in a voice that needs no internet (the Mac's own). */
    this.say = () => {};
    /** No internet connection (connection()): what you say waits for it. */
    this.offline = false;
    /** What keeps your messages from getting through, for as long as it lasts: { text, short } (HandsFreeCall), or null. */
    this.away = null;
    /** Send was pressed while offline: it goes once the connection is back. */
    this.sendWhenOnline = false;
    /** The turn has audio kept while offline: live transcription never heard it. */
    this.keptOffline = false;
    this.reading = 0;
    /** The reply read last: { request, at (when it ended) }. */
    this.lastRead = null;
    /**
     * Sounds over the reply being read (BARGE_WORDS): overLive, they go to live transcription (its
     * text was empty as the reply began), else they're written down to check; overFed, the sound
     * going on is going to it; overHeard, some did in this reading. overParts: sounds over it that
     * ended before their words decided (yours, if they do). overProbing, overProbed: a check being
     * written down, and how much of the sound going on was.
     */
    this.overLive = false;
    this.overFed = false;
    this.overHeard = false;
    this.overProbing = false;
    this.overTold = false;
    this.overFailTold = false;
    this.overProbes = 0;
    this.overProbed = 0;
    this.overParts = [];
    /** Those of overParts whose words are still being written down. */
    this.overChecking = new Set();
    /** How many of overParts, at their end, are pieces of the sound still going on. */
    this.overGoing = 0;
    this.overLogged = '';
    /**
     * A sound goes on into the next piece of an answer (playOn): the piece before, as its echo comes
     * late, and the words live text had long before, which aren't an interruption of this one.
     */
    this.overBefore = '';
    /** Was the reading before overLive: then what live text has came over it. */
    this.overWas = false;
    this.overOld = '';
    this.overText = '';
    this.overTextAt = 0;
    /** The first reading the sound going on was over: what is written down of it counts for all since. */
    this.overFrom = 0;
    /** When the sound going on began to count as speech, also over a reply. */
    this.soundAt = 0;
    /** You talked over a reply and no stretch of yours has been checked since: the next one ending is. */
    this.bargeUnchecked = false;
    this._sent = 0;
    this.current = null;
    this.playing = false;
    this.readingDeadline = 0;
    this.readingSince = 0;
    this.settled = false;
    this.leftoverRunning = false;
    this._voiceError = '';
    this.voiceErrorAt = 0;
    this.liveOff = '';
    this.liveOffAt = 0;
    /** When the first tick came; whether live transcription's state was logged (LIVE_CHECK_MS in). */
    this.firstTick = 0;
    this.liveChecked = false;
    /** The phrase skip logged last, so the live text's repeats don't fill the log. */
    this.lastSkip = '';
    /** Whose turn it was when last logged: "yours (why)", "ours (a reply plays)" or "silence". */
    this.turnLogged = 'silence';
    /**
     * A send phrase Jev said wasn't the end, as the turn's text (normalized): the live text keeps
     * ending with it until you say more, and that doesn't ask again. "" none.
     */
    this.heldPhrase = '';
    this.liveFailedSaid = false;
    /** The microphone's level for the meter: the loudest recent frame, falling back fast. */
    this.meterLevel = 0;
    /** Your speech since live transcription's words last changed, in ms. */
    this.speechSinceWords = 0;
    /** The live text last seen with words: only new words say live transcription works. */
    this.wordsSeen = '';
    /** The send or end word a running phrase check is about (for the live line). */
    this.phraseWord = '';

    const session = this;
    this.segmenter = new Segmenter(
      pauseMs,
      // Taking the floor needs takeMs of speech; once it's yours, short stretches count too.
      // Over a reply, BARGE_MS of your speech stops it.
      () => (session._state === State.READING ? HandsFreeSession.BARGE_MS : session.floorIsYours() ? HandsFreeSession.SHORT_MS : takeMs),
      gate,
      detector,
      {
        segment(pcm) {
          if (session._state === State.READING) {
            // A sound over the reply: its words decide.
            session.overStretch(pcm);
            return;
          }
          session.bargeUnchecked = false;
          const follows = session.segmenter.following();
          session.stretchParts = [];
          if (session.cutting) {
            // The cut for a catch-up (cutTurn): this stretch is the last before it.
            session.cutting = false;
            session.dropStretch = false;
            // Part of it may have gone with a send word already ("Over. Print it."): kept whole all
            // the same; twice is better than lost.
            session.addPart(pcm, follows, true);
            session.markCut();
            if (session.sendAfterFlush) session.check('button'); // Send pressed at the same moment: it goes after.
            return;
          }
          if (session.dropStretch && session.catchUp) {
            // "Over. Print it." in one breath, and live transcription is away: what came after the
            // send word is only in this audio. Kept whole (the part before it may come twice; never lost).
            session.dropStretch = false;
            session.log('the rest of the stretch with the phrase is kept from its audio: live transcription is away');
            session.addPart(pcm, follows, true);
            session.check(session.sendAfterFlush ? 'button' : 'pause');
            return;
          }
          if (session.dropStretch) {
            // Its words were taken from live transcription (sent, or in the turn's words).
            session.dropStretch = false;
            if ((!session.streaming() || session.live.text() === '') && session.segmenter.voicedSinceMark() >= HandsFreeSession.SHORT_MS) {
              // You talked on after they were taken, and live transcription has no words for it:
              // it's a part like any other.
              const more = Buffer.from(pcm.subarray(session.segmenter.marked()));
              session.log(format('%.1f s of the stretch came after its words were taken: kept from its audio', more.length / HandsFree.BYTES_PER_SECOND));
              session.addPart(more, false, true);
              session.check(session.sendAfterFlush ? 'button' : 'pause');
              return;
            }
            session.restDue = true;
            session.sounds.dropGoing();
            session.log(
              format('the rest of the stretch with the phrase (%.1f s) was taken from live transcription already', pcm.length / HandsFree.BYTES_PER_SECOND),
            );
            // What you said after the phrase in the same breath ("Over. Print it.") is in the
            // live text only: it's your turn's, and this is a pause like any other.
            if (session.streaming()) session.check('rest');
            return;
          }
          session.overWas = false; // Your turn has it now, and its words in live text.
          session.addPart(pcm, follows, true);
          // A longer pause: is the turn done? With Send pressed: it goes, no question.
          session.check(session.sendAfterFlush ? 'button' : 'pause');
        },
        /** A long stretch was cut (you, or a TV, talk on): kept like any part, but nothing is decided. */
        piece(pcm) {
          let follows = session.segmenter.following();
          if (session._state === State.READING) {
            session.overParts.push(pcm);
            session.overGoing++;
            session.overProbed = 0;
            return;
          }
          let mine = pcm;
          if (session.dropStretch && !session.catchUp) {
            // It went with a send word: what came before that is in the message; what came after is
            // your turn's.
            const sent = session.segmenter.marked();
            if (sent > pcm.length) return; // All of it; the next piece has the rest.
            mine = Buffer.from(pcm.subarray(sent));
            follows = false;
          }
          session.dropStretch = false;
          const part = session.addPart(mine, follows, true);
          if (part) session.stretchParts.push(part);
          const fresh = bytesOf(session.turnAudio.filter((p) => !session.written.has(p)));
          // Without live transcription a turn this long is written down as it goes on, so Send
          // doesn't wait for all of it.
          if (fresh > HandsFreeSession.LONG_TURN_S * HandsFree.BYTES_PER_SECOND && !session.streaming() && !session.catchUp && !session.offline) session.check('piece');
        },
        started(level, background) {
          session.activeAt = session.clock();
          session.soundAt = session.activeAt;
          if (session._state === State.READING) {
            // Loud as speech; only words stop a reply.
            session.log(
              format(
                'a sound over the reply (level %.0f, background %.0f): it plays on unless %d words of yours are heard in it',
                level,
                background,
                HandsFreeSession.BARGE_WORDS,
              ),
            );
            return;
          }
          if (session.live != null && typeof session.live.reconnecting === 'function' && session.live.reconnecting())
            session.startCatchUp('is connecting again');
          const taking = !session.takenByYou;
          session.takenByYou = true;
          session.stretchAt = session.clock();
          // A new turn: over a reply (you interrupted it), or without live transcription.
          // With it, your first words start it (liveText): a TV or a cough doesn't.
          if (session._state === State.READING || !session.streaming()) session.startTurn('you started talking');
          if (taking) {
            session.log(format('floor: you (level %.0f, background %.0f)', level, background));
            session.cue(Cue.HEARD);
            session.turnSpeechAt = session.clock();
            session.firstWordsLogged = false;
          }
          session.changed();
        },
        noise(speechMs, level, background) {
          session.dropStretch = false; // That stretch didn't count: the next one is yours again.
          session.overProbed = 0;
          // You talked over a reply, and the stretch it was in didn't count by its level: your
          // words still are your turn, checked now.
          if (session.bargeUnchecked && session._state === State.LISTENING) {
            session.bargeUnchecked = false;
            session.check('pause');
          } else if (session.judgeAfterStretch && session._state === State.LISTENING) {
            // The catch-up put its judgement off for this stretch: it was noise, judged now.
            session.judgeAfterStretch = false;
            session.check('pause');
          }
          session.log(format('noise ignored (%d ms, level %.0f, background %.0f)', speechMs, level, background));
          // Clicks are left out of the reasons; anything you might have meant is in. Not over a
          // reply: what's left of its echo would fill the list.
          if (speechMs >= 100 && session._state !== State.READING)
            session.reason(
              'Didn\'t count as speech: too short (%1$d ms, %2$d ms needed)',
              speechMs,
              session.floorIsYours() ? HandsFreeSession.SHORT_MS : takeMs,
            );
          // Send now during a sound too short to count: what was said before still goes.
          if (session.sendAfterFlush) session.check('button');
        },
        tooQuiet(ms, level, background) {
          session.log(format('too quiet to count (%d ms, level %.0f, background %.0f, gate ×%.1f)', ms, level, background, gate));
          if (session._state !== State.READING)
            session.reason('Didn\'t count as speech: too quiet (level %1$.0f < %2$.1f× background %3$.0f)', level, gate, background);
        },
      },
    );
    this.segmenter.cuts = true;
  }

  changed() {
    try {
      this.changedListener();
    } catch (ex) {
      /* The screen is a help. */
    }
  }

  state() {
    return this._state;
  }

  /** What you said since the last message. */
  pending() {
    return this._pending;
  }

  /** The reply being read aloud, "" when none is. */
  replyText() {
    return this._reply;
  }

  /** The last thing that happened. */
  status() {
    return this._status;
  }

  /** The last error (a part not written down, a message not sent), "" when the last try worked. */
  error() {
    return this._error;
  }

  sent() {
    return this._sent;
  }

  speaking() {
    return this.segmenter.speaking();
  }

  /** A reply's audio is coming out. */
  audioPlaying() {
    return this._state === State.READING && this.playing;
  }

  /** Replies waiting to be read. */
  held() {
    return this._held.length;
  }

  /** What's happening right now, for the live line on screen and the call bar (Java's live()). */
  liveState() {
    if (this._state === State.ENDED) return Live.ENDED;
    const now = this.clock();
    if (this._state === State.READING) return !this.playing ? Live.REPLY_COMING : Live.PLAYING;
    const voiceReady = this._held.length === 0 || this._held[0].ready;
    if (now < this.mutedUntil) return Live.MUTED;
    // A send word or your pause being checked: shown even while the stretch it ended in goes on.
    const step = this.checkStep();
    if (step === 'pause' || step === 'asking') return Live.WRITING;
    // Your voice now; a stretch goes on through the pause that ends it, which isn't hearing you.
    if (this.voiceNow()) return Live.HEARING;
    if (this.transcribing > 0) return Live.WRITING;
    if (this.sendPressed || this.outgoing > 0) return Live.SENDING;
    // A reply waiting behind your unsent words: the line says your words come first.
    const unsent = this.yourTurn(now) === 'unsent words';
    if (this.held() > 0 && !unsent) return voiceReady ? Live.REPLY_WAITING : Live.REPLY_COMING;
    if (unsent || this.hasTurn() || this._pending !== '') return Live.WAITING_SEND;
    if (this.segmenter.speaking()) return Live.HEARING;
    if (now - this.deliveredAt < HandsFreeSession.SENT_SHOWN_MS) return Live.SENT;
    if (this.waitsForReply()) return Live.WAITING_REPLY;
    return Live.LISTENING;
  }

  /** What the microphone hears right now (the meter's colour). */
  hearing() {
    if (this.voiceNow()) return Hearing.VOICE;
    // The same "clearly there" as the segmenter's too-quiet report: above its minimum and half
    // again the background.
    return this.meterLevel > Math.max(600, this.segmenter.background() * 1.5) ? Hearing.SOUND : Hearing.QUIET;
  }

  /**
   * Your voice is there now: a stretch goes on through the pause that ends it (5 s by default),
   * and that silence isn't your voice.
   */
  voiceNow() {
    return this.segmenter.speaking() && this.segmenter.silentMs() < HandsFreeSession.HEARING_MS;
  }

  /** The meter's height, 0 to 1: the microphone's recent level on a log scale (100 to 10,000). */
  meter() {
    const l = this.meterLevel;
    return l <= 100 ? 0 : Math.min(1, (Math.log10(l) - 2) / 2);
  }

  /**
   * The last words heard, for the call bar ({words, counted}), or null when there are none: your
   * unsent words (counted), or what live transcription hears while none of it counts as your
   * speech (not counted: noise, the radio, or your voice too quiet against the background).
   */
  heard() {
    const p = this._pending;
    if (p !== '') return { words: HandsFreeSession.lastWords(p, HandsFreeSession.HEARD_WORDS), counted: true };
    const l = this.live;
    if (l == null || !l.working() || this._state !== State.LISTENING || this.batchTurn) return null;
    const t = l.text();
    return t === '' ? null : { words: HandsFreeSession.lastWords(t, HandsFreeSession.HEARD_WORDS), counted: false };
  }

  /** Does live transcription bring your words as you speak (this turn)? Else they come at your pause. */
  liveWords() {
    return this.streaming();
  }

  /**
   * Why your words may not be coming through, in a few words, or "": live transcription failed or
   * has no key (the whole call), or it brought no words for NO_WORDS_MS of your speech.
   */
  trouble() {
    if (this.sounds.failing()) return tr('What you say can\'t be stored: it\'s only in memory, and lost if the app stops');
    if (this.offline) return tr('No internet connection: what you say is kept, and goes once it\'s back');
    if (this.away) return this.away.text;
    if (this.catchUp && this.cut && this.catchUpFailed) return tr('Couldn\'t write down what you said: kept; tried again shortly, or press Send');
    if (this.catchUp) return tr('Live transcription is connecting again: what you say is kept and written down once it\'s back, or press Send');
    const l = this.live;
    if (l != null && !l.working()) return tr('Live transcription failed: %1$s', l.failure());
    if (this.liveOff !== '') return tr('Live transcription is off: no %1$s key (Settings → Hands-free)', this.liveOff);
    const ms = this.speechSinceWords;
    if (this.streaming() && ms >= HandsFreeSession.NO_WORDS_MS) return tr('No words for %1$d s of sound: live transcription may not be working', Math.trunc(ms / 1000));
    return '';
  }

  /**
   * As trouble(), short, for the call bar; "" when there's none. A missing key isn't here: the
   * call bar says that in the call's first minute (liveOffRecent).
   */
  troubleShort() {
    if (this.sounds.failing()) return tr('Storage full · words in memory');
    if (this.offline) return tr('No internet connection');
    if (this.away) return this.away.short;
    if (this.catchUp && this.cut && this.catchUpFailed) return tr('Writing down failed · kept');
    if (this.catchUp) return tr('Live text away · words kept');
    const l = this.live;
    if (l != null && !l.working()) return tr('No live text · words at pauses');
    const ms = this.speechSinceWords;
    if (this.streaming() && ms >= HandsFreeSession.NO_WORDS_MS) return tr('No words for %1$d s', Math.trunc(ms / 1000));
    return '';
  }

  /** The send or end word a running check heard and waits for a pause after; "" otherwise. */
  phraseWaiting() {
    return this.checkStep() === 'pause' ? this.phraseWord : '';
  }

  /** The text's last n words, "…" before them when there were more. */
  static lastWords(text, n) {
    const w = text.trim().split(/\s+/);
    return (w.length > n ? '…' : '') + w.slice(Math.max(0, w.length - n)).join(' ');
  }

  /** Which of the words the text ends with ("" none), as set. */
  static matched(text, words) {
    for (const w of words) if (HandsFree.endsWith(text, [w]) != null) return w.trim();
    return '';
  }

  /** The latest decisions with their reasons ({at, text, times}), newest first. */
  reasons() {
    return this._reasons.slice().reverse();
  }

  /**
   * A decision, with its reason in plain words: on screen (translated), and in the log (in
   * English). The same one again in a row counts up instead of filling the list.
   */
  reason(english, ...args) {
    this.log('→ ' + (args.length === 0 ? english : format(english, ...args)));
    this.show(english, false, args);
  }

  /**
   * A reason that counts up while it lasts ("… (3 s)"): it takes the place of the last one when
   * that's the same reason, and is logged only the first time.
   */
  ongoing(english, ...args) {
    const first = english !== this.lastReason;
    if (first) this.log('→ ' + format(english, ...args));
    this.show(english, true, args);
  }

  show(english, inPlace, args) {
    const text = tr(english, ...args);
    const now = this.clock();
    const last = this._reasons.length ? this._reasons[this._reasons.length - 1] : null;
    if (last != null && inPlace && english === this.lastReason) {
      this._reasons.pop();
      this._reasons.push({ at: now, text, times: 1 });
    } else if (last != null && last.text === text) {
      this._reasons.pop();
      this._reasons.push({ at: now, text, times: last.times + 1 });
    } else this._reasons.push({ at: now, text, times: 1 });
    this.lastReason = english;
    while (this._reasons.length > HandsFreeSession.REASONS) this._reasons.shift();
    this.changed();
  }

  /**
   * A quiet sound; for CUE_MS the microphone's frames can't start your speech or a barge-in. Not
   * for HEARD: it plays while you're talking, and your speech goes on through it.
   */
  cue(c) {
    try {
      if (this.cues(c) && c !== Cue.HEARD) this.cueUntil = this.clock() + HandsFreeSession.CUE_MS;
    } catch (ignored) {
      /* A sound is a help, not a must. */
    }
  }

  /** May a sound of ours be in the frame coming in now? */
  inCue() {
    return this.clock() < this.cueUntil;
  }

  /** For the call's end: the replies you didn't hear to their end and no message told of, [{ n, upTo }]. */
  missedAtEnd() {
    return this._unheard.filter((m) => m.claimedBy === 0).map(({ n, upTo }) => ({ n, upTo }));
  }

  /**
   * After the call's end, once the messages before it are handed over: words a message that failed
   * left behind are sent now, so they aren't stranded. Tried LEFTOVER_TRIES times, not past until
   * (the clock's time). Resolves true when nothing is left. The first try is handed over at once.
   */
  async sendLeftover(until) {
    if (this._state !== State.ENDED) return true;
    this.settled = true;
    for (;;) {
      if (this.leftoverRunning) return false; // Another one is at it.
      this.leftoverRunning = true;
      let sent;
      try {
        sent = await this.leftoverOnce(until);
      } finally {
        this.leftoverRunning = false;
      }
      if (!sent) return false;
      // Words a message that failed meanwhile left (it saw this running): they go too.
      if (this.turnPrefix.trim() === '') return true;
    }
  }

  /** Words left at the end, tried LEFTOVER_TRIES times. Given up (false), they stay in what the call left: a note. */
  async leftoverOnce(until) {
    for (let tries = 0; ; tries++) {
      const text = this.turnPrefix.trim();
      this.turnPrefix = '';
      if (text !== '') this.goingTexts.push(text);
      this.keepSounds();
      if (text === '') return true;
      this.log('words a message couldn\'t take before the end: sending them now' + (tries > 0 ? ' (try ' + (tries + 1) + ')' : ''));
      this.outgoing++;
      const h = this.handOff(true);
      const gone = await this.deliver(text, 'end of the call', h, this.clock(), this.waiting(0));
      if (gone) return true;
      // Not sent: deliver put them back in your turn, for the next try.
      if (tries + 1 >= HandsFreeSession.LEFTOVER_TRIES || this.clock() + HandsFreeSession.leftoverRetryMs > until) {
        const left = this.turnPrefix.trim();
        this.turnPrefix = '';
        this.endWordsLeft = (this.endWordsLeft + ' ' + left).trim();
        this.keepSounds();
        this.log('words left at the call\'s end couldn\'t be sent: they\'re kept as a note');
        return false;
      }
      await sleep(HandsFreeSession.leftoverRetryMs);
    }
  }

  /** Replies not heard to their end, not yet told in a message. */
  unheard() {
    return this._unheard.length;
  }

  /** Is your turn going on: speaking, being written down, unsent text, or going out? */
  floorIsYours() {
    return this.takenByYou || this.segmenter.speaking() || this.transcribing > 0 || this.hasTurn() || this.outgoing > 0;
  }

  floor() {
    if (this._state === State.READING) return Floor.REPLY;
    return this.floorIsYours() ? Floor.YOU : Floor.OPEN;
  }

  phase() {
    if (this._state === State.READING) return Phase.READING;
    if (this.outgoing > 0 || this.sendPressed) return Phase.SENDING;
    if (this.floorIsYours()) return Phase.LISTENING;
    return this.waitsForReply() ? Phase.WORKING : Phase.LISTENING;
  }

  /** Each thing that happens, for the hands-free log (what went wrong in a turn). */
  onEvent(listener) {
    this.events = listener;
  }

  log(event) {
    try {
      this.events(event);
    } catch (ignored) {
      /* The log is a help. */
    }
  }

  /** The request sent last in this call; "" before the first. */
  lastRequest() {
    return this.requests.length === 0 ? '' : this.requests[this.requests.length - 1];
  }

  /** Is this one of the requests sent in this call? */
  ours(request) {
    return this.requests.includes(request);
  }

  /**
   * One 20 ms frame from the microphone. While a reply plays it's checked for you talking over
   * it (barge-in); for TAIL_MS after a reply ended frames are dropped, so its last word doesn't
   * start your turn.
   */
  frame(frame) {
    if (this.cutPending) {
      if (Segmenter.level(frame, frame.length) <= Math.max(600, this.segmenter.background() * this.gate)) this.cutQuietFrames++;
      else this.cutQuietFrames = 0;
      // At a gap between your words (not in one, which would be half written down from the audio
      // and half live), or after CUT_WAIT_MS all the same: from this frame on it's live text.
      const gap = this.cutQuietFrames >= HandsFreeSession.CUT_GAP_FRAMES;
      if (gap || this.clock() - this.cutPendingSince >= HandsFreeSession.CUT_WAIT_MS) {
        if (!gap) this.log('catch-up: no gap in your words for ' + HandsFreeSession.CUT_WAIT_MS / 1000 + ' s: cut in mid-word, a word there may come out twice or garbled');
        this.cutQuietFrames = 0;
        this.cutTurn();
      }
    }
    const cue = this.inCue();
    this.meterLevel = Math.max(Segmenter.level(frame, frame.length), this.meterLevel * HandsFreeSession.METER_FALL);
    const l = this.live;
    if (l != null && l.working() && this._state !== State.ENDED && this._state !== State.READING) {
      // Live transcription hears everything you say (not only what the segmenter keeps); a
      // reply's tail is silence to it (its echo isn't you). Over a reply: bargeFrame.
      const quiet = this.clock() < this.mutedUntil;
      l.audio(quiet ? SILENCE : frame);
      if (this.segmenter.speaking()) l.speech();
    }
    if (this._state === State.READING) {
      this.bargeFrame(frame, cue);
      return;
    }
    if (this._state !== State.LISTENING) return;
    const now = this.clock();
    if (now < this.mutedUntil) {
      if (!this.tailHeard && Segmenter.level(frame, frame.length) > Math.max(600, this.segmenter.background() * this.gate)) {
        this.tailHeard = true;
        this.reason('A sound right after the reply was ignored (mic paused)');
      }
      return;
    }
    // A sound of ours just played: it can't start a stretch of speech (one going on goes on).
    if (cue && !this.segmenter.candidate()) return;
    this.segmenter.frame(frame);
    // The stretch going on goes to its file every second: the app being killed loses no more.
    if (++this.sinceSaved >= 1000 / Segmenter.FRAME_MS) {
      this.sinceSaved = 0;
      if (this.segmenter.speaking()) this.sounds.going(this.segmenter.unsaved(this.dropStretch));
    }
    // Only loud frames count: the warning rather comes late than when you're simply pausing.
    if (this.segmenter.speaking() && this.segmenter.silentMs() === 0 && this.streaming()) this.noWords(Segmenter.FRAME_MS);
    // A waiting reply plays once your turn is over: checked a few times a second.
    if (++this.sinceCheck >= 10) {
      this.sinceCheck = 0;
      this.noteTurn();
      if (this.held() > 0) this.readNext();
    }
  }

  /**
   * Your speech went on ms more without live transcription bringing words: past NO_WORDS_MS it's
   * on screen (and once in the log and the reasons, with the levels, as it may be noise counted as
   * speech) until words come.
   */
  noWords(ms) {
    const was = this.speechSinceWords,
      now = was + ms;
    this.speechSinceWords = now;
    const limit = HandsFreeSession.NO_WORDS_MS;
    if (was < limit && now >= limit) {
      const l = this.live;
      this.log(
        format(
          'live transcription: no words for %d s of speech (background %.0f; it %s)',
          Math.trunc(now / 1000),
          this.segmenter.background(),
          l == null ? 'isn\'t there' : l.working() ? 'says it\'s working' : 'failed',
        ),
      );
      this.reason('No words came for %1$d s of sound: live transcription may not be working, or it\'s noise', Math.trunc(now / 1000));
    } else if (now >= limit && Math.trunc(now / 1000) !== Math.trunc(was / 1000)) this.changed(); // The seconds on screen.
  }

  /** Live transcription brought words: it works (a warning that it brought none goes, and is logged). */
  words(text) {
    this.wordsSeen = text;
    const was = this.speechSinceWords;
    this.speechSinceWords = 0;
    if (was >= HandsFreeSession.NO_WORDS_MS) {
      this.log(format('live transcription: words again, after %d s of speech without', Math.trunc(was / 1000)));
      this.changed();
    }
  }

  /**
   * Barge-in: the microphone's frames while a reply plays go to the segmenter (the reply's echo
   * cancelled by the system). A sound it hears goes to live transcription (from its start, with
   * the little before it; silence otherwise), or is written down to check (probe); once
   * BARGE_WORDS words of yours are heard in it the reply stops (bargeIn). A clatter or a pan
   * stops nothing.
   */
  bargeFrame(frame, cue) {
    if (this._state !== State.READING) return; // Also before its audio starts: you may talk first.
    const token = this.reading;
    const l = this.live;
    const feed = this.overLive && l != null && l.working();
    if (cue && !this.segmenter.candidate()) {
      // A sound of ours, not you.
      if (feed) l.audio(SILENCE);
      return;
    }
    this.segmenter.frame(frame);
    if (this._state !== State.READING || token !== this.reading) return;
    if (feed) {
      if (this.segmenter.candidate()) {
        if (!this.overFed) {
          // A sound starts: from its start, with the little before it.
          this.overFed = true;
          this.overHeard = true;
          // Words of an earlier sound over it (too few of yours) are forgotten: each sound is
          // judged on its own, and only the one that stops the reply becomes your turn.
          if (l.text() !== '') {
            this.forget(l);
            this.overLogged = this.overOld = '';
          }
          const st = this.segmenter.stretchAudio();
          for (let i = 0; i + 640 <= st.length; i += 640) l.audio(st.subarray(i, i + 640));
        } else l.audio(frame);
        l.speech();
      } else {
        this.overFed = false;
        l.audio(SILENCE);
      }
    } else if (
      this.segmenter.speaking() &&
      !this.overProbing &&
      this.segmenter.stretchBytes() - this.overProbed >= (HandsFreeSession.PROBE_MS * HandsFree.BYTES_PER_SECOND) / 1000
    ) {
      this.overProbed = this.segmenter.stretchBytes();
      this.probe(token, this.segmenter.stretchTail(HandsFreeSession.probeTailBytes()), false);
    }
  }

  /** A sound over the reply ended before its words decided: kept, it's yours if they do. */
  overStretch(pcm) {
    const token = this.reading;
    this.overParts.push(pcm);
    this.overGoing = 0;
    this.overProbed = 0;
    this.log(
      format(
        'a sound over the reply ended (%.1f s): it\'s yours if %d words of yours are heard in it',
        pcm.length / HandsFree.BYTES_PER_SECOND,
        HandsFreeSession.BARGE_WORDS,
      ),
    );
    const l = this.live;
    if (!(this.overLive && l != null && l.working())) this.probe(token, pcm, true);
  }

  /**
   * Without live transcription: a sound over the reply is written down (every PROBE_MS while it
   * goes on, once it ends) to see if it has BARGE_WORDS words of yours. A failure is said on
   * screen (the reply then plays on).
   */
  probe(token, pcm, ended) {
    if (pcm.length === 0 || !this.speechOpen) return;
    if (this.overProbes >= HandsFreeSession.MAX_PROBES) {
      if (this.overProbes++ === HandsFreeSession.MAX_PROBES)
        this.log('sounds over the reply: ' + HandsFreeSession.MAX_PROBES + ' checks in this reply, no more (it plays on)');
      return;
    }
    this.overProbes++;
    // The last PROBE_TAIL_MS of it: a long sound isn't written down again and again from its start.
    const tailBytes = HandsFreeSession.probeTailBytes();
    this.overProbing = true;
    const at = this.heardChars();
    if (ended) this.overChecking.add(pcm);
    const audio = Buffer.from(pcm.length <= tailBytes ? pcm : pcm.subarray(pcm.length - tailBytes));
    (async () => {
      try {
        const t = String(await this.transcriber(HandsFree.wav(audio), null)).trim();
        if (token < this.overFrom || this._state !== State.READING) return;
        const own = this.ownOver(t, token === this.reading ? at : this.heardChars());
        this.log(
          format('a sound over the reply written down: "%s" (%d word(s) of yours, %d needed)', tail(t), own, HandsFreeSession.BARGE_WORDS),
        );
        if (own >= HandsFreeSession.BARGE_WORDS) this.bargeIn(this.reading, t, own);
        else if (ended) this.overNoWords();
      } catch (ex) {
        this.log('a sound over the reply couldn\'t be written down (' + message(ex) + '): the reply plays on');
        if (token < this.overFrom || this._state !== State.READING || this.overFailTold) return;
        this.overFailTold = true;
        this.reason('Couldn\'t check if you talked over the reply (%1$s): it plays on', message(ex));
      } finally {
        this.overProbing = false;
        this.overChecking.delete(pcm);
      }
    })();
  }

  static probeTailBytes() {
    return Math.floor((HandsFreeSession.PROBE_TAIL_MS * HandsFree.BYTES_PER_SECOND) / 1000);
  }

  /** Once a reading: a sound over it had too few words, so it plays on (said, so it's not a mystery). */
  overNoWords() {
    if (this.overTold) return;
    this.overTold = true;
    this.reason('A sound over the reply had no words of yours: it plays on');
  }

  /** How many words of yours are in what was heard over the reply being read, which is at this character. */
  ownOver(heard, at) {
    const w = HandsFreeSession.wordsOf(heard);
    const old = HandsFreeSession.wordsOf(this.overOld);
    const news = old.length > 0 && old.every((x, i) => x === w[i]) ? w.slice(old.length).join(' ') : heard;
    const before = this.overBefore === '' ? '' : this.overBefore + ' ';
    return HandsFreeSession.ownWords(news, before + this._reply, before.length + at);
  }

  /**
   * How many words of yours are in what was heard over a reply: not fillers (um, hmm), and not
   * words of the reply around where it's playing (heardChars), as they may be its echo.
   */
  static ownWords(heard, reply, heardChars) {
    const at = Math.max(0, Math.min(heardChars, reply.length));
    const near = reply.substring(Math.max(0, at - 250), Math.min(reply.length, at + 80));
    const echo = new Set(HandsFreeSession.wordsOf(near));
    const w = HandsFreeSession.wordsOf(heard);
    if (NOISE_TEXTS.has(w.join(' '))) return 0;
    // Its echo: two words in a row as in the reply, or a longer word of it. Short words alone
    // (it, on, no, a) are too common to tell: they're yours ("Hold on", "Stop it").
    const r = HandsFreeSession.wordsOf(near);
    const pairs = new Set();
    for (let i = 0; i + 1 < r.length; i++) pairs.add(r[i] + ' ' + r[i + 1]);
    let n = 0;
    for (let i = 0; i < w.length; i++) {
      const inPair = (i + 1 < w.length && pairs.has(w[i] + ' ' + w[i + 1])) || (i > 0 && pairs.has(w[i - 1] + ' ' + w[i]));
      if (!FILLERS.has(w[i]) && !inPair && !(w[i].length > 3 && echo.has(w[i]))) n++;
    }
    return n;
  }

  /** The words of a text, lowercase, without punctuation. */
  static wordsOf(text) {
    const t = String(text)
      .toLowerCase()
      .replace(/[^\p{L}\p{N}']+/gu, ' ')
      .replace(/(^| )'+|'+( |$)/g, ' ')
      .trim();
    return t === '' ? [] : t.split(/ +/);
  }

  /** You took the floor (talking over a reply, or still talking as it ended). */
  takeFloor(why) {
    const taking = !this.takenByYou;
    this.takenByYou = true;
    this.stretchAt = this.clock();
    this.startTurn(why);
    if (taking) {
      this.log('floor: you (' + why + ')');
      this.cue(Cue.HEARD);
      this.turnSpeechAt = this.clock();
      this.firstWordsLogged = false;
    }
    this.changed();
  }

  /**
   * You talk over the reply (BARGE_WORDS words of yours heard): it stops at once, and its rest
   * waits, first in line (from the sentence it stopped in): played if your turn comes to nothing,
   * dropped once your message goes (which then says how far you heard). What you said over it is
   * your turn.
   */
  bargeIn(token, heard, own) {
    const at = this.heardChars();
    if (token !== this.reading || this._state !== State.READING || this.current == null) return;
    const text = this.current.text;
    const speech = this.segmenter.voicedMs();
    const since = this.clock();
    const h = this.current;
    const rest = HandsFreeSession.resumeFrom(text, at);
    // What you said over it, from the start of that stretch.
    const said = this.segmenter.stretchAudio();
    const fed = this.overLive;
    this.bargeUnchecked = true; // Before the reply ends: a sound ending as noise right after checks your turn.
    if (!this.endReading(token, false, true)) {
      this.bargeUnchecked = false;
      return;
    }
    this.speaker.stop();
    const parts = this.overParts;
    const same = this.overGoing; // The last ones are pieces of the sound still going on.
    this.overParts = [];
    this.overGoing = 0;
    const l = this.live;
    // Live transcription didn't get the sounds over the reply: it gets them now, so your turn's
    // words have them.
    if (!fed && l != null && l.working())
      for (const p of [...parts, said]) for (let i = 0; i + 640 <= p.length; i += 640) l.audio(p.subarray(i, i + 640));
    this.log(format('barge-in: %d word(s) of yours heard over the reply ("%s")', own, tail(heard)));
    this.takeFloor('you talked over the reply');
    // The rest isn't played again: your next message (or the call's end) says how far you heard, so
    // what still matters is said again.
    this.heardOf(h, rest === '' ? null : HandsFreeSession.heardUpTo(text, at));
    parts.forEach((p, i) => this.addPart(p, i > parts.length - same, false));
    // What ended already is checked now; a sound going on is, once it ends.
    const going = this.segmenter.candidate();
    if (parts.length > 0 || !going) this.check('pause');
    this.bargeUnchecked = going;
    this.log(
      format(
        'barge-in: stopped (sound %d ms by level, stopped in %d ms, at character %d of %d)',
        speech,
        this.clock() - since,
        at,
        text.length,
      ),
    );
    this.reason('Reply stopped: you talked over it. Your next message says how far you heard');
  }

  /**
   * Where a reply you talked over at heardChars plays on from: the start of the sentence it
   * stopped in ("" when it was heard to its end).
   */
  static resumeFrom(reply, heardChars) {
    const at = Math.max(0, Math.min(heardChars, reply.length));
    if (at >= reply.length) return '';
    let start = 0;
    for (let i = at - 1; i > 0; i--)
      if ((/\s/.test(reply[i]) && '.!?…\n'.includes(reply[i - 1])) || reply[i] === '\n') {
        start = i;
        break;
      }
    return reply.substring(start).trim();
  }

  heardChars() {
    return typeof this.speaker.heardChars === 'function' ? this.speaker.heardChars() : 0;
  }

  speakerPlaying() {
    return typeof this.speaker.playing === 'function' ? this.speaker.playing() : false;
  }

  speakerDrop(prepared) {
    if (typeof this.speaker.drop === 'function') this.speaker.drop(prepared);
  }

  /** All words you heard of a reply you interrupted, from its beginning; "" for hardly any. */
  static heardUpTo(reply, heardChars) {
    let part = reply.substring(0, Math.max(0, Math.min(heardChars, reply.length))).trim();
    // A word cut in the middle wasn't heard.
    if (heardChars < reply.length && heardChars > 0 && isLetterOrDigit(reply.charAt(heardChars)) && isLetterOrDigit(reply.charAt(heardChars - 1)))
      part = part.replace(/\S+$/, '').trim();
    return part.split(/\s+/).length < 2 ? '' : part;
  }

  /** What you heard of a reply: all of it (null), or up to there ("" nothing): your next message, or the call's end, says so. */
  heardOf(h, upTo) {
    if (!h.n) return;
    if (upTo == null) this.onHeard(h.n);
    else this._unheard.push(new Missed(h.n, upTo));
  }

  /**
   * The voice model failed to deliver a reply's audio (why: its HTTP status and what it said, or
   * how long it didn't answer): on screen, on the call bar a while, and in the log. With the
   * system voice the reply is read in it; without, playing it fails and it's tried once more.
   */
  voiceFailed(why, android) {
    this._voiceError = why;
    this.voiceErrorAt = this.clock();
    if (android) this.reason('Voice failed (%1$s): the Mac\'s voice reads the reply', why);
    else this.reason('Voice failed (%1$s): no other voice works on this Mac', why);
  }

  /** Why the voice model failed, while it's shown; "" otherwise. */
  voiceError() {
    return this.clock() - this.voiceErrorAt < HandsFreeSession.VOICE_ERROR_MS ? this._voiceError : '';
  }

  /**
   * liveKeyMissing(provider): live transcription is on, but its provider (AssemblyAI,
   * ElevenLabs) has no key: your words are written down from their audio at each pause, and a
   * send word doesn't send at once. Said at the call's start: in the reasons, on the screen for
   * the whole call, on the call bar a while. liveKeyMissing(): that provider, "" when it isn't.
   */
  liveKeyMissing(provider) {
    if (provider === undefined) return this.liveOff;
    this.liveOff = provider;
    this.liveOffAt = this.clock();
    this.reason('Live transcription is off: no %1$s key (Settings → Hands-free)', provider);
    return undefined;
  }

  /** Is the call bar still to say so? */
  liveOffRecent() {
    return this.liveOff !== '' && this.clock() - this.liveOffAt < HandsFreeSession.LIVE_OFF_MS;
  }

  /** Once a second: a held reply may start, a hung voice is let go. */
  tick() {
    if (this._state === State.ENDED) return;
    const now = this.clock();
    this.liveCheck(now);
    if (this.activeAt == null || this.isWorking() || this.segmenter.speaking()) this.activeAt = now;
    this.sounds.tick();
    this.stuckCheck(now);
    const token = this.reading;
    let late = this._state === State.READING && now > this.readingDeadline;
    // Longer than it said, but audio still coming out: let it finish.
    if (late && this.playing && now - this.readingSince < HandsFreeSession.READING_CAP_MS && this.speakerPlaying()) {
      this.readingDeadline = now + HandsFreeSession.OVERRUN_MS;
      late = false;
    }
    if (late) {
      const started = this.playing;
      this.log(started ? 'the reply played too long: listening again' : 'the reply\'s audio didn\'t start: listening again');
      this.speaker.stop();
      this.finishReading(token, false, started ? tr('it played far too long') : tr('its audio didn\'t start'));
      return;
    }
    // Kept for a catch-up; live transcription is asked to connect.
    if (this.catchUp && !this.cut && !this.offline) {
      const l = this.live;
      if (l != null && l.working()) l.speech();
    }
    // Its writing down failed and you're quiet (no pause comes to try again): tried again.
    if (this.catchUp && this.cut && !this.offline && this.transcribing === 0 && now - this.catchUpTriedAt >= HandsFreeSession.CATCH_UP_RETRY_MS)
      this.check('catch-up');
    // Words live transcription heard while nobody had the floor (noise, a TV, someone else) don't
    // start your next turn.
    const l = this.live;
    if (
      l != null &&
      l.working() &&
      this._state === State.LISTENING &&
      this.floor() === Floor.OPEN &&
      !this.segmenter.candidate() &&
      this.segmenter.quietMs() >= HandsFreeSession.STRAY_MS &&
      l.text() !== ''
    ) {
      this.log('live text heard words while nobody had the floor: dropped ("' + tail(l.text()) + '")');
      this.forget(l);
    }
    if (
      this._state === State.LISTENING &&
      this.floor() === Floor.OPEN &&
      !this.segmenter.candidate() &&
      this.segmenter.quietMs() >= HandsFreeSession.STRAY_MS &&
      this._pending !== ''
    ) {
      this.log('words heard while nobody had the floor: let go ("' + tail(this._pending) + '")');
      this._pending = '';
      this.changed();
    }
    this.readNext();
  }

  /**
   * Each tick: a check running far longer than all its limits allow is said, on screen with a
   * sound and in the log with where it waits (Send once sat in "writing down" for 3 minutes with
   * nothing in the log). Your words stay kept; hanging up writes them down and sends them on a path
   * of its own. The Mac has no thread stack to show: the step it awaits (checkAt, checkStep) stands
   * for it.
   */
  stuckCheck(now) {
    const since = this.checkSince;
    if (since <= 0 || this.stuckSaid === since) return;
    const bytes = bytesOf(this.turnAudio);
    const limit =
      3 * (HandsFreeSession.writeTimeoutMs + Math.floor((bytes * HandsFreeSession.WRITE_MS_PER_SECOND) / HandsFree.BYTES_PER_SECOND)) +
      HandsFreeSession.STUCK_EXTRA_MS;
    if (now - since < limit) return;
    this.stuckSaid = since;
    const at = this.checkAt + (this._checkStep ? ' (step: ' + this._checkStep + ')' : '');
    this.log(format('the check (%s) is stuck: %d s, its limits allow %d s; it waits at %s', this.checkWhy, Math.trunc((now - since) / 1000), Math.trunc(limit / 1000), at));
    this.reason('Writing down is stuck (%1$d s, longer than its limits allow): your words are kept; hanging up writes them down and sends them', Math.trunc((now - since) / 1000));
    this.cue(Cue.FAILED);
    this.changed();
  }

  /** Runs r on the work queue; rejected instead once the call ended. */
  execute(r, rejected) {
    if (!this.work.execute(r) && rejected) rejected(); // Ended.
  }

  /** Is live transcription on and working, for this turn? */
  streaming() {
    const l = this.live;
    return l != null && l.working() && !this.batchTurn && !this.catchUp;
  }

  /** Live transcription forgets the words it has. */
  forget(l) {
    l.discard();
    this.textGone();
  }

  /** The live text was taken or forgotten: the same word heard again is a new one (oldWords). */
  textGone() {
    this.overText = '';
    this.overTextAt = this.clock();
  }

  /**
   * The live text changed (from the transcription): shown as your words, and a send or end
   * phrase at its end acts at once (checked on the work queue: the model's final text decides).
   */
  liveText(text) {
    if (text !== this.overText) {
      this.overText = text;
      this.overTextAt = this.clock();
    }
    if (text !== '' && text !== this.wordsSeen) this.words(text);
    if (text !== '') this.lateWords();
    if (this._state === State.READING && this.overLive && text !== '') {
      // Heard over the reply: BARGE_WORDS words of yours stop it; else it plays on.
      const token = this.reading;
      const own = this.ownOver(text, this.heardChars());
      if (own >= HandsFreeSession.BARGE_WORDS) this.bargeIn(token, text, own);
      else if (text !== this.overLogged) {
        this.overLogged = text;
        this.log(format('heard over the reply: "%s" (%d word(s) of yours, %d needed): it plays on', tail(text), own, HandsFreeSession.BARGE_WORDS));
      }
    }
    const ending =
      text === '' ? null : HandsFree.endsWith(text, this.endWords) != null ? 'end' : HandsFree.endsWith(text, this.sendHeard) != null ? 'send' : null;
    if (this._state !== State.LISTENING || !this.streaming() || text === '' || !this.floorIsYours()) {
      if (ending != null)
        this.phraseSkipped(
          ending,
          text,
          this._state === State.READING
            ? 'a reply is playing'
            : this._state !== State.LISTENING
              ? 'the call ended'
              : !this.streaming()
                ? this.catchUp
                  ? 'live transcription missed part of this turn: judged once that\'s written down'
                  : this.batchTurn
                    ? 'this turn is written down from its audio'
                    : 'live transcription isn\'t working'
                : 'nobody had the floor (no speech heard)',
        );
      return;
    }
    const now = this.live;
    if (now != null && text !== now.text()) {
      // Overtaken (its turn was just taken).
      if (ending != null) this.phraseSkipped(ending, text, 'the live text moved on (its turn was just taken)');
      return;
    }
    const prefix = this.turnPrefix;
    this._pending = (prefix + ' ' + text).trim();
    // Words you said after your message went ("Over. And also…" in one breath): a new turn. Only
    // with sound heard since (late words of the message just taken aren't you talking again).
    if (this.clock() - this.segmenter.silentMs() > this.handedAt) this.startTurn('you went on talking');
    if (!this.firstWordsLogged && this.turnSpeechAt > 0) {
      this.firstWordsLogged = true;
      this.log(format('live text: first words %d ms after you started speaking', this.clock() - this.turnSpeechAt));
    }
    this.changed();
    const phrase = ending;
    if (phrase == null) return;
    if (phrase === 'send' && this.heldPhrase === HandsFree.normalize(this._pending)) {
      this.phraseSkipped(phrase, text, 'Jev said you weren\'t done with these words');
      return;
    }
    if (this.keyword) {
      // Checked again once the running check ends without sending ("Over. Over." while Jev was
      // still asked about the first).
      this.phraseAgain = true;
      this.phraseSkipped(phrase, text, 'a phrase is being checked already; checked again after it');
      return;
    }
    this.keyword = true;
    this.keywordAt = this.clock();
    this.phraseWord = HandsFreeSession.matched(text, phrase === 'end' ? this.endWords : this.sendHeard);
    this.log('live text ends with the ' + phrase + ' phrase: "' + tail(text) + '"');
    this.check(phrase === 'end' ? 'end phrase' : 'send phrase');
  }

  /** Once, LIVE_CHECK_MS into the call: is live transcription running, so a log says why "over" didn't act. */
  liveCheck(now) {
    if (this.liveChecked) return;
    if (this.firstTick === 0) this.firstTick = now;
    if (now - this.firstTick < HandsFreeSession.LIVE_CHECK_MS) return;
    this.liveChecked = true;
    const l = this.live;
    this.log(
      'live transcription ' +
        HandsFreeSession.LIVE_CHECK_MS / 1000 +
        ' s into the call: ' +
        (l == null ? 'not used (off, or no key)' : !l.working() ? 'failed (' + l.failure() + '): send words act at your pauses only' : 'working'),
    );
  }

  /**
   * Logs why a send or end phrase at the end of the live text didn't act: every one says why. Not
   * acting because your voice didn't count is on screen too: otherwise "over" seems ignored.
   */
  phraseSkipped(phrase, text, why) {
    const line = 'live text ends with the ' + phrase + ' phrase, not acted on: ' + why + ' ("' + tail(text) + '")';
    if (line === this.lastSkip) return;
    this.lastSkip = line;
    this.log(line);
    if (why.startsWith('nobody had the floor'))
      this.reason(
        'Heard %1$s, but your voice didn\'t count as speech (too quiet against the background?): not sent',
        quote(HandsFreeSession.matched(text, phrase === 'end' ? this.endWords : this.sendHeard)),
      );
  }

  /**
   * What was said before hands-free started (the dictation it was switched to from): written down
   * as the start of your first turn, which it holds the floor for.
   */
  seed(pcm) {
    if (pcm.length === 0) return;
    this.log(format('started from a dictation (%.1f s)', pcm.length / HandsFree.BYTES_PER_SECOND));
    this.takenByYou = true;
    // A long one in pieces, as a long stretch of the call is cut.
    const most = Segmenter.CUT_LATEST_S * HandsFree.BYTES_PER_SECOND;
    for (let from = 0; from < pcm.length; ) {
      let to = pcm.length;
      if (to - from > most) to = from + Segmenter.quietest(pcm.subarray(from, from + most), most - 2 * HandsFree.BYTES_PER_SECOND);
      this.addPart(Buffer.from(pcm.subarray(from, to)), from > 0, false);
      from = to;
    }
    this.check('seed'); // Shown; you go on talking, so not judged yet.
  }

  /**
   * Send now (the call bar's, the panel's or the global hotkey). It shows at once (Sending…),
   * since your message may wait for what you said last to be written down; a second press
   * meanwhile, or right after it went, does nothing (it would send the next words you start on
   * their own). Every press is logged, also the ones that do nothing.
   */
  sendNow() {
    if (this._state === State.ENDED) return;
    if (this.sendPressed) {
      this.log('send pressed again: already sending');
      this.reason('Send ignored: already sending');
      return;
    }
    const since = this.clock() - this.sentAt;
    if (since < HandsFreeSession.REPRESS_MS) {
      this.log('send pressed right after your message went: taken as the same press');
      this.reason('Send ignored: just sent (%1$.1f s ago)', since / 1000.0);
      return;
    }
    // Sounds that didn't count as speech just before: Send means they were meant, so they're
    // written down and sent.
    const noise =
      this._state === State.LISTENING && !this.hasTurn() && this.transcribing === 0 && !this.segmenter.candidate() ? this.segmenter.takeNoise() : null;
    if (noise != null) {
      this.sendPressed = true;
      this.pressedAt = this.clock();
      this.takenByYou = true;
      this.log(format('send pressed: writing down the last %.1f s of sounds that didn\'t count as speech', noise.length / HandsFree.BYTES_PER_SECOND));
      this.reason('Send: writing down what didn\'t count as speech, then it goes');
      this.addPart(noise, false, false);
      this.check('button');
      return;
    }
    if (!this.hasTurn() && this.transcribing === 0 && !this.talking()) {
      if (this._state === State.READING) {
        this.log('send pressed while a reply is read: nothing of yours to send (talk over the reply to interrupt it)');
        this.reason('Send ignored: a reply is playing and you have nothing unsent');
      } else {
        this.log('send pressed: nothing said yet');
        this.reason('Send ignored: nothing heard yet');
      }
      return;
    }
    this.sendPressed = true;
    this.pressedAt = this.clock();
    this.changed();
    if (this.talking()) {
      this.log('send pressed: ending what you\'re saying');
      this.reason('Send: ending what you\'re saying, then it goes');
      this.sendAfterFlush = true;
      this.segmenter.flush(true); // Written down even if it didn't count as speech yet.
    } else {
      // Your unsent words go also while a reply plays: sending doesn't stop it. Written down
      // first (after a check that's running), never judged: Send always sends.
      this.log('send pressed: writing down your turn, then it goes' + (this._state === State.READING ? ' (a reply plays on)' : ''));
      this.reason('Send: writing down your turn, then it goes');
      this.check('button');
    }
  }

  /**
   * You started talking (a stretch counted as speech, or live words came after your message went):
   * a new turn. Replies waiting wait while it has no words yet; they're dropped once it has (readNext) or your message
   * goes (handOff), and play if your turn comes to nothing (noise, no words). Once per turn; a
   * reply playing pauses by itself (barge-in).
   */
  startTurn(why) {
    if (this.live != null && typeof this.live.reconnecting === 'function' && this.live.reconnecting()) this.startCatchUp('is connecting again');
    if (this.newTurn || this._state === State.ENDED) return;
    this.newTurn = true;
    const waiting = this._held.length;
    this.log('new turn (' + why + ')' + (waiting === 0 ? '' : ': ' + waiting + ' reply(ies) wait; dropped once you say words'));
  }

  /**
   * Ends the call. What you said but didn't send yet is sent before the end; sendWords false (a
   * discarded call): it isn't sent.
   */
  end(sendWords = true) {
    if (this._state === State.ENDED) return;
    // What you're saying right now is part of your last words. A sound that didn't count as speech
    // (a tap, a cough, a very short word) is written down too, unless live transcription works and
    // heard nothing in it: the model may invent words for it. Words it heard in it go.
    const sound = this._state === State.LISTENING && sendWords && this.segmenter.candidate();
    let faint = null; // Written down only if live transcription fails at the end.
    if (sound) {
      const live = this.streaming();
      if (live && !this.segmenter.speaking() && !this.dropStretch) faint = this.segmenter.stretchAudio();
      this.segmenter.flush(!live);
    }
    const at = this._state === State.READING ? this.heardChars() : 0;
    if (this._state === State.ENDED) return; // Ended once only (End and an end phrase at once).
    // Which replies never reached you goes with your last words, or with the call's end.
    if (this._state === State.READING && this.current != null) this.heardOf(this.current, at >= this.current.text.length ? null : HandsFreeSession.heardUpTo(this.current.text, at));
    for (const h of this._held) {
      this.heardOf(h, '');
      h.dropped = true; // A voice still being fetched is let go when it comes.
    }
    const dropped = this._held.slice();
    const waiting = this._held.length;
    this._held = [];
    this._state = State.ENDED;
    for (const h of dropped) this.speakerDrop(h.prepared); // Not played: not fetched on.
    if (waiting > 0) this.log('ended with ' + waiting + ' reply(ies) still waiting');
    if (sendWords) this.sendUnsent(sound || this.restDue, faint);
    else {
      // Let go: nothing goes after a silent end.
      this.endTook = this.discarded = true;
      this.taken = null;
      this.turnAudio = [];
      this.written.clear();
      this.turnPrefix = '';
      this.turnVersion++;
      this.keepSounds();
    }
    this.log('ended');
    this.speaker.stop();
    this._status = 'ended';
    this.work.shutdown();
    const l = this.live;
    if (l != null) {
      // After your last words are taken from it.
      if (!this.outbox.execute(() => l.close())) l.close();
    }
    this.outbox.shutdown(); // Messages on their way still go.
    this.voicesOpen = false;
    this.speechOpen = false;
    this.changed();
  }

  /**
   * Text to read aloud: its audio is fetched right away, while the floor stays open; once ready it's
   * read on an open floor, else held. request: the message it answers; n: its number, by which what
   * you heard of it is told (0: the app's own words).
   */
  reply(request, text, n = 0) {
    const h = new Held(request, text, this.clock(), n);
    if (this._state === State.ENDED) {
      this.log('reply to ' + request + ' after the call\'s end (' + text.length + ' characters): not played');
      this.heardOf(h, '');
      return;
    }
    const sent = this.working.get(request);
    const number = this.requestNumber.get(request);
    h.answers = number == null ? 0 : number;
    // Not kept for later: a reply for an older message, or one arriving while you're saying
    // something (words of yours this turn: dropsReplies) is dropped at once.
    const dropped = this.outdated(h) ? 'it answers an older message than your latest' : this.dropsReplies(this.yourTurn(this.clock())) ? 'it came during your turn' : null;
    if (dropped != null) {
      this.heardOf(h, '');
      this.log('reply to ' + request + ' dropped unplayed (' + text.length + ' characters): ' + dropped + '; your next message says it didn\'t play');
      this.reason('A reply wasn\'t played: you\'ve said more since. Your next message says so');
      this.changed();
      return;
    }
    this._held.push(h);
    this.log('reply to ' + request + ' (' + text.length + ' characters' + (sent == null ? '' : ', ' + (this.clock() - sent) + ' ms after your message went') + ')');
    this.prepare(h);
    this.readNext(); // Says why it waits, if it does.
    this.changed();
  }

  /** The answer to this message is complete, or none will come: nothing more is waited for. */
  answered(request) {
    if (this.working.delete(request)) this.changed();
    else if (this.requests.includes(request)) this.answeredEarly.add(request); // Before it counted as sent.
  }

  /**
   * Is this reply for a turn before your newest: it answers an older message than the latest
   * handed over (also one still on its way; a reply without a request of ours counts as older
   * once a message went)? Such a reply is never played. One answering the message on its way
   * waits until it's delivered, then plays.
   */
  outdated(h) {
    return h.answers < this.handedOff;
  }

  /** Fetches a reply's audio (in the background, each at once); once ready it plays when it may. */
  prepare(h) {
    if (!this.voicesOpen) return; // The call ended.
    (async () => {
      const start = this.clock();
      try {
        h.prepared = await this.speaker.prepare(h.request, h.text);
        if (h.dropped) {
          this.speakerDrop(h.prepared); // Dropped while its voice was fetched.
          return;
        }
        if (!this.voicesOpen) return; // The call ended meanwhile (Java interrupts the fetch).
        this.log('voice ready for ' + h.request + ' in ' + (this.clock() - start) + ' ms');
      } catch (ex) {
        this.log('voice not ready for ' + h.request + ': ' + message(ex));
      }
      h.readyAt = this.clock();
      h.ready = true;
      this.readNext();
    })().catch((ex) => this.log('internal error: ' + message(ex)));
  }

  /**
   * Does what holds a reply mean you're saying something, so it's dropped rather than kept: words
   * of yours this turn (live text, or written down at a pause). Speech without words yet (maybe
   * noise: a reply then plays if the turn comes to nothing) and your
   * message being sent (the reply may answer it) keep it waiting.
   */
  dropsReplies(waits) {
    if (waits == null || waits === 'voice' || waits === 'sending') return false;
    // Only a turn of yours (late live words of a message that went, with nobody on the floor, are
    // let go by tick instead), and only words that can become a message: not a send or end word
    // on its own ("over" just after your message went), nor what speech models write for noise.
    if (!this.takenByYou && !this.hasTurn()) return false;
    // With live text, a sound in its first seconds (fewer than 2 words yet) only holds a reply.
    if (this.streaming() && waits === 'speaking') return false;
    return this.saysSomething(this.turnPrefix + ' ' + this._pending);
  }

  /** Words that are more than a send or end word, or a speech model's text for noise. */
  saysSomething(text) {
    let t = text.trim();
    for (let i = 0; i < 4 && t !== ''; i++) { // "Over. Over." too.
      let cut = HandsFree.endsWith(t, this.sendWords);
      if (cut == null) cut = HandsFree.endsWith(t, this.endWords);
      if (cut == null) break;
      t = cut.trim();
    }
    const n = HandsFree.normalize(t);
    if (n === '' || NOISE_TEXTS.has(n)) return false;
    return n.split(' ').some((w) => !FILLERS.has(w));
  }

  /**
   * The next waiting reply plays once its audio is ready and nobody has the turn (silence): never
   * during your turn (yourTurn). A reply that would play while you're saying something (words of
   * yours this turn) isn't kept for later: it's dropped, and your next message (or the call's end)
   * says it didn't play, so it's brought up again if it still matters, as in a
   * conversation where something was interrupted. It only waits for speech without words yet (maybe
   * noise) and for your message being sent (it may answer that one). Why it waits is shown once per
   * reason, and when it plays after waiting; while its voice is fetched the seconds count up on
   * screen.
   */
  readNext() {
    this.noteTurn();
    let waits;
    let plays = null;
    const now = this.clock();
    let fetching = 0;
    if (this._state !== State.LISTENING || this._held.length === 0) return;
    const first = this._held[0];
    waits = this.holds(first, now);
    if (this.dropsReplies(waits)) {
      const talkedOver = this._held.splice(0);
      for (const w of talkedOver) {
        w.dropped = true;
        this.heardOf(w, '');
        this.speakerDrop(w.prepared); // Let go when it comes, if it's still fetched.
        this.log('reply to ' + w.request + ' dropped unplayed (' + w.text.length + ' characters): you\'re saying something (' + waits + '); your next message says it didn\'t play');
      }
      if (talkedOver.length === 1) this.reason('A reply wasn\'t played: you were saying something. Your next message says so');
      else this.reason('%1$d replies weren\'t played: you were saying something. Your next message says so', talkedOver.length);
      this.changed();
      return;
    }
    if (waits === 'voice') {
      // Shown from a second on (a voice is usually ready by then), and counted up each second.
      fetching = Math.trunc((now - first.arrived) / 1000);
      if (fetching < 1 || fetching === first.voiceShown) return;
      first.voiceShown = fetching;
    } else if (waits != null) {
      if (waits === first.toldWhy) return;
      first.told = true;
      first.toldWhy = waits;
    } else if (first.told) {
      plays = first.toldWhy == null ? '' : first.toldWhy;
    }
    if (waits != null) {
      switch (waits) {
        case 'voice':
          this.ongoing('Reply waits: its voice is being fetched (%1$d s)', fetching);
          return;
        case 'speaking':
          this.reason('Reply waits: you\'re talking');
          break;
        case 'writing down':
          this.reason('Reply waits: checking whether you\'re done');
          break;
        case 'sending':
          this.reason('Reply waits: your message is being sent');
          break;
        default:
          this.reason('Reply waits: you\'re talking');
      }
      this.readNext(); // It may play right away after all (it was told, so this doesn't repeat).
      return;
    }
    if (plays != null && plays === 'speaking' && this.streaming()) this.reason('Reply plays: that sound brought fewer than 2 words of yours');
    else if (plays != null && plays === 'sending') this.reason('Reply plays: your message went');
    else if (plays != null) this.reason('Reply plays: your turn is over');
    // A sound that hasn't counted as speech yet ends as noise (if it was you, talking on over the
    // reply interrupts it). Without live text, speech going on (a reply past its cap) ends as a
    // part of your turn, so the reset below doesn't lose it. With live text, a reply only plays
    // when that sound brought fewer than 2 words of yours (not your turn): it isn't cut into a
    // part to check or send (the reset below drops it); the live text keeps any word of it.
    if (!this.streaming()) this.segmenter.flush(this.segmenter.speaking());
    if (this._state !== State.LISTENING || this._held.length === 0 || this.holds(this._held[0], this.clock()) != null) return;
    const next = this._held.shift();
    this._state = State.READING;
    this._reply = next.text;
    this.current = next;
    this.playing = false;
    // Pieces a long one was cut into go with it (the reset below).
    if (this.streaming() && this.stretchParts.length) {
      const n = this.turnAudio.length;
      this.turnAudio = this.turnAudio.filter((p) => !this.stretchParts.includes(p));
      if (this.turnAudio.length !== n) this.turnVersion++;
      this.keepSounds();
    }
    // With live text, a sound going on now brought fewer than 2 words of yours (else the reply
    // would wait): it wasn't your turn, so the floor it took is open again.
    const freed = this.streaming() && this.takenByYou && !this.hasTurn();
    if (freed) {
      this.takenByYou = false;
      this.speechSinceWords = 0;
    }
    const goesOn = this.goesOn(next, this.clock());
    // The microphone stays on: what it hears over the reply goes to the segmenter, afresh. Only a
    // sound going on between two pieces of an answer goes on over the next (its first word may be
    // there already, the second not yet). Not when live text had words of your turn before it.
    const over = goesOn && this.overWas && this.streaming() && this.segmenter.candidate() && !this.dropStretch && !this.restDue;
    if (!over) {
      this.segmenter.reset();
      this.sounds.dropGoing();
    }
    this.stretchParts = [];
    if (freed) this.log(`floor: open (that sound brought fewer than ${HandsFreeSession.BARGE_WORDS} words of yours)`);
    this.dropStretch = false; // Whatever stretch was going on is gone.
    this.segmenter.bursts = false;
    // Sounds over it go to live transcription only while its text is empty (a turn of yours isn't
    // mixed with them); else they're written down to check.
    this.overLive = over || (this.streaming() && this.live.text() === '');
    if (this.overLive) this.restDue = false; // No words are waiting: what it hears from here is over the reply.
    this.overFed = this.overHeard = over;
    this.overProbing = this.overTold = this.overFailTold = false;
    this.overProbes = 0;
    this.overProbed = 0;
    this.overLogged = '';
    this.overParts = [];
    this.overGoing = 0;
    this.overBefore = goesOn ? this.lastRead.text : '';
    this.overOld = over ? this.oldWords() : '';
    this.overFrom = this.reading + 1;
    this.startReading(next);
  }

  /** Is this the next piece of the answer read last, a moment after it? */
  goesOn(next, now) {
    return this.lastRead != null && this.lastRead.request === next.request && now - this.lastRead.at <= HandsFreeSession.PIECE_MS;
  }

  /** What live text has had for so long that it isn't you cutting in now; what came just now may be your first word. */
  oldWords() {
    const t = this.live == null ? '' : this.live.text();
    return t !== '' && this.clock() - this.overTextAt >= HandsFreeSession.LIVE_LAG_MS ? t : '';
  }

  /**
   * A piece of an answer was read to its end while a sound goes on (drums, a pan, or your first
   * words): the next piece follows at once, as if it were one text. The microphone keeps what it
   * has of the sound, so words begun over the last piece still stop the answer. Not when the next
   * isn't there yet, or something other than a sound holds it: then false, and the reading ends.
   */
  playOn(token) {
    if (token !== this.reading || this._state !== State.READING || !this.segmenter.candidate()) return false;
    const next = this._held[0];
    const read = this.current;
    if (next == null || !next.ready || next.request !== read.request || this.outdated(next)) return false;
    if (this.yourTurn(this.clock(), false) != null) return false;
    this._held.shift();
    this.overBefore = (this.overBefore + ' ' + read.text).slice(-300).trim();
    this.overOld = this.oldWords() || this.overOld;
    this._reply = next.text;
    this.current = next;
    this.playing = false;
    // Only the sound going on can still be yours, and what is being written down.
    const ended = this.overParts.length - this.overGoing;
    this.overParts = this.overParts.filter((p, i) => i >= ended || this.overChecking.has(p));
    this.overProbes = 0;
    this.log('a sound goes on as this piece ended: the answer plays on, ' + HandsFreeSession.BARGE_WORDS + ' words of yours stop it');
    this.startReading(next);
    return true;
  }

  /** Reads this one aloud: it has the floor already. */
  startReading(next) {
    const token = ++this.reading;
    this.readingSince = this.clock();
    this.readingDeadline = this.readingSince + HandsFreeSession.START_MS;
    this._status = 'reading';
    this.log('floor: a reply, reading ' + next.request);
    this.noteTurn();
    // One answer comes in pieces: only its first has the sound.
    if (!this.goesOn(next, this.readingSince)) this.cue(Cue.REPLY);
    this.changed();
    const session = this;
    try {
      this.speaker.play(next.request, next.text, next.prepared, {
        started(durationMs) {
          if (token !== session.reading || session._state !== State.READING) return;
          session.playing = true;
          session.readingDeadline = session.clock() + durationMs + HandsFreeSession.OVERRUN_MS;
          const at = session.clock();
          session.log(format('audio started (%.1f s) after %d ms', durationMs / 1000.0, at - session.readingSince));
          // Where the time went between the reply arriving and you hearing it.
          session.log(
            format(
              'timing %s: voice %d ms, then waiting %d ms, then starting %d ms (%.1f s from arrival)',
              next.request,
              next.readyAt - next.arrived,
              session.readingSince - next.readyAt,
              at - session.readingSince,
              (at - next.arrived) / 1000.0,
            ),
          );
        },
        ended(played) {
          session.finishReading(token, played, tr('the voice stopped'));
        },
      });
    } catch (ex) {
      this.log('the voice failed: ' + message(ex));
      this.finishReading(token, false, tr('the voice failed (%1$s)', message(ex)));
    }
  }

  /**
   * Why the first waiting reply can't play now: it's your turn (yourTurn's why) or "voice" (its
   * audio isn't ready); null when it can.
   */
  holds(first, now) {
    // The answer goes on: a sound that began over it long ago has shown it's no words of yours.
    const known = this.streaming() && this.goesOn(first, now) && now - this.soundAt >= HandsFreeSession.LIVE_LAG_MS;
    const yours = this.yourTurn(now, !known && this.segmenter.speaking());
    if (yours != null) return yours;
    return first.ready ? null : 'voice';
  }

  /**
   * Is it your turn, and why: "unsent words", "speaking", "writing down" (a check of your turn)
   * or "sending" (Send pressed, or a message on its way); null when it isn't. Unsent words come
   * from live transcription while it works for this turn: your turn starts once BARGE_WORDS (2)
   * words of yours are in the live text since your last message (or kept from before; fillers and
   * noise texts don't count), so loudness alone doesn't give you the turn and holds a reply only
   * the LIVE_LAG_MS live text may need to show your first words;
   * from then on everything holds it, pauses included. Without it (off, no key, failed) they come
   * from your unsent audio parts (and their words written down), and speech holds the turn while it
   * goes on. A sound that hasn't counted as speech (a cough, noise) never does. Unsent words hold
   * it also through a pause Jev called not done: a reply never plays into the middle of what you're
   * saying. It waits until your message goes (then it's dropped and noted in it) or your turn comes
   * to nothing.
   */
  yourTurn(now, speaking = this.segmenter.speaking()) {
    if (this.streaming()) {
      // Your turn: 2 words of yours. Before that a sound (or one word) holds a reply only while
      // live text may still lag (below); if it plays, 2 words of yours over it stop it (barge-in).
      // (pending already starts with what's kept from before, turnPrefix; alone it's that.)
      const turn = HandsFreeSession.ownWords(this._pending === '' ? this.turnPrefix : this._pending, '', 0) >= HandsFreeSession.BARGE_WORDS;
      if (turn && this.transcribing > 0) return 'writing down';
      if (turn) return 'unsent words';
      // Live text comes a second or two after the voice: a sound that just started may be your
      // first words (2.2 s measured in a call), so a reply waits up to 3 s rather than start into them. After that, still
      // fewer than 2 words: it isn't your turn (a TV, noise), and the reply plays.
      if (speaking && now - this.stretchAt < HandsFreeSession.LIVE_LAG_MS) return 'speaking';
    } else {
      if (speaking) return 'speaking';
      if (this.transcribing > 0) return 'writing down';
      if (this.hasTurn() || this._pending !== '') return 'unsent words';
    }
    if (this.outgoing > 0 || this.sendPressed) return 'sending';
    return null;
  }

  /**
   * Logs each change of turn, so the log shows why a reply waited: "turn: yours (unsent words)",
   * "turn: ours (a reply plays)", "turn: silence (sent)".
   */
  noteTurn() {
    if (this._state === State.ENDED) return;
    const why = this._state === State.READING ? null : this.yourTurn(this.clock());
    const now = this._state === State.READING ? 'ours (a reply plays)' : why != null ? 'yours (' + why + ')' : 'silence';
    if (this.turnLogged === now) return;
    const was = this.turnLogged;
    this.turnLogged = now;
    if (now !== 'silence') this.log('turn: ' + now);
    else {
      let because;
      switch (was) {
        case 'ours (a reply plays)':
          because = 'the reply ended';
          break;
        case 'yours (sending)':
          because = 'sent';
          break;
        case 'yours (writing down)':
          because = 'nothing to send';
          break;
        case 'yours (speaking)':
          because = 'fewer than 2 words';
          break;
        default:
          because = 'your words were let go';
      }
      this.log('turn: silence (' + because + ')');
    }
  }

  /**
   * Reading number token ended (finished or given up): the floor is open again. A reply that didn't
   * play is noted in your next message as not heard.
   */
  finishReading(token, played, why) {
    if (token !== this.reading || this._state !== State.READING) return;
    const started = this.playing;
    const heard = played && this.playing;
    const failed = heard ? null : this.current;
    let upTo = null; // How far you heard it, once it isn't tried again.
    let again = null;
    if (heard) this.log('reply played to the end');
    else if (failed != null && started) {
      // Part of it was heard: not played again from its start; your next message says how far.
      const at = this.heardChars();
      upTo = HandsFreeSession.heardUpTo(failed.text, at);
      this.log('reply stopped part-way (' + why + ', at character ' + at + ' of ' + failed.text.length + '): not played again; your next message says how far');
      this.cue(Cue.FAILED);
      this.reason('Reply stopped part-way (%1$s): your next message says how far you heard', why);
    } else if (failed != null && failed.failures < HandsFreeSession.RETRIES) {
      // Never given up at once: its voice is fetched again (the voice model, else the system's).
      again = new Held(failed.request, failed.text, this.clock(), failed.n);
      again.failures = failed.failures + 1;
      again.answers = failed.answers;
      this.log('reply not played (' + why + '): trying again (' + again.failures + ' of ' + HandsFreeSession.RETRIES + ')');
      this.reason('Reply couldn\'t be played (%1$s): trying again', why);
    } else {
      upTo = '';
      this.log('reply not heard: your next message says so');
      this.cue(Cue.FAILED);
      this.reason('Reply couldn\'t be played: %1$s. Your next message says so', why);
    }
    const read = this.current;
    this.lastRead = { request: read.request, at: this.clock(), text: read.text };
    if (heard) this.heardOf(read, upTo);
    if (heard && this.playOn(token)) return;
    if (!this.endReading(token, true, false)) return;
    if (again == null && !heard) this.heardOf(read, upTo);
    if (again != null) {
      this._held.unshift(again);
      this.prepare(again);
    }
    this.readNext();
  }

  /**
   * Ends reading number token: tail mutes the
   * microphone a moment and forgets what it heard during the reply. Not when you talked over it:
   * then your speech goes on, as your turn. False if it had ended.
   */
  endReading(token, tailMute, barge) {
    if (token !== this.reading || this._state !== State.READING) return false;
    // You started talking over its last words: they're kept, the microphone stays on.
    if (tailMute && this.segmenter.candidate()) tailMute = false;
    const wasLive = this.overLive && this.overHeard;
    this.overWas = this.overLive;
    this.overLive = this.overFed = false;
    this.current = null;
    this.mutedUntil = tailMute ? this.clock() + HandsFreeSession.TAIL_MS : 0;
    this.tailHeard = false;
    if (tailMute) {
      this.segmenter.reset();
      this.sounds.dropGoing();
      this.dropStretch = false;
    }
    this.segmenter.bursts = true;
    this._reply = '';
    this._state = State.LISTENING;
    this._status = 'listening';
    if (!barge) {
      const sounds = this.overParts.length;
      // You talked on over its last words for long: what was cut off that stretch is yours too.
      if (!tailMute && this.segmenter.speaking() && this.overGoing > 0) this.overParts.slice(-this.overGoing).forEach((p, i) => this.addPart(p, i > 0, false));
      this.overParts = [];
      this.overGoing = 0;
      const l = this.live;
      if (tailMute) {
        // Sounds over it that never had words of yours: live transcription forgets them. Only
        // when words came: a discard with nothing come guesses the next stretch is the dropped
        // one and would swallow what you say right after the reply.
        if (wasLive && l != null && l.text() !== '') this.forget(l);
        if (wasLive || sounds > 0) this.log('sounds over the reply had too few words of yours: dropped');
        if (this.overLogged !== '') this.overNoWords();
      } else if (this.segmenter.speaking()) this.takeFloor('you were talking as the reply ended');
    }
    this.log('floor: ' + (tailMute ? 'open' : 'you'));
    this.noteTurn();
    if (tailMute) this.reason('Mic paused %1$.1f s after the reply (echo)', HandsFreeSession.TAIL_MS / 1000.0);
    this.changed();
    return true;
  }

  /**
   * The call ended with words of yours not sent yet: they go now (written down first, if they
   * weren't), on the outbox, so before the call's end.
   */
  sendUnsent(liveMore, faint) {
    this.endTook = true; // From here on what you said is the end's to send, no check's.
    const fromLive = this.streaming(); // As the turn stood when you hung up.
    if (this.turnAudio.length === 0 && this.turnPrefix === '' && !this.taken && !this.taking && !(fromLive && liveMore) && !faint) return;
    const audio = this.turnAudio.slice();
    const prefix = this.turnPrefix;
    this.turnAudio = [];
    this.turnPrefix = '';
    this.turnVersion++;
    this.endAudio = audio; // Kept until its words are known.
    if (prefix !== '') this.goingTexts.push(prefix);
    this.keepSounds();
    this.log('ended with words not sent yet (' + audio.length + ' part(s)): they\'re sent before the call\'s end');
    this.outgoing++;
    const queued = this.clock();
    const wait = this.waiting(queued);
    const last = async () => {
      let text = null;
      let now = null;
      // After a check that is taking the final text right now. One that hangs far past its limit
      // isn't waited for: what you said is written down from its audio.
      const free = this.taking == null || (await within(this.taking, 4 * HandsFreeSession.TAKE_MS));
      if (!free) this.log('a check still waits for the final text: your last words are written down from their audio');
      else if (fromLive && this.streaming())
        try {
          now = await this.live.take(HandsFreeSession.TAKE_MS);
          this.textGone();
        } catch (ex) {
          this.liveFailed(message(ex));
        }
      // Words a check had taken when you hung up ("over", then End) go here, once: it didn't send them.
      const t = this.taken;
      this.taken = null;
      this.discarded = true; // Nothing taken after this is waited for: it's in what goes now.
      let first = prefix;
      let rest = audio;
      if (t) {
        if (t.words() !== '') this.goingTexts.push(t.words());
        rest = audio.filter((p) => this.notLive.has(p) || (!t.all && !t.audio.includes(p)));
        this.endAudio = rest;
        this.keepSounds();
        this.log('ended while your final text was coming: it goes with the call\'s end ("' + tail(t.words()) + '")');
      }
      if (!t && now == null && faint) {
        this.log('live transcription failed at the end: your last sound is written down too');
        rest = [...audio, this.sounds.add(faint, false, false)];
        this.endAudio = rest;
        this.keepSounds();
      }
      // Parts live transcription had no words for come before what it heard after them.
      const missed = t || now != null ? rest.filter((p) => this.notLive.has(p)) : [];
      let lost = []; // Of those, what can't be written down this time either.
      if (t || missed.length) {
        if (missed.length)
          try {
            await this.writeTurn(missed, 'end');
          } catch (ex) {
            this.log('some of your last words couldn\'t be written down (' + message(ex) + '): what was goes');
          }
        lost = missed.filter((p) => !this.written.has(p));
        first = [prefix, this.partsText(missed), t ? t.words() : ''].filter(Boolean).join(' ').trim();
        rest = rest.filter((p) => !missed.includes(p));
        this.notGoing(prefix);
        if (t) this.notGoing(t.words());
        if (first !== '') this.goingTexts.push(first);
        this.endAudio = [...lost, ...rest];
        this.keepSounds();
      }
      // No live words for this audio: written down from it, as a pause or Send does.
      if (now != null && (t || rest.length === 0 || now !== '')) text = (first + ' ' + now).trim();
      if (t && t.phrase && text != null && HandsFree.onlySendWords(text, this.sendWords)) text = '';
      let missing = false;
      if (text == null) {
        const all = this.startWhole(rest);
        let parts;
        try {
          const w = await this.writeTurn(rest, 'end');
          parts = (first + ' ' + w.text).trim();
          if (w.parts > 0) this.log(format('your last words: %d new part(s), %.1f s, written down in %d ms', w.parts, w.seconds, w.ms));
        } catch (ex) {
          // What was written down before still goes (and all of it, if the whole pass works).
          missing = true;
          parts = (first + ' ' + this.partsText(rest)).trim();
          this.log('some of your last words couldn\'t be written down (' + message(ex) + '): what was goes');
        }
        text = await this.toSend(parts, all, first);
        if (missing && all != null && text !== parts) missing = false; // The whole pass has all of it.
      }
      // What couldn't be written down stays: the call's end makes it a note to retry.
      this.endAudio = [...lost, ...(missing ? rest.filter((p) => !this.written.has(p)) : [])];
      missing = missing || lost.length > 0;
      const unwritten = bytesOf(this.endAudio);
      const note = unwritten > 0 && this.sounds.dir != null;
      this.notGoing(first);
      if (text !== '') this.goingTexts.push(text);
      this.keepSounds();
      let unstored = 0;
      let hung = false;
      if (note) {
        hung = !(await this.sounds.save()); // Tried once more before saying what there is.
        unstored = this.sounds.unstored(this.endAudio);
      }
      if (note && unstored > 0) {
        // Only what is true: what isn't in a file won't be in your notes.
        this.unstoredSaid = unstored;
        const gone = secondsOf(unstored);
        const there = secondsOf(unwritten - unstored);
        this.log('your last words couldn\'t be written down, and ' + gone + ' s of them not stored (' + there + ' s are)');
        this.reason(text === '' ? 'Your last words couldn\'t be written down: not sent' : 'Some of your last words couldn\'t be written down');
        const why = hung ? 'Storage doesn\'t respond' : 'Storage is full';
        if (unstored < unwritten) this.reason(why + ': %1$d s of their recording are in your notes, to retry; %2$d s couldn\'t be stored', there, gone);
        else this.reason(why + ': their recording (%1$d s) couldn\'t be stored, it isn\'t in your notes', gone);
      } else if (note && text !== '') this.reason('Some of your last words couldn\'t be written down: their recording is in your notes, to retry');
      if (text === '') {
        this.log(missing ? 'your last words couldn\'t be written down: not sent' : 'your last words had no words in them: nothing sent');
        // Said on screen too (e.g. kept while there was no internet): lost, never silently.
        if (unstored > 0) { /* Said above. */ }
        else if (note) this.reason('Your last words couldn\'t be written down: not sent. Their recording is in your notes, to retry');
        else if (missing && this.offline) this.reason('Your last words couldn\'t be written down without internet: not sent');
        else if (missing) this.reason('Your last words couldn\'t be written down: not sent');
        this.outgoing--;
        return;
      }
      // Handed over; the call's end goes behind it, without waiting for it to arrive.
      this.deliver(text, 'end of the call', this.handOff(true), queued, wait);
    };
    if (!this.outbox.execute(last)) last().catch((ex) => this.log('internal error: ' + message(ex)));
  }

  /** Is there a turn of yours not sent yet (audio or words)? */
  hasTurn() {
    return this.turnAudio.length !== 0 || this.turnPrefix !== '';
  }

  /**
   * A part of your turn: its audio, written down at the next check. follows: it goes on where the
   * one before stopped (a stretch cut in two); going: it's the stretch going on, or a piece of it.
   */
  addPart(pcm, follows, going) {
    if (pcm.length === 0) return null; // The stretch ended with what was cut off it already.
    const part = this.sounds.add(pcm, follows, going);
    this.turnAudio.push(part);
    this.turnVersion++;
    this.takenByYou = true;
    return part;
  }

  /** After your turn changed: what is kept is what isn't sent, or kept with a message, yet. */
  keepSounds() {
    const all = [...this.turnAudio, ...this.endAudio];
    const stay = new Set(all);
    for (const p of [...this.written.keys()]) if (!stay.has(p)) this.written.delete(p);
    for (const p of [...this.notLive]) if (!stay.has(p)) this.notLive.delete(p);
    const t = this.taken; // Its words are kept instead of its sound.
    this.sounds.keep(t ? all.filter((p) => !t.audio.includes(p)) : all, [...this.goingTexts.map((x) => x.trim()), this.endWordsLeft, this.turnPrefix, t ? t.words() : ''].filter(Boolean).join(' ').trim());
  }

  /** A message's text is no longer on its way. */
  notGoing(text) {
    const i = this.goingTexts.indexOf(text);
    if (i >= 0) this.goingTexts.splice(i, 1);
  }

  /** Where what you say is kept until it's sent (before the first frame). */
  keepIn(where) {
    where.onTrouble((why) => {
      if (why == null) {
        this.log('what you say is stored again');
        this.reason('What you say is stored again');
      } else {
        this.log('what you say can\'t be stored (' + why + '): kept in memory only');
        this.cue(Cue.FAILED);
        this.reason('What you say can\'t be stored (%1$s): until there\'s room it\'s only in memory, and lost if the app stops', why);
      }
    });
    this.sounds = where;
  }

  /** After the end: waits (at most ms) until nothing of this call is being written down or sent any more. */
  async awaitSettled(ms) {
    const until = Date.now() + ms;
    if (!(await this.awaitHandedOver(ms))) return false;
    // What the sender keeps itself needn't be waited for.
    while (this.outgoing > this.keptBySender.size || (this.leftoverRunning && this.outgoing === 0)) {
      if (Date.now() > until) return false;
      await sleep(50);
    }
    return true;
  }

  /**
   * After the end, once the call's sound is closed: it could be stored after the end said it
   * couldn't, so what it said is put right.
   */
  soundsClosed() {
    const lost = this.sounds.lost();
    if (this.unstoredSaid === 0 || lost >= this.unstoredSaid) return;
    if (lost === 0) this.reason('It could be stored after all: the recording of your last words is in your notes, to retry');
    else this.reason('Part of it could be stored after all: %1$d s of your recording couldn\'t, the rest is in your notes, to retry', secondsOf(lost));
    this.unstoredSaid = 0;
  }

  /**
   * How long the call has been quiet: nobody talked, nothing was played, written down or sent, and
   * no reply is waited for. 0 while something goes on.
   */
  quietMs() {
    if (this.activeAt == null || this.isWorking() || this.segmenter.speaking()) return 0;
    return Math.max(0, this.clock() - this.activeAt);
  }

  /** A message is being written down or sent, or a reply to it is waited for, fetched or played. */
  isWorking() {
    return this.onItsWay() || this.transcribing > 0;
  }

  /** A message is being sent, or a reply to it is waited for, fetched or played (not sound that's only being written down). */
  onItsWay() {
    return this._state === State.READING || this.held() > 0 || this.outgoing > 0 || this.sendPressed || this.waitsForReply();
  }

  /** Sent, and its answer isn't complete yet. */
  waitsForReply() {
    const now = this.clock();
    for (const at of this.working.values()) if (now - at < HandsFreeSession.WORKING_MS) return true;
    return false;
  }

  /**
   * Checks your turn, on the work queue: why is "pause" (a longer pause: written down; Jev is
   * asked only when it ends with a send or end word, a pause alone never sends), "button" (written
   * down and sent, no question), "seed" (written down to show it), "rest", or "send phrase"/"end
   * phrase".
   */
  check(why) {
    this.transcribing++;
    this.execute(
      () => this.checkNow(why),
      () => this.transcribing--,
    );
  }

  /** What a running check is doing: "writing", "asking" or "". */
  checkStep() {
    return this.transcribing === 0 ? '' : this._checkStep;
  }

  /**
   * Writes down audio with the speech model, twice at most: a try that takes longer than
   * writeTimeoutMs plus WRITE_MS_PER_SECOND for each second of audio is given up (and logged) and
   * its upload aborted, rather than waited for. Longer audio takes longer to upload and write
   * down, hence the per-second allowance; tries left running slowed the next ones down (about ten
   * uploads at once made one turn time out at two pauses in a row).
   */
  async writeDown(pcm, why) {
    const file = HandsFree.wav(pcm);
    // Longer audio takes longer: 6 s plus 0.15 s per second of it (a 100 s turn gets 21 s; with a
    // fixed 6 s, turns of 80 to 115 s were given up every time).
    const seconds = pcm.length / HandsFree.BYTES_PER_SECOND;
    const limit = HandsFreeSession.writeTimeoutMs + Math.floor(seconds * HandsFreeSession.WRITE_MS_PER_SECOND);
    if (!this.speechOpen) return String(await this.transcriber(file, null)).trim(); // The call ended: your last words, here.
    let last = null;
    for (let attempt = 1; attempt <= 2; attempt++) {
      const abort = new AbortController();
      const f = Promise.resolve().then(() => this.transcriber(file, abort.signal));
      f.catch(() => {}); // A try given up fails later, aborted.
      try {
        return String(await withTimeout(f, limit)).trim();
      } catch (ex) {
        if (!(ex instanceof TimeoutError)) throw ex;
        abort.abort();
        const secs = limit / 1000.0;
        this.log(format('writing down (%s, %.1f s of audio) took over %.0f s: %s', why, seconds, secs, attempt === 1 ? 'trying once more' : 'given up'));
        if (attempt === 1) this.reason('Writing down took over %1$.0f s: trying once more', secs);
        last = new Error(tr('the speech model took over %1$.0f s', secs));
      }
    }
    throw last;
  }

  /**
   * Starts writing down these parts in one pass, in the background (or finds the pass already
   * started for them); null for a single part: its own pass is the whole.
   */
  startWhole(audio) {
    // Nor for a turn too long for one request: it's written down in batches (writeTurn), once.
    if (bytesOf(audio) > HandsFreeSession.LONG_TURN_S * HandsFree.BYTES_PER_SECOND) return null;
    if (audio.filter((p, i) => i === 0 || !p.follows).length < 2) return null;
    let w = this.whole;
    if (w != null && w.parts.length === audio.length) {
      let same = true;
      for (let i = 0; i < audio.length && same; i++) same = w.parts[i] === audio[i];
      if (same) return w;
    }
    w = new Whole(audio.slice(), this.clock());
    this.whole = w;
    const pass = w;
    pass.text = (async () => {
      try {
        return await this.writeDown(this.joined(pass.parts, null), 'whole turn');
      } finally {
        pass.done = this.clock();
      }
    })();
    pass.text.catch(() => {}); // Seen where it's waited for.
    return pass;
  }

  /**
   * The text that goes: the whole turn's pass (prefix before it), waited for; without one (a
   * single part), or if it failed, the parts' text. The log says what it took and how many words
   * it changed.
   */
  async toSend(partsText, w, prefix) {
    if (w == null) return partsText;
    const start = this.clock();
    try {
      const all = (prefix + ' ' + (await w.text)).trim();
      this.log(
        format(
          'whole turn (%d parts) written down in %d ms (waited %d ms for it); it changed %d of %d words of the parts\' text',
          w.parts.length,
          w.done - w.started,
          this.clock() - start,
          HandsFreeSession.wordsChanged(partsText, all),
          HandsFree.normalize(partsText).split(' ').length,
        ),
      );
      return all === '' ? partsText : all;
    } catch (ex) {
      this.log('the whole turn couldn\'t be written down (' + message(ex) + '): the parts\' text goes');
      return partsText;
    }
  }

  /** How many words differ between two texts (words added, dropped or changed), case and punctuation ignored. */
  static wordsChanged(a, b) {
    const na = HandsFree.normalize(a);
    const nb = HandsFree.normalize(b);
    const x = na === '' ? [] : na.split(' ');
    const y = nb === '' ? [] : nb.split(' ');
    const d = new Array(y.length + 1);
    for (let j = 0; j <= y.length; j++) d[j] = j;
    for (let i = 1; i <= x.length; i++) {
      let diagonal = d[0];
      d[0] = i;
      for (let j = 1; j <= y.length; j++) {
        const was = d[j];
        d[j] = Math.min(Math.min(d[j] + 1, d[j - 1] + 1), diagonal + (x[i - 1] === y[j - 1] ? 0 : 1));
        diagonal = was;
      }
    }
    return d[y.length];
  }

  /**
   * The text of a turn's parts: those written down before as they were, the new ones written down
   * now, together in one pass (usually there's one: the part that just ended). Each part ends in
   * a pause, so no word is cut between two. Resolves { text, parts, seconds, ms }: the parts that
   * were new, their seconds, and how long. New parts longer than most seconds in all are written
   * down in batches of up to CATCH_UP_BATCH_S, at the parts' edges; a batch written stays written,
   * also when a later one fails.
   */
  async writeTurn(audio, why, most = HandsFreeSession.LONG_TURN_S) {
    this.checkAt = 'writeTurn (' + why + ', the speech model)';
    const fresh = audio.filter((p) => !this.written.has(p));
    let ms = 0;
    const bytes = bytesOf(fresh);
    const whole = bytes <= most * HandsFree.BYTES_PER_SECOND;
    const start = this.clock();
    for (let end = 0; end < fresh.length; ) {
      const from = end;
      let batch = 0;
      do batch += fresh[end++].length;
      while (end < fresh.length && (whole || batch + fresh[end].length <= HandsFreeSession.CATCH_UP_BATCH_S * HandsFree.BYTES_PER_SECOND));
      const now = fresh.slice(from, end);
      const unread = [];
      const pcm = this.joined(now, unread);
      if (unread.length) this.unreadable(unread);
      const t = pcm.length === 0 ? '' : await this.writeDown(pcm, why);
      ms = this.clock() - start;
      for (const p of now) this.written.set(p, '');
      this.written.set(now[now.length - 1], t);
    }
    return { text: this.partsText(audio), parts: fresh.length, seconds: bytes / HandsFree.BYTES_PER_SECOND, ms };
  }

  /** Stored sound of your turn that can't be read back: the rest goes without it, and it's said. */
  unreadable(parts) {
    let kept = 0;
    let gone = 0;
    for (const p of parts)
      if (this.sounds.setAside(p)) kept += p.length;
      else if (this.sounds.has(p)) gone += p.length;
    if (kept + gone === 0) return; // It went meanwhile.
    this.cue(Cue.FAILED);
    if (kept > 0) this.reason('%1$d s of what you said can\'t be read from storage: the rest goes without it. Its recording comes to your notes after the call', secondsOf(kept));
    if (gone > 0) this.reason('%1$d s of what you said are gone from storage: the rest goes without them', secondsOf(gone));
  }

  /** What these parts said, those written down so far, joined. */
  partsText(audio) {
    let text = '';
    for (const p of audio) {
      const t = this.written.get(p) || '';
      if (t !== '') text += (text === '' ? '' : ' ') + t;
    }
    return text;
  }

  /**
   * The parts' audio in one, 0.3 s of silence between them (none where a stretch was only cut).
   * What can't be read is left out and added to unread (null: it fails).
   */
  joined(parts, unread) {
    const gap = Buffer.alloc(((HandsFree.BYTES_PER_SECOND * 3) / 10) & ~1);
    const all = [];
    for (const p of parts) {
      let pcm;
      try {
        pcm = this.sounds.read(p);
      } catch (ex) {
        if (!unread) throw ex;
        unread.push(p);
        continue;
      }
      if (all.length && !p.follows) all.push(gap);
      all.push(pcm);
    }
    return Buffer.concat(all);
  }

  /** On the work queue, without live transcription: a very long turn, still going on, is written down so far. Nothing is decided. */
  async writePieces() {
    const audio = this.turnAudio.slice();
    const prefix = this.turnPrefix;
    if (audio.length === 0) return;
    this._checkStep = 'writing';
    try {
      const w = await this.writeTurn(audio, 'a long turn going on');
      this.piecesFailed = false;
      if (this._state === State.ENDED) return;
      this._pending = (prefix + ' ' + w.text).trim();
      this.log(format('a long turn going on: %.1f s written down in %d ms', w.seconds, w.ms));
      this.changed();
    } catch (ex) {
      this.log('a long turn going on couldn\'t be written down so far (' + message(ex) + '): kept; tried again as it goes on, at your pause or with Send');
      if (this.piecesFailed) return;
      this.piecesFailed = true;
      this.cue(Cue.FAILED);
      this.reason('Couldn\'t write down %1$.1f s of what you said: %2$s', bytesOf(audio) / HandsFree.BYTES_PER_SECOND, message(ex));
    }
  }

  async checkNow(why) {
    this.checkSince = this.clock();
    this.checkWhy = why;
    this.checkAt = 'the check\'s start';
    if (why === 'pause') this.judgeAfterStretch = false; // Whatever was put off is judged now.
    const original = why;
    const button = why === 'button' || (why === 'rest' && this.sendAfterFlush);
    try {
      if (this._state === State.ENDED) return;
      if (why.endsWith(' phrase')) {
        await this.phrase(why === 'end phrase');
        return;
      }
      if (why === 'catch-up') {
        await this.catchUpNow();
        return;
      }
      if (why === 'piece' && (this.streaming() || this.catchUp || this.offline)) return; // Not needed any more, or not now.
      if (why === 'rest' || (why === 'pause' && this.restDue && !this.hasTurn())) {
        await this.takeRest();
        why = this.sendAfterFlush ? 'button' : 'pause'; // Send pressed during the stretch: it goes.
      }
      if (this.catchUp && !button && why !== 'seed') {
        // Live transcription missed part of this turn: a pause decides nothing until it's back
        // and that part is written down (a failed catch-up is tried again here). Send still sends.
        if (this.cut && !this.offline) await this.catchUpNow();
        else this.log('check (' + why + '): kept, not written down yet: ' + (this.offline ? 'no internet connection' : 'live transcription is connecting again'));
        this.changed();
        return;
      }
      if (why === 'piece') {
        await this.writePieces();
        return;
      }
      let audio = this.turnAudio.slice();
      let prefix = this.turnPrefix;
      let version = this.turnVersion;
      if (audio.length === 0 && prefix === '') {
        if (button) {
          this.sendAfterFlush = false;
          this.sendPressed = false;
          if (this.clock() - this.sentAt < 10_000) {
            this.log('send: your message had already gone');
            this.reason('Send: your message had already gone');
          } else this.reason('Nothing to send: no words were written down');
          this.changed();
        }
        return;
      }
      const start = this.clock();
      this.writingSince = start;
      this.quietAt = start - this.segmenter.silentMs();
      this.changed();
      let text = prefix;
      let bytes = 0;
      for (const p of audio) bytes += p.length;
      const seconds = bytes / HandsFree.BYTES_PER_SECOND;
      let w = { text: '', parts: 0, seconds: 0, ms: 0 };
      const l = this.live;
      let streamed = this.streaming() && why !== 'seed';
      if (audio.length && this.offline) {
        // No internet: kept for when it's back (connection()); sending it now would only time
        // out. Live transcription heard none of it, so it's written down from its audio then, not
        // taken as noise.
        this.keptOffline = true;
        // Live transcription never heard it: written down from its audio once live transcription
        // is back (catch-up), or the whole turn at a pause without live transcription; Send after
        // the connection is back sends it all (the live text alone would lose it).
        if (l != null && l.working()) this.startCatchUp('had no internet connection');
        else this.writeTurnDown('had no internet connection');
        this.log(format('check (%s): %.1f s kept, not written down: no internet connection', why, seconds));
        this.reason('No internet connection: %1$.0f s of what you said is kept', seconds);
        if (button) this.sendWhenOnline = true;
        this.sendAfterFlush = false;
        this.sendPressed = false;
        this.changed();
        return;
      }
      let stalledWords = -1; // The live text's words when it was just taken for stuck.
      if (streamed && why === 'pause' && !this.keptOffline && seconds >= HandsFreeSession.STALL_SECONDS && !this.stallCleared) {
        const nt = HandsFree.normalize(l.text());
        const words = nt === '' ? 0 : nt.split(' ').length;
        // Also with no words at all: written down from its audio rather than dropped as noise, so
        // a live text that stopped bringing words loses none of yours; audio without words then
        // goes back to live text (stallCleared) and the turn comes to nothing.
        if (words < seconds * HandsFreeSession.STALL_WORDS_PER_SECOND) {
          stalledWords = words;
          this.batchTurn = true;
          streamed = false;
          this.log(format('live text looks stuck (%d words for %.1f s of speech): this turn is written down from its audio', words, seconds));
          this.reason('Live transcription looks stuck (%1$d words for %2$.0f s): your words are written down instead', words, seconds);
        }
      }
      let liveText = null;
      let offLive = false;
      let liveWas = 0; // How much live text there was before writing down (offLive).
      if (streamed) {
        try {
          this._checkStep = 'writing';
          if (why !== 'pause') this.checkAt = 'take (live transcription\'s final text)';
          liveText = why === 'pause' ? l.text() : await this.takeLive(l, null, audio);
          if (liveText != null) text = (prefix + ' ' + liveText).trim();
        } catch (ex) {
          this.liveFailed(message(ex));
        }
        if (liveText == null) {
          if (this._state === State.ENDED) return; // The call's end sends it (end()).
          streamed = false;
        }
        if (streamed && liveText === '' && audio.length) {
          // Audio but no live words (yet): written down from the audio rather than dropped.
          this.log(format('no live text for %.1f s of your speech: written down from its audio', seconds));
          streamed = false;
          for (const p of audio) this.notLive.add(p);
          offLive = why === 'pause';
          liveWas = l.text().length;
          text = prefix;
        }
      }
      // Parts it had no words for go too: written down now, before what it heard after them.
      if (streamed && (why !== 'pause' || HandsFree.endsWith(text, this.sendHeard) != null || HandsFree.endsWith(text, this.endWords) != null)) {
        const changed = await this.missedParts();
        if (changed < 0) return; // The call's end sends it (end()).
        if (changed > 0) {
          version += changed; // Its own change isn't you going on.
          audio = audio.filter((p) => this.turnAudio.includes(p));
          prefix = this.turnPrefix;
          text = (prefix + ' ' + liveText).trim();
        }
      }
      // What would be sent is written down whole meanwhile (not for the screen alone). Not for
      // parts live transcription missed at a pause: their words become the turn's (below).
      const all = why === 'seed' || streamed || offLive ? null : this.startWhole(audio);
      if (audio.length && !streamed) {
        try {
          this._checkStep = 'writing';
          w = await this.writeTurn(audio, why);
          text = (prefix + ' ' + w.text).trim();
        } catch (ex) {
          const m = message(ex);
          this._status = 'transcription failed: ' + m;
          this._error = 'Couldn\'t write down what you said: ' + m;
          this.log(format('check (%s): %.1f s, transcription failed after %d ms: %s', why, seconds, this.clock() - start, m));
          this.cue(Cue.FAILED);
          this.reason('Couldn\'t write down %1$.1f s of what you said: %2$s', seconds, m);
          // Its live words came after all, late: they stand for it.
          if (this.streaming() && !this.stale(version) && !this.segmenter.candidate()) {
            this.lateFor = audio; // Or they come later still, with no new sound before them (liveText).
            this.lateAt = this.segmenter.sounds;
            if (l.text().length > liveWas) this.lateWords();
          }
          // Kept: the next pause or Send tries again with it.
          this.sendAfterFlush = false;
          this.sendPressed = false;
          this.changed();
          return;
        }
      }
      const took = this.clock() - start;
      if (this._state === State.ENDED) return; // The call's end sends it (end()).
      this._error = '';
      this._pending = text;
      this.changed();
      this.log(
        format(
          'check (%s): %d part(s), %.1f s; %s: "%s"',
          why,
          audio.length,
          seconds,
          streamed
            ? why === 'pause'
              ? 'live text'
              : 'final live text in ' + took + ' ms'
            : w.parts === 0
              ? 'written down already'
              : format('%d new (%.1f s) written down in %d ms', w.parts, w.seconds, w.ms),
          text,
        ),
      );
      if (took >= HandsFreeSession.SLOW_WRITING_MS) this.reason('Writing down took %1$.1f s (the speech model was slow)', took / 1000.0);
      // The live text was taken for stuck, but the audio has no more words than it: you said little
      // and paused (the stretch's seconds count its pauses), live transcription was right. Back
      // to it, so a send word acts at once again ("Well. Um." and a thinking pause once left "over"
      // doing nothing for 35 s).
      if (stalledWords >= 0 && this.batchTurn) {
        const n = HandsFree.normalize(text);
        const heard = n === '' ? 0 : n.split(' ').length;
        if (heard <= stalledWords + 1) {
          this.batchTurn = false;
          this.stallCleared = true; // A hesitant turn isn't taken for stuck again at each pause.
          this.log(format('the audio has %d word(s), the live text %d: live transcription wasn\'t stuck, back to it', heard, stalledWords));
          this.reason('Live transcription wasn\'t stuck after all (you paused): back to live words');
        }
      }
      if (why === 'seed') {
        if (this.streaming()) {
          // Live transcription didn't hear it: its text starts the turn.
          this.turnAudio = this.turnAudio.filter((p) => !audio.includes(p));
          this.turnPrefix = text;
          this.turnVersion++;
          this.keepSounds();
        }
        return;
      }
      if (text === '' && all != null) text = await this.toSend(text, all, prefix); // The parts had no words; the whole pass may.
      if (this.endTook) return; // The call ended meanwhile: its end sends it.
      if (text === '') {
        if (this.stale(version) && !button) return;
        this.reason('The speech model heard no words: your turn ends');
        this.giveUpTurn('nothing was said', true, audio);
        return;
      }
      if (why !== 'pause') {
        // Not during a catch-up: its live text has none of this audio (held until the cut), only
        // what you said after the cut, which is your next turn's.
        if (!streamed && !this.catchUp) this.forgetLive();
        else if (!streamed) this.log('sent from its audio during the catch-up: live text since live transcription was back is kept for your next turn');
        this.send(streamed ? text : await this.toSend(text, all, prefix), why, audio.length, prefix, this.pressedAt);
        return;
      }
      if (offLive && this.streaming()) {
        // Live transcription missed these parts (it connected late, or its words for them never
        // came): it only has what you say next, so their words start the turn, as words, before
        // it. Otherwise a send word after this pause would send the live text alone and drop them
        // (a sentence, a pause and then "Over." used to send nothing).
        const wentOn = this.stale(version);
        this.turnAudio = this.turnAudio.filter((p) => !audio.includes(p)); // By identity.
        this.turnPrefix = (this.turnPrefix + ' ' + w.text).trim();
        this.turnVersion++;
        this.keepSounds();
        prefix = this.turnPrefix;
        version = this.turnVersion;
        // Its words that came late while they were written down would be there twice: dropped
        // (with what's still in flight of them). Not when nothing came: a drop then guesses the
        // next stretch, and would swallow what you say next. Not when you went on: what it has
        // now may be your new words.
        if (!wentOn && l.text().length > liveWas) this.forgetLive();
        this.keptOffline = false;
        this.log('these words start your turn: live transcription didn\'t hear them' + (wentOn ? ' (you went on: what it hears next follows them)' : ''));
        if (wentOn) {
          // The check queued for what you said since decides, about all of it.
          this.log('you went on talking: checked again at your next pause');
          return;
        }
        audio = [];
        streamed = true;
      }
      if (this.stale(version)) {
        this.log('you went on talking: checked again at your next pause');
        return;
      }
      const viaLive = streamed;
      const before = prefix;
      const checked = audio;
      await this.decide(text, audio.length, before, version, viaLive, async (t, ending) => {
        if (viaLive) return this.finalLive(t, before, checked, ending);
        this.forgetLive();
        return this.toSend(t, all, before);
      });
    } finally {
      if (this.stuckSaid === this.checkSince && this.checkSince > 0)
        this.log(format('the check (%s) that was stuck went on after %d s', why, Math.trunc((this.clock() - this.checkSince) / 1000)));
      this.checkSince = 0;
      let again = false;
      if (original.endsWith(' phrase')) {
        this.keyword = false;
        again = this.phraseAgain;
        this.phraseAgain = false;
      }
      this.writingSince = 0;
      this._checkStep = '';
      this.transcribing--;
      this.changed();
      this.readNext();
      // A phrase said again while this one was checked: the live text now decides (a text Jev
      // just held back isn't asked again; one this check sent was taken, so it's empty).
      const l = this.live;
      if (again && l) {
        const t = l.text();
        if (t) this.liveText(t);
      }
    }
  }

  /**
   * The live text ended with a send (or end) phrase. Jev is asked at once whether you're done (or
   * saying goodbye), while the quiet after the phrase (sendQuietMs, endQuietMs) is waited for, so it adds
   * nothing to the wait; then the model is asked for its final text, and if that still ends with
   * the phrase the turn goes (or the call ends) without waiting for your longer pause. A phrase
   * mid-sentence ("until the concert is over", "hand over once …") sends nothing when you add a
   * word within that quiet, or when Jev is not sure enough that it was meant to send
   * (PHRASE_SEND_AT).
   */
  async phrase(end) {
    const l = this.live;
    if (!this.streaming() || this._state !== State.LISTENING) {
      this.log(
        'the ' +
          (end ? 'end' : 'send') +
          ' phrase isn\'t checked: ' +
          (this._state === State.READING
            ? 'a reply started playing'
            : this._state !== State.LISTENING
              ? 'the call ended'
              : this.catchUp
                ? 'live transcription missed part of this turn (judged once that\'s written down)'
                : this.batchTurn
                  ? 'this turn is written down from its audio'
                  : 'live transcription stopped working') +
          (this.catchUp ? '' : '; your next pause decides'),
      );
      return;
    }
    // Asked at once: its answer comes while the quiet after the phrase is waited for. The send
    // word said twice or more in a row isn't asked about (null): it goes.
    const said = (this.turnPrefix + ' ' + l.text()).trim();
    const asked = !end && this.repeatedSend(said) ? null : this.ask(said, this.endingContext(said, null));
    try {
      await this.phraseChecked(end, l, asked, said);
    } finally {
      if (asked != null) asked.cancel(); // You went on, or the call ended: its answer is no longer wanted.
    }
  }

  async phraseChecked(end, l, asked, said) {
    const waited = performance.now();
    if (!(await this.quietAfterPhrase(end, l, end ? HandsFreeSession.endQuietMs : HandsFreeSession.sendQuietMs, said))) return;
    const quiet = Math.trunc(performance.now() - waited);
    this._checkStep = 'asking';
    this.changed();
    const v = asked == null ? null : await asked.verdict();
    if (v != null) this.logVerdict(end ? 'on the end phrase' : 'on the send phrase', asked.ms(), v);
    if (this._state !== State.LISTENING) return;
    if (asked == null) this.log('the send word said again and again: sent without asking Jev');
    else if (end) {
      // Hanging up by mistake is the worst: only when Jev confirms it's a goodbye. Without that
      // (no Jev, it failed, or not a goodbye) the turn goes on as it is, and your pause decides.
      const why =
        v == null
          ? 'Jev couldn\'t confirm the goodbye (' + asked.failed + ')'
          : v.end >= HandsFreeSession.END_AT
            ? null
            : format('Jev: not a goodbye (end the call %.2f)', v.end);
      if (why != null) {
        this.log(why + ': not ended, the turn goes on');
        return;
      }
    } else if (v != null && v.send < HandsFreeSession.PHRASE_SEND_AT) {
      // "Over" as a word of the sentence ("let's go over"): the turn goes on, and the same text
      // doesn't ask again (the live text repeats it until you say more). Say it again to send.
      this.heldPhrase = HandsFree.normalize(asked.said);
      this.log(format('send phrase: Jev says you\'re not done (done %.2f): not sent, the turn goes on', v.send));
      this.notDone(v);
      this.changed();
      return;
    } else if (v == null && this.judge != null) {
      // The send word only asks: without Jev's clear "done" nothing goes. Your pause asks again.
      this.log('Jev couldn\'t tell whether you\'re done (' + asked.failed + '): not sent, your pause asks again');
      this.reason('Couldn\'t ask whether you\'re done (%1$s): not sent; say %2$s again or press Send', asked.failed, '"' + this.sendWords[0] + '"');
      this.changed();
      return;
    } else if (v == null) this.log('no Jev: the send word decides');
    await this.phraseTaken(end, l, quiet);
  }

  /**
   * True once you've been quiet for need ms and the live text still ends with the phrase. False
   * when you went on, the call stopped listening, or sound went on for PHRASE_WAIT_MS (left to
   * your next pause). Given said (the turn text Jev judged), any word added after it counts as
   * going on, even when the text again ends with the send word ("…hand over once it's done. Over.").
   */
  async quietAfterPhrase(end, l, need, said) {
    const words = end ? this.endWords : this.sendHeard;
    const wentOn = () =>
      HandsFree.endsWith(l.text(), words) == null ||
      (said != null && HandsFree.normalize(this.turnPrefix + ' ' + l.text()) !== HandsFree.normalize(said));
    const until = performance.now() + HandsFreeSession.PHRASE_WAIT_MS;
    this._checkStep = 'pause';
    this.changed();
    while (this.segmenter.silentMs() < need) {
      if (this._state !== State.LISTENING) return false;
      if (wentOn()) {
        this.log('you went on after the phrase: not an ending, the turn goes on');
        return false;
      }
      if (performance.now() > until) {
        // The live text still ends with it, but sound went on: noise counted as speech (the car)
        // looks like this, and so does talking on before its words came. Said on screen, with the
        // levels in the log.
        this.log(
          format(
            'no pause after the phrase in %d ms (sound went on: level %.0f, background %.0f, gate ×%.1f): it\'s left to your next pause',
            HandsFreeSession.PHRASE_WAIT_MS,
            this.meterLevel,
            this.segmenter.background(),
            this.gate,
          ),
        );
        if (!end) this.reason('Heard %1$s, but sound went on after it (noise?): not sent. Pause a moment, or press Send', quote(this.phraseWord));
        return false;
      }
      await sleep(10);
    }
    if (wentOn()) {
      this.log('you went on after the phrase: not an ending, the turn goes on');
      return false;
    }
    return this._state === State.LISTENING;
  }

  /**
   * Takes live transcription's final text for a check. Its words are kept (taken) before anything
   * else happens to them, so a call that ends or an app that stops meanwhile doesn't lose them. Null:
   * it failed, or the call ended (its end takes them).
   * phrase: the send or end words the turn ends with, if it does. audio: the parts the words were
   * said in; null: the parts so far. The stretch going on, and parts that ended while the text was
   * on its way, went with it too: their words would be sent a second time.
   */
  async takeLive(l, phrase, audio) {
    if (this._state === State.ENDED) return null;
    const take = async () => {
      let text;
      const before = this.turnAudio.slice();
      try {
        text = await l.take(HandsFreeSession.TAKE_MS);
        this.textGone();
      } catch (ex) {
        this.liveFailed(message(ex));
        return null;
      }
      if (text === '' || this.discarded) return text;
      this.dropStretch = this.segmenter.mark();
      if (this.dropStretch) this.sounds.goingTaken();
      this.restDue = false;
      if (audio != null && !this.endTook && this.turnAudio.some((p) => !before.includes(p))) {
        this.turnAudio = this.turnAudio.filter((p) => before.includes(p)); // Ended meanwhile: went with it.
        this.turnVersion++;
        this.restDue = true;
      }
      // Without what live transcription had no words for (missedParts).
      this.taken = new Taken(text, phrase, (audio || this.turnAudio).filter((p) => !this.notLive.has(p)), this._state === State.ENDED);
      this.keepSounds();
      return text;
    };
    const taking = take();
    this.taking = taking;
    try {
      return await taking;
    } finally {
      if (this.taking === taking) this.taking = null;
    }
  }

  /**
   * Before a message of live words goes: parts of the turn live transcription had no words for, and
   * that couldn't be written down when they ended, are tried once more. Their words start the turn
   * (what live transcription heard came after them). What still can't be written down is left for the
   * call's note, and said: the rest goes without it. Returns how often the turn changed (0 or 1), or
   * -1 once the call ended (its end does this then).
   */
  async missedParts() {
    if (this.endTook) return -1;
    const missed = this.turnAudio.filter((p) => this.notLive.has(p));
    if (missed.length === 0) return 0;
    this._checkStep = 'writing';
    this.changed();
    let failed = '';
    try {
      await this.writeTurn(missed, 'missed by live transcription');
    } catch (ex) {
      failed = message(ex);
    }
    if (this.endTook) return -1;
    const lost = missed.filter((p) => !this.written.has(p));
    const noted = lost.map((p) => this.sounds.leaveForNote(p)).every(Boolean);
    this.turnPrefix = (this.turnPrefix + ' ' + this.partsText(missed)).trim();
    this.turnAudio = this.turnAudio.filter((p) => !missed.includes(p));
    this.turnVersion++;
    this.keepSounds();
    const gone = lost.length ? secondsOf(bytesOf(lost)) : 0;
    this.log(format('%.1f s live transcription had no words for: written down before your message goes', bytesOf(missed) / HandsFree.BYTES_PER_SECOND) + (gone ? ', but ' + gone + ' s couldn\'t be (' + failed + ')' : ''));
    if (gone) {
      this.cue(Cue.FAILED);
      if (noted) this.reason('%1$d s of what you said couldn\'t be written down: the rest goes without it. Its recording comes to your notes after the call', gone);
      else this.reason('%1$d s of what you said couldn\'t be written down: the rest goes without it', gone);
    }
    return 1;
  }

  /** The phrase ends the turn: its final text is taken and sent, or the call ends. */
  async phraseTaken(end, l, quiet) {
    const start = this.clock();
    this.writingSince = start;
    this._checkStep = 'writing';
    this.changed();
    const words = end ? this.endWords : this.sendHeard;
    const text = await this.takeLive(l, words, null);
    if (text == null) return;
    if (this.endTook || (text !== '' && (await this.missedParts()) < 0)) {
      this.log('the call ended while the final text was coming: its end sends your words');
      return;
    }
    const took = this.clock() - start;
    const cut = HandsFree.endsWith(text, words);
    const audio = this.taken ? this.taken.audio : [];
    const prefix = this.turnPrefix;
    const notEnding = cut == null ? format('the final text in %d ms doesn\'t end with the phrase ("%s")', took, tail(text)) : null;
    if (notEnding != null) {
      // Not an ending after all: the turn goes on. What was taken stays in it, as words: its
      // audio no longer needs writing down, nor does the stretch going on, which holds them too.
      this.taken = null;
      this.turnAudio = this.turnAudio.filter((p) => !audio.includes(p));
      this.turnPrefix = (this.turnPrefix + ' ' + text).trim();
      this.turnVersion++;
      this.keepSounds();
      this.log(notEnding + ': not ' + (end ? 'ended' : 'sent') + ', the turn goes on');
      if (!end) this.reason('Heard %1$s, but the final words went on after it: not sent', quote(this.phraseWord));
      return;
    }
    // Its audio went with this message: the stretch going on now is part of it.
    const rest = (prefix + ' ' + cut).trim();
    this._pending = rest;
    this.log(
      format(
        '%s phrase: quiet %d ms after it, final text in %d ms (%d ms after the phrase was heard): "%s"',
        end ? 'end' : 'send',
        quiet,
        took,
        this.clock() - this.keywordAt,
        text,
      ),
    );
    if (end) {
      this.log('end of the call');
      this.reason('Ending the call: you said goodbye');
      this.endedBy = 'end words';
      if (rest !== '') this.send(rest, 'end phrase', audio.length, prefix, this.keywordAt);
      this.end();
      return;
    }
    if (rest === '' || HandsFree.onlySendWords(rest, this.sendWords)) {
      // Nothing but send words ("Over, over") is never a message. The live text was just taken:
      // nothing of it to drop (dropping would lose what you say next).
      if (this.clock() - this.sentAt < 10_000) {
        this.log('the send word came after your message went: nothing more to send');
        this.reason('Send word heard: your message had already gone');
        this.endTurn(false, audio);
      } else {
        this.reason('Only the send word was heard: nothing to send');
        this.giveUpTurn('only the send word', false, audio);
      }
      return;
    }
    this.reason('Heard %1$s: sending', '"' + this.sendWords[0] + '"');
    this.send(rest, 'send phrase', audio.length, prefix, this.keywordAt);
  }

  /**
   * What Jev hears about the end of what you said: the send-word candidate at the very end (as
   * heard: "or" may be "over"), the silence before it (from live transcription's word times) and
   * the quiet since (null: not known yet).
   */
  endingContext(said, quietAfterMs) {
    if (HandsFree.endsWith(said, this.sendHeard) == null) return {};
    const l = this.live;
    const gap = l != null && this.streaming() ? l.gapBeforeLastWord() : null;
    return { candidate: HandsFree.normalize(said).split(' ').pop(), pauseBeforeMs: gap, quietAfterMs };
  }

  /** A question to Jev on its way (in the background): its answer, or why there is none. */
  ask(said, context = {}) {
    const session = this;
    if (context.candidate)
      this.log(
        format(
          'asking Jev about "%s" at the end (%s silence before it)',
          context.candidate,
          context.pauseBeforeMs == null ? 'unknown' : Math.round(context.pauseBeforeMs) + ' ms',
        ),
      );
    const asked = {
      said,
      answer: null,
      started: this.clock(),
      answered: 0,
      failed: 'no judge',
      cancelled: false,
      /** Waits for the answer (at most phraseJudgeMs); null when there's none (see failed). */
      async verdict() {
        if (this.answer == null) return null;
        if (this.cancelled) {
          this.failed = 'cancelled';
          return null;
        }
        try {
          return await withTimeout(this.answer, HandsFreeSession.phraseJudgeMs);
        } catch (ex) {
          if (ex instanceof TimeoutError) this.failed = 'no answer in ' + HandsFreeSession.phraseJudgeMs + ' ms';
          else this.failed = message(ex);
        }
        return null;
      },
      ms() {
        return (this.answered === 0 ? session.clock() : this.answered) - this.started;
      },
      /** Its answer is no longer wanted (Java cancels the future; here it's only let go). */
      cancel() {
        this.cancelled = true;
      },
    };
    const j = this.judgeFn();
    if (j != null) {
      if (!this.speechOpen) asked.failed = 'the call ended';
      else {
        asked.answer = (async () => {
          try {
            return await j(said, context);
          } finally {
            asked.answered = session.clock();
          }
        })();
        asked.answer.catch(() => {}); // Seen by verdict(), if it's still wanted.
      }
    }
    return asked;
  }

  /** The judge as a function, or null. */
  judgeFn() {
    const j = this.judge;
    if (j == null) return null;
    return typeof j === 'function' ? j : (said, context) => j.judge(said, context);
  }

  /** Logs Jev's answer: what it chose, how sure it is, what it cost. */
  logVerdict(on, ms, v) {
    this.log(
      format(
        'Jev%s in %d ms%s: %s (done %.2f, end the call %.2f)',
        on === '' ? '' : ' ' + on,
        ms,
        v.cost == null ? '' : ', $' + plain(Number(v.cost)),
        v.choice,
        v.send,
        v.end,
      ),
    );
  }

  /** Whether a turn's text ends with the send word said twice or more in a row. */
  repeatedSend(text) {
    // Exact send words only: a mishearing ("…the tickets by post or") always goes to Jev.
    return HandsFree.endings(text, this.sendWords) >= 2;
  }

  /** Says why your turn wasn't sent, from Jev's answer. */
  notDone(v) {
    const pct = Math.round(100 * v.send);
    switch (v.choice) {
      case 'unfinished':
        this.reason('Not sent: you seem mid-sentence (%1$d%% done)', pct);
        break;
      case 'more':
        this.reason('Not sent: you seem to have more to say (%1$d%% done)', pct);
        break;
      default:
        this.reason('Not sent: not clearly done yet (%1$d%%)', pct);
    }
  }

  /**
   * The stretch with a send phrase went on after it and has ended: what live transcription heard
   * of it since then is your turn's (its audio went with the message, so the live text is all
   * there is of it). Taken into the turn as words; a pause check follows.
   */
  async takeRest() {
    const l = this.live;
    if (!this.streaming() || this._state !== State.LISTENING || l.text() === '') return;
    const text = await this.takeLive(l, null, null);
    if (text == null || text === '' || this.endTook) return; // The call ended meanwhile: its end sends them.
    if (this.taken) this.turnAudio = this.turnAudio.filter((p) => !this.taken.audio.includes(p)); // Said since, in the same words.
    this.taken = null;
    this.turnPrefix = (this.turnPrefix + ' ' + text).trim();
    this.turnVersion++;
    this.keepSounds();
    this.takenByYou = true;
    this.log('words after the phrase, in the same stretch: they\'re your turn\'s ("' + tail(text) + '")');
  }

  /** Live words came after a part had none and couldn't be written down. No sound since: they stand for it. */
  lateWords() {
    const late = this.lateFor.filter((p) => this.notLive.has(p));
    this.lateFor = [];
    if (late.length === 0 || this.segmenter.sounds !== this.lateAt) return;
    for (const p of late) this.notLive.delete(p);
    this.log('live words came late for a part that couldn\'t be written down: they stand for it');
  }

  /** The live text's final version for sending (prefix before it), or what was checked if that fails. */
  async finalLive(checked, prefix, audio, ending) {
    const start = this.clock();
    const text = await this.takeLive(this.live, ending, audio);
    if (text == null) return checked;
    const t = (prefix + ' ' + text).trim();
    this.log(format('final live text in %d ms', this.clock() - start));
    return t === '' ? checked : t;
  }

  /** A turn sent from its audio: what live transcription has of it is dropped. */
  forgetLive() {
    const l = this.live;
    if (l != null && l.working()) this.forget(l);
  }

  /** This turn is written down from its audio (live transcription may miss words of it). */
  writeTurnDown(why) {
    if (this.batchTurn) return;
    this.batchTurn = true;
    this.log('this turn is written down from its audio: live transcription ' + why);
  }

  /**
   * Live transcription lost its connection and connects again (StreamingSpeech.retry): said on
   * screen; the turn going on may miss words it had in flight, so it's written down from its audio.
   */
  liveDropped(why) {
    this.log('live transcription lost its connection (' + why + '): connecting again');
    // At once, not behind a catch-up being written down (that one then keeps catching up rather
    // than saying it's back).
    const handled = this.catchUpAgain();
    // On the work queue, between checks: the turn going on is kept and caught up once it's back.
    // Every loss is told (also a second one soon after): each may cost words.
    const say = () => {
      this.reason('Live transcription lost its connection (%1$s): connecting again', why);
      // takenByYou too: a stretch that just ended may not be a part yet.
      if (this.takenByYou || this.hasTurn() || this.segmenter.candidate() || this._pending !== '') {
        if (handled) {
          // Taken back above.
        } else if (this.catchUp) this.catchUpAgain();
        else this.startCatchUp('lost its connection');
      } else if (this.clock() - this.dropCuedAt >= HandsFreeSession.DROP_CUE_MS) {
        this.dropCuedAt = this.clock();
        if (!this.offline) this.cue(Cue.FAILED);
      }
    };
    this.execute(say, say);
  }

  /**
   * Live transcription missed, or may miss, audio of this turn (see catchUp): the turn is kept,
   * the next connection starts clean, and once it's open the turn so far is written down from its
   * audio. Said with a sound once per catch-up (not when "no internet" was just said and sounded).
   */
  startCatchUp(why, reconnect = true) {
    const l = this.live;
    if (l == null || !l.working() || this._state === State.ENDED || this.catchUp) return;
    this.catchUp = true;
    this.cut = false;
    this.cutParts = 0;
    this.catchUpGen++;
    this.cutPending = false;
    this.catchUpFailed = false;
    this.catchUpFailedSaid = false;
    this.catchUpSince = this.clock();
    // reconnect: ask live transcription for a clean connection (not when one just opened clean:
    // liveOpened). Without it no sound either (nothing was lost to say).
    if (reconnect && typeof l.cleanStart === 'function') l.cleanStart(true);
    this.log('live transcription ' + why + ': your turn is kept; once it\'s connected again, what you said so far is written down from its audio and live text goes on after it; nothing is sent or decided before that');
    if (reconnect) {
      this.reason('What you say is kept: it\'s written down once live transcription is back');
      if (!this.offline) this.cue(Cue.FAILED);
    }
    this.changed();
  }

  /** Your turn is kept for live transcription (a catch-up is pending). */
  catchingUp() {
    return this.catchUp;
  }

  /** The catch-up is over (done, or the turn went or ended): live text counts again. */
  resetCatchUp() {
    if (!this.catchUp) return;
    this.catchUp = false;
    this.cut = false;
    this.cutParts = 0;
    this.cutPending = false;
    const l = this.live;
    if (l != null && typeof l.cleanStart === 'function') l.cleanStart(false);
  }

  /**
   * Lost again during a catch-up: a cut not written down yet is taken back (the connection it was
   * made for is gone), and the next connection starts clean again.
   */
  catchUpAgain() {
    if (!this.catchUp) return false;
    const again = this.cut;
    if (this.cut) this.log('live transcription lost its connection again during the catch-up: written down once it\'s back');
    this.cut = false;
    this.cutParts = 0;
    this.catchUpGen++;
    this.cutPending = false;
    const l = this.live;
    if (l != null && typeof l.cleanStart === 'function') l.cleanStart(true);
    if (again && !this.offline) this.cue(Cue.FAILED); // It was back: lost again is told with the sound too.
    return true;
  }

  /**
   * Live transcription opened a clean connection (cleanStart): the turn is cut at the next frame
   * (cutTurn), so what you said before is written down from its audio and what you say from now
   * on is live text.
   */
  liveOpened() {
    if (!this.catchUp && this._state !== State.ENDED && (this.takenByYou || this.hasTurn() || this.segmenter.candidate())) {
      // A clean connection while you're talking (asked for after a Send while it was away): what
      // you said before it opened is in no live text; it's written down from its audio too.
      this.startCatchUp('opened while you were talking', false);
    }
    if (!this.catchUp || this._state === State.ENDED) {
      const l = this.live;
      if (l != null && typeof l.cutHere === 'function') l.cutHere(); // Nothing to catch up (any more): its audio goes out from now.
      return;
    }
    this.log('live transcription is connected again: your turn is cut here; what you said before is written down from its audio');
    this.cutGen = this.catchUpGen;
    this.cutPendingSince = this.clock();
    this.cutQuietFrames = 0;
    this.cutPending = true;
  }

  /** Before a frame goes anywhere: the stretch going on ends here (segment() marks the cut), or the cut is now. */
  cutTurn() {
    this.cutPending = false;
    const l = this.live;
    if (l != null && typeof l.cutHere === 'function') l.cutHere(); // From this frame on, live transcription hears it.
    if (!this.catchUp || this.cut || this._state === State.ENDED) return;
    if (this._state === State.LISTENING && this.segmenter.candidate()) {
      this.cutting = true;
      this.segmenter.flush(true);
      if (!this.cutting) return; // segment() took it and marked the cut.
      this.cutting = false; // Nothing came of it (a click): the cut is here all the same.
    }
    this.markCut();
  }

  /** The turn's parts so far lie before the cut: they're written down (catchUpNow). */
  markCut() {
    if (!this.catchUp || this.cutGen !== this.catchUpGen) return; // Lost again since: the next connection cuts.
    this.cutParts = this.turnAudio.length;
    this.cut = true;
    this.check('catch-up');
  }

  /**
   * On the work queue: the parts before the cut are written down and become the turn's words
   * (turnPrefix), live text goes on after them. A send word said while live transcription was
   * away is judged now (Jev, as at a send word); without one your turn goes on. Writing down
   * failing keeps everything: tried again at your next pause, and Send sends it.
   */
  async catchUpNow() {
    if (!this.catchUp || !this.cut || this._state === State.ENDED) return;
    if (this.offline) {
      this.log('catch-up waits: no internet connection (it goes once the connection is back)');
      return;
    }
    const gen = this.catchUpGen;
    const audio = this.turnAudio.slice(0, Math.min(this.cutParts, this.turnAudio.length));
    const seconds = bytesOf(audio) / HandsFree.BYTES_PER_SECOND;
    const start = this.clock();
    this.catchUpTriedAt = start;
    let text = '';
    if (audio.length) {
      this.writingSince = start;
      this._checkStep = 'writing';
      this.changed();
      try {
        // In batches of up to CATCH_UP_BATCH_S at the parts' edges (after a long outage one request
        // would be huge): each batch written stays written, also when a later one fails.
        text = (await this.writeTurn(audio, 'catch-up', HandsFreeSession.CATCH_UP_BATCH_S)).text;
      } catch (ex) {
        this.log(format('catch-up: %.1f s of your turn couldn\'t be written down (%s): kept; tried again at your next pause or in %d s, Send sends it', seconds, message(ex), HandsFreeSession.CATCH_UP_RETRY_MS / 1000));
        this.catchUpFailed = true;
        if (!this.catchUpFailedSaid) {
          // Said once with a sound; each try is in the log.
          this.catchUpFailedSaid = true;
          this.reason('Couldn\'t write down what you said while live transcription was away (%1$s): kept; tried again shortly, or press Send', message(ex));
          this.cue(Cue.FAILED);
        }
        this.changed();
        return;
      }
    }
    if (this._state === State.ENDED) return; // The call's end sends it (end()).
    // Only appended to since (a send or the end would have ended the catch-up): the same parts.
    let n = 0;
    while (n < audio.length && n < this.turnAudio.length && this.turnAudio[n] === audio[n]) n++;
    if (!this.catchUp || n !== audio.length) {
      this.log('catch-up: your turn changed meanwhile (it went or ended): nothing more to do');
      return;
    }
    this.turnAudio = this.turnAudio.slice(n);
    this.turnPrefix = (this.turnPrefix + ' ' + text).trim();
    this.turnVersion++;
    this.keepSounds();
    const lostAgain = gen !== this.catchUpGen;
    // A newer cut counted these parts too: they're written down now.
    this.cutParts = Math.max(0, this.cutParts - n);
    if (!lostAgain) {
      // Over, in one step with the check (a loss right after starts a new one).
      this.catchUp = false;
      this.cut = false;
      this.cutParts = 0;
    }
    if (lostAgain) {
      // Lost again while it was written down: what was written stays in your turn; the rest is
      // written down once the next connection is open (the catch-up goes on).
      this.log(format('catch-up: %.1f s written down ("%s"), but live transcription lost its connection again meanwhile: the rest is written down once it\'s back', seconds, tail(text)));
      this.catchUpFailed = false;
      this.changed();
      if (this.cut) this.check('catch-up'); // Already connected again and cut: the rest now.
      return;
    }
    this.cutPending = false;
    const lc = this.live;
    if (lc != null && typeof lc.cleanStart === 'function') lc.cleanStart(false);
    this.keptOffline = false;
    this.catchUpFailed = false;
    this.log(format('catch-up: %.1f s from before live transcription was back written down in %d ms ("%s"); live text goes on after it', seconds, this.clock() - start, tail(text)));
    if (seconds < 0.5) this.reason('Live transcription is back');
    else if (text === '') this.reason('Live transcription is back: no words in the %1$.0f s it missed', seconds);
    else {
      this.reason('Live transcription is back: %1$.0f s of what you said was written down', seconds);
      this.cue(Cue.HEARD);
    }
    this.changed();
    // What live text heard since the cut counts now (a send word at its end acts); without any,
    // a send word at the end of what was written down is judged (a pause check does just that).
    const l = this.live;
    const t = l == null ? '' : l.text();
    if (t !== '') this.liveText(t);
    else if (this.segmenter.candidate()) {
      // You're talking right now: a send word at the end of what was written down waits for your
      // next pause, as any send word waits for the quiet after it (you may be taking it back).
      this.log('catch-up: you\'re talking: what was written down is judged at your next pause');
      this.judgeAfterStretch = true;
      this._pending = this.turnPrefix; // Shown now; live text adds to it as it comes.
      this.changed();
    } else this.check('pause');
  }

  /**
   * The internet connection went or came back. Said plainly, on screen and aloud, not just as "No
   * live text". Offline, what you say is kept, not written down; once it's back your kept words are
   * checked (sent with Send pressed meanwhile), and live transcription opens again when you speak.
   */
  connection(online) {
    if (online === !this.offline || this._state === State.ENDED) return;
    this.offline = !online;
    this.log(online ? 'internet connection back' : 'no internet connection: what you say is kept until it\'s back');
    this.reason(online ? 'Internet connection back' : 'No internet connection: what you say is kept, and goes once it\'s back');
    if (!online) this.cue(Cue.FAILED);
    this.notice(online ? tr('Connection is back.') : tr('No internet connection.'));
    this.changed();
    if (!online) {
      // Your turn going on: kept, and caught up once live transcription is back (not at a pause).
      if (this.takenByYou || this.hasTurn() || this.segmenter.candidate() || this._pending !== '')
        this.execute(() => this.startCatchUp('had no internet connection'), null);
      return;
    }
    if (this.sendWhenOnline) {
      this.sendWhenOnline = false;
      this.check('button');
    } else if (this.catchUp) {
      // Written down once live transcription is connected again (liveOpened); asked to try now.
      if (this.cut) this.check('catch-up');
      else if (this.live != null) this.live.speech();
    } else if (this.turnAudio.length > 0) this.check('pause');
  }

  /**
   * Says a short notice aloud, only when it can't talk over you (P1): not while the floor is yours
   * or words of yours wait to be sent; then it's on screen only (reason()). A failure is logged.
   */
  notice(text) {
    if (this.floor() === Floor.YOU || this._pending !== '' || this.turnAudio.length > 0) {
      this.log('not said aloud, you\'re talking: ' + text);
      return;
    }
    this.cueUntil = this.clock() + HandsFreeSession.NOTICE_MS; // Its echo isn't your speech.
    try {
      this.say(text, (why) => this.log('couldn\'t say "' + text + '" aloud: ' + why));
    } catch (ex) {
      this.log('couldn\'t say "' + text + '" aloud: ' + ex.message);
    }
  }

  /**
   * Live transcription couldn't give this turn's text. Still working (a stalled connection it
   * opens again): only this turn is written down from its audio. Else it stopped working: said
   * once, and from now on your words are written down.
   */
  liveFailed(why) {
    const l = this.live;
    if (l != null && l.working()) {
      this.writeTurnDown('couldn\'t give this turn\'s text');
      this.log('live transcription couldn\'t give this turn\'s text (' + why + '): it\'s written down from its audio');
      const turn = () => this.reason('Live transcription couldn\'t give this turn\'s text (%1$s): it\'s written down from its audio', why);
      this.execute(turn, turn);
      return;
    }
    // It won't come back (the provider refused it): a turn kept for it is written down from its
    // audio at your next pause, as every turn from now on.
    const fallBack = () => {
      if (!this.catchUp) return;
      this.resetCatchUp();
      this.writeTurnDown('failed while your turn was kept for it');
      // Written down from its audio now; a send word in it is judged, nothing else.
      this.check('pause');
    };
    this.execute(fallBack, fallBack);
    if (this.liveFailedSaid) return;
    this.liveFailedSaid = true;
    this.log('live transcription failed (' + why + '): your words are written down from their audio from now on');
    // On the work queue (it's heard from the connection): before the next check of your turn.
    const say = () => {
      this.cue(Cue.FAILED);
      this.reason('Live transcription failed (%1$s): your words are written down instead', why);
    };
    this.execute(say, say);
  }

  /** Did the turn change (a new part) or are you talking again, since the check began? */
  stale(version) {
    if (this.turnVersion !== version) return true;
    return this.talking();
  }

  /**
   * A sound you may be making is going on. Not while a reply plays: what the segmenter has then
   * hasn't stopped it, so it isn't you (yet).
   */
  talking() {
    return this._state !== State.READING && this.segmenter.candidate();
  }

  /**
   * At a longer pause: a pause alone never sends or ends anything, you may only be thinking. Only
   * when your words end with a send or end word (live transcription missed it, or Jev wasn't sure
   * enough when you said it) is the judge asked whether it was meant, and it acts: sends, ends the
   * call, or listens on. Without a judge the words decide.
   */
  async decide(text, parts, prefix, version, viaLive, finalText) {
    this.checkAt = 'decide (Jev, then the final text)';
    const ended = HandsFree.endsWith(text, this.endWords);
    const over = HandsFree.endsWith(text, this.sendHeard);
    if (ended == null && over == null) {
      this.log('pause without a send word: your turn goes on');
      this.reason('Not sent: no %1$s yet', this.sendWords.length === 0 ? 'send word' : '"' + this.sendWords[0] + '"');
      return;
    }
    let v = null;
    const start = this.clock();
    let failed = null;
    this._checkStep = 'asking';
    this.changed();
    // The send word said twice or more in a row at the end: it goes, Jev isn't asked.
    const repeated = this.repeatedSend(text);
    const j = this.judgeFn();
    if (j != null && !repeated) {
      try {
        v = await j(text, this.endingContext(text, this.segmenter.silentMs()));
      } catch (ex) {
        failed = message(ex);
      }
    }
    const ms = this.clock() - start;
    if (repeated) this.log('the send word said again and again: sent without asking Jev');
    if (v != null) this.logVerdict('', ms, v);
    else if (failed != null) this.log('Jev failed after ' + ms + ' ms (' + failed + '): not sent, nothing ended');
    if (this._state === State.ENDED) return; // The call's end sent it.
    if (this.stale(version)) {
      this.log('you went on talking: checked again at your next pause');
      return;
    }
    // Only Jev's clear answer sends or ends; the words decide only without Jev at all. Said
    // twice, the send word goes.
    const noJev = this.judge == null;
    const end = ended != null && (v != null ? v.end >= HandsFreeSession.END_AT : noJev);
    const done =
      repeated ||
      (over != null && (v != null ? v.send >= HandsFreeSession.PHRASE_SEND_AT : noJev && HandsFree.normalize(text) !== this.heldPhrase));
    if (failed != null)
      this.reason(
        'Couldn\'t ask whether you\'re done (%1$s): not sent; say %2$s or press Send',
        failed,
        this.sendWords.length === 0 ? 'Send' : '"' + this.sendWords[0] + '"',
      );
    if (end) {
      this.log('end of the call');
      this.reason('Ending the call: you said goodbye');
      this.endedBy = 'end words';
      const sent = await finalText(text, this.endWords);
      const cut = HandsFree.endsWith(sent, this.endWords);
      const rest = cut != null ? cut : ended != null && sent === text ? ended : sent;
      if (rest !== '') this.send(rest, 'end phrase', parts, prefix, this.quietAt);
      this.end();
      return;
    }
    if (done) {
      // What goes is the whole pass's text: it decides what's left once the send word is off.
      const sent = await finalText(text, this.sendHeard);
      if (this.endTook) return; // The call ended meanwhile: its end sends it.
      const cut = HandsFree.endsWith(sent, this.sendHeard);
      const kept = sent === text ? (over != null ? over : text) : cut != null ? cut : sent;
      const rest = HandsFree.onlySendWords(kept, this.sendWords) ? '' : kept; // "Over, over": never a message.
      if (this.stale(version)) {
        // You went on while it was written down whole: checked at your next pause.
        // Only a text taken from live transcription starts the rest of the turn; one written down
        // from audio stays as parts (its live text was dropped: what you said since would be lost).
        if (viaLive) {
          // Taken from live transcription: it starts the rest of the turn.
          this.turnAudio.splice(0, Math.min(parts, this.turnAudio.length));
          this.taken = null;
          this.turnPrefix = sent;
          this.turnVersion++;
          this.keepSounds();
        }
        this.log('you went on talking: checked again at your next pause');
        return;
      }
      // The live text was taken (or dropped) for the final text already: nothing more to drop.
      if (rest === '' && this.clock() - this.sentAt < 10_000) {
        // "Over" just after Send.
        this.log('the send word came after your message went: nothing more to send');
        this.reason('Send word heard: your message had already gone');
        this.endTurn(false, this.turnAudio.slice(0, parts));
        return;
      }
      if (rest === '') {
        // Only "over".
        this.reason('Only the send word was heard: nothing to send');
        this.giveUpTurn('only the send word', false, this.turnAudio.slice(0, parts));
        return;
      }
      this.reason('Heard %1$s: sending', '"' + this.sendWords[0] + '"');
      this.send(rest, 'send word at a pause', parts, prefix, this.quietAt);
      return;
    }
    if (v != null) this.notDone(v);
    // Not sent: your words still hold the turn; a reply waiting is dropped (readNext) if they are
    // words of yours, never played into what you are saying.
    if (this._held.length > 0) this.log('not sent: your words hold the turn');
    this.changed();
  }

  /** How long the current check (writing down, Jev) has been running, 0 when none is. */
  writingMs() {
    const since = this.writingSince;
    return since === 0 || this.transcribing === 0 ? 0 : Math.max(0, this.clock() - since);
  }

  /**
   * Your turn is over without a message, quietly (nothing was lost). checked: its parts that come to
   * nothing; one that was added meanwhile starts your next turn. forget drops what live
   * transcription has of the turn. Not when its text was just taken: a drop then would catch what
   * you say next ("Over. Print it.").
   */
  endTurn(forget, checked) {
    if (this.endTook) return; // The call ended meanwhile: the turn is its end's.
    this.taken = null;
    this._pending = '';
    this.speechSinceWords = 0; // The sound without words was this turn's.
    this.batchTurn = false;
    this.stallCleared = false;
    this.keptOffline = false;
    this.heldPhrase = '';
    if (forget) this.forgetLive();
    this.sendAfterFlush = false;
    this.sendPressed = false;
    const were = this.turnAudio.length;
    this.turnAudio = this.turnAudio.filter((s) => !checked.includes(s)); // By identity.
    const more = this.turnAudio.length > 0; // More of yours came meanwhile.
    let missed = false; // Live transcription was away for it.
    if (more && this.catchUp) {
      if (this.cut) this.cutParts = Math.max(0, this.cutParts - (were - this.turnAudio.length));
      missed = !this.cut || this.cutParts > 0;
    }
    for (const s of checked) this.written.delete(s);
    this.whole = null;
    this.turnPrefix = '';
    this.carried = null;
    this.turnVersion++;
    this.takenByYou = more;
    this.newTurn = more; // Came to nothing: the next words start a new turn, or have already.
    this.keepSounds();
    if (more) this.log('a part came meanwhile: it starts your next turn');
    if (!missed) this.resetCatchUp();
    else if (this.cut) this.check('catch-up');
    this.changed();
  }

  /** Your turn came to nothing: the floor opens for the next reply. */
  giveUpTurn(why, forget, checked) {
    this.log('your turn ended without a message (' + why + ')');
    this.endTurn(forget, checked);
  }

  /**
   * Your message goes, with a note for each reply that couldn't be played. Replies waiting for
   * an earlier message are dropped with it (handOff); one for this message plays once it's there.
   * ended: when your turn ended (Send, the send word, or your voice before the pause).
   */
  send(text, why, parts, prefix, ended = 0) {
    if (this._state === State.ENDED) {
      // Ended meanwhile: nothing of the turn is changed, the end has it.
      this.log('the call ended meanwhile: its end sends your words, not this check');
      return;
    }
    this.sendAfterFlush = false;
    this.sendPressed = false;
    this.batchTurn = false;
    // Sent while live transcription is still away: what you say next is kept for it too.
    const away = this.catchUp && !this.cut;
    this.stallCleared = false;
    this.keptOffline = false;
    if (text.trim() === '') {
      this.resetCatchUp();
      this.reason('Nothing to send: no words were written down');
      this.giveUpTurn('empty', true, this.turnAudio.slice(0, parts));
      return;
    }
    // The turn is over: the parts written down go; what you said since starts your next turn.
    // Taken with the handover: the call's end can't send them a second time.
    let more = false;
    let rest = false; // Cut meanwhile with parts after these before it.
    let wait = null;
    const h = this.handOff(false, () => {
      wait = this.waiting(ended, this.turnPrefix === prefix);
      this.turnAudio.splice(0, Math.min(parts, this.turnAudio.length));
      this.taken = null;
      if (this.turnPrefix === prefix) this.turnPrefix = '';
      this.turnVersion++;
      this.goingTexts.push(text);
      this.keepSounds();
      more = this.turnAudio.length !== 0 || this.turnPrefix !== '';
      if (this.catchUp && this.cut) {
        // Connected again while this was written down.
        this.cutParts = Math.max(0, this.cutParts - parts);
        rest = this.cutParts > 0;
      }
      if (more) this.newTurn = true; // You went on talking: that's your next turn already.
    });
    if (h == null) return;
    this.letGo();
    this._pending = '';
    this.speechSinceWords = 0;
    this.takenByYou = more;
    if (rest) {
      // What you said after these, before live transcription was back, is in no live text: it's
      // written down from its audio now (the catch-up goes on for it).
      this.takenByYou = true;
      this.log('sent while live transcription connected again: what you said after it, before then, is written down from its audio');
      this.check('catch-up');
    } else if (away && (more || this.segmenter.candidate())) {
      // Still away and you're talking on: the catch-up goes on for your next turn (no new sound).
      this.takenByYou = true;
      this.log('sent while live transcription is still connecting again: what you say next is kept for it');
    } else {
      this.resetCatchUp();
      const l = this.live;
      if (away && l != null && typeof l.reconnecting === 'function' && l.reconnecting() && typeof l.cleanStart === 'function') l.cleanStart(true); // Your next turn starts kept (startTurn).
    }
    this.heldPhrase = '';
    this.outgoing++;
    this.sentAt = this.clock();
    this.changed();
    const queued = this.clock();
    const delivery = () => void this.deliver(text, why, h, queued, wait); // The next one doesn't wait for it to arrive.
    // The call ended with this message (an end phrase): it still goes.
    if (!this.outbox.execute(delivery)) delivery();
  }

  /**
   * Hands a message over: numbers it, registers its request ID (a reply to it is ours from now on,
   * also before it arrived), and claims the replies not heard that no message on its way tells of. Null once the
   * call ended, unless last (your last words, after the end). consume takes the message's words
   * from your turn, at once with the handover. Returns { number, request, missed }.
   */
  handOff(last, consume = () => {}) {
    if (this._state === State.ENDED && !last) return null;
    this.newTurn = false; // Your turn went; consume says if you went on meanwhile.
    this.handedAt = this.clock();
    consume();
    const number = ++this.handedOff;
    this.onTheWay.add(number);
    const request = typeof this.sender.newRequest === 'function' ? this.sender.newRequest() : requestId();
    this.requests.push(request);
    this.requestNumber.set(request, number);
    // Replies still waiting answer an earlier message: dropped now, and this message says so.
    this._held = this._held.filter((w) => {
      if (w.answers >= number) return true;
      w.dropped = true;
      this.letGoList.push(w);
      this.heardOf(w, '');
      return false;
    });
    const missed = [];
    for (const m of this._unheard)
      if (m.claimedBy === 0) {
        m.claimedBy = number;
        missed.push({ n: m.n, upTo: m.upTo });
      }
    return { number, request, missed };
  }

  /**
   * How long a message's words wait: { from, tries }. With takes, the words at the turn's start go
   * with it, so also those of failed messages (carried).
   */
  waiting(ended, takes = true) {
    const own = { from: ended > 0 ? ended : this.clock(), tries: 1 };
    const c = this.carried;
    if (!takes || c == null) return own;
    this.carried = null;
    return { from: Math.min(c.from, own.from), tries: c.tries + 1 };
  }

  /** Lets go of the replies the last handover dropped, and says so. */
  letGo() {
    const dropped = this.letGoList;
    this.letGoList = [];
    if (dropped.length === 0) return;
    for (const w of dropped) {
      this.speakerDrop(w.prepared); // Let go when it comes, if it's still fetched.
      this.log('reply to ' + w.request + ' dropped unplayed (' + w.text.length + ' characters): your new message went; it says it didn\'t play');
    }
    if (dropped.length === 1) this.reason('A reply wasn\'t played: your new message went. It says so');
    else this.reason('%1$d replies weren\'t played: your new message went. It says so', dropped.length);
    this.changed();
  }

  /** The replies message number told of are free again: for the next message or the call's end. */
  unclaim(number) {
    for (const m of this._unheard) if (m.claimedBy === number) m.claimedBy = 0;
  }

  /**
   * Hands a message to the sender (at once: what comes behind it goes behind it) and sees to what
   * becomes of it. True once it arrived, or its words are in a note; false when it didn't: its words
   * are your turn again.
   */
  async deliver(text, why, h, queued, wait) {
    const start = this.clock();
    const { number, request } = h;
    const kept = () => {
      this.keptBySender.add(number);
      this.notGoing(text);
      this.keepSounds();
    };
    try {
      await this.sender.send(text.trim(), request, wait, { missed: h.missed, kept });
      const done = this.clock();
      const old = [];
      if (!this.answeredEarly.delete(request)) this.working.set(request, done);
      this._unheard = this._unheard.filter((m) => m.claimedBy !== number);
      this.onTheWay.delete(number);
      this.latestSent = Math.max(this.latestSent, number);
      // Replies waiting that are for an earlier turn (answering an older message, or you're
      // talking again): never played; your next message, or the call's end, says so.
      this._held = this._held.filter((w) => {
        if (!this.outdated(w)) return true;
        w.dropped = true;
        old.push(w);
        this.heardOf(w, '');
        return false;
      });
      for (const w of old) {
        this.speakerDrop(w.prepared); // Its voice no longer fetched on (let go when it comes).
        this.log('reply to ' + w.request + ' dropped unplayed (' + w.text.length + ' characters): it was waiting when your newer message ' + request + ' went; your next message says it didn\'t play');
      }
      if (old.length === 1) this.reason('A reply wasn\'t played: you\'ve said more since. Your next message says so');
      else if (old.length > 1) this.reason('%1$d replies weren\'t played: you\'ve said more since. Your next message says so', old.length);
      this._sent++;
      this.sentAt = done;
      this.deliveredAt = done;
      this._status = 'sent (' + why + ')';
      this._error = '';
      this.log(
        format(
          'sent %s (%s, %d characters; took %d ms, waited %d ms%s)',
          request,
          why,
          text.length,
          done - start,
          start - queued,
          why === 'send phrase' || why === 'end phrase' ? '; ' + (done - this.keywordAt) + ' ms after the phrase was heard' : '',
        ),
      );
      this.cue(Cue.SENT);
      switch (why) {
        case 'send word at a pause':
        case 'send phrase':
          this.reason('Sent ✓');
          break;
        case 'end phrase':
        case 'end of the call':
          this.reason('Sent ✓ before the call ended');
          break;
        default:
          this.reason('Sent ✓ by the Send button');
      }
      if (!this.keptBySender.has(number)) kept();
      return true;
    } catch (ex) {
      const m = message(ex);
      this.onTheWay.delete(number);
      this.unclaim(number); // For the next message, or the call's end.
      // Its request stays ours: nobody got it, so no reply to it comes.
      if (!this.keptBySender.has(number)) this.notGoing(text);
      this._status = 'not sent: ' + m;
      this._error = 'Not sent: ' + m;
      this.log(format('not sent (%s) after %d ms: %s', why, this.clock() - start, m));
      this.cue(Cue.FAILED);
      if (ex && ex.withdrawn) {
        this.keepSounds();
        this.reason('Not sent: %1$s. Your words are in your notes', m);
        return true;
      }
      // Kept, before whatever you said since, so the next check or Send tries again.
      this.turnPrefix = (text + ' ' + this.turnPrefix).trim();
      this.keepSounds();
      const c = this.carried;
      this.carried = c == null ? wait : { from: Math.min(c.from, wait.from), tries: c.tries + wait.tries };
      this.turnVersion++;
      this._pending = this._pending === '' ? text : text + ' ' + this._pending;
      this.takenByYou = true;
      this.reason('Not sent: %1$s. Your words are kept; send again', m);
      // After the call's end settled (a message still on its way then failed): its words go now.
      if (this._state === State.ENDED && this.settled && !this.leftoverRunning) {
        this.log('a message failed after the call\'s end: its words are sent now');
        setImmediate(() => this.sendLeftover(this.clock() + 20_000).catch((e) => this.log('internal error: ' + message(e))));
      }
      return false;
    } finally {
      this.keptBySender.delete(number);
      this.outgoing--;
      this.changed();
      this.readNext();
    }
  }

  /**
   * After the end: waits (at most ms) until every message of the call, your last words too, is
   * handed over: the call's end goes behind them. Resolves false if they weren't (or the call
   * hasn't ended).
   */
  async awaitHandedOver(ms) {
    const until = Date.now() + ms;
    for (;;) {
      if (this.outbox.terminated()) return true;
      if (Date.now() >= until) return false;
      await sleep(Math.min(5, Math.max(0, until - Date.now())));
    }
  }
}

Object.assign(HandsFreeSession, {
  State,
  Phase,
  Floor,
  Live,
  Cue,
  Hearing,
  /**
   * With live transcription, this much of your speech (as the segmenter counts it) with no words
   * coming back says so on screen: it isn't working, or what counts as speech is noise.
   */
  NO_WORDS_MS: 5000,
  /** The live line says it hears you while your voice stopped less than this long ago. */
  HEARING_MS: 700,
  /** How fast the meter falls back after a loud frame (each 20 ms frame: half in about 130 ms). */
  METER_FALL: 0.9,
  /** How many of the last words the call bar shows. */
  HEARD_WORDS: 8,
  /** How long the screen says Sent ✓ after a message went. */
  SENT_SHOWN_MS: 3000,
  /** While a sound plays (and a moment after) the microphone can't start your speech with it. */
  CUE_MS: 300,
  /** About how long a spoken notice ("No internet connection.") plays: its echo isn't your speech. */
  NOTICE_MS: 2000,
  /** A piece of the same answer that starts this soon after the one before gets no sound of its own. */
  PIECE_MS: 5000,
  /** How many reasons the screen keeps. */
  REASONS: 8,
  /** A message counts as being worked on until its answer is complete, or this long. */
  WORKING_MS: 10 * 60_000,
  /** After a reply is read the microphone stays off this long, so its last word isn't caught. */
  TAIL_MS: 800,
  /**
   * A reply's audio has to start this soon after the floor is taken, and end this long after its
   * own length, or the reading is given up and listening resumes.
   */
  START_MS: 6000,
  OVERRUN_MS: 3000,
  /**
   * Past its length a reply keeps playing as long as the voice says audio is coming out; only one
   * that stalls, or plays this long in all, is given up.
   */
  READING_CAP_MS: 10 * 60_000,
  /**
   * Over a reply, a sound this long counts as speech (the short-burst rule doesn't apply); its
   * words then decide whether it stops the reply (BARGE_WORDS).
   */
  BARGE_MS: 300,
  /**
   * A sound over a reply only stops it once this many words of yours are heard in it: noise in the
   * room is no interruption. Fillers (um, hmm) and words of the reply around where it's playing
   * (its echo) don't count. With live transcription the words come from it (the microphone goes to
   * it while a sound is going on); without it, the sound is written down every PROBE_MS while it
   * goes on, and once it ends.
   */
  BARGE_WORDS: 2,
  /** How long live text may lag the voice: a reply waits this long at the start of a sound. */
  LIVE_LAG_MS: 3000,
  PROBE_MS: 1500,
  PROBE_TAIL_MS: 4000,
  /** At most this many sounds over one reply are written down to check (it's paid per minute). */
  MAX_PROBES: 20,
  /** Once you hold the floor, a stretch this short still counts ("Over." on its own). */
  SHORT_MS: 200,
  /** The longest a turn's final text from live transcription is waited for (it took 0.1 to 0.4 s). */
  TAKE_MS: 1500,
  /**
   * A send or end phrase is an ending, not a word of the sentence, once you've been quiet this
   * long after it with no word added (and Jev agrees). Said mid-sentence ("…when the two teams hand
   * over", "then we start over") the next words came within a second, also when Jev was sure (up to
   * 0.96); after a real send word they came 6 s or more later (scripts/qa/turn-eval.js and real
   * calls). Without that quiet within PHRASE_WAIT_MS the phrase is left to your next pause. The
   * test fakes' pause is 1 s, so they lower these (test/support/handsfree-fakes.js).
   */
  sendQuietMs: 1500,
  endQuietMs: 1500,
  PHRASE_WAIT_MS: 3000,
  /**
   * A turn of this many seconds of speech with fewer words a second than this in the live text
   * looks stalled (ElevenLabs once stuck on "Mm." for 30 s): it's written down from its audio.
   * Also with no words at all (a live text that stopped bringing words loses none of yours); audio
   * without words then goes back to live text (stallCleared).
   */
  STALL_SECONDS: 4,
  STALL_WORDS_PER_SECOND: 0.3,
  /** The floor open this long with no speech: words the live text has (noise, a TV) are dropped. */
  STRAY_MS: 3000,
  /** A lost connection outside your turn sounds at most once in this long. */
  DROP_CUE_MS: 30_000,
  /** A catch-up whose writing down failed is tried again this long after, while you're quiet. */
  CATCH_UP_RETRY_MS: 10_000,
  /** The longest stretch of kept audio written down in one request at a catch-up. */
  CATCH_UP_BATCH_S: 120,
  /** A turn longer than this (5 minutes) is written down in batches, and not once more as a whole. */
  LONG_TURN_S: 300,
  /** At most this long the cut waits for a gap between your words (below StreamingSpeech.HOLD_MS). */
  CUT_WAIT_MS: 2000,
  /** Quiet frames in a row that make a gap between words for the cut (60 ms). */
  CUT_GAP_FRAMES: 3,
  /** Beyond its own limits (writing down twice, the whole pass, Jev): more than this is stuck. */
  STUCK_EXTRA_MS: 20_000,
  /**
   * At this probability Jev confirms an end word is a goodbye: the call ends. When Jev can't
   * answer nothing is sent or ended (the words decide only without Jev; the send word said twice
   * goes).
   */
  END_AT: 0.8,
  /**
   * A turn ending with a send word (as heard: "or" for "over" too) goes when Jev, told about it and
   * the pauses around it, is at least this sure it was meant to send. Said twice or more in a row
   * ("Over. Over.") it goes without asking Jev. On 99 labelled turns from recorded calls and dictations
   * (scripts/qa/turn-eval.js) 0.6 sent 56 of 62 and misfired on 3 of 37; the earlier rule (send
   * unless under 0.3, exact "over" only) sent 52 and misfired on 4.
   */
  PHRASE_SEND_AT: 0.6,
  /** Writing down took this long: shown as slow. */
  SLOW_WRITING_MS: 4000,
  /**
   * Writing down a turn is given up after this long, plus WRITE_MS_PER_SECOND for each second of
   * its audio, and tried once more (tests change it).
   */
  writeTimeoutMs: 6000,
  /** The time writing down may take grows with the audio: this much per second of it. */
  WRITE_MS_PER_SECOND: 150,
  /** Tries of sendLeftover, leftoverRetryMs apart. */
  LEFTOVER_TRIES: 3,
  leftoverRetryMs: 2000,
  /** A press this soon after a message went is taken as a repeated press for that message. */
  REPRESS_MS: 1500,
  /** How long the call bar and screen say the voice model failed. */
  VOICE_ERROR_MS: 20_000,
  /** How long the call bar says live transcription is off for a missing key. */
  LIVE_OFF_MS: 60_000,
  LIVE_CHECK_MS: 10_000,
  /** A reply that couldn't be played is tried once more before your message notes it. */
  RETRIES: 1,
  /** The longest Jev's answer on a phrase is waited for (Jev gives up after 3 s itself). */
  phraseJudgeMs: 3500,
});

module.exports = { HandsFreeSession, State, Phase, Floor, Live, Cue, Hearing, requestId, plain };
