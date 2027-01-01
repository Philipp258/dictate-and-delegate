'use strict';
// The app's services as main/context.js makes them, on a folder of their own and without Electron, for
// tests of what works on ctx (link.js, writer.js, outbox.js).

const fs = require('fs');
const os = require('os');
const path = require('path');
const { MemoryPrefs, MemoryVault } = require('../../src/core/store');
const { OpenRouter } = require('../../src/core/openrouter');
const { Profile } = require('../../src/core/profile');
const { HistoryStore } = require('../../src/core/history-store');
const { Attachments } = require('../../src/core/attachments');
const { ScreenRecordings } = require('../../src/core/screen-recordings');
const { AudioArchive } = require('../../src/core/audio-archive');

/** t: the test, which removes the folder at its end; o: { prefs, vault, dir, transcribe, ...ctx's own }. */
function app(t, { prefs = {}, vault = { openrouterKey: 'k' }, dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-app-')), transcribe = null, ...more } = {}) {
  const heard = [];
  const ctx = {
    files: { data: dir, link: path.join(dir, 'link.json'), screens: path.join(dir, 'screen-recordings') },
    prefs: prefs instanceof MemoryPrefs ? prefs : new MemoryPrefs(prefs),
    vault: vault instanceof MemoryVault ? vault : new MemoryVault(vault),
    version: '9.9.9',
    lines: [],
    log: (line) => ctx.lines.push(line),
    heard,
    emit: (...e) => heard.push(e),
    /** What was said with this event. */
    of: (event) => heard.filter((e) => e[0] === event).map((e) => e[1]),
    ...more,
  };
  ctx.openRouter = new OpenRouter({ vault: ctx.vault, prefs: ctx.prefs, version: ctx.version });
  if (transcribe) ctx.openRouter.transcribe = transcribe;
  ctx.profile = new Profile(ctx.prefs);
  ctx.history = new HistoryStore(path.join(dir, 'notes'), { prefs: ctx.prefs });
  ctx.attachments = new Attachments({ dir: path.join(dir, 'attachments') });
  ctx.screens = new ScreenRecordings({ dir: ctx.files.screens, log: ctx.log });
  ctx.archive = new AudioArchive({ dir: path.join(dir, 'audio'), prefs: ctx.prefs });
  t.after(async () => {
    require('../../src/core/outbox').stop(ctx);
    await require('../../src/core/writer').stop(ctx);
    require('../../src/core/link').stop(ctx);
    fs.rmSync(dir, { recursive: true, force: true });
  });
  return ctx;
}

module.exports = { app };
