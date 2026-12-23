'use strict';
// Port of the platform-free part of HandsFreeService.java: one hands-free call. It builds the
// HandsFreeSession and wires it to the pieces the Mac app injects: the microphone, the link, Jev, live transcription, the voice, the sounds, the call log, the notes and the costs.
// The call bar shows snapshot() (onChange says when it changed); the global hotkey calls sendNow().
//
// Left out (Android only), for main/ to give Mac equivalents where they matter:
//  - the foreground service and its notification (with Send now and End actions): the call bar
//    window shows snapshot() instead; liveLabel/shortLabel/canSend are its texts and buttons;
//  - the media session (headset and car button sends): the global hotkey calls sendNow();
//  - the wake lock: powerSaveBlocker('prevent-app-suspension') while a call is on;
//  - CallAudio (communication mode, so echo cancellation takes the replies out of the mic) and
//    AcousticEchoCanceler: the microphone should be captured with echoCancellation on (the
//    renderer's getUserMedia), the microphone source's job; its log line goes through event();
//  - HandsFreePanel (the floating call window, its position from the dictation panel's):
//    the call bar window;
//  - nothing else: the voice's logs and cost lookups are voice.js createSpeaker's, wired here.
//
// Injected (all in the constructor's options):
//   prefs: settings ({ get(key, fallback) }), the Android keys (HandsFree.*).
//   link: the Link (link.js): what you say goes there, what is read aloud comes from there.
//   transcribe: async (wav, { model, hints, signal }) → { text, cost (Number|null) } — the speech
//     model (OpenRouter.transcribe) for turns written down from their audio; signal aborts it.
//   speechModel: the model id for transcribe (Profile.fixedModel()); hintWords: Profile.hintWords().
//   judge: async (said, { sendWords, endWords }) → { choice, send, end, cost } (Jev.turn), or null
//     (no Jev: the send and end words decide). Its cost is counted here (don't also count it
//     through Jev.makeJudge's onCost).
//   createLive: (keyterms, { onText(text), onFailure(why), log(line) }) → a LiveText (e.g. a
//     StreamingSpeech; its changed/onFailure/onDropped/onOpened/events properties are set too if it has them; its
//     choice {model, provider} names it in the log), or { missingKey: 'AssemblyAI' } when the
//     provider's key is missing, or null. Only asked when live transcription is on (hfLive).
//   createSpeaker: ({ event(line), onVoiceFailed(why, systemVoice), onCost({ request, choice,
//     cost, costText, ms }) }) → HandsFreeSession's Speaker — voice.js createSpeaker with the
//     Voice and prefs bound; or speaker: a ready Speaker (prepare, play, playing, heardChars,
//     drop, stop), then voiceFailed() and chargeVoice() are the caller's to call.
//   voice: the Voice (voice.js), optional: openCall() and callOpen (the call audio kept open,
//     with hfOpenAudio), warm(), shutdown() at the end.
//   voiceChoice: the voice chosen (Voice.choice(prefs hfVoice)): its tag() for the log, and
//     whether it has a model (then the voice is warmed up).
//   playCue: (name: 'HEARD' | 'SENT' | 'REPLY' | 'FAILED') → boolean (it played). Off with hfSounds.
//   network: { offline() → boolean, watch((online) → void) → unwatch() } — whether there's an
//     internet connection (NetState), optional.
//   say: (text) → void — a short notice read in a voice that needs no internet, optional.
//   microphone: { start(onFrame(pcm)) , stop() } — 16 kHz mono PCM16LE (any chunk size; cut into
//     20 ms = 640-byte frames here); null: frames come through frame() (tests).
//   logFile: the hands-free log's path (HandsFreeLog), or null; log: (line) → void as well.
//   (each message carries its note, a HistoryEntry's JSON, as the link's note: whoever listens to
//     the link's "arrived" keeps it, also when the app was stopped in between)
//   updateNote: async (request, (HistoryEntry) → void) → void — a voice cost added to the note of
//     the message it answers (DictationService.updateByRequest); optional.
//   onChange: () → void — snapshot() changed. onEnded: () → void — the call is over and its end
//     arrived, or is kept until it can (END_WAIT_MS).
//   clock: () → ms (the session's time; tests set their own).
//
// API: new HandsFreeCall(opts); start({ seed }) → the session (seed: PCM of a dictation switched
// to the call); sendNow(); finish() → Promise (End; as onEnded); snapshot();
// current() → the session or null; frame(pcm640) / audio(pcm) to feed it without a microphone;
// voiceFailed(why, systemVoice) and chargeVoice({ request, choice, cost, costText, ms }) for a
// speaker that isn't made through createSpeaker. Statics for the call bar: liveLabel(session),
// shortLabel, canSend, liveOffShown, liveOffText, voiceFailure, brief.

