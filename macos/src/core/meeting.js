'use strict';
// Meeting mode: the assistant follows a live transcript. It gets what was said every few minutes, or
// at once with Send now, and keeps one HTML page of the meeting, which the transcript window shows
// beside the words. Where a meeting goes on the other side is the service's to decide.
//
// How it stands is in the transcript itself (t.meeting), so it survives Pause, Resume and a restart:
// { id: the meeting's on the link, host: whose link it is, at: since when, part: the number of the
// last part, sent: turns handed to the link so far, sentAt: when, parts: [{ id, turns: the numbers
// of its turns, now, again }] (again: it didn't get there, its turns go with the next part), open: where the page can be read
// outside the app, endedAt, again: something of its end didn't get there }. Transcripts of versions before 1.0 have { threadId, artifact } instead:
// their page still shows, and nobody follows them any more.
//
// The parts are frames the link keeps on disk until the service has them, in order, across cuts and
// restarts. Each frame's id begins with the transcript's, so what comes back finds its transcript.

const { newId } = require('./link');
const { clockTime, speakerName } = require('./live-transcript');
const { tr } = require('./util');

/** How often what's new goes to the assistant while recording. */
const EVERY_MS = 3 * 60_000;
/** The connection stays this long after the last thing sent: the page follows it. */
const AFTER_MS = 10 * 60_000;
/** The largest page taken. */
const PAGE_MAX = 2 * 1024 * 1024;

/** "Meeting, Wed 16 Dec, 14:05" (English, like everything the assistant gets from the app itself). */
function title(startedAt) {
  const d = new Date(startedAt);
  const days = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
  const months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  return 'Meeting, ' + days[d.getDay()] + ' ' + d.getDate() + ' ' + months[d.getMonth()] + ', ' + clockTime(startedAt);
}

/** One paragraph per turn; partial: the words still being spoken. '' when nothing was said since the last part. */
function words(turns, partial, now) {
  const lines = turns.map((x) => `${speakerName(x.speaker)}, ${clockTime(x.at)}: ${x.text}`);
  if (partial && partial.text) lines.push(`${speakerName(partial.speaker)}, ${clockTime(now)} (still speaking): ${partial.text}`);
  return lines.join('\n\n');
}

/** The transcript a frame's or a meeting's id belongs to, '' for none. */
const transcriptOf = (id) => (/^(\d{8}-\d{6})-/.exec(String(id || '')) || [])[1] || '';

/** Somebody follows it right now. */
const followed = (t) => !!(t && t.meeting && t.meeting.id && !t.meeting.endedAt);

/** The numbers of the turns not handed over yet, and of those in parts that didn't get there. */
function pending(t) {
  const m = t.meeting;
  const lost = new Set(m.parts.filter((p) => p.again).flatMap((p) => p.turns));
  return [...t.turns.keys()].filter((i) => i >= m.sent || lost.has(i));
}

class MeetingFeed {
  /**
   * link: the Link. load(id): a transcript, the one recording as it is (throws when it's gone).
   * save(t): keeps it. page(id, html): keeps the page of transcript id. onChange(): the window shows
   * it. onPage(id): there's a new page. problem({ title, text }): something he must hear of.
   */
  constructor({ link, load, save, page, log = () => {}, clock = () => Date.now(), onChange = () => {}, onPage = () => {}, problem = () => {}, everyMs = EVERY_MS }) {
    Object.assign(this, { link, load, save, page, log, clock, onChange, onPage, problem, everyMs });
    /** What went wrong last, by transcript: shown until something gets through again. */
    this.errors = new Map();
    /** Frames on their way, by transcript. */
    this.going = new Map();
    this.release = null;
    this.wantedTill = 0;
    link.on('page', (m) => this.came(m));
    link.on('failed', (m) => this.lost(m.to, m.why));
    link.on('dropped', ({ frame }, why) => this.lost(frame.id, why));
  }

  /** Why nobody can follow a transcript, in words; '' when somebody can. */
  whyNot() {
    if (!this.link.configured()) return tr('Nobody follows this transcript: no assistant is connected (Settings → Assistant).');
    if (!this.link.accepts('meeting')) return tr("Nobody follows this transcript: %1$s doesn't take meetings.", this.link.who());
    return '';
  }

  /** For the window: { who, whyNot, sending, waiting: why it can't go right now, error, everyMs }. */
  state(id) {
    const sending = (this.going.get(id) || 0) > 0;
    const s = this.link.status();
    return { who: this.link.who(), whyNot: this.whyNot(), sending, waiting: sending && !s.ready ? s.reason : '', error: this.errors.get(id) || '', everyMs: this.everyMs };
  }

  /** From now on it's followed: what is said after this goes. */
  follow(t) {
    if (followed(t)) return;
    const why = this.whyNot();
    if (why) throw new Error(why);
    const at = this.clock();
    t.meeting = { id: t.id + '-' + newId(), host: this.link.host(), at, part: 0, sent: t.turns.length, sentAt: at, parts: [], open: '', endedAt: 0 };
    this.errors.delete(t.id);
    this.log('meeting: ' + t.id + ' is followed (' + t.meeting.id + ')');
    this.save(t);
    this.frame(t, { t: 'meeting', state: 'started', at, title: title(t.startedAt), user: null });
  }

  /** Whether something should go now: there is something, and the last part went at least everyMs ago. */
  due(t) {
    if (!followed(t) || this.clock() - t.meeting.sentAt < this.everyMs) return false;
    return pending(t).length > 0 || t.meeting.parts.some((p) => p.again);
  }

