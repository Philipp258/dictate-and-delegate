package app.driftdictation;

import static org.junit.Assert.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The connection of a conversation, against a small WebSocket server that breaks when told to. */
public class SpeechLineTest {
  /** What one connection got: its sound as the numbers of the 100 ms pieces, and its texts. */
  static final class Got {
    final List<Integer> pieces = new CopyOnWriteArrayList<>();
    final List<String> texts = new CopyOnWriteArrayList<>();
    volatile OutputStream out;
    volatile Socket socket;

    void say(String text) throws IOException {
      byte[] b = text.getBytes(StandardCharsets.UTF_8);
      synchronized (this) {
        out.write(0x81);
        if (b.length < 126) out.write(b.length);
        else {
          out.write(126);
          out.write(b.length >> 8);
          out.write(b.length);
        }
        out.write(b);
        out.flush();
      }
    }
  }

  /** A WebSocket server for one test; refuse: the HTTP answer instead of a connection. */
  static final class Server {
    final ServerSocket socket = new ServerSocket(0);
    final List<Got> connections = new CopyOnWriteArrayList<>();
    volatile String refuse;
    volatile boolean silent;

    Server() throws IOException {
      Thread t = new Thread(this::accept);
      t.setDaemon(true);
      t.start();
    }

    int port() {
      return socket.getLocalPort();
    }

    void close() throws IOException {
      socket.close();
      for (Got g : connections) if (g.socket != null) g.socket.close();
    }

    Got connection(int n) throws Exception {
      return connection(n, true);
    }

    /** hello: wait for its first message, which Scribe has none of. */
    Got connection(int n, boolean hello) throws Exception {
      until("connection " + n, () -> connections.size() >= n);
      Got g = connections.get(n - 1);
      if (hello) until("hello " + n, () -> !g.texts.isEmpty());
      return g;
    }

    private void accept() {
      while (!socket.isClosed())
        try {
          Socket c = socket.accept();
          InputStream in = c.getInputStream();
          StringBuilder head = new StringBuilder();
          while (!head.toString().endsWith("\r\n\r\n")) head.append((char) in.read());
          if (refuse != null) {
            c.getOutputStream().write((refuse).getBytes(StandardCharsets.UTF_8));
            c.close();
            continue;
          }
          String key = head.toString().replaceAll("(?s).*Sec-WebSocket-Key: ([^\r]+).*", "$1");
          Got g = new Got();
          g.socket = c;
          g.out = c.getOutputStream();
          g.out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + WebSocket.expectedAccept(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
          g.out.flush();
          connections.add(g);
          Thread r = new Thread(() -> read(g, in));
          r.setDaemon(true);
          r.start();
        } catch (IOException closed) {
          if (socket.isClosed()) return;
        }
    }

    private void read(Got g, InputStream in) {
      try {
        while (true) {
          int op = in.read() & 15, n = in.read();
          if (n < 0) return;
          n &= 127;
          if (n == 126) n = in.read() << 8 | in.read();
          byte[] mask = in.readNBytes(4), b = in.readNBytes(n);
          for (int i = 0; i < b.length; i++) b[i] ^= mask[i % 4];
          if (silent) continue;
          if (op == 2) g.pieces.add((b[0] & 0xff) | (b[1] & 0xff) << 8);
          else if (op == 1) g.texts.add(new String(b, StandardCharsets.UTF_8));
          else if (op == 9)
            synchronized (g) {
              g.out.write(new byte[] {(byte) 0x8a, 0});
              g.out.flush();
            }
        }
      } catch (IOException ended) {
        /* over */
      }
    }
  }

  private Server server;
  private final long[] retry = SpeechLine.RETRY_MS;
  private SpeechLine line;
  private volatile boolean mai;