const crypto = require('crypto');
const CallWait = require('./call-wait');
const HandsFree = require('./handsfree');
const HandsFreeLog = require('./handsfree-log');
const netLog = require('./net-log');
const telemetry = require('./telemetry');
const { HandsFreeSession, Live, Phase } = require('./handsfree-session');
const { HistoryEntry } = require('./history-entry');
const decimal = require('./decimal');
const { newId } = require('./link');
const { format, tr, sleep } = require('./util');

/** The note's step for what goes to the assistant (as in dictation.js). */
const SEND_STEP = 'link';

/** At the end your last words get this long to be written down; the call's end goes behind them. */
const SETTLE_MS = 20_000;
/** Words a failed message left are tried until this long from the end. */
const LEFTOVER_MS = 30_000;
/** Then this long for the end to arrive; it's kept, so nothing needs to wait for it longer. */
const END_WAIT_MS = 5_000;

/** A connection gone this long is shown, and said aloud after this long: a short cut is nobody's business. */
const GONE_SHOWN_MS = 2_000;
const GONE_SAID_MS = 8_000;

/** At most this long what still goes after the end is waited for, before what is left becomes a note. */
const LEFT_MS = 2 * 3600_000;

/** A message's note carries at most about this many lines of what happened before it (the log has all). */
const NOTE_LINES = 1000;

const FRAME_BYTES = (HandsFree.RATE * 2 * HandsFree.Segmenter.FRAME_MS) / 1000;

const plainCost = (d) => decimal.plain(decimal.strip(d));
const two = (n) => String(n).padStart(2, '0');
const hhmm = (d) => two(d.getHours()) + ':' + two(d.getMinutes());
const hhmmss = (d) => hhmm(d) + ':' + two(d.getSeconds());
/** Java's List.toString: "[over, send]". */
const listText = (l) => '[' + l.join(', ') + ']';

/**
 * Send now is offered while you can talk and nothing is on its way, and while a reply plays if
 * you have unsent words.
 */
function canSend(s) {
  const p = s.phase();
  return p === Phase.LISTENING || p === Phase.WORKING || (p === Phase.READING && s.pending() !== '');
}

/** What's happening right now, in full: the call bar's live line, its tooltip, VoiceOver. */
function liveLabel(s) {
  const live = s.liveState();
  const failed = voiceFailure(s);
  if (failed != null) return tr('Voice failed: %1$s', failed);
  switch (live) {
    case Live.HEARING:
      return tr('Hearing you');
    case Live.WRITING:
      switch (s.checkStep()) {
        case 'asking':
          return tr('Checking whether you\'re done…');
        case 'pause':
          return tr('Heard %1$s · waiting for a pause', '"' + s.phraseWaiting() + '"');
        default:
          return tr('Writing down… %1$d s', Math.max(1, Math.trunc((s.writingMs() + 999) / 1000)));
      }
    case Live.WAITING_SEND:
      return tr('Listening · not sent yet');
    case Live.SENDING:
      return tr('Sending…');
    case Live.SENT:
      return tr('Sent ✓');
    case Live.WAITING_REPLY:
      return tr('Waiting for %1$s · you can talk', s.who || tr('your assistant'));
    case Live.REPLY_WAITING:
      return tr('Reply waiting · plays when your turn is over');
    case Live.REPLY_COMING:
      return tr('Reply coming…');
    case Live.PLAYING:
      return tr('Playing the reply');
    case Live.MUTED:
      return tr('Mic paused after the reply');
    case Live.ENDED:
      return tr('Ended');
    default:
      return tr('Listening');
  }
}

/** The same, short, for the call bar. */
function shortLabel(s) {
  const failed = voiceFailure(s);
  if (failed != null) return tr('Voice failed · %1$s', brief(failed));
  if (liveOffShown(s)) return tr('Live off · no %1$s key', s.liveKeyMissing());
  if (troubleShown(s)) return s.troubleShort();
  switch (s.liveState()) {
    case Live.HEARING:
      return tr('Hearing you');
    case Live.WRITING:
      switch (s.checkStep()) {
        case 'asking':
          return tr('Checking…');
        case 'pause':
          return tr('Heard %1$s…', '"' + s.phraseWaiting() + '"');
        default:
          return tr('Writing… %1$d s', Math.max(1, Math.trunc((s.writingMs() + 999) / 1000)));
      }
    case Live.WAITING_SEND:
      return tr('Not sent yet');
    case Live.SENDING:
      return tr('Sending…');
    case Live.SENT:
      return tr('Sent ✓');
    case Live.WAITING_REPLY:
      return tr('Waiting for the reply');
    case Live.REPLY_WAITING:
      return tr('Reply waiting');
    case Live.REPLY_COMING:
      return tr('Reply coming');
    case Live.PLAYING:
      return tr('Playing the reply');
    case Live.MUTED:
      return tr('Mic paused');
    case Live.ENDED:
      return tr('Ended');
    default:
      return tr('Listening');
  }
}

