'use strict';
// Assistants, services and keys, costs, what the app wrote down about itself, and Settings: Android's
// order and words (MainActivity, HomePages, CloudPages), on the right side of the window.

// ------------------------------------------------------------------ with nothing chosen

/** What stands in the way, the update, the month, how to start. */
async function pageHome(root) {
  add(root, [updateBanner(), blockedCard(), needsLinkCards()]);
  const k = S.shortcuts.dictate;
  const { month } = list.last || await api('history', '', 1);
  const start = [
    h('h1', { class: 'title big' }, 'Talk. It’s written down.'),
    p('Start in any app' + (k.accel && !k.problem ? '' : ' with a click on Start') + ', talk, stop, and put the text where you type. Or give it to an assistant: while you talk, or afterwards.', 'muted gap-8'),
    k.accel && !k.problem ? h('div', { class: 'keys-line gap-16' }, h('kbd', { class: 'big' }, k.label), h('span', { class: 'muted' }, 'starts and stops')) : null,
    S.shortcuts.call.accel && !S.shortcuts.call.problem && S.assistants.some((a) => a.ready && a.a >= 0) ? h('div', { class: 'keys-line gap-8' }, h('kbd', { class: 'big' }, S.shortcuts.call.label), h('span', { class: 'muted' }, fmt('talks with %1$s, answers read aloud', S.first))) : null,
  ];
  add(root, h('div', { class: 'home-start' }, start));
  if (month) add(root, monthCard(month));
}

function monthCard(m) {
  return h('button', { type: 'button', class: 'card clickable month-card gap-24', onclick: () => go(S.cloud && S.cloud.on ? 'cloud' : 'usage') },
    h('div', { class: 'head-row' }, h('span', { class: 'muted small' }, monthName(0)), h('span', { class: 'muted small' }, 'the last 14 days')),
    h('div', { class: 'head-row' }, h('div', { class: 'amount' }, m.paid || '–'), bars(m)),
    m.wrong ? p(m.wrong, 'warn small gap-8') : p(m.recorded, 'muted small gap-8'),
    (m.lines || []).map((l) => p(l, 'muted small gap-4')));
}

function blockedCard() {
  const b = S.blocked;
  if (!b) return null;
  return h('button', { type: 'button', class: 'card warncard clickable gap-12', onclick: () => open(b.page) }, strong(b.text), h('span', { class: 'small' }, 'Open it ›'));
}

function needsLinkCards() {
  return S.assistants.filter((a) => a.needsLink).map((a) => h('button', { type: 'button', class: 'card warncard clickable gap-12', onclick: () => open('connect', { a: a.a }) }, strong(fmt('%1$s needs a new link', a.name)), h('span', { class: 'small' }, 'Paste it, or go on without it ›')));
}

// ------------------------------------------------------------------ assistants

const bigFace = (r, size = 44) => h('span', { class: 'big-face', style: `--c:${r.color};width:${size}px;height:${size}px;border-radius:${Math.round(size / 3.4)}px`, svg: robot(r.image, Math.round(size * 0.62)) });

function pageAssistants(root) {
  heading(root, 'Assistants', 'While you record, click an assistant: it gets what you say when you click Send or Stop. Without one, it’s only written down.');
  for (const a of S.assistants) {
    if (!a.there) continue;
    add(root, h('button', { type: 'button', class: 'card clickable assistant gap-12', onclick: () => (a.a < 0 ? open('builtin') : open('connect', { a: a.a })) },
      bigFace(a.robot), h('span', { class: 'row-text' }, strong(a.name), h('span', { class: 'row-sub' + (a.bad ? ' warn' : '') }, a.line)), h('span', { class: 'chev' }, '›')));
  }
  const free = S.assistants.find((a) => a.a >= 0 && !a.there);
  if (free) add(root, h('div', { class: 'gap-16' }, btn('+  Connect an assistant', 'outline', () => open('connect', { a: free.a }))));
}

/** How it looks: an image and a colour. */
function robotPicker(a) {
  const r = a.robot;
  const set = (image, color) => act(() => api('setRobot', a.a, image, color));
  return [
    strong('How it looks', 'gap-24'),
    h('div', { class: 'chips gap-8' }, S.robotImages.map((_, i) => h('button', { type: 'button', class: 'pick-face' + (i === r.image ? ' on' : ''), 'aria-label': fmt('Robot %1$d', i + 1), onclick: () => set(i, r.number) }, bigFace({ image: i, color: r.color })))),
    h('div', { class: 'chips gap-12' }, S.robotColors.map((c, i) => h('button', { type: 'button', class: 'pick-color' + (i === r.number ? ' on' : ''), style: 'background:' + c, 'aria-label': fmt('Colour %1$d', i + 1), onclick: () => set(r.image, i) }))),
  ];
}

function pageBuiltIn(root) {
  const a = S.assistants.find((x) => x.a === -1), L = S.labels;
  heading(root, 'Built-in assistant', 'Works out what your text is for and improves it towards that: a message, an email, a list. Or say what you want, while you talk or afterwards: a reply, a summary, an answer.');
  if (!a.ready) add(root, card('warncard gap-12', p(a.line, 'warn')));
  add(root, [robotPicker(a), card('list gap-24',
    row({ title: 'Model', sub: L.refineModel, onclick: () => open('refineModel') }),
    row({ title: 'Instructions', sub: L.refinePrompt, onclick: () => open('refine') }),
    row({ title: 'Templates', sub: L.templates, onclick: () => open('templates') }),
    row({ title: 'About you', sub: L.about, onclick: () => open('about') }))]);
}

function pageConnect(root) {
  const setup = ui.page === 'connect1', n = setup ? 0 : ui.params.a || 0, a = S.assistants.find((x) => x.a === n);
  if (setup) steps(root, false);
  heading(root, a.ready ? a.name : 'Connect your assistant', a.ready ? '' : (setup ? 'Optional: an assistant of your own, on your computer or a server. ' : '') + 'Paste the link you were given for this device. What you give it, with files, its answers, and failure reports then go over one connection to that address.');
  if (a.needsLink) add(root, p(fmt('%1$s needs a new link.', a.name), 'warn gap-12'));
  const result = resultLine('link');
  if (a.ready) {
    const test = btn('Test connection', 'quiet', () => linkAction(test, result, 'Trying…', () => api('testLink', n)));
    add(root, [
      card('tint gap-16', strong(fmt('Connected through %1$s', a.host)), p(a.line, (a.bad ? 'warn' : 'muted') + ' small gap-4'), a.files ? null : p('Files aren’t taken there: messages go without them.', 'muted small gap-4'), result,
        h('div', { class: 'btns gap-8' }, a.open ? btn('Open its page', 'quiet', () => openUrl(a.open)) : null, test,
          btn('Forget this link', 'quiet', async () => {
            if (await confirmDialog({ title: fmt('Forget the link to %1$s?', a.name), message: 'What you say goes there no more. Your history stays.' + (a.unsent ? '\n\nSomething for it is still on its way: it won’t be sent.' : ''), ok: 'Forget', cancel: 'Keep', danger: true })) act(() => api('forgetLink', n), (r) => { toast(r); render(true); });
          }, { danger: true }))),
      strong('What you call it', 'gap-24'),
      h('div', { class: 'gap-8' }, autosave(input({ value: a.ownName, placeholder: a.givenName || a.name, maxlength: 40 }), (v) => api('setAssistantName', n, v))),
      robotPicker(a),
      strong('Use another link', 'gap-24'),
    ]);
  }
  const link = input({ placeholder: 'https://…/#…', id: 'link-input', value: ui.params.link || '' });
  const connect = btn('Connect', a.ready ? 'outline' : 'primary', () => linkAction(connect, result, 'Connecting…', () => api('connectLink', n, link.value)));
  link.addEventListener('keydown', (e) => e.key === 'Enter' && connect.click());
  add(root, [h('div', { class: 'field-row gap-12' }, link, connect), a.ready ? null : result]);
  if (a.needsLink) add(root, h('div', { class: 'gap-12' }, btn('Go on without an assistant', 'quiet', () => act(() => api('withoutAssistant', n), () => go('home')))));
  if (setup) (a.ready ? continueButton(root, 'Done') : laterButton(root));
}

// ------------------------------------------------------------------ settings

const language = () => S.languages.find((l) => l.code === S.settings.mine) || { name: S.settings.mine };

