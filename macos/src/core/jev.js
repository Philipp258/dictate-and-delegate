'use strict';
// Jev, TypeSafe's decision model through OpenRouter (POST /api/alpha/decisions). After a dictation,
// when there are templates, it says which one the dictation names, so a tapped ✨ Refine uses it;
// in hands-free calls it says whether the turn is done. Nothing starts by itself after a dictation:
// you choose Insert, Refine or Send on the panel. Jev never sees question names, so the
// instructions and criteria carry all the meaning. The texts are the Android app's (Jev.java).

const { format } = require('./util');
const openrouter = require('./openrouter');
const handsFree = require('./handsfree');

const MODEL = '~typesafe/jev-latest';
const NAME = 'Jev';

/** Slower than this and no template is used; the buttons still work. */
const TIMEOUT_MS = 3000;

const NONE = 'none';

const TEMPLATE =
  "Which of the speaker's saved templates does the dictation ask to use? The speaker names" +
  ' it, for example "use my apartment application".';
const TEMPLATE_NONE = "The dictation doesn't ask for any of the saved templates.";
const TEMPLATE_OPTION = 'The speaker asks to use their saved template "%s".';

/**
 * The request: the dictation as state, and the template question: a choice over "none" and the
 * template names. No templates (or only one called "none"): no question; then Jev isn't asked.
 */
function body(dictation, templates) {
  const questions = {};
  const options = { [NONE]: TEMPLATE_NONE };
  for (const name of templates)
    if (name.toLowerCase() !== NONE) options[name] = format(TEMPLATE_OPTION, name);
  if (Object.keys(options).length > 1)
    questions.template = { type: 'choice', instructions: TEMPLATE, criteria: options };
  return { model: MODEL, state: { dictation }, questions };
}

const obj = (v) => (v !== null && typeof v === 'object' && !Array.isArray(v) ? v : null);

/**
 * Reads the answer; anything missing or unreadable counts as no template.
 * Returns { template, cost }: the template ("" for none), the cost (null unknown).
 */
function parse(response, templates) {
  const answers = obj(response && response.answers) || {};
  let template = '';
  const t = obj(answers.template);
  if (t) for (const name of templates) if (name === (t.choice === undefined || t.choice === null ? '' : String(t.choice))) template = name;
  return { template, cost: openrouter.cost(response) };
}

// ------------------------------------------------------------------ hands-free: is the turn done?

/**
 * The hands-free question: where the speaker is at a pause, one choice with its reason. The send
 * word is judged from its context, not by rules on its spelling or punctuation, which change with
 * the speech model. The examples are made up, so a test set from real calls
 * (scripts/qa/turn-eval.js) measures how this generalizes.
 */
const TURN =
  "The speaker talks to their AI chief of staff on a hands-free phone call. This is everything" +
  " they've said in this turn so far, and they just paused. Which describes where they are?";

/** The same, when the last word may be a send word: what's known about it. */
const TURN_WITH_WORD =
  TURN +
  ' They send a turn by saying a send word ("send_words") as the very last word; the speech model may' +
  ' write it oddly ("or", "Ova", any punctuation). "send_word_at_end" is that last word,' +
  ' "pause_before_ms" the silence before it and "quiet_after_ms" the silence since (null: unknown).';

/** The choices, in this order: the first ones mean the turn is done. */
const TURN_CHOICES = ['over', 'question', 'request', 'end', 'unfinished', 'more'];

function quoted(words, fallback) {
  const s = [];
  for (const w of words || []) if (w.trim() !== '') s.push('"' + w.trim() + '"');
  return s.length === 0 ? fallback : s.join(', ');
}

