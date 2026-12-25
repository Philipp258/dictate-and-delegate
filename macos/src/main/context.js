'use strict';
// Builds the app's services once: settings, the vault (secrets.json), the model clients, the link,
// notes, attachments and audio archive. Main and the settings window's API both use this.

const fs = require('fs');
const path = require('path');
const { app, nativeImage } = require('electron');

const { useCredits } = require('../core/money');
const { tr } = require('../core/util');
const { FilePrefs } = require('../core/store');
const { FileVault } = require('./secrets');
const openrouter = require('../core/openrouter');
const anthropic = require('../core/anthropic');
const textModel = require('../core/text-model');
const jev = require('../core/jev');
const { Profile } = require('../core/profile');
const { Templates } = require('../core/templates');
const { HistoryStore } = require('../core/history-store');
const { Attachments, IMAGE_MAX_WIDTH, IMAGE_MAX_HEIGHT, JPEG_QUALITY } = require('../core/attachments');
const { AudioArchive } = require('../core/audio-archive');
const linkLib = require('../core/link');
const { Cloud } = require('../core/cloud');
const flavor = require('./flavor');
const handsFreeLog = require('../core/handsfree-log');
const netLog = require('../core/net-log');
const telemetryLib = require('../core/telemetry');
const { NetState } = require('../core/net-state');
const { WindowLog, PREF: WINDOW_LOG } = require('../core/window-log');

/**
 * Images as JPEG (what Android stores), at most IMAGE_MAX_WIDTH × IMAGE_MAX_HEIGHT. Electron reads
 * PNG and JPEG itself; HEIC (iPhone photos), GIF, WebP, TIFF and the rest go through macOS's sips.
 */
async function toJpeg(buffer) {
  let img = nativeImage.createFromBuffer(buffer);
  if (img.isEmpty() && process.platform === 'darwin') img = await throughSips(buffer);
  if (!img || img.isEmpty()) return null;
  const { width, height } = img.getSize();
  const scale = Math.min(1, IMAGE_MAX_WIDTH / width, IMAGE_MAX_HEIGHT / height);
  if (scale < 1) img = img.resize({ width: Math.round(width * scale), height: Math.round(height * scale), quality: 'best' });
  return img.toJPEG(JPEG_QUALITY);
}

