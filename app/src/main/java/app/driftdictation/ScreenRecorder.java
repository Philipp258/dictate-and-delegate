package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Makes the video of the screen: what is drawn on its surface, as H.264, into a ScreenVideo. No
 * sound: what you say is recorded anyway. It ends by stop(), at the longest or largest the other side
 * takes, or when something fails; what there is by then is kept.
 */
final class ScreenRecorder {
  interface Listener {
    /** The first picture is there. ago: how long ago it was, ms. */
    void began(long ago);

    /** It's over and on the disk, why: "" by stop(""). */
    void over(String why);
  }

  /** Sharp small letters need it where much moves; a screen that stands still takes far less. */
  static final int BITS = 2_000_000;
  private static final int LEAST_BITS = 300_000;
  /** Pictures a second at most. */
  static final int RATE = 10;
  private static final int KEY_EVERY_S = 10;
  /** Small letters stay as they are on a phone; a larger screen is made smaller. */
  static final int SHORT_SIDE = 1080;
  /** Nothing is shown to it for so long: it's none. */
  private static final long FIRST_MS = 8_000;
  /** The MP4 is made beside what it is made from. */
  private static final long SPARE_BYTES = 50_000_000;

  private final ScreenVideo video;
  private final Listener listener;
  private MediaCodec codec;
  private Surface surface;
  private volatile String stop;
  private volatile long firstNs;
  /** The size it has. */
  final int width, height;

