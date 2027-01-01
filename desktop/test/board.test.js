'use strict';
// The small window as a bar: how it stands, without the text.
const test = require('node:test');
const assert = require('node:assert/strict');
const { EventEmitter } = require('events');
const { Board } = require('../src/core/board');
const { Chat, Item, NOBODY, HEARD } = require('../src/core/chat');

const SAID = 'How long do I boil eggs?', ANSWER = 'About six minutes.';

/** A board over other apps, on a recording with an assistant whose parts a test changes. */
function board({ asBar = true, assistant = 0 } = {}) {
  const chat = new Chat(), view = { phase: 'RECORDING', line: 'OPEN', assistant, aloud: true, every: 0, into: '', speaking: false, sending: false, live: null };
  const s = { id: 'a', chat, view, heard: true, recordedMs: 84_000, problem: '', instead: '', entry: null };
  const kept = { asBar };
  const hub = Object.assign(new EventEmitter(), {
    seenNow: new Set(),
    of: (id) => (id ? { ...s, id } : null),
    offered: () => [0],
    robot: () => ({ image: 0, color: '#6ea8ff' }),
    name: () => 'Ada',
    names: () => 'Ada',
    sendWords: () => ['over'],
    kind: () => '',
    seen: () => {},
    filling: () => false,
    run: (fn) => fn(),
    along: () => [],
    choose: (a) => (view.assistant = a),
  });
  const shell = {
    attached: () => [],
    keys: () => ({}),
    autoInsert: () => false,
    asBar: (want) => (want === undefined ? kept.asBar : (kept.asBar = want)),
  };
  const b = new Board({ hub, shell, over: true });
  b.show('a');
  const add = (o) => chat.add(Object.assign(new Item(), { at: 1 }, o));
  return { b, s, view, kept, ask: (sent) => add({ who: 'ME', text: SAID, request: 'q', handedTo: 0, sent }), answer: (o) => add({ who: 'ASSISTANT', number: 0, text: ANSWER, request: 'q', fresh: true, ...o }) };
}

const state = (b) => b.state().row.find((x) => x.k === 'state');

test('theBarHasTheWordsYouAreSayingThenHowItStandsAndNeverAnAnswer', () => {
  const { b, s, view, ask, answer } = board();
  const says = (text) => {
    assert.equal(state(b).text, text);
    assert.doesNotMatch(JSON.stringify([b.state().row, b.state().line]), /six minutes/);
  };
  says('Listening');
  view.live = { who: 'ME', number: 0, text: SAID, lang: '', tr: '', on: 0 };
  says(SAID);
  assert.equal(state(b).end, true, 'the last words count');
  view.sending = true;
  says('Sending…');
  Object.assign(view, { live: null, sending: false });
  const asked = ask('THERE');
  says('Ada is answering…');
  asked.sent = 'ANSWERED';
  const answered = answer();
  view.speaking = true;
  says('Reading aloud');
  view.speaking = false;
  says('Ada answered. Show it');
  answered.heard = HEARD;
  says('Listening');
  answer({ insert: true, title: 'Recipe' });
  says('Recipe is ready. Show it');
  s.problem = 'No connection';
  says('No connection');
  assert.equal(state(b).time, '', 'what goes wrong has the room of the time');
});

test('aMessageThatFailedCanBeSentAgainFromTheBar', () => {
  const { b, ask } = board();
  ask('FAILED').why = 'no internet';
  const { color, act, arg } = state(b);
  assert.deepEqual([color, act, arg], ['bad', 'sendAgain', 'q']);
});