const QUIET_MOMENTS = new Set([Live.LISTENING, Live.WAITING_REPLY, Live.REPLY_WAITING, Live.REPLY_COMING, Live.SENT]);

/**
 * The call bar says live transcription is off for a missing key: in the call's first minute,
 * while nothing more important is going on (as a voice failure, which goes first).
 */
function liveOffShown(s) {
  if (!s.liveOffRecent()) return false;
  return QUIET_MOMENTS.has(s.liveState());
}

const TROUBLE_MOMENTS = new Set([Live.LISTENING, Live.HEARING, Live.WAITING_SEND, Live.WAITING_REPLY, Live.SENT]);

/**
 * The call bar says why your words may not be coming through (HandsFreeSession.troubleShort)
 * while it's listening or hearing you: not over a reply or a check, which say more.
 */
function troubleShown(s) {
  if (s.troubleShort() === '') return false;
  // A message that can't get through says why instead of Sending….
  return TROUBLE_MOMENTS.has(s.liveState()) || (s.liveState() === Live.SENDING && s.away != null);
}

/**
 * The call bar's second line: the last words heard (also what live transcription hears that
 * doesn't count as you), or, without live text, that your words come at your pause; "" none.
 */
function wordsLine(s) {
  const live = s.liveState();
  if (live === Live.PLAYING || live === Live.REPLY_COMING || live === Live.ENDED) return '';
  const h = s.heard();
  if (h != null) return h.counted ? '“' + h.words + '”' : tr('Not counted as you: %1$s', '“' + h.words + '”');
  if (live === Live.HEARING && !s.liveWords()) return typeof s.catchingUp === 'function' && s.catchingUp() ? tr('Your words come once live text is back') : tr('Your words come at your pause');
  return '';
}

/** In full, for VoiceOver and the call bar's tooltip. */
function liveOffText(s) {
  return tr('Live transcription is off: no %1$s key (Settings → Hands-free)', s.liveKeyMissing());
}

/**
 * Why the voice model just failed (shown a while, while nothing more important is going on:
 * you talking, a reply playing), or null.
 */
function voiceFailure(s) {
  const failed = s.voiceError();
  if (failed === '') return null;
  return QUIET_MOMENTS.has(s.liveState()) ? failed : null;
}

/** "Kokoro: HTTP 503: Service unavailable" → "Kokoro: HTTP 503": short enough for the call bar. */
function brief(failed) {
  const i = failed.indexOf(': ');
  if (i < 0) return failed;
  const j = failed.indexOf(': ', i + 2);
  return j < 0 ? failed : failed.substring(0, j);
}

/** A failure's words ("Kokoro: HTTP 503: …") as a code: the status in them, never the rest. */
function said(why) {
  const m = /HTTP \d{3}/.exec(String(why));
  return m ? m[0] : 'failed';
}

class HandsFreeCall {
  constructor(opts) {
    this.opts = opts;
    this.prefs = opts.prefs;
    this.link = opts.link;
    this.clock = opts.clock || (() => Date.now());
    this.session = null;
    /** The last call's session, once it ended (for the call bar). */
    this.lastSession = null;
    /** What this message cost so far (transcription, Jev), and the call in all (also the voice). */
    this.cost = decimal.of(0);
    this.callCost = decimal.of(0);
    this.unpriced = false;
    this.seconds = 0;
    /** This call's ID: its messages' notes carry it, so the notes list shows the call as one entry. */
    this.callId = '';
    this.sinceLastNote = [];
    this.callEnded = false;
    /** Takes this call off the link's events, and lets go of its connection. */
    this.letGo = null;
    this.ticker = null;
    this.chunk = Buffer.alloc(0);
    /** Resolves once the end arrived, or is kept until it can. */
    this.ended = null;
  }

  /** The session of the call going on, or null. */
  current() {
    return this.session;
  }

