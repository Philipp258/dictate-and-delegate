'use strict';
// The translator's window: the choices, then the conversation. window.dd comes from preload.js,
// Bubbles from bubbles.js; everything else is said by main ("translate:update").

const $ = (id) => document.getElementById(id);
let view = null; // The conversation, all of its items.
let at = Date.now();
let info = null;
let languages = [];
let failed = '';

async function call(method, ...args) {
  const r = await dd.invoke('translate', method, ...args);
  if (!r.ok) throw new Error(r.error);
  return r.value;
}

/** A button's action: a failure is shown in the window. */
async function act(fn) {
  failed = '';
  try {
    await fn();
  } catch (e) {
    failed = e.message;
  }
  render();
}

const stream = new Bubbles.Stream($('scroller'), {
  retry: (id) => act(() => call('retryLine', id)),
  onAway: (on) => ($('newest').hidden = !on),
});
$('newest').onclick = () => stream.newest();

// ------------------------------------------------------------------ choosing

const WHERE = [
  ['call', 'A video call', 'Your microphone and the call’s sound. Works best with headphones.'],
  ['room', 'Someone in the room', 'One microphone for both of you.'],
  ['mac', 'Subtitles for this Mac', 'A film, a talk, a meeting: what the Mac plays, in your language.'],
  ['nearby', 'Subtitles for around you', 'What the microphone hears, in your language.'],
];
const ROLES = [
  ['', 'Just translate', ''],
  ['helper', 'Helper', 'Adds a word, a fact or clears up a misunderstanding, only when it helps.'],
  ['teacher', 'Teacher', 'Corrects real mistakes and gives the word someone is missing.'],
];
const SERVICES = {
  soniox: ['Soniox', 'Translates while someone is still speaking, and tells voices apart.'],
  scribe: ['ElevenLabs Scribe', 'Translates each sentence once it is finished. It doesn’t tell voices apart.'],
};
const talks = (w) => w === 'call' || w === 'room';

function choices(id, list, value, pick) {
  $(id).replaceChildren(
    ...list.map(([v, title, sub]) => {
      const b = document.createElement('button');
      b.setAttribute('role', 'radio');
      b.setAttribute('aria-checked', String(v === value));
      b.className = v === value ? 'on' : '';
      if (sub && id === 'where') {
        const t = document.createElement('b'), s = document.createElement('small');
        t.textContent = title;
        s.textContent = sub;
        b.append(t, s);
      } else b.textContent = title;
      b.onclick = () => pick(v);
      return b;
    }),
  );
}

const set = (patch) => act(() => call('change', patch));

function fill(select, value) {
  if (!select.options.length) for (const l of languages) select.add(new Option(`${l.flag} ${l.name}${l.name === l.english ? '' : ' (' + l.english + ')'}`, l.code));
  select.value = value;
}

