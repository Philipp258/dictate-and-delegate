'use strict';
// Does an update lose anything, and does the way back? The published version (its app folder, taken
// out of the download) and the new one take turns on the same data folder, with made-up services:
//
//   DD_CLOUD_DIR=<cloud with node_modules> xvfb-run -a node scripts/upgrade.js <old app folder> <new app folder> <report folder> [<folder with saved conversations>]
//
// <app folder>: `npx asar extract <App>/Contents/Resources/app.asar <folder>`, or "." for this code.
// Everything seen in each step is kept as JSON in the report folder. Exit code 1: something differs
// that shouldn't.

const { spawn, execFileSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

const ROOT = path.join(__dirname, '..');
const [oldApp, newApp, out, conversations] = process.argv.slice(2).map((p) => path.resolve(p));
fs.mkdirSync(out, { recursive: true });
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-upgrade-'));
execFileSync('python3', ['scripts/make-test-wav.py', path.join(tmp, 'mic.wav'), '7', 'call'], { cwd: ROOT });
/** Which port the made-up assistant has for each data folder, so several can run at once. */
const PORT = 18763, ports = new Map();
const NOWHERE = '127.0.0.1:9'; // The cloud the new version knows: own keys must never contact it.

/** The apps running now. Each leads a process group with its helper processes, which would outlive it. */
const running = new Set();
const end = (pid) => {
  try {
    process.kill(-pid, 'SIGKILL');
  } catch {
    /* Gone already. */
  }
  running.delete(pid);
};
process.on('exit', () => {
  for (const pid of [...running]) end(pid);
  fs.rmSync(tmp, { recursive: true, force: true, maxRetries: 5 });
});
for (const s of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.on(s, () => process.exit(130));

/** One start of an app on a data folder; what it saw. */
async function run(app, step, data, name) {
  const file = path.join(out, name + '.json');
  fs.rmSync(file, { force: true });
  const port = ports.get(data);
  const child = spawn(require('electron'), ['-r', path.join(ROOT, 'test', 'support', 'die-with-parent.js'), '-r', path.join(ROOT, 'test', 'support', 'watch-network.js'), app, '--no-sandbox'], {
    cwd: ROOT,
    detached: true,
    env: { ...process.env, DD_E2E: path.join(ROOT, 'test', 'e2e', 'upgrade.e2e.js'), DD_STEP: step, DD_REPORT: file, DD_USER_DATA: data, DD_FAKE_MIC: path.join(tmp, 'mic.wav'), DD_LINK_PORT: String(port), DD_CLOUD_HOST: NOWHERE, DD_FLAVOR: '' },
  });
  running.add(child.pid);
  let said = '';
  for (const s of [child.stdout, child.stderr]) s.on('data', (d) => (said += d));
  const timer = setTimeout(() => child.kill('SIGKILL'), 240_000);
  await new Promise((resolve) => child.on('exit', resolve)); // Not "close": helper processes hold the pipes longer.
  clearTimeout(timer);
  end(child.pid);
  if (!fs.existsSync(file) || (step !== 'left' && !/E2E .*: OK/.test(said))) {
    console.log(`${name}: did not run through\n${said.split('\n').filter((l) => l.trim() && !/dbus|GPU|gpu|viz_|sandbox/.test(l)).slice(-40).join('\n')}`);
    process.exit(1);
  }
  console.log('ran', name);
  // Each folder has a port of its own for the assistant; the reports have the same one.
  const text = fs.readFileSync(file, 'utf8').split('127.0.0.1:' + port).join('127.0.0.1:' + PORT);
  fs.writeFileSync(file, text);
  return JSON.parse(text);
}

const copy = (from, name) => {
  const to = path.join(tmp, name);
  fs.cpSync(from, to, { recursive: true, filter: (f) => !/Singleton/.test(f) });
  const port = PORT + ports.size;
  for (const f of fs.readdirSync(to).filter((x) => x.endsWith('.json'))) {
    const file = path.join(to, f), was = fs.readFileSync(file, 'utf8'), now = was.split('127.0.0.1:' + ports.get(from)).join('127.0.0.1:' + port);
    if (now !== was) fs.writeFileSync(file, now);
  }
  ports.set(to, port);
  return to;
};

let bad = 0;
const flat = (v, at = '', into = {}) => {
  if (v && typeof v === 'object' && Object.keys(v).length) for (const [k, x] of Object.entries(v)) flat(x, at ? at + '.' + k : k, into);
  else into[at] = typeof v === 'string' ? v : JSON.stringify(v);
  return into;
};
/** Says every difference; the ones in fine (a RegExp on where) are expected. */
function compare(what, a, b, fine = /^$/) {
  const x = flat(a), y = flat(b);
  const diff = [...new Set([...Object.keys(x), ...Object.keys(y)])].filter((k) => x[k] !== y[k]);
  const wrong = diff.filter((k) => !fine.test(k));
  bad += wrong.length;
  console.log(`${wrong.length ? 'DIFFERS' : 'same   '}  ${what} (${Object.keys(x).length} values${diff.length > wrong.length ? `, ${diff.length - wrong.length} new as intended` : ''})`);
  for (const k of wrong.slice(0, 12)) console.log(`   ${k}\n     before: ${String(x[k]).slice(0, 240)}\n     after:  ${String(y[k]).slice(0, 240)}`);
}
function check(what, ok) {
  if (!ok) bad++;
  console.log(`${ok ? 'yes    ' : 'NO     '}  ${what}`);
}
/** Lines of the pages that only one of the two has: for reading. */
function pages(name, a, b) {
  const lines = [];
  for (const p of new Set([...Object.keys(a.pages), ...Object.keys(b.pages)])) {
    const [x, y] = [a, b].map((r) => String(r.pages[p] || '').split('\n').filter(Boolean));
    for (const l of x) if (!y.includes(l)) lines.push(`${p}: - ${l}`);
    for (const l of y) if (!x.includes(l)) lines.push(`${p}: + ${l}`);
  }
  fs.writeFileSync(path.join(out, name + '.txt'), lines.join('\n') + '\n');
  console.log(`\n${name}: what the pages show differently\n` + lines.map((l) => '   ' + l.slice(0, 300)).join('\n') + '\n');
}
const KEPT = ['notes', 'settings', 'keys', 'link', 'transcripts', 'markdown'];
const kept = (what, a, b) => { for (const k of KEPT) compare(`${what}: ${k}`, a[k], b[k]); };

(async () => {
  // The published version is filled and used; then every line below has a copy of that folder.
  const base = path.join(tmp, 'base');
  ports.set(base, PORT);
  await run(oldApp, 'fill', base, '1-old-filled');
  const cloud = copy(base, 'f'), left = copy(base, 'e');
  if (conversations) for (const f of fs.readdirSync(conversations)) fs.copyFileSync(path.join(conversations, f), path.join(cloud, 'transcripts', f));
  const [[before, usedOld], [after, usedNew], , [inCloud, back, usedBack, again]] = await Promise.all([
    (async () => [await run(oldApp, 'look', copy(base, 'a'), '2-old-opened'), await run(oldApp, 'use', copy(base, 'c'), '4-old-used')])(),
    (async () => [await run(newApp, 'look', copy(base, 'b'), '3-new-opened'), await run(newApp, 'use', copy(base, 'd'), '5-new-used')])(),
    // The app was killed in the middle of a dictation, then updated.
    (async () => [await run(oldApp, 'left', left, '6-old-killed'), await run(newApp, 'retry', left, '7-new-retried')])(),
    // Registering, using the account, leaving it; signed in and in cloud mode at the end. Then back, and forward again.
    (async () => {
      const a = await run(newApp, 'cloud', cloud, '8-new-cloud');
      const b = await run(oldApp, 'look', cloud, '9-old-again');
      const c = await run(oldApp, 'use', copy(cloud, 'g'), '10-old-again-used');
      return [a, b, c, await run(newApp, 'look', cloud, '11-new-again')];
    })(),
  ]);

  kept('after the update', before, after);
  compare('after the update: stored settings, by name', before.prefs, after.prefs);
  // hotkeyProblems: the apps run at once on one display, and only one of them gets the shortcut.
  compare('after the update: state of the app', before.state, after.state, /^(beta|appName|cloud\b.*|keys\.(soniox|own)|hotkeyProblems\b.*)$/);
  compare('after the update: addresses contacted', before.hosts, after.hosts);
  check('own keys stay the way it works', after.state.cloud && after.state.cloud.on === false);

  // The same things done in both: the same requests, byte for byte (but for the recording).
  compare('dictation, Refine, assistant, call: requests', usedOld.requests, usedNew.requests);
  compare('dictation, Refine, assistant, call: what the assistant got', usedOld.said, usedNew.said);
  compare('dictation, Refine, assistant, call: addresses contacted', usedOld.hosts, usedNew.hosts);
  check('a recording left from before the update is written down after it', true); // The step fails otherwise.

  compare('after leaving the account: requests as before', usedOld.requests, inCloud.requests);
  compare('settings file in cloud mode', before.settings, inCloud.settings);

  compare('back: settings', before.settings, back.settings);
  compare('back: keys', inCloud.keys, back.keys);
  compare('back: assistant', before.link, back.link);
  compare('back: notes', inCloud.notes, back.notes);
  check('back: notes from before are all there', before.notes.every((n) => back.notes.some((m) => JSON.stringify(m) === JSON.stringify(n))));
  check(`back: all ${inCloud.transcripts.length} transcripts and conversations are listed`, back.transcripts.length === inCloud.transcripts.length);
  compare('back: addresses contacted', before.hosts, back.hosts);
  compare('back: requests with the own keys', usedOld.requests, usedBack.requests);
  kept('forward again', inCloud, again);
  check('forward again: still signed in', again.state.cloud.signedIn && again.state.cloud.on);
  pages('update', before, after);
  pages('back', before, back);

  console.log(bad ? `\n${bad} things differ that shouldn't` : '\nNothing is lost or changed.');
  process.exit(bad ? 1 : 0);
})();