function pageSettings(root) {
  heading(root, 'Settings');
  const L = S.labels, sys = S.computer;
  add(root, [
    label('When you talk'),
    card('list',
      row({ title: 'Your language', sub: fmt('%1$s · others are recognized by themselves', language().name), onclick: () => open('language') }),
      row({ title: 'Speech models', sub: L.live, onclick: () => open('service') }),
      row({ title: 'Names and special words', sub: L.words, onclick: () => open('words') }),
      row({ title: 'Microphone', sub: S.settings.micLabel || 'The one the system uses', onclick: () => open('mic') }),
      row({ title: 'Send by voice', sub: fmt('Say “%1$s” and your assistant gets what you said', S.sendWord), onclick: () => open('send') })),
    label('In other apps'),
    card('list',
      row({ title: 'How you start', sub: startLabel(), onclick: () => open('start') }),
      row({ title: 'Insert', sub: insertLabel(), onclick: () => open('insert'), warn: false }),
      row({ title: 'What works here', sub: capsLabel(), onclick: () => open('allowed') })),
    label('Services and costs'),
    card('list',
      row({ title: 'Services and keys', sub: L.services, onclick: () => open('access') }),
      row({ title: 'Costs', sub: S.cloud.on ? 'Your credits, and what used them' : 'What each month cost', onclick: () => open(S.cloud.on ? 'cloud' : 'usage') })),
    label('If something doesn’t work'),
    problemsCard(),
    label('Your history and data'),
    card('list',
      prefRow('Keep the sound for 7 days', 'To write something down again, save it as a file, or give it to an assistant', 'retainAudio', S.settings.retainAudio),
      row({ title: 'Delete the kept sound', sub: 'The texts stay', onclick: deleteAudio }),
      row({ title: 'Save settings to a file', sub: 'For another computer or your phone. Without keys, assistants and history.', onclick: exportSettings }),
      row({ title: 'Load settings from a file', sub: 'One saved on another computer or your phone', onclick: importSettings }),
      row({ title: fmt('What leaves %1$s', sys), sub: 'Who gets your voice and your texts', onclick: () => open('data') }),
      row({ title: fmt('Delete everything on %1$s', sys), sub: 'History, templates, keys, your assistants’ links and settings', onclick: deleteLocalData, warn: true })),
    label('About'),
    updateBanner(),
    card(S.update && S.update.available ? 'list gap-12' : 'list',
      S.caps.autostart.ok ? row({ title: 'Start with the computer', sub: 'Without a window, so the shortcut is there', control: switchEl(S.settings.autostart, (on, el) => act(() => api('setAutostart', on), (r) => { if (r === undefined) el.checked = !on; }), 'Start with the computer') }) : null,
      row({ title: 'Check for updates', sub: updateLine(), id: 'check-updates', onclick: () => act(() => api('checkUpdates')) }),
      S.previous ? row({ title: fmt('Back to version %1$s', S.previous), sub: 'The version before this one is still here', onclick: goBackTo }) : null,
      row({ title: 'Source code', sub: 'Open source, MIT License · github.com/Philipp258/dictate-and-delegate', onclick: () => openUrl(S.sourceUrl) })),
    p(`${S.appName} ${S.version} · ${S.system}`, 'muted small center gap-16'),
  ]);
}

const startLabel = () => {
  const k = S.shortcuts.dictate;
  return k.problem ? k.problem : k.accel ? fmt('%1$s in any app', k.label) : 'With a click on Start';
};
const insertLabel = () => (S.caps.insert.ok ? (S.settings.autoInsert ? 'By itself when you stop' : 'With a click on Insert') : S.caps.insert.why);
function capsLabel() {
  const not = Object.values(S.caps).filter((c) => !c.ok).length;
  return S.permissions.microphone === 'denied' ? 'The microphone isn’t allowed' : not ? fmt(not === 1 ? '%1$d thing works differently on this system' : '%1$d things work differently on this system', not) : 'Everything';
}

async function goBackTo() {
  if (!(await confirmDialog({ title: fmt('Go back to version %1$s?', S.previous), message: 'The app closes and the version before this one starts. It has your history as it was at the update, and what you recorded since stays saved for when you update again.', ok: 'Go back', cancel: 'Stay' }))) return;
  act(() => api('goBack'), (r) => r && toast(r));
}

function pageLanguage(root) {
  heading(root, 'Your language', 'What others say in another language is translated into this one, and what you say into theirs.');
  add(root, card('list gap-16', S.languages.map((l) => row({ title: (l.code === S.settings.mine ? '✓  ' : '') + l.name, sub: l.english === l.name ? '' : l.english, onclick: () => act(() => api('setPref', 'talkMine', l.code), goBack) }))));
}

async function pageMic(root) {
  heading(root, 'Microphone');
  const devices = await api('micDevices').catch(() => []);
  const pickMic = (d) => act(() => api('setMic', d ? d.id : '', d ? d.label : ''));
  const now = S.settings.micDevice;
  add(root, [
    microphoneCard(),
    card('list gap-12',
      row({ title: (now ? '' : '✓  ') + 'The one the system uses', sub: 'Changes with what you plug in', onclick: () => pickMic(null) }),
      devices.filter((d) => d.id && d.id !== 'default').map((d) => row({ title: (d.id === now ? '✓  ' : '') + (d.label || 'Microphone'), onclick: () => pickMic(d) }))),
    now && !devices.some((d) => d.id === now) ? p(fmt('“%1$s” isn’t there now: the one the system uses is taken instead.', S.settings.micLabel), 'warn small gap-8') : null,
    label('What the computer plays'),
    card('', strong(S.caps.systemSound.ok ? 'It can be written down too' : 'It can’t be heard on this system'), p(S.caps.systemSound.ok ? 'A video, a call: click the speaker beside the microphone while you record.' + (S.caps.systemSound.why ? ' ' + S.caps.systemSound.why : '') : S.caps.systemSound.why, 'muted gap-4'), fixButton('systemSound')),
  ]);
}

function pageSend(root) {
  heading(root, 'Send by voice', 'With an assistant chosen, say this word at the end of what you want to send. A small model checks that you meant it. It only sends: the recording goes on. Separate several with commas.');
  add(root, [strong('Send word', 'gap-16'), h('div', { class: 'gap-8' }, autosave(input({ value: S.settings.sendWords, placeholder: S.settings.defaultSend }), (v) => api('setPref', 'hfSendWords', v)))]);
}

function pageStart(root) {
  heading(root, 'How you start', 'From any app, with a shortcut. Or with Start in this window.');
  const why = S.caps.shortcut;
  if (!why.ok || why.why) add(root, card((why.ok ? 'panel' : 'warncard') + ' gap-12', p(why.why, why.ok ? 'muted' : 'warn'), fixButton('shortcut'), commandLines()));
  add(root, [
    card('gap-12', strong('Start and stop'), p('Press it in any app to start, press it again to stop. Nothing stops on silence.', 'muted small gap-4'), h('div', { class: 'gap-12' }, recorder('dictate'))),
    card('gap-12', strong('Talk with your assistant'), p(fmt('Starts a recording for %1$s with answers read aloud. While that goes on, the first shortcut sends what you said, and this one ends it.', S.first || 'your assistant'), 'muted small gap-4'), h('div', { class: 'gap-12' }, recorder('call'))),
    card('gap-12', strong('Insert'), p('The same as a click on Insert in the small window. Off unless you set one.', 'muted small gap-4'), h('div', { class: 'gap-12' }, recorder('insert'))),
    S.tray ? null : p('There is no icon beside the clock on this desktop: the shortcut and this window are the ways in.', 'muted small gap-12'),
  ]);
}

/** For desktops where an app can't have a shortcut of its own: what to put into the desktop's settings. */
function commandLines() {
  return ['dictate', 'call'].map((k) => S.shortcuts[k].command).filter(Boolean).map((c) => h('div', { class: 'field-row gap-8' }, h('code', { class: 'cmd' }, c), btn('Copy', 'quiet', () => act(() => api('copy', c), toast))));
}

/** Opens the system's setting, or does it, where the app can. */
function fixButton(what) {
  const c = S.caps[what];
  return c && c.fix ? h('div', { class: 'btns gap-12' }, btn(c.fix, 'primary', () => act(() => api('fix', what))), btn('Check again', 'quiet', () => render())) : null;
}

