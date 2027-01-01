'use strict';
// Port of NoteFlow.java.
//
// A note's journey, kept on the note itself so nothing lives only in memory: what it is for (its
// intent: just a dictation, or a request to the assistant), and two steps that each keep their own
// state, tries and last error: writing it down (transcription), then delivering it to the assistant.
// The assistant is stored as "chief" (its first name here), as are the delivery's fields
// (chiefRequest and so on), so that every note there is stays readable.
// Everything that moves a note on (the panel, the note page, Retry, the outbox's tries, the app
// starting again) reads and writes this state, never a copy in memory.
//
// Rules:
// - The intent is saved the moment it's chosen (the panel's button, also while recording), so ✕, a
//   retry, quitting or a restart can't lose it. Choosing it again, or Don't send, are saved the same way.
// - A note goes to the assistant by itself only while it's fresh: within AUTO_MS of the recording
//   ending, the intent being chosen, or the user tapping Send on it. After that it waits in
//   NEEDS_OK, visible, until the user reads it and taps Send (or Don't send).
// - Each note goes once: its request ID is saved before the first try, every try uses it, and the
//   service knows one it has already.
// - Every try of either step is logged on the note (log), with its real error.
//
// What 1.x wrote (wantAssistant, noLink, chiefThread…) is still read, and written where the old code
// is still there: those calls are told apart by how many arguments they have.

const { tr } = require('./util');

/** A note goes to the assistant by itself only this long after it was recorded, chosen or confirmed. */
const AUTO_MS = 15 * 60_000;
/** A try that started this long ago and never ended (the app quit) no longer counts as under way. */
const SENDING_STALE_MS = 3 * 60_000;
/** The note's log keeps this many entries, the newest. */
const LOG_MAX = 80;

const has = (o, k) => o != null && Object.prototype.hasOwnProperty.call(o, k);
const num = (v) => Number(v) || 0;

// ------------------------------------------------------------------ intent

/** The user chose to send this note to an assistant (now). Nothing changes once it's sent. */
function wantSent(n, a, now) {
  if (sent(n)) return;
  // since: the first choice; a tap to try again makes it fresh (at) but doesn't shorten the wait.
  const since = chosenSince(n);
  n.intent = { to: 'chief', assistant: a, at: now, since: since > 0 ? since : now };
  delete n.intentDropped;
  n.route = 'chief';
  n.assistant = a;
}

/** The assistant it's meant for: the intent's, else the one it was tried with. */
function assistant(n) {
  const i = n.intent && typeof n.intent === 'object' ? n.intent : null;
  return Math.max(0, Math.min(1, Math.trunc(num(i && has(i, 'assistant') ? i.assistant : n.assistant))));
}

/** When the user first chose it, before any tap to try again; 0 without a choice. */
function chosenSince(n) {
  return n.intent && typeof n.intent === 'object' ? num(n.intent.since) || num(n.intent.at) : 0;
}

/**
 * Since when the user waits for this note to reach the assistant: from Stop, or from choosing the
 * assistant when that came later. Every try, restart and hour without a network counts.
 */
function waitingSince(n) {
  return Math.max(has(n, 'endedAt') ? num(n.endedAt) : recordedAt(n), chosenSince(n));
}

/** The user chose to send this note to the assistant (now). Nothing changes once it's sent. */
function wantAssistant(n, now) {
  if (sent(n)) return;
  // since: the first choice; a tap to try again makes it fresh (at) but doesn't shorten the wait.
  const since = n.intent && typeof n.intent === 'object' ? num(n.intent.since) || num(n.intent.at) : 0;
  n.intent = { to: 'chief', assistant: 0, at: now, ...(since > 0 && since !== now ? { since } : {}) };
  delete n.intentDropped;
  n.route = 'chief';
}

/** Taken back (a second tap while it's only chosen, or Don't send). False once sent or under way. */
function dropAssistant(n, now) {
  if (sent(n) || sending(n, now)) return false;
  delete n.intent;
  n.intentDropped = now;
  delete n.chiefQueued;
  delete n.chiefNextTry;
  delete n.chiefWaits;
  if (!has(n, 'chiefRequest')) delete n.route;
  return true;
}

/** The user tapped Send on this note: it goes now, also when it's old, and is tried again for a while. */
function confirm(n, now) {
  n.chiefOkAt = now;
}

