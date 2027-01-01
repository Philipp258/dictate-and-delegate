#!/usr/bin/env node
'use strict';
// Builds the app for macOS, Windows and Linux, all on Linux: stages it, wraps it in Electron with
// @electron/packager, and makes the downloads.
//   macOS    signs everything with rcodesign and the one stable self-made certificate, and zips it
//            (symlinks kept, as Electron's frameworks need them); --dmg makes the disk image too
//   Windows  an installer for your user (scripts/windows) and a portable zip
//   Linux    AppImage, deb, rpm and tar.gz (scripts/linux)
//
//   node scripts/package.js [--platform mac,windows,linux] [--arch arm64,x64] [--out <dir>] [--only setup,portable,appimage,deb,rpm,tar]
//   node scripts/package.js --beta --app-version 0.1.0 [--cloud <host>]
//     the test version beside the app (src/main/flavor.js): its own name, bundle ID, icon, data
//     folder and link scheme; its updates come from the cloud it knows.
//   --cloud <host> (or DD_CLOUD_HOST): the cloud this build knows, for both apps. It is never in the
//     code; a build without it asks for the address that comes with an invitation.
//
// Environment: DD_SIGNING_PEM (certificate + key, PEM), RCODESIGN (path to rcodesign).

const fs = require('fs');
const path = require('path');
const { execFileSync } = require('child_process');

const ROOT = path.join(__dirname, '..');
const pkg = require(path.join(ROOT, 'package.json'));

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name);
  return i > 0 ? process.argv[i + 1] : fallback;
}

const BETA = process.argv.includes('--beta');
if (BETA) process.env.DD_FLAVOR = 'beta';
const { name: NAME, bundleId: BUNDLE_ID, scheme: SCHEME } = require('../src/main/flavor');
const VERSION = arg('app-version', pkg.version);
const CLOUD = arg('cloud', process.env.DD_CLOUD_HOST || '');
if (!/^\d+\.\d+\.\d+$/.test(VERSION)) throw new Error('A version is x.y.z, not ' + VERSION);
if (CLOUD && !/^[a-z0-9.-]+(:\d+)?$/i.test(CLOUD)) throw new Error('--cloud is a host name, not ' + CLOUD);
/** For trying: the installer is made in half a minute instead of five, and is larger. */
const QUICK = process.argv.includes('--quick');
const FILE = `Dictate-and-Delegate${BETA ? '-Beta' : ''}-${VERSION}-`;
const KOFFI = { mac: 'darwin_', windows: 'win32_', linux: null };

const platforms = arg('platform', 'mac').split(',');
const only = arg('only', 'setup,portable,appimage,deb,rpm,tar').split(',');
const arches = arg('arch', 'arm64,x64').split(',');
const outDir = path.resolve(arg('out', path.join(ROOT, 'dist')));
const pem = process.env.DD_SIGNING_PEM;
const rcodesign = process.env.RCODESIGN || 'rcodesign';

function run(cmd, args, opts = {}) {
  const out = execFileSync(cmd, args, { stdio: ['ignore', 'pipe', 'inherit'], ...opts });
  return out ? out.toString() : '';
}

function copy(from, to, filter = () => true) {
  fs.cpSync(from, to, { recursive: true, filter, verbatimSymlinks: true });
}

/** The app as it goes into Resources/app.asar: code, assets, production modules only. */
function stage(platform) {
  fs.mkdirSync(path.join(ROOT, 'build'), { recursive: true });
  run('python3', [path.join(__dirname, 'make-icons.py'), path.join(ROOT, 'build'), ...(BETA ? ['--beta'] : [])]);
  const dir = path.join(ROOT, 'build', 'stage');
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
  const { devDependencies, scripts, ...rest } = pkg;
  // productName names the data folder too, so the beta never touches the other app's.
  Object.assign(rest, { productName: NAME, version: VERSION }, BETA ? { name: rest.name + '-beta', flavor: 'beta' } : {}, CLOUD ? { cloudHost: CLOUD } : {},
    // Its .desktop file: by this name a Linux desktop knows it.
    platform === 'linux' ? { desktopName: `app.driftdictation${BETA ? '.beta' : ''}.desktop` } : {});
  fs.writeFileSync(path.join(dir, 'package.json'), JSON.stringify(rest, null, 2));
  copy(path.join(ROOT, 'src'), path.join(dir, 'src'));
  for (const name of ['models.json', 'voice-net.bin', 'voice-net-license.txt']) copy(path.join(ROOT, '..', 'app', 'src', 'main', 'assets', name), path.join(dir, 'assets', name));
  fs.copyFileSync(path.join(ROOT, 'build', platform === 'mac' ? 'icon.png' : 'icon-linux.png'), path.join(dir, 'src', 'renderer', 'icon.png'));
  for (const f of fs.readdirSync(path.join(ROOT, 'build'))) if (f.startsWith('tray')) fs.copyFileSync(path.join(ROOT, 'build', f), path.join(dir, 'src', 'renderer', f));
  // ws is plain JS; koffi (macOS and Windows) only needs its loader and that system's builds.
  copy(path.join(ROOT, 'node_modules', 'ws'), path.join(dir, 'node_modules', 'ws'));
  if (!KOFFI[platform]) return dir;
  const koffi = path.join(ROOT, 'node_modules', 'koffi');
  copy(koffi, path.join(dir, 'node_modules', 'koffi'), (src) => {
    const rel = path.relative(koffi, src);
    if (rel.startsWith('src') || rel.startsWith('vendor') || rel.startsWith('doc')) return false;
    const m = /^build[/\\]koffi[/\\]([^/\\]+)/.exec(rel);
    return !m || m[1].startsWith(KOFFI[platform]);
  });
  return dir;
}

