'use strict';
// JevTest.java, and the hands-free judge (Jev.turnBody/turnVerdict).
const test = require('node:test');
const assert = require('node:assert/strict');
const Jev = require('../src/core/jev');

const templates = ['Apartment application', 'Weekly update'];

test('theRequestAsksOnlyWhichTemplate', () => {
  const r = Jev.body('use my weekly update, shipped the panel', templates);
  assert.equal(r.model, Jev.MODEL);
  assert.equal(r.state.dictation, 'use my weekly update, shipped the panel');
  // Only the template, as a choice over "none" and the user's template names: nothing about
  // refining or the assistant (you choose those on the panel).
  assert.deepEqual(Object.keys(r.questions), ['template']);
  const q = r.questions.template;
  assert.equal(q.type, 'choice');
  assert.equal(q.instructions, Jev.TEMPLATE);
  assert.deepEqual(Object.keys(q.criteria), ['none', 'Apartment application', 'Weekly update']);
  assert.equal(q.criteria.none, Jev.TEMPLATE_NONE);
  assert.ok(q.criteria['Weekly update'].includes('"Weekly update"'));
  // No templates (or only one called "none"): no question.
  assert.deepEqual(Jev.body('x', []).questions, {});
  assert.deepEqual(Jev.body('x', ['None']).questions, {});
});

test('theTemplateIsReadAndUnknownsIgnored', () => {
  const r = JSON.parse(
    '{"answers": {"template": {"type": "choice", "choice": "Weekly update", "confidence": 0.9}},' +
      ' "usage": {"cost": 1.9404e-05}}',
  );
  assert.deepEqual(Jev.parse(r, templates), { template: 'Weekly update', cost: 0.000019404 });
  // "none", a name the user doesn't have, a missing answer, nonsense: no template.
  assert.deepEqual(Jev.parse(JSON.parse('{"answers": {"template": {"choice": "Invoice"}}}'), templates), { template: '', cost: null });
  assert.equal(Jev.parse(JSON.parse('{"answers": {"template": {"choice": "none"}}}'), templates).template, '');
  assert.equal(Jev.parse(JSON.parse('{"answers": {"template": "Weekly update"}}'), templates).template, '');
  assert.equal(Jev.parse({}, templates).template, '');
  assert.equal(Jev.parse(null, templates).template, '');
});

// ------------------------------------------------------------------ hands-free (no Java test class)

test('theTurnQuestionNamesTheSendAndEndWords', () => {
  const b = Jev.turnBody('book a table over and out', ['over and out'], ['end the call', ' ']);
  assert.equal(b.model, Jev.MODEL);
  assert.equal(b.state.said, 'book a table over and out');
  const turn = b.questions.turn;
  assert.equal(turn.type, 'choice');
  assert.equal(turn.instructions, Jev.TURN);
  assert.deepEqual(Object.keys(turn.criteria), Jev.TURN_CHOICES);
  assert.ok(turn.criteria.over.startsWith('Ends with a cue that this turn is finished and can go: "over and out" (also mis-heard'), turn.criteria.over);
  assert.ok(turn.criteria.over.includes('Said twice or more ("Over. Over.")'));
  assert.equal(turn.criteria.end, 'Wants to end the whole call: "end the call", "hang up", "bye", "talk later".');
  // Without words, the defaults.
  const none = Jev.turnBody('x', [], []).questions.turn.criteria;
  assert.ok(none.over.includes(': "over" (also mis-heard'));
  assert.ok(none.end.includes(': "end the call", "hang up"'));
});

test('aSendWordAtTheEndComesWithWhatsKnownAboutItAndOnlyThen', () => {
  // Without a candidate Jev gets what it always got: given empty, the fields made it say "over".
  const plain = Jev.turnBody('The shop opens at ten.', ['over'], ['end the call']);
  assert.deepEqual(plain.state, { said: 'The shop opens at ten.' });
  assert.equal(plain.questions.turn.instructions, Jev.TURN);
  const b = Jev.turnBody('The tea is cold by now, or.', ['over'], ['end the call'], { candidate: 'or', pauseBeforeMs: 640.4, quietAfterMs: null });
  assert.deepEqual(b.state, { said: 'The tea is cold by now, or.', send_words: ['over'], send_word_at_end: 'or', pause_before_ms: 640, quiet_after_ms: null });
  assert.equal(b.questions.turn.instructions, Jev.TURN_WITH_WORD);
  // A long turn: its end is enough.
  const long = Jev.turnBody('x'.repeat(3000) + ' over', ['over'], [], { candidate: 'over' });
  assert.equal(long.state.said.length, 1501);
  assert.ok(long.state.said.endsWith(' over'));
});

