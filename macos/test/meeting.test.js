'use strict';
// Meeting mode: what goes to the assistant and when, what becomes of a part that didn't get there,
// and the page that comes back. The real Link against the small service.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Link, parse, probe } = require('../src/core/link');
const { MemoryPrefs } = require('../src/core/store');
const { TranscriptStore } = require('../src/core/live-transcript');
const { waitFor } = require('../src/core/util');
const M = require('../src/core/meeting');
const { closedOff } = require('../src/core/meeting-page');
const { fakeLink } = require('./support/fake-link');

// silent and deaf leave room for a busy computer's standstills, which would look like a dead line and connect once more.
const QUICK = { again: [20, 20, 40], stood: 0, beat: 15, ping: 40, silent: 1200, deaf: 600, linger: 20, look: 60, handshake: 2000, welcome: 2000 };
const ID = '20261208-140000';
const at = (min) => new Date(2026, 11, 8, 14, min).getTime();
const until = (f, what) => waitFor(f, 3000, what);

async function app(t, { accepts = ['files', 'report', 'data', 'meeting'] } = {}) {
  const service = await fakeLink({ accepts });
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-meeting-'));
  const x = { service, now: at(0), pages: {}, problems: [], store: new TranscriptStore(dir), prefs: new MemoryPrefs(), news: 0 };
  x.open = () => {
    x.link = new Link({ state: x.prefs, key: () => service.key, hello: { version: '1', device: 'd' }, times: QUICK });
    x.feed = new M.MeetingFeed({
      link: x.link,
      load: (id) => (x.t && x.t.id === id ? x.t : x.store.load(id)),
      save: (y) => x.store.save(y),
      page(id, html) {
        if (x.full) throw new Error('the disk is full');
        x.pages[id] = html;
      },
      pageAgain: [10, 10, 30],
      clock: () => x.now,
      onPage: () => x.news++,
      problem: (p) => x.problems.push(p),
    });
  };
  x.open();
  x.link.use(parse(service.link), await probe(parse(service.link), { version: '1', device: 'd' }));
  x.link.start();
  x.t = { id: ID, startedAt: at(0), endedAt: 0, recordedMs: 0, turns: [] };
  x.say = (speaker, text, min) => x.t.turns.push({ speaker, text, at: at(min) });
  x.parts = () => service.of('transcript');
  /** The agent goes on. A state is lost in a cut, which a busy machine causes with these short times: said until it's seen. */
  x.goesOn = (id, seen, what) => until(() => seen() || void service.state(id, 'delivered'), what);
  x.follow = async () => {
    x.feed.follow(x.t);
    await until(() => service.of('meeting').length, 'the start');
  };
  t.after(async () => {
    x.feed.keepConnected(false);
    x.link.stop();
    await service.stop();
    fs.rmSync(dir, { recursive: true, force: true });
  });
  return x;
}

test('followingStartsNowAndWhatIsNewGoesEveryThreeMinutes', async (t) => {
  const x = await app(t);
  x.say('A', 'Before you let it follow.', 0);
  await x.follow();
  const [start] = x.service.of('meeting');
  assert.deepEqual({ ...start, id: '', meeting: '' }, { t: 'meeting', id: '', meeting: '', state: 'started', at: at(0), title: 'Meeting, Tue 8 Dec, 14:00', user: null });
  assert.match(start.meeting, /^20261208-140000-[a-z0-9]{12}$/);
  x.now = at(4);
  assert.equal(x.feed.due(x.t), false, 'nothing was said since');
  x.say('A', 'Let us plan the release.', 4);
  x.say('B', 'Friday works.', 5);
  assert.equal(x.feed.due(x.t), true);
  await x.feed.send(x.t);
  const [part] = x.parts();
  assert.deepEqual({ ...part, id: '' }, { t: 'transcript', id: '', meeting: start.meeting, part: 1, text: 'Speaker A, 14:04: Let us plan the release.\n\nSpeaker B, 14:05: Friday works.', now: false, at: at(4) });
  x.say('A', 'Good.', 6);
  x.now = at(6);
  assert.equal(x.feed.due(x.t), false, 'not three minutes yet');
  x.now = at(7);
  assert.equal(x.feed.due(x.t), true);
});