const common = (dir, arch) => ({
  dir,
  out: path.join(ROOT, 'build', 'out'),
  overwrite: true,
  arch,
  name: NAME,
  appVersion: VERSION,
  buildVersion: VERSION,
  appCopyright: 'MIT License, Philipp258',
  electronVersion: require(path.join(ROOT, 'node_modules', 'electron', 'package.json')).version,
  prune: false,
});

async function wrap(dir, arch) {
  const { packager } = require('@electron/packager');
  const [appPath] = await packager({
    ...common(dir, arch),
    platform: 'darwin',
    executableName: NAME,
    appBundleId: BUNDLE_ID,
    helperBundleId: BUNDLE_ID + '.helper',
    appCategoryType: 'public.app-category.productivity',
    icon: path.join(ROOT, 'build', 'icon.icns'),
    asar: { unpack: '**/*.node' },
    osxSign: false,
    darwinDarkModeSupport: true,
    protocols: [{ name: NAME + ' link', schemes: [SCHEME] }],
    extendInfo: {
      LSMinimumSystemVersion: '13.0',
      NSMicrophoneUsageDescription:
        NAME + ' records your voice while you dictate, are in a hands-free call or use the translator, and sends it to the speech model you chose.',
      NSAudioCaptureUsageDescription:
        NAME + ' records what your Mac plays, together with your microphone, while you run a live transcript or the translator.',
      NSHumanReadableCopyright: 'MIT License',
      // Alerts (not banners): notifications with buttons (Insert / Copy) need this.
      NSUserNotificationAlertStyle: 'alert',
    },
  });
  return path.join(appPath, NAME + '.app');
}

/** Every Mach-O in the bundle (koffi's .node files too: arm64 Macs load only signed code). */
function sign(app) {
  if (!pem) throw new Error('DD_SIGNING_PEM is not set');
  const tmp = path.join(ROOT, 'build', 'req');
  fs.mkdirSync(tmp, { recursive: true });
  const { requirement, derOf } = require('./requirement');
  const der = derOf(fs.readFileSync(pem, 'utf8'));
  const crypto = require('crypto');
  const leaf = crypto.createHash('sha1').update(der).digest('hex');
  // The main app: identifier + our certificate. Nested code (helpers, frameworks, dylibs,
  // koffi): our certificate, whatever its identifier.
  const mainReq = path.join(tmp, 'main.bin');
  fs.writeFileSync(mainReq, requirement(BUNDLE_ID, der));
  const nestedReq = path.join(tmp, 'nested.bin');
  fs.writeFileSync(nestedReq, leafOnly(leaf));
  const args = ['sign', '--pem-file', pem, '--code-requirements-file', nestedReq];
  for (const nested of nestedPaths(app)) args.push('--code-requirements-file', `${nested}:${nestedReq}`);
  args.push('--code-requirements-file', `${path.join('Contents', 'MacOS', NAME)}:${mainReq}`);
  args.push(app);
  run(rcodesign, args, { stdio: 'inherit' });
}

/** certificate leaf = H"…", in Apple's binary form. */
function leafOnly(sha1hex) {
  const u32 = (n) => {
    const b = Buffer.alloc(4);
    b.writeInt32BE(n);
    return b;
  };
  const hash = Buffer.from(sha1hex, 'hex');
  const expr = Buffer.concat([u32(4), u32(0), u32(hash.length), hash]);
  return Buffer.concat([u32(0xfade0c00 | 0), u32(12 + expr.length), u32(1), expr]);
}

