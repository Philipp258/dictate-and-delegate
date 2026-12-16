'use strict';
// Meeting mode: a live transcript linked to a bb thread. Its agent gets what was said every few
// minutes (or at once, when the user presses Send now), and keeps one HTML page of the meeting,
// meeting.html in its thread storage, which the transcript window shows beside the transcript.
// The agent also publishes that page as a claude.ai artifact and leaves its link in
// meeting-artifact.txt, so the window can open it in the browser.
//
// The link lives in the transcript itself (t.meeting), so it survives Pause, Resume and a restart:
// { threadId, title, sent: turns sent so far, sentAt: when they went, briefed: the agent got the
// briefing, pageSha: the page last shown, artifact: the page's claude.ai link, '' before there is one,
// created: the thread was made for this meeting (New thread) rather than linked }.

const bridgeLib = require('./bb-bridge');
const { turnsMarkdown, clockTime } = require('./live-transcript');

/** How often what's new goes to the agent while recording. */
const EVERY_MS = 3 * 60_000;

/** The page the agent keeps, in its thread storage. */
const PAGE = 'meeting.html';

/** The file in its thread storage where the agent leaves the claude.ai link of the page's artifact. */
const ARTIFACT_LINK = 'meeting-artifact.txt';

/** The first message to the agent: what it gets and what it's for. */
function briefing(name) {
  const who = name || 'the user';
  return [
    '[meeting started] Dictate & Delegate records a meeting on ' + who + "'s Mac and writes it down live. You get the transcript as it goes: what's new every three minutes, and at once when " + who + ' presses Send now. Those messages say "[sent now]": ' + who + ' wants you to act on what was just said, often in the last lines.',
    '',
    'The speakers are told apart by voice only ("Speaker A", "Speaker B"). Who they are is for you to infer from what they say, and words may be misheard.',
    '',
    'Keep one HTML page that shows the meeting, and rewrite it after each transcript message: `$BB_THREAD_STORAGE/' + PAGE + '`. ' + who + ' sees it next to the transcript or filling the app window, and it reloads when the file changes. Show what helps follow and steer the meeting: the topics so far, decisions, action items with owners, open questions, and what you found out or prepared. Visualise where it helps (a timeline, a diagram, a table). One self-contained file: inline CSS and JS, no outside resources. It must read well in light and dark mode.',
    '',
    'Also publish the page as a claude.ai artifact, so ' + who + ' can open and share it outside the app: after each rewrite, publish that same file from disk to the artifact (create the artifact when you first write the page in this meeting, then republish it after each rewrite), and write its claude.ai link to `$BB_THREAD_STORAGE/' + ARTIFACT_LINK + '`. The page has to work both as a plain file and as an artifact, so use nothing that needs the artifact runtime (connectors, stored data, asking Claude).',
    '',
    'Beyond the page, do what the meeting needs: look things up, check facts, prepare drafts. Hand longer work to child threads so you are ready for the next message. Send nothing to anyone in the meeting.',
    '',
    'When "[meeting ended]" comes, finish the page: a short summary, the decisions and the action items.',
  ].join('\n');
}

/** The title of a thread made for a meeting: "Meeting, Wed 16 Dec, 14:05" (English, like the chief's). */
function threadTitle(startedAt) {
  const d = new Date(startedAt);
  const days = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
  const months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  return 'Meeting, ' + days[d.getDay()] + ' ' + d.getDate() + ' ' + months[d.getMonth()] + ', ' + clockTime(startedAt);
}

/** Creates the meeting's thread in the project the chief is in, starting with the prompt. */
function spawnSnippet(title, prompt) {
  return (
    'const t = await bb.json(["thread","spawn","--project",' +
    JSON.stringify(bridgeLib.PROJECT) +
    ',"--title",' +
    JSON.stringify(title) +
    ',"--prompt-file","-"], {stdin: ' +
    JSON.stringify(prompt) +
    '});\nreturn {id: t.id, title: t.title, status: t.status};'
  );
}

/**
 * Looks at the agent's page: {missing} before it wrote one, else {same: true, artifact} if unchanged
 * since sha, or {sha, html, artifact}. artifact: the link it left, '' before it published one.
 */
function pageSnippet(threadId, sha) {
  return (
    'const s = await bb.json(["status"]);\n' +
    'const dir = s.dataDir + "/thread-storage/" + ' + JSON.stringify(threadId) + ';\n' +
    'const read = async (name) => {\n' +
    '  try { return await bb.json(["file","read",dir + "/" + name]); }\n' +
    '  catch (e) { if (/Path does not exist|ENOENT/.test(String(e && e.message || e))) return null; throw e; }\n' +
    '};\n' +
    'const f = await read("' + PAGE + '");\n' +
    'if (!f) return {missing: true};\n' +
    'const link = await read("' + ARTIFACT_LINK + '");\n' +
    'const artifact = link ? link.content.trim() : "";\n' +
    'if (f.sha256 === ' + JSON.stringify(sha || '') + ') return {same: true, artifact};\n' +
    'return {sha: f.sha256, html: f.content, artifact};'
  );
}

