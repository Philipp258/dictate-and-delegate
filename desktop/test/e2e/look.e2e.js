'use strict';
// Every page of the app's window and the small window in its states, with made-up recordings, as
// pictures: DD_UI_OUT (folder), DD_UI_MODE (light | dark). Fails on an error in a page.
// Run: scripts/e2e.sh look

const fs = require('fs');
const path = require('path');
const { nativeTheme, BrowserWindow } = require('electron');
const { fakeSoniox, fakeOpenRouter } = require('../support/fake-speech');
const { sleep, waitFor } = require('../../src/core/util');
const { seed, IDS } = require('../support/samples');

module.exports = async function look(dd) {
  const { ctx, hub } = dd, mode = process.env.DD_UI_MODE || 'light', out = process.env.DD_UI_OUT || '/tmp/dd-ui';
  const only = (process.env.DD_UI_ONLY || '').split(',').filter(Boolean);
  fs.mkdirSync(out, { recursive: true });
  nativeTheme.themeSource = mode;
  const wrong = [];
  const soniox = await fakeSoniox(), router = await fakeOpenRouter({ chat: () => 'Dear Mr Weber,\n\nthe kitchen tap has been dripping since Monday. Could someone come by this week? I am at home after five.\n\nKind regards' });
  process.env.DD_SONIOX_URL = soniox.url;
  process.env.DD_OPENROUTER_URL = router.url;
  await seed(ctx);
  ctx.emit('notes', '');

  const shot = async (win, name) => {
    await sleep(180);
    const image = await win.webContents.capturePage();
    fs.writeFileSync(path.join(out, `${name}.${mode}.png`), image.toPNG());
  };
  dd.main.open('home');
  await waitFor(() => dd.main.win && dd.main.visible(), 5000, 'the window');
  const { win } = dd.main, js = (code) => win.webContents.executeJavaScript(code);
  for (const w of BrowserWindow.getAllWindows())
    w.webContents.on('console-message', (e) => ['error', 'warning'].includes(e.level) && wrong.push(`${path.basename(w.webContents.getURL())}: ${e.message}`));
  win.setSize(1180, 800);
  await sleep(700);
  const want = (name) => !only.length || only.includes(name);
  const page = async (name, code, wait = 250) => {
    if (!want(name)) return;
    await js(code + '; null');
    await sleep(wait);
    await shot(win, name);
  };
  await page('home', "go('home')", 500);
  for (const [name, id] of Object.entries(IDS)) {
    await page('chat-' + name, `showChat(${JSON.stringify(id)})`, 450);
    if (want('chat-' + name + '-2')) {
      const tab = await js("(() => { const t = [...document.querySelectorAll('#chat .cv-tab')].find((x) => x.offsetParent && !x.classList.contains('on')); if (t) t.click(); return !!t; })()");
      if (tab) {
        await sleep(300);
        await shot(win, 'chat-' + name + '-2');
      }
    }
  }
  await page('details', `showChat(${JSON.stringify(IDS.mail)}); open('details', { id: ${JSON.stringify(IDS.mail)} })`, 400);
  for (const p of ['assistants', 'builtin', 'connect', 'settings', 'general', 'speech', 'language', 'words', 'mic', 'send', 'start', 'method', 'permissions', 'data', 'privacy', 'debug', 'access', 'mode', 'cloud', 'key', 'soniox', 'vercel', 'anthropic', 'service', 'order', 'models', 'voices', 'refineModel', 'refine', 'templates', 'about', 'usage', 'activity', 'netlog'])
    await page(p, `go(${JSON.stringify(p)})`, 300);
  await page('explained', "go('access'); setTimeout(() => document.querySelector('.i').click(), 200)", 500);
  for (const p of ['welcome', 'access1', 'key1', 'soniox1', 'allow1', 'try1', 'over1', 'connect1']) await page('setup-' + p, `S.onboarded = false; go(${JSON.stringify(p)})`, 300);

  // ------------------------------------------------ recording, in the small window and in the app's
  if (want('small')) {
    win.close();
    await sleep(300);
    await dd.recorder.press();
    await waitFor(() => soniox.ws && soniox.bytes > 3200, 8000, 'sound at the live service');
    const small = dd.small.win;
    await soniox.say('Could you write to Mr Weber that the kitchen tap ', { stay: true });
    await shot(small, 'small-1-recording');
    await soniox.say('has been dripping since Monday?');
    await soniox.say('Someone could come this week, I am home after five.');
    dd.small.board.act('expand');
    await sleep(300);
    await shot(small, 'small-2-open');
    dd.main.open('chat:' + hub.now.id);
    await sleep(700);
    await shot(win.isDestroyed() ? dd.main.win : win, 'recording-window');
    dd.main.win.close();
    await dd.recorder.press();
    await waitFor(() => !hub.now, 10000, 'the end of the recording');
    await sleep(700);
    await shot(small, 'small-3-stopped');
    for (const [n, a] of [['tab', 'tab'], ['fold', 'expand']]) {
      if (n === 'tab') continue;
      dd.small.board.act(a);
      await sleep(300);
      await shot(small, 'small-4-' + n);
    }
  }
  soniox.close();
  router.close();
  if (wrong.length) throw new Error('in the pages:\n' + [...new Set(wrong)].join('\n'));
};
