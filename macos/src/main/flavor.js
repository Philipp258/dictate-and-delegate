'use strict';
// Which app this is: Dictate & Delegate, or the beta beside it (its own name, data folder, link
// scheme and update source, no shortcuts of its own). scripts/package.js --beta writes it into the
// packaged package.json; a run from the repo is the beta with DD_FLAVOR=beta.

const pkg = require('../../package.json');

const beta = (pkg.flavor || process.env.DD_FLAVOR) === 'beta';

const name = beta ? 'Dictate & Delegate Beta' : 'Dictate & Delegate';
require('../core/util').setAppName(name);

module.exports = {
  beta,
  name,
  scheme: beta ? 'dictate-delegate-beta' : 'dictate-delegate',
  /** The cloud this build knows without a link; '' when it has none. */
  cloudHost: process.env.DD_CLOUD_HOST || pkg.cloudHost || '',
  bundleId: beta ? 'app.driftdictation.mac.beta' : 'app.driftdictation.mac',
  /** ⌃⇧Space and ⌃⌥⇧Space belong to the app beside it. */
  hotkey: beta ? '' : 'Control+Shift+Space',
  callHotkey: beta ? '' : 'Control+Alt+Shift+Space',
};
