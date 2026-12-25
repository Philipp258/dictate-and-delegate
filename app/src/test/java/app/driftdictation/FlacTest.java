package app.driftdictation;

import static org.junit.Assert.*;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import org.junit.Test;

/** The FLAC encoder: every sample comes back, and the bytes are the agreed ones (the Mac app's encoder must give the same). */
public class FlacTest {
  private static final String[] VECTORS = {"silence", "noise", "extremes", "one", "three", "speechlike", "quiet-then-loud"};

  private static byte[] file(String name) throws Exception {
    try (InputStream in = FlacTest.class.getResourceAsStream("/flac/" + name)) {
      return in.readAllBytes();
    }
  }

  /** The .flac files were decoded with ffmpeg back to the .pcm ones when they were made. */
  @Test
  public void givesTheAgreedBytes() throws Exception {
    for (String v : VECTORS) {
      byte[] pcm = file(v + ".pcm");
      assertArrayEquals(v, file(v + ".flac"), Flac.encode(pcm, 0, pcm.length));
    }
  }

  @Test
  public void everySampleComesBack() throws Exception {
    java.util.Random random = new java.util.Random(5);
    for (int samples : new int[] {1, 2, 3, 4, 5, 15, 16, 17, 4095, 4096, 4097, 8192, 20_000, 4096 * 130 + 7}) {
      byte[] pcm = new byte[samples * 2];
      int kind = samples % 3;
      for (int i = 0; i < samples; i++) {
        int s = kind == 0 ? random.nextInt(65536) - 32768 : kind == 1 ? (int) (Math.sin(i / 20.0) * 9000 + random.nextGaussian() * 40) : (int) (random.nextGaussian() * 3);
        pcm[2 * i] = (byte) s;
        pcm[2 * i + 1] = (byte) (s >> 8);
      }
      assertArrayEquals(samples + " samples", pcm, decode(Flac.encode(pcm, 0, pcm.length)));
    }
  }

  /** Half an hour goes through a piece at a time, and gives the same bytes. */
  @Test
  public void aFileGivesTheSame() throws Exception {
    java.io.File pcm = java.io.File.createTempFile("sound", ".pcm"), flac = java.io.File.createTempFile("sound", ".flac");
    try {
      byte[] speech = file("speechlike.pcm");
      try (java.io.OutputStream out = new java.io.FileOutputStream(pcm)) {
        for (int n = 0; n < 2_000_000; n += speech.length) out.write(speech);
        out.write(7); // An odd last byte is left out.
      }
      int[] done = {0};
      try (java.io.OutputStream out = new java.io.FileOutputStream(flac)) {
        Flac.encode(pcm, out, n -> done[0] = n);
      }
      byte[] all = java.nio.file.Files.readAllBytes(pcm.toPath());
      assertEquals(all.length / 2, done[0]);
      assertArrayEquals(Flac.encode(all, 0, all.length), java.nio.file.Files.readAllBytes(flac.toPath()));
    } finally {
      pcm.delete();
      flac.delete();
    }
  }

  @Test
  public void takesAWavsSamplesAndLeavesAnOddByteOut() throws Exception {
    byte[] pcm = file("speechlike.pcm");
    assertArrayEquals(Flac.encode(pcm, 0, pcm.length), Flac.fromWav(AudioFiles.wav(pcm)));
    assertArrayEquals(Flac.encode(pcm, 0, 100), Flac.encode(pcm, 0, 101));
    assertTrue(Flac.fromWav(AudioFiles.wav(pcm)).length < pcm.length * 0.7);
  }

  /** A FLAC decoder for what the encoder uses; checks both CRCs and the MD5. */
  private static byte[] decode(byte[] f) throws Exception {
    In in = new In(f);
    assertEquals(0x664c6143, in.get(32));
    assertEquals(0x80, in.get(8));
    assertEquals(34, in.get(24));
    in.get(32);
    in.get(24);
    in.get(24);
    assertEquals(16000, in.get(20));
    assertEquals(0, in.get(3));
    assertEquals(15, in.get(5));
    int total = in.get(4) * 0 + in.get(32);
    byte[] md5 = Arrays.copyOfRange(f, in.at / 8, in.at / 8 + 16);
    in.at += 128;
    byte[] out = new byte[total * 2];
    int at = 0;
    for (int frame = 0; at < total; frame++) {
      int start = in.at / 8;
      assertEquals(0xfff8, in.get(16));
      int size = in.get(4);
      assertEquals(5, in.get(4));
      assertEquals(8, in.get(8));
      int first = in.get(8), number = first, more = 0;
      if (first >= 0x80) {
        while ((first & 0x80 >> more + 1) != 0) more++;
        number = first & 0x3f >> more;
        for (int i = 0; i < more; i++) number = number << 6 | in.get(8) & 0x3f;
      }
      assertEquals(frame, number);
      int n = size == 12 ? 4096 : in.get(16) + 1;
      int end = in.at / 8;
      assertEquals(Flac.crc8(f, start, end), in.get(8));
      int type = in.get(8) >> 1;
      int[] x = new int[n];
      if (type == 0) Arrays.fill(x, (short) in.get(16));
      else if (type == 1) for (int i = 0; i < n; i++) x[i] = (short) in.get(16);
      else {
        int order = type & 7;
        for (int i = 0; i < order; i++) x[i] = (short) in.get(16);
        assertEquals(0, in.get(2));
        int parts = in.get(4), i = order;
        for (int p = 0; p < 1 << parts; p++) {
          int k = in.get(4);
          for (int to = (p + 1) * (n >> parts); i < to; i++) {
            int q = 0;
            while (in.get(1) == 0) q++;
            int u = q << k | (k == 0 ? 0 : in.get(k)), r = u >>> 1 ^ -(u & 1);
            x[i] = switch (order) {
              case 0 -> r;
              case 1 -> r + x[i - 1];
              case 2 -> r + 2 * x[i - 1] - x[i - 2];
              case 3 -> r + 3 * x[i - 1] - 3 * x[i - 2] + x[i - 3];
              default -> r + 4 * x[i - 1] - 6 * x[i - 2] + 4 * x[i - 3] - x[i - 4];
            };
          }
        }
      }
      in.at = in.at + 7 & ~7;
      end = in.at / 8;
      assertEquals(Flac.crc16(f, start, end), in.get(16));
      for (int v : x) {
        out[2 * at] = (byte) v;
        out[2 * at++ + 1] = (byte) (v >> 8);
      }
    }
    assertEquals(f.length, in.at / 8);
    assertArrayEquals(md5, MessageDigest.getInstance("MD5").digest(out));
    return out;
  }

  private static final class In {
    final byte[] b;
    int at;

    In(byte[] b) {
      this.b = b;
    }

    int get(int n) {
      int v = 0;
      for (int i = 0; i < n; i++, at++) v = v << 1 | b[at >> 3] >> 7 - (at & 7) & 1;
      return v;
    }
  }
}
