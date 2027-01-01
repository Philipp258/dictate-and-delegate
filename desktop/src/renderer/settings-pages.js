'use strict';
// Assistants, costs, and Settings: a short menu, then one page each for general things, speech, shortcuts,
// models and keys, permissions, data and debugging, as on Android (MainActivity, HomePages, CloudPages).
// A row has its value at the right; what needs explaining is behind the page's "i".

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
    row({ title: 'Model', value: L.refineModel, onclick: () => open('refineModel') }),
    row({ title: 'Instructions', value: L.refinePrompt, onclick: () => open('refine') }),
    row({ title: 'Templates', value: L.templates, onclick: () => open('templates') }),
    row({ title: 'About you', value: L.about, onclick: () => open('about') }))]);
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
  const u = S.update && S.update.available, b = S.blocked, key = b && b.page === 'access';
  const missing = permissionRows().filter((x) => x.missing).length;
  const to = (title, page, value, bad) => row({ title, value, bad, onclick: () => open(page) });
  add(root, card('list gap-16',
    to('General', 'general', u ? fmt('Update to %1$s', u.version) : ''),
    to('Speech', 'speech'),
    to('Shortcuts', 'start', S.shortcuts.dictate.problem ? 'Not working' : '', true),
    to('Assistants', 'assistants'),
    to('Models and keys', 'access', !key ? '' : S.cloud.on && !S.cloud.signedIn ? 'Not signed in' : 'Key missing', true),
    to('Permissions', 'permissions', missing ? fmt('%1$d missing', missing) : '', micOff()),
    to('Data', 'data'),
    to('Debugging', 'debug')));
}

/** What the last check for updates found. */
function updateLine() {
  const u = S.update, name = (S.beta ? S.appName + ' ' : '') + S.version;
  if (!u) return name;
  if (u.checking) return 'Checking…';
  if (u.available) return fmt('%1$s · update to %2$s', name, u.available.version);
  return u.upToDate && !u.error ? fmt('%1$s · up to date', name) : name;
}

function pageGeneral(root) {
  heading(root, 'General');
  const u = S.update || {}, start = S.caps.autostart;
  add(root, [
    updateBanner(),
    card('list gap-16',
      row({ title: 'Version', value: updateLine(), id: 'check-updates', onclick: () => act(() => api('checkUpdates')) }),
      S.previous ? row({ title: fmt('Back to %1$s', S.previous), onclick: goBackTo }) : null,
      start.ok ? row({ title: 'Start with the computer', control: switchEl(S.settings.autostart, (on, el) => act(() => api('setAutostart', on), (r) => { if (r === undefined) el.checked = !on; }), 'Start with the computer') }) : null,
      row({ title: 'Source code', value: 'GitHub', onclick: () => openUrl(S.sourceUrl) })),
    u.error && !u.available ? p(u.error, 'warn small gap-8') : null,
    S.caps.update.ok ? null : p(S.caps.update.why, 'muted small gap-8'),
    start.ok ? null : p(start.why, 'muted small gap-8'),
    p(S.system, 'muted small gap-12'),
  ]);
}

async function goBackTo() {
  if (!(await confirmDialog({ title: fmt('Go back to version %1$s?', S.previous), message: 'The app closes and the version before this one starts. It has your history as it was at the update, and what you recorded since stays saved for when you update again.', ok: 'Go back', cancel: 'Stay' }))) return;
  act(() => api('goBack'), (r) => r && toast(r));
}

// ------------------------------------------------------------------ speech

function pageSpeech(root) {
  heading(root, 'Speech');
  add(root, card('list gap-16',
    row({ title: 'Your language', value: language().name, onclick: () => open('language') }),
    row({ title: 'Names and words', value: S.labels.words, onclick: () => open('words') }),
    row({ title: 'Microphone', value: S.settings.micLabel || 'System default', onclick: () => open('mic') }),
    row({ title: 'Send word', value: S.sendWord || '–', onclick: () => open('send') })));
}

function pageLanguage(root) {
  explained(root, 'Your language', 'What others say in another language is translated into this one, and what you say into theirs. Other languages are recognized by themselves.');
  add(root, card('list gap-16', S.languages.map((l) => row({ title: (l.code === S.settings.mine ? '✓  ' : '') + l.name, value: l.english === l.name ? '' : l.english, onclick: () => act(() => api('setPref', 'talkMine', l.code), goBack), picks: true }))));
}

