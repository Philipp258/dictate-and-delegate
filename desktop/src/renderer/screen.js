'use strict';
// The hidden window that makes a video of the screen (main/screen-recorder.js): no sound, few pictures
// a second, in pieces of a second each.

// window.dd comes from preload.js.

const TYPES = ['video/webm;codecs=vp9', 'video/webm;codecs=vp8', 'video/webm'];
let recorder = null;
/** The pieces go in their order. */
let line = Promise.resolve();

/**
 * The screen's pictures, and the last one again every second while none comes: some systems send one only when something
 * changes, and a still screen is to be as long in the video as it was. first(at): when the first was there, the video's
 * zero; the recorder's own start comes up to seconds later, once it is encoded.
 */
function steady(track, first) {
  const out = new MediaStreamTrackGenerator({ kind: 'video' }), to = out.writable.getWriter(), from = new MediaStreamTrackProcessor({ track }).readable.getReader();
  let last = null, at = 0;
  const give = (frame) => {
    at = performance.now();
    to.write(frame).catch(() => {});
  };
  const again = setInterval(() => last && performance.now() - at > 900 && give(new VideoFrame(last, { timestamp: last.timestamp + Math.round((performance.now() - last.came) * 1000) })), 250);
  (async () => {
    for (;;) {
      const { value, done } = await from.read();
      if (done) break;
      if (last) last.close();
      else first(Date.now());
      last = value;
      last.came = performance.now();
      give(value.clone());
    }
    clearInterval(again);
    if (last) last.close();
    last = null;
  })().catch((e) => dd.send('screen:failed', why(e)));
  return out;
}

const why = (e) => (e && (e.message || e.name)) || String(e);

dd.on('screen:start', async ({ width, frames, bits }) => {
  let stream;
  try {
    stream = await navigator.mediaDevices.getDisplayMedia({ video: { width: { max: width }, height: { max: width }, frameRate: { max: frames } }, audio: false });
    const track = stream.getVideoTracks()[0];
    const type = TYPES.find((t) => MediaRecorder.isTypeSupported(t));
    let at = 0;
    const pictures = steady(track, (x) => (at = x));
    pictures.contentHint = 'text'; // Sharp letters before smooth movement.
    recorder = new MediaRecorder(new MediaStream([pictures]), { mimeType: type, videoBitsPerSecond: bits });
    recorder.onstart = () => {
      const s = track.getSettings();
      dd.send('screen:started', { width: s.width, height: s.height, type, at });
    };
    recorder.ondataavailable = (e) => {
      line = line.then(async () => dd.send('screen:piece', new Uint8Array(await e.data.arrayBuffer()))).catch((x) => dd.send('screen:failed', why(x)));
    };
    recorder.onerror = (e) => dd.send('screen:failed', why(e.error));
    recorder.onstop = () => {
      stream.getTracks().forEach((t) => t.stop());
      line = line.then(() => dd.send('screen:over'));
    };
    // The screen was unplugged, or the system took the permission away: what there is of it stays (onstop follows).
    track.onended = () => recorder.state !== 'inactive' && recorder.stop();
    recorder.start(1000);
    setInterval(() => dd.send('screen:alive'), 2000);
  } catch (e) {
    if (stream) stream.getTracks().forEach((t) => t.stop());
    dd.send('screen:failed', why(e));
  }
});

dd.on('screen:stop', () => {
  if (recorder && recorder.state !== 'inactive') recorder.stop();
  else dd.send('screen:over');
});

dd.send('screen:ready');