function renderSetup() {
  const s = info.settings;
  const talk = talks(s.where);
  choices('where', WHERE, s.where, (where) => set({ where }));
  fill($('mine'), s.mine);
  fill($('theirs'), s.theirs);
  $('minelabel').textContent = talk ? 'You speak' : 'Your language';
  $('theirsbox').hidden = $('swap').hidden = !talk;
  $('talkonly').hidden = $('silencebox').hidden = !talk;
  choices('role', ROLES, s.role, (role) => set({ role }));
  $('rolehint').textContent = (ROLES.find((r) => r[0] === s.role) || ROLES[0])[2];
  $('read').checked = s.read;
  $('readhint').textContent = s.where === 'call' ? 'What the other person says, in your language, for you alone. The call doesn’t hear it if you wear headphones.' : 'Each side hears the other in their own language. It stops as soon as someone speaks.';
  choices('silence', [1000, 1500, 2000, 3000].map((ms) => [ms, ms / 1000 + ' s']), s.silenceMs, (silenceMs) => set({ silenceMs }));
  choices('service', info.services.map((x) => [x, SERVICES[x][0]]), info.service, (service) => set({ service }));
  $('servicebox').hidden = !info.services.length;
  $('servicehint').textContent = info.service ? SERVICES[info.service][1] : '';
  $('keep').checked = s.keepSound;

  const { cloud } = info;
  const needs = $('needs');
  needs.hidden = !!info.services.length && !(info.services.length === 1 && info.services[0] === 'scribe');
  needs.replaceChildren();
  const say = (text, ...buttons) => {
    needs.append(text, document.createElement('br'));
    for (const [label, page] of buttons) {
      const b = document.createElement('button');
      b.textContent = label;
      b.onclick = () => act(() => call('settings', page));
      needs.append(b);
    }
  };
  if (!info.services.length && cloud.on) say('You are signed out of the cloud.', ['Sign in', 'access']);
  else if (!info.services.length) say('The translator needs a speech service: your own key, or the cloud with an invite.', ['Add a Soniox key', 'soniox'], [cloud.signedIn ? 'Use the cloud' : 'I have an invite', 'access']);
  else if (!needs.hidden) say('It works with your OpenRouter key: each sentence is translated once it is finished. With a Soniox key, or the cloud with an invite, you also read along while someone is still speaking.', ['Add a Soniox key', 'soniox'], [cloud.signedIn ? 'Use the cloud' : 'I have an invite', 'access']);
  $('start').disabled = !info.service || (talk && !s.theirs);
  $('account').textContent = cloud.on && cloud.credits && typeof cloud.credits.left === 'number' ? `Cloud: ${Math.floor(cloud.credits.left).toLocaleString()} credits left` : cloud.on ? 'Through the cloud' : info.service ? 'With your own key' : '';
  const why = failed || info.problem;
  $('problem').hidden = !why;
  $('problem').textContent = why;
}

$('mine').onchange = () => set({ mine: $('mine').value });
$('theirs').onchange = () => set({ theirs: $('theirs').value });
$('swap').onclick = () => set({ mine: info.settings.theirs, theirs: info.settings.mine });
$('read').onchange = () => set({ read: $('read').checked });
$('keep').onchange = () => set({ keepSound: $('keep').checked });
$('start').onclick = () => {
  $('start').disabled = true;
  act(() => call('start'));
};

// ------------------------------------------------------------------ the conversation

const duration = (ms) => {
  const s = Math.floor(ms / 1000), h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60);
  return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(s % 60).padStart(2, '0');
};
const name = (code) => (languages.find((l) => l.code === code) || { english: code }).english;

function notice(text, label, fn) {
  const d = document.createElement('div');
  d.className = 'error';
  d.setAttribute('role', 'alert');
  const s = document.createElement('span');
  s.textContent = text;
  d.append(s);
  if (label) {
    const b = document.createElement('button');
    b.textContent = label;
    b.onclick = fn;
    d.append(b);
  }
  return d;
}

const STATES = { starting: 'Starting…', connecting: 'Connecting…', listening: 'Listening', sleeping: 'Listening', reconnecting: 'Connection lost, trying again…', refused: 'Stopped', paused: 'Paused', pausing: 'Pausing…', ending: 'Ending…', over: 'Ended' };