async function pageMic(root) {
  const sound = S.caps.systemSound;
  explained(root, 'Microphone', ['Only used while you record. “System default” changes with what you plug in.', sound.ok ? 'What the computer plays, a video or a call, can be written down too: click the speaker beside the microphone while you record.' + (sound.why ? ' ' + sound.why : '') : '']);
  const devices = await api('micDevices').catch(() => []);
  const pickMic = (d) => act(() => api('setMic', d ? d.id : '', d ? d.label : ''));
  const now = S.settings.micDevice;
  add(root, [
    micOff() ? card('list gap-16', row({ title: 'The microphone isn’t allowed', warn: true, onclick: () => open('permissions') })) : null,
    card('list gap-16',
      row({ title: (now ? '' : '✓  ') + 'System default', onclick: () => pickMic(null), picks: true }),
      devices.filter((d) => d.id && d.id !== 'default').map((d) => row({ title: (d.id === now ? '✓  ' : '') + (d.label || 'Microphone'), onclick: () => pickMic(d), picks: true }))),
    now && !devices.some((d) => d.id === now) ? p(fmt('“%1$s” isn’t there now: the system default is taken instead.', S.settings.micLabel), 'warn small gap-8') : null,
    sound.ok ? null : card('panel gap-16', strong('The computer’s sound can’t be heard here'), p(sound.why, 'muted gap-4'), fixButton('systemSound')),
  ]);
}

function pageSend(root) {
  explained(root, 'Send word', 'With an assistant chosen, say this word at the end of what you want to send. A small model checks that you meant it. It only sends: the recording goes on. Separate several with commas.');
  add(root, h('div', { class: 'gap-16' }, autosave(input({ value: S.settings.sendWords, placeholder: S.settings.defaultSend }), (v) => api('setPref', 'hfSendWords', v))));
}

// ------------------------------------------------------------------ shortcuts

function pageStart(root) {
  const who = S.first || 'your assistant', { shortcut, insert } = S.caps;
  const keys = (title, kind) => h('div', { class: 'row keys' }, h('div', { class: 'row-text' }, h('div', { class: 'row-title' }, title)), recorder(kind));
  explained(root, 'Shortcuts', [
    'They work in any app. Start and stop: press it to start, again to stop. Nothing stops on silence.' + (shortcut.ok && shortcut.why ? ' ' + shortcut.why : ''),
    fmt('Talk with %1$s: starts a recording for it with answers read aloud. While that goes on, the first shortcut sends what you said, and this one ends it.', who),
    'Insert: the same as a click on Insert in the small window. The text goes to the cursor in the app you’re in' + (insert.ok ? ': ' + sentences(insert.how, insert.why) : '.'),
    'Insert automatically: what you only dictated is inserted as soon as it’s written down. What an assistant writes waits for your click.',
  ]);
  add(root, [
    shortcut.ok ? null : card('warncard gap-16', p(shortcut.why, 'warn'), fixButton('shortcut'), commandLines()),
    card('list gap-16', keys('Start and stop', 'dictate'), keys(fmt('Talk with %1$s', who), 'call'), keys('Insert', 'insert')),
    label('Insert'),
    insert.ok ? null : card('warncard', strong('Insert only copies'), p(insert.why, 'body gap-4'), fixButton('insert')),
    card('list' + (insert.ok ? '' : ' gap-8'),
      prefRow('Insert automatically', '', 'autoInsert', S.settings.autoInsert),
      S.mac ? row({ title: 'Method', value: S.settings.insertMethod === 'direct' ? 'Type directly' : 'Paste', onclick: () => open('method') }) : null),
  ]);
}

