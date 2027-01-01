'use strict';
// The app on a real desktop, with made-up recordings: its window, the small window while it records
// over another program, the settings. Pictures of the whole screen in DD_OUT.
const path = require('path');
const { nativeTheme } = require('electron');
const { fakeSoniox, fakeOpenRouter } = require('../support/fake-speech');
const { sleep, waitFor } = require('../../src/core/util');
const { seed, IDS } = require('../support/samples');
const screen = require('./screen');

module.exports = async function screens(dd) {
  const { ctx, hub } = dd, picture = (name) => screen(path.join(process.env.DD_OUT, name + '.png'));
  nativeTheme.themeSource = process.env.DD_UI_MODE || 'light';
  const soniox = await fakeSoniox(), router = await fakeOpenRouter({ chat: () => 'Dear Mr Weber,\n\nthe kitchen tap has been dripping since Monday.\n\nKind regards' });
  Object.assign(process.env, { DD_SONIOX_URL: soniox.url, DD_OPENROUTER_URL: router.url });
  await seed(ctx);
  ctx.emit('notes', '');
  dd.main.open('home');
  await waitFor(() => dd.main.win && dd.main.visible(), 5000, 'the window');
  const { win } = dd.main, go = (code) => win.webContents.executeJavaScript(code + '; null');
  await sleep(2500);
  picture('1-window');
  await go(`showChat(${JSON.stringify(IDS.mail)})`);
  await sleep(800);
  picture('2-recording-kept');
  await go("go('settings')");
  await sleep(800);
  picture('3-settings');
  await go("go('permissions')");
  await sleep(800);
  picture('4-permissions');
  win.close();
  await sleep(800);
  await dd.recorder.press();
  await waitFor(() => soniox.ws && soniox.bytes > 3200, 10000, 'sound at the live service');
  await soniox.say('Could you write to Mr Weber that the kitchen tap ', { stay: true });
  await sleep(800);
  picture('5-small-window');
  await soniox.say('has been dripping since Monday?');
  dd.small.board.act('expand');
  await sleep(1000);
  picture('6-small-window-open');
  await dd.recorder.press();
  await waitFor(() => !hub.now, 15000, 'the end of the recording');
  await sleep(1500);
  picture('7-afterwards');
};