  private final List<String> events = new CopyOnWriteArrayList<>();
  private final SpeechLine.Events heard =
      new SpeechLine.Events() {
        public void partial(String text, String lang, String voice, String tr) {
          if (!text.isEmpty()) events.add("partial " + text);
        }

        public void line(LiveSpeech.Line l) {
          events.add("line " + l.text() + " " + l.voice() + " " + l.startMs() + "-" + l.endMs());
        }

        public void moreTranslation(String text, String voice) {}

        public void nothing() {
          events.add("nothing");
        }

        public void state(SpeechLine.State state, String code, String detail) {
          events.add("state " + state + (code.isEmpty() ? "" : " " + code));
        }

        public void back(boolean again) {
          events.add("back " + again);
        }

        public void lost(long fromMs, long toMs) {
          events.add("lost " + fromMs + "-" + toMs);
        }

        public void credits(long left, boolean low) {
          events.add("credits " + left);
        }

        public void drained(boolean complete) {
          events.add("drained " + complete);
        }

        public void log(String line) {}
      };

  private final Map<String, java.math.BigDecimal> used = new java.util.HashMap<>();

  private double used(String service) {
    synchronized (used) {
      return used.getOrDefault(service, java.math.BigDecimal.ZERO).doubleValue();
    }
  }

  @Before
  public void start() throws Exception {
    SpeechLine.RETRY_MS = new long[] {50, 100};
    server = new Server();
    line =
        new SpeechLine(
            new SpeechLine.Service() {
              public LiveSpeech speech() {
                return mai ? new LiveSpeech.Mai() : new LiveSpeech.Soniox("de", "es", 2000);
              }

              public String url() {
                return "ws://127.0.0.1:" + server.port() + "/v1/live";
              }

              public Map<String, String> headers() {
                return Map.of("Authorization", "Bearer x");
              }

              @Override
              public void used(String service, java.math.BigDecimal dollars) {
                assertTrue(dollars.signum() > 0);
                synchronized (used) {
                  used.merge(service, dollars, java.math.BigDecimal::add);
                }
              }
            },
            heard,
            WebSocket::open);
  }

  @After
  public void stop() throws Exception {
    line.close();
    SpeechLine.RETRY_MS = retry;
    SpeechLine.QUIET_MS = 150_000;
    SpeechLine.COUNT_MS = 10_000;
    SpeechLine.PING_MS = 3000;
    SpeechLine.DEAD_MS = 10_000;
    SpeechLine.LAST_WORDS_MS = 3000;
    server.close();
  }

  /** count pieces of 100 ms, each full of its number. */
  private void sound(int from, int count) {
    for (int k = from; k < from + count; k++) {
      byte[] b = new byte[3200];
      for (int i = 0; i < b.length; i += 2) {
        b[i] = (byte) k;
        b[i + 1] = (byte) (k >> 8);
      }
      line.audio(b, b.length);
    }
  }

  static void until(String what, BooleanSupplier ok) throws Exception {
    for (int i = 0; i < 500; i++) {
      if (ok.getAsBoolean()) return;
      Thread.sleep(10);
    }
    fail(what);
  }

  private Got connection(int n) throws Exception {
    return server.connection(n);
  }

  private static String token(String text, boolean fin, int start, int end) {
    return "{\"text\":\"" + text + "\",\"speaker\":\"1\",\"language\":\"de\",\"is_final\":" + fin + ",\"start_ms\":" + start + ",\"end_ms\":" + end + "}";
  }

  private static List<Integer> range(int from, int to) {
    List<Integer> l = new ArrayList<>();
    for (int i = from; i < to; i++) l.add(i);
    return l;
  }

  @Test
  public void aBreakLosesNothingAndRepeatsNothing() throws Exception {
    sound(0, 3); // Said before it's connected.
    line.start();
    Got a = connection(1);
    sound(3, 27);
    until("all there", () -> a.pieces.size() == 30);
    assertEquals(range(0, 30), a.pieces);
    a.say("{\"tokens\":[" + token("Guten Tag.", true, 100, 1900) + "," + "{\"text\":\"<end>\",\"is_final\":true}" + "]}");
    a.say("{\"tokens\":[" + token("Ich", false, 2200, 2400) + "]}");
    until("the unfinished words", () -> events.contains("partial Ich"));
    a.socket.close();
    until("broken", () -> events.contains("state RETRYING offline"));
    sound(30, 10);
    Got b = connection(2);
    sound(40, 5);
    until("kept and new", () -> !b.pieces.isEmpty() && b.pieces.get(b.pieces.size() - 1) == 44);
    assertEquals("from the end of the last finished line on", range(19, 45), b.pieces);
    assertTrue(events.toString(), events.contains("back true"));
    b.say("{\"tokens\":[" + token("Ich komme.", true, 300, 900) + ",{\"text\":\"<end>\",\"is_final\":true}]}");
    until("times go on, the voice is a new one", () -> events.contains("line Ich komme. 2.1 2200-2800"));
    assertTrue(events.contains("line Guten Tag. 1.1 100-1900"));
  }