function pageInsert(root) {
  heading(root, 'Insert', 'Puts the text where the cursor is, in the app you’re in. The small window never takes the cursor away.');
  const c = S.caps.insert, { insertMethod } = S.settings;
  add(root, insertCard());
  if (S.mac) {
    const pick = (v) => () => act(() => api('setPref', 'insertMethod', v));
    add(root, [label('How'), card('list',
      row({ title: (insertMethod === 'paste' ? '✓  ' : '') + 'Paste', sub: 'Puts the text on the clipboard, presses ⌘V, then puts back what you had copied. Works in every app that takes ⌘V.', onclick: pick('paste') }),
      row({ title: (insertMethod === 'direct' ? '✓  ' : '') + 'Type directly', sub: 'Sets the text in the field without the clipboard. Works in the Mac’s own text fields; where it doesn’t land, it pastes instead.', onclick: pick('direct') }))]);
  }
  add(root, [
    label('When you stop'),
    card('list', prefRow('Insert by itself', 'What you only dictated goes to the cursor as soon as it’s written down. What an assistant writes waits for your click.', 'autoInsert', S.settings.autoInsert)),
    c.ok ? h('div', { class: 'btns gap-12' }, btn('Try it in the app behind', 'quiet', async () => {
      const r = await attempt(null, () => api('testInsert', S.appName + ' inserted this.'));
      if (r) toast(r.how === 'copied' ? r.say || 'Copied instead' : '✓ Inserted');
    })) : null,
  ]);
}

function insertCard() {
  const c = S.caps.insert;
  return card((c.ok ? 'tint' : 'warncard') + ' gap-12', strong(c.ok ? '✓  It works' : 'Insert only copies'), p(sentences(c.how, c.why), 'body gap-4'), S.mac && !c.ok ? p(S.appName + ' uses macOS’s Accessibility permission for one thing only: to press ⌘V for you when you click Insert. It reads nothing on your screen. If it’s listed there but Insert still copies, remove it with − and add it again.', 'body gap-8') : null, fixButton('insert'));
}

function microphoneCard() {
  const mic = S.permissions.microphone, c = card('gap-12', strong('Microphone'), p('Only while you record.', 'muted small gap-4'));
  if (mic === 'granted') c.append(p('✓  Allowed', 'ok gap-8'));
  else if (mic === 'denied' || mic === 'restricted') add(c, [p('The system has it turned off for ' + S.appName + '.', 'warn gap-8'), h('div', { class: 'btns gap-8' }, btn('Open the system’s settings', 'primary', () => act(() => api('openPrivacySettings', 'microphone'), null)), btn('Check again', 'quiet', () => render()))]);
  else if (mic === 'not-determined') c.append(h('div', { class: 'btns gap-12' }, btn('Allow the microphone', 'primary', async (e) => {
    await attempt(e.currentTarget, () => api('requestMicrophone'));
    render();
  })));
  else c.append(p('The system doesn’t say whether it’s allowed: you see it with the first recording.', 'muted gap-8'));
  return c;
}

/** Every difference between the systems, in plain words. */
function pageAllowed(root) {
  heading(root, 'What works here', S.system);
  const names = { shortcut: 'Shortcuts in any app', insert: 'Insert where you type', replace: 'Insert again replaces the text', systemSound: 'Hearing what the computer plays', floatingWindow: 'The small window over other apps', tray: 'The icon beside the clock', keys: 'How your keys are kept', autostart: 'Starting with the computer', update: 'Updating from within the app' };
  add(root, microphoneCard());
  for (const [k, name] of Object.entries(names)) {
    const c = S.caps[k];
    if (c) add(root, card('gap-8', h('div', { class: 'head-row' }, strong(name), h('span', { class: c.ok ? 'ok small' : 'warn small' }, c.ok ? 'works' : 'not here')), c.how || c.why ? p(sentences(c.how, c.why), 'muted small gap-4') : null, fixButton(k)));
  }
}

// ------------------------------------------------------------------ if something doesn't work

function problemsCard() {
  const a = S.assistants.find((x) => x.a === 0), who = a.name, waits = S.everything && S.everything.waiting;
  return card('list',
    row({ title: 'What the app did', sub: 'Each recording, step by step: how long it took, what failed', onclick: () => open('activity') }),
    row({ title: 'Connections', sub: 'Each one over the internet: when, to whom, how long, what failed', onclick: () => open('netlog') }),
    row({ title: 'Copy the app’s log', sub: 'What it noted about itself, for a report', onclick: () => act(() => api('copyAppLog'), toast) }),
    prefRow('Note what opens windows', 'And what takes the cursor away, for a report', 'windowLog', S.settings.windowLog),
    S.settings.windowLog ? row({ title: 'Copy that log', onclick: () => act(() => api('copyWindowLog'), toast) }) : null,
    row({ title: 'Report a problem', sub: 'In public, on GitHub', onclick: () => openUrl(S.sourceUrl + '/issues') }),
    !a.ready && !waits ? null : [
      row({ title: fmt('Tell %1$s when the app is slow or fails', who), sub: S.telemetry.line, control: switchEl(S.telemetry.on, (on, el) => api('setTelemetry', on).then(() => render(), (e) => {
        el.checked = !on;
        toast(e.message);
      }), 'Tell it when the app is slow or fails') }),
      row({ title: fmt('What %1$s is told', who), sub: 'Times and errors. Never what you said.', onclick: () => confirmDialog({ title: fmt('What %1$s is told', who), message: 'For each request: when, how long it took, how much was sent, the kind of network, the model, and the error if it failed. For each recording: how long it was, how long it took and whether it worked.\n\nNever what you said, recordings, names, keys or addresses. It goes only to the address of your link, and waits here while there’s no network.', cancel: '' }) }),
      row({ title: fmt('Send %1$s a full report now', who), sub: (S.everything && S.everything.line) || 'When something is slow or doesn’t work', onclick: waits ? retryEverything : sendEverything, id: 'send-everything' }),
      waits ? row({ title: 'Don’t send it', onclick: dropEverything, warn: true, id: 'drop-everything' }) : null,
    ].filter(Boolean));
}

async function deleteAudio() {
  if (!(await confirmDialog({ title: 'Delete all kept sound?', message: 'The texts and costs stay. What isn’t written down yet stays too.', ok: 'Delete', cancel: 'Keep', danger: true }))) return;
  const r = await attempt(null, () => api('deleteSavedAudio'));
  if (r) toast(r);
}

async function deleteLocalData() {
  if (!(await confirmDialog({ title: fmt('Delete everything on %1$s?', S.computer), message: 'Your history with its sound, templates, words, keys, your assistants’ links and settings. It can’t be undone. Your accounts at the services stay as they are.', ok: 'Delete everything', cancel: 'Keep', danger: true }))) return;
  const r = await attempt(null, () => api('deleteLocalData'));
  if (r) {
    toast(r);
    go('welcome');
  }
}

/** What leaves the computer, and where it goes. */
function pageData(root) {
  heading(root, fmt('What leaves %1$s', S.computer));
  add(root, S.facts.map((t) => p(t, 'body gap-12')));
}

async function pageActivity(root) {
  heading(root, 'What the app did', 'Each recording’s steps: which model did what, how long it took, what failed.');
  const entries = await api('activity');
  if (!entries.length) add(root, p('Nothing yet.', 'muted gap-16'));
  for (const e of entries)
    root.append(h('div', { class: 'card clickable gap-12', onclick: () => showChat(e.recordingId) },
      h('div', { class: 'head-row' }, h('span', { class: 'muted small' }, dateTimeShort(e.created)), h('span', { class: 'cost' }, e.cost)),
      h('div', { class: 'note-text gap-4' }, e.preview),
      e.steps.map((s) => p(s.line, (s.failed ? 'warn' : 'body') + ' small gap-4'))));
}

