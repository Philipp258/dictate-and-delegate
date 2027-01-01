'use strict';
// Builds the app's services once: settings, the vault (secrets.json), the model clients, the links to
// the assistants, recordings, attachments and their sound. Main and the window's API both use this.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { app, nativeImage } = require('electron');

const { useCredits } = require('../core/money');
const { FilePrefs } = require('../core/store');
const openrouter = require('../core/openrouter');
const anthropic = require('../core/anthropic');
const { Profile } = require('../core/profile');
const { Templates } = require('../core/templates');
const { HistoryStore } = require('../core/history-store');
const { Attachments, IMAGE_MAX_WIDTH, IMAGE_MAX_HEIGHT, JPEG_QUALITY } = require('../core/attachments');
const { ScreenRecordings } = require('../core/screen-recordings');
const { AudioArchive } = require('../core/audio-archive');
const { linkTo } = require('./link-to');
const { Cloud } = require('../core/cloud');
const flavor = require('./flavor');
const handsFreeLog = require('../core/handsfree-log');
const netLog = require('../core/net-log');
const scrub = require('../core/scrub');
const telemetryLib = require('../core/telemetry');
const { NetState } = require('../core/net-state');
const { WindowLog, PREF: WINDOW_LOG } = require('../core/window-log');

/**
 * Images as JPEG (what Android stores), at most IMAGE_MAX_WIDTH × IMAGE_MAX_HEIGHT. Electron reads
 * PNG and JPEG itself; HEIC (iPhone photos), GIF, WebP, TIFF and the rest go through macOS's sips.
 */
async function toJpeg(buffer, maxWidth = IMAGE_MAX_WIDTH) {
  let img = nativeImage.createFromBuffer(buffer);
  if (img.isEmpty() && process.platform === 'darwin') img = await throughSips(buffer);
  if (!img || img.isEmpty()) return null;
  const { width, height } = img.getSize();
  const scale = Math.min(1, maxWidth / width, IMAGE_MAX_HEIGHT / height);
  if (scale < 1) img = img.resize({ width: Math.round(width * scale), height: Math.round(height * scale), quality: 'best' });
  return img.toJPEG(JPEG_QUALITY);
}

function throughSips(buffer) {
  const { execFile } = require('child_process');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-img-'));
  const input = path.join(dir, 'in'), output = path.join(dir, 'out.jpg');
  fs.writeFileSync(input, buffer);
  return new Promise((resolve) => {
    execFile('/usr/bin/sips', ['-s', 'format', 'jpeg', input, '--out', output], { timeout: 20_000 }, (err) => {
      let img = null;
      try {
        if (!err) img = nativeImage.createFromBuffer(fs.readFileSync(output));
      } catch {}
      fs.rm(dir, { recursive: true, force: true }, () => {});
      resolve(img);
    });
  });
}

