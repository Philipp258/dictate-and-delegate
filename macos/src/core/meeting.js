'use strict';
// Meeting mode: the assistant follows a live transcript. It gets what was said every few minutes, or
// at once with Send now, and keeps one HTML page of the meeting, which the transcript window shows
// beside the words. Where a meeting goes on the other side is the service's to decide.
//
// How it stands is in the transcript itself (t.meeting), so it survives Pause, Resume and a restart:
// { id: the meeting's on the link, link: which link it is, ends: the ids of its start and end frames, at: since when, part: the number of the
// last part, sent: turns handed to the link so far, sentAt: when, parts: [{ id, turns: the numbers
// of its turns, now, again }] (again: why it
// didn't get there, or the assistant stopped at it: its turns go with the next part), open: where the page can be read
// outside the app, page: { file, size } of the newest page while it isn't fetched yet, endedAt, again: why its end isn't done with }. Transcripts of versions before 1.0 have { threadId, artifact } instead:
// their page still shows, and nobody follows them any more.
//
// The parts are frames the link keeps on disk until the service has them, in order, across cuts and
// restarts. Each frame's id begins with the transcript's, so what comes back finds its transcript.

const { newId, Refused } = require('./link');
const { clockTime, speakerName } = require('./live-transcript');
const { tr } = require('./util');

