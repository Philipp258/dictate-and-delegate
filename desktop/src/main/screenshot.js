'use strict';
// One picture of the screen the pointer is on, as PNG, when you click the camera button. Nothing is
// looked at before or after.

const { desktopCapturer, screen, systemPreferences } = require('electron');
const { withTimeout, tr } = require('../core/util');

const MAC = process.platform === 'darwin';
/** On some Linux desktops a question comes first: which screen. */
const ANSWER_MS = process.platform === 'linux' ? 60_000 : 8_000;

/** allow: the system doesn't let the app; its settings are where that changes. */
class NotTaken extends Error {
  constructor(message, allow = false) {
    super(message);
    this.allow = allow;
  }
}

const sources = (thumbnailSize) => withTimeout(desktopCapturer.getSources({ types: ['screen'], thumbnailSize }), ANSWER_MS);

/** macOS gives a picture of the empty desktop to an app it doesn't let record the screen: asked first. */
async function allowed() {
  if (!MAC || systemPreferences.getMediaAccessStatus('screen') === 'granted') return true;
  await sources({ width: 1, height: 1 }).catch(() => {}); // Now macOS asks, and has the app in its list.
  return systemPreferences.getMediaAccessStatus('screen') === 'granted';
}

/** The source that shows this display; null when that can't be told. */
function sourceOf(all, display, displays) {
  const named = all.find((s) => s.display_id && s.display_id === String(display.id));
  if (named) return named;
  if (all.length === 1) return all[0];
  return all.length === displays.length && all.every((s) => !s.display_id) ? all[displays.findIndex((d) => d.id === display.id)] || null : null;
}

async function take() {
  const display = screen.getDisplayNearestPoint(screen.getCursorScreenPoint()), { width, height } = display.size, f = display.scaleFactor || 1;
  let all;
  try {
    all = await sources({ width: Math.round(width * f), height: Math.round(height * f) });
  } catch (e) {
    throw new NotTaken(tr('No screenshot: %1$s', e.message));
  }
  const source = sourceOf(all, display, screen.getAllDisplays());
  if (!source || source.thumbnail.isEmpty()) throw new NotTaken(tr('No screenshot: the system gave no picture of this screen'));
  return source.thumbnail.toPNG();
}

module.exports = { take, allowed, sourceOf, NotTaken };