test('sendNowTakesTheWordsStillBeingSpokenAndGoesAlsoWithNothingNew', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'Who can do it?', 1);
  x.now = at(2);
  await x.feed.send(x.t, { now: true, partial: { speaker: 'B', text: 'can you look up the' } });
  await x.feed.send(x.t, { now: true });
  assert.deepEqual(x.parts().map((p) => [p.part, p.now, p.text]), [
    [1, true, 'Speaker A, 14:01: Who can do it?\n\nSpeaker B, 14:02 (still speaking): can you look up the'],
    [2, true, ''],
  ]);
});

test('aPartThatDidNotReachTheAgentGoesAgainWithTheNextUnderANewIdAndNothingElseTwice', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'One.', 1);
  await x.feed.send(x.t, { now: true });
  x.say('A', 'Two.', 2);
  await x.feed.send(x.t);
  x.service.failed(x.parts()[0].id, 'the agent is away');
  await until(() => x.feed.state(ID).error, 'the failure shown');
  assert.equal(x.feed.state(ID).error, 'Something went wrong with the last part for Alfred: the agent is away. It goes again with the next one.');
  x.now = at(4);
  assert.equal(x.feed.due(x.t), true);
  x.say('B', 'Three.', 4);
  await x.feed.send(x.t);
  const third = x.parts()[2];
  assert.equal(third.text, 'Speaker A, 14:01: One.\n\nSpeaker B, 14:04: Three.');
  assert.equal(third.now, true, 'you wanted something done about it');
  assert.equal(new Set(x.parts().map((p) => p.id)).size, 3);
  assert.equal(x.feed.state(ID).error, '');
});

test('aRefusedPartIsShownAndGoesAgain', async (t) => {
  const x = await app(t);
  await x.follow();
  x.service.fault = (f) => (f.t === 'transcript' ? 'refuse' : null);
  x.say('A', 'One.', 1);
  await x.feed.send(x.t);
  assert.match(x.feed.state(ID).error, /last part for Alfred: not like this\. It goes again/);
  x.service.fault = () => null;
  await x.feed.end(x.t);
  assert.equal(x.parts()[0].text, 'Speaker A, 14:01: One.');
});

test('withoutAConnectionThePartsWaitInOrderAndTheWindowSaysSo', async (t) => {
  const x = await app(t);
  await x.follow();
  await x.service.down();
  await until(() => !x.link.ready, 'the cut');
  for (const [i, w] of ['One.', 'Two.'].entries()) {
    x.say('A', w, i + 1);
    x.feed.send(x.t);
  }
  await until(() => x.feed.state(ID).waiting, 'why it waits');
  assert.equal(x.feed.state(ID).sending, true);
  await x.service.up();
  await until(() => x.parts().length === 2, 'both');
  assert.deepEqual(x.parts().map((p) => p.text), ['Speaker A, 14:01: One.', 'Speaker A, 14:02: Two.']);
});

test('theEndGoesAfterTheRestAndTheConnectionStaysAWhileForThePage', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'Last words.', 1);
  await x.feed.end(x.t);
  const kinds = x.service.taken.filter((f) => f.meeting).map((f) => f.state || f.text);
  assert.deepEqual(kinds, ['started', 'Speaker A, 14:01: Last words.', 'ended']);
  assert.equal(M.followed(x.t), false);
  x.feed.keepConnected(false);
  assert.ok(x.feed.release, 'still connected');
  x.now += M.AFTER_MS + 1;
  x.feed.keepConnected(false);
  assert.equal(x.feed.release, null);
  await x.feed.end(x.t);
  assert.equal(x.service.of('meeting').length, 2, 'it ends once');
});

test('aLastPartThatDidNotGetThereIsToldAndCanBeSentAgain', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'Last words.', 1);
  await x.feed.end(x.t);
  x.service.failed(x.parts()[0].id, 'the agent is away');
  await until(() => x.problems.length, 'the notice');
  assert.match(x.problems[0].text, /^Alfred couldn't finish the meeting: the agent is away\. Live transcript/);
  assert.equal(x.store.load(ID).meeting.again, 'the agent is away');
  await x.feed.again(x.t);
  assert.equal(x.parts()[1].text, 'Speaker A, 14:01: Last words.');
  assert.deepEqual(x.service.of('meeting').map((f) => f.state), ['started', 'ended', 'ended']);
  assert.equal(x.t.meeting.again, '');
  assert.equal(x.feed.state(ID).error, '');
});

