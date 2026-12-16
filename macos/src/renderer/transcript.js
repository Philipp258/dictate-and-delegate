'use strict';
// The live transcript's window: the transcript being recorded (or a past one), Start and Pause,
// the list of past transcripts, Copy and Save. It scrolls along with new words only while you're
// at the bottom; scrolled up to read, it stays put and offers "↓ Latest".

// window.dd comes from preload.js.

const $ = (id) => document.getElementById(id);
const scroller = $('scroller'), turnsEl = $('turns');

/** The recording as the main process last said; which transcript is shown ('' = the one recording). */
let live = { state: 'idle', connection: 'closed', error: '', id: '', startedAt: 0, recordedMs: 0, turns: [], partial: null, meeting: null, feed: { sending: false, error: '', everyMs: 0 } };
let liveAt = Date.now();
let viewing = '';
let shown = null; // A past transcript, loaded.
let list = [];
let rendered = { id: null, count: 0, speaker: null, partial: null };
let callError = '';
/** What the meeting bar is waiting for (bb checking or making a thread), '' when nothing. */
let meetingBusy = '';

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

function renderTranscript() {
  const t = viewing === '' ? live : shown;
  const id = t ? t.id : '';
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
  const error = callError || live.error || live.feed.error;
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
    showPage(await call('view', id));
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
    showPage(await call('view', ''));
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
    showPage(await call('view', ''));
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
  $('meetingbar').hidden = !t || !t.id;
  $('linkrow').hidden = !!m;
  const liveOne = viewing === '';
  $('linkwhat').hidden = !liveOne;
  $('newthread').hidden = !liveOne;
  $('linkor').hidden = !liveOne;
  for (const b of ['newthread', 'link', 'thread']) $(b).disabled = !!meetingBusy;
  $('new').disabled = !!meetingBusy; // Ending now would leave the new thread without "[meeting ended]".
  $('meetingbusy').hidden = !meetingBusy;
  $('meetingbusy').textContent = meetingBusy;
  $('linked').hidden = !m;
  $('pane').hidden = !m && !$('page').src;
  $('artifact').hidden = !(m && m.artifact);
  if (m && m.artifact) $('artifact').href = m.artifact;
  if (!m) return;
  $('agent').textContent = 'Meeting agent: ' + (m.title || m.threadId);
  const recording = viewing === '' && live.state === 'recording';
  const unsent = t.turns.length - m.sent;
  let sent = live.feed.sending && viewing === '' ? 'Sending…' : m.sent ? 'Sent up to ' + clock(m.sentAt) : 'Nothing sent yet';
  if (recording) sent += ' · next around ' + clock(m.sentAt + live.feed.everyMs) + (unsent ? '' : ' if anything is said');
  $('sent').textContent = sent;
  $('sendnow').hidden = viewing !== '';
  $('sendnow').disabled = live.feed.sending;
}

/** Shows the agent's page; '' while there is none. */
function showPage(url) {
  if (url && $('page').src !== url) $('page').src = url;
  if (!url) $('page').removeAttribute('src');
  $('page').hidden = !url;
  $('nopage').hidden = !!url;
  renderMeeting();
}

/** Runs a meeting bar action, saying what it waits for; one at a time. */
async function meetingAct(waiting, fn) {
  if (meetingBusy) return;
  meetingBusy = waiting;
  renderMeeting();
  try {
    await act(fn);
  } finally {
    meetingBusy = '';
    renderMeeting();
  }
}

function linked(t) {
  if (viewing === '') live.meeting = t.meeting;
  else shown = t;
}

$('link').onclick = () =>
  meetingAct('Checking the thread in bb…', async () => {
    linked(await call('link', current().id, $('thread').value.trim()));
    $('thread').value = '';
  });
$('thread').addEventListener('keydown', (e) => e.key === 'Enter' && $('link').click());
$('newthread').onclick = () =>
  meetingAct("Creating the meeting's thread in bb…", async () => {
    linked(await call('startNew', current().id));
  });
$('unlink').onclick = () =>
  act(async () => {
    const t = await call('unlink', current().id);
    if (viewing === '') live.meeting = null;
    else shown = t;
    renderMeeting();
  });
$('sendnow').onclick = () =>
  act(async () => {
    live = await call('sendNow');
    renderMeeting();
  });

/** The meeting page fills the window, without the transcript beside it. */
function fillWindow(on) {
  document.body.classList.toggle('full', on);
  $('exitfull').hidden = !on;
}
$('full').onclick = () => fillWindow(true);
$('artifact').onclick = (e) => {
  e.preventDefault();
  act(() => call('openArtifact', current().id));
};
$('exitfull').onclick = () => fillWindow(false);
document.addEventListener('keydown', (e) => e.key === 'Escape' && document.body.classList.contains('full') && fillWindow(false));

dd.on('transcript:page', ({ id, url, artifact }) => {
  if (id !== (viewing || live.id)) return;
  current().meeting.artifact = artifact;
  showPage(url);
});

// ------------------------------------------------------------------ updates

let lastState = '';
dd.on('transcript:update', (snap) => {
  live = snap;
  liveAt = Date.now();
  if (viewing === '') renderTranscript();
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
    $('footer').textContent = 'AssemblyAI STT-3.7 Realtime with speaker labels · about $' + s.perHour.toFixed(2) + ' an hour while recording · kept on this Mac';
    renderTranscript();
    await loadList();
    showPage(await call('view', ''));
  });
})();