/** The sound of a recording, what each part cost, its log. */
async function pageDetails(root) {
  const { id } = ui.params, d = await api('details', id);
  heading(root, 'Sound, costs and log', d ? dateTime(d.created) + (d.recorded ? ' · ' + d.recorded : '') : '');
  if (!d) return add(root, p('This was deleted.', 'muted gap-16'));
  if (d.input) add(root, p(fmt('Microphone: %1$s', d.input), 'muted small'));
  add(root, card('panel gap-16', d.cost.map((t) => strong(t)), d.costNote ? p(d.costNote, 'muted small gap-4') : null, d.parts.map((t) => p(t, 'body small gap-4'))));
  if (d.versions.length > 1)
    add(root, [label('Written down more than once'), card('list', d.versions.map((v) => row({ title: (v.shown ? '✓  ' : '') + v.model, sub: dateTimeShort(v.created), onclick: v.shown ? null : () => act(() => api('preferVersion', v.id)) })))]);
  add(root, [strong('Sound', 'gap-24'), p(d.sound.line, 'muted small gap-4')]);
  if (d.sound.kept)
    add(root, h('div', { class: 'btns gap-8' },
      btn('Save as a file…', 'outline', () => act(() => api('saveSound', id), (r) => r && toast(r))),
      d.again.ok ? btn('Write it down again, more accurately', 'outline', () => act(() => api('writeAgain', id), (r) => { if (r) { toast(r); showChat(id); } })) : null,
      btn('Delete the sound', 'quiet', () => act(() => api('deleteNoteAudio', id)), { danger: true })));
  if (d.again.line) add(root, p(d.again.line, 'muted small gap-8'));
  add(root, [
    strong('Log', 'gap-24'), p('Every step and try of this recording, with what went wrong.', 'muted small gap-4'),
    h('div', { class: 'btns gap-8' }, btn('Copy', 'outline', () => act(() => api('copy', d.log), toast)), d.report ? btn(d.report, 'quiet', () => act(() => api('sendReport', id), toast)) : null),
    h('pre', { class: 'log gap-12' }, d.log),
  ]);
  return undefined;
}

async function pageUsage(root) {
  if (S.cloud && S.cloud.on) return open('cloud'); // Counted in credits there.
  const m = ui.usageMonth, to = (n) => () => {
    ui.usageMonth = n;
    render();
  };
  add(root, [back(), h('div', { class: 'head-row' }, h('h1', { class: 'title' }, monthName(m)), h('div', { class: 'btns' }, btn('‹ Earlier', 'quiet', to(m + 1), { attrs: { 'aria-label': 'Previous month' } }), m > 0 ? btn('Later ›', 'quiet', to(m - 1), { attrs: { 'aria-label': 'Next month' } }) : null))]);
  const u = await api('usage', m);
  if (u.wrong) return add(root, p(u.wrong, 'warn gap-12')); // A sum of a part of it would be wrong.
  add(root, [
    h('div', { class: 'tiles gap-12' }, [['Paid', u.paid], ['Recorded', u.recorded], ['Recordings', u.recordings]].map(([k, v]) => h('div', { class: 'tile' }, h('div', { class: 'muted small' }, k), h('div', { class: 'v' }, v)))),
    u.credit.length ? card('panel gap-8', p('From credit, not in what you paid', 'muted small'), u.credit.map((t) => p(t, 'body gap-4'))) : null,
  ]);
  const what = card('gap-16', strong('What for'));
  if (!u.byModel.length) what.append(p('Nothing this month.', 'muted gap-8'));
  for (const x of u.byModel) add(what, [h('div', { class: 'head-row gap-12' }, h('span', { class: 'small' }, x.name), h('span', { class: 'muted small' }, x.value)), h('div', { class: 'track' + (x.credit ? ' credit' : '') }, h('div', { style: 'width:' + Math.max(2, Math.round(x.share * 100)) + '%' }))]);
  add(root, [what, u.notes.map((t) => p(t, 'muted small gap-12'))]);
  return undefined;
}

// ------------------------------------------------------------------ services and keys

/** How something works and what about it isn't so, as sentences. */
const sentences = (...parts) => parts.filter(Boolean).map((t) => t[0].toUpperCase() + t.slice(1) + (/[.!?]$/.test(t) ? '' : '.')).join(' ');
const savedLine = () => S.caps.keys.how || 'Saved on ' + S.computer;

function choiceCard(title, text, on, onclick) {
  return h('button', { type: 'button', class: 'card clickable gap-12' + (on ? ' selected' : ' panel'), onclick }, strong(title + (on ? '  ✓' : '')), p(text, 'muted small gap-4'));
}

function pageAccess(root) {
  const setup = ui.page === 'access1', { cloud, keys } = S;
  if (setup) steps(root, false);
  heading(root, setup ? 'How do you want to use it?' : 'Services and keys', setup ? 'You can change this later in Settings.' : 'Writing down, answering and reading aloud is done by services on the internet. This is how the app reaches them, and which ones it uses.');
  const keysNext = () => (setup ? (S.cloud.on = false, nextSetupPage()) : S.keys.own ? render() : open('key'));
  add(root, [
    choiceCard('Your own keys', 'With your accounts at OpenRouter and, for the best translation, Soniox. The app talks to them directly, and you pay them.', !cloud.on && (!setup || S.onboarded), () => act(() => api('useKeys'), keysNext)),
    choiceCard('Cloud', 'With an invite. No keys to set up: everything runs through the server you were invited to, and counts against your credits.', cloud.on, () => {
      if (!cloud.signedIn) return open(setup ? 'cloud1' : 'cloud');
      return act(() => api('useCloud'), setup ? nextSetupPage : undefined);
    }),
  ]);
  if (setup) return;
  if (cloud.on || cloud.signedIn) add(root, [label('Cloud account'), card('list', row({ title: cloud.signedIn ? cloud.name : 'Not signed in', sub: cloud.signedIn ? 'Credits, devices, password' : 'Sign in', onclick: () => open('cloud') }))]);
  const key = (k) => (k ? 'Saved' : 'Not set');
  if (!cloud.on)
    add(root, [label('Your keys'), card('list',
      row({ title: 'OpenRouter', sub: key(keys.own) + ' · the one key that is enough for everything', onclick: () => open('key') }),
      row({ title: 'Soniox', sub: key(keys.soniox) + ' · optional: writes down while you talk, tells voices apart, translates at once', onclick: () => open('soniox') }),
      row({ title: 'Vercel', sub: key(keys.vercel) + ' · optional: MAI writes down while you talk', onclick: () => open('vercel') }),
      row({ title: 'Anthropic', sub: key(keys.anthropic) + ' · optional: the built-in assistant, paid from your credits there', onclick: () => open('anthropic') })),
    p(savedLine(), 'muted small gap-8')]);
  add(root, [label('What is used for what'), card('list',
    row({ title: 'Writing down while you talk', sub: S.labels.live, onclick: () => open('service') }),
    row({ title: 'Writing down what was missed', sub: S.labels.speech + ' · from the recording, for example after a lost connection', onclick: () => open('models') }),
    row({ title: 'The built-in assistant', sub: S.labels.refineModel, onclick: () => open('refineModel') }),
    row({ title: 'Reading answers aloud', sub: S.labels.voice, onclick: () => open('voices') }))]);
}

/** What turns speech into text: while you talk, when that one doesn't work, and afterwards. */
function pageService(root) {
  heading(root, 'Speech models', 'What turns your speech into text. A change counts from the next recording on.');
  const pick = (chosen, method, line) => (s) => row({ title: (chosen(s) ? '✓  ' : '') + s.title, sub: s[line], onclick: () => (s.needs ? open(s.needs, { picked: { method, id: s.id } }) : act(() => api(method, s.id))) });
  add(root, [label('While you talk'), card('list', S.services.map(pick((s) => s.on, 'setLiveService', 'line')))]);
  add(root, card('list gap-12', prefRow('Tell voices apart', 'Other people get their own bubbles. Only Soniox can do this, and it sometimes splits one person into two. With Soniox it is always on while you translate or record the computer’s sound.', 'talkVoices', S.settings.voices)));
  if (!S.cloud.on) add(root, p('Inworld and MAI don’t tell languages apart: while you translate, Soniox or ElevenLabs writes instead.', 'muted small gap-8'));
  if (!S.cloud.on) {
    const others = S.services.filter((s) => !s.on).sort((a, b) => a.place - b.place), can = others.filter((s) => !s.needs);
    add(root, [
      label('If that one doesn’t work, in this order'),
      card('list',
        can.map((s, i) => row({
          title: i + 1 + '. ' + s.title,
          sub: s.short,
          control: h('div', { class: 'chain' },
            i ? h('button', { class: 'up', title: 'Earlier', 'aria-label': 'Move ' + s.title + ' up', onclick: () => act(() => api('liveBackupUp', s.id)) }, '↑') : null,
            switchEl(s.backup, (on) => act(() => api('setLiveBackup', s.id, on)), s.title)),
        })),
        others.filter((s) => s.needs).map((s) => row({ title: s.title, sub: s.short, onclick: () => open(s.needs, { picked: { method: 'setLiveBackup', id: s.id } }) }))),
      p('The next one takes over by itself, and the recording says so. If all are off, what was missed is written down after you stop. Inworld and ElevenLabs both run on your OpenRouter key: when its credit is used up, neither works.', 'muted small gap-8'),
    ]);
  }
  add(root, [label('Afterwards, from the recording'), card('list', row({ title: S.labels.speech, sub: 'Writes down what was missed live, for example after a lost connection', onclick: () => open('models') }))]);
}