/** The message with the turns from `from` on; partial: the words still being spoken (Send now). */
function update(t, from, { now = false, ended = false, partial = null, name = '' } = {}) {
  const turns = t.turns.slice(from);
  const head = [];
  if (!t.meeting.briefed) head.push(briefing(name), '');
  const first = turns.length ? turns[0].at : 0;
  const last = turns.length ? turns[turns.length - 1].at : 0;
  let tag = '[meeting ' + t.id + ']';
  if (turns.length) tag += ' [transcript ' + clockTime(first) + '–' + clockTime(last) + ']';
  if (now) tag += ' [sent now]';
  if (ended) tag += ' [meeting ended]';
  const body = turns.length ? turnsMarkdown(turns) : 'Nothing new was said since the last message.';
  const still = partial && partial.text ? '\n\nStill speaking: **Speaker ' + (partial.speaker || '?') + '**: ' + partial.text : '';
  return head.join('\n') + tag + '\n\n' + body + still;
}

class MeetingFeed {
  /**
   * bb: the BbBridge. save(t): keeps the transcript. name(): the user's name. onChange(): the state
   * changed (the window shows it).
   */
  constructor({ bb, save, log = () => {}, clock = () => Date.now(), name = () => '', onChange = () => {}, everyMs = EVERY_MS }) {
    this.bb = bb;
    this.save = save;
    this.log = log;
    this.clock = clock;
    this.name = name;
    this.onChange = onChange;
    this.everyMs = everyMs;
    this.sending = false;
    this.error = '';
  }

  /** Links the transcript to a thread, after bb confirmed it exists. */
  async link(t, idOrLink) {
    const id = bridgeLib.threadId(idOrLink);
    if (!id) throw new Error('That is not a bb thread ID or link.');
    const s = await this.bb.run(bridgeLib.showSnippet(id));
    if (s.archived) throw new Error('That thread is archived.');
    t.meeting = { threadId: id, title: s.title, sent: t.turns.length, sentAt: this.clock(), briefed: false, pageSha: '', artifact: '' };
    this.save(t);
    this.error = '';
    this.log('meeting: ' + t.id + ' linked to ' + id);
    this.onChange();
  }

  /**
   * Makes a new thread for the meeting: it starts with the briefing, and gets what's said from now
   * on, like a linked one.
   */
  async startNew(t) {
    if (t.meeting) throw new Error('This transcript already has a meeting agent.');
    const title = threadTitle(t.startedAt);
    const prompt = briefing(this.name()) + '\n\n[meeting ' + t.id + ']';
    const r = await this.bb.run(spawnSnippet(title, prompt));
    if (!r.id) throw new Error("bb didn't say which thread it created.");
    t.meeting = { threadId: r.id, title: r.title || title, sent: t.turns.length, sentAt: this.clock(), briefed: true, pageSha: '', artifact: '', created: true };
    this.save(t);
    this.error = '';
    this.log('meeting: ' + t.id + ' has a new thread ' + r.id);
    this.onChange();
  }

  unlink(t) {
    this.log('meeting: ' + t.id + ' unlinked from ' + t.meeting.threadId);
    delete t.meeting;
    this.save(t);
    this.error = '';
    this.onChange();
  }

  /** Whether what's new should go now: there is something new, and the last send was at least everyMs ago. */
  due(t) {
    const m = t.meeting;
    return !!m && !this.sending && t.turns.length > m.sent && this.clock() - m.sentAt >= this.everyMs;
  }

  /** Sends the turns not sent yet. A failure is shown, and they go with the next send. */
  async send(t, { now = false, ended = false, partial = null } = {}) {
    const m = t.meeting;
    if (this.sending) throw new Error('The last part is still on its way to the agent.');
    const upTo = t.turns.length;
    const msg = update(t, m.sent, { now, ended, partial, name: this.name() });
    this.sending = true;
    this.onChange();
    try {
      await this.bb.tell(m.threadId, msg);
      this.log(`meeting: sent ${upTo - m.sent} turns of ${t.id} to ${m.threadId}${now ? ' (now)' : ''}${ended ? ' (ended)' : ''}`);
      m.sent = upTo;
      m.sentAt = this.clock();
      m.briefed = true;
      this.error = '';
      this.save(t);
    } catch (ex) {
      this.error = "The transcript didn't reach the meeting agent: " + ex.message;
      this.log('meeting: ' + this.error);
      throw ex;
    } finally {
      this.sending = false;
      this.onChange();
    }
  }

  /**
   * The agent's page, if it or its artifact link changed since the ones shown: {html, artifact},
   * html null when only the link changed; null otherwise.
   */
  async page(t) {
    const m = t.meeting;
    const r = await this.bb.run(pageSnippet(m.threadId, m.pageSha));
    if (r.missing || (r.same && r.artifact === (m.artifact || ''))) return null;
    if (!r.same) m.pageSha = r.sha;
    m.artifact = r.artifact;
    this.save(t);
    return { html: r.same ? null : r.html, artifact: r.artifact };
  }
}

module.exports = { MeetingFeed, briefing, update, pageSnippet, spawnSnippet, threadTitle, EVERY_MS, PAGE, ARTIFACT_LINK };
