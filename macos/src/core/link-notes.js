'use strict';
// The notes on both ends of the link: how a note goes to the assistant (its words, what you pasted,
// the files), and what comes back for it: text to insert, that it's done, that no answer comes. Also
// the messages of a call, which the link keeps by itself: each becomes a note once it arrived, or
// once it's clear that it won't go by itself.
//
// A note belongs to a message by its request (chiefRequest: the message's id on the link).

const crypto = require('crypto');
const { tr } = require('./util');
const flow = require('./note-flow');
const { Refused } = require('./link');
const { createEntry } = require('./dictation');

const noop = () => {};

class LinkNotes {
  /**
   * link: the Link; history: { all(), saveJson(json) }; attachments: { texts(id), binaries(id) };
   * dictation(): the Dictation (its update() changes a saved note, one change at a time);
   * inCall(call): that call is going on; changed(id): a note was saved; problem({ id, title, text }).
   */
  constructor({ link, history, attachments, dictation, inCall = () => false, changed = noop, problem = noop, log = noop, clock = () => Date.now() }) {
    Object.assign(this, { link, history, attachments, dictation, inCall, changed, problem, log, clock });
    /** What comes is worked off one after the other, as it came. */
    this.last = Promise.resolve();
    const on = (event, fn) =>
      link.on(event, (...args) => {
        this.last = this.last.then(() => fn.apply(this, args)).catch((ex) => {
          log('link: ' + event + ': ' + ((ex && ex.stack) || ex));
          if (event !== 'progress') problem({ id: '', title: tr('Something from %1$s could not be saved', link.who()), text: String((ex && ex.message) || ex) });
        });
      });
    on('arrived', this.arrived);
    on('withdrawn', this.withdrawn);
    on('insert', this.insert);
    on('failed', this.failed);
    on('done', (m) => this.dictation().answerDone(m.to));
    const waited = new Set();
    on('progress', (m) => {
      this.dictation().progress(m.to, m.what, m.why);
      if (m.what === 'waiting') waited.add(m.to);
      else if (!waited.delete(m.to)) return;
      const note = this.find(m.to); // Its page says that it waits, and why.
      if (note) this.changed(note.id);
    });
  }

  // ---------------------------------------------------------------- there

  /**
   * One note's words, under its request; resolves { files, failed } once the service has them. What
   * was pasted or attached goes along; a file the service won't take is named instead, and one that
   * couldn't be handed over makes this a failed try.
   */
  async send(note, text, request) {
    const { link } = this;
    const from = note.recordingId || note.id;
    const parts = this.attachments.texts(from).map(([name, t]) => (name === 'pasted text' ? { kind: 'pasted', text: t } : { kind: 'context', from: name, text: t }));
    const failed = [];
    const files = (
      await Promise.all(
        this.attachments.binaries(from).map(async (b, i) => {
          const name = b.fileName();
          try {
            if (!link.accepts('files')) throw new Refused(tr("%1$s doesn't take files", link.who(true)));
            return await link.upload(request + '-' + i, { name, type: b.mimeType, data: b.data });
          } catch (ex) {
            if (!(ex instanceof Refused)) throw ex;
            failed.push(name + ' (' + ex.message + ')');
            return null;
          }
        }),
      )
    ).filter(Boolean);
    if (failed.length) parts.push({ kind: 'context', from: 'Dictate & Delegate', text: "Attached, but it couldn't be passed on: " + failed.join('; ') });
    const call = typeof note.fromCall === 'string' ? note.fromCall : null; // true: only its sound was left.
    await link.said({ id: request, from: call ? 'call' : 'dictation', call, text, missed: note.chiefMissed || [], parts, files });
    return { files: files.length, failed };
  }

  /** The note's text to insert was taken: inserted, copied or opened. */
  async took(id) {
    let n = 0;
    await this.dictation().update(id, (e) => {
      if (e.chiefReplyBox === this.link.box()) n = Number(e.chiefReplyN) || 0;
      delete e.chiefReplyN;
      delete e.chiefReplyBox;
    });
    if (n) this.link.heard([n]).catch(noop); // Kept until it's there.
  }

  // ---------------------------------------------------------------- and back

  find(request) {
    const e = request && this.history.all().find((x) => x.json.chiefRequest === request);
    return e ? e.json : null;
  }

  add(json) {
    this.history.saveJson(json);
    this.changed(json.id);
  }

  /** A call's message is there: its note. */
  arrived({ note }) {
    this.add({ ...note, chiefSent: this.clock() });
  }

  /** A call's message doesn't go by itself any more: a note that waits for you, with the message's id. */
  withdrawn({ frame, note }, why) {
    const now = this.clock();
    const json = { ...createEntry(crypto.randomUUID(), '', 0, frame.at), status: 'complete', text: frame.text, raw: frame.text, original: frame.text, ...note };
    for (const k of ['handsFree', 'chiefThread', 'chiefSent']) delete json[k];
    Object.assign(json, { fromCall: frame.call, chiefAskedAt: now, chiefRequest: frame.id, chiefMissed: frame.missed || [], chiefFailed: why, chiefFailedAt: now, chiefLastTry: now, chiefTries: 1, route: 'chief', intent: { to: 'chief', assistant: 0, at: json.created } });
    flow.event(json, now, "said in a call; it didn't go: " + why);
    this.add(json);
    this.problem({ id: json.id, title: tr('Not sent to %1$s', this.link.who()), text: tr('What you said in a call: %1$s', why) });
  }

  /** Text to insert: it belongs to the note that asked for it, else it's a note of its own. */
  async insert(m) {
    if (!m.text) return;
    const note = this.find(m.to);
    const now = this.clock();
    const mark = { chiefReplyN: m.n, chiefReplyBox: this.link.box() };
    if (!note) {
      const json = createEntry(crypto.randomUUID(), '', 0, Number(m.at) || now);
      return this.add({ ...json, status: 'complete', title: m.title || tr('Text from %1$s', this.link.who()), text: m.text, raw: m.text, original: m.text, received: true, ...mark });
    }
    // A second one doesn't push out the first: that becomes a note of its own.
    if (note.chiefReply && note.chiefReply !== m.text)
      this.add({ ...createEntry(crypto.randomUUID(), '', 0, Number(note.chiefReplyAt) || now), status: 'complete', title: tr('Text from %1$s', this.link.who()), text: note.chiefReply, raw: note.chiefReply, original: note.chiefReply, received: true });
    await this.dictation().update(note.id, (e) => Object.assign(e, { chiefReply: m.text, chiefReplyAt: now, ...mark }));
    this.dictation().replied(m.to, m.text);
  }

  /** It arrived, and no answer comes. */
  async failed({ to, why }) {
    const note = this.find(to);
    if (!note) return this.log('link: no answer to ' + to + ', which has no note: ' + why);
    const d = this.dictation();
    if (d.sendingNotes.has(note.id)) await d.sendingNotes.get(note.id).catch(noop); // Its own end is written down first.
    const now = this.clock();
    // In the call you hear it, and say it again or don't.
    if (note.handsFree && this.inCall(note.call)) return d.update(note.id, (e) => flow.event(e, now, 'no answer came: ' + why));
    const words = tr('It arrived, but no answer came: %1$s', why);
    await d.update(note.id, (e) => {
      if (e.handsFree) {
        delete e.handsFree;
        e.fromCall = e.call;
      }
      flow.unanswered(e, words, now);
      e.chiefAskedAt = now; // Said below, once.
    });
    d.answerFailed(to, words);
    this.problem({ id: note.id, title: tr('No answer from %1$s', this.link.who()), text: why });
  }
}

module.exports = { LinkNotes };
