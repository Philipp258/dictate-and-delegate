#!/usr/bin/env node
'use strict';
// Removes the local files of a published release, once GitHub holds the same ones:
//   node scripts/after-release.js mac-v2.0.0 [folder…]
// publish.sh runs it at its end. It looks in dist/ and in the folders named (PACKAGES). Every local file of that
// version is compared with the SHA-256 GitHub reports for it; where it reports none (it can take a while after
// publishing), the file is downloaded again and compared. One that differs, or a release that can't be read
// or lacks a file it should have: nothing is removed and it ends with an error. A file that was never
// meant for GitHub (the .aab for Google Play) stays, and is named.

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { execFileSync } = require('child_process');

const sha256 = (file) => {
  const hash = crypto.createHash('sha256'), fd = fs.openSync(file, 'r'), part = Buffer.alloc(1 << 20);
  try {
    for (let n; (n = fs.readSync(fd, part, 0, part.length, null)) > 0; ) hash.update(part.subarray(0, n));
  } finally { fs.closeSync(fd); }
  return hash.digest('hex');
};

/** What may go and what stays; throws when the release doesn't hold exactly what lies here. fetched(asset): the SHA-256 of what GitHub delivers. */
function plan(release, version, root, folders, fetched) {
  if (release.draft) throw Error('the release is still a draft');
  const online = new Map(release.assets.map((a) => [a.name, a]));
  const own = path.join(root, 'dist', 'desktop-' + version);
  const android = release.tag_name === 'v' + version;
  const places = [android ? path.join(root, 'dist') : own, ...folders];
  const go = [], stay = [], wrong = [];
  for (const folder of folders) if (!fs.existsSync(folder)) wrong.push(`${folder} doesn't exist`);
  for (const place of places) {
    if (!fs.existsSync(place)) continue;
    for (const name of fs.readdirSync(place).sort()) {
      const file = path.join(place, name);
      const ours = name.startsWith(`Dictate-and-Delegate-${version}-`) || name.startsWith(`Dictate-and-Delegate-${version}.`) || (place === own && name.startsWith('SHA256SUMS'));
      if (!ours || !fs.lstatSync(file).isFile()) continue;
      const there = online.get(name);
      if (!there && name.endsWith('.aab')) stay.push(file);
      else if (!there) wrong.push(`${file} is not in the release`);
      else if (there.state !== 'uploaded') wrong.push(`${name} isn't fully uploaded`);
      else if ((there.digest ||= 'sha256:' + fetched(there)) !== 'sha256:' + sha256(file)) wrong.push(`${file} differs from the one in the release`);
      else go.push(file);
    }
  }
  if (wrong.length) throw Error(wrong.join('\n  '));
  return { go, stay, own };
}

function remove({ go, own }) {
  let bytes = 0;
  for (const file of go) {
    bytes += fs.statSync(file).size;
    fs.rmSync(file);
  }
  if (fs.existsSync(own) && !fs.readdirSync(own).length) fs.rmdirSync(own);
  return bytes;
}

/** Downloads a file of the release and gives its SHA-256. */
function download(asset, root) {
  console.log(`GitHub gives no checksum for ${asset.name} yet, downloading it to compare`);
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-after-release-'));
  try {
    const file = path.join(dir, 'asset'), fd = fs.openSync(file, 'w');
    try {
      execFileSync('gh', ['api', '-H', 'Accept: application/octet-stream', `repos/{owner}/{repo}/releases/assets/${asset.id}`], { cwd: root, stdio: ['ignore', fd, 'inherit'] });
    } finally { fs.closeSync(fd); }
    return sha256(file);
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
}

/** GitHub's answer; a few tries, since a release just published can take a moment to be found. */
function read(tag, root) {
  for (let left = 3; ; left--) {
    try {
      return JSON.parse(execFileSync('gh', ['api', `repos/{owner}/{repo}/releases/tags/${tag}`], { cwd: root, encoding: 'utf8' }));
    } catch (e) {
      if (!left) throw e;
      console.error(`GitHub didn't give ${tag}, trying again in 10 s`);
      Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 10000);
    }
  }
}

function main([tag, ...folders]) {
  const version = /^(?:mac-)?v(\d+\.\d+\.\d+)$/.exec(tag || '')?.[1];
  if (!version) throw Error('Usage: scripts/after-release.js v<x.y.z>|mac-v<x.y.z> [folder…]');
  const root = path.join(__dirname, '..');
  const release = read(tag, root);
  const what = plan(release, version, root, folders.map((f) => path.resolve(f)), (asset) => download(asset, root));
  const bytes = remove(what);
  console.log(`${tag}: ${what.go.length} local files removed (${Math.round(bytes / 1e6)} MB), GitHub has the same ones.`);
  for (const file of what.stay) console.log(`Stays, it is not on GitHub: ${file}`);
}

module.exports = { plan, remove };
if (require.main === module) {
  try { main(process.argv.slice(2)); } catch (e) {
    console.error(`LOCAL FILES NOT REMOVED (${process.argv[2] || 'no tag'}):\n  ${e.message}`);
    process.exit(1);
  }
}