/** Meant for the assistant (chosen, or from before intents were saved: it was sent or tried). */
function meantForAssistant(n) {
  if (n.handsFree === true && !has(n, 'intent')) return false;
  if (has(n, 'intentDropped') && !has(n, 'intent')) return false;
  if (n.intent && typeof n.intent === 'object') return n.intent.to === 'chief';
  return has(n, 'chiefThread') || has(n, 'chiefFailed') || has(n, 'chiefSending');
}

function chosenAt(n) {
  return n.intent && typeof n.intent === 'object' ? num(n.intent.at) : 0;
}

/** When the recording ended. */
function recordedAt(n) {
  return num(n.created) + Math.round(num(n.duration) * 1000);
}

/** Since when the user waits for the assistant to get it: the stop, or choosing to send it if that came later; 0 unknown. */
function waitsSince(n) {
  if (!has(n, 'created')) return 0;
  const chosen = n.intent && typeof n.intent === 'object' ? num(n.intent.since) || num(n.intent.at) : 0;
  return Math.max(recordedAt(n), chosen);
}

/** The latest of: the recording ending, the intent being chosen, the user tapping Send. */
function anchor(n) {
  return Math.max(recordedAt(n), chosenAt(n), num(n.chiefOkAt));
}

/** Whether it may still go to the assistant by itself. */
function fresh(n, now) {
  const ok = num(n.chiefOkAt);
  // Cut off without Stop (the microphone, quitting): it may be half a sentence, so it waits for the user.
  if (n.interrupted === true && ok === 0) return false;
  if (num(n.stoppedAt) > ok) return false;
  if (has(n, 'noLinkAt') && num(n.noLinkAt) >= ok) return false;
  return now - anchor(n) <= AUTO_MS;
}

// ------------------------------------------------------------------ delivery

const Delivery = {
  NONE: 'NONE',
  NEEDS_TRANSCRIPT: 'NEEDS_TRANSCRIPT',
  DUE: 'DUE',
  SENDING: 'SENDING',
  WAITING: 'WAITING',
  NEEDS_OK: 'NEEDS_OK',
  SENT: 'SENT',
};

function sent(n) {
  return (has(n, 'chiefSent') || has(n, 'chiefThread')) && !has(n, 'chiefFailed') && !has(n, 'chiefSending');
}

function sending(n, now) {
  const at = num(n.chiefSending);
  return at > 0 && Math.abs(now - at) < SENDING_STALE_MS; // Either way: the clock may be set back.
}

function transcribed(n) {
  return n.status === 'complete' && String(n.text || '').trim() !== '';
}

function delivery(n, now) {
  if (sent(n)) return Delivery.SENT;
  if (has(n, 'chiefWaits')) return Delivery.WAITING;
  if (!meantForAssistant(n)) return Delivery.NONE;
  if (!transcribed(n)) return Delivery.NEEDS_TRANSCRIPT;
  if (sending(n, now)) return Delivery.SENDING;
  if (!fresh(n, now)) return Delivery.NEEDS_OK;
  if (num(n.chiefTries) > 0 && n.chiefQueued !== true) return Delivery.NEEDS_OK;
  // Never further off than the longest wait: a clock set back doesn't hold it up.
  if (n.chiefQueued === true && num(n.chiefNextTry) > now && num(n.chiefNextTry) <= now + AUTO_MS) return Delivery.WAITING;
  return Delivery.DUE;
}

/** A try starts: its request ID (the note's first one, kept for every try) is saved before anything goes out. */
function beginSend(n, request, a, now) {
  if (now === undefined) [a, now] = [0, a];
  delete n.chiefUnanswered;
  n.chiefRequest = request;
  n.chiefSending = now;
  n.route = 'chief';
  n.assistant = a;
}

/** The wait before try number tries + 1 (Outbox.delayMs). */
function delayMs(tries) {
  const steps = [15_000, 30_000, 60_000, 120_000, 300_000, 600_000];
  return tries <= 0 ? 0 : tries <= steps.length ? steps[tries - 1] : 900_000;
}

/** A try failed (why: plain words with the real error): tried again by itself while fresh, else it waits for Send. */
function sendFailed(n, why, now) {
  delete n.chiefSending;
  const tries = num(n.chiefTries) + 1;
  n.chiefFailed = why;
  n.chiefTries = tries;
  if (!has(n, 'chiefFailedAt')) n.chiefFailedAt = now;
  n.chiefLastTry = now;
  if (fresh(n, now)) {
    n.chiefQueued = true;
    n.chiefNextTry = now + delayMs(tries);
  } else {
    delete n.chiefQueued;
    delete n.chiefNextTry;
  }
}