test('whyTheLastPartFailedStaysSaidWhenTheEndArrives', async (t) => {
  const x = await app(t);
  await x.follow();
  x.service.fault = (f) => (f.t === 'transcript' ? 'refuse' : null);
  x.say('A', 'Last words.', 1);
  await x.feed.end(x.t);
  assert.equal(x.service.of('meeting').length, 2, 'the end arrived');
  assert.match(x.feed.state(ID).error, /Alfred couldn't finish the meeting: not like this/);
});

test('anAgentThatStoppedAndGoesOnTakesTheErrorAwayAndThePartIsNotSentTwice', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'One.', 1);
  await x.feed.send(x.t);
  x.service.failed(x.parts()[0].id, 'it stopped with an error');
  await until(() => x.feed.state(ID).error, 'the error');
  await x.goesOn(x.parts()[0].id, () => !x.feed.state(ID).error, 'the error gone');
  x.say('A', 'Two.', 2);
  await x.feed.send(x.t);
  assert.equal(x.parts()[1].text, 'Speaker A, 14:02: Two.');
});

test('aStartThatFailedIsSaidUntilTheAgentGoesOnWithALaterPart', async (t) => {
  const x = await app(t);
  await x.follow();
  x.service.failed(x.service.of('meeting')[0].id, 'it stopped');
  await until(() => /start of the meeting for Alfred: it stopped/.test(x.feed.state(ID).error), 'the error');
  assert.deepEqual(x.problems, []);
  x.say('A', 'One.', 1);
  await x.feed.send(x.t);
  x.service.failed(x.parts()[0].id, 'it stopped again');
  await until(() => /it stopped again/.test(x.feed.state(ID).error), 'the next');
  await x.feed.send(x.t);
  await x.goesOn(x.parts()[1].id, () => !x.feed.state(ID).error, 'gone');
});

test('anEndTheAgentStoppedAtIsToldOnceSentAgainOrTakenAwayWhenItGoesOn', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'Last words.', 1);
  await x.feed.end(x.t);
  const end = x.service.of('meeting')[1].id;
  x.service.failed(x.parts()[0].id, 'it stopped');
  x.service.failed(end, 'it stopped');
  await until(() => x.t.meeting.again && x.t.meeting.parts[0].again, 'both');
  assert.equal(x.problems.length, 1);
  await x.goesOn(end, () => !x.feed.state(ID).error, 'it goes on');
  assert.equal(x.t.meeting.again, '');
  assert.equal(x.t.meeting.parts[0].again, '');
  // Only the end failed: only the end goes again, under a new id.
  x.service.failed(end, 'it stopped');
  await until(() => x.t.meeting.again, 'again');
  await x.feed.again(x.t);
  assert.equal(x.parts().length, 1);
  assert.equal(x.service.of('meeting').length, 3);
  assert.notEqual(x.service.of('meeting')[2].id, end);
});

test('aPartThatNeverArrivedStillHasToGoWhenTheAgentGoesOnWithTheEnd', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'Never there.', 1);
  await x.feed.end(x.t);
  x.service.failed(x.parts()[0].id, 'out of reach');
  x.service.failed(x.service.of('meeting')[1].id, 'it stopped');
  await until(() => x.t.meeting.again === 'it stopped', 'both');
  await x.goesOn(x.service.of('meeting')[1].id, () => x.t.meeting.again === 'out of reach', 'the part is still owed');
  assert.match(x.feed.state(ID).error, /out of reach/);
  await x.feed.again(x.t);
  assert.equal(x.parts()[1].text, 'Speaker A, 14:01: Never there.');
});

test('theEndOfAMeetingTheAppDiedInGoesAtTheNextStart', async (t) => {
  const x = await app(t);
  await x.follow();
  await x.service.down();
  x.say('A', 'On its way when it died.', 1);
  x.feed.send(x.t);
  x.say('B', 'Written down only.', 2);
  x.store.save(x.t);
  x.link.stop();
  x.t = null;
  await x.service.up();
  x.open();
  x.link.start();
  await x.feed.end(x.store.load(ID));
  assert.deepEqual(x.parts().map((p) => p.text), ['Speaker A, 14:01: On its way when it died.', 'Speaker B, 14:02: Written down only.']);
  assert.equal(x.service.of('meeting')[1].state, 'ended');
});