  /**
   * Starts the call: the session, live transcription, the call's start and what comes over the
   * link, the microphone, the ticker. seed: PCM of a dictation switched to the
   * call, the start of your first turn.
   */
  start({ seed = null } = {}) {
    if (this.session != null) return this.session;
    const { prefs, opts } = this;
    this.callEnded = false;
    this.startedAt = Date.now();
    this.broke = false;
    // Its notes carry it; a voice cost looked up late counts for its own call only.
    this.callId = crypto.randomUUID();
    const callId = this.callId;
    const voice = opts.voice || null;
    // The call's audio stays open (silent) for the whole call: a reply starts without a new track
    // and its warm-up. Opened first, so even the first reply finds it.
    const openAudio = !!prefs.get(HandsFree.OPEN_AUDIO, true) && voice != null && typeof voice.openCall === 'function';
    if (openAudio) voice.openCall();
    const speaker = opts.createSpeaker
      ? opts.createSpeaker({
          event: (e) => this.event(e),
          onVoiceFailed: (why, system) => this.voiceFailed(why, system),
          onCost: (info) => this.chargeVoice({ ...info, callId }),
        })
      : opts.speaker;
    this.speaker = speaker;
    const model = opts.speechModel || '';
    // The send and end words are hints for the speech model, so a short "over" isn't dropped.
    const sendWords = HandsFree.words(prefs, HandsFree.SEND_WORDS, HandsFree.DEFAULT_SEND);
    const endWords = HandsFree.list(HandsFree.endSetting(prefs));
    const hints = [...(opts.hintWords || [])];
    for (const w of sendWords) if (!hints.includes(w)) hints.push(w);
    for (const w of endWords) if (!hints.includes(w)) hints.push(w);
    const call = this;
    const session = new HandsFreeSession({
      pauseMs: HandsFree.pauseMs(prefs),
      takeMs: HandsFree.takeMs(prefs),
      gate: HandsFree.gate(prefs),
      detector: HandsFree.LEVEL,
      sendWords,
      endWords,
      transcriber: async (wav, signal) => {
        const r = await opts.transcribe(wav, { model, hints, signal });
        const secs = (wav.length - 44) / HandsFree.BYTES_PER_SECOND;
        call.seconds += secs;
        if (r.cost == null) call.unpriced = true;
        else {
          call.cost = decimal.add(call.cost, decimal.of(r.cost));
          call.callCost = decimal.add(call.callCost, decimal.of(r.cost));
        }
        call.event(format('speech model %s: %.1f s, %s', model, secs, r.cost == null ? 'cost unknown' : '$' + plainCost(decimal.of(r.cost))));
        return r.text;
      },
      sender: {
        newRequest: newId,
        send: (said, request, wait, how) => call.sendMessage(said, request, model, wait, how),
      },
      speaker,
      changed: () => call.changed(),
    });
    this.session = session;
    session.who = this.link.who();
    session.clock = this.clock;
    if (opts.openSounds) session.keepIn(opts.openSounds(callId));
    session.onEvent((e) => call.event(e));
    // At each longer pause Jev says whether the turn is done (sent) or you want to end the call.
    if (opts.judge)
      session.judge = async (said, context) => {
        const v = await opts.judge(said, { sendWords, endWords, context });
        if (v && v.cost != null) {
          call.cost = decimal.add(call.cost, decimal.of(v.cost));
          call.callCost = decimal.add(call.callCost, decimal.of(v.cost));
        }
        return v;
      };
    session.cues = (c) => !!prefs.get(HandsFree.SOUNDS, true) && !!opts.playCue && !!opts.playCue(c);
    if (opts.say) session.say = opts.say;
    if (opts.network) {
      if (opts.network.offline()) session.connection(false);
      this.unwatchNetwork = opts.network.watch((online) => session.connection(online));
    }
    const live = this.startLive(sendWords, endWords);
    const choice = opts.voiceChoice || null;
    if (voice != null && 'systemStatus' in voice) voice.systemStatus = (why) => call.event("the Mac's voice: " + why);
    if (voice != null && choice && choice.model && typeof voice.warm === 'function') voice.warm();
    this.callCost = decimal.of(0);
    if (opts.logFile) HandsFreeLog.append(opts.logFile, HandsFreeLog.callStarted(hhmm(new Date())));
    netLog.callStarted();
    this.event(
      format(
        'started · send %s · end %s · voice %s · live transcription %s · pause %d ms · take %d ms in %d ms · gate ×%.1f',
        listText(session.sendWords),
        listText(session.endWords),
        choice == null ? '' : typeof choice.tag === 'function' ? choice.tag() : String(choice.tag || ''),
        live,
        HandsFree.pauseMs(prefs),
        HandsFree.takeMs(prefs),
        Math.max(HandsFree.Segmenter.WINDOW_MS, Math.trunc((HandsFree.takeMs(prefs) * 3) / 2)),
        HandsFree.gate(prefs),
      ),
    );
    this.listen(session, callId);
    if (seed != null && seed.length) {
      try {
        session.seed(Buffer.from(seed));
      } catch (ex) {
        this.event('couldn\'t take over the dictation: ' + (ex && ex.message));
      }
    }
    if (openAudio) this.event(voice.callOpen ? 'audio: kept open for the call' : 'audio: couldn\'t be kept open: each reply opens its own');
    if (opts.microphone) {
      try {
        const started = opts.microphone.start((pcm) => call.audio(pcm));
        if (started && typeof started.catch === 'function')
          started.catch((ex) => {
            call.event('microphone failed: ' + (ex && ex.message));
            call.broke = true;
            call.finish();
          });
      } catch (ex) {
        this.event('microphone failed: ' + (ex && ex.message));
        this.broke = true;
        this.finish();
        return session;
      }
    }
    this.ticker = setInterval(() => {
      const s = call.session;
      if (s == null) return;
      s.tick();
      call.checkAway();
      call.notify();
    }, 1000);
    if (this.ticker.unref) this.ticker.unref();
    this.changed();
    return session;
  }

