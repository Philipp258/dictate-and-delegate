'use strict';
// The live transcript's window: the transcript being recorded (or a past one), Start and Pause,
// the list of past transcripts, Copy and Save. It scrolls along with new words only while you're
// at the bottom; scrolled up to read, it stays put and offers "↓ Latest".

// window.dd comes from preload.js.

const $ = (id) => document.getElementById(id);
const scroller = $('scroller'), turnsEl = $('turns');

/** The recording as the main process last said; which transcript is shown ('' = the one recording). */
let live = { state: 'idle', connection: 'closed', error: '', id: '', startedAt: 0, recordedMs: 0, turns: [], partial: null, meeting: null, feed: { who: '', whyNot: '', sending: false, waiting: '', error: '', everyMs: 0 } };
let liveAt = Date.now();
let viewing = '';
let shown = null; // A past transcript, loaded.
let list = [];
let rendered = { id: null, count: 0, speaker: null, partial: null };
let callError = '';
async function call(method, ...args) {
  const r = await dd.invoke('transcript', method, ...args);
  if (!r.ok) throw new Error(r.error);
  return r.value;
}

/** Runs a button's action; a failure shows in the error line. */
async function act(fn) {
  try {
    callError = '';
    await fn();
  } catch (e) {
    callError = e.message;
  }
  renderHeader();
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
}

function clock(ms) {
  const d = new Date(ms);
  return String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
}

function day(ms) {
  return new Date(ms).toLocaleDateString('en-GB', { weekday: 'short', day: 'numeric', month: 'short' });
}

function duration(ms) {
  const s = Math.floor(ms / 1000);
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = s % 60;
  return (h ? h + ':' + String(m).padStart(2, '0') : String(m)) + ':' + String(sec).padStart(2, '0');
}

function speaker(label) {
  return label ? 'Speaker ' + label : 'Speaker';
}

// ------------------------------------------------------------------ scrolling

/** At the bottom, give or take a line: new words then scroll into view. */
function nearBottom() {
  return scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight < 48;
}

/** Selecting text to copy counts as reading: nothing moves under the mouse. */
function selecting() {
  const s = window.getSelection();
  return !!s && !s.isCollapsed && turnsEl.contains(s.anchorNode);
}

/** Changes the transcript's text; follows it down only if you were at the bottom. */
function changeText(fn) {
  const follow = nearBottom() && !selecting();
  const before = scroller.scrollHeight;
  fn();
  if (follow) scroller.scrollTop = scroller.scrollHeight;
  else if (scroller.scrollHeight > before) $('latest').hidden = false;
}

scroller.addEventListener('scroll', () => {
  if (nearBottom()) $('latest').hidden = true;
});
$('latest').onclick = () => {
  scroller.scrollTo({ top: scroller.scrollHeight, behavior: 'smooth' });
  $('latest').hidden = true;
};

// ------------------------------------------------------------------ the transcript

function whoLine(label, at) {
  const w = el('div', 'who');
  w.append(el('span', '', speaker(label)), el('span', 'at', clock(at)));
  return w;
}

/** Appends turns to the list, a speaker's name before each change of speaker. */
function appendTurns(turns, from) {
  for (let i = from; i < turns.length; i++) {
    const t = turns[i];
    if (t.speaker !== rendered.speaker) turnsEl.append(whoLine(t.speaker, t.at));
    rendered.speaker = t.speaker;
    const div = el('div', 'turn');
    div.append(el('div', 'text', t.text));
    turnsEl.append(div);
  }
  rendered.count = turns.length;
}

function showPartial(p) {
  if (rendered.partial) rendered.partial.remove();
  rendered.partial = null;
  if (!p) return;
  const box = el('div', 'partial');
  if (p.speaker !== rendered.speaker) box.append(whoLine(p.speaker, Date.now()));
  const div = el('div', 'turn');
  div.append(el('div', 'text', p.text));
  box.append(div);
  turnsEl.append(box);
  rendered.partial = box;
}