/** A message of a call that isn't there yet: the link sends it by itself once it can. */
function waits(n, why) {
  n.chiefWaits = why;
}

/** It doesn't go by itself any more (why): it waits for the user's Send, as the same message. */
function notSent(n, a, why, now) {
  for (const k of ['chiefWaits', 'chiefSending', 'chiefQueued', 'chiefNextTry', 'chiefSent', 'chiefThread']) delete n[k];
  if (!has(n, 'intent')) n.intent = { to: 'chief', assistant: a, at: recordedAt(n), since: recordedAt(n) };
  Object.assign(n, { chiefFailed: why, chiefTries: num(n.chiefTries) + 1, chiefFailedAt: num(n.chiefFailedAt) || now, chiefLastTry: now, stoppedAt: now });
}

/** It got there. chiefTries and chiefFailedAt stay, to say it took a while. */
function sendDone(n, host, link, now) {
  if (link === undefined) [host, link, now] = ['link', '', host];
  for (const k of ['chiefWaits', 'chiefUnanswered', 'chiefSending', 'chiefQueued', 'chiefNextTry', 'chiefFailed']) delete n[k];
  n.chiefThread = host; // What 1.x tells a sent note by: gone back to, it doesn't send it again.
  n.chiefLink = link || '';
  n.chiefSent = now;
}

/** It got there, but no answer comes (why, in words): sending it again is another message. */
function unanswered(n, a, why, now) {
  if (now !== undefined) {
    notSent(n, a, why, now);
    delete n.chiefRequest;
    n.chiefUnanswered = true;
    return;
  }
  [why, now] = [a, why];
  for (const k of ['chiefThread', 'chiefSent', 'chiefRequest', 'chiefQueued', 'chiefNextTry', 'chiefSending', 'chiefMissed']) delete n[k];
  Object.assign(n, { chiefFailed: why, chiefFailedAt: now, chiefLastTry: now, chiefTries: num(n.chiefTries) + 1 });
  if (!meantForAssistant(n)) n.intent = { to: 'chief', assistant: 0, at: recordedAt(n) };
  event(n, now, why);
}

/** There is no link to send it over: nothing is tried, and it waits for your Send. */
function noLink(n, now) {
  if (!meantForAssistant(n)) wantAssistant(n, now);
  for (const k of ['chiefQueued', 'chiefNextTry', 'chiefSending']) delete n[k];
  n.noLinkAt = now;
  n.chiefAskedAt = now; // The app says so right there: no notification on top.
  event(n, now, 'no link to the assistant: waits for you');
}

/** Notes from before 0.4.0 queued to go again for two days: now only fresh ones do. */
function settle(n, now) {
  if (n.chiefQueued !== true || fresh(n, now)) return false;
  delete n.chiefQueued;
  delete n.chiefNextTry;
  return true;
}

// ------------------------------------------------------------------ writing it down

function speechFailed(n, why, now) {
  n.transcribeFailed = why;
  if (!has(n, 'speechFailedAt')) n.speechFailedAt = now;
  n.speechLastTry = now;
  n.speechTries = num(n.speechTries) + 1;
  delete n.speechCut;
}

/** A try begins: the last failure stops showing, and is kept in case this try is cut off. */
function speechBegins(n) {
  if (has(n, 'transcribeFailed')) n.speechBefore = n.transcribeFailed;
  delete n.transcribeFailed;
  delete n.speechCut;
}

/** The app was stopped in the middle of a try: it counts as a failed one, so it's tried again by itself, and later each time should it be what stops the app. */
function speechCut(n, now) {
  speechFailed(n, n.speechBefore || tr('The app was closed before it was done.'), now);
  n.speechCut = true;
}

/** The waits before a recording that couldn't be written down is tried again by itself; the last one again and again. */
const AGAIN_MS = [60_000, 2 * 60_000, 5 * 60_000, 15 * 60_000, 30 * 60_000, 60 * 60_000, 6 * 60 * 60_000];

/**
 * When a recording that couldn't be written down is tried again by itself; -1: only when you say so (it
 * didn't fail, you stopped it, or it was cut off without Stop). Its age doesn't matter: it's only written
 * down. Whether it's sent then is another question (fresh).
 */
function againAt(n) {
  const tries = num(n.speechTries);
  if (n.status !== 'needs attention' || !has(n, 'transcribeFailed') || tries < 1 || has(n, 'stoppedAt') || n.interrupted) return -1;
  return num(n.speechLastTry) + againMs(tries);
}

