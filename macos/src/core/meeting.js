'use strict';
// Meeting mode: the assistant follows a live transcript. It gets what was said every few minutes, or
// at once with Send now, and keeps one HTML page of the meeting, which the transcript window shows
// beside the words. Where a meeting goes on the other side is the service's to decide.
//
// How it stands is in the transcript itself (t.meeting), so it survives Pause, Resume and a restart:
// { id: the meeting's on the link, host: whose link it is, at: since when, part: the number of the
// last part, sent: turns handed to the link so far, sentAt: when, parts: [{ id, turns: the numbers
// of its turns, now, again }] (again: why it
// didn't get there, or the assistant stopped at it: its turns go with the next part), open: where the page can be read
// outside the app, endedAt, again: why its end isn't done with }. Transcripts of versions before 1.0 have { threadId, artifact } instead:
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
    link.on('progress', (m) => m.what === 'delivered' && this.goesOn(m.to));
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
    t.meeting.again = '';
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
    const before = this.errors.get(id);
    const sent = this.link.send(frame, { keep: true }).then(
      () => {
        // An error from before is over, unless something still has to go again; one that came meanwhile stays.
        if (!t.meeting.again && !t.meeting.parts.some((p) => p.again) && this.errors.get(id) === before) this.errors.delete(id);
      },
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

  /** The transcript one of our frames is of, null for none or a deleted one. */
  of(frameId) {
    const id = transcriptOf(frameId);
    try {
      const t = id && this.load(id);
      return t && t.meeting && t.meeting.id ? t : null;
    } catch {
      return null;
    }
  }

  /** One of our frames didn't get to the assistant, or it stopped before it was through with it: a part's turns go with the next one. */
  lost(frameId, reason) {
    const t = this.of(frameId);
    if (!t) return transcriptOf(frameId) && this.log('meeting: ' + frameId + ' failed (' + reason + '), and its transcript is gone');
    const m = t.meeting;
    const why = String(reason || tr('no reason given')).replace(/\.$/, '');
    const part = m.parts.find((p) => p.id === frameId);
    if (part) part.again = why;
    this.log('meeting: ' + frameId + ' failed: ' + why);
    const who = this.link.who();
    if (followed(t)) this.fault(t, part ? tr('Something went wrong with the last part for %1$s: %2$s. It goes again with the next one.', who, why) : tr('Something went wrong with the start of the meeting for %1$s: %2$s.', who, why));
    else {
      const told = m.again === why; // A part and the end fail together: one notice.
      m.again = why;
      this.fault(t, this.unfinished(why));
      if (!told) this.problem({ title: tr("The meeting isn't finished"), text: this.errors.get(t.id) + ' ' + tr('Live transcript → this meeting → Send again.') });
    }
    this.save(t);
  }

  /** The assistant goes on after it stopped: the error is over, and with it what failed for the same reason. */
  goesOn(frameId) {
    const t = this.of(frameId);
    if (!t) return;
    const m = t.meeting;
    const part = m.parts.find((p) => p.id === frameId);
    const why = part ? part.again : m.again;
    if (why) for (const p of m.parts) if (p.again === why) p.again = '';
    // Another one that never got there still has to go.
    if (m.again) m.again = (m.parts.find((p) => p.again) || {}).again || '';
    if (m.again) this.fault(t, this.unfinished(m.again));
    else if (this.errors.delete(t.id)) this.log('meeting: ' + t.id + ': the assistant goes on');
    this.save(t);
    this.onChange();
  }

  unfinished(why) {
    return tr("%1$s couldn't finish the meeting: %2$s.", this.link.who(true), why);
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