const KEY_PAGES = {
  key: { service: 'openrouter', name: 'OpenRouter', has: () => S.keys.own, hint: 'sk-or-v1-…', url: 'https://openrouter.ai/keys', get: 'Get a key on openrouter.ai',
    text: 'The app calls the speech and text models through OpenRouter, with your own key. You pay OpenRouter for what you use.', more: 'Create a key there and copy it, then paste it above. Add a few dollars of credit there too: the live text needs about $1 of it that isn’t in use.', gone: 'Without it the app can’t write down until you add a key again.' },
  soniox: { service: 'soniox', name: 'Soniox', has: () => S.keys.soniox, url: 'https://console.soniox.com', get: 'Get a key on soniox.com',
    text: 'Soniox writes down, tells voices apart and translates while someone is still speaking: the best way to translate. Without this key, ElevenLabs Scribe over your OpenRouter key does it, line by line.' },
  vercel: { service: 'vercel', name: 'Vercel', has: () => S.keys.vercel, url: 'https://vercel.com/d?to=%2F%5Bteam%5D%2F%7E%2Fai-gateway&title=Go+to+AI+Gateway', get: 'Open Vercel’s AI Gateway',
    text: 'With it, Microsoft’s MAI writes down while you talk, through your account at Vercel. In December 2026 that cost $0.54 an hour. MAI doesn’t tell voices or languages apart: for translating, Soniox or ElevenLabs take over.' },
  anthropic: { service: 'anthropic', name: 'Anthropic', has: () => S.keys.anthropic, hint: 'sk-ant-…', url: 'https://console.anthropic.com/settings/keys', get: 'Get a key on console.anthropic.com',
    text: 'Optional. With your own Anthropic key, the built-in assistant is Claude, paid from your Anthropic credits. If Anthropic fails, it goes through OpenRouter instead.' },
};

function pageKey(root) {
  const setup = ui.page.endsWith('1'), k = KEY_PAGES[setup ? ui.page.slice(0, -1) : ui.page], saved = k.has();
  if (setup) steps(root, k.service === 'soniox');
  heading(root, fmt('Your %1$s key', k.name), k.text);
  if (saved) add(root, p('✓  Saved. ' + sentences(savedLine()), 'ok gap-16'));
  const field = input({ type: 'password', placeholder: saved ? 'Paste a new key to replace it' : k.hint || 'Paste your key', id: 'key-input' });
  if (ui.params.offered) field.value = ui.params.offered;
  const result = resultLine('key');
  const check = btn('Check and save', saved ? 'outline' : 'primary', async () => {
    if (!field.value.trim()) return toast('Paste your key first');
    check.disabled = true;
    showResult(result, { message: 'Checking…' });
    try {
      const said = await api('saveKey', k.service, field.value.trim(), ui.params.picked);
      ui.params = {};
      if (setup) {
        toast(said);
        nextSetupPage();
      } else {
        ui.notice = { slot: 'key', ok: true, message: said };
        render();
      }
    } catch (e) {
      check.disabled = false;
      showResult(result, { ok: false, message: e.message });
    }
    return undefined;
  });
  field.addEventListener('keydown', (e) => e.key === 'Enter' && check.click());
  add(root, [
    ui.params.offered ? card('tint gap-16', p('This key came with the link you opened. What you say then goes through the account it belongs to: save it only if it’s yours.', 'body')) : null,
    h('div', { class: 'gap-16' }, field), result,
    h('div', { class: 'btns gap-12' }, check, btn(k.get, 'quiet', () => openUrl(k.url))),
    k.more ? p(k.more, 'muted small gap-8') : null,
  ]);
  if (k.service === 'vercel' && saved) {
    const credit = p('Asking Vercel for your credit…', 'muted small gap-12');
    add(root, credit);
    api('vercelCredit').then((t) => (credit.textContent = t), (e) => (credit.textContent = e.message));
  }
  if (setup) return saved ? continueButton(root) : k.service === 'soniox' ? add(root, btn('Without it for now', 'quiet', nextSetupPage, { block: true })) : undefined;
  if (saved) add(root, h('div', { class: 'btns gap-24' }, btn('Remove key', 'quiet', async () => {
    if (await confirmDialog({ title: fmt('Remove your %1$s key?', k.name), message: k.gone || '', ok: 'Remove', cancel: 'Keep', danger: true })) act(() => api('removeKey', k.service));
  }, { danger: true })));
  return undefined;
}

// ------------------------------------------------------------------ the cloud

const credits = (n) => Math.floor(Number(n) || 0).toLocaleString('en-US');
const KINDS = { translate: 'Translating', dictate: 'Writing down', refine: 'Built-in assistant', voice: 'Reading aloud', notes: 'Helper and teacher', transcript: 'Live text' };

/** params: { host, invite, code } from a link you opened. */
async function pageCloud(root) {
  const setup = ui.page === 'cloud1', c = S.cloud, from = ui.params || {};
  if (setup) steps(root, false);
  if (c.signedIn && !from.invite && !from.code) {
    heading(root, 'Cloud account');
    if (!c.on) add(root, card('tint gap-12', p('You use your own keys now.', 'body'), h('div', { class: 'btns gap-8' }, btn('Use the cloud', 'primary', () => act(() => api('useCloud'))))));
    if (setup) return continueButton(root);
    return cloudAccount(root);
  }
  const ask = from.code ? 'link' : from.invite || ui.cloudTab !== 'login' ? 'signup' : 'login';
  heading(root, ask === 'link' ? fmt('Sign in at %1$s?', from.host) : ask === 'signup' ? 'Join with your invite' : 'Sign in');
  const result = h('div', { class: 'text gap-8 hidden', role: 'status' });
  const field = (id, placeholder, type = 'text', value = '') => h('div', { class: 'gap-8' }, input({ id, placeholder, type, value }));
  const value = (id) => (document.getElementById(id) || { value: '' }).value;
  const go1 = btn(ask === 'signup' ? 'Create account' : 'Sign in', 'primary', async () => {
    go1.disabled = true;
    showResult(result, { message: 'Connecting…' });
    try {
      toast(await api('cloudIn', ask, { host: from.host || value('cloud-host'), invite: value('cloud-invite'), code: from.code, name: value('cloud-name'), password: value('cloud-password') }));
      ui.params = {};
      if (setup) {
        S = await api('state');
        nextSetupPage();
      } else render(true);
    } catch (e) {
      go1.disabled = false;
      showResult(result, { ok: false, message: e.message });
    }
  }, { block: true });
  if (from.host || from.code) add(root, card('tint gap-12', p('What you say and write in this app then goes through ' + from.host + '. Go on only if this link was made for you.' + (S.keys.own ? ' Your own keys stay saved: you can go back to them in Settings → Services and keys.' : '') + (c.signedIn ? ' You are signed in as ' + c.name + ' now.' : ''), 'body')));
  if (!from.code)
    add(root, [
      h('div', { class: 'gap-16' }, chips([['signup', 'I have an invite'], ['login', 'I have an account']], ask, (v) => {
        ui.params = from.host ? { host: from.host } : {};
        ui.cloudTab = v;
        render();
      })),
      from.host ? null : c.host ? p('Server: ' + c.host, 'muted small gap-12') : field('cloud-host', 'The server’s address, from your invitation'),
      ask === 'signup' ? field('cloud-invite', 'Invite code, or the link you were sent', 'text', from.invite || '') : null,
      field('cloud-name', ask === 'signup' ? 'Choose a name' : 'Your name'),
      field('cloud-password', ask === 'signup' ? 'Choose a password, at least 8 characters' : 'Password', 'password'),
    ]);
  // The whole link may be pasted: its server is shown before anything goes there.
  const pasted = root.querySelector('#cloud-invite');
  if (pasted) pasted.addEventListener('input', () => {
    const link = invitation(pasted.value);
    if (!link) return;
    ui.params = link;
    render(true);
  });
  add(root, [h('div', { class: 'gap-12' }, go1), result, p('No email address is needed. Forgotten passwords can’t be recovered: ask whoever invited you for a new link.', 'muted small gap-12')]);
  if (from.code || from.invite) add(root, btn('Cancel', 'quiet', () => {
    ui.params = {};
    render(true);
  }, { block: true }));
  return undefined;
}