async function createContext({ log: baseLog } = {}) {
  const data = app.getPath('userData');
  fs.mkdirSync(data, { recursive: true });
  const dir = (name) => {
    const d = path.join(data, name);
    fs.mkdirSync(d, { recursive: true });
    return d;
  };
  const files = {
    data,
    prefs: path.join(data, 'prefs.json'),
    notes: dir('notes'),
    audio: dir('audio'),
    attachments: dir('attachments'),
    /** The sound of recordings going on, or not written down to the end yet. */
    recordings: path.join(data, 'recordings'),
    /** Videos of the screen that wait, or are on their way. */
    screens: path.join(data, 'screen-recordings'),
    /** 1.2.0's one recording (core/old-data.js). */
    recording: path.join(data, 'recording.pcm'),
    callSounds: path.join(data, 'call-sounds'),
    callRecordings: path.join(data, 'call-recordings'),
    log: path.join(data, 'app.log'),
    handsFreeLog: path.join(data, 'handsfree.log'),
    netLog: path.join(data, 'network.log'),
    windowLog: path.join(data, 'window.log'),
    telemetry: path.join(data, 'telemetry.jsonl'),
    everything: path.join(data, 'everything'),
    link: path.join(data, 'link.json'),
    transcripts: dir('transcripts'),
    meetingPages: dir('meeting-pages'),
  };

  // The network log (Copy network log): every request, with the network at that moment. Only
  // macOS has route and networksetup; elsewhere (the Linux e2e runs) the network isn't described.
  const netState = process.platform === 'darwin' ? new NetState().start() : null;
  netLog.init(files.netLog, () => (netState ? netState.describe() : ''), { stale: () => netState && netState.stale() });

  /** The app log (Help → Copy log): one line each, trimmed to the last thousand lines. */
  const log = (line) => {
    const text = `${new Date().toISOString()} ${scrub.keys(line)}`;
    if (baseLog) baseLog(text);
    try {
      handsFreeLog.append(files.log, text, 2000, 400_000);
    } catch {
      /* Logging must never break anything. */
    }
  };

  const prefs = new FilePrefs(files.prefs);
  /** What differs between macOS, Windows and Linux (src/platform/index.js). */
  const platform = require('../platform').create({ log });
  await platform.ready();
  const vault = platform.vault(data, { log, onOpened: () => ctx.emit('settings', 'keys') });
  await vault.load();
  /** The account of cloud mode; requests go through it while that is on. */
  const cloud = new Cloud({ prefs, vault, host: flavor.cloudHost, device: os.hostname().replace(/\.local$/, ''), log });
  openrouter.useAccess(() => cloud.access());
  useCredits(() => cloud.on());
  const device = os.hostname().replace(/\.local$/, '');
  const openRouter = new openrouter.OpenRouter({ vault, prefs, version: app.getVersion() });
  const anthropicClient = new anthropic.Anthropic({ vault });
  const profile = new Profile(prefs);
  const templates = new Templates({ prefs });
  const history = new HistoryStore(files.notes, { prefs });
  const attachments = new Attachments({ dir: files.attachments, toJpeg });
  const screens = new ScreenRecordings({ dir: files.screens, log });
  const archive = new AudioArchive({ dir: files.audio, prefs });
  // Times, sizes and failures, for whoever looks after the app. main says later what counts as busy.
  const telemetryState = new FilePrefs(path.join(data, 'telemetry.json')), versionBefore = String(telemetryState.get('version', '') || '');
  const telemetry = telemetryLib.install(
    new telemetryLib.Telemetry({
      file: files.telemetry,
      state: telemetryState,
      prefs,
      link: linkTo(() => ctx, 0),
      network: () => (netState ? netState.describe() : ''),
      os: process.getSystemVersion ? process.getSystemVersion() : '',
      app: app.getVersion(),
      log,
    }),
  );

  const listeners = new Map();
  const ctx = {
    versionBefore, // '' at the very first start.
    files,
    netState,
    log,
    prefs,
    platform,
    vault,
    openRouter,
    cloud,
    flavor,
    anthropic: anthropicClient,
    profile,
    templates,
    history,
    attachments,
    archive,
    screens,
    /** This computer, as an assistant's service and the cloud list it. */
    device,
    /** Set by main.js once there is one (core/hub.js). */
    hub: null,
    telemetry,
    version: app.getVersion(),
    /** The opt-in window log (Settings → Data): what opened windows and took the focus. */
    windowLog: new WindowLog({ file: files.windowLog, enabled: () => prefs.get(WINDOW_LOG, false) === true }),

    /** A tiny event bus between main's parts and the windows ("notes", "settings"…). */
    on(event, fn) {
      if (!listeners.has(event)) listeners.set(event, new Set());
      listeners.get(event).add(fn);
      return () => listeners.get(event).delete(fn);
    },
    emit(event, ...args) {
      for (const fn of listeners.get(event) || []) {
        try {
          fn(...args);
        } catch (e) {
          log(`event ${event}: ${e.message}`);
        }
      }
    },
  };
  cloud.onChange(() => ctx.emit('settings', 'cloud'));
  prefs.onChange((key) => ctx.emit('settings', key));
  return ctx;
}

module.exports = { createContext, toJpeg };
