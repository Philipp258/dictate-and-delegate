'use strict';
// Meeting mode: linking a transcript to a bb thread, what goes to its agent and when, and reading
// the page the agent keeps.
const test = require('node:test');
const assert = require('node:assert/strict');
const M = require('../src/core/meeting');

const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor;

/** A bb that knows one thread, keeps what was told, and runs snippets against fake bb commands. */
function fakeBb({ files = {}, failTell = false, spawned = 'thr_new123', failSpawn = null } = {}) {
  const bb = { told: [], files, spawns: [] };
  const json = async (argv, opts = {}) => {
    if (argv[0] === 'thread' && argv[1] === 'spawn') {
      if (failSpawn) throw new Error(failSpawn);
      bb.spawns.push({ argv, prompt: opts.stdin });
      return { id: spawned, title: argv[argv.indexOf('--title') + 1], status: 'running' };
    }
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

test('aNewThreadStartsWithTheBriefingAndGetsOnlyWhatIsSaidAfterIt', async () => {
  const bb = fakeBb();
  const clock = { now: at(5) };
  const feed = feedFor(bb, clock);
  const t = transcript([{ speaker: 'A', text: 'Before the thread.', at: at(1) }]);
  t.startedAt = at(0);
  await feed.startNew(t);
  assert.equal(bb.spawns.length, 1);
  const argv = bb.spawns[0].argv;
  assert.deepEqual(argv.slice(0, 4), ['thread', 'spawn', '--project', 'proj_personal']);
  assert.equal(argv[argv.indexOf('--title') + 1], 'Meeting, Tue 8 Dec, 14:00');
  assert.match(bb.spawns[0].prompt, /^\[meeting started\] .*Philipp's Mac/);
  assert.match(bb.spawns[0].prompt, /\n\n\[meeting 20261208-140000\]$/);
  assert.deepEqual(t.meeting, { threadId: 'thr_new123', title: 'Meeting, Tue 8 Dec, 14:00', sent: 1, sentAt: at(5), briefed: true, pageSha: '', artifact: '', created: true });

  // The briefing went with the thread: the first update is the words alone.
  t.turns.push({ speaker: 'B', text: 'Friday works.', at: at(6) });
  clock.now = at(8);
  assert.equal(feed.due(t), true);
  await feed.send(t);
  assert.equal(bb.told[0].id, 'thr_new123');
  assert.equal(bb.told[0].msg, '[meeting 20261208-140000] [transcript 14:06–14:06]\n\n**Speaker B** (14:06)\n\nFriday works.');
  await assert.rejects(feed.startNew(t), /already has a meeting agent/);
  assert.equal(bb.spawns.length, 1);
});

test('aNewThreadThatFailsLeavesTheTranscriptWithoutAnAgentAndSaysWhy', async () => {
  const bb = fakeBb({ failSpawn: "bb couldn't do it: project not found" });
  const feed = feedFor(bb, { now: at(0) });
  const t = transcript();
  await assert.rejects(feed.startNew(t), /project not found/);
  assert.equal(t.meeting, undefined);
  const silent = fakeBb({ spawned: '' });
  await assert.rejects(feedFor(silent, { now: at(0) }).startNew(t), /didn't say which thread it created/);
  assert.equal(t.meeting, undefined);
});