function nestedPaths(app) {
  const out = [];
  const fw = path.join(app, 'Contents', 'Frameworks');
  for (const f of fs.readdirSync(fw)) out.push(path.join('Contents', 'Frameworks', f));
  return out;
}

/** A zip like `ditto -c -k --keepParent`: symlinks stored as links, modes kept. */
function zip(app, file) {
  run('python3', [path.join(__dirname, 'zip-app.py'), app, file], { stdio: 'inherit' });
}

/** Electron's own texts (context menus, file dialogs) in the languages the app is likely used in; all of them are 40 MB. */
function fewerLocales(folder) {
  const dir = path.join(folder, 'locales');
  for (const f of fs.readdirSync(dir)) if (!/^(en-US|en-GB|de|fr|es|it|nl|pl|pt-BR|pt-PT)\.pak$/.test(f)) fs.rmSync(path.join(dir, f));
}

/** Docker with the tools for installers (scripts/packages/Dockerfile), on these folders. */
function tools(folders, script, ...args) {
  const image = 'dd-package-tools';
  try {
    execFileSync('docker', ['image', 'inspect', image], { stdio: 'ignore' });
  } catch {
    run('docker', ['build', '-q', '-t', image, path.join(__dirname, 'packages')], { stdio: 'inherit' });
  }
  const mounts = Object.entries(folders).flatMap(([at, from]) => ['-v', `${from}:${at}`]);
  run('docker', ['run', '--rm', '--network', 'none', '--cpus', '2', ...mounts, image, 'sh', '-ec', script, 'sh', ...args], { stdio: 'inherit' });
}

async function windows(dir, arch) {
  const { packager } = require('@electron/packager');
  const exe = NAME.replace('&', 'and');
  const [folder] = await packager({
    ...common(dir, arch),
    platform: 'win32',
    executableName: exe,
    icon: path.join(ROOT, 'build', 'icon.ico'),
    asar: { unpack: '**/*.node' },
    win32metadata: { CompanyName: 'Philipp258', FileDescription: NAME, ProductName: NAME, InternalName: exe, OriginalFilename: exe + '.exe' },
  });
  fewerLocales(folder);
  const file = FILE + 'windows-' + arch;
  if (only.includes('portable')) {
    // One folder in it, so that unpacking it anywhere makes no mess.
    run('python3', [path.join(__dirname, 'zip-app.py'), folder, path.join(outDir, file + '-portable.zip'), exe]);
    console.log('built', file + '-portable.zip');
  }
  if (only.includes('setup')) {
    fs.copyFileSync(path.join(ROOT, 'build', 'icon.ico'), path.join(ROOT, 'build', 'out', 'icon.ico'));
    tools(
      { '/app': folder, '/icon': path.join(ROOT, 'build', 'out'), '/nsi': path.join(__dirname, 'windows'), '/out': outDir },
      `makensis -V2 ${QUICK ? '-DQUICK ' : ''}-DVERSION="$1" -DNAME="$2" -DEXE="$3" -DID="$4" -DSCHEME="$5" -DOUT="/out/$6" /nsi/installer.nsi; chown $(stat -c %u:%g /out) "/out/$6"`,
      VERSION, NAME, exe, BETA ? 'app.driftdictation.beta' : 'app.driftdictation', SCHEME, file + '-setup.exe',
    );
    console.log('built', file + '-setup.exe');
  }
}

async function main() {
  fs.mkdirSync(outDir, { recursive: true });
  if (process.argv.includes('--stage-only')) return console.log('staged', stage(platforms[0]));
  for (const platform of platforms) {
    const dir = stage(platform);
    for (const arch of arches) {
      if (platform === 'mac') await mac(dir, arch);
      else if (platform === 'windows') await windows(dir, arch);
      else await require('./linux/make').linux({ dir, arch, common: common(dir, arch), ROOT, NAME, VERSION, SCHEME, BETA, file: FILE + 'linux-' + arch, outDir, only, run, tools, fewerLocales });
    }
  }
  // The unpacked apps are several GB and already in the packages. After a failure they stay, to look at.
  for (const name of ['out', 'stage', 'linux']) fs.rmSync(path.join(ROOT, 'build', name), { recursive: true, force: true });
}

async function mac(dir, arch) {
  const app = await wrap(dir, arch);
  sign(app);
  const name = FILE + 'mac-' + arch;
  zip(app, path.join(outDir, name + '.zip'));
  console.log('built', path.join(outDir, name + '.zip'));
  if (process.argv.includes('--dmg')) {
    run(path.join(__dirname, 'make-dmg.sh'), [app, path.join(outDir, name + '.dmg')], { stdio: 'inherit' });
    console.log('built', path.join(outDir, name + '.dmg'));
  }
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