  /** The call on the link: its start goes, and what comes for it is read aloud or shown. */
  listen(session, callId) {
    const { link } = this;
    const release = link.hold(); // Connected for as long as the call lasts.
    link.callStarted(callId).catch((ex) => this.event("the call's start didn't go: " + ex.message));
    session.onHeard = (n) => void link.heard([n], callId).catch((ex) => this.event("not told what you heard: " + ex.message));
    /** The messages that had something read aloud, or a text to insert; the ones the assistant couldn't get yet, and why. */
    const spoken = new Set();
    const inserts = new Set();
    const waiting = new Map();
    const over = (to) => {
      session.answered(to);
      waiting.delete(to);
      this.showAway(session, waiting);
    };
    const on = {
      say: (m) => {
        if (m.call !== callId) return;
        if (m.to) {
          if (!spoken.has(m.to)) telemetry.answered(m.to);
          spoken.add(m.to);
        }
        // Without a message it answers (news), it's as new as your latest.
        session.reply(m.to || session.lastRequest(), m.text, m.n);
      },
      insert: (m) => {
        if (!session.ours(m.to)) return;
        this.event('text to insert for ' + m.to + ': in its note');
        inserts.add(m.to); // Told once the answer is complete, if nothing else was.
      },
      done: (m) => {
        if (!session.ours(m.to)) return;
        if (inserts.has(m.to) && !spoken.has(m.to)) session.reply(m.to, tr('The text is ready, in your notes.'));
        over(m.to);
      },
      failed: (m) => {
        if (!session.ours(m.to)) return;
        this.event('no answer to ' + m.to + ': ' + m.why);
        const text = tr('No answer to your message: %1$s', m.why);
        session.reason('No answer to your message: %1$s', m.why);
        session.reply(m.to, text);
        over(m.to);
      },
      progress: (m) => {
        if (!session.ours(m.to)) return;
        if (m.what === 'waiting') waiting.set(m.to, m.why || '');
        else waiting.delete(m.to);
        this.showAway(session, waiting);
      },
      status: () => this.showAway(session, waiting),
    };
    for (const [e, f] of Object.entries(on)) link.on(e, f);
    this.goneSince = 0;
    this.goneSaid = false;
    this.checkAway = () => this.showAway(session, waiting);
    this.letGo = () => {
      for (const [e, f] of Object.entries(on)) link.off(e, f);
      release();
    };
    this.showAway(session, waiting);
  }

  /**
   * What keeps your messages from getting through, on screen for as long as it lasts: the
   * connection is gone (said aloud too when it lasts), or the assistant behind it can't be
   * reached or pauses (a usage limit): the answer comes later by itself.
   */
  showAway(session, waiting) {
    if (this.session !== session) return;
    const { link } = this;
    session.who = link.who();
    const st = link.status();
    const now = this.clock();
    const was = session.away;
    if (st.ready) this.goneSince = 0;
    else if (!this.goneSince && st.why) this.goneSince = now;
    const gone = this.goneSince ? now - this.goneSince : -1;
    let away = null;
    if (gone >= GONE_SHOWN_MS || (gone >= 0 && was && was.gone)) {
      const text = st.kind === 'gone' ? tr("The connection to %1$s is gone (%2$s). What you say is kept and goes once it's back.", link.who(), st.reason) : st.why + ' ' + tr('What you say is kept.');
      away = { gone: true, text, short: st.kind === 'gone' ? tr('Connection gone · trying again') : tr('Not connected · what you say is kept') };
      if (!was || !was.gone) session.reason('%1$s', text);
      if (gone >= GONE_SAID_MS && !this.goneSaid && !session.offline) {
        this.goneSaid = true;
        session.notice(tr('The connection to %1$s is gone.', link.who()));
      }
    } else if (waiting.size) {
      const why = [...waiting.values()].at(-1);
      const short = tr('Waiting for %1$s', link.who());
      away = { text: why ? tr('Waiting for %1$s: %2$s', link.who(), why) : short, short };
      if (!was || was.text !== away.text) session.reason('%1$s', away.text);
    }
    if (was && was.gone && !(away && away.gone)) {
      session.reason('The connection to %1$s is back', link.who());
      if (this.goneSaid) session.notice(tr('The connection to %1$s is back.', link.who()));
      this.goneSaid = false;
    }
    session.away = away;
    if ((was && was.text) !== (away && away.text)) this.changed();
  }