function pageRefine(root) {
  heading(root, 'Instructions', 'What the built-in assistant is told before each thing you give it. About you, your words and the template you name are added by themselves.');
  const prompt = h('textarea', { rows: 14, maxlength: 4000, id: 'refine-prompt' });
  api('refinePrompt').then((r) => (prompt.value = r.prompt), (e) => toast(e.message));
  add(root, [h('div', { class: 'gap-16' }, autosave(prompt, (v) => api('setRefinePrompt', v))), h('div', { class: 'btns gap-8' }, btn('Reset to default', 'quiet', () => act(() => api('resetRefinePrompt'))))]);
}

/** Settings → About: this version, and what the last check found. */
function updateLine() {
  const u = S.update;
  if (!u) return fmt('Version %1$s', S.version);
  if (u.checking) return 'Checking…';
  if (u.error) return u.error;
  if (u.available) return fmt('Version %1$s is there', u.available.version);
  if (u.upToDate) return fmt('Up to date (%1$s)', S.version);
  return fmt('Version %1$s', S.version);
}

async function cloudAccount(root) {
  const c = S.cloud;
  const top = card('gap-16', strong('Signed in as ' + c.name), p(c.host, 'muted small gap-4'));
  add(root, top);
  let a = null;
  try {
    a = await api('cloudAccount');
    const share = a.credits.granted ? Math.max(0, Math.min(1, a.credits.left / a.credits.granted)) : 0;
    add(top, [
      h('div', { class: 'head-row gap-16' }, h('span', { class: 'strong', style: 'font-size:22px' }, credits(a.credits.left) + ' credits left'), h('span', { class: 'muted small' }, 'of ' + credits(a.credits.granted))),
      h('div', { class: 'track' }, h('div', { style: 'width:' + Math.round(share * 100) + '%' })),
      p(typeof a.hoursLeft === 'number' ? `Enough for about ${a.hoursLeft < 10 ? a.hoursLeft.toFixed(1) : Math.round(a.hoursLeft)} hours of translating.` : '', 'body gap-8'),
      p(`Used today: ${credits(a.usage.today)} · this month: ${credits(a.usage.month)}`, 'muted small gap-4'),
    ]);
    const u = await api('cloudUsage', 30);
    const by = {};
    for (const d of u.days || []) for (const [k, v] of Object.entries(d.byKind || {})) by[k] = (by[k] || 0) + v;
    const all = Object.entries(by).filter(([, v]) => v > 0).sort((x, y) => y[1] - x[1]);
    const most = all.length ? all[0][1] : 1;
    const box = card('gap-16', strong('What it went to, last 30 days'));
    if (!all.length) box.append(p('Nothing yet.', 'muted gap-8'));
    for (const [k, v] of all) add(box, [h('div', { class: 'head-row gap-12' }, h('span', { class: 'small', style: 'color:var(--ink)' }, KINDS[k] || k), h('span', { class: 'muted small' }, v < 1 ? 'under 1' : credits(v))), h('div', { class: 'track' }, h('div', { style: 'width:' + Math.max(2, Math.round((v / most) * 100)) + '%' }))]);
    add(root, box);
    const { devices } = await api('cloudDevices');
    add(root, [label('Devices'), card('list', devices.map((d) => row({ title: d.name + (d.current ? ' · ' + S.computer : ''), sub: 'Last used ' + dateTimeShort(new Date(d.seen).getTime()), control: d.current ? h('span') : btn('Sign out', 'quiet', () => act(() => api('cloudRemoveDevice', d.id))) })))]);
  } catch (e) {
    add(top, p(e.message, 'warn gap-12'));
  }
  const code = h('div', { class: 'text gap-8 hidden' });
  add(root, [
    h('div', { class: 'btns gap-16' },
      btn('Sign in another device', 'outline', async () => {
        const r = await attempt(null, () => api('cloudLinkCode'));
        if (r) showResult(code, { ok: true, message: `Open this link on the other device: https://${c.host}/signin#${r.code}\nIt works once${r.expiresAt ? ', until ' + timeShort(new Date(r.expiresAt).getTime()) : ''}.` });
      }),
      btn('Use my own keys', 'quiet', () => { ui.accessTab = 'keys'; act(() => api('useKeys')); })),
    S.keys.own ? p('Your own keys stay saved on ' + S.computer + '.', 'muted small gap-8') : null,
    code,
    h('div', { class: 'btns gap-8' },
      btn('Sign out', 'quiet', () => act(() => api('cloudOut'), (r) => { ui.accessTab = ''; toast(r); render(true); })),
      btn('Delete account', 'quiet', async () => {
        const pw = input({ type: 'password', placeholder: 'Your password' });
        code.className = 'gap-8';
        code.replaceChildren(p('This deletes the account and its credits on the server. What is on ' + S.computer + ' stays.', 'warn'), h('div', { class: 'gap-8' }, pw), h('div', { class: 'btns gap-8' }, btn('Delete account', 'outline', () => act(() => api('cloudDelete', pw.value), (r) => r && (toast(r), render(true))), { danger: true })));
      }, { danger: true })),
  ]);
}

/** "https://<cloud>/join#CODE" (or /signin#CODE), or the app's own link → { host, invite } or { host, code }; null: not a link. */
function invitation(text) {
  let u;
  try {
    u = new URL(text.trim());
  } catch {
    return null;
  }
  if (/^https?:$/.test(u.protocol)) {
    const what = { '/join': 'invite', '/signin': 'code' }[u.pathname];
    return what && u.hash.length > 1 ? { host: u.host, [what]: decodeURIComponent(u.hash.slice(1)) } : null;
  }
  const host = u.searchParams.get('host'), invite = u.searchParams.get('invite'), code = u.searchParams.get('code');
  return /^dictate-delegate/.test(u.protocol) && host && (invite || code) ? { host, ...(invite ? { invite } : { code }) } : null;
}

async function pageModels(root) {
  heading(root, 'Writing down what was missed', 'What you see while you talk comes from the live service. When it missed something, for example after a lost connection, this model writes it down from the recording.');
  const list = h('div', { class: 'gap-8' });
  const foot = p('', 'muted small gap-16');
  const draw = async () => {
    const data = await api('speechModels', ui.modelsQuery, ui.modelsSort);
    foot.textContent = fmt('Word and speed dots are editorial estimates, not measurements of your voice. Prices per minute from %1$s.', data.priceDate);
    const out = data.models.map((m) =>
      h('div', { class: 'card clickable gap-8' + (m.id === data.selected ? ' selected' : ''), onclick: async () => {
        const r = await attempt(null, () => api('setSpeechModel', m.id));
        if (r) {
          toast(r);
          goBack();
        }
      } }, h('div', { class: 'head-row' }, strong(m.name), h('span', { class: 'cost', style: 'color:var(--ink)' }, m.perMinute)), h('div', { class: 'mono gap-4', style: 'font-size:11px' }, m.meta)));
    list.replaceChildren(...(out.length ? out : [p('No models match.', 'muted gap-8')]));
  };
  const sorts = chips([['recommended', 'Best overall'], ['accuracy', 'Most accurate'], ['cost', 'Cheapest'], ['speed', 'Fastest']], ui.modelsSort, (v) => {
    ui.modelsSort = v;
    render();
  });
  const search = input({ type: 'search', value: ui.modelsQuery, placeholder: 'Search models', cls: 'search' });
  search.addEventListener('input', () => {
    ui.modelsQuery = search.value;
    draw();
  });
  add(root, [h('div', { class: 'gap-12' }, sorts), h('div', { class: 'gap-12' }, search), list, foot]);
  await draw();
  // When the chosen model is busy or rate-limited (HTTP 429, 5xx): another host's model, same key.
  const fb = (await api('speechModels', '', 'recommended')).fallback;
  if (fb)
    add(root, [
      h('div', { class: 'label gap-16' }, "When it's busy"),
      p(fb.line, 'muted small gap-4'),
      h('div', { class: 'gap-8' }, chips(fb.choices.map((c) => [c.id, c.label]), (fb.choices.find((c) => c.on) || { id: '' }).id, async (v) => {
        await attempt(null, () => api('setPref', 'fallbackModel', v));
        render();
      })),
    ]);
}