test('whatHappensNowStandsBeforeWhatWaitsForYou', () => {
  const { b, s, view, ask, answer } = board();
  ask('FAILED').why = 'no internet';
  ask('ANSWERED').request = 'q2';
  assert.match(state(b).text, /no internet|No internet/, 'an earlier message that failed is told too');
  s.chat.items[0].sent = 'ANSWERED';
  answer();
  answer({ heard: HEARD });
  assert.equal(state(b).text, 'Ada answered. Show it', 'the first one was never heard');
  answer({ insert: true, title: 'Recipe' });
  view.live = { who: 'ME', number: 0, text: SAID, lang: '', tr: '', on: 0 };
  assert.equal(state(b).text, SAID);
  view.live = null;
  view.speaking = true;
  assert.equal(state(b).text, 'Reading aloud');
});

test('theBarIsOnlyForTalkingWithAnAssistant', () => {
  assert.equal(board({ assistant: NOBODY }).b.state().bar, false);
  const { b, kept } = board({ assistant: NOBODY });
  b.act('choose', 0);
  assert.equal(b.state().bar, false, 'chosen while its text is in view: that stays');
  assert.equal(kept.asBar, true, 'the next talk begins as you had it');
  const dictated = board({ assistant: NOBODY });
  dictated.b.state();
  dictated.s.view = null;
  assert.equal(dictated.b.state().bar, false, 'its text can be inserted after Stop');
});

test('oneButtonGoesThroughTheThreeSizes', () => {
  const { b, s, view } = board({ asBar: false });
  const size = () => (b.state().bar ? 'bar' : b.state().expanded ? 'whole' : 'small');
  const press = () => b.act(b.state().row.find((x) => ['expand', 'bar'].includes(x.act) || (x.act === 'show' && x.k === 'round')).act);
  const seen = [size()];
  for (let n = 0; n < 3; n++) {
    press();
    seen.push(size());
  }
  assert.deepEqual(seen, ['small', 'whole', 'bar', 'small']);
  view.assistant = NOBODY;
  press();
  press();
  assert.equal(size(), 'small', 'a dictation has no bar');
  assert.ok(s.view);
});

test('theSizeYouChoseIsKeptForTheNextTalk', () => {
  const { b, kept } = board({ asBar: false });
  assert.equal(b.state().bar, false);
  b.act('bar');
  assert.deepEqual([b.state().bar, kept.asBar], [true, true]);
  b.show('b');
  assert.equal(b.state().bar, true);
  b.act('show');
  assert.deepEqual([b.state().bar, kept.asBar], [false, false]);
});

test('whatYouCannotSeeInTheBarIsToldThere', () => {
  const { b, s, view } = board();
  view.every = 180;
  s.computerSound = true;
  assert.deepEqual([state(b).every, state(b).computer], ['3 min', true]);
  view.live = { who: 'ME', number: 0, text: SAID, lang: '', tr: '', on: 0 };
  let now = 0;
  b.clock = () => now;
  s.instead = 'Another service writes';
  assert.equal(state(b).text, 'Another service writes', 'before your words, for a moment');
  now = 7000;
  assert.equal(state(b).text, SAID);
});

test('aDictationGivenToAnAssistantAfterStopKeepsItsText', () => {
  const { b, s, view } = board({ assistant: NOBODY });
  b.state();
  s.view = null;
  b.state();
  s.view = Object.assign(view, { assistant: 0 });
  assert.equal(b.state().bar, false);
});

test('theBarStaysAfterStop', () => {
  const { b, s, ask } = board();
  ask('THERE');
  b.state();
  s.view = null;
  assert.equal(b.state().bar, true);
  assert.equal(state(b).text, 'Ada is answering…');
  assert.deepEqual(b.state().row.filter((x) => x.act && x.k !== 'state').map((x) => x.act), ['more', 'show', 'close']);
});

test('afterStopTheBarSaysWhatIsNotWrittenDown', () => {
  const { b, s } = board();
  b.state();
  s.chat.add(Object.assign(new Item(), { who: 'GAP', at: 2, part: 0, from: 0, to: 4000, why: 'no internet' }));
  s.recordedMs = 90_000;
  assert.match(state(b).text, /4 s without live text/, 'also while you talk, when nothing else is to be said');
  s.view = null;
  const { text, color, act } = state(b);
  assert.match(text, /4 s not written down yet: no internet\. Click to try again\./);
  assert.deepEqual([color, act], ['bad', 'again']);
  b.hub.filling = () => true;
  assert.match(state(b).text, /being written down/);
});

