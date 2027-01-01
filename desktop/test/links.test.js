'use strict';
// The assistants' links as the app uses them: setting up, two at once, what 1.2.0 had, where what comes
// goes. The connection itself: link-client.test.js.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const links = require('../src/core/link');
const writer = require('../src/core/writer');
const assistants = require('../src/core/assistants');
const flow = require('../src/core/note-flow');
const { FilePrefs } = require('../src/core/store');
const { HistoryEntry } = require('../src/core/history-entry');
const { waitFor } = require('../src/core/util');
const { app } = require('./support/app');
const { FileRefused } = require('../src/core/link-client');
const { linkServer } = require('./support/link-server');

const CHAT = '11111111-2222-3333-4444-555555555555';

/** A hub that knows one chat's messages and writes down what it's told. */
function hub() {
  const h = {
    told: [],
    knows: (r) => links.chatOf(r) === CHAT,
    came: (from, n, to, ofCall, text, insert, title) => (h.told.push(['came', from, to, text, insert, title]), true),
    sent: (chat, request, state, why) => h.told.push(['sent', chat, request, state, why]),
    connection: (a, trouble) => h.told.push(['connection', a, trouble]),
    callWith: () => -1,
  };
  return h;
}

async function server(t, more = {}) {
  const s = Object.assign(await linkServer(), more);
  t.after(() => s.close());
  return s;
}

test('twoAssistantsEachBehindItsOwnLink', async (t) => {
  const a = await server(t), b = await server(t, { name: 'Bea' }), ctx = app(t, { hub: hub() });
  assert.equal(await links.connect(ctx, 0, a.link()), 'Ada');
  assert.equal(await links.connect(ctx, 1, b.link()), 'Bea');
  assert.equal(ctx.vault.get('linkAddress'), a.link());
  assert.equal(ctx.vault.get('a2.linkAddress'), b.link());
  assert.deepEqual(assistants.names(ctx), ['Ada', 'Bea']);
  assert.notEqual(links.identity(ctx, 0), links.identity(ctx, 1));
  assert.equal(links.open(ctx, 0), 'https://example.org/chat');
  await links.need(ctx, 1).turn(CHAT + '-1', '', 'Hello', Date.now(), [], [], [], []);
  assert.equal(b.of('said').length, 1);
  assert.equal(a.of('said').length, 0);
  b.item('say', CHAT + '-1', '', 'Hi there');
  await waitFor(() => ctx.hub.told.some((x) => x[0] === 'came'));
  assert.deepEqual(ctx.hub.told.find((x) => x[0] === 'came'), ['came', 1, CHAT + '-1', 'Hi there', false, '']);
  assert.equal(links.line(ctx, 1), 'Connected to Bea');
  await links.forget(ctx, 1);
  assert.equal(links.ready(ctx, 1), false);
  assert.equal(links.ready(ctx, 0), true);
  assert.equal(ctx.vault.get('a2.linkAddress'), null);
});

