'use strict';
// The beta's own beginning in the real app (headless), with the real cloud service
// behind it (its providers are made up): welcome, an invite, the account, what a wrong
// code says, a sign-in link, signing out, own keys, and the pages around it.
// Run: DD_FLAVOR=beta scripts/e2e.sh beta   (needs the service's code in DD_CLOUD_DIR; DD_UI_OUT=<folder> keeps pictures)

const assert = require('assert/strict');
const fs = require('fs');
const path = require('path');
const { nativeTheme } = require('electron');
const { waitFor, sleep } = require('../../src/core/util');

module.exports = async function (dd) {
  const { ctx } = dd;
  const { cloud } = await import(path.join(process.env.DD_CLOUD_DIR || path.join(__dirname, '..', '..', '..', 'cloud'), 'test', 'help.js'));
  const after = [];
  const server = await cloud({ after: (f) => after.push(f) });
  const host = server.base.replace(/^https?:\/\//, '');
  const out = process.env.DD_UI_OUT;
  if (out) fs.mkdirSync(out, { recursive: true });
  try {
    dd.openMain('welcome');
    const win = dd.mainWindow();
    await waitFor(() => !win.webContents.isLoading(), 8000, 'the main window');
    const js = (code) => win.webContents.executeJavaScript(code);
    const text = () => js('document.body.innerText').catch(() => '');
    const shows = (re) =>
      waitFor(async () => re.test(await text()), 8000, String(re)).catch(async (e) => {
        throw new Error(e.message + ': ' + (await text()).slice(0, 900));
      });
    const press = async (label) => {
      const find = `[...document.querySelectorAll('button, .clickable')].find((b) => b.offsetParent && !b.disabled && b.innerText.trim().startsWith(${JSON.stringify(label)}))`;
      await waitFor(() => js(`!!${find}`), 5000, 'the button ' + label).catch(async (e) => {
        throw new Error(e.message + ': ' + (await text()).slice(0, 900));
      });
      await js(`${find}.click()`);
    };
    const type = (id, value) => js(`(() => { const e = document.getElementById('${id}'); e.value = ${JSON.stringify(value)}; e.dispatchEvent(new Event('input', { bubbles: true })); })()`);
    const shot = async (name) => {
      if (!out) return;
      for (const mode of ['light', 'dark']) {
        nativeTheme.themeSource = mode;
        await sleep(350);
        fs.writeFileSync(path.join(out, `beta-${name}-${mode}.png`), (await win.webContents.capturePage()).toPNG());
      }
    };

    // 1. Welcome, then the choice; the invite, first a wrong one.
    await shows(/Talk in two languages/);
    await shot('welcome');
    await press('Get started');
    await shows(/How do you want to use it/);
    await shot('choice');
    await press('The cloud, with an invite');
    await shows(/I have an invite/);
    const needsHost = await js("!!document.getElementById('cloud-host')");
    if (needsHost) await type('cloud-host', host);
    else ctx.prefs.set('cloudHost', host);
    await type('cloud-invite', 'WRONG-CODE');
    await type('cloud-name', 'test person');
    await type('cloud-password', 'a good password');
    await press('Create account');
    await shows(/invite/i);
    await waitFor(async () => !/Creating your account/.test(await text()), 8000, 'the answer');
    assert.equal(ctx.cloud.signedIn(), false);
    await shot('wrong');
    const { code } = server.accounts.invite({ amount: 200 });
    await type('cloud-invite', code);
    await press('Create account');
    await waitFor(() => ctx.cloud.signedIn() && ctx.cloud.on(), 8000, 'signed in');
    assert.equal(ctx.vault.get('cloudToken').length > 10, true);

    await shows(/What leaves your Mac/); // Setup goes on.
    await shot('privacy');
    ctx.prefs.set('onboarded', true);
    win.webContents.reload();
    await sleep(300);
    await waitFor(() => !win.webContents.isLoading(), 8000, 'the window again');
    await shows(/Talk in two/);

    // 2. The account's page: credits, never dollars.
    dd.openMain('access');
    await shows(/200 credits left/);
    assert.doesNotMatch(await text(), /\$/);
    await shot('account');
    for (const page of ['home', 'settings', 'soniox', 'usage', 'models', 'voices', 'refineModel']) {
      dd.openMain(page);
      await sleep(400);
      assert.ok((await text()).length > 40, page);
      assert.doesNotMatch(await text(), /\$\d/, page + ' shows no dollars');
      await shot(page);
    }

    // 3. Signing out ends the token on the server as well.
    const token = ctx.vault.get('cloudToken');
    dd.openMain('access');
    await press('Sign out');
    await waitFor(() => !ctx.cloud.signedIn(), 5000, 'signed out');
    assert.equal((await server.call('GET', '/v1/account', null, token)).status, 401);
    dd.openMain('access');
    await shows(/Signed out of the cloud/);
    assert.doesNotMatch(await text(), /Signed in as/);
    assert.equal(await js("!!document.getElementById('cloud-password')"), true);
    await shot('signedout');

    // 4. A link signs in again, after asking.
    const again = await server.accounts.login({ name: 'test person', password: 'a good password', device: 'phone' }, 'x');
    const link = await server.call('POST', '/v1/account/link', {}, again.token);
    dd.handleUrl(`dictate-delegate-beta://cloud?host=${encodeURIComponent(host)}&code=${encodeURIComponent(link.json.code)}`);
    await shows(/Sign in on this Mac\?/);
    assert.equal(ctx.cloud.signedIn(), false);
    await shot('link');
    await js("[...document.querySelectorAll('button')].filter((b) => b.innerText.trim() === 'Sign in').at(-1).click()");
    await waitFor(() => ctx.cloud.signedIn(), 8000, 'signed in by the link');

    // 5. Own keys: the cloud isn't used any more.
    dd.openMain('access');
    await press('Use my own keys');
    await waitFor(() => !ctx.cloud.on(), 5000, 'own keys');
    await shows(/OpenRouter key/);
    await shot('keys');
  } finally {
    for (const f of after) await f();
  }
};