test('aProblemThatCannotBeTriedAgainBringsTheTextBack', () => {
  const { b, s } = board();
  s.problem = 'No connection';
  assert.equal(state(b).act, 'show');
  s.again = true;
  assert.equal(state(b).act, 'tryAgain');
});

test('whatCameLastStandsFirstInTheBar', () => {
  const { b, s, ask, answer } = board();
  ask('FAILED').why = 'no internet';
  Object.assign(ask('ANSWERED'), { request: 'q2' });
  const answered = answer({ request: 'q2' });
  assert.equal(state(b).text, 'Ada answered. Show it', 'an older failure does not hide it');
  answered.fresh = false;
  assert.match(state(b).text, /no internet/i, 'seen: now the failure');
  s.chat.items[0].sent = 'ANSWERED';
  answered.fresh = true;
  s.view = null;
  const gap = Object.assign(new Item(), { who: 'GAP', at: 2, part: 0, from: 0, to: 4000 });
  s.chat.add(gap);
  assert.match(state(b).text, /4 s not written down yet/, 'your last words after it');
  answer({ request: 'q2' });
  assert.match(state(b).text, /4 s not written down yet/, 'named for a moment');
  b.clock = () => Date.now() + 7000;
  assert.equal(state(b).text, 'Ada answered. Show it');
});

test('aNewerAnswerStandsBeforeAFailureAlsoWhileATextWaits', () => {
  const { b, ask, answer } = board();
  answer({ insert: true, title: 'Recipe', request: 'q0' });
  ask('FAILED').why = 'no internet';
  assert.match(state(b).text, /no internet/i);
  Object.assign(ask('ANSWERED'), { request: 'q2' });
  answer({ request: 'q2' });
  assert.equal(state(b).text, 'Recipe is ready. Show it');
});

test('theBarNamesAStretchWithoutLiveTextForAMoment', () => {
  const { b, s, view } = board();
  let now = 0;
  b.clock = () => now;
  view.live = { who: 'ME', number: 0, text: SAID, lang: '', tr: '', on: 0 };
  s.chat.add(Object.assign(new Item(), { who: 'GAP', at: 2, part: 0, from: 0, to: 4000 }));
  assert.equal(state(b).text, SAID);
  now = 60_000;
  view.live = null;
  assert.match(state(b).text, /4 s without live text/, 'once it can be read');
  now += 6001;
  assert.equal(state(b).text, 'Listening');
  b.show('b'); // Another talk, whose stretch has the same number.
  b.state();
  b.act('bar');
  assert.match(state(b).text, /4 s without live text/);
});

test('afterTheMomentTheBarIsDrawnAnewAlsoAfterStop', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const { b, s, answer } = board();
  let now = 0, drawn = '';
  b.clock = () => now;
  b.state();
  s.chat.add(Object.assign(new Item(), { who: 'GAP', at: 2, part: 0, from: 0, to: 4000 }));
  answer();
  s.view = null;
  b.on('change', () => (drawn = state(b).text));
  assert.match(state(b).text, /4 s not written down yet/);
  now = 6050;
  t.mock.timers.tick(6050);
  assert.equal(drawn, 'Ada answered. Show it');
});

