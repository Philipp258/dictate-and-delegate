'use strict';
// The cases the phone and the Mac share (docs/translator-cases.json), run through the
// translator with a clock of their own; and a real answer of each service, through the parsers.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const { Translator } = require('../src/core/translate/translator');
const { Conversation } = require('../src/core/translate/conversation');
const { Soniox } = require('../src/core/translate/protocols');

const ROOT = path.join(__dirname, '..', '..');
const { cases } = JSON.parse(fs.readFileSync(path.join(ROOT, 'docs', 'translator-cases.json'), 'utf8'));

const pcm = (level) => {
  const b = Buffer.alloc(640);
  for (let i = 0; i < 320; i++) b.writeInt16LE(Math.round(Math.sin(i / 3) * level * 46000), i * 2);
  return b;
};
const LOUD = pcm(0.1),
  QUIET = pcm(0.001);
const WHY = { stopped: 'SPEECH', cut: 'SPEECH', other: 'OTHER', paused: 'PAUSED', muted: 'MUTED' };

async function run(c) {
  const cfg = { mine: 'de', theirs: 'es', listen: false, role: 'NONE', aloud: false, silenceMs: 2000, readMs: 1000, ...c.config };
  let now = 0;
  const got = { read: [], asked: [], finish: [], translate: [] };
  const notes = [];
  const t = new Translator({
    settings: { mode: cfg.listen ? 'listen' : 'talk', mic: true, system: false, mine: cfg.mine, theirs: cfg.theirs, role: { NONE: '', HELPER: 'helper', TEACHER: 'teacher' }[cfg.role], read: cfg.aloud, silenceMs: cfg.silenceMs, service: 'soniox' },
    access: async () => ({}),
    explain: (e) => e,
    store: { save() {} },
    now: () => now,
    later: (fn) => fn(),
    text: {
      cost: 0,
      translate: (text, from, to) => (got.translate.push([text, from, to]), new Promise(() => {})),
      decide: async () => (got.asked.push(now), true),
      note: () => new Promise((r) => notes.push(r)),
    },
    say(text, { lang, ended }) {
      const r = { text, lang, at: now, over: now + cfg.readMs, ended };
      got.read.push(r);
      return { stop: () => ((r.stopped = now), (r.over = null)) };
    },
  });
  t.running = true;
  t.speech.finish = () => got.finish.push(now);
  t.speech.pause = async () => {};
  const events = [...c.events];
  let loud = -1;
  for (; now <= c.until; now += 20) {
    for (; events.length && events[0].at <= now; events.shift()) {
      const e = events[0];
      const line = { text: e.text, lang: e.lang, voice: e.voice, source: '', tr: e.tr || '' };
      if (e.t === 'sound') loud = e.at + e.ms;
      else if (e.t === 'partial') t.chat.live(line, now);
      else if (e.t === 'line') t.line({ ...line, startMs: e.start || 0, endMs: e.end || 0 });
      else if (e.t === 'moreTranslation') t.more(e.text, '');
      else if (e.t === 'translated') t.chat.translated(e.line, e.text);
      else if (e.t === 'notTranslated') t.chat.translated(e.line, '', { failed: true });
      else if (e.t === 'offline') t.connection('reconnecting', {});
      else if (e.t === 'online') t.connection('listening', {});
      else if (e.t === 'pause') await t.pause();
      else if (e.t === 'resume') t.running = true;
      else if (e.t === 'mute') t.settings.muted = true;
      else if (e.t === 'note') notes.shift()({ mine: e.mine, theirs: e.theirs, for: e.forWhom });
      else if (e.t === 'end') t.chat.close(now);
      else throw new Error('an event this test does not know: ' + e.t);
    }
    if (now % 100 === 0 || (c.events.some((e) => e.at > now - 40 && e.at <= now))) await new Promise(setImmediate);
    // A voice has gaps between its syllables; a steady tone would become the background.
    t.audio(now < loud && now % 300 < 240 ? LOUD : QUIET, null);
    if (now % 100 === 0) t.tick();
    for (const r of got.read)
      if (r.over !== null && r.over <= now) {
        r.over = null;
        r.ended(true);
      }
  }
  // As they're on screen: one bubble per group, a voice nobody knows yet on the side of its language.
  const side = (l) => ({ me: 'ME', them: 'THEM', src: 'SOURCE', unsure: l.lang === cfg.mine ? 'ME' : 'THEM' })[l.who];
  got.bubbles = [];
  for (const i of t.chat.items) {
    const last = got.bubbles.at(-1);
    if (i.kind === 'note') got.bubbles.push({ note: i.mine });
    else if (i.group && last && last.group === i.group) last.lines.push(i);
    else if (i.kind === 'line') got.bubbles.push({ group: i.group, lines: [i] });
  }
  for (const b of got.bubbles.filter((x) => x.lines)) {
    b.who = side(b.lines.find((l) => !l.reaction) || b.lines[0]);
    b.texts = b.lines.map((l) => l.text);
    b.reactions = b.lines.filter((l) => l.reaction).map((l) => l.text);
    b.failed = b.lines.filter((l) => l.state === 'failed').map((l) => l.text);
  }
  got.translations = t.chat.items.filter((i) => i.tr).map((i) => i.tr);
  got.cuts = t.chat.items.filter((i) => WHY[i.read]).map((i) => [i.text, WHY[i.read]]);
  got.open = !!t.chat.turn;
  return got;
}

