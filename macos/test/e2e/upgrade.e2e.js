'use strict';
// One step of scripts/upgrade.sh, which checks an update on real data: the published version fills
// a data folder and is used, the new one opens the same folder. Runs inside either version, so it
// uses only what both have. DD_STEP says what to do, DD_REPORT where to write what was seen.

const assert = require('assert/strict');
const fs = require('fs');
const path = require('path');
const { app } = require('electron');
const { startFake } = require('../support/fakes');
const { fakeLink } = require('../support/fake-link');
const { waitFor, sleep, withTimeout } = require('../../src/core/util');

const core = (name) => require(path.join(app.getAppPath(), 'src', 'core', name));
const report = { version: app.getVersion() };

/** What the user had chosen and written before the update. */
const PREFS = {
  onboarded: true,
  model: 'openai/gpt-4o-transcribe',
  fallbackModel: 'openai/whisper-1',
  refineModel: 'google/gemini-3-pro',
  refineModelName: 'Gemini 3 Pro',
  processingPrompt: 'Keep my words. Short sentences.',
  profileTopics: '["work"]',
  profileWords: '["Lindenhof","Zahnriemen","Quittung"]',
  profileAbout: 'I build an app. Jana is a colleague.',
  templates: JSON.stringify([
    { id: 'a1b2c3d4', name: 'Offer', text: 'Write a short offer.' },
    { id: 'e5f6a7b8', name: 'Übergabe', text: 'List what is handed over.' },
  ]),
  hotkey: 'Control+Shift+D',
  callHotkey: 'Control+Alt+Shift+D',
  insertMethod: 'direct',
  autoInsert: true,
  bubbleOpacity: 80,
  macVoice: 'Samantha',
  hfEndOfTurnPauseMs: 1500,
  hfLive: false,
  hfSounds: false,
  retainAudio: true,
  panelX: 210,
  panelY: 140,
};