  /** wide, high: the screen's. */
  ScreenRecorder(ScreenVideo video, int wide, int high, Listener listener) throws IOException {
    this.video = video;
    this.listener = listener;
    int[] size = size(wide, high);
    MediaFormat f = null;
    for (boolean high264 : new boolean[] {true, false}) {
      f = format(size[0], size[1], high264);
      try {
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        MediaCodecInfo.VideoCapabilities can = codec.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).getVideoCapabilities();
        for (int part = 7; part > 3 && !can.isSizeSupported(size[0], size[1]); part--) size = new int[] {even(size[0] * part / (part + 1f)), even(size[1] * part / (part + 1f))};
        f.setInteger(MediaFormat.KEY_WIDTH, size[0]);
        f.setInteger(MediaFormat.KEY_HEIGHT, size[1]);
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        break;
      } catch (RuntimeException ex) {
        if (codec != null) codec.release();
        codec = null;
        if (!high264) throw new IOException(tr("this phone's video encoder doesn't start (%1$s)", String.valueOf(ex.getMessage())), ex);
      }
    }
    width = size[0];
    height = size[1];
    try {
      surface = codec.createInputSurface();
      codec.start();
    } catch (RuntimeException ex) {
      codec.release();
      if (surface != null) surface.release();
      throw new IOException(tr("this phone's video encoder doesn't start (%1$s)", String.valueOf(ex.getMessage())), ex);
    }
  }

  private static MediaFormat format(int w, int h, boolean high264) {
    MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
    f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    f.setInteger(MediaFormat.KEY_BIT_RATE, BITS);
    f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
    f.setInteger(MediaFormat.KEY_FRAME_RATE, RATE);
    f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, RATE);
    f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_EVERY_S);
    f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); // Their order is their time.
    f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 300_000); // What stands still gets sharp, too.
    if (high264) {
      f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
      f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
    }
    return f;
  }

  static int[] size(int wide, int high) {
    float f = Math.min(1f, SHORT_SIDE / (float) Math.min(wide, high));
    return new int[] {even(wide * f), even(high * f)};
  }

  private static int even(float n) {
    return Math.max(2, Math.round(n / 2) * 2);
  }

  /** Where the screen is to be drawn. */
  Surface surface() {
    return surface;
  }

  /** It doesn't begin after all. */
  void drop() {
    codec.release();
    surface.release();
  }

  void start() {
    new Thread(this::run, "screen-video").start();
  }

  /** So long it has been going on, ms: 0 before its first picture. */
  long ms() {
    return firstNs == 0 ? 0 : Math.max(0, (System.nanoTime() - firstNs) / 1_000_000);
  }

  /** why: "" you ended it. Only the first reason counts. */
  synchronized void stop(String why) {
    if (stop == null) stop = why;
  }

  /** So much is free for a sharp picture; only a longer recording of much that moves has to do with fewer bits. */
  private static final long FREE_BYTES = 30_000_000;

  /** So many bits a second, so that it can go on for as long as it may and still not get too large. */
  static int bits(long bytes, long ms) {
    if (bytes < FREE_BYTES) return BITS;
    long left = Math.max(1_000, ScreenVideo.MAX_MS - ms), room = Math.max(0, ScreenVideo.MAX_BYTES * 95 / 100 - bytes);
    return (int) Math.max(LEAST_BITS, Math.min(BITS, room * 8_000 / left));
  }

  private void run() {
    String why = null;
    long endedNs = 0;
    try (FileOutputStream pictures = new FileOutputStream(video.pictures()); FileOutputStream list = new FileOutputStream(video.list())) {
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      long began = System.nanoTime(), bytes = 0, looked = 0, lastUs = -1, drainUntil = 0;
      int bits = BITS;
      while (true) {
        long now = System.nanoTime();
        if (drainUntil == 0) {
          String end = stop;
          if (end == null && firstNs == 0 && now - began > FIRST_MS * 1_000_000) end = tr("Android gave no picture of the screen");
          if (end == null && ms() >= ScreenVideo.MAX_MS) end = tr("%1$d minutes are the most.", ScreenVideo.MAX_MS / 60_000);
          if (end == null && bytes >= ScreenVideo.MAX_BYTES - 1_000_000) end = tr("%1$d MB are the most.", ScreenVideo.MAX_BYTES / 1_000_000);
          if (end == null && now - looked > 5_000_000_000L) {
            looked = now;
            if (video.list().getParentFile().getUsableSpace() < bytes + SPARE_BYTES) end = tr("The storage is nearly full.");
            int next = bits(bytes, ms());
            if (Math.abs(next - bits) > bits / 10) {
              Bundle b = new Bundle();
              b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bits = next);
              codec.setParameters(b);
            }
          }
          if (end != null) {
            why = end;
            endedNs = now;
            drainUntil = now + 2_000_000_000L;
            codec.signalEndOfInputStream();
          }
        } else if (now > drainUntil) break; // What it has is enough.
        int i = codec.dequeueOutputBuffer(info, 50_000);
        if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) video.format(codec.getOutputFormat());
        if (i < 0) continue;
        boolean last = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
          ByteBuffer out = codec.getOutputBuffer(i);
          byte[] b = new byte[info.size];
          out.position(info.offset);
          out.get(b);
          if (firstNs == 0) {
            long ago = (System.nanoTime() - info.presentationTimeUs * 1000) / 1_000_000;
            if (ago < 0 || ago > 3_000) ago = 0; // Not that clock.
            firstNs = System.nanoTime() - ago * 1_000_000;
            listener.began(ago);
          }
          long us = Math.max(lastUs + 1, info.presentationTimeUs);
          lastUs = us;
          pictures.write(b);
          list.write(ScreenVideo.entry(us, b.length, info.flags));
          bytes += b.length;
        }
        codec.releaseOutputBuffer(i, false);
        if (last) break;
      }
    } catch (Exception | OutOfMemoryError ex) {
      NetLog.event("screen recording: " + ex, "", "", "", "");
      if (why == null) why = tr("It broke off: %1$s", String.valueOf(ex.getMessage()));
    }
    if (endedNs == 0) endedNs = System.nanoTime();
    try {
      codec.release();
    } catch (RuntimeException ignored) {
      /* It had failed. */
    }
    surface.release();
    try {
      video.over(why, firstNs == 0 ? 0 : (endedNs - firstNs) / 1_000_000);
    } catch (IOException ex) { // Its pictures are there: the app's next start finds them.
      NetLog.event("screen recording: its end couldn't be written down: " + ex.getMessage(), "", "", "", "");
    }
    listener.over(why);
  }
}