  /**
   * Live transcription for this call, if it's on and its provider's key is there: connected now,
   * so your first words don't wait for it. Its text goes to the session as it comes. Returns what
   * the call's start line says about it.
   */
  startLive(sendWords, endWords) {
    const { prefs, opts, session } = this;
    if (!prefs.get(HandsFree.LIVE, true) || !opts.createLive) return 'off';
    // The send and end words as key terms, so a short "over" is heard as that.
    const terms = [...sendWords];
    for (const w of endWords) if (!terms.includes(w)) terms.push(w);
    const call = this;
    const onText = (text) => {
      const h = call.session;
      if (h != null) h.liveText(text);
    };
    const onFailure = (why) => {
      const h = call.session;
      if (h != null) h.liveFailed(why);
      telemetry.problem('live text', 'live text', said(why));
    };
    const onDropped = (why) => {
      const h = call.session;
      if (h != null) h.liveDropped(why);
    };
    const onOpened = () => {
      const h = call.session;
      if (h != null) h.liveOpened();
      telemetry.settled('live text', 'live text');
    };
    const log = (e) => call.event(e);
    let s;
    try {
      s = opts.createLive(terms, { onText, onFailure, log });
    } catch (ex) {
      this.event('live transcription couldn\'t start: ' + (ex && ex.message));
      return 'off';
    }
    if (s == null) return 'off';
    if (s.missingKey) {
      session.liveKeyMissing(s.missingKey);
      return 'on, but no ' + s.missingKey + ' key: written down from audio';
    }
    if ('changed' in s) s.changed = onText;
    if ('onFailure' in s) s.onFailure = onFailure;
    if ('onDropped' in s) s.onDropped = onDropped; // A lost connection, connecting again.
    if ('onOpened' in s) s.onOpened = onOpened; // A clean connection is open: the kept turn is caught up.
    if ('events' in s) s.events = log;
    session.live = s;
    s.speech(); // Open now.
    const c = s.choice;
    return c && c.model ? c.model + ' (' + c.provider + ')' : 'on';
  }

  /** Microphone audio: cut into 20 ms frames for the session. */
  audio(pcm) {
    let buf = this.chunk.length ? Buffer.concat([this.chunk, Buffer.from(pcm)]) : Buffer.from(pcm);
    let at = 0;
    for (; at + FRAME_BYTES <= buf.length; at += FRAME_BYTES) this.frame(buf.subarray(at, at + FRAME_BYTES));
    this.chunk = Buffer.from(buf.subarray(at));
  }

  /** One 20 ms frame (640 bytes), as from the microphone. */
  frame(frame) {
    const s = this.session;
    if (s != null) s.frame(frame);
  }

  /** Send now: the call bar's button or the global hotkey (also while a reply plays, which plays on). */
  sendNow() {
    const s = this.session;
    if (s != null) s.sendNow();
  }

  /** The voice model failed (the speaker says so): on screen and in the log. */
  voiceFailed(why, android) {
    const s = this.session;
    if (s != null) s.voiceFailed(why, android);
    telemetry.problem('voice', 'voice', said(why));
  }

  /**
   * A message of the call. It's in its place on the link when this returns, and what it cost goes
   * with it as its note; the promise is the link's: once it arrived, or what became of it.
   * wait: { from: when the turn ended whose words wait longest, tries: with this one }.
   */
  sendMessage(said, request, model, { from = 0, tries = 1 } = {}, { missed = [], kept = () => {} } = {}) {
    const asked = Date.now();
    const spent = { cost: this.cost, unpriced: this.unpriced, seconds: this.seconds, lines: this.sinceLastNote.splice(0) };
    const note = this.noteOf(said, request, model, spent);
    Object.assign(this, { cost: decimal.of(0), unpriced: false, seconds: 0 });
    const frame = { id: request, from: 'call', call: this.callId, text: said, at: asked, missed, parts: [], files: [] };
    return this.link.said(frame, { keep: true, kept, note }).then(
      () => {
        telemetry.message({ request, ms: Date.now() - asked, waitedFrom: from, tries, handsFree: true, why: null });
        // The words of a message that failed go with the next: with this one they arrived.
        if (typeof this.opts.sent === 'function') this.opts.sent(request);
      },
      (ex) => {
        telemetry.message({ request, ms: Date.now() - asked, waitedFrom: from, tries, handsFree: true, why: ex });
        if (!ex.withdrawn) {
          // Your words are kept by the call and go with the next message, and so does what they cost.
          this.cost = decimal.add(this.cost, spent.cost);
          this.unpriced = this.unpriced || spent.unpriced;
          this.seconds += spent.seconds;
          this.sinceLastNote.unshift(...spent.lines);
        }
        if (typeof this.opts.sendFailed === 'function') this.opts.sendFailed(request, ex.message, ex);
        throw ex;
      },
    );
  }