/** The wait after so many failed tries. */
const againMs = (tries) => AGAIN_MS[Math.max(1, Math.min(tries, AGAIN_MS.length)) - 1];

function speechDone(n) {
  delete n.transcribeFailed;
  delete n.speechBefore;
}

// ------------------------------------------------------------------ the note's log

/** One try of a step, on the note: when, which step ("speech", "link"), what it went to, how long, the result. */
function log(n, at, step, target, ms, error) {
  if (!Array.isArray(n.log)) n.log = [];
  const e = { at, step, target: target || '', ms };
  if (error == null) e.ok = true;
  else Object.assign(e, { ok: false, error });
  n.log.push(e);
  while (n.log.length > LOG_MAX) n.log.shift();
  return e;
}

/** Something that happened rather than a try ("you chose …"). */
function event(n, at, what) {
  if (!Array.isArray(n.log)) n.log = [];
  n.log.push({ at, step: 'event', what });
  while (n.log.length > LOG_MAX) n.log.shift();
}

/** Fields this flow owns besides writing it down: a transcription's copy takes them from the saved note. */
const OWNED = [
  'intent', 'intentDropped', 'chiefOkAt', 'stoppedAt', 'noLinkAt', 'route', 'assistant', 'chiefRequest', 'chiefSending', 'chiefTries',
  'chiefFailed', 'chiefFailedAt', 'chiefLastTry', 'chiefQueued', 'chiefNextTry', 'chiefThread', 'chiefLink', 'chiefSent',
  'chiefWaits', 'chiefUnanswered', 'chiefReply', 'chiefReplyAt', 'chiefReplyN', 'chiefReplyTitle', 'chiefReplyTaken', 'chiefReplyBox', 'chiefMissed',
  'chat', 'chatAsk', 'chatAsks', 'parts',
];

/** The messages of a chat that go by themselves once all their words are there, each { to, request, at }. Up to 2.6.0 there was only one, chatAsk. */
function asks(note) {
  return [note.chatAsk, ...(Array.isArray(note.chatAsks) ? note.chatAsks : [])].filter((a) => a && typeof a === 'object');
}

/** One more of them (null: none), without those of these requests. */
function ask(note, more, without = []) {
  const all = [...asks(note).filter((a) => !without.includes(a.request)), ...(more ? [more] : [])];
  delete note.chatAsk;
  if (all.length) note.chatAsks = all;
  else delete note.chatAsks;
}

/** Takes over the OWNED fields (and log entries it lacks) from saved into mine. */
function merge(mine, saved) {
  if (!saved) return;
  for (const k of OWNED) {
    if (has(saved, k)) mine[k] = saved[k];
    else delete mine[k];
  }
  if (!Array.isArray(saved.log)) return;
  if (!Array.isArray(mine.log)) {
    mine.log = saved.log.slice();
    return;
  }
  const all = new Map();
  for (const e of [...saved.log, ...mine.log]) if (e && typeof e === 'object') all.set(String(num(e.at)).padStart(15, '0') + '|' + JSON.stringify(e), e);
  mine.log = [...all.keys()].sort().map((k) => all.get(k));
  while (mine.log.length > LOG_MAX) mine.log.shift();
}

// ------------------------------------------------------------------ in words

const pad = (v) => String(v).padStart(2, '0');

function clock(ms) {
  if (!(ms > 0)) return '?';
  const d = new Date(ms);
  return pad(d.getHours()) + ':' + pad(d.getMinutes());
}

/** "10:20" today, "9 Nov 18:12" before. */
function when(ms, now) {
  if (!(ms > 0)) return '?';
  const d = new Date(ms);
  if (d.toDateString() === new Date(now).toDateString()) return clock(ms);
  return d.getDate() + ' ' + d.toLocaleString('en-GB', { month: 'short' }) + ' ' + clock(ms);
}

/** Why a note that wasn't tried doesn't go by itself, in words. */
function waitReason(n, now) {
  const ok = num(n.chiefOkAt);
  if (num(n.stoppedAt) > ok) return tr('you stopped it');
  if (has(n, 'noLinkAt') && num(n.noLinkAt) >= ok) return tr('no link was connected');
  if (n.interrupted === true && ok === 0) return tr('the recording was cut off without Stop');
  return tr('it was recorded %1$s', when(recordedAt(n), now));
}