/** How often what's new goes to the assistant while recording. */
const EVERY_MS = 3 * 60_000;
/** The connection stays this long after the last thing sent: the page follows it. */
const AFTER_MS = 10 * 60_000;
/** The last page can take longer: for this long after that, it connects this often for this moment. */
const LATE = { ms: 2 * 3600_000, every: 15 * 60_000, look: 30_000 };
/** A page that couldn't be fetched is tried again after these, then at the last. */
const PAGE_AGAIN = [2_000, 5_000, 15_000, 60_000, 5 * 60_000];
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
   * it. onPage(id): there's a new page. problem({ title, text }): something you must hear of.
   */
  constructor({ link, load, save, page, log = () => {}, clock = () => Date.now(), onChange = () => {}, onPage = () => {}, problem = () => {}, everyMs = EVERY_MS, pageAgain = PAGE_AGAIN }) {
    Object.assign(this, { link, load, save, page, log, clock, onChange, onPage, problem, everyMs, pageAgain });
    /** What went wrong last, by transcript: shown until something gets through again. */
    this.errors = new Map();
    /** The same for its page, which comes another way: shown until one is there. */
    this.pageErrors = new Map();
    /** By transcript: a page being fetched, how often it failed, and when it's tried again. */
    this.fetching = new Set();
    /** The pages named but not kept with their transcripts yet: the disk can be full just then. */
    this.named = new Map();
    this.tries = new Map();
    this.timers = new Map();
    /** Frames on their way, by transcript. */
    this.going = new Map();
    this.release = null;
    this.wantedTill = 0;
    /** The next look for a late page, and until when the present one lasts. */
    this.nextLook = 0;
    this.lookTill = 0;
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
    return { who: this.link.who(), whyNot: this.whyNot(), sending, waiting: sending && !s.ready ? s.reason : '', error: this.errors.get(id) || this.pageErrors.get(id) || '', everyMs: this.everyMs };
  }

  /** From now on it's followed: what is said after this goes. */
  follow(t) {
    if (followed(t)) return;
    const why = this.whyNot();
    if (why) throw new Error(why);
    const at = this.clock();
    // Followed before: what didn't get there then, or turns out not to have, still goes.
    const parts = t.meeting && t.meeting.link === this.link.which() ? t.meeting.parts : [];
    t.meeting = { id: t.id + '-' + newId(), link: this.link.which(), ends: [], at, part: 0, sent: t.turns.length, sentAt: at, parts, open: '', endedAt: 0 };
    this.errors.delete(t.id);
    this.pageErrors.delete(t.id);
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
    if (m.link !== this.link.which()) {
      this.gone(t);
      throw new Error(this.errors.get(t.id));
    }
    const at = this.clock();
    const turns = pending(t);
    // The parts that didn't get there are in this one now; what you wanted acted on stays that.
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
    if (m.link !== this.link.which()) {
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

  /** A part of a meeting that's over didn't get there, and you want it sent again: that part, then the end once more. */
  again(t) {
    const before = structuredClone(t.meeting);
    t.meeting.endedAt = 0;
    t.meeting.again = '';
    this.errors.delete(t.id);
    try {
      return this.end(t);
    } catch (ex) {
      // It couldn't be kept (a full disk): as unfinished as it was, so it can be sent again.
      t.meeting = { ...before, again: ex.message };
      this.fault(t, this.unfinished(ex.message.replace(/\.$/, '')));
      throw ex;
    }
  }

  /** The transcript is deleted: its words that haven't gone yet don't go any more. */
  forget(id) {
    this.named.delete(id);
    this.link.takeBack((f) => f.t === 'transcript' && transcriptOf(f.id) === id);
    this.errors.delete(id);
    this.pageErrors.delete(id);
    clearTimeout(this.timers.get(id));
    this.timers.delete(id);
  }

  /** At the start of the app, for each transcript: what its meeting still waits for. */
  recall(t) {
    const m = t.meeting;
    if (!m || !m.id) return;
    if (m.page) this.fetchPage(t.id); // Named before the app stopped, not fetched yet.
    if (followed(t)) return this.end(t);
    if (m.link === this.link.which()) this.wantedTill = Math.max(this.wantedTill, m.endedAt + AFTER_MS);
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
    if (f.t === 'meeting') t.meeting.ends.push(frame.id);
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
    const now = this.clock();
    let wanted = recording || now < this.wantedTill;
    if (wanted) this.nextLook = 0;
    else if (now < this.wantedTill + LATE.ms) {
      if (!this.nextLook) this.nextLook = this.wantedTill + LATE.every;
      if (now >= this.nextLook) {
        this.nextLook = now + LATE.every;
        this.lookTill = now + LATE.look;
      }
      wanted = now < this.lookTill;
    }
    if (wanted && !this.release) this.release = this.link.hold();
    if (!wanted && this.release) {
      this.release();
      this.release = null;
    }
  }

  /** The transcript one of our frames is of, null for none, a deleted one, or a frame of an earlier meeting of it. */
  of(frameId) {
    const id = transcriptOf(frameId);
    try {
      const t = id && this.load(id);
      const m = t && t.meeting;
      return m && m.id && (m.ends.includes(frameId) || m.parts.some((p) => p.id === frameId)) ? t : null;
    } catch {
      return null;
    }
  }

  /** One of our frames didn't get to the assistant, or it stopped before it was through with it: a part's turns go with the next one. */
  lost(frameId, reason) {
    const t = this.of(frameId);
    if (!t) return transcriptOf(frameId) && this.log('meeting: ' + frameId + ' failed (' + reason + '), and its transcript or that meeting is gone');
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

  /** The assistant's page of a meeting changed: it's fetched beside the connection, so it holds up no answer. */
  came({ meeting, file, size, open }) {
    const id = transcriptOf(meeting);
    let t;
    try {
      t = this.load(id);
    } catch {
      return this.log('meeting: a page came for ' + meeting + ', whose transcript is deleted');
    }
    if (!t.meeting || t.meeting.id !== meeting) return this.log('meeting: a page came for ' + meeting + ', which nobody follows any more');
    if (!/^[\w-]{8,64}$/.test(file || '')) return this.log('meeting: a page came for ' + meeting + ' without its file');
    t.meeting.open = /^https:\/\//.test(open || '') ? open : '';
    t.meeting.page = { file, size: Number(size) || 0 };
    this.named.set(id, t.meeting.page);
    try {
      this.save(t); // The link won't name it again, also after a restart.
      this.named.delete(id);
    } catch (ex) {
      this.log('meeting: the news of a page of ' + id + ' is only in memory: ' + ex.message);
    }
    this.tries.delete(id); // A new one is tried at once.
    this.fetchPage(id);
  }

  /** Fetches the newest page of a transcript's meeting, if there's one it doesn't have yet; again later when it can't. */
  async fetchPage(id) {
    clearTimeout(this.timers.get(id));
    this.timers.delete(id);
    if (this.fetching.has(id)) return; // It looks for a newer one when it's through.
    this.fetching.add(id);
    try {
      for (;;) {
        const wanted = this.wantedPage(id);
        if (!wanted) return;
        let html = null;
        let failed = null;
        try {
          if (wanted.size > PAGE_MAX) throw new Refused(tr('it is larger than %1$d MB', 2));
          html = await this.link.download(wanted.file, PAGE_MAX);
        } catch (ex) {
          failed = ex;
        }
        const now = this.wantedPage(id);
        if (!now) return;
        if (now.file !== wanted.file) continue; // A newer one came meanwhile.
        if (this.settle(id, html, failed)) continue;
        const n = this.tries.get(id) || 0;
        this.tries.set(id, n + 1);
        const timer = setTimeout(() => this.fetchPage(id), this.pageAgain[Math.min(n, this.pageAgain.length - 1)]);
        if (timer.unref) timer.unref();
        this.timers.set(id, timer);
        return;
      }
    } catch (ex) {
      this.log('meeting: page of ' + id + ': ' + ((ex && ex.stack) || ex));
      this.pageFault(id, tr("The new meeting page couldn't be fetched: %1$s", (ex && ex.message) || String(ex)));
    } finally {
      this.fetching.delete(id);
    }
  }

  /** What's to be fetched for a transcript, null for nothing: also when it's deleted or the link is another one. */
  wantedPage(id) {
    let t;
    try {
      t = this.load(id);
    } catch {
      return null;
    }
    const m = t.meeting;
    const page = this.named.get(id) || (m && m.page);
    if (!m || !page) return null;
    if (m.link === this.link.which()) return page;
    this.log('meeting: the page of ' + id + " isn't fetched: the link was changed");
    delete m.page;
    this.named.delete(id);
    this.save(t);
    return null;
  }

  /** What became of a fetch. True when it's over, false when it has to be tried again. */
  settle(id, html, failed) {
    let text = '';
    if (failed instanceof Refused) text = tr('A new meeting page came, but %1$s, so the last one stays.', failed.message);
    else if (failed) {
      this.log('meeting: page of ' + id + ' not fetched: ' + failed.message);
      // Once or twice is a short gap in the line; what stays so is said.
      if ((this.tries.get(id) || 0) >= 2) this.pageFault(id, tr("The new meeting page couldn't be fetched: %1$s. It is tried again by itself.", failed.message.replace(/\.$/, '')));
      return false;
    } else if (html === null) this.log('meeting: page of ' + id + ' is gone: a newer one is on its way');
    else
      try {
        this.page(id, html);
      } catch (ex) {
        this.log('meeting: ' + ex.message);
        this.pageFault(id, tr("A new meeting page came, but it couldn't be saved: %1$s. It is tried again by itself.", ex.message.replace(/\.$/, '')));
        return false;
      }
    const t = this.load(id);
    delete t.meeting.page;
    this.named.delete(id);
    this.save(t);
    this.tries.delete(id);
    if (text) this.pageFault(id, text);
    else if (html !== null) {
      this.pageErrors.delete(id);
      this.onChange();
    }
    this.onPage(id);
    return true;
  }

  pageFault(id, text) {
    this.pageErrors.set(id, text);
    this.onChange();
  }
}

module.exports = { MeetingFeed, title, words, followed, pending, transcriptOf, EVERY_MS, AFTER_MS };
