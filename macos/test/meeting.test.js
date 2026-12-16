'use strict';
// Meeting mode: linking a transcript to a bb thread, what goes to its agent and when, and reading
// the page the agent keeps.
const test = require('node:test');
const assert = require('node:assert/strict');
const M = require('../src/core/meeting');

const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor;

/** A bb that knows one thread, keeps what was told, and runs snippets against fake bb commands. */
function fakeBb({ files = {}, failTell = false } = {}) {
  const bb = { told: [], files };
  const json = async (argv) => {
    if (argv[0] === 'thread' && argv[1] === 'show') return { thread: { id: argv[2], title: 'Weekly sync', status: 'idle', archivedAt: null } };
    if (argv[0] === 'status') return { dataDir: '/data' };
    if (argv[0] === 'file' && argv[1] === 'read') {
      if (!(argv[2] in bb.files)) throw new Error('HTTP 404: Path does not exist: ' + argv[2]);
      return { content: bb.files[argv[2]], sha256: 'sha-' + bb.files[argv[2]].length };
    }
    throw new Error('unexpected ' + argv.join(' '));
  };
  bb.run = (code) => new AsyncFunction('bb', code)({ json });
  bb.tell = async (id, msg) => {
    if (failTell) throw new Error('bb is unreachable');
    bb.told.push({ id, msg });
  };
  return bb;
}

function transcript(turns = []) {
  return { id: '20261208-140000', startedAt: 0, endedAt: 0, recordedMs: 0, turns };
}

const at = (min) => new Date(2026, 11, 8, 14, min).getTime();

function feedFor(bb, clock) {
  return new M.MeetingFeed({ bb, save: () => {}, clock: () => clock.now, name: () => 'Philipp' });
}

test('linkingChecksTheThreadAndSendsOnlyWhatIsSaidAfterIt', async () => {
  const bb = fakeBb();
  const clock = { now: at(0) };
  const feed = feedFor(bb, clock);
  const t = transcript([{ speaker: 'A', text: 'Before the link.', at: at(0) }]);
  await feed.link(t, 'https://x.getbb.app/threads/thr_abc123');
  assert.equal(t.meeting.threadId, 'thr_abc123');
  assert.equal(t.meeting.title, 'Weekly sync');
  assert.equal(t.meeting.sent, 1);
  await assert.rejects(feed.link(transcript(), 'hello'), /not a bb thread/);
});

test('whatIsNewGoesEveryThreeMinutesWithTheBriefingFirst', async () => {
  const bb = fakeBb();
  const clock = { now: at(0) };
  const feed = feedFor(bb, clock);
  const t = transcript();
  await feed.link(t, 'thr_abc123');
  t.turns.push({ speaker: 'A', text: 'Let us plan the release.', at: at(1) });
  clock.now = at(2);
  assert.equal(feed.due(t), false);
  clock.now = at(3);
  assert.equal(feed.due(t), true);
  await feed.send(t);
  assert.equal(bb.told.length, 1);
  const first = bb.told[0].msg;
  assert.match(first, /^\[meeting started\] .*Philipp's Mac/);
  assert.match(first, /\$BB_THREAD_STORAGE\/meeting\.html/);
  assert.match(first, /claude\.ai artifact.*\$BB_THREAD_STORAGE\/meeting-artifact\.txt/);
  assert.match(first, /\[meeting 20261208-140000\] \[transcript 14:01–14:01\]\n\n\*\*Speaker A\*\* \(14:01\)\n\nLet us plan the release\.$/);

  // Three minutes after the last send, and only with something new.
  t.turns.push({ speaker: 'B', text: 'Friday works.', at: at(4) });
  clock.now = at(5);
  assert.equal(feed.due(t), false);
  clock.now = at(6);
  await feed.send(t);
  assert.equal(bb.told[1].msg, '[meeting 20261208-140000] [transcript 14:04–14:04]\n\n**Speaker B** (14:04)\n\nFriday works.');
  clock.now = at(20);
  assert.equal(feed.due(t), false);
});

test('sendNowGoesAtOnceWithTheWordsStillBeingSpoken', async () => {
  const bb = fakeBb();
  const clock = { now: at(0) };
  const feed = feedFor(bb, clock);
  const t = transcript();
  await feed.link(t, 'thr_abc123');
  await feed.send(t, { now: true, partial: { speaker: 'B', text: 'can you look up the' } });
  assert.match(bb.told[0].msg, /\[meeting 20261208-140000\] \[sent now\]\n\nNothing new was said since the last message\.\n\nStill speaking: \*\*Speaker B\*\*: can you look up the$/);
});

test('aFailedSendIsShownAndItsTurnsGoWithTheNext', async () => {
  const bb = fakeBb({ failTell: true });
  const clock = { now: at(0) };
  const feed = feedFor(bb, clock);
  const t = transcript();
  await feed.link(t, 'thr_abc123');
  t.turns.push({ speaker: 'A', text: 'One.', at: at(1) });
  await assert.rejects(feed.send(t), /unreachable/);
  assert.match(feed.error, /didn't reach the meeting agent: bb is unreachable/);
  assert.equal(t.meeting.sent, 0);
  bb.tell = async (id, msg) => bb.told.push({ id, msg });
  t.turns.push({ speaker: 'A', text: 'Two.', at: at(2) });
  await feed.send(t, { ended: true });
  assert.match(bb.told[0].msg, /\[transcript 14:01–14:02\] \[meeting ended\]\n\n\*\*Speaker A\*\* \(14:01\)\n\nOne\.\n\nTwo\.$/);
  assert.equal(feed.error, '');
  assert.equal(t.meeting.sent, 2);
});

test('thePageAndItsArtifactLinkAreReadFromTheThreadStorageOnlyWhenTheyChanged', async () => {
  const bb = fakeBb();
  const clock = { now: at(0) };
  const feed = feedFor(bb, clock);
  const t = transcript();
  await feed.link(t, 'thr_abc123');
  assert.equal(await feed.page(t), null); // Not written yet.
  bb.files['/data/thread-storage/thr_abc123/meeting.html'] = '<h1>Release</h1>';
  assert.deepEqual(await feed.page(t), { html: '<h1>Release</h1>', artifact: '' });
  assert.equal(await feed.page(t), null); // The same page.
  bb.files['/data/thread-storage/thr_abc123/meeting-artifact.txt'] = 'https://claude.ai/artifact/abc\n';
  assert.deepEqual(await feed.page(t), { html: null, artifact: 'https://claude.ai/artifact/abc' }); // Only the link is new.
  assert.equal(t.meeting.artifact, 'https://claude.ai/artifact/abc');
  assert.equal(await feed.page(t), null);
});