test('aPartRefusedAfterARestartIsStillNoticed', async (t) => {
  const x = await app(t);
  await x.follow();
  await x.service.down();
  x.say('A', 'One.', 1);
  x.feed.send(x.t);
  x.link.stop();
  await x.service.up();
  x.service.fault = (f) => (f.t === 'transcript' ? 'refuse' : null);
  x.open();
  x.link.start();
  await until(() => x.feed.state(ID).error, 'the refusal');
  assert.equal(x.t.meeting.parts[0].again, 'not like this');
});

test('thePageIsKeptAndItsAddressOnlyIfItIsHttps', async (t) => {
  const x = await app(t);
  await x.follow();
  const { meeting } = x.t;
  x.service.page(meeting.id, '<h1>Release</h1>', 'https://pages.example/1');
  await until(() => x.news === 1, 'the page');
  assert.equal(x.pages[ID], '<h1>Release</h1>');
  assert.equal(x.store.load(ID).meeting.open, 'https://pages.example/1');
  x.service.page(meeting.id, '<h1>Two</h1>', 'file:///etc/hosts');
  await until(() => x.news === 2, 'the next');
  assert.equal(x.store.load(ID).meeting.open, '');
  x.service.page(meeting.id, 'x'.repeat(2 * 1024 * 1024 + 1), null);
  await until(() => x.news === 3, 'the one too large');
  assert.equal(x.pages[ID], '<h1>Two</h1>');
  assert.equal(x.feed.state(ID).error, 'A new meeting page came, but it is larger than 2 MB, so the last one stays.');
  // Of another meeting, a deleted transcript, or a name that is a path: nothing happens.
  for (const id of [ID + '-another00000', '20200101-000000-abcdefghijkm', '../../evil']) x.service.page(id, '<p>', null);
  x.service.page(meeting.id, '<h1>Three</h1>', null);
  await until(() => x.news === 4, 'the last');
  assert.deepEqual(x.pages, { [ID]: '<h1>Three</h1>' });
  assert.equal(x.feed.state(ID).error, '');
  assert.equal(x.store.load(ID).meeting.page, undefined);
});