const near = (a, b, what) => assert.ok(Math.abs(a - b) <= 200, `${what}: ${a} instead of ${b}`);

for (const c of cases)
  test('case: ' + c.name, async () => {
    const got = await run(c);
    for (const [k, want] of Object.entries(c.expect)) {
      if (k === 'bubbles') {
        assert.deepEqual(got.bubbles.map((b) => b.note || b.texts), want.map((b) => b.note || b.texts), 'bubbles');
        want.forEach((b, i) => {
          for (const x of ['who', 'reactions', 'failed']) if (b[x]) assert.deepEqual(got.bubbles[i][x], b[x], x + ' of bubble ' + (i + 1));
        });
      } else if (k === 'read') {
        assert.deepEqual(got.read.map((r) => [r.text, r.lang]), want.map((r) => [r.text, r.lang]), 'read');
        want.forEach((r, i) => {
          near(got.read[i].at, r.at, 'read at');
          if (r.stopped) near(got.read[i].stopped, r.stopped, 'stopped');
          else assert.equal(got.read[i].stopped, undefined, 'read to its end');
        });
      } else if (k === 'asked' || k === 'finish') {
        assert.equal(got[k].length, want.length, k + ': ' + got[k]);
        want.forEach((at, i) => near(got[k][i], at, k));
      } else if (['cuts', 'open', 'translate', 'translations'].includes(k)) assert.deepEqual(got[k], want, k);
      else throw new Error('an expectation this test does not know: ' + k);
    }
  });

test('aRealConversationThroughSoniox', () => {
  const answers = JSON.parse(fs.readFileSync(path.join(ROOT, 'app', 'src', 'test', 'resources', 'live', 'soniox.json'), 'utf8'));
  const chat = new Conversation({ mine: 'de', theirs: 'es' });
  let now = 0,
    last = null;
  const p = new Soniox({
    live: (x) => chat.live(x, now),
    line: (l) => (last = chat.line(l, now)),
    more: (tr) => last && chat.translated(last.id, (last.tr + tr).trim()),
    nothing: () => chat.nothing(now),
  });
  for (const [at, m] of answers) {
    now = at;
    p.message(m);
    chat.tick(now, 0);
  }
  chat.close(now);
  const got = [];
  let group = null;
  for (const i of chat.items) {
    if (i.group !== group) got.push(i.who + ':');
    group = i.group;
    got[got.length - 1] += ' ' + i.text + (i.reaction ? '*' : '');
    assert.ok(i.tr, 'a translation of: ' + i.text);
  }
  assert.deepEqual(got.map((x) => x.replace(/^unsure/, 'me')), EXPECTED);
});
const EXPECTED = [
  'me: Guten Tag. Ich suche den Bahnhof. Können Sie mir sagen, wie ich dorthin komme?',
  'them: Sí, claro. Siga esta calle hasta el puente y después gire a la izquierda.',
  'me: Wie lange dauert das zu Fuß?',
  'them: Unos 10 minutos, más o menos.',
  'me: Und fährt heute noch ein Zug nach Valencia? Ich habe meinen Koffer schon dabei. Und eigentlich möchte ich noch heute ankommen. Okay.* Danke.',
  'them: El último tren sale a las 9 y media, así que tiene tiempo de sobra.',
];