async function pageVoices(root) {
  heading(root, 'Reading answers aloud', "With Read aloud on, this voice reads what an assistant answers. Made for English; German works too, other languages aren't tried.");
  const v = await api('voices');
  add(root, card('list gap-12', v.choices.map((c) => row({
    title: (c.id === v.current ? '✓  ' : '') + c.name,
    sub: c.note,
    onclick: async () => {
      await attempt(null, () => api('setPref', 'hfVoice', c.id));
      render();
    },
  }))));
  const current = v.choices.find((c) => c.id === v.current);
  if (current && current.system) {
    const voices = await api('systemVoices').catch(() => []);
    const select = h('select', { 'aria-label': S.systemVoice }, h('option', { value: '' }, 'Default English voice'), voices.map((x) => h('option', { value: x.name }, x.name + (x.lang ? ' · ' + x.lang : ''))));
    select.value = v.macVoice;
    select.addEventListener('change', () => api('setPref', 'macVoice', select.value).then(() => toast('✓ Saved'), (e) => toast(e.message)));
    add(root, [strong(S.systemVoice, 'gap-16'), h('div', { class: 'gap-8' }, select)]);
  }
  add(root, p('The voice models run through OpenRouter' + (S.cloud && S.cloud.on ? '' : ' with your key') + '; what they cost shows on each recording and in Costs. ' + S.systemVoice + ' works offline and takes over when OpenRouter fails; the app then says so.', 'muted small gap-12'));
}

function pageRefineModel(root) {
  const direct = S.keys.anthropic;
  const openRouterTab = !direct || ui.refineOpenRouterTab;
  heading(root, 'Model of the built-in assistant', direct
    ? 'With your Anthropic key, it is the Claude model you pick here. If Anthropic fails, it goes through OpenRouter, to the OpenRouter model.'
    : 'It goes through OpenRouter to the model you pick here. Add an Anthropic key under Services and keys to use Claude on your Anthropic credits.');
  if (direct)
    add(root, h('div', { class: 'gap-12' }, chips([['anthropic', 'Anthropic · ' + (ui.refineData ? ui.refineData.claudeName : 'Claude')], ['openrouter', 'OpenRouter · ' + (ui.refineData ? ui.refineData.openRouterName : '…')]], openRouterTab ? 'openrouter' : 'anthropic', (v) => {
      ui.refineOpenRouterTab = v === 'openrouter';
      render();
    })));
  const list = h('div', { class: 'gap-8' }, p("Loading OpenRouter's models…", 'muted gap-8'));
  const modelCard = (m, selected, onpick) => h('div', { class: 'card clickable gap-8' + (selected ? ' selected' : ''), onclick: onpick }, h('div', { class: 'head-row' }, strong(m.name), h('span', { class: 'cost', style: 'color:var(--ink)' }, m.price)), h('div', { class: 'mono gap-4', style: 'font-size:11px' }, m.meta));
  const fill = async () => {
    const data = await api('refineModels').catch((e) => ({ error: e.message, claude: [], openRouter: null }));
    const first = !ui.refineData;
    ui.refineData = data;
    if (!list.isConnected && !first) return;
    if (!openRouterTab) {
      list.replaceChildren(...data.claude.map((c) => modelCard(c, c.selected, async () => {
        act(() => api('setClaudeModel', c.id), (r) => (toast(r), render()));
      })), p("Prices per million tokens in / out, Anthropic's list prices.", 'muted small gap-12'));
      return;
    }
    if (!data.openRouter) return list.replaceChildren(p(data.error || 'Could not load the models.', 'warn gap-8'));
    const draw = () => {
      const q = ui.refineQuery.trim().toLowerCase();
      let shown = 0;
      const out = [];
      for (const m of data.openRouter) {
        if (q && !m.id.toLowerCase().includes(q) && !m.name.toLowerCase().includes(q)) continue;
        // The whole catalog is long; without a search, the first 40 (the default comes first).
        if (!q && shown >= 40 && m.id !== data.selected) continue;
        shown++;
        out.push(modelCard(m, m.id === data.selected, async () => {
          act(() => api('setRefineModel', m.id, m.name), (r) => (toast(r), render()));
        }));
      }
      rows.replaceChildren(...(out.length ? out : [p('No models match.', 'muted gap-8')]));
    };
    const search = input({ type: 'search', value: ui.refineQuery, placeholder: 'Search models', cls: 'search' });
    search.addEventListener('input', () => {
      ui.refineQuery = search.value;
      draw();
    });
    const rows = h('div');
    list.replaceChildren(search, rows, p('Prices per million tokens in / out' + (S.cloud && S.cloud.on ? '.' : ', from OpenRouter.'), 'muted small gap-12'));
    draw();
    if (first && direct) render();
  };
  root.append(list);
  fill();
}

async function pageTemplates(root) {
  heading(root, 'Templates', "Keep texts you write again and again, like an application for an apartment. Then dictate which one you want and what's different this time.");
  add(root, card('panel gap-16', label('You say'), p('“Use my apartment application for the two-room flat on Hauptstraße 5, the viewing is on Saturday, and mention that I work from home.”', 'body gap-4'), p('Click the built-in assistant, and it writes your application with these details.' + '', 'muted gap-4')));
  const all = await api('templates');
  if (!all.length) add(root, p('No templates yet.', 'muted gap-16'));
  else add(root, card('list gap-16', all.map((t) => row({ title: t.name.trim() ? t.name : 'Untitled', sub: t.preview, onclick: () => open('template', { id: t.id }) }))));
  add(root, [
    h('div', { class: 'btns gap-16' }, btn('New template', 'primary', () => open('template', { id: '' }))),
    p('Your templates stay on ' + S.computer + '. Only the one you ask for is sent to the AI, together with your dictation.', 'muted small gap-12'),
  ]);
}

async function pageTemplate(root) {
  const id = ui.params.id || '';
  const t = id ? await api('template', id) : null;
  const max = await api('templateMax').catch(() => 8000);
  heading(root, t ? 'Edit template' : 'New template');
  const name = input({ value: t ? t.name : '', placeholder: 'For example: Apartment application' });
  const text = h('textarea', { rows: 14, maxlength: max, placeholder: 'Your template' });
  text.value = t ? t.text : '';
  const save = btn('Save', 'primary', async () => {
    if (!name.value.trim() || !text.value.trim()) return toast('Give the template a name and a text');
    const r = await attempt(save, () => api('saveTemplate', t ? t.id : null, name.value, text.value));
    if (r) {
      toast('Template saved');
      goBack();
    }
  });
  add(root, [
    strong('Name', 'gap-16'),
    h('div', { class: 'gap-8' }, name),
    strong('Text', 'gap-16'),
    p("Paste or type the text as you'd send it.", 'muted small gap-4'),
    h('div', { class: 'gap-8' }, text),
    h('div', { class: 'btns gap-16' }, save, t ? btn('Delete template', 'quiet', async () => {
      if (!(await confirmDialog({ title: 'Delete this template?', ok: 'Delete', cancel: 'Keep', danger: true }))) return;
      await attempt(null, () => api('deleteTemplate', t.id));
      goBack();
    }, { danger: true }) : null),
  ]);
}

async function pageWords(root) {
  heading(root, 'Names and special words', 'Used to spell them right, while you talk and in what the built-in assistant writes.');
  const field = input({ placeholder: 'Add a word or name', id: 'word-input' });
  const box = h('div');
  const draw = (words) => {
    box.replaceChildren(label('Your words'), words.length ? h('div', { class: 'chips' }, words.map((w) => h('button', { class: 'chip word', 'aria-label': fmt('Remove %1$s', w), onclick: () => act(() => api('removeWord', w), (r) => (r ? draw(r) : render())) }, w + '   ✕'))) : p('No words yet.', 'muted'));
  };
  const addWord = async () => {
    const w = field.value;
    field.value = '';
    const r = await attempt(null, () => api('addWord', w));
    if (r) draw(r);
    field.focus();
  };
  field.addEventListener('keydown', (e) => e.key === 'Enter' && addWord());
  add(root, [h('div', { class: 'field-row gap-16' }, field, btn('Add', 'outline', addWord)), box]);
  draw(await api('words'));
}