/** Where a note is, in one line, and whether it needs the user. to: "your assistant". */
function status(n, now, transcribing, audioKept, to) {
  const state = String(n.status || '');
  const d = delivery(n, now);
  const failed = String(n.transcribeFailed || '');
  const forAssistant = meantForAssistant(n);
  // A call's: which one, as nobody remembers recording it.
  const from = n.fromCall && !transcribed(n) ? tr('From a hands-free call (%1$s): ', when(recordedAt(n), now)) : '';
  const prefix = from + (forAssistant && d !== Delivery.SENT ? tr('For %1$s: ', to) : '');
  if (transcribing) return { line: prefix + tr('being written down…'), problem: false };
  if (!transcribed(n)) {
    if (state === 'no speech' && n.silent) return { line: prefix + String(n.silent), problem: true };
    if (state === 'no speech') return { line: prefix + tr('no speech was recognized, nothing to send.'), problem: forAssistant };
    if (state === 'audio discarded') return { line: prefix + tr('you discarded the audio; nothing was written down or sent.'), problem: false };
    if (!audioKept) return { line: prefix + tr('not written down, and its audio is gone (%1$s).', state || '?'), problem: true };
    if (failed) {
      const tries = num(n.speechTries);
      return {
        line:
          prefix +
          (tries > 1
            ? tr('not written down (%1$d rounds of tries, last at %2$s): %3$s The audio is kept.', tries, clock(num(n.speechLastTry)), failed)
            : tr('not written down: %1$s The audio is kept.', failed)) +
          (!forAssistant ? '' : ' ' + (fresh(n, now) ? tr("It goes to %1$s once it's written down.", to) : tr("Once it's written down it waits for your Send."))),
        problem: true,
      };
    }
    return {
      line:
        prefix +
        (n.interrupted === true
          ? tr('not written down: the recording was cut off without Stop. The audio is kept.')
          : tr('not written down yet (the app stopped). The audio is kept.')),
      problem: true,
    };
  }
  switch (d) {
    case Delivery.NONE:
      return { line: tr('Written down.'), problem: false };
    case Delivery.NEEDS_TRANSCRIPT:
      return { line: prefix + tr('waiting to be written down.'), problem: false };
    case Delivery.SENDING:
      return { line: tr('Sending to %1$s…', to), problem: false };
    case Delivery.DUE:
      return { line: tr('Going to %1$s now.', to), problem: false };
    case Delivery.WAITING:
      if (has(n, 'chiefWaits')) return { line: tr('Not sent to %1$s yet: %2$s. It goes by itself once the connection is back.', to, String(n.chiefWaits)), problem: true };
      return {
        line: tr('Not sent to %1$s yet (%2$d× tried): %3$s Next try by itself at %4$s.', to, num(n.chiefTries), String(n.chiefFailed || ''), clock(num(n.chiefNextTry))),
        problem: true,
      };
    case Delivery.NEEDS_OK:
      return {
        line: has(n, 'chiefUnanswered')
          ? tr('%1$s got it, but no answer comes: %2$s. Send sends it again.', to, String(n.chiefFailed || ''))
          : has(n, 'chiefFailed')
          ? tr("Not sent to %1$s (%2$d× tried, last at %3$s): %4$s It doesn't go by itself any more: read it, then Send.", to, num(n.chiefTries), clock(num(n.chiefLastTry) || num(n.chiefFailedAt)), String(n.chiefFailed))
          : tr("Not sent to %1$s: %2$s, so it waits for you. Read it, then Send or Don't send.", to, waitReason(n, now)),
        problem: true,
      };
    default:
      return {
        line:
          tr('Sent to %1$s at %2$s', to, when(num(n.chiefSent), now)) +
          (n.chiefRequest ? ' · ' + tr('request %1$s', n.chiefRequest) : '') +
          (num(n.chiefTries) > 0 ? ' · ' + tr('on try %1$d', num(n.chiefTries) + 1) : ''),
        problem: false,
      };
  }
}

/** A short badge for the notes list; null for a plain finished dictation. */
function badge(n, now, transcribing, audioKept, who) {
  if (transcribing) return tr('writing down');
  const state = String(n.status || '');
  if (!transcribed(n)) {
    if (state === 'no speech') return n.silent ? tr('only silence') : tr('no speech');
    const b = audioKept ? (has(n, 'transcribeFailed') ? tr('failed: writing down') : tr('unfinished')) : tr('audio gone');
    return meantForAssistant(n) && who ? who + ' · ' + b : b;
  }
  if (!who) who = tr('assistant');
  switch (delivery(n, now)) {
    case Delivery.NONE:
      return null;
    case Delivery.WAITING:
      return who + ' · ' + tr('not sent yet');
    case Delivery.NEEDS_OK:
      return who + ' · ' + (has(n, 'chiefUnanswered') ? tr('no answer') : tr('not sent'));
    case Delivery.SENT:
      return who;
    default:
      return who + ' · ' + tr('sending');
  }
}