  /** Its cost is told while it goes on, and once more at the end; what is sent again after a break is billed again. */
  @Test
  public void everyConnectionsCostIsTold() throws Exception {
    mai = true;
    SpeechLine.COUNT_MS = 100;
    line.start();
    Got a = connection(1);
    sound(0, 100);
    until("sent", () -> a.pieces.size() == 100);
    until("told while it's open", () -> Math.abs(used(TalkAccess.MAI) - 10 * 0.54 / 3600) < 1e-7);
    a.socket.close();
    Got b = connection(2);
    sound(100, 50);
    until("sent", () -> !b.pieces.isEmpty() && b.pieces.get(b.pieces.size() - 1) == 149);
    line.close();
    double all = (a.pieces.size() + b.pieces.size()) / 10.0 * 0.54 / 3600;
    assertEquals(all, used(TalkAccess.MAI), 1e-7);
    line.close();
    assertEquals("once", all, used(TalkAccess.MAI), 1e-7);
  }

  @Test
  public void aRefusedConnectionCostsNothing() throws Exception {
    server.refuse = "HTTP/1.1 402 Payment Required\r\nContent-Length: 0\r\n\r\n";
    line.start();
    until("tried", () -> events.stream().anyMatch(e -> e.startsWith("state RETRYING")));
    line.close();
    assertTrue(used.isEmpty());
  }

  @Test
  public void longerAwayThanSoundIsKept() throws Exception {
    line.start();
    Got a = connection(1);
    sound(0, 10);
    until("sent", () -> a.pieces.size() == 10);
    server.refuse = "HTTP/1.1 503 Down\r\nContent-Length: 0\r\n\r\n";
    a.socket.close();
    until("broken", () -> events.contains("state RETRYING offline"));
    sound(10, 1000);
    server.refuse = null;
    Got b = connection(2);
    until("sent", () -> b.pieces.size() == 900);
    assertEquals(110, (int) b.pieces.get(0));
    assertTrue(events.toString(), events.stream().anyMatch(e -> e.startsWith("lost ")));
  }

  @Test
  public void refusedIsNotTriedAgain() throws Exception {
    String body = "{\"error\":{\"code\":\"no_credit\",\"message\":\"Used up\"}}";
    server.refuse = "HTTP/1.1 402 Payment Required\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
    line.start();
    until("refused", () -> events.contains("state REFUSED no_credit"));
    server.refuse = null;
    sound(0, 5);
    Thread.sleep(300);
    assertEquals(0, server.connections.size());
    line.resume();
    Got a = connection(1);
    until("what was said meanwhile", () -> a.pieces.size() == 5);
    a.say("{\"dd\":\"credits\",\"left\":12,\"low\":true}");
    a.say("{\"dd\":\"error\",\"code\":\"cloud_limit\",\"message\":\"Over\"}");
    until("refused in the middle", () -> events.contains("state REFUSED cloud_limit") && events.contains("credits 12"));
  }

  private void hold(String source) {
    String body = "{\"error\":{\"code\":402,\"message\":\"Not enough\",\"metadata\":{\"limit_source\":\"" + source + "\"}}}";
    server.refuse = "HTTP/1.1 402 Payment Required\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
  }

  /** OpenRouter sets credit aside for each connection: a refusal for that passes, and nothing said meanwhile is lost. */
  @Test
  public void creditThatIsSetAsideIsTriedAgain() throws Exception {
    SpeechLine.HELD_MS = new long[] {100};
    hold("openrouter_credits");
    line.start();
    until("held", () -> events.contains("state RETRYING credit_held"));
    sound(0, 5);
    server.refuse = null;
    Got a = connection(1);
    until("what was said meanwhile", () -> a.pieces.size() == 5);
  }

  @Test
  public void aStopDoesntWaitForCreditThatIsSetAside() throws Exception {
    SpeechLine.HELD_MS = new long[] {60_000};
    hold("openrouter_credits");
    line.start();
    until("held", () -> events.contains("state RETRYING credit_held"));
    sound(0, 5);
    line.drain();
    until("the end", () -> events.contains("drained false"));
  }