/** The bubbles of a past conversation, as the translator showed them. */
let talk = null;
function renderConversation(t) {
  if (rendered.id !== t.id) {
    rendered = { id: t.id, count: t.turns.length, speaker: null, partial: null };
    talk = new Bubbles.Stream(scrollerIn(), { still: true });
    talk.draw({ items: t.turns.map((x) => (x.kind ? x : { ...x, kind: 'line' })), partial: null, speaking: false, openTurn: 0, mine: t.mine, theirs: t.theirs, mode: t.mode });
    scroller.scrollTop = 0;
  }
  $('title').textContent = day(t.startedAt) + ', ' + clock(t.startedAt) + ' · ' + duration(t.recordedMs) + (t.sound ? ' · the sound is kept beside it' : '');
  $('empty').hidden = t.turns.length > 0;
  $('empty').textContent = 'Nothing was said.';
}
/** The bubbles live in the transcript's place; the window's own scrolling stays. */
const scrollerIn = () => turnsEl;

function renderTranscript() {
  const t = viewing === '' ? live : shown;
  const id = t ? t.id : '';
  if (t && t.kind === 'conversation') return renderConversation(t);
  if (talk) {
    talk = null;
    rendered.id = null; // Bubbles were here.
  }
  const turns = t ? t.turns : [];
  if (rendered.id !== id || turns.length < rendered.count) {
    // Another transcript: drawn anew, from the top for a past one, at its end for the live one.
    turnsEl.textContent = '';
    rendered = { id, count: 0, speaker: null, partial: null };
    appendTurns(turns, 0);
    if (viewing === '') showPartial(live.partial);
    scroller.scrollTop = viewing === '' ? scroller.scrollHeight : 0;
    $('latest').hidden = true;
  } else if (viewing === '')
    changeText(() => {
      if (rendered.partial) rendered.partial.remove();
      rendered.partial = null;
      appendTurns(turns, rendered.count);
      showPartial(live.partial);
    });
  $('title').textContent = t && t.startedAt ? day(t.startedAt) + ', ' + clock(t.startedAt) + (viewing ? ' · ' + duration(t.recordedMs) + ' recorded' : '') : '';
  const empty = $('empty');
  empty.hidden = turns.length > 0 || (viewing === '' && !!live.partial);
  empty.textContent =
    viewing === '' && live.state === 'recording'
      ? 'Listening… Words appear here as they are spoken.'
      : "Press Start. Your microphone and everything the Mac plays (a meeting in the browser, a video) are written down live, and the speakers told apart. The first time, macOS asks to allow recording what the Mac plays.";
}

// ------------------------------------------------------------------ the header

function renderHeader() {
  const s = live.state, c = live.connection;
  const dot = $('dot');
  dot.className = 'dot' + (s === 'recording' ? (c === 'open' ? ' rec' : ' wait') : '');
  $('status').textContent =
    s === 'recording' ? (c === 'open' ? 'Recording' : c === 'retrying' ? 'Reconnecting…' : 'Connecting…') : s === 'paused' ? 'Paused' : 'Not recording';
  const recording = s === 'recording';
  $('start').hidden = recording;
  $('start').textContent = s === 'paused' ? '● Resume' : '● Start';
  $('pause').hidden = !recording;
  $('new').hidden = s !== 'paused';
  const id = viewing || live.id;
  for (const b of ['copy', 'save']) $(b).disabled = !id;
  $('delete').hidden = !viewing;
  const t = current();
  const error = callError || (viewing === '' && live.error) || (t && t.feed && t.feed.error);
  $('error').hidden = !error;
  $('error').textContent = error;
  tick();
}

function tick() {
  const ms = live.recordedMs + (live.state === 'recording' ? Date.now() - liveAt : 0);
  $('timer').textContent = live.id ? duration(ms) : '';
}
setInterval(tick, 1000);

// ------------------------------------------------------------------ the list

async function loadList() {
  list = await call('list');
  renderList();
}