/** The note's details as text, to read or copy: state, intent, each step, every try, and its network log lines. */
function details(n, statusLine, netLines, app) {
  const full = (ms) => {
    const d = new Date(num(ms));
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  };
  let s = 'Note ' + (n.id || '') + ' · ' + app + '\n';
  s += 'State: ' + statusLine + '\n';
  s += 'Recorded: ' + full(n.created) + ', ' + num(n.duration).toFixed(1) + ' s, model ' + (n.model || '') + '\n';
  s +=
    'Meant for: ' +
    (n.intent
      ? 'assistant ' + (assistant(n) + 1) + ', chosen ' + full(n.intent.at)
      : has(n, 'intentDropped')
        ? 'nothing (choice taken back ' + full(n.intentDropped) + ')'
        : meantForAssistant(n)
          ? 'the assistant (from before 0.4.0)'
          : 'just a dictation') +
    '\n';
  if (has(n, 'chiefOkAt')) s += 'Send tapped: ' + full(n.chiefOkAt) + '\n';
  s += 'Writing down: ' + (n.status || '');
  if (has(n, 'transcribeFailed')) s += ' · failed: ' + n.transcribeFailed;
  if (has(n, 'speechTries')) s += ' · ' + num(n.speechTries) + ' failed round(s)';
  if (has(n, 'fallbackUsed')) s += ' · written down by the fallback ' + n.fallbackUsed;
  s += '\n';
  if (meantForAssistant(n) || has(n, 'chiefRequest')) {
    s += 'Delivery: ' + delivery(n, Date.now()).toLowerCase().replace('_', ' ');
    if (has(n, 'chiefRequest')) s += ' · request ' + n.chiefRequest;
    if (has(n, 'chiefTries')) s += ' · ' + num(n.chiefTries) + ' failed tries';
    if (has(n, 'chiefFailed')) s += ' · last error: ' + n.chiefFailed;
    if (has(n, 'chiefNextTry')) s += ' · next try ' + full(n.chiefNextTry);
    if (has(n, 'chiefSent')) s += ' · sent ' + full(n.chiefSent);
    s += '\n';
  }
  const entries = Array.isArray(n.log) ? n.log : [];
  s += '\nSteps and tries (' + entries.length + '):\n';
  if (!entries.length) s += '(none recorded; notes from before 0.4.0 have no step log)\n';
  for (const e of entries) {
    if (!e || typeof e !== 'object') continue;
    s += full(e.at) + ' | ';
    if (e.step === 'event') s += e.what;
    else
      s +=
        (e.step === 'speech' ? 'writing down' : ['bb', 'link'].includes(e.step) ? 'to the assistant' : e.step) +
        ' | ' + (e.target || '') + ' | ' + num(e.ms) + ' ms | ' + (e.ok ? 'ok' : 'failed: ' + e.error);
    s += '\n';
  }
  if (Array.isArray(n.steps) && n.steps.length) s += '\nActivity steps (cost): ' + JSON.stringify(n.steps) + '\n';
  s += '\nNetwork log for this note (requests, results, sizes, error bodies; kept a week):\n' + (netLines && netLines.trim() ? netLines : '(none in the log)\n');
  return s;
}

module.exports = {
  AUTO_MS,
  SENDING_STALE_MS,
  LOG_MAX,
  OWNED,
  Delivery,
  wantSent,
  assistant,
  chosenSince,
  waitingSince,
  waits,
  notSent,
  wantAssistant,
  waitsSince,
  dropAssistant,
  confirm,
  meantForAssistant,
  recordedAt,
  anchor,
  fresh,
  sent,
  sending,
  transcribed,
  delivery,
  beginSend,
  delayMs,
  sendFailed,
  sendDone,
  noLink,
  unanswered,
  settle,
  speechFailed,
  againAt, againMs, speechBegins, speechCut,
  speechDone,
  log,
  event,
  merge,
  asks, ask,
  when,
  waitReason,
  status,
  badge,
  details,
};