  @Test
  public void aKeysSpendingLimitIsNotTriedAgain() throws Exception {
    hold("openrouter_key_limit");
    line.start();
    until("refused", () -> events.contains("state REFUSED key_limit"));
  }

  @Test
  public void theLastWordsAreWaitedFor() throws Exception {
    line.start();
    Got a = connection(1);
    sound(0, 5);
    line.audio(new byte[100], 100);
    line.drain();
    until("the end is asked for after the sound", () -> a.texts.size() == 2 && a.pieces.size() == 6);
    assertEquals("", a.texts.get(1));
    a.say("{\"tokens\":[" + token("Bis morgen.", true, 0, 500) + "]}");
    a.say("{\"tokens\":[],\"finished\":true}");
    until("drained", () -> events.contains("drained true"));
    assertTrue(events.stream().anyMatch(e -> e.startsWith("line Bis morgen.")));
    // After a pause: a new connection with only what comes then, and no "it's back".
    line.resume();
    Got b = connection(2);
    sound(100, 3);
    until("only new sound", () -> b.pieces.size() == 3);
    assertEquals(range(100, 103), b.pieces);
    assertFalse(events.toString(), events.toString().contains("back"));
  }

  @Test
  public void hangingUpWhileItIsAwayStillWritesDownWhatWasSaid() throws Exception {
    line.start();
    Got a = connection(1);
    sound(0, 5);
    until("sent", () -> a.pieces.size() == 5);
    server.refuse = "HTTP/1.1 503 Down\r\nContent-Length: 0\r\n\r\n";
    a.socket.close();
    until("broken", () -> events.contains("state RETRYING offline"));
    sound(5, 5);
    line.drain();
    Thread.sleep(200);
    assertFalse(events.toString().contains("drained"));
    server.refuse = null;
    Got b = connection(2);
    until("all of it, then the end", () -> b.pieces.equals(range(0, 10)) && b.texts.size() == 2);
    b.say("{\"tokens\":[],\"finished\":true}");
    until("drained", () -> events.contains("drained true"));
  }

  @Test
  public void aDeadConnectionIsNoticed() throws Exception {
    SpeechLine.PING_MS = 100;
    SpeechLine.DEAD_MS = 600;
    line.start();
    Got a = connection(1);
    Thread.sleep(1500);
    assertEquals("quiet isn't dead", 1, server.connections.size());
    server.silent = true;
    until("a new one", () -> server.connections.size() == 2);
  }

  @Test
  public void whatARefusalMeans() {
    assertNull(SpeechLine.refusal(new IOException("timeout")));
    assertEquals("key_refused", SpeechLine.refusal(new IOException("HTTP 401: no"))[0]);
    assertEquals("too_many_live", SpeechLine.refusal(new IOException("HTTP 429: {\"error\":{\"code\":\"too_many_live\",\"message\":\"x\"}}"))[0]);
    assertEquals("a service's own code is a number", "provider_down", SpeechLine.refusal(new IOException("HTTP 429: {\"error\":{\"code\":429,\"message\":\"x\"}}"))[0]);
  }

  /** 100 ms with its number at the start, loud or quiet. */
  private static byte[] sound(int n, boolean loud) {
    byte[] b = new byte[SpeechLine.CHUNK];
    for (int i = 2; i + 1 < b.length; i += 2) {
      int v = i / 2 % 16 < 8 ? loud ? 6000 : 30 : loud ? -6000 : -30;
      b[i] = (byte) v;
      b[i + 1] = (byte) (v >> 8);
    }
    b[0] = (byte) n;
    b[1] = (byte) (n >> 8);
    return b;
  }

