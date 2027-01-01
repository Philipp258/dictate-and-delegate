'use strict';
// End to end in the real app (headless on Linux): a check against a fake GitHub finds a newer
// release and Home shows the update banner; with the same version out, Settings → General → Version
// says it's up to date. Installing (the swap and restart) is unit-tested.
// Run: scripts/e2e.sh update

const assert = require('assert/strict');
const { app } = require('electron');
const { waitFor } = require('../../src/core/util');
const { NAMES } = require('../../src/core/updates');
const { startFakeGithub } = require('../support/fake-github');

function release(version, arch, kind) {
  const tag = 'mac-v' + version;
  return {
    tag_name: tag,
    draft: false,
    prerelease: false,
    body: `Version ${version}: in-app updates.\n\n## Download\n- zip`,
    html_url: 'https://github.com/x/releases/tag/' + tag,
    assets: [
      { name: NAMES[kind](version, arch), browser_download_url: `https://dl.test/${tag}.zip`, size: 1000 },
      { name: 'SHA256SUMS', browser_download_url: `https://dl.test/${tag}/SHA256SUMS`, size: 100 },
    ],
  };
}

module.exports = async function (dd) {
  const gh = await startFakeGithub();
  process.env.DD_GITHUB_API = gh.url;
  try {
    const current = app.getVersion();
    const u = dd.updater;
    gh.releases([release('9.0.0', process.arch, u.kind), release(current, process.arch, u.kind)]);
    const s = await u.check({ manual: true });
    assert.equal(s.available && s.available.version, '9.0.0');
    assert.match(gh.requests[0].agent, /^Dictate-and-Delegate-(mac|windows|linux)\//);
    assert.equal(gh.requests[0].auth, '', 'anonymous: no token');

    // Home shows the banner, with the notes.
    dd.main.open('home');
    await waitFor(() => dd.main.win && dd.main.visible(), 5000, 'the window');
    const { win } = dd.main;
    const text = () => win.webContents.executeJavaScript('document.body.innerText').catch(() => '');
    const banner = (t) => /Update to 9\.0\.0/.test(t) && /Version 9\.0\.0: in-app updates\./.test(t);
    await waitFor(async () => banner(await text()), 15000, 'the update banner on Home, with the notes');

    // The same version out: Version in Settings → General says it's up to date.
    gh.releases([release(current, process.arch, u.kind)]);
    win.webContents.send('navigate', 'general');
    // Found and clicked in one step: the page may render again in between.
    const click = "(() => { const b = document.getElementById('check-updates'); if (!b) return false; b.click(); return true; })()";
    await waitFor(() => win.webContents.executeJavaScript(click).catch(() => false), 10000, 'Settings → General → Version');
    await waitFor(async () => new RegExp(current.replace(/\./g, '\\.') + ' · up to date').test(await text()), 10000, 'up to date');
    assert.equal(u.state().available, null);
    assert.equal(gh.requests.length, 2);
  } finally {
    gh.close();
  }
};