function throughSips(buffer) {
  const os = require('os');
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

/** The link's key in the vault. */
const LINK_KEY = 'linkKey';
/** Versions before 1.0 kept their assistant here; it's only read to tell that there was one. */
const BEFORE_LINKS = 'chiefId';
/** A link was connected since, or you go on without an assistant: nothing about a new link is said any more. */
const LINK_SETTLED = 'linkSettled';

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
    const text = `${new Date().toISOString()} ${line}`;
    if (baseLog) baseLog(text);
    try {
      handsFreeLog.append(files.log, text, 2000, 400_000);
    } catch {
      /* Logging must never break anything. */
    }
  };

  const prefs = new FilePrefs(files.prefs);
  const vault = new FileVault(data, { log });
  await vault.load();
  /** The account of cloud mode; requests go through it while that is on. */
  const cloud = new Cloud({ prefs, vault, host: flavor.cloudHost, device: require('os').hostname().replace(/\.local$/, ''), log });
  openrouter.useAccess(() => cloud.access());
  useCredits(() => cloud.on());
  const openRouter = new openrouter.OpenRouter({ vault, prefs, version: app.getVersion() });
  const anthropicClient = new anthropic.Anthropic({ vault });
  const profile = new Profile(prefs);
  const templates = new Templates({ prefs });
  const history = new HistoryStore(files.notes);
  const attachments = new Attachments({ dir: files.attachments, toJpeg });
  const archive = new AudioArchive({ dir: files.audio, prefs });
  /** The one way out. Its key is in the vault, everything else it knows in a file of its own. */
  const hello = { version: app.getVersion(), device: require('os').hostname().replace(/\.local$/, '') };
  /** While another key is being saved, the connection there is goes on with its own: the new one never goes to the old address. */
  let keyInUse = null;
  const linkKey = () => (keyInUse === null ? vault.get(LINK_KEY) || '' : keyInUse);
  /** Resolves once the key is on disk; when it can't be, the one from before stays. */
  const saveLinkKey = async (key) => {
    const before = linkKey();
    keyInUse = before;
    try {
      vault.set(LINK_KEY, key);
      await vault.flush();
    } catch (ex) {
      vault.set(LINK_KEY, before);
      throw ex;
    } finally {
      keyInUse = null;
    }
  };
  const link = new linkLib.Link({ state: new FilePrefs(files.link), key: linkKey, newKey: saveLinkKey, hadBefore: () => !!prefs.get(BEFORE_LINKS, '') && prefs.get(LINK_SETTLED, false) !== true, hello, log });
  /** The link being connected, so that a second click doesn't use up the invitation. */
  let connecting = null;
  link.on('status', () => ctx.emit('settings', 'link'));
  // Times, sizes and failures, for whoever looks after the app. main says later what counts as busy.
  const telemetry = telemetryLib.install(
    new telemetryLib.Telemetry({
      file: files.telemetry,
      state: new FilePrefs(path.join(data, 'telemetry.json')),
      prefs,
      link,
      network: () => (netState ? netState.describe() : ''),
      os: process.getSystemVersion ? process.getSystemVersion() : '',
      app: app.getVersion(),
      log,
    }),
  );

  const listeners = new Map();
  const ctx = {
    files,
    netState,
    log,
    prefs,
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
    link,
    /**
     * A link you pasted or opened: looks whether somebody answers there and takes its key, saves the
     * key (the one the service gave instead, if the link was an invitation), then uses it. Throws why not.
     */
    async connect(text) {
      const { address, key } = linkLib.parse(text);
      const what = address + ' ' + key;
      if (connecting && connecting.what === what) return connecting.done;
      const before = connecting && connecting.done.catch(() => {});
      const mine = (connecting = { what });
      mine.done = (async () => {
        await before;
        const welcome = await linkLib.probe({ address, key }, hello);
        await saveLinkKey(welcome.key);
        prefs.set(LINK_SETTLED, true);
        link.use({ address }, welcome);
        link.warm(); // Once with the new key, right away: from then on the invitation opens nothing.
        telemetry.linkChanged();
        ctx.emit('settings', 'link');
        return tr('✓  Connected to %1$s.', link.who());
      })();
      try {
        return await mine.done;
      } finally {
        if (connecting === mine) connecting = null;
      }
    },
    /** You had an assistant before links and go on without one. */
    withoutAssistant() {
      prefs.set(LINK_SETTLED, true);
      ctx.emit('settings', 'link');
    },
    forgetLink() {
      link.forget();
      vault.remove(LINK_KEY);
      telemetry.linkChanged();
      ctx.emit('settings', 'link');
    },
    telemetry,
    version: app.getVersion(),
    /** The opt-in window log (Settings → Data): what opened windows and took the focus. */
    windowLog: new WindowLog({ file: files.windowLog, enabled: () => prefs.get(WINDOW_LOG, false) === true }),

    /** Refine: the text model with the user's prompt, the named template and the note's attachments. */
    refine(text, { template = '', recordingId = '' } = {}) {
      let parts = [];
      try {
        parts = recordingId ? attachments.parts(recordingId) : [];
      } catch (e) {
        log(`refine: attachments not read (${e.message})`);
      }
      return textModel.refine(
        { prefs, vault, openRouter, anthropic: anthropicClient },
        text,
        parts,
        profile.refinePrompt(),
        templates.prompt(template),
        profile.context(),
      );
    },

    /** Jev on a dictation: which template it names. */
    decide(transcript, { templates: names }) {
      return jev.ask(openRouter, transcript, names);
    },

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

module.exports = { createContext, toJpeg, LINK_KEY };