  /** The message's note (its JSON), with its transcription cost, like a dictation that was sent. */
  noteOf(said, request, model, { cost: sum, unpriced, seconds, lines }) {
    const e = HistoryEntry.create(crypto.randomUUID(), model, seconds);
    Object.assign(e.json, {
      text: said,
      raw: said,
      original: said,
      status: 'complete',
      requests: 1,
      handsFree: true,
      call: this.callId,
      route: 'chief',
      chiefThread: this.link.host(),
      chiefSent: Date.now(),
      chiefRequest: request,
      // What happened in this turn, for a failed one: Activity shows the note, the log its events.
      handsFreeLog: lines,
    });
    const cost = unpriced ? null : decimal.plain(sum);
    e.charge(cost);
    e.step('speech', model, 0, cost, null);
    e.step(SEND_STEP, this.link.who(), 0, null, null);
    return e.json;
  }

  /**
   * What reading a reply cost (the speaker looked it up and logged it: OpenRouter's generation,
   * else the list price; voice.js createSpeaker's onCost): added to the call's cost and to the
   * note of the message it answers. callId: the call it was for (a late lookup from an earlier
   * call doesn't count for this one's total).
   */
  async chargeVoice({ request, choice = null, cost, costText = null, ms = 0, callId = this.callId }) {
    telemetry.settled('voice', 'voice'); // A reply was read by the voice model again.
    if (cost == null) return;
    const price = decimal.of(costText != null ? costText : cost);
    if (callId === this.callId) this.callCost = decimal.add(this.callCost, price);
    const model = choice && choice.model ? choice.model : '';
    if (this.opts.updateNote) {
      const charged = decimal.plain(price);
      try {
        await this.opts.updateNote(request, (e) => {
          e.charge(charged);
          e.addCost('voiceCost', charged);
          e.json.voiceModel = model;
          e.step('voice', model, ms, charged, null);
        });
      } catch (ex) {
        this.event('voice cost not kept: ' + (ex && ex.message));
      }
    }
    this.notify();
  }

  /**
   * The call's end: your last words, as soon as they're written down, then the end itself, which
   * names the replies you didn't hear. Resolves once it arrived; all of it is kept until then.
   */
  async sayEnd(s, callId, at) {
    const { letGo } = this; // A new call may have its own by then.
    const began = Date.now();
    this.link.callEnding(callId, at); // Should the app stop while your last words are written down.
    if (!(await s.awaitHandedOver(SETTLE_MS))) this.event("your last words weren't ready in time: the call's end goes first");
    // Words a failed message left: handed over right here, so they go before the end.
    s.sendLeftover(s.clock() + LEFTOVER_MS - (Date.now() - began)).catch((ex) => this.event('internal error: ' + ex.message));
    const missed = s.missedAtEnd();
    const end = this.link.callEnded(callId, at, new Map(missed.map((m) => [m.n, m.upTo])));
    letGo();
    await end;
    this.event("the call's end arrived" + (missed.length ? ' (' + missed.length + ' replies not heard to their end)' : ''));
  }

  /** Each thing that happens: the hands-free log and the note of the next message. */
  event(e) {
    const line = hhmmss(new Date()) + ' ' + e;
    this.sinceLastNote.push(line);
    // A call can go on for hours without a message: the note gets the last of it.
    if (this.sinceLastNote.length > 2 * NOTE_LINES) this.sinceLastNote.splice(0, NOTE_LINES);
    if (this.opts.logFile) HandsFreeLog.append(this.opts.logFile, line);
    if (this.opts.log) {
      try {
        this.opts.log(line);
      } catch {
        /* The log is a help. */
      }
    }
  }

  changed() {
    const s = this.session;
    if (s != null && s.state() === HandsFreeSession.State.ENDED) {
      this.finish();
      return;
    }
    if (this.callEnded) return; // What still goes on after the end (its messages) mustn't show the call again.
    this.notify();
  }

  notify() {
    if (this.opts.onChange) {
      try {
        this.opts.onChange();
      } catch {
        /* The screen is a help. */
      }
    }
  }