/** Mac: how Insert puts the text in. */
function pageMethod(root) {
  explained(root, 'Method', ['Paste puts the text on the clipboard, presses ⌘V, then puts back what you had copied. Works in every app that takes ⌘V.', 'Type directly sets the text in the field without the clipboard. Works in the Mac’s own text fields; where it doesn’t land, it pastes instead.']);
  const now = S.settings.insertMethod === 'direct' ? 'direct' : 'paste';
  add(root, card('list gap-16', [['paste', 'Paste'], ['direct', 'Type directly']].map(([v, t]) => row({ title: (v === now ? '✓  ' : '') + t, onclick: () => act(() => api('setPref', 'insertMethod', v), goBack), picks: true }))));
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

/** In the setup: whether Insert works, and the way to allow it. */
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

// ------------------------------------------------------------------ permissions

const micOff = () => ['denied', 'restricted'].includes(S.permissions.microphone);

/** What the system has to allow here, and how it stands. */
function permissionRows() {
  const mic = S.permissions.microphone, { insert } = S.caps, settings = (kind) => () => act(() => api('openPrivacySettings', kind));
  const rows = [{
    title: 'Microphone',
    value: mic === 'granted' ? 'Allowed' : micOff() ? 'Not allowed' : mic === 'not-determined' ? 'Allow' : 'Seen when you record',
    missing: micOff() || mic === 'not-determined',
    bad: micOff(),
    onclick: mic === 'not-determined' ? () => act(() => api('requestMicrophone')) : settings('microphone'),
  }];
  // Wayland: the desktop asks before the app may type.
  const asks = !S.mac && insert.ok && S.permissions.accessibility === 'denied';
  if (S.mac || insert.fix || asks) rows.push({ title: S.mac ? 'Accessibility' : 'Typing into other apps', value: insert.ok ? 'Allowed' : 'Not allowed', missing: !insert.ok, bad: !insert.ok, onclick: !insert.ok ? () => act(() => api('fix', 'insert')) : asks ? null : settings('accessibility') });
  // Asked for at the first screenshot; nothing is missing without it.
  if (S.mac) rows.push({ title: 'Screen recording', value: S.permissions.screen === 'granted' ? 'Allowed' : 'For screenshots and screen recordings', onclick: settings('systemSound') });
  return rows;
}

function pagePermissions(root) {
  const rows = permissionRows(), { insert } = S.caps;
  explained(root, 'Permissions', [
    'The microphone is only used while you record.',
    S.mac ? 'Accessibility is used for one thing only: to press ⌘V for you when you insert. It reads nothing on your screen. If it’s allowed there but Insert still copies, remove the app from that list with − and add it again. Screen recording is for the camera button, which takes one picture per click, for the button beside it, which records the screen until you stop it, and for the computer’s sound. macOS lets the app use it after you quit and open it again.' : rows[1] ? (insert.ok ? 'Typing into other apps is how Insert puts the text at the cursor.' : insert.why) : '',
  ]);
  add(root, card('list gap-16', rows.map((x) => row(x))));
}

// ------------------------------------------------------------------ debugging

function pageDebug(root) {
  const a = S.assistants.find((x) => x.a === 0), all = S.everything, waits = all && all.waiting;
  explained(root, 'Debugging', [
    'App log: what the app noted about itself, for a report. Window log: what opens windows and takes the cursor away.',
    a.ready ? fmt('Automatic reports to %1$s:', a.name) + ' for each request, when, how long it took, how much was sent, the kind of network, the model, and the error if it failed. For each recording, how long it was, how long it took and whether it worked. Never what you said, recordings, names, keys or addresses. They go only to the address of your link, and wait here while there’s no network.' : '',
  ]);
  add(root, [
    card('list gap-16',
      row({ title: 'Activity', onclick: () => open('activity') }),
      row({ title: 'Network log', onclick: () => open('netlog') }),
      row({ title: 'App log', value: 'Copy', onclick: () => act(() => api('copyAppLog'), toast) }),
      row({ title: 'Window log', control: switchEl(S.settings.windowLog, (on, el) => act(() => api('setPref', 'windowLog', on), (r) => (r === undefined ? (el.checked = !on) : render())), 'Window log') }),
      S.settings.windowLog ? row({ title: 'Copy window log', onclick: () => act(() => api('copyWindowLog'), toast) }) : null,
      S.caps.insert.ok ? row({ title: 'Test Insert', value: 'In the app behind', onclick: testInsert }) : null),
    card('list gap-12',
      a.ready ? row({ title: fmt('Automatic reports to %1$s', a.name), sub: S.telemetry.line, control: switchEl(S.telemetry.on, (on, el) => api('setTelemetry', on).then(() => render(), (e) => {
        el.checked = !on;
        toast(e.message);
      }), fmt('Automatic reports to %1$s', a.name)) }) : null,
      S.assistants.filter((x) => x.a >= 0 && (x.ready || (waits && all.to === x.a))).map((x) => {
        const mine = all && all.to === x.a;
        const tap = () => (!waits ? sendEverything(x) : mine ? retryEverything() : toast(S.assistants.find((o) => o.a === all.to).name + ': One is still on its way.'));
        return [
          row({ title: fmt('Send report to %1$s', x.name), sub: (mine && all.line) || '', onclick: tap, id: 'send-everything-' + x.a }),
          waits && mine ? row({ title: 'Don’t send it', onclick: dropEverything, warn: true, id: 'drop-everything' }) : null,
        ];
      }),
      row({ title: 'Report on GitHub', value: 'Public', onclick: () => openUrl(S.sourceUrl + '/issues') })),
  ]);
}

async function testInsert() {
  const r = await attempt(null, () => api('testInsert', S.appName + ' inserted this.'));
  if (r) toast(r.how === 'copied' ? r.say || 'Copied instead' : '✓ Inserted');
}

// ------------------------------------------------------------------ data

function pageData(root) {
  explained(root, 'Data', ['Kept audio can be written down again, saved as a file or given to an assistant. Deleting it leaves the texts.', 'An export holds your settings, templates and words, for another computer or your phone. It has no keys, assistants or history.']);
  add(root, [
    card('list gap-16',
      prefRow('Keep audio for 7 days', '', 'retainAudio', S.settings.retainAudio),
      row({ title: 'Delete kept audio', onclick: deleteAudio })),
    card('list gap-12',
      row({ title: 'Export settings', onclick: exportSettings }),
      row({ title: 'Import settings', onclick: importSettings }),
      row({ title: 'Privacy', onclick: () => open('privacy') })),
    card('list gap-12', row({ title: 'Delete everything', onclick: deleteLocalData, warn: true })),
  ]);
}

async function deleteAudio() {
  if (!(await confirmDialog({ title: 'Delete all kept audio?', message: 'The texts and costs stay. What isn’t written down yet stays too.', ok: 'Delete', cancel: 'Keep', danger: true }))) return;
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
function pagePrivacy(root) {
  heading(root, fmt('What leaves %1$s', S.computer));
  add(root, S.facts.map((t) => p(t, 'body gap-12')));
}

async function pageActivity(root) {
  explained(root, 'Activity', 'Each recording’s steps: which model did what, how long it took, what failed.');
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

// ------------------------------------------------------------------ models and keys

/** How something works and what about it isn't so, as sentences. */
const sentences = (...parts) => parts.filter(Boolean).map((t) => t[0].toUpperCase() + t.slice(1) + (/[.!?]$/.test(t) ? '' : '.')).join(' ');
const savedLine = () => S.caps.keys.how || 'Saved on ' + S.computer;

function choiceCard(title, text, on, onclick) {
  return h('button', { type: 'button', class: 'card clickable gap-12' + (on ? ' selected' : ' panel'), onclick }, strong(title + (on ? '  ✓' : '')), p(text, 'muted small gap-4'));
}

/** Your own keys, or a cloud. then(): where it goes on. */
function accessCards(setup) {
  const { cloud } = S;
  const keysNext = () => (setup ? (S.cloud.on = false, nextSetupPage()) : (goBack(), S.keys.own || S.keys.soniox || open('key')));
  return [
    choiceCard('Your own keys', 'With your accounts at OpenRouter and, for the best translation, Soniox. The app talks to them directly, and you pay them.', !cloud.on && (!setup || S.onboarded), () => act(() => api('useKeys'), keysNext)),
    choiceCard('Cloud', 'With an invite. No keys to set up: everything runs through the server you were invited to, and counts against your credits.', cloud.on, () => {
      if (!cloud.signedIn) return open(setup ? 'cloud1' : 'cloud');
      return act(() => api('useCloud'), setup ? nextSetupPage : goBack);
    }),
  ];
}

/** The first start asks it; later it is under Models and keys. */
function pageMode(root) {
  const setup = ui.page === 'access1';
  if (setup) steps(root, false);
  heading(root, setup ? 'How do you want to use it?' : 'Access', setup ? 'You can change this later in Settings.' : '');
  add(root, accessCards(setup));
}

function pageAccess(root) {
  const { cloud, keys, labels: L } = S;
  explained(root, 'Models and keys', ['Writing down, answering and reading aloud is done by services on the internet. With your own keys you pay them directly; with an invite it runs through a cloud and its credits.', 'The OpenRouter key is enough for everything. The others are optional: Soniox writes down while you talk, tells voices apart and translates at once; Vercel is for MAI; with Anthropic, Claude is paid from your credits there.', cloud.on ? '' : 'How your keys are kept: ' + savedLine() + '.']);
  add(root, [
    card('list gap-16',
      row({ title: 'Access', value: cloud.on ? 'Cloud' : 'Your own keys', onclick: () => open('mode') }),
      cloud.on || cloud.signedIn ? row({ title: 'Cloud account', value: cloud.signedIn ? cloud.name : 'Not signed in', bad: cloud.on && !cloud.signedIn, onclick: () => open('cloud') }) : null),
    label('Models'),
    card('list',
      row({ title: 'Live transcription', value: L.live + (L.liveMissing ? ' · needs a key' : ''), bad: L.liveMissing, onclick: () => open('service') }),
      cloud.on ? null : row({ title: 'If it fails', value: L.backups ? fmt('%1$d in order', L.backups) : 'Off', onclick: () => open('order') }),
      row({ title: 'After recording', value: L.speech, onclick: () => open('models') }),
      row({ title: 'Built-in assistant', value: L.refineModel, onclick: () => open('refineModel') }),
      row({ title: 'Reading aloud', value: L.voice, onclick: () => open('voices') })),
  ]);
  if (cloud.on) return;
  const key = (title, has, page) => row({ title, value: has ? 'Saved' : 'Not set', onclick: () => open(page) });
  add(root, [
    label('Keys'),
    card('list', key('OpenRouter', keys.own, 'key'), key('Soniox', keys.soniox, 'soniox'), key('Vercel', keys.vercel, 'vercel'), key('Anthropic', keys.anthropic, 'anthropic')),
    S.caps.keys.why ? p(S.caps.keys.why, 'muted small gap-8') : null,
  ]);
}

/** What turns speech into text while you talk. */
function pageService(root) {
  explained(root, 'Live transcription', ['Writes while you talk. A change counts from the next recording on. Prices are about what an hour of speech costs.', S.cloud.on ? '' : 'Soniox tells voices and languages apart, ElevenLabs Scribe languages, and both translate. Inworld and MAI only write: while you translate, Soniox or ElevenLabs writes instead. MAI at pauses needs no lasting connection, which helps where yours often drops. It shows your words whenever you pause, not word by word. While the computer’s sound is on, Soniox or ElevenLabs writes in its place too, as it can’t tell voices apart.']);
  add(root, card('list gap-16', S.services.map((s) => row({ title: (s.on ? '✓  ' : '') + s.title, value: [s.cost, s.needs && 'needs a key'].filter(Boolean).join(' · '), onclick: () => (s.needs ? open(s.needs, { picked: { method: 'setLiveService', id: s.id } }) : act(() => api('setLiveService', s.id))), picks: !s.needs }))));
}

/** Who takes over when that one doesn't work, in order. */
function pageOrder(root) {
  explained(root, 'If it fails', 'The next one takes over by itself, and the recording says so. If all are off, what was missed is written down after you stop. Inworld, ElevenLabs and MAI at pauses all run on your OpenRouter key: when its credit is used up, none of them works.');
  const others = S.services.filter((s) => !s.on).sort((a, b) => a.place - b.place), can = others.filter((s) => !s.needs);
  add(root, card('list gap-16',
    can.map((s, i) => row({
      title: i + 1 + '. ' + s.title,
      control: h('div', { class: 'chain' },
        i ? h('button', { class: 'up', title: 'Earlier', 'aria-label': 'Move ' + s.title + ' up', onclick: () => act(() => api('liveBackupUp', s.id)) }, '↑') : null,
        switchEl(s.backup, (on) => act(() => api('setLiveBackup', s.id, on)), s.title)),
    })),
    others.filter((s) => s.needs).map((s) => row({ title: s.title, value: 'needs a key', onclick: () => open(s.needs, { picked: { method: 'setLiveBackup', id: s.id } }) }))));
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
  if (from.host || from.code) add(root, card('tint gap-12', p('What you say and write in this app then goes through ' + from.host + '. Go on only if this link was made for you.' + (S.keys.own ? ' Your own keys stay saved: you can go back to them in Settings → Models and keys.' : '') + (c.signedIn ? ' You are signed in as ' + c.name + ' now.' : ''), 'body')));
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
  explained(root, 'After recording', ['What couldn’t be written down while you talked, for example without internet, is written down from the recording afterwards. This is what does it; also for a whole recording, when you ask for it there.', (S.sonioxAfter ? 'If OpenRouter can’t do it at all, Soniox does, as long as it’s on under “If it fails”. ' : '') + 'What fails is tried again by itself.']);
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
  explained(root, 'Reading aloud', ["With Read aloud on, this voice reads what an assistant answers. Made for English; German works too, other languages aren't tried.", 'The voice models run through OpenRouter' + (S.cloud && S.cloud.on ? '' : ' with your key') + '; what they cost shows on each recording. ' + S.systemVoice + ' works offline and takes over when OpenRouter fails; the app then says so.']);
  const v = await api('voices');
  add(root, card('list gap-12', v.choices.map((c) => row({
    title: (c.id === v.current ? '✓  ' : '') + c.name,
    sub: c.note,
    picks: true,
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
}

function pageRefineModel(root) {
  const direct = S.keys.anthropic;
  const openRouterTab = !direct || ui.refineOpenRouterTab;
  explained(root, 'Built-in assistant', direct
    ? 'With your Anthropic key, it is the Claude model you pick here. If Anthropic fails, it goes through OpenRouter, to the OpenRouter model.'
    : 'It goes through OpenRouter to the model you pick here. Add an Anthropic key under Models and keys to use Claude on your Anthropic credits.');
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
  explained(root, 'Templates', ["Keep texts you write again and again, like an application for an apartment. Then dictate which one you want and what's different this time.", 'Your templates stay on ' + S.computer + '. Only the one you ask for is sent to the AI, together with your dictation.']);
  const all = await api('templates');
  if (!all.length) add(root, p('No templates yet.', 'muted gap-16'));
  else add(root, card('list gap-16', all.map((t) => row({ title: t.name.trim() ? t.name : 'Untitled', sub: t.preview, onclick: () => open('template', { id: t.id }) }))));
  add(root, h('div', { class: 'btns gap-16' }, btn('New template', 'primary', () => open('template', { id: '' }))));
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
  explained(root, 'Names and words', 'Used to spell them right, while you talk and in what the built-in assistant writes.');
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

const NO_SHORTCUT = 'None';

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

async function sendEverything(to) {
  const offer = await attempt(null, () => api('everythingOffer', to.a));
  if (!offer) return;
  if (offer.waiting) return render();
  const picked = await confirmDialog({
    title: fmt('Send report to %1$s?', to.name),
    message: "Always goes along: the network log, and each recent recording's steps without its text. It goes to the address your link names; without a network it waits here and goes by itself." + (offer.stays ? '\n\n' + offer.stays : ''),
    ok: 'Send',
    cancel: 'Cancel',
    checks: [
      
      offer.recording ? { key: 'audio', label: fmt("The recording that couldn't be written down (%1$s)", offer.recording), checked: false } : null,
    ].filter(Boolean),
  });
  if (!picked) return;
  toast('Sending…');
  const r = await attempt(null, () => api('sendEverything', { ...picked, to: to.a }));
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
  explained(root, 'Network log', 'Every request of the last days: when, what, the result, how long, sizes, and the body of error answers. No keys or what you said.');
  add(root, h('div', { class: 'btns gap-8' }, btn('Copy', 'primary', () => act(() => api('copyNetworkLog'), toast))));
  const lines = log.split('\n');
  add(root, h('div', { class: 'mono pre gap-12', style: 'font-size:10px;color:var(--ink);user-select:text;white-space:pre-wrap' }, lines.slice(Math.max(0, lines.length - 400)).reverse().join('\n')));
}

/** The banner on Home and under General when a newer version is out: what's new, and Update (download, check, restart). */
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