  @Test
  public void disconnectsWhileNobodySpeaksAndComesBackWithTheVoice() throws Exception {
    SpeechLine.QUIET_MS = 5000;
    line.start();
    Got first = server.connection(1);
    for (int i = 0; i < 10; i++) line.audio(sound(i, true), SpeechLine.CHUNK);
    for (int i = 10; i < 80; i++) line.audio(sound(i, false), SpeechLine.CHUNK);
    until("closed", () -> line.state() == SpeechLine.State.CLOSED);
    for (int i = 80; i < 100; i++) line.audio(sound(i, false), SpeechLine.CHUNK);
    Thread.sleep(300);
    assertEquals("quiet sound doesn't connect", 1, server.connections.size());
    line.audio(sound(100, true), SpeechLine.CHUNK);
    Got second = server.connection(2);
    until("the sound before the voice too", () -> second.pieces.contains(100));
    assertEquals(81, (int) second.pieces.get(0));
    assertEquals("nothing twice, nothing missing", 20, second.pieces.size());
    assertTrue("no trouble is told: " + events, events.stream().noneMatch(e -> e.contains("RETRYING") || e.contains("REFUSED")));
    assertTrue(events.contains("back true"));
    assertTrue(first.pieces.contains(79));
  }

  @Test
  public void endedWhileResting() throws Exception {
    SpeechLine.QUIET_MS = 2000;
    line.start();
    server.connection(1);
    for (int i = 0; i < 60; i++) line.audio(sound(i, false), SpeechLine.CHUNK);
    until("closed", () -> line.state() == SpeechLine.State.CLOSED);
    line.drain();
    until("drained", () -> events.contains("drained true"));
    assertEquals(1, server.connections.size());
  }

  /** MAI only finishes its words at its end: it is ended, and a new connection goes on with what was said meanwhile. */
  @Test
  public void finishingByAnotherConnectionLosesNothing() throws Exception {
    mai = true;
    line.start();
    Got a = connection(1);
    sound(0, 20);
    until("sent", () -> a.pieces.size() == 20);
    a.say("{\"type\":\"transcript-partial\",\"text\":\"Send this\"}");
    line.finish();
    until("asked", () -> a.texts.size() == 2);
    line.finish();
    sound(20, 5);
    assertEquals(SpeechLine.State.OPEN, line.state());
    a.say("{\"type\":\"transcript-final\",\"text\":\"Send this.\"}");
    a.say("{\"type\":\"finish\"}");
    until("its words", () -> events.stream().anyMatch(e -> e.startsWith("line Send this. ")) && events.contains("nothing"));
    Got b = connection(2);
    sound(25, 5);
    until("the sound since then", () -> b.pieces.size() == 10);
    assertEquals(range(20, 30), b.pieces);
    assertEquals("the first asked for the end once", 2, a.texts.size());
    assertEquals(range(0, 20), a.pieces);
    assertFalse(events.toString(), events.contains("back true") || events.contains("back false") || events.toString().contains("RETRYING"));
    line.drain();
    until("the end", () -> b.texts.size() == 2);
    b.say("{\"type\":\"finish\"}");
    until("drained", () -> events.contains("drained true"));
  }

  @Test
  public void aBreakWhileFinishingIsHeardAgain() throws Exception {
    mai = true;
    line.start();
    Got a = connection(1);
    sound(0, 20);
    a.say("{\"type\":\"transcript-partial\",\"text\":\"Send this\"}");
    until("sent", () -> a.pieces.size() == 20 && events.contains("partial Send this"));
    line.finish();
    until("asked", () -> a.texts.size() == 2);
    a.socket.close();
    Got b = connection(2);
    until("all of it again", () -> b.pieces.equals(range(0, 20)));
    assertTrue(events.toString(), events.contains("state RETRYING offline"));
  }

  @Test
  public void stoppingWhileFinishingEnds() throws Exception {
    mai = true;
    line.start();
    Got a = connection(1);
    sound(0, 10);
    line.finish();
    until("asked", () -> a.texts.size() == 2);
    line.drain();
    a.say("{\"type\":\"finish\"}");
    until("drained", () -> events.contains("drained true"));
    Thread.sleep(100);
    assertEquals(1, server.connections.size());
  }

  @Test
  public void vercelsCreditIsUsedUp() throws Exception {
    mai = true;
    String body = "{\"error\":{\"message\":\"x\",\"type\":\"insufficient\"}}";
    server.refuse = "HTTP/1.1 402 Payment Required\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
    line.start();
    until("refused, not tried again", () -> events.contains("state REFUSED vercel_no_credit"));
    sound(0, 5);
    line.drain();
    until("left for the recording", () -> events.contains("drained false"));
  }
}