async function pageAboutYou(root) {
  heading(root, 'About you', 'Helps ' + S.appName + ' spell names right and write texts for their purpose.');
  const a = await api('aboutYou');
  let selected = a.selected.slice();
  const topics = h('div', { class: 'chips gap-12' }, a.topics.map((t) => {
    const chip = h('button', { class: 'chip' + (selected.includes(t) ? ' on' : '') }, t);
    chip.addEventListener('click', async () => {
      selected = selected.includes(t) ? selected.filter((x) => x !== t) : [...selected, t];
      chip.classList.toggle('on', selected.includes(t));
      const r = await attempt(null, () => api('setTopics', selected));
      if (r) selected = r;
      else render();
    });
    return chip;
  }));
  const about = h('textarea', { rows: 5, maxlength: 2000, placeholder: 'For example: I build an app called Dictate & Delegate. Jana is a colleague. Write numbers as digits.' });
  about.value = a.about;
  add(root, [strong('What you usually dictate', 'gap-16'), topics, strong('Anything else ' + S.appName + ' should know?', 'gap-24'), h('div', { class: 'gap-8' }, autosave(about, (v) => api('setAbout', v)))]);
}

const NO_SHORTCUT = 'None · click to choose';

/** The global shortcut: shown, and a field that records the next key combination. */
function recorder(kind) {
  const current = S.shortcuts[kind].accel, shown = S.shortcuts[kind].label;
  const { fallback } = S.shortcuts[kind];
  const { problem } = S.shortcuts[kind];
  const msg = h('div', { class: 'small gap-4 ' + (problem ? 'warn' : 'muted') }, problem || '');
  const cap = h('button', { class: 'keycap', 'aria-label': 'Shortcut, click to change' }, shown || NO_SHORTCUT);
  let listening = false;
  const stop = () => {
    if (listening) api('suspendHotkeys', false).catch(() => {});
    if (ui.recorderCancel === cancel) ui.recorderCancel = null;
    listening = false;
    cap.classList.remove('recording');
    window.removeEventListener('keydown', onKey, true);
    window.removeEventListener('blur', cancel);
  };
  const cancel = () => {
    stop();
    cap.textContent = shown || NO_SHORTCUT;
  };
  const save = async (accel) => {
    stop();
    cap.textContent = '…';
    try {
      const r = await api('setShortcut', kind, accel);
      if (r && r.ok === false) {
        msg.className = 'small gap-4 warn';
        msg.textContent = r.error || 'That shortcut is taken.';
        cap.textContent = shown || NO_SHORTCUT;
        return;
      }
      render();
    } catch (e) {
      msg.className = 'small gap-4 warn';
      msg.textContent = e.message;
      cap.textContent = shown || NO_SHORTCUT;
    }
  };
  const onKey = (e) => {
    e.preventDefault();
    e.stopPropagation();
    if (e.key === 'Escape') return cancel();
    if ((e.key === 'Backspace' || e.key === 'Delete') && !e.metaKey && !e.altKey && !e.ctrlKey && !e.shiftKey) return save('');
    const r = accelFromEvent(e);
    if (!r) return;
    if (r.error) {
      msg.className = 'small gap-4 warn';
      msg.textContent = r.error;
      return;
    }
    save(r.accel);
  };
  cap.addEventListener('click', () => {
    if (listening) return cancel();
    if (ui.recorderCancel) ui.recorderCancel(); // The other recorder stops listening.
    listening = true;
    ui.recorderCancel = cancel;
    // The app's own shortcuts are off while it listens, so the current one can be typed too.
    api('suspendHotkeys', true).catch(() => {});
    cap.classList.add('recording');
    cap.textContent = 'Type the shortcut…';
    msg.className = 'small gap-4 muted';
    msg.textContent = 'Press the keys together. Esc cancels, ' + (S.mac ? '⌫' : 'Backspace') + ' turns it off.';
    window.addEventListener('keydown', onKey, true);
    window.addEventListener('blur', cancel);
  });
  const reset = fallback && current !== fallback ? btn('Reset', 'quiet', () => save(fallback)) : null;
  return h('div', null, h('div', { class: 'btns' }, cap, reset), msg);
}

async function sendEverything() {
  const offer = await attempt(null, () => api('everythingOffer'));
  if (!offer) return;
  if (offer.waiting) return render();
  const picked = await confirmDialog({
    title: fmt('Send %1$s a full report?', S.assistants.find((x) => x.a === 0).name),
    message: "Always goes along: the network log, and each recent recording's steps without its text. It goes to the address your link names; without a network it waits here and goes by itself." + (offer.stays ? '\n\n' + offer.stays : ''),
    ok: 'Send',
    cancel: 'Cancel',
    checks: [
      
      offer.recording ? { key: 'audio', label: fmt("The recording that couldn't be written down (%1$s)", offer.recording), checked: false } : null,
    ].filter(Boolean),
  });
  if (!picked) return;
  toast('Sending…');
  const r = await attempt(null, () => api('sendEverything', picked));
  if (r) toast(r);
  refreshSoon();
}

/** One waits: tried now. */
async function retryEverything() {
  toast('Sending…');
  const r = await attempt(null, () => api('retryEverything'));
  if (r) toast(r);
  refreshSoon();
}

async function dropEverything() {
  if (!(await confirmDialog({ title: "Don't send it?", message: 'What was put together is deleted. If it is being sent right now, it may still arrive.', ok: "Don't send it", cancel: 'Keep', danger: true }))) return;
  await attempt(null, () => api('dropEverything'));
  refreshSoon();
}

async function exportSettings() {
  const r = await attempt(null, () => api('exportSettings'));
  if (r) toast(r);
}

async function importSettings() {
  const ok = await confirmDialog({ title: 'Import settings?', message: 'Your settings here are replaced by those in the file. Templates and words are added to yours. Keys, assistants, history stay as they are.', ok: 'Choose file…', cancel: 'Cancel' });
  if (!ok) return;
  const r = await attempt(null, () => api('importSettings'));
  if (r) {
    toast(r);
    render();
  }
}

/** The whole network log, newest first on screen (at most 400 lines; Copy copies all). */
async function pageNetLog(root) {
  const log = await api('networkLog');
  heading(root, 'Network log', 'Every request of the last days: when, what, the result, how long, sizes, and the body of error answers. No keys or what you said.');
  add(root, h('div', { class: 'btns gap-8' }, btn('Copy', 'primary', () => act(() => api('copyNetworkLog'), toast))));
  const lines = log.split('\n');
  add(root, h('div', { class: 'mono pre gap-12', style: 'font-size:10px;color:var(--ink);user-select:text;white-space:pre-wrap' }, lines.slice(Math.max(0, lines.length - 400)).reverse().join('\n')));
}

/** The banner on Home and in Settings when a newer version is out: what's new, and Update (download, check, restart). */
function updateBanner() {
  const u = S.update;
  if (!u || !u.available) return null;
  const busy = !!(u.downloading || u.installing);
  return card('tint gap-12',
    strong(fmt('Update to %1$s', u.available.version)),
    u.available.notes ? h('p', { class: 'text muted small gap-4', style: 'white-space:pre-line' }, u.available.notes) : null,
    u.error ? p(u.error, 'warn small gap-8') : null,
    h('div', { class: 'head-row gap-8' },
      busy
        ? h('p', { class: 'text small', id: 'update-progress' }, u.installing ? 'Installing… the app restarts in a moment' : u.waits ? 'Ready. It waits for the recording to end.' : fmt('Downloading… %1$d%', downloaded(u)))
        : btn('Update', 'primary', () => act(() => api('installUpdate'))),
      u.available.url ? btn("What's new", 'quiet', () => openUrl(u.available.url)) : null));
}

/** The share of an update's download that's in, 0–100. */
function downloaded(u) {
  const d = u && u.downloading;
  return d && d.total ? Math.min(100, Math.round((100 * d.received) / d.total)) : 0;
}