  /** What hasn't gone yet goes. Resolves once it arrived, or it's known that it didn't (then it goes with the next). */
  send(t, { now = false, partial = null } = {}) {
    if (!followed(t)) throw new Error(tr('Nobody follows this transcript.'));
    const m = t.meeting;
    if (m.host !== this.link.host()) {
      this.gone(t);
      throw new Error(this.errors.get(t.id));
    }
    const at = this.clock();
    const turns = pending(t);
    const lost = m.parts.filter((p) => p.again);
    const part = { id: t.id + '-' + newId(), turns, now: now || lost.some((p) => p.now) };
    m.parts = [...m.parts.filter((p) => !p.again), part];
    m.part++;
    m.sent = t.turns.length;
    m.sentAt = at;
    this.log(`meeting: part ${m.part} of ${t.id}, ${turns.length} turns${part.now ? ' (now)' : ''}`);
    const arrived = this.frame(t, { t: 'transcript', id: part.id, part: m.part, text: words(turns.map((i) => t.turns[i]), partial, at), now: part.now, at });
    this.save(t);
    return arrived;
  }

  /** It's over: the rest goes, then the end. */
  end(t) {
    if (!followed(t)) return Promise.resolve();
    const m = t.meeting;
    if (m.host !== this.link.host()) {
      this.gone(t);
      return Promise.resolve();
    }
    if (pending(t).length || m.parts.some((p) => p.again)) this.send(t);
    return this.over(t);
  }

  over(t) {
    t.meeting.endedAt = this.clock();
    this.log('meeting: ' + t.id + ' ended');
    const arrived = this.frame(t, { t: 'meeting', state: 'ended', at: t.meeting.endedAt });
    this.save(t);
    return arrived;
  }

  again(t) {
    t.meeting.endedAt = 0;
    t.meeting.again = false;
    this.errors.delete(t.id);
    return this.end(t);
  }

  /** The link was changed: whoever followed is gone. */
  gone(t) {
    t.meeting.endedAt = this.clock();
    this.log('meeting: ' + t.id + ': the link was changed');
    this.fault(t, tr('The link was changed, so nobody follows this transcript any more.'));
    this.save(t);
  }

  frame(t, f) {
    const id = t.id;
    const frame = { id: id + '-' + newId(), ...f, meeting: t.meeting.id };
    this.going.set(id, (this.going.get(id) || 0) + 1);
    this.wantedTill = this.clock() + AFTER_MS;
    this.keepConnected();
    const sent = this.link.send(frame, { keep: true }).then(
      // What still has to go again stays said.
      () => void (t.meeting.again || t.meeting.parts.some((p) => p.again) || this.errors.delete(id)),
      (ex) => this.lost(frame.id, ex.message),
    );
    this.onChange();
    return sent.finally(() => {
      this.going.set(id, this.going.get(id) - 1);
      this.onChange();
    });
  }

  /** recording: a followed transcript is being recorded. The connection stays while it lasts, and a while after. */
  keepConnected(recording = this.recording) {
    this.recording = recording;
    const wanted = recording || this.clock() < this.wantedTill;
    if (wanted && !this.release) this.release = this.link.hold();
    if (!wanted && this.release) {
      this.release();
      this.release = null;
    }
  }

  /** One of our frames didn't get to the assistant: a part's turns go with the next one. */
  lost(frameId, why) {
    const id = transcriptOf(frameId);
    if (!id) return;
    let t;
    try {
      t = this.load(id);
    } catch {
      return this.log('meeting: ' + frameId + " didn't arrive (" + why + '), and its transcript is deleted');
    }
    const m = t.meeting;
    if (!m || !m.id) return;
    const part = m.parts.find((p) => p.id === frameId);
    if (part) part.again = true;
    this.log('meeting: ' + frameId + " didn't arrive: " + why);
    if (!followed(t)) {
      this.fault(t, part ? tr("The last part of the meeting didn't reach %1$s: %2$s", this.link.who(), why) : tr("The end of the meeting didn't reach %1$s: %2$s", this.link.who(), why));
      this.problem({ title: tr('Meeting: not all of it arrived'), text: this.errors.get(id) + ' ' + tr('Live transcript → this meeting → Send again.') });
      m.again = true;
    } else this.fault(t, part ? tr("The last part didn't reach %1$s: %2$s. It goes again with the next one.", this.link.who(), why.replace(/\.$/, '')) : tr("The meeting's start didn't reach %1$s: %2$s", this.link.who(), why));
    this.save(t);
  }

  fault(t, text) {
    this.errors.set(t.id, text);
    this.onChange();
  }

  /** The assistant's page of a meeting. */
  came({ meeting, html, open }) {
    const id = transcriptOf(meeting);
    let t;
    try {
      t = this.load(id);
    } catch {
      return this.log('meeting: a page came for ' + meeting + ', whose transcript is deleted');
    }
    if (!t.meeting || t.meeting.id !== meeting) return this.log('meeting: a page came for ' + meeting + ', which nobody follows any more');
    t.meeting.open = /^https:\/\//.test(open || '') ? open : '';
    if (typeof html !== 'string' || Buffer.byteLength(html) > PAGE_MAX) this.fault(t, tr('A new meeting page came, but it is larger than 2 MB, so the last one stays.'));
    else
      try {
        this.page(id, html);
      } catch (ex) {
        this.log('meeting: ' + ex.message);
        this.fault(t, tr("A new meeting page came, but it couldn't be saved: %1$s", ex.message));
      }
    this.save(t);
    this.onPage(id);
  }
}

module.exports = { MeetingFeed, title, words, followed, pending, transcriptOf, EVERY_MS, AFTER_MS };