test('theCameraTakesOnePerClickAndWhatBecameOfItLeadsToTheList', () => {
  for (const asBar of [true, false]) {
    const { b, s } = board({ asBar });
    let taken = 0;
    const waiting = [];
    Object.assign(b.shell, { screenshot: () => taken++, attached: () => waiting });
    const camera = () => b.state().row.find((x) => x.act === 'screenshot');
    assert.equal(camera().k, 'round');
    b.act('screenshot');
    assert.equal(taken, 1);
    waiting.push({ id: 'f', name: 'Screenshot 1' });
    b.say('Screenshot added', false, 'attach');
    assert.equal(camera().count, 1);
    const line = asBar ? state(b) : b.state().line;
    assert.deepEqual([line.text, line.act], ['Screenshot added', 'attach']);
    b.act('attach');
    assert.equal(b.state().bar, false, 'the list stands where the text is');
    assert.equal(b.state().picker.choices[0].act, 'detach');
    b.hub.emit('told', { id: 'another', text: 'Not this one', bad: true });
    assert.equal(b.message.text, 'Screenshot added');
    b.hub.emit('told', { id: 'a', text: "It didn't get through", bad: true });
    assert.equal(b.message.bad, true);
    s.view = null;
    assert.equal(camera(), undefined, 'only while it records');
  }
});

test('aRecordingOfTheScreenThatWaitsHasItsLineAndOnlyItsOwnButtonsActOnIt', () => {
  const { b, s } = board({ asBar: false }), done = [];
  Object.assign(b.hub, { sendScreen: (id, to) => done.push('send ' + id + (to ?? '')), deleteScreen: (id) => done.push('delete ' + id) });
  const r = { offer: true, there: true, id: 'v', going: true, ms: 72_000, why: '', failed: false, to: [0], named: false, sending: false };
  s.screen = r;
  assert.equal(b.state().strip, null, 'not while it goes on');
  s.screen = { ...r, going: false };
  assert.deepEqual([b.state().strip.text, b.state().strip.note, b.state().strip.send], ['Screen recording · 1:12', '', 'Send']);
  s.screen = { ...r, going: false, named: true, why: '10 minutes are the most.' };
  assert.deepEqual([b.state().strip.note, b.state().strip.send], ['10 minutes are the most.', 'Send to Ada']);
  s.screen = { ...r, going: false, failed: true };
  assert.equal(b.state().strip.note, 'not sent');
  b.act('screenSend', 'another');
  b.act('screenDelete', 'another');
  assert.deepEqual(done, []);
  b.act('screenSend', 'v');
  b.act('screenDelete', 'v');
  assert.deepEqual(done, ['send a', 'delete a']);
  s.screen = { ...r, going: false, to: [0, 1], named: true };
  b.act('screenSend', 'v');
  assert.deepEqual([done.length, b.state().strip.choose.map((c) => c.a)], [2, [0, 1]], 'with several who take it you say which');
  b.act('screenTo', 1);
  assert.deepEqual([done[2], b.state().strip.choose], ['send a1', null]);
  s.screen = { ...r, going: false, to: [] };
  assert.deepEqual([b.state().strip.send, b.state().strip.note], ['', 'No connected assistant takes screen recordings. It stays here.']);
});

test('whatBecameOfARecordingOfTheScreenIsSaidAsItIs', () => {
  const { b, s, ask } = board({ asBar: false }), why = "The screen recording couldn't be looked at: no helper. Your assistant has your words and the video.";
  const i = ask('THERE');
  i.why = why;
  const shown = () => JSON.stringify(b.state());
  assert.match(shown(), /Ada waits: The screen/);
  s.chat.add(Object.assign(new Item(), { who: 'ME', text: 'Screen recording · 0:05', at: 2, screen: 'v', request: 'q', handedTo: 0, sent: 'THERE', why }));
  assert.ok(shown().includes(why));
  assert.doesNotMatch(shown(), /waits: /);
});

test('whatBelongsToARecordingOfTheScreenSaysSo', () => {
  const { b, s } = board({ asBar: false }), add = (text, held) => s.chat.add(Object.assign(new Item(), { who: 'ME', text, at: 1, held }));
  add('Here.', 'v');
  add('And here.', 'v');
  const marks = () => b.state().places.chat.rows.map((r) => r.mark);
  assert.deepEqual(marks(), ['', 'Goes with the screen recording']);
  s.chat.items.forEach((i) => (i.held = '-'));
  assert.equal(marks().at(-1), 'Not sent: the screen recording was deleted');
});