test('aPageThatCannotBeFetchedIsTriedAgainAndSaidIfItStaysSo', async (t) => {
  const x = await app(t);
  await x.follow();
  for (const status of [500, 302, 401]) {
    x.service.pageStatus = status;
    const before = x.service.fetched.length;
    const file = x.service.page(x.t.meeting.id, '<p>' + status, null);
    await until(() => x.feed.state(ID).error, 'said');
    assert.ok(x.service.fetched.length - before >= 3, 'not at the first failure');
    assert.match(x.feed.state(ID).error, /^The new meeting page couldn't be fetched: 127\.0\.0\.1:\d+ .+[^.]\. It is tried again by itself\.$/);
    assert.deepEqual([x.store.load(ID).meeting.page.file, x.pages[ID] === '<p>' + status], [file, false]);
    x.service.pageStatus = 200;
    await until(() => x.pages[ID] === '<p>' + status, 'the page after all');
    await until(() => x.feed.state(ID).error === '', 'the error goes');
  }
  // It can't be kept: said at once, and tried again.
  x.full = true;
  x.service.page(x.t.meeting.id, '<p>kept', null);
  await until(() => /couldn't be saved: the disk is full/.test(x.feed.state(ID).error), 'said');
  x.full = false;
  await until(() => x.pages[ID] === '<p>kept' && !x.feed.state(ID).error, 'kept after all');
});

test('onlyTheNewestPageCountsAlsoWhenItComesWhileOneIsFetched', async (t) => {
  const x = await app(t);
  await x.follow();
  const download = x.link.download.bind(x.link);
  let go;
  x.link.download = async (...a) => {
    const html = await download(...a);
    await new Promise((r) => (go = r));
    return html;
  };
  const first = x.service.page(x.t.meeting.id, '<p>1', null);
  await until(() => go, 'the first is fetched');
  x.service.files.delete(first);
  x.service.page(x.t.meeting.id, '<p>2', null);
  await until(() => x.t.meeting.page.file !== first, 'the second is named');
  x.link.download = download;
  go();
  await until(() => x.pages[ID], 'a page');
  assert.equal(x.pages[ID], '<p>2');
  // One that's gone (404) means a newer one is coming: nothing is shown, the last page stays.
  x.service.pageStatus = 404;
  x.service.page(x.t.meeting.id, '<p>3', null);
  await until(() => !x.t.meeting.page, 'given up');
  assert.deepEqual([x.pages[ID], x.feed.state(ID).error], ['<p>2', '']);
  x.service.pageStatus = 200;
  x.service.page(x.t.meeting.id, '<p>4', null);
  await until(() => x.pages[ID] === '<p>4', 'the newer one');
});

test('aPageNamedBeforeTheAppStoppedIsFetchedAtTheNextStart', async (t) => {
  const x = await app(t);
  await x.follow();
  x.service.pageStatus = 500;
  x.service.page(x.t.meeting.id, '<p>late', null);
  await until(() => x.store.load(ID).meeting.page, 'named');
  x.link.stop();
  x.feed.wantedPage = () => null; // That app is gone.
  x.t = { ...x.t, id: 'another' }; // Nobody records it any more: it comes from the disk.
  x.service.pageStatus = 200;
  x.open();
  x.link.start();
  assert.ok(x.store.load(ID).meeting.page);
  await x.feed.fetchPage(ID);
  assert.equal(x.pages[ID], '<p>late');
  assert.equal(x.store.load(ID).meeting.page, undefined);
  // Another link: its key isn't shown a file of the old one.
  const y = x.store.load(ID);
  y.meeting.page = { file: 'page-00000099', size: 1 };
  y.meeting.link = 'other.example x';
  x.store.save(y);
  const before = x.service.fetched.length;
  await x.feed.fetchPage(ID);
  assert.deepEqual([x.service.fetched.length, x.store.load(ID).meeting.page], [before, undefined]);
});

test('aPageOfAPastMeetingNamedWhileTheDiskIsFullStillComes', async (t) => {
  const x = await app(t);
  await x.follow();
  const { id } = x.t.meeting;
  x.t = null; // It's only on the disk.
  const { save } = x.feed;
  x.full = true;
  x.feed.save = () => {
    throw new Error('the disk is full');
  };
  x.service.page(id, '<p>last', null);
  await until(() => /couldn't be saved: the disk is full\. It is tried again by itself\./.test(x.feed.state(ID).error), 'said');
  x.full = false;
  x.feed.save = save;
  await until(() => x.pages[ID] === '<p>last' && !x.feed.state(ID).error, 'the page after all');
  assert.equal(x.store.load(ID).meeting.page, undefined);
});

test('nobodyFollowsWhereNoMeetingsAreTaken', async (t) => {
  const x = await app(t, { accepts: ['files'] });
  assert.equal(x.feed.state(ID).whyNot, "Nobody follows this transcript: Alfred doesn't take meetings.");
  assert.throws(() => x.feed.follow(x.t), /doesn't take meetings/);
  assert.equal(x.t.meeting, undefined);
  x.link.forget();
  assert.match(x.feed.state(ID).whyNot, /no assistant is connected/);
});

test('aChangedLinkEndsItAndSaysSo', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'One.', 1);
  x.link.forget();
  assert.throws(() => x.feed.send(x.t), /The link was changed/);
  assert.equal(M.followed(x.t), false);
  assert.match(x.feed.state(ID).error, /The link was changed/);
});

test('followedAgainWhatDidNotGetThereStillGoesAndTheEarlierMeetingsFailuresAreNotThisOnes', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'Lost at first.', 1);
  await x.feed.send(x.t);
  x.say('A', 'Lost later.', 2);
  await x.feed.end(x.t);
  const [early, late] = x.parts();
  x.service.failed(early.id, 'the agent is away');
  await until(() => x.t.meeting.parts[0].again, 'the first failed');
  const old = x.service.of('meeting').map((f) => f.id);
  const first = x.t.meeting.id;
  x.say('A', 'Nobody followed this.', 3);
  x.feed.follow(x.t);
  await until(() => x.service.of('meeting').length === 3, 'the new start');
  for (const id of old) x.service.failed(id, 'the old one');
  x.service.failed(late.id, 'away again');
  await until(() => x.t.meeting.parts[1].again, 'the second failed only now');
  assert.match(x.feed.state(ID).error, /away again/);
  assert.equal(x.t.meeting.again, undefined);
  x.say('A', 'New.', 4);
  await x.feed.send(x.t);
  const part = x.parts().at(-1);
  assert.notEqual(part.meeting, first);
  assert.equal(part.text, 'Speaker A, 14:01: Lost at first.\n\nSpeaker A, 14:02: Lost later.\n\nSpeaker A, 14:04: New.');
});