function renderList() {
  const box = $('list');
  box.textContent = '';
  const q = $('search').value.trim().toLowerCase();
  const items = list.filter((x) => !q || (x.preview + ' ' + day(x.startedAt)).toLowerCase().includes(q));
  if (!items.length) box.append(el('div', 'none', q ? 'No transcript has these words.' : 'Your transcripts appear here.'));
  for (const x of items) {
    const now = x.id === live.id;
    const item = el('div', 'item' + ((viewing === '' ? now : viewing === x.id) ? ' on' : ''));
    item.setAttribute('role', 'listitem');
    const when = el('div', 'when');
    when.append(el('span', '', day(x.startedAt) + ', ' + clock(x.startedAt)));
    if (now && live.state === 'recording') when.append(el('span', 'live', '● now'));
    if (x.kind === 'conversation') item.append(el('div', 'langs', x.theirs ? `Conversation ${x.mine.toUpperCase()} ⇄ ${x.theirs.toUpperCase()}` : `Subtitles in ${x.mine.toUpperCase()}`));
    item.append(when, el('div', 'meta', duration(x.recordedMs) + ' · ' + x.words + ' words'), el('div', 'preview', x.preview || '(no words yet)'));
    item.onclick = () => view(now ? '' : x.id);
    box.append(item);
  }
}

$('search').addEventListener('input', renderList);

async function view(id) {
  await act(async () => {
    shown = id ? await call('load', id) : null;
    viewing = id;
    renderTranscript();
    renderList();
    renderMeeting();
    showPage(await call('pageOf', id));
  });
}

// ------------------------------------------------------------------ actions

$('start').onclick = () =>
  act(async () => {
    viewing = '';
    live = await call('start');
    liveAt = Date.now();
    renderTranscript();
    await loadList();
    showPage(await call('pageOf', ''));
  });
$('pause').onclick = () => act(async () => {
  live = await call('pause');
  liveAt = Date.now();
  await loadList();
});
$('new').onclick = () =>
  act(async () => {
    viewing = '';
    live = await call('newTranscript');
    renderTranscript();
    await loadList();
    showPage(await call('pageOf', ''));
  });
$('copy').onclick = () => act(async () => {
  await call('copy', viewing || live.id);
  flash($('copy'), 'Copied');
});
$('save').onclick = () => act(async () => {
  const where = await call('save', viewing || live.id);
  if (where) flash($('save'), 'Saved');
});
$('delete').onclick = () =>
  act(async () => {
    if (!(await call('remove', viewing))) return;
    viewing = '';
    shown = null;
    renderTranscript();
    await loadList();
  });

function flash(button, text) {
  const was = button.textContent;
  button.textContent = text;
  setTimeout(() => (button.textContent = was), 1200);
}

// ------------------------------------------------------------------ meeting mode

/** The transcript shown: the one recording, or a past one. */
function current() {
  return viewing === '' ? live : shown;
}

function renderMeeting() {
  const t = current();
  const m = t ? t.meeting : null;
  const { feed } = live;
  const followed = !!(m && m.id && !m.endedAt);
  // A past transcript shows the bar only if somebody followed it.
  $('meetingbar').hidden = !t || !t.id || (viewing !== '' && !m);
  $('followrow').hidden = viewing !== '' || followed;
  $('followwhat').textContent =
    feed.whyNot ||
    (m && m.endedAt ? feed.who + ' followed until ' + clock(m.endedAt) + '.' : 'Nobody follows this yet.') +
      ' Let ' + feed.who + ' follow: what is said from then on goes there every 3 minutes, or at once with Send now, and a page of the meeting comes back.';
  $('follow').hidden = !!feed.whyNot;
  $('follow').textContent = 'Let ' + feed.who + ' follow';
  $('followed').hidden = !m || (viewing === '' && !followed && !m.again);
  $('pane').hidden = !m && !$('page').getAttribute('src');
  $('openpage').hidden = !(m && (m.open || m.artifact));
  if (!m) return;
  $('agent').textContent = followed ? feed.who + ' is following' : 'Meeting';
  const f = t.feed || {};
  const unsent = m.id ? t.turns.length - m.sent : 0;
  let sent = m.again && !followed ? 'Not finished' : f.waiting ? 'Not there yet (' + f.waiting + '); it goes by itself' : f.sending ? 'Sending…' : m.part || m.threadId ? 'Sent up to ' + clock(m.sentAt) : 'Nothing sent yet';
  if (followed && viewing === '' && live.state === 'recording') sent += ' · next around ' + clock(m.sentAt + feed.everyMs) + (unsent ? '' : ' if anything is said');
  else if (m.endedAt) sent += ' · ended ' + clock(m.endedAt);
  $('sent').textContent = sent;
  $('sendnow').hidden = !followed || viewing !== '';
  $('unfollow').hidden = !followed;
  $('sendagain').hidden = !m.again || followed;
}