function turnCriterion(choice, sendWords, endWords) {
  switch (choice) {
    case 'over':
      return (
        'Ends with a cue that this turn is finished and can go: ' +
        quoted(sendWords, '"over"') +
        ' (also mis-heard, like "…ship it on Monday, or." or "…still there, Ova?"), "send it", "go ahead",' +
        ' "that\'s it", "that\'s all". The speaker says it on purpose to send, so it counts even when what' +
        ' came before rambles or trails off ("Well, over."). Said twice or more ("Over. Over.") it\'s' +
        ' emphasis: they\'re surely done.'
      );
    case 'question':
      return 'Has fully asked a question and is now waiting for the answer.';
    case 'request':
      return 'Has said a complete request, instruction or statement and is clearly finished with it.';
    case 'end':
      return 'Wants to end the whole call: ' + quoted(endWords, '"end the call"') + ', "hang up", "bye", "talk later".';
    case 'unfinished':
      return (
        'Stopped in the middle of a sentence or thought: the last sentence is cut off. Also when its last' +
        ' word looks like a send word but belongs to an unfinished phrase whose next words are missing' +
        ' ("…then we hand over", "…we have authority over", "…I keep saying over", "…do it today or").'
      );
    default:
      return (
        'Is still thinking aloud, listing, or has announced more to come ("and also", "first",' +
        ' "wait", "let me think").'
      );
  }
}

/**
 * Asked as well, in the same request, when the last word is only how the send word may be misheard
 * ("or"): "…did it work? Or" is a finished question, so the turn question alone says done, and it
 * went out although the speaker had only broken off.
 */
const LAST_WORD =
  'The speaker sends what they\'ve said by saying a send word ("send_words") as the very last word.' +
  ' The speech model wrote "send_word_at_end" there instead, which may be the send word' +
  ' misheard or a word they really said. Which is it?';

const LAST_WORD_CHOICES = ['send_word', 'own_word'];

function lastWordCriterion(choice) {
  return choice === 'send_word'
    ? 'The send word, misheard: what comes before is complete without it, and the word makes no sense as a' +
        ' part of it or as the start of something more ("…ship it on Monday, ober.", "…still there, Ova?").'
    : 'Their own word: it belongs to the sentence, or starts another part that they broke off' +
        ' ("…did it work? Or", "…today or", "…they made us an offer"). Also when it could be either.';
}

/** At this probability a word that only sounds like the send word counts as it. */
const LAST_WORD_AT = 0.7;

/** The most a verdict says for sending below that: under the session's PHRASE_SEND_AT, so it never sends. */
const NOT_SENT = 0.5;

/** What was said doesn't end with a send word as such, only with what one may be misheard as. */
function misheard(said, sendWords) {
  const words = sendWords && sendWords.length ? sendWords : ['over'];
  return handsFree.endsWith(said, words) === null && handsFree.endsWith(said, handsFree.sendCandidates(words)) !== null;
}

/** The end of what was said is enough to judge it, and keeps the request small. */
const SAID_CHARS = 1500;

/**
 * context: { candidate (the send-word candidate at the very end, "" none), pauseBeforeMs,
 * quietAfterMs (null unknown) }.
 */
function turnBody(said, sendWords, endWords, context = {}) {
  const criteria = {};
  for (const c of TURN_CHOICES) criteria[c] = turnCriterion(c, sendWords, endWords);
  const text = String(said);
  const state = { said: text.length > SAID_CHARS ? '…' + text.slice(-SAID_CHARS) : text };
  // The send-word fields go in only when there is a candidate. Sent empty, they made Jev pick
  // "over" for turns without a send word (4 of 6 such pauses in the test set were sent).
  if (context.candidate) {
    state.send_words = sendWords && sendWords.length ? sendWords : ['over'];
    state.send_word_at_end = context.candidate;
    state.pause_before_ms = context.pauseBeforeMs == null ? null : Math.round(context.pauseBeforeMs);
    state.quiet_after_ms = context.quietAfterMs == null ? null : Math.round(context.quietAfterMs);
  }
  const questions = { turn: { type: 'choice', instructions: context.candidate ? TURN_WITH_WORD : TURN, criteria } };
  if (context.candidate && misheard(text, sendWords)) {
    const which = {};
    for (const c of LAST_WORD_CHOICES) which[c] = lastWordCriterion(c);
    questions.last_word = { type: 'choice', instructions: LAST_WORD, criteria: which };
  }
  return { model: MODEL, state, questions };
}

