'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const path = require('node:path');

// In its own process: the name is set once, when the app starts.
const nameOf = (flavor) =>
  execFileSync(process.execPath, ['-e', `require('./src/main/flavor'); const u = require('./src/core/util'); console.log(u.appName())`], {
    cwd: path.join(__dirname, '..'),
    env: { ...process.env, DD_FLAVOR: flavor },
    encoding: 'utf8',
  }).trim();

test('the beta calls itself by its own name in the texts of the core', () => {
  assert.equal(nameOf('beta'), 'Dictate & Delegate Beta');
  assert.equal(nameOf(''), 'Dictate & Delegate');
});