test('onlyAMishearingIsAskedAboutAndInTheSameRequest', () => {
  const ask = (said, words, candidate) => Object.keys(Jev.turnBody(said, words, [], { candidate }).questions);
  assert.deepEqual(ask('Did it work? Or', ['over'], 'or'), ['turn', 'last_word']);
  assert.deepEqual(ask('They made us an offer.', ['over'], 'offer'), ['turn', 'last_word']);
  // The send word itself, another send word, or no candidate: as before.
  assert.deepEqual(ask('Did it work? Over.', ['over'], 'over'), ['turn']);
  assert.deepEqual(ask('Did it work? Or', ['send it'], ''), ['turn']);
  assert.deepEqual(ask('Did it work? Or', ['or'], 'or'), ['turn']);
  const q = Jev.turnBody('Did it work? Or', ['over'], [], { candidate: 'or' }).questions.last_word;
  assert.equal(q.type, 'choice');
  assert.equal(q.instructions, Jev.LAST_WORD);
  assert.deepEqual(Object.keys(q.criteria), ['send_word', 'own_word']);
});

test('aMishearingSendsOnlyWhenJevSaysItWasTheSendWord', async () => {
  const done = { choice: 'question', probabilities: { question: 0.95, unfinished: 0.05 } };
  const turn = (said, candidate, answers) => Jev.turn({ decide: async () => ({ answers, usage: { cost: 0.00003 } }) }, said, ['over'], [], { context: { candidate } });
  // "…did it work? Or" went out although the speaker had only broken off.
  const own = await turn('Did it work? Or', 'or', { turn: done, last_word: { choice: 'own_word', probabilities: { send_word: 0.1, own_word: 0.9 } } });
  assert.deepEqual(own, { choice: 'unfinished', send: 0.1, end: 0, cost: 0.00003 });
  assert.equal((await turn('Did it work? Or', 'or', { turn: done, last_word: { probabilities: { send_word: 0.69 } } })).choice, 'unfinished');
  const word = await turn('Ship it on Monday, ober', 'ober', { turn: done, last_word: { choice: 'send_word', probabilities: { send_word: 0.8 } } });
  assert.deepEqual([word.choice, word.send], ['question', 0.8]);
  assert.equal((await turn('Did it work? Or', 'or', { turn: done, last_word: { choice: 'send_word' } })).send, 0.95);
  // No answer to it: not sent.
  assert.equal((await turn('Did it work? Or', 'or', { turn: done })).send, 0);
  // Ending the call stays ending the call, and "over" itself is as it was.
  assert.equal((await turn('Bye or', 'or', { turn: { choice: 'end', probabilities: { end: 0.9 } } })).choice, 'end');
  assert.equal((await turn('Did it work? Over', 'over', { turn: done })).send, 0.95);
});

test('theVerdictAddsUpTheDoneChoices', () => {
  const v = Jev.turnVerdict({
    answers: { turn: { choice: 'question', probabilities: { over: 0.2, question: 0.5, request: 0.2, end: 0.05, more: 0.05 } } },
    usage: { cost: 0.00002 },
  });
  assert.equal(v.choice, 'question');
  assert.ok(Math.abs(v.send - 0.9) < 1e-9);
  assert.equal(v.end, 0.05);
  assert.equal(v.cost, 0.00002);
  // Never above 1; only the choice: as sure as it says.
  assert.equal(Jev.turnVerdict({ answers: { turn: { choice: 'over', probabilities: { over: 0.7, request: 0.6 } } } }).send, 1);
  const only = Jev.turnVerdict({ answers: { turn: { choice: 'end', confidence: 0.85 } } });
  assert.deepEqual(only, { choice: 'end', send: 0, end: 0.85, cost: null });
  assert.equal(Jev.turnVerdict({ answers: { turn: { choice: 'request' } } }).send, 1);
  assert.throws(() => Jev.turnVerdict({ answers: {} }), /Jev gave no answer/);
});

test('theJudgeAsksJevAndReportsTheCost', async () => {
  const bodies = [];
  const openRouter = {
    async decide(body, timeoutMs) {
      bodies.push({ body, timeoutMs });
      return { answers: { turn: { choice: 'over', probabilities: { over: 0.9 } } }, usage: { cost: 0.00002 } };
    },
  };
  const costs = [];
  const judge = Jev.makeJudge({ openRouter, sendWords: ['over and out'], endWords: ['end the call'], onCost: (c) => costs.push(c) });
  const v = await judge('that is all over and out');
  assert.deepEqual(v, { choice: 'over', send: 0.9, end: 0, cost: 0.00002 });
  assert.deepEqual(costs, [0.00002]);
  assert.equal(bodies[0].timeoutMs, Jev.TIMEOUT_MS);
  assert.equal(bodies[0].body.state.said, 'that is all over and out');
});

test('aDoubtfulLastWordNeverReachesTheSessionsSendThreshold', async () => {
  const { HandsFreeSession } = require('../src/core/handsfree-session');
  const at = async (p, choice = 'send_word') =>
    Jev.turn({ decide: async () => ({ answers: { turn: { choice: 'question', probabilities: { question: 0.95 } }, last_word: { choice, probabilities: { send_word: p } } } }) }, 'Did it work? Or', ['over'], [], { context: { candidate: 'or' } });
  for (const p of [0, 0.3, 0.6, 0.65, 0.699]) {
    const v = await at(p);
    assert.ok(v.send < HandsFreeSession.PHRASE_SEND_AT, p + ' → ' + v.send);
    assert.equal(v.choice, 'unfinished');
  }
  assert.ok((await at(0.7)).send >= HandsFreeSession.PHRASE_SEND_AT);
});
