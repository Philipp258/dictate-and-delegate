package app.driftdictation;

import java.security.MessageDigest;

/**
 * 16 kHz mono 16-bit PCM as FLAC: lossless, so the speech model hears exactly the recording, in
 * about half the bytes of a WAV. On mobile data the upload is most of the wait for the text (22
 * December 2026: 1.9 MB took 17 s). A small encoder of its own (fixed predictors, Rice coding), no
 * dependency; macos/src/core/flac.js is the same one and gives the same bytes.
 */
final class Flac {
  private Flac() {}

  static final int BLOCK = 4096;

  /** Rice partitions up to 2^MAX_PARTITIONS a block, and the largest parameter (15 is the escape). */
  private static final int MAX_PARTITIONS = 5, MAX_RICE = 14, MAX_ORDER = 4;

  /** The samples of a WAV made by AudioFiles (44-byte header) as FLAC. */
  static byte[] fromWav(byte[] wav) {
    return encode(wav, 44, wav.length - 44);
  }

  /** count bytes of little-endian 16-bit samples from offset on; an odd last byte is left out. */
  static byte[] encode(byte[] pcm, int offset, int count) {
    int samples = Math.max(0, count) / 2;
    Bits out = new Bits(samples + 1024);
    for (char c : "fLaC".toCharArray()) out.put(c, 8);
    out.put(0x80, 8); // STREAMINFO, the last metadata block
    out.put(34, 24);
    out.put(BLOCK, 16);
    out.put(BLOCK, 16);
    out.put(0, 24); // Frame sizes: not said.
    out.put(0, 24);
    out.put(AudioFiles.RATE, 20);
    out.put(0, 3); // one channel
    out.put(15, 5); // 16 bits
    out.put(0, 4); // The count's top 4 of 36 bits: an int never needs them.
    out.put(samples >>> 16, 16);
    out.put(samples & 0xffff, 16);
    try {
      MessageDigest md5 = MessageDigest.getInstance("MD5");
      md5.update(pcm, offset, samples * 2);
      for (byte b : md5.digest()) out.put(b & 255, 8);
    } catch (java.security.NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
    int[] block = new int[BLOCK];
    for (int at = 0, frame = 0; at < samples; at += BLOCK, frame++) {
      int n = Math.min(BLOCK, samples - at);
      for (int i = 0, p = offset + at * 2; i < n; i++, p += 2) block[i] = (short) ((pcm[p] & 255) | (pcm[p + 1] << 8));
      frame(out, block, n, frame);
    }
    return out.bytes();
  }

  private static void frame(Bits out, int[] x, int n, int number) {
    int start = out.length();
    out.put(0xfff8, 16); // sync, fixed block size
    out.put(n == BLOCK ? 12 : 7, 4); // 4096, or "16 bits at the end of the header"
    out.put(5, 4); // 16 kHz
    out.put(0, 4); // mono
    out.put(4, 3); // 16 bits
    out.put(0, 1);
    utf8(out, number);
    if (n != BLOCK) out.put(n - 1, 16);
    out.put(crc8(out.data, start, out.length()), 8);
    subframe(out, x, n);
    out.align();
    out.put(crc16(out.data, start, out.length()), 16);
  }

  private static void subframe(Bits out, int[] x, int n) {
    boolean same = true;
    for (int i = 1; same && i < n; i++) same = x[i] == x[0];
    if (same) {
      out.put(0, 8);
      out.put(x[0] & 0xffff, 16);
      return;
    }
    // Every predictor's residual, in full: 5 × 4096 additions, cheaper than guessing.
    int[] best = null;
    int bestOrder = 0;
    Rice bestRice = null;
    int[] r = x;
    for (int order = 0; order <= MAX_ORDER && order < n; order++) {
      if (order > 0) {
        int[] d = new int[n];
        for (int i = order; i < n; i++) d[i] = r[i] - r[i - 1];
        r = d;
      }
      Rice rice = Rice.plan(r, order, n);
      if (bestRice == null || rice.bits + 16L * order < bestRice.bits + 16L * bestOrder) {
        best = r;
        bestOrder = order;
        bestRice = rice;
      }
    }
    if (bestRice.bits + 16L * bestOrder >= 16L * n) {
      out.put(1 << 1, 8); // verbatim: nothing to gain
      for (int i = 0; i < n; i++) out.put(x[i] & 0xffff, 16);
      return;
    }
    out.put((8 | bestOrder) << 1, 8);
    for (int i = 0; i < bestOrder; i++) out.put(x[i] & 0xffff, 16);
    out.put(0, 2); // Rice with 4-bit parameters
    out.put(bestRice.partitions, 4);
    int size = n >> bestRice.partitions;
    for (int p = 0, i = bestOrder; p < 1 << bestRice.partitions; p++) {
      int k = bestRice.k[p];
      out.put(k, 4);
      for (int end = (p + 1) * size; i < end; i++) {
        int u = best[i] << 1 ^ best[i] >> 31;
        out.unary(u >>> k);
        if (k > 0) out.put(u & (1 << k) - 1, k);
      }
    }
  }

  /** How a residual is cut into partitions and each one's Rice parameter, and the bits it takes. */
  private static final class Rice {
    int partitions;
    int[] k;
    long bits = Long.MAX_VALUE;

    static Rice plan(int[] r, int order, int n) {
      Rice best = new Rice();
      for (int p = 0; p <= MAX_PARTITIONS; p++) {
        if ((n & (1 << p) - 1) != 0 || n >> p <= order) break;
        int size = n >> p;
        int[] ks = new int[1 << p];
        long bits = 6;
        for (int q = 0, i = order; q < 1 << p; q++) {
          int end = (q + 1) * size, count = end - i;
          long sum = 0;
          for (int j = i; j < end; j++) sum += (r[j] << 1 ^ r[j] >> 31) & 0xffffffffL;
          int guess = 0;
          while (guess < MAX_RICE && (long) count << guess + 1 < sum) guess++;
          long least = Long.MAX_VALUE;
          for (int k = Math.max(0, guess - 1); k <= Math.min(MAX_RICE, guess + 1); k++) {
            long b = (long) count * (k + 1);
            for (int j = i; j < end; j++) b += (r[j] << 1 ^ r[j] >> 31) >>> k;
            if (b < least) {
              least = b;
              ks[q] = k;
            }
          }
          bits += 4 + least;
          i = end;
        }
        if (bits < best.bits) {
          best.bits = bits;
          best.partitions = p;
          best.k = ks;
        }
      }
      return best;
    }
  }

  /** FLAC's frame number: UTF-8's scheme, up to 31 bits. */
  private static void utf8(Bits out, int v) {
    if (v < 0x80) {
      out.put(v, 8);
      return;
    }
    int more = v < 0x800 ? 1 : v < 0x10000 ? 2 : v < 0x200000 ? 3 : v < 0x4000000 ? 4 : 5;
    out.put(0xff << 7 - more - 1 + 1 & 0xff | v >>> 6 * more, 8);
    for (int i = more - 1; i >= 0; i--) out.put(0x80 | v >>> 6 * i & 0x3f, 8);
  }

  static int crc8(byte[] b, int from, int to) {
    int c = 0;
    for (int i = from; i < to; i++) {
      c ^= b[i] & 255;
      for (int j = 0; j < 8; j++) c = (c & 0x80) != 0 ? (c << 1 ^ 0x07) & 0xff : c << 1;
    }
    return c;
  }

  private static final int[] CRC16 = new int[256];

  static {
    for (int i = 0; i < 256; i++) {
      int c = i << 8;
      for (int j = 0; j < 8; j++) c = (c & 0x8000) != 0 ? (c << 1 ^ 0x8005) & 0xffff : c << 1;
      CRC16[i] = c;
    }
  }

  static int crc16(byte[] b, int from, int to) {
    int c = 0;
    for (int i = from; i < to; i++) c = (c << 8 ^ CRC16[c >>> 8 ^ b[i] & 255]) & 0xffff;
    return c;
  }

  /** Bits, most significant first, into a growing array. */
  private static final class Bits {
    byte[] data;
    private int size, free = 8; // free: bits left in the byte being filled (data[size])

    Bits(int capacity) {
      data = new byte[Math.max(64, capacity)];
    }

    /** The low count bits of v. */
    void put(int v, int count) {
      while (count > 0) {
        if (size == data.length) data = java.util.Arrays.copyOf(data, data.length * 2);
        int take = Math.min(free, count);
        data[size] |= (byte) ((v >>> count - take & (1 << take) - 1) << free - take);
        free -= take;
        count -= take;
        if (free == 0) {
          size++;
          free = 8;
        }
      }
    }

    /** zeros zeros, then a one. */
    void unary(int zeros) {
      for (; zeros > 24; zeros -= 24) put(0, 24);
      put(1, zeros + 1);
    }

    void align() {
      if (free < 8) put(0, free);
    }

    /** Whole bytes so far (after align). */
    int length() {
      return size;
    }

    byte[] bytes() {
      return java.util.Arrays.copyOf(data, size);
    }
  }
}