/** Shows the meeting page; '' while there is none. */
function showPage(url) {
  if (url && $('page').src !== url) $('page').src = url;
  if (!url) $('page').removeAttribute('src');
  $('page').hidden = !url;
  $('nopage').hidden = !!url;
  renderMeeting();
}

/** The meeting bar's buttons; each gives back the transcript as it is now. */
for (const [id, method] of [['follow', 'follow'], ['unfollow', 'unfollow'], ['sendagain', 'sendAgain'], ['sendnow', 'sendNow']])
  $(id).onclick = () =>
    act(async () => {
      const t = await call(method, current().id);
      if (viewing === '') Object.assign(live, { meeting: t.meeting, feed: t.feed });
      else shown = t;
      renderMeeting();
    });

/** The meeting page fills the window, without the transcript beside it. */
function fillWindow(on) {
  document.body.classList.toggle('full', on);
  $('exitfull').hidden = !on;
}
$('full').onclick = () => fillWindow(true);
$('openpage').onclick = (e) => {
  e.preventDefault();
  act(() => call('openPage', current().id));
};
$('exitfull').onclick = () => fillWindow(false);
document.addEventListener('keydown', (e) => e.key === 'Escape' && document.body.classList.contains('full') && fillWindow(false));

dd.on('transcript:page', ({ id, url, meeting }) => {
  if (id !== (viewing || live.id)) return;
  current().meeting = meeting;
  showPage(url);
});

// ------------------------------------------------------------------ updates

/** A past meeting changes while its end is on its way. */
function refreshShown() {
  const id = viewing;
  if (!shown || !shown.meeting) return;
  call('load', id).then((t) => {
    if (viewing !== id) return;
    shown = t;
    renderHeader();
    renderMeeting();
  }, () => {}); // Deleted meanwhile.
}

let lastState = '';
dd.on('transcript:update', (snap) => {
  live = snap;
  liveAt = Date.now();
  if (viewing === '') renderTranscript();
  else refreshShown();
  renderHeader();
  renderMeeting();
  // The list follows the recording's start, pause and end, and refreshes while words come in (every 15 s).
  const state = snap.state + ':' + snap.id;
  if (state !== lastState) {
    lastState = state;
    loadList().catch(() => {});
  }
});
setInterval(() => live.state === 'recording' && loadList().catch(() => {}), 15000);

(async () => {
  await act(async () => {
    const s = await call('state');
    live = s;
    liveAt = Date.now();
    lastState = s.state + ':' + s.id;
    const by = { cloud: 'Soniox through the cloud, counted in credits', soniox: 'Soniox with your key', assemblyai: 'AssemblyAI STT-3.7 Realtime · about $' + s.perHour.toFixed(2) + ' an hour while recording' }[s.how];
    $('footer').textContent = by + ' · speakers told apart by voice · kept on this Mac';
    renderTranscript();
    await loadList();
    showPage(await call('pageOf', ''));
  });
  const which = new URLSearchParams(location.search).get('show');
  if (which) await view(which);
})();
dd.on('transcript:show', async (id) => {
  await loadList();
  await view(id);
});
