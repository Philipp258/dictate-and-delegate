package app.driftdictation;

import static org.junit.Assert.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONObject;
import org.junit.Test;

/** Speech goes as FLAC; a host that refuses it gets the same audio as WAV at once. */
public class SpeechFormatTest {
  static final class Host implements AutoCloseable {
    final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    final List<JSONObject> got = Collections.synchronizedList(new ArrayList<>());

    Host(java.util.function.Function<String, Object[]> answer) throws IOException {
      Thread t =
          new Thread(
              () -> {
                while (!socket.isClosed())
                  try (Socket s = socket.accept()) {
                    InputStream in = s.getInputStream();
                    ByteArrayOutputStream head = new ByteArrayOutputStream();
                    while (!head.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
                      int b = in.read();
                      if (b < 0) throw new IOException("closed");
                      head.write(b);
                    }
                    int length = 0;
                    for (String l : head.toString(StandardCharsets.ISO_8859_1).split("\r\n")) if (l.toLowerCase().startsWith("content-length:")) length = Integer.parseInt(l.substring(15).trim());
                    JSONObject r = new JSONObject(new String(in.readNBytes(length), StandardCharsets.UTF_8));
                    got.add(r);
                    Object[] a = answer.apply(r.getJSONObject("input_audio").getString("format"));
                    byte[] body = String.valueOf(a[1]).getBytes(StandardCharsets.UTF_8);
                    s.getOutputStream().write(("HTTP/1.1 " + a[0] + " X\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    s.getOutputStream().write(body);
                    s.getOutputStream().flush();
                  } catch (Exception ignored) {
                    /* next, or closed */
                  }
              });
      t.setDaemon(true);
      t.start();
    }

    JSONObject ask(OpenRouter.Control c, boolean flac) throws Exception {
      return OpenRouter.speech("http://127.0.0.1:" + socket.getLocalPort() + "/x", "k", WAV, "a/b", List.of(), c, flac);
    }

    @Override
    public void close() throws IOException {
      socket.close();
    }
  }

  static final byte[] WAV = wav();

  private static byte[] wav() {
    byte[] pcm = new byte[32_000];
    for (int i = 0; i < pcm.length / 2; i++) {
      int v = (int) (8000 * Math.sin(i / 9.0));
      pcm[2 * i] = (byte) v;
      pcm[2 * i + 1] = (byte) (v >> 8);
    }
    return AudioFiles.wav(pcm);
  }

  private static final Object[] OK = {200, "{\"text\":\"hi\"}"};

  @Test
  public void speechGoesAsFlac() throws Exception {
    try (Host h = new Host(f -> OK)) {
      OpenRouter.Control c = new OpenRouter.Control(5000);
      assertEquals("hi", h.ask(c, true).getString("text"));
      assertEquals("flac", c.format);
      assertEquals("", c.formatNote);
      byte[] sent = Base64.getDecoder().decode(h.got.get(0).getJSONObject("input_audio").getString("data"));
      assertEquals("fLaC", new String(sent, 0, 4, StandardCharsets.US_ASCII));
      assertTrue(sent.length < WAV.length);
    }
  }

  @Test
  public void aRefusedFormatIsSentAsWavAtOnce() throws Exception {
    // As HTTP status, and as OpenRouter's 200 with the provider's error inside.
    for (Object[] no : new Object[][] {{400, "{\"error\":{\"code\":400,\"message\":\"only wav\"}}"}, {415, "x"}, {200, "{\"error\":{\"code\":400,\"message\":\"only wav\"}}"}})
      try (Host h = new Host(f -> f.equals("wav") ? OK : no)) {
        OpenRouter.Control c = new OpenRouter.Control(5000);
        assertEquals("hi", h.ask(c, true).getString("text"));
        assertEquals(2, h.got.size());
        assertEquals("wav", c.format);
        assertTrue(c.formatNote, c.formatNote.contains("WAV"));
        assertArrayEquals(WAV, Base64.getDecoder().decode(h.got.get(1).getJSONObject("input_audio").getString("data")));
      }
  }

  @Test
  public void aRefusalThatIsntAboutTheFormatIsSaid() throws Exception {
    try (Host h = new Host(f -> new Object[] {400, "{\"error\":{\"code\":400,\"message\":\"bad audio\"}}"})) {
      try {
        h.ask(new OpenRouter.Control(5000), true);
        fail();
      } catch (OpenRouter.Refused ex) {
        assertTrue(ex.getMessage(), ex.getMessage().contains("bad audio"));
      }
      assertEquals(2, h.got.size());
    }
  }

  /** Not an empty account: it passes once the others are done. */
  @Test
  public void creditSetAsideForOthersIsBusy() throws Exception {
    try (Host h = new Host(f -> new Object[] {402, "{\"error\":{\"code\":402,\"message\":\"x\",\"metadata\":{\"reason\":\"in_flight_budget_exhausted\",\"limit_source\":\"openrouter_in_flight_budget\"}}}"})) {
      try {
        h.ask(new OpenRouter.Control(5000), true);
        fail();
      } catch (OpenRouter.Busy expected) {
        assertTrue(OpenRouter.notRun(expected.status));
        assertTrue(expected.retryAfterMs >= 5000);
      }
    }
  }

  @Test
  public void otherErrorsDontChangeTheFormat() throws Exception {
    try (Host h = new Host(f -> new Object[] {402, "{\"error\":{\"code\":402,\"message\":\"no credit\"}}"})) {
      try {
        h.ask(new OpenRouter.Control(5000), true);
        fail();
      } catch (IOException expected) {
        assertFalse(expected instanceof OpenRouter.Refused);
      }
      assertEquals(1, h.got.size());
    }
  }

  @Test
  public void aModelKnownToRefuseGetsWavStraightAway() throws Exception {
    try (Host h = new Host(f -> OK)) {
      OpenRouter.Control c = new OpenRouter.Control(5000);
      h.ask(c, false);
      assertEquals(1, h.got.size());
      assertEquals("wav", c.format);
    }
  }
}