test('aLinkThatDoesntWorkChangesNothingAndSaysWhy', async (t) => {
  const s = await server(t), ctx = app(t);
  await links.connect(ctx, 0, s.link());
  await assert.rejects(links.connect(ctx, 0, s.link().replace(/#.*/, '#wrong')), /doesn't accept this link\. A link works only once/);
  await assert.rejects(links.connect(ctx, 0, 'hello'), /isn't a complete link/);
  await assert.rejects(links.connect(ctx, 0, 'http://example.org/#key'), /Only https/);
  await assert.rejects(links.connect(ctx, 1, s.link()), /Ada uses this link already/);
  assert.equal(ctx.vault.get('linkAddress'), s.link());
});

test('anInvitationIsUsedOnceAlsoWithASecondClick', async (t) => {
  const s = await server(t, { newKey: 'its-own-key' }), ctx = app(t);
  const link = s.link();
  await Promise.all([links.connect(ctx, 0, link), links.connect(ctx, 0, link)]);
  assert.equal(ctx.vault.get('linkAddress'), link.replace(/#.*/, '#its-own-key'));
  assert.equal(await links.test(ctx, 0), 'Ada');
});

test('aKeyThatCantBeSavedKeepsTheLinkThereWas', async (t) => {
  const s = await server(t), other = await server(t), ctx = app(t);
  await links.connect(ctx, 0, s.link());
  ctx.vault.flush = async () => { throw new Error('No room.'); };
  await assert.rejects(links.connect(ctx, 0, other.link()), /No room/);
  assert.equal(ctx.vault.get('linkAddress'), s.link());
});

test('whatIsAttachedGoesAlong', async (t) => {
  const s = await server(t), ctx = app(t, { hub: hub() });
  await links.connect(ctx, 0, s.link());
  const file = path.join(ctx.files.data, 'a.pdf');
  fs.writeFileSync(file, 'PDF');
  await links.need(ctx, 0).turn(CHAT + '-2', '', 'Look', Date.now(), [], [], ['pasted text'], [
    { kind: 'image', name: 'b', type: 'image/jpeg', bytes: Buffer.from('JPG'), file: null },
    { kind: 'file', name: 'a.pdf', type: 'application/pdf', bytes: null, file },
  ]);
  const [said] = s.of('said');
  assert.deepEqual(said.files.map((f) => f.name), ['b', 'a.pdf']);
  assert.deepEqual([...s.files.values()].map(String), ['JPG', 'PDF']);
  assert.ok(said.parts.some((p) => p.kind === 'pasted' && p.text === 'pasted text'));
  s.fileStatus = 415;
  await links.need(ctx, 0).turn(CHAT + '-3', '', 'Again', Date.now(), [], [], [], [{ name: 'c.xyz', type: 'x/y', bytes: Buffer.from('X') }]);
  assert.match(s.of('said')[1].parts[0].text, /couldn't be passed on: c\.xyz \(HTTP 415\)/);
});

test('aPictureThatDoesntGetThroughHoldsBackNoWords', async (t) => {
  const s = await server(t), ctx = app(t, { hub: hub() });
  await links.connect(ctx, 0, s.link());
  const l = links.need(ctx, 0), up = l.client.upload, lost = [];
  const picture = (name) => ({ kind: 'image', name, type: 'image/jpeg', bytes: Buffer.from('JPG'), file: null });
  // Tries are counted only while there is a connection.
  l.client.hold('send', 60_000);
  for (let i = 0; i < 100 && !l.client.connected(); i++) await new Promise((r) => setTimeout(r, 50));
  assert.ok(l.client.connected());
  let tries = 0;
  l.client.upload = async () => {
    tries++;
    throw Object.assign(new Error('broken off'), { code: 'ECONNRESET' });
  };
  await l.turn(CHAT + '-2', '', 'Look', Date.now(), [], [], [], [picture('Screenshot 1'), picture('Screenshot 2')], (names) => lost.push(...names));
  assert.equal(s.of('said')[0].text, 'Look');
  assert.deepEqual(s.of('said')[0].files || [], []);
  assert.match(JSON.stringify(s.of('said')[0].parts), /Screenshot 1 \(the upload failed\).*Screenshot 2/);
  assert.deepEqual(lost, ['Screenshot 1', 'Screenshot 2']);
  assert.equal(tries, 3, 'again for the first, none for the one behind it');
  // Without a connection the words can't go either: it is waited for.
  const { connected } = l.client;
  let down = true;
  l.client.connected = () => !down && connected.call(l.client);
  l.client.upload = (...a) => (down ? Promise.reject(new Error('no network')) : up.apply(l.client, a));
  setTimeout(() => (down = false), 300);
  await l.turn(CHAT + '-5', '', 'Tunnel', Date.now(), [], [], [], [picture('Screenshot 5')], (names) => lost.push(...names));
  assert.deepEqual(s.of('said')[1].files.map((f) => f.name), ['Screenshot 5']);
  assert.equal(lost.length, 2);
  // Broken off once: it goes at the second try.
  l.client.upload = async (...a) => {
    l.client.upload = up;
    throw Object.assign(new Error('broken off'), { code: 'ECONNRESET' });
  };
  await l.turn(CHAT + '-3', '', 'Again', Date.now(), [], [], [], [picture('Screenshot 3')], (names) => lost.push(...names));
  assert.deepEqual(s.of('said')[2].files.map((f) => f.name), ['Screenshot 3']);
  assert.equal(lost.length, 2);
  // What isn't a picture is the message itself (a recording's sound): as before.
  l.client.upload = async () => {
    throw new Error('broken off');
  };
  await assert.rejects(l.turn(CHAT + '-4', '', 'Sound', Date.now(), [], [], [], [{ kind: 'file', name: 'a.flac', type: 'audio/flac', bytes: Buffer.from('X') }]), /broken off/);
});

test('aPictureRefusedForNowIsTriedAgainAndOneThatStandsStillIsLeftOut', async (t) => {
  const s = await server(t), ctx = app(t, { hub: hub() });
  await links.connect(ctx, 0, s.link());
  const l = links.need(ctx, 0), up = l.client.upload, lost = [], slow = [];
  const turn = (n, name) => l.turn(`${CHAT}-${n}`, '', name, Date.now(), [], [], [], [{ kind: 'image', name, type: 'image/jpeg', bytes: Buffer.from('JPG'), file: null }], (names, refused) => lost.push([...names, refused]), () => slow.push(name));
  // A proxy, while the service starts again.
  let status = 503;
  l.client.upload = async (...a) => {
    l.client.upload = up;
    throw new FileRefused(status);
  };
  await turn(1, 'Proxy');
  assert.equal(s.of('said')[0].files.length, 1);
  assert.deepEqual([lost, slow], [[], ['Proxy']]);
  l.client.upload = async () => {
    throw new FileRefused(status);
  };
  await turn(2, 'Still');
  status = 415;
  await turn(3, 'Never');
  assert.deepEqual(lost, [['Still', false], ['Never', true]]);
  // It stands still: the words go all the same.
  const was = links.TIMES.PICTURE_MS;
  links.TIMES.PICTURE_MS = 300;
  t.after(() => (links.TIMES.PICTURE_MS = was));
  l.client.upload = () => new Promise(() => {});
  const began = Date.now();
  await turn(4, 'Stuck');
  assert.ok(Date.now() - began < 3000, String(Date.now() - began));
  assert.deepEqual(lost.at(-1), ['Stuck', false]);
  assert.equal(s.of('said').length, 4);
});

test('aCallTellsWhatYouDidntHear', async (t) => {
  const s = await server(t), ctx = app(t, { hub: hub() });
  await links.connect(ctx, 0, s.link());
  const l = links.need(ctx, 0);
  l.call('c-1234567');
  await l.turn(CHAT + '-1', 'c-1234567', 'One', Date.now(), [], [], [], []);
  l.callEnded('c-1234567', Date.now(), [{ n: 7, upTo: 12 }]);
  await s.until('call ended');
  assert.deepEqual(s.story().slice(0, 3), ['call started', 'said One', 'call ended']);
});

test('textForANoteGoesOntoItAndOneForNothingBecomesANote', async (t) => {
  const s = await server(t), ctx = app(t, { hub: hub() });
  await links.connect(ctx, 0, s.link());
  const e = HistoryEntry.create('n1', '', 1);
  Object.assign(e.json, { text: 'Hi', original: 'Hi', status: 'complete' });
  writer.save(ctx, e);
  assert.equal(await writer.sendNote(ctx, 'n1'), null);
  const request = writer.load(ctx, 'n1').json.chiefRequest;
  s.item('insert', request, '', 'A better text', { title: 'Letter' });
  await waitFor(() => writer.load(ctx, 'n1').json.chiefReply === 'A better text');
  s.item('insert', '', '', 'Out of the blue', { title: 'News' });
  await waitFor(() => writer.recent(ctx).some((x) => x.text() === 'Out of the blue' && x.json.received === 'News'));
  s.item('failed', request, '', '', { why: 'gone' });
  await waitFor(() => writer.load(ctx, 'n1').json.chiefUnanswered);
  assert.equal(flow.delivery(writer.load(ctx, 'n1').json, Date.now()), 'NEEDS_OK');
  links.took(ctx, writer.load(ctx, 'n1'));
  await s.until('heard [1]');
});

/** What 1.2.0 left: its one link with a message on its way and an answer awaited. */
function old(ctx, s, more = {}) {
  const [address, key] = s.link().split('/#');
  const state = { address, box: 'box-1', after: 0, name: 'Ada', open: 'https://example.org/chat', accepts: ['files', 'report', 'data'], mark: 'mark-1', awaited: { 'r-1234567': { at: Date.now(), waits: '' } }, calls: {}, queue: [{ frame: { t: 'said', id: 'r-7654321', text: 'From 1.2.0', from: 'dictation', at: Date.now() }, at: Date.now(), note: 'n1' }], ...more };
  new FilePrefs(ctx.files.link).set('link', state);
  ctx.vault.set('linkKey', key);
  return state;
}

test('theLinkOf120GoesOnWithWhatWasOnItsWay', async (t) => {
  const s = await server(t), ctx = app(t, { hub: hub() });
  old(ctx, s);
  assert.equal(links.ready(ctx, 0), true);
  assert.equal(links.named(ctx, 0), 'Ada');
  assert.equal(links.identity(ctx, 0), links.host(ctx, 0) + '#mark-1');
  assert.ok(links.need(ctx, 0).has('r-7654321'));
  assert.equal(links.need(ctx, 0).client.awaits(), true);
  links.started(ctx);
  await s.until('said From 1.2.0');
  // Its own files stay, for whoever goes back; and it's done once.
  assert.ok(fs.existsSync(ctx.files.link));
  assert.ok(ctx.vault.get('linkKey'));
  await waitFor(() => ctx.prefs.get('linkTakenOver', false) === true);
  await links.forget(ctx, 0);
  assert.equal(links.ready(ctx, 0), false);
  assert.equal(fs.existsSync(ctx.files.link), false);
});

test('withoutAKeyOrALinkThereIsNothingToTakeOver', (t) => {
  const ctx = app(t);
  assert.equal(links.ready(ctx, 0), false);
  assert.equal(ctx.prefs.get('linkTakenOver', false), true);
});

test('aLinkThatCantBeTakenOverIsSaidAndTriedAgain', async (t) => {
  const ctx = app(t);
  fs.writeFileSync(ctx.files.link, '{"link": {"addr');
  ctx.vault.set('linkKey', 'k');
  assert.equal(links.ready(ctx, 0), false);
  await waitFor(() => ctx.of('problem').length === 1);
  assert.match(ctx.of('problem')[0].title, /The link to .* couldn't be taken over/);
  assert.equal(ctx.prefs.get('linkTakenOver', false), false);
});

test('aStateThatCantBeReadIsSaid', async (t) => {
  const s = await server(t), ctx = app(t);
  await links.connect(ctx, 0, s.link());
  links.stop(ctx);
  const file = path.join(ctx.files.data, 'link-0.json');
  fs.writeFileSync(file, '');
  links.need(ctx, 0);
  await waitFor(() => ctx.of('problem').length === 1);
  assert.match(ctx.of('problem')[0].title, /may be lost/);
  assert.ok(fs.existsSync(file + '.unreadable'));
});

test('aNoteNoLinkHasAnyMoreIsInYourHands', async (t) => {
  const ctx = app(t);
  const e = HistoryEntry.create('n1', '', 1);
  Object.assign(e.json, { text: 'Hi', status: 'complete', chiefWaits: 'no answer', chiefRequest: 'r-9999999' });
  writer.save(ctx, e);
  links.settle(ctx);
  await waitFor(() => writer.load(ctx, 'n1').json.chiefWaits === undefined);
  assert.equal(writer.load(ctx, 'n1').json.chiefFailed, "it isn't known whether it arrived");
  assert.equal(ctx.of('problem').length, 1);
});

test('onlyWhoHadAnAssistantBeforeLinksIsToldItNeedsOne', async (t) => {
  const s = await server(t), ctx = app(t);
  assert.equal(assistants.needsLink(ctx, 0), false, 'a new installation');
  ctx.prefs.set('chiefId', 'chat');
  assert.equal(assistants.needsLink(ctx, 0), true);
  assert.equal(assistants.needsLink(ctx, 1), false, 'it had only one');
  assert.deepEqual(assistants.offered(ctx), [0], 'its button is there and says so');
  ctx.prefs.set(assistants.key(1, 'chiefId'), 'chat2');
  assert.equal(assistants.needsLink(ctx, 1), true);
  await links.connect(ctx, 0, s.link());
  assert.equal(assistants.needsLink(ctx, 0), false, 'connected');
  assistants.linkSettled(ctx, 1);
  assert.equal(assistants.needsLink(ctx, 1), false, 'you go on without it');
});

// Nobody could look at a recording of the screen: the message is there all the same, and why is said (dd-link's PROTOCOL.md).
test('theReasonThatComesWithWhatIsThereIsKept', async (t) => {
  const a = await server(t), h = hub(), ctx = app(t, { hub: h }), id = CHAT + '-1';
  await links.connect(ctx, 0, a.link());
  await links.need(ctx, 0).turn(id, '', 'Hello', Date.now(), [], [], [], []);
  a.state(id, 'delivered', 'The screen recording could not be looked at.');
  a.state(id, 'working');
  a.state(id, 'waiting');
  const states = () => h.told.filter((x) => x[0] === 'sent' && x[3] === 'THERE').map((x) => x[4]);
  await waitFor(() => states().includes('no answer'));
  assert.deepEqual(states().slice(-3), ['The screen recording could not be looked at.', '', 'no answer']);
});