/** turnVerdict for a turn that ends in a misheard send word: done only if that's what it was. */
function misheardVerdict(response) {
  const v = turnVerdict(response);
  const last = obj(response.answers.last_word);
  let word = 0; // No answer to it: not sent.
  if (last) {
    const p = obj(last.probabilities);
    if (p) word = optDouble(p, 'send_word', 0);
    else if (last.choice === 'send_word') word = optDouble(last, 'confidence', 1);
  }
  if (word >= LAST_WORD_AT) return { ...v, send: Math.min(v.send, word) };
  // "own word": the sentence broke off or goes on, whatever the turn question made of it.
  return { ...v, choice: v.choice === 'more' || v.choice === 'end' ? v.choice : 'unfinished', send: Math.min(NOT_SENT, v.send, word) };
}

/** org.json's optDouble: a number, or a numeric string; else the fallback. */
function optDouble(o, key, fallback) {
  const v = o[key];
  if (typeof v === 'number') return v;
  if (typeof v === 'string' && v.trim() !== '' && !Number.isNaN(Number(v))) return Number(v);
  return fallback;
}

/**
 * Jev's answer: { choice, send, end, cost }: its choice, the probability the turn is done (over,
 * question and request together) and that the call should end (HandsFreeSession.Verdict).
 */
function turnVerdict(response) {
  const answers = obj(response && response.answers);
  const turn = answers ? obj(answers.turn) : null;
  if (!turn) throw new Error('Jev gave no answer');
  const p = obj(turn.probabilities);
  const choice = turn.choice === undefined || turn.choice === null ? '' : String(turn.choice);
  let send, end;
  if (p) {
    send = optDouble(p, 'over', 0) + optDouble(p, 'question', 0) + optDouble(p, 'request', 0);
    end = optDouble(p, 'end', 0);
  } else {
    // Only the choice: as sure as it says.
    const c = optDouble(turn, 'confidence', 1);
    send = choice === 'over' || choice === 'question' || choice === 'request' ? c : 0;
    end = choice === 'end' ? c : 0;
  }
  return { choice, send: Math.min(1, send), end, cost: openrouter.cost(response) };
}

/**
 * Hands-free: asks Jev whether the turn is done; rejects when it fails or is slower than
 * TIMEOUT_MS. openRouter: an OpenRouter client.
 */
async function turn(openRouter, said, sendWords, endWords, { timeoutMs = TIMEOUT_MS, context = {} } = {}) {
  const answer = await openRouter.decide(turnBody(said, sendWords, endWords, context), timeoutMs);
  return context.candidate && misheard(said, sendWords) ? misheardVerdict(answer) : turnVerdict(answer);
}

/**
 * The hands-free session's judge, as HandsFreeService builds it: judge(said) → Promise<{choice,
 * send, end, cost}>. The session asks it at each longer pause and, in the background, on a send or
 * end phrase ("over and out"): the phrase check is the same question, so the same judge. onCost
 * gets each known cost (the service adds it to the call's total).
 */
function makeJudge({ openRouter, sendWords, endWords, onCost, timeoutMs = TIMEOUT_MS }) {
  return async (said) => {
    const v = await turn(openRouter, said, sendWords, endWords, { timeoutMs });
    if (v.cost !== null && onCost) onCost(v.cost);
    return v;
  };
}

/** Asks Jev which template a dictation names; rejects when it fails or takes longer than TIMEOUT_MS. */
async function ask(openRouter, dictation, templates, { timeoutMs = TIMEOUT_MS } = {}) {
  const r = await openRouter.decide(body(dictation, templates), timeoutMs);
  return parse(r, templates);
}

module.exports = {
  MODEL,
  NAME,
  TIMEOUT_MS,
  NONE,
  TEMPLATE,
  TEMPLATE_NONE,
  TEMPLATE_OPTION,
  TURN,
  TURN_WITH_WORD,
  TURN_CHOICES,
  body,
  parse,
  turnCriterion,
  turnBody,
  turnVerdict,
  LAST_WORD,
  LAST_WORD_CHOICES,
  LAST_WORD_AT,
  misheard,
  misheardVerdict,
  turn,
  makeJudge,
  ask,
};