module.exports = async function (dd) {
  const { ctx } = dd;
  const step = process.env.DD_STEP;
  const or = await startFake('fake_openrouter.py');
  const link = await fakeLink({ port: Number(process.env.DD_LINK_PORT), answer: (f, s) => { s.say('At ten.', { to: f.id, call: f.call }); s.done(f.id); } });
  link.box = 'box-' + process.env.DD_LINK_PORT + '-' + step; // A mailbox that starts empty.
  process.env.DD_OPENROUTER_URL = or.url + '/api/v1';
  // Which port the made-up OpenRouter has says nothing.
  const same = (text) => String(text).split(or.url).join('http://openrouter');

  const page = async (name) => {
    const win = dd.openMain(name);
    await waitFor(() => !win.webContents.isLoading(), 10000, 'the window');
    await sleep(700);
    return win.webContents.executeJavaScript('document.getElementById("content") ? document.getElementById("content").innerText : document.body.innerText');
  };
  const ask = (method, ...args) => dd.mainWindow().webContents.executeJavaScript(`api(${[method, ...args].map((x) => JSON.stringify(x)).join(', ')})`);

  /** Everything the user would notice, and what is kept. */
  async function look() {
    const pages = {};
    for (const p of ['home', 'settings', 'notes', 'key', 'anthropic', 'models', 'voices', 'refineModel', 'refine', 'templates', 'words', 'aboutyou', 'assistant', 'start', 'hfsettings', 'usage', 'activity']) pages[p] = await page(p);
    const notes = ctx.history.all().map((n) => n.json).sort((a, b) => String(a.id).localeCompare(String(b.id)));
    for (const n of notes.slice(0, 2)) pages['note ' + n.id] = await page('note:' + n.id);
    const all = dd.transcripts().open();
    await waitFor(() => !all.webContents.isLoading(), 10000, 'the transcripts');
    await sleep(700);
    pages.transcripts = await all.webContents.executeJavaScript('document.body.innerText');
    const store = new (core('live-transcript').TranscriptStore)(ctx.files.transcripts);
    const { version, update, telemetry, everything, ...state } = await ask('state');
    Object.assign(report, {
      pages,
      notes,
      state,
      settings: core('settings-file').build(ctx.prefs).prefs,
      prefs: ctx.prefs.all(),
      keys: Object.fromEntries(ctx.vault.names().sort().map((k) => [k, ctx.vault.get(k)])),
      link: { configured: ctx.link.configured(), who: ctx.link.who(), host: ctx.link.host() },
      transcripts: store.list(),
      markdown: store.ids().sort().map((id) => core('live-transcript').toMarkdown(store.load(id))),
    });
  }

  /** The same things in the same order in each version: a dictation, Refine, to the assistant, a call. */
  async function use() {
    const from = global.__sent.length;
    await or.post('/test/script', {
      transcribe: [{ text: 'Book a table for Friday.', cost: 0.001 }, { text: 'What time is the viewing? Over.', cost: 0.001 }],
      decide: [{ refine: 0.1, assistant: 0, template: 'none' }, { turn: 'question' }, { turn: 'question' }],
      text: [{ text: 'Please book a table for Friday.', cost: 0.0003 }],
    });
    const d = dd.dictation();
    await d.start();
    await waitFor(() => d.snapshot().state === 'recording', 10000, 'recording');
    await sleep(2000);
    await d.stop();
    await waitFor(() => d.snapshot().state === 'copied', 20000, 'written down').catch((e) => { throw new Error(e.message + JSON.stringify(d.snapshot())); });
    dd.panelAction('refine');
    await waitFor(() => d.snapshot().session.refined, 15000, 'refined');
    const id = d.snapshot().session.noteId;
    assert.equal(await d.sendNote(id, 'USER'), null);
    await waitFor(() => link.of('said').length === 1, 10000, 'sent');
    dd.panelAction('close');
    dd.startCall();
    await waitFor(() => link.of('said').length === 2, 40000, 'the question of the call');
    await waitFor(async () => (await or.get('/test/requests')).requests.some((r) => r.kind === 'speech'), 20000, 'read aloud');
    await withTimeout(dd.call().end(), 50000, 'the end of the call');
    const tidy = (r) => {
      let body = r.body && same(r.body);
      try {
        const j = JSON.parse(body);
        if (j.input_audio) j.input_audio.data = 'sound'; // The recordings differ by a few frames,
        if (j.state && 'quiet_after_ms' in j.state) j.state.quiet_after_ms = 0; // and so does a measured pause.
        body = j;
      } catch {
        /* Not JSON. */
      }
      return { method: r.method, url: same(r.url), headers: Object.fromEntries(Object.entries(r.headers).sort()), body };
    };
    const sent = global.__sent.slice(from).map(tidy);
    // Jev may be asked once more while a call goes on, depending on timing: each different request once.
    report.requests = [...new Set(sent.map((r) => JSON.stringify(r)))].sort().map((r) => JSON.parse(r));
    report.said = link.of('said').map((f) => ({ from: f.from, text: f.text }));
  }

  try {
    if (step === 'fill') {
      for (const [k, v] of Object.entries(PREFS)) ctx.prefs.set(k, v);
      for (const [k, v] of Object.entries({ openrouterKey: 'sk-or-mine', assemblyaiKey: 'aai-mine', elevenlabsKey: 'el-mine' })) ctx.vault.set(k, v);
      await ctx.connect(link.link);
      await use();
      new (core('live-transcript').TranscriptStore)(ctx.files.transcripts).save({ id: '20261203-140512', startedAt: 1796303112000, endedAt: 1796303200000, recordedMs: 88000, turns: [{ speaker: 'A', text: 'Good morning everybody.', at: 1796303113000 }, { speaker: 'B', text: 'Good morning.', at: 1796303118000 }] });
    }
    // The service came up after the app: no waiting for its next try.
    else await ctx.link.test().catch(() => {});
    if (step === 'use') await use();
    if (step === 'left') {
      await dd.dictation().start();
      await waitFor(() => dd.dictation().snapshot().state === 'recording', 10000, 'recording');
      await sleep(2500);
      fs.writeFileSync(process.env.DD_REPORT, '{}');
      process.kill(process.pid, 'SIGKILL'); // The app is gone in the middle of a dictation.
    }
    if (step === 'retry') {
      assert.ok(dd.dictation().hasSavedRecording(), 'the recording is there');
      await or.post('/test/script', { transcribe: [{ text: 'Said before the update.' }] });
      await dd.dictation().retry();
      await waitFor(() => ctx.history.all().some((n) => JSON.stringify(n.json).includes('Said before the update.')), 20000, 'written down after the update');
    }
    if (step === 'cloud') await cloud();
    if (ctx.link.configured()) await waitFor(() => ctx.link.status().ready, 15000, 'the assistant is connected');
    await look();
    report.hosts = [...new Set(global.__hosts.map((h) => (h.endsWith(':' + new URL(or.url).port) ? 'openrouter' : h.endsWith(':' + process.env.DD_LINK_PORT) ? 'assistant' : h)))].sort();
    await sleep(300);
  } finally {
    or.stop();
    await link.stop();
  }
  fs.writeFileSync(process.env.DD_REPORT, JSON.stringify(report, null, 1));

  /** Registering, using and leaving the account, all inside the window, against the cloud's own code (DD_CLOUD_DIR). */
  async function cloud() {
    const { cloud: start } = await import(path.join(process.env.DD_CLOUD_DIR, 'test', 'help.js'));
    const after = [];
    const server = await start({ after: (f) => after.push(f) });
    const host = server.base.replace(/^https?:\/\//, '');
    const win = dd.openMain('settings');
    await waitFor(() => !win.webContents.isLoading(), 10000, 'the window');
    const js = (code) => win.webContents.executeJavaScript(code);
    const text = () => js('document.body.innerText').catch(() => '');
    const shows = (re) => waitFor(async () => re.test(await text()), 10000, String(re)).catch(async (e) => { throw new Error(e.message + ': ' + (await text()).slice(0, 1500)); });
    const press = async (label) => {
      const find = `[...document.querySelectorAll('button, .clickable')].find((b) => b.offsetParent && !b.disabled && b.innerText.trim().startsWith(${JSON.stringify(label)}))`;
      await waitFor(() => js(`!!${find}`), 8000, 'the button ' + label).catch(async (e) => { throw new Error(e.message + ': ' + (await text()).slice(0, 1500)); });
      await js(`${find}.click()`);
    };
    const type = (id, value) => js(`(() => { const e = document.getElementById('${id}'); e.value = ${JSON.stringify(value)}; e.dispatchEvent(new Event('input', { bubbles: true })); })()`);
    const shot = async (name) => process.env.DD_UI_OUT && (await sleep(500), fs.writeFileSync(path.join(process.env.DD_UI_OUT, `normal-${name}.png`), (await win.webContents.capturePage()).toPNG()));
    const keys = () => ['openrouterKey', 'assemblyaiKey', 'elevenlabsKey', 'linkKey'].map((k) => ctx.vault.get(k));
    const before = keys();
    try {
      await shows(/Cloud or own keys\s+Your own keys/);
      await shot('settings');
      await press('Cloud or own keys');
      await shows(/OpenRouter key\s+Saved on this Mac/);
      await shot('access');
      await press('The cloud, with an invite');
      await shows(/I have an invite/);
      await shot('signup');
      // The whole link, as the invitation has it. Its server is shown, and nothing went there yet.
      const { code } = server.accounts.invite({ amount: 200 });
      const seen = global.__hosts.length;
      await type('cloud-invite', `http://${host}/join#${code}`);
      await shows(new RegExp('Server: ' + host.replace(/\./g, '\\.')));
      assert.equal(await js("document.getElementById('cloud-invite').value"), code);
      assert.ok(!global.__hosts.slice(seen).includes(host), 'nothing was sent');
      await type('cloud-name', 'test person');
      await type('cloud-password', 'a good password');
      await press('Create account');
      await shows(/200 credits left/);
      await shows(/Your own keys stay saved on this Mac/);
      await shot('account');
      assert.deepEqual(keys(), before);
      assert.equal(ctx.cloud.on(), true);

      // Another speech and Refine model there: the choices for the own keys stay.
      await ask('setSpeechModel', 'microsoft/mai-transcribe-2');
      ctx.prefs.set('cloudRefineModel', 'openai/gpt-x');
      const settings = core('settings-file').build(ctx.prefs).prefs;
      assert.deepEqual([settings.model, settings.fallbackModel, settings.refineModel, settings.refineModelName], [PREFS.model, PREFS.fallbackModel, PREFS.refineModel, PREFS.refineModelName]);

      // A dictation now goes there, with the account, and not to OpenRouter.
      const from = global.__sent.length;
      const d = dd.dictation();
      await d.start();
      await waitFor(() => d.snapshot().state === 'recording', 10000, 'recording');
      await sleep(1500);
      await d.stop();
      await waitFor(() => d.snapshot().state === 'copied', 20000, 'written down through the cloud');
      const through = global.__sent.slice(from);
      assert.ok(through.some((r) => r.url.startsWith(`http://${host}/v1/openrouter/`)));
      assert.ok(through.every((r) => !r.url.startsWith(or.url) && !JSON.stringify(r.headers).includes('sk-or-mine')), 'the own key stays here');
      dd.panelAction('close');

      // Signing out: own keys again, at once.
      dd.openMain('access');
      await press('Sign out');
      await waitFor(() => !ctx.cloud.signedIn() && !ctx.cloud.on(), 8000, 'signed out, own keys');
      await shows(/OpenRouter key\s+Saved on this Mac/);
      assert.deepEqual(keys(), before);
      await use();

      // An invitation or sign-in link opens this app with its own scheme.
      const again = await server.accounts.login({ name: 'test person', password: 'a good password', device: 'phone' }, 'x');
      const { json } = await server.call('POST', '/v1/account/link', {}, again.token);
      dd.handleUrl(`dictate-delegate://cloud?host=${encodeURIComponent(host)}&code=${encodeURIComponent(json.code)}`);
      await shows(/Sign in on this Mac\?/);
      assert.equal(ctx.cloud.signedIn(), false);
      await shot('link');
      await js("[...document.querySelectorAll('button')].filter((b) => b.innerText.trim() === 'Sign in').at(-1).click()");
      await waitFor(() => ctx.cloud.on() && ctx.cloud.signedIn(), 8000, 'signed in by the link');
      for (const p of ['home', 'settings', 'key', 'usage']) (await page(p), await shot('cloud-' + p));
      await sleep(500);
      // It is left signed in and in cloud mode: the hardest case for the way back.
    } finally {
      for (const f of after) await f();
    }
  }
};
