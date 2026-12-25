package app.driftdictation;

/**
 * Whether someone is speaking, from the sound itself: 20 ms frames clearly louder than the
 * background, which adapts. The transcript says it too, but half a second to a second late.
 */
final class Vad {
  static final int FRAME = 320;

  private final double[] square = new double[1];
  private int filled;
  private double noise = 0.003;
  /** How loud it was last, 0 to 1, for the level on screen. */
  volatile float level;

  interface Heard {
    void frame(boolean voice);
  }

  /** 16-bit little-endian mono sound, any length; heard is told of each full 20 ms. */
  void add(byte[] pcm, int length, Heard heard) {
    for (int i = 0; i + 1 < length; i += 2) {
      double v = (short) ((pcm[i] & 0xff) | pcm[i + 1] << 8) / 32768.0;
      square[0] += v * v;
      if (++filled < FRAME) continue;
      double rms = Math.sqrt(square[0] / FRAME);
      square[0] = 0;
      filled = 0;
      heard.frame(voice(rms));
    }
  }

  private boolean voice(double rms) {
    level = (float) Math.min(1, rms * 8);
    if (rms < 1e-4) return false; // Digital silence (muted) says nothing about the room.
    if (rms < noise) noise = Math.max(0.0005, 0.9 * noise + 0.1 * rms);
    else noise = Math.min(noise * 1.01, 0.05);
    return rms > Math.max(2.5 * noise, 0.006);
  }
}