  /**
   * The call bar's state: { active, state, phase, floor, live, liveLabel, shortLabel, pending,
   * reply, reasons [{at, text, times}], cost (Number, the call's so far), canSend, canEnd,
   * voiceError, liveOff (the full text while the call bar shows it, else ""), liveKeyMissing,
   * held, sent }.
   */
  snapshot() {
    const s = this.session || this.lastSession;
    if (s == null)
      return {
        active: false,
        state: 'ENDED',
        live: Live.ENDED,
        liveLabel: tr('Ended'),
        shortLabel: tr('Ended'),
        pending: '',
        reply: '',
        reasons: [],
        cost: decimal.toNumber(this.callCost),
        canSend: false,
        canEnd: false,
      };
    return {
      active: !this.callEnded,
      state: s.state(),
      phase: s.phase(),
      floor: s.floor(),
      live: s.liveState(),
      liveLabel: liveLabel(s),
      shortLabel: this.callEnded && this.unsent() ? tr('Not sent yet') : shortLabel(s),
      pending: s.pending(),
      reply: s.replyText(),
      reasons: s.reasons(),
      cost: decimal.toNumber(this.callCost),
      canSend: !this.callEnded && canSend(s),
      canEnd: !this.callEnded,
      voiceError: s.voiceError(),
      liveOff: liveOffShown(s) ? liveOffText(s) : '',
      // What the microphone hears and the words heard (the meter and the call bar's second line),
      // and why your words may not be coming through: in the call bar (short, with troubleShown)
      // and on the call screen (in full, for the whole call).
      hearing: s.hearing(),
      meter: s.meter(),
      words: wordsLine(s),
      heard: s.heard(),
      liveWords: s.liveWords(),
      trouble: s.trouble(),
      troubleShown: troubleShown(s),
      liveKeyMissing: s.liveKeyMissing(),
      held: s.held(),
      sent: s.sent(),
    };
  }

  /**
   * How long what has waited since then still waits for this call (CallWait): 0 without one, or
   * once it's quiet or it waited its longest.
   */
  waits(since, longest) {
    const s = this.session;
    if (s == null) return this.ending ? CallWait.AGAIN_MS : 0; // It ends right now: its last words first.
    return CallWait.ms(s.quietMs(), s.isWorking(), s.onItsWay(), Date.now() - Math.max(since, this.startedAt), longest);
  }

  /** The call is over and its last words wait for the connection. */
  unsent() {
    return !this.link.status().ready && this.link.unsent();
  }

  /** Once nothing of the ended call is on its way any more: what is left of it becomes a note to retry. */
  async leftovers(s) {
    await s.awaitSettled(LEFT_MS);
    if (!this.opts.closeSounds) return;
    await this.opts.closeSounds(s.sounds);
    s.soundsClosed();
  }

  /**
   * Ends the call (End, or the session ended itself): once per call. Resolves once its
   * end arrived (after your last words), or is kept until it can.
   */
  finish() {
    // Once per call: a second End (or an end the session reported meanwhile) mustn't cut the
    // end's messages short.
    if (this.callEnded) return this.ended || Promise.resolve();
    this.callEnded = true;
    const s = this.session;
    this.session = null;
    this.lastSession = s; // The call bar shows it ended.
    const at = Date.now();
    if (s != null) s.end();
    if (s != null)
      telemetry.call({
        ms: Date.now() - this.startedAt,
        turns: s.handedOff,
        ended: s.endedBy || (this.broke ? 'error' : 'by hand'),
        reconnects: (s.live && s.live.lost) || 0,
        liveModel: (s.live && s.live.choice && s.live.choice.model) || '',
      });
    if (this.unwatchNetwork) this.unwatchNetwork();
    this.unwatchNetwork = null;
    if (this.opts.microphone) {
      try {
        this.opts.microphone.stop();
      } catch {
        /* Never started. */
      }
    }
    this.event('call ended · $' + plainCost(this.callCost) + ' on OpenRouter');
    const told = s == null ? Promise.resolve() : this.sayEnd(s, this.callId, at).catch((ex) => this.event("the call's end didn't go: " + (ex && ex.message)));
    if (s != null) this.left = this.leftovers(s).catch((ex) => this.event('what the call left couldn\'t be kept as a note: ' + (ex && ex.message)));
    this.ending = s != null;
    const voice = this.opts.voice;
    if (voice && typeof voice.shutdown === 'function') {
      try {
        voice.shutdown();
      } catch {
        /* Stopping anyway. */
      }
    }
    if (this.ticker) clearInterval(this.ticker);
    this.ticker = null;
    this.notify();
    const handedOver = s == null ? Promise.resolve() : s.awaitHandedOver(SETTLE_MS);
    this.ended = Promise.race([told, handedOver.then(() => sleep(END_WAIT_MS))]).then(() => {
      this.ending = false;
      if (this.session == null && this.opts.onEnded) this.opts.onEnded(); // Unless a new call started meanwhile.
    });
    return this.ended;
  }
}

module.exports = {
  HandsFreeCall,
  canSend,
  liveLabel,
  shortLabel,
  liveOffShown,
  troubleShown,
  wordsLine,
  liveOffText,
  voiceFailure,
  brief,
  SETTLE_MS,
  LEFTOVER_MS,
  END_WAIT_MS,
  GONE_SHOWN_MS,
};