function renderLive() {
  const s = view.settings;
  const over = info.ended;
  $('dot').className = 'dot' + (over ? '' : ['listening', 'sleeping'].includes(view.state) ? ' rec' : ' wait');
  $('status').textContent = over ? 'Ended' : view.reading ? 'Reading aloud' : STATES[view.state] || view.state;
  $('pause').textContent = view.running ? 'Pause' : 'Resume';
  $('pause').hidden = $('end').hidden = $('float').hidden = over;
  $('pause').disabled = ['pausing', 'ending', 'starting'].includes(view.state);
  $('end').disabled = view.state === 'ending';
  $('float').textContent = info.floating ? 'Close small window' : 'Small window';
  const talk = s.mode === 'talk';
  $('aloud').hidden = over || !talk;
  $('aloud').textContent = s.read ? '🔊 Aloud: on' : '🔇 Aloud: off';
  $('aloud').setAttribute('aria-pressed', String(!!s.read));
  $('liverole').hidden = over || !talk;
  if (!$('role2').options.length) for (const [v, t] of ROLES) $('role2').add(new Option(v ? t : 'Nothing else', v));
  $('role2').value = s.role;
  const from = { call: 'your microphone and the call', room: 'the microphone', mac: 'what this Mac plays', nearby: 'the microphone' }[s.where];
  $('what').textContent = (talk ? (s.mine === s.theirs ? `${name(s.mine)}, written down` : `${name(s.mine)} and ${name(s.theirs)}`) : `Into ${name(s.mine)}`) + ` · from ${from}` + (view.assisting ? ` · the ${s.role} is thinking` : '');
  const c = info.cloud;
  $('credits').hidden = !c.on || !c.credits;
  if (c.credits) $('credits').textContent = `${Math.floor(c.credits.left).toLocaleString()} credits left`;
  $('credits').className = c.credits && c.credits.low ? 'low' : '';

  const all = [];
  if (view.state === 'refused' && view.error) all.push(notice(view.error.message + (view.unheardMs > 1000 ? ` The last ${Math.round(view.unheardMs / 1000)} s of speech aren’t written down yet: Resume does that. The rest is saved.` : ' What was said is saved.'), 'Resume', () => act(() => call('resume'))));
  if (view.state === 'reconnecting' && view.error) all.push(notice(view.error.message + ' Your words are kept meanwhile and written down once it is back.', 'Try now', () => act(() => call('retryNow'))));
  if (view.state === 'ending' && view.unheardMs > 300) all.push(notice(`${view.error ? view.error.message + ' ' : ''}About ${Math.max(1, Math.round(view.unheardMs / 1000))} s of speech aren’t written down yet; waiting for that.`, 'End without them', () => act(() => call('giveUp'))));
  for (const p of view.problems) all.push(notice(p.text));
  if (failed) all.push(notice(failed));
  const box = $('notices');
  const sig = all.map((n) => n.textContent).join('|');
  if (box.dataset.sig !== sig) {
    box.dataset.sig = sig;
    box.replaceChildren(...all);
  }
  $('after').hidden = !over;
  const unsaved = view.problems.some((p) => p.id === 'save');
  $('kept').textContent = unsaved ? 'Not saved.' : 'Saved in Transcripts.';
  $('saved').textContent = unsaved ? 'Save again' : 'Show it there';
  $('saved').onclick = () => act(() => call(unsaved ? 'saveAgain' : 'showSaved'));
  $('again').disabled = unsaved;
  $('empty').hidden = view.items.length > 0 || !!view.partial;
  $('empty').textContent = over ? 'Nothing was said.' : view.state === 'starting' ? 'macOS may ask to allow the microphone and what the Mac plays.' : 'Listening. Just talk.';
  stream.draw({ items: view.items, partial: view.partial, speaking: view.speaking, openTurn: view.openTurn, mine: s.mine, theirs: s.theirs, mode: s.mode });
  tick();
}

function tick() {
  if (view) $('timer').textContent = duration(view.recordedMs + (view.running ? Date.now() - at : 0));
}
setInterval(tick, 1000);

$('aloud').onclick = () => set({ read: !view.settings.read });
$('role2').onchange = () => set({ role: $('role2').value });
$('float').onclick = () => act(() => call('float', !info.floating));
$('pause').onclick = () => act(() => call(view.running ? 'pause' : 'resume'));
$('end').onclick = () => act(() => call('end'));
$('again').onclick = () => act(() => call('fresh'));

// ------------------------------------------------------------------ what main says

function render() {
  if (!info) return;
  $('setup').hidden = !!view;
  $('live').hidden = !view;
  if (view) renderLive();
  else renderSetup();
}

async function take(m) {
  const { talk, ...rest } = m;
  info = rest;
  if (m.languages) languages = m.languages;
  if (!talk) {
    if (view) stream.clear();
    view = null;
  } else {
    const same = view && view.id === talk.id;
    if (!same && talk.from > 0) return take(await call('state')); // It began without this window.
    if (!same) stream.clear();
    const before = same ? view.items : [];
    if (before.length < talk.from) return take(await call('state'));
    view = { ...talk, items: [...before.slice(0, talk.from), ...talk.items] };
    at = Date.now();
  }
  render();
}

dd.on('translate:update', take);
call('state').then(take);