test('anotherLinkFromTheSameAddressIsAnotherDevice', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'One.', 1);
  x.link.use(parse(x.service.link));
  assert.throws(() => x.feed.send(x.t), /The link was changed/);
  assert.equal(M.followed(x.t), false);
  x.feed.follow(x.t);
  assert.equal(M.followed(x.t), true);
});

test('sendAgainOnAFullDiskLeavesItUnfinishedAndToBeSentAgain', async (t) => {
  const x = await app(t);
  await x.follow();
  x.say('A', 'The last words.', 1);
  await x.feed.end(x.t);
  x.service.failed(x.parts()[0].id, 'the agent is away');
  await until(() => x.t.meeting.again, 'unfinished');
  const { save } = x.feed;
  x.feed.save = () => {
    throw new Error('the disk is full');
  };
  assert.throws(() => x.feed.again(x.t), /the disk is full/);
  assert.equal(M.followed(x.t), false);
  assert.equal(x.t.meeting.again, 'the disk is full');
  assert.equal(x.feed.state(ID).error, "Alfred couldn't finish the meeting: the disk is full.");
  x.feed.save = save;
  await x.feed.again(x.t);
  assert.equal(x.t.meeting.again, '');
  assert.equal(x.parts().at(-1).text, 'Speaker A, 14:01: The last words.');
});

test('theWordsOfADeletedTranscriptThatHaveNotGoneDoNotGoAnyMore', async (t) => {
  const x = await app(t);
  await x.follow();
  await x.service.down();
  x.say('A', 'Delete this.', 1);
  x.feed.send(x.t).catch(() => {});
  x.feed.end(x.t);
  x.feed.forget(ID);
  x.store.remove(ID);
  x.t = null;
  await x.service.up();
  await until(() => x.service.of('meeting').length === 2, 'the end');
  assert.equal(x.parts().length, 0);
  assert.deepEqual(x.problems, []);
});

test('aLatePageIsLookedForEveryQuarterOfAnHourForTwoHoursAlsoAfterARestart', async (t) => {
  const x = await app(t);
  await x.follow();
  await x.feed.end(x.t);
  x.feed.keepConnected(false);
  const times = () => {
    const out = [];
    for (let min = 0; min <= 180; min++) {
      x.now = at(min);
      x.feed.keepConnected(false);
      if (x.feed.release) out.push(min);
    }
    return out;
  };
  const wanted = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 25, 40, 55, 70, 85, 100, 115];
  assert.deepEqual(times(), wanted);
  x.now = at(20);
  x.link.stop();
  x.open();
  x.link.start();
  assert.deepEqual(times(), []);
  x.feed.recall(x.store.load(ID));
  assert.deepEqual(times(), wanted);
});

test('thePageGetsItsRulesBeforeAnythingElse', () => {
  const rules = /^<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none';[^"]+"><meta[^>]+><script>[^<]+<\/script>/i;
  for (const [html, rest] of [
    ['<!DOCTYPE html><html lang="de"><head>x', '<html lang="de"><head>x'],
    ['\uFEFF <!-- a --> \n<!doctype html>\n<p>x', '\n<p>x'],
    ['<script>1</script>', '<script>1</script>'],
    ['', ''],
  ]) {
    const out = closedOff(html);
    assert.match(out, rules);
    assert.equal(out.replace(rules, ''), rest);
  }
});

test('aMeetingOfAnOlderVersionIsNotFollowedAnyMore', () => {
  assert.equal(M.followed({ meeting: { threadId: 'thr_abc', sent: 3, artifact: 'https://claude.ai/x' } }), false);
  assert.equal(M.followed({}), false);
});
