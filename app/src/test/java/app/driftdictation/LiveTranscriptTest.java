package app.driftdictation;

import static org.junit.Assert.*;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Test;

/**
 * The live transcript (ported from the Mac's live-transcript.test.js): the connection to
 * AssemblyAI, turns with speaker labels, pause and resume, a dropped connection, a refused key, the
 * saved transcripts and their Markdown; and Android's own: a recording the app was closed in.
 */
public class LiveTranscriptTest {
  private final List<AutoCloseable> closing = new ArrayList<>();

  @After
  public void closeAll() throws Exception {
    for (AutoCloseable c : closing) c.close();
  }

  /** A fake AssemblyAI: counts connections, keeps what each got, and sends what the test says. */
  static final class Provider implements AutoCloseable {
    final ServerSocket socket = new ServerSocket(0);
    final AtomicInteger connections = new AtomicInteger();
    final List<String> queries = new CopyOnWriteArrayList<>(), texts = new CopyOnWriteArrayList<>();
    final AtomicLong audio = new AtomicLong();
    volatile boolean refuse;
    private volatile OutputStream out;
    private volatile Socket last;

    Provider() throws Exception {
      Thread t =
          new Thread(
              () -> {
                while (!socket.isClosed())
                  try {
                    Socket c = socket.accept();
                    InputStream in = c.getInputStream();
                    StringBuilder head = new StringBuilder();
                    while (!head.toString().endsWith("\r\n\r\n")) head.append((char) in.read());
                    OutputStream o = c.getOutputStream();
                    if (refuse) {
                      o.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 12\r\n\r\nInvalid key.".getBytes(StandardCharsets.US_ASCII));
                      o.flush();
                      c.close();
                      continue;
                    }
                    queries.add(head.toString().split("\r\n")[0]);
                    String key = head.toString().replaceAll("(?s).*Sec-WebSocket-Key: ([^\r]+).*", "$1");
                    o.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + WebSocket.expectedAccept(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    o.flush();
                    audio.set(0);
                    out = o;
                    last = c;
                    connections.incrementAndGet();
                    Thread reader = new Thread(() -> read(c, in));
                    reader.setDaemon(true);
                    reader.start();
                  } catch (Exception closed) {
                    return;
                  }
              });
      t.setDaemon(true);
      t.start();
    }

    private void read(Socket c, InputStream in) {
      try (c) {
        while (true) {
          int b0 = in.read(), b1 = in.read();
          if (b0 < 0 || b1 < 0) return;
          long n = b1 & 0x7f;
          if (n == 126) n = ((in.read() & 0xff) << 8) | (in.read() & 0xff);
          else if (n == 127) n = java.nio.ByteBuffer.wrap(in.readNBytes(8)).getLong();
          byte[] mask = in.readNBytes(4), payload = in.readNBytes((int) n);
          for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
          int op = b0 & 0x0f;
          if (op == 0x8) return;
          if (op == 0x1) texts.add(new String(payload, StandardCharsets.UTF_8));
          if (op == 0x2) audio.addAndGet(payload.length);
        }
      } catch (Exception gone) {
        /* Closed. */
      }
    }

    void send(String text) throws Exception {
      byte[] b = text.getBytes(StandardCharsets.UTF_8);
      java.io.ByteArrayOutputStream f = new java.io.ByteArrayOutputStream();
      f.write(0x81);
      if (b.length < 126) f.write(b.length);
      else {
        f.write(126);
        f.write(b.length >> 8);
        f.write(b.length & 0xff);
      }
      f.write(b);
      synchronized (this) {
        out.write(f.toByteArray());
        out.flush();
      }
    }

    void turn(int order, boolean end, String transcript, String speaker) throws Exception {
      send(new org.json.JSONObject().put("type", "Turn").put("turn_order", order).put("end_of_turn", end).put("turn_is_formatted", end).put("transcript", transcript).put("speaker_label", speaker).toString());
    }

    /** The network drops the latest connection (no close frame). */
    void abort() throws Exception {
      Socket c = last;
      c.setSoLinger(true, 0);
      c.close();
    }

    /** AssemblyAI closes with a code of its own (e.g. 3005, out of credit). */
    void closeWith(int code, String why) throws Exception {
      byte[] r = why.getBytes(StandardCharsets.UTF_8);
      synchronized (this) {
        out.write(new byte[] {(byte) 0x88, (byte) (2 + r.length), (byte) (code >> 8), (byte) code});
        out.write(r);
        out.flush();
      }
    }

    String url() {
      return "ws://127.0.0.1:" + socket.getLocalPort() + "/v3/ws";
    }

    @Override
    public void close() throws Exception {
      socket.close();
    }
  }

  private Provider provider() throws Exception {
    Provider p = new Provider();
    closing.add(p);
    return p;
  }

  private static LiveTranscript.Store store() throws Exception {
    File dir = java.nio.file.Files.createTempDirectory("dd-transcripts-").toFile();
    return new LiveTranscript.Store(dir);
  }

  private final List<String> log = new CopyOnWriteArrayList<>();

  private LiveTranscript live(Provider p, LiveTranscript.Store s, long retryMs) {
    LiveTranscript l = new LiveTranscript("k", s, log::add, () -> {}, p.url(), System::currentTimeMillis, (u, h, li, t) -> WebSocket.open(u, h, li, t), retryMs);
    closing.add(l::close);
    return l;
  }

  /** 100 ms of audio: five 20 ms frames. */
  private static void speak(LiveTranscript l, int chunks) {
    for (int i = 0; i < 5 * chunks; i++) l.audio(new byte[640], 640);
  }

  private static void until(java.util.function.BooleanSupplier c) throws Exception {
    for (int i = 0; i < 150 && !c.getAsBoolean(); i++) Thread.sleep(20);
    assertTrue(c.getAsBoolean());
  }

  private static List<String> texts(LiveTranscript l) {
    List<String> out = new ArrayList<>();
    for (LiveTranscript.Turn t : l.snapshot().turns()) out.add(t.speaker() + ": " + t.text());
    return out;
  }

  private static String soniox(String text, String voice, boolean fin) {
    return "{\"text\":\"" + text + "\",\"speaker\":\"" + voice + "\",\"language\":\"de\",\"is_final\":" + fin + ",\"start_ms\":0,\"end_ms\":90}";
  }

  /** The beta: another service writes (Soniox here), and nothing said while the connection is away is lost. */
  @Test
  public void withAnotherService() throws Exception {
    SpeechLineTest.Server p = new SpeechLineTest.Server();
    closing.add(p::close);
    long[] retry = SpeechLine.RETRY_MS;
    SpeechLine.RETRY_MS = new long[] {50, 100};
    closing.add(() -> SpeechLine.RETRY_MS = retry);
    LiveTranscript.Store s = store();
    LiveTranscript l = new LiveTranscript(null, s, log::add, () -> {}, "", System::currentTimeMillis, WebSocket::open, 50);
    closing.add(l::close);
    l.speech(
        new SpeechLine.Service() {
          public LiveSpeech speech() {
            return new LiveSpeech.Soniox(null, null, 2000);
          }

          public String url() {
            return "ws://127.0.0.1:" + p.port() + "/";
          }

          public java.util.Map<String, String> headers() {
            return java.util.Map.of();
          }
        },
        null);
    l.start();
    SpeechLineTest.Got a = p.connection(1);
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    speak(l, 3);
    a.say("{\"tokens\":[" + soniox("Guten Tag.", "1", true) + ",{\"text\":\"<end>\",\"is_final\":true}," + soniox("Hallo", "2", false) + "]}");
    until(() -> l.snapshot().partial() != null && texts(l).equals(List.of("A: Guten Tag.")));
    a.socket.close();
    SpeechLineTest.Got b = p.connection(2);
    speak(l, 2);
    until(() -> b.pieces.size() == 5);
    b.say("{\"tokens\":[" + soniox("Hallo zusammen.", "1", true) + ",{\"text\":\"<end>\",\"is_final\":true}," + soniox("Und", "1", false) + "]}");
    until(() -> texts(l).size() == 2 && l.snapshot().partial() != null);
    assertEquals("heard again, not twice and without a gap", List.of("A: Guten Tag.", "A: Hallo zusammen."), texts(l));
    LiveTranscript.Transcript t = l.finish();
    until(() -> b.texts.contains(""));
    l.start(); // The next one begins while the last words of this one are still coming.
    p.connection(3);
    b.say("{\"tokens\":[" + soniox("Und tschüss.", "1", true) + "],\"finished\":true}");
    until(
        () -> { // Written to its file a moment after it's in memory.
          try {
            return s.load(t.id).turns().size() == 3;
          } catch (Exception notYet) {
            return false;
          }
        });
    assertEquals("Und tschüss.", s.load(t.id).turns().get(2).text());
    assertEquals(0, l.snapshot().turns().size());
  }

  @Test
  public void turnsWithSpeakerLabelsAreWrittenDownLiveAndSaved() throws Exception {
    Provider p = provider();
    LiveTranscript.Store s = store();
    LiveTranscript l = live(p, s, LiveTranscript.RETRY_MS);
    l.start();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    assertTrue(p.queries.get(0), p.queries.get(0).contains("speech_model=assemblyai-stt-3-7-realtime&speaker_labels=true"));
    speak(l, 3);
    until(() -> p.audio.get() == 3 * 3200);
    p.turn(0, false, "Shall we", "A");
    until(() -> l.snapshot().partial() != null && l.snapshot().partial().text().equals("Shall we"));
    p.turn(0, true, "Shall we start?", "A");
    p.turn(1, true, "Yes, go ahead.", "B");
    until(() -> l.snapshot().turns().size() == 2);
    assertNull(l.snapshot().partial());
    assertEquals(List.of("A: Shall we start?", "B: Yes, go ahead."), texts(l));
    assertEquals(2, s.load(l.snapshot().id()).turns().size());
    l.finish();
  }

  @Test
  public void pauseAsksForTheLastWordsAndClosesStartGoesOnInTheSameTranscript() throws Exception {
    Provider p = provider();
    LiveTranscript.Store s = store();
    LiveTranscript l = live(p, s, LiveTranscript.RETRY_MS);
    l.start();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    String id = l.snapshot().id();
    p.turn(0, false, "The budget is", "A");
    until(() -> l.snapshot().partial() != null);
    l.pause();
    until(() -> p.texts.contains("{\"type\":\"Terminate\"}"));
    p.turn(0, true, "The budget is fine.", "A");
    until(() -> l.snapshot().turns().size() == 1);
    long before = p.audio.get();
    speak(l, 2);
    Thread.sleep(100);
    assertEquals("nothing goes out while paused", before, p.audio.get());
    l.start();
    until(() -> p.connections.get() == 2 && l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    assertEquals("the same transcript", id, l.snapshot().id());
    p.turn(0, true, "Next point.", "A");
    until(() -> l.snapshot().turns().size() == 2); // Turn 0 of the new session counts.
    l.finish();
    assertEquals(LiveTranscript.State.IDLE, l.snapshot().state());
    assertEquals(1, s.list(new ArrayList<>()).size());
  }

  @Test
  public void aDroppedConnectionOpensAgainAndKeepsTheWordsOfTheTurnItEndedIn() throws Exception {
    Provider p = provider();
    LiveTranscript l = live(p, store(), 50);
    l.start();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    p.turn(0, false, "Half a sentence", "A");
    until(() -> l.snapshot().partial() != null);
    p.abort();
    until(() -> p.connections.get() == 2 && l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    assertEquals(LiveTranscript.State.RECORDING, l.snapshot().state());
    assertEquals(List.of("A: Half a sentence"), texts(l));
    assertTrue(String.join("\n", log), log.stream().anyMatch(x -> x.contains("trying again in")));
    l.finish();
  }

  @Test
  public void aRefusedKeyPausesAndSaysWhy() throws Exception {
    Provider p = provider();
    p.refuse = true;
    LiveTranscript l = live(p, store(), 50);
    l.start();
    until(() -> l.snapshot().state() == LiveTranscript.State.PAUSED);
    assertTrue(l.snapshot().error(), l.snapshot().error().contains("AssemblyAI refused the connection (HTTP 401"));
    assertTrue(l.snapshot().error().contains("Check your key"));
    Thread.sleep(150);
    assertFalse("not tried again", log.stream().anyMatch(x -> x.contains("trying again")));
  }

  @Test
  public void noConnectionIsTriedAgainVisiblyWhileRecording() throws Exception {
    int port;
    try (ServerSocket gone = new ServerSocket(0)) {
      port = gone.getLocalPort();
    }
    LiveTranscript l = new LiveTranscript("k", store(), log::add, () -> {}, "ws://127.0.0.1:" + port + "/v3/ws", System::currentTimeMillis, (u, h, li, t) -> WebSocket.open(u, h, li, t), 60_000);
    closing.add(l::close);
    l.start();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.RETRYING);
    assertEquals(LiveTranscript.State.RECORDING, l.snapshot().state());
    assertTrue(l.snapshot().error(), l.snapshot().error().startsWith("No connection to AssemblyAI"));
    l.pause();
    assertEquals(LiveTranscript.Connection.CLOSED, l.snapshot().connection());
  }

  @Test
  public void aCloseFromAssemblyAiWithItsOwnCodePausesAndSaysWhy() throws Exception {
    Provider p = provider();
    LiveTranscript l = live(p, store(), 50);
    l.start();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    p.turn(0, false, "We agreed", "B");
    until(() -> l.snapshot().partial() != null);
    p.closeWith(3005, "Insufficient balance");
    until(() -> l.snapshot().state() == LiveTranscript.State.PAUSED);
    assertEquals("AssemblyAI closed the connection: Insufficient balance (3005)", l.snapshot().error());
    assertEquals(List.of("B: We agreed"), texts(l)); // What was being said is kept.
    assertEquals(1, p.connections.get());
  }

  @Test
  public void anErrorMessagePausesAndSaysWhy() throws Exception {
    Provider p = provider();
    LiveTranscript l = live(p, store(), 50);
    l.start();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    p.send("{\"type\":\"Error\",\"error\":\"Model not available\"}");
    until(() -> l.snapshot().state() == LiveTranscript.State.PAUSED);
    assertEquals("AssemblyAI: Model not available", l.snapshot().error());
  }

  @Test
  public void aRecordingTheAppWasClosedInIsTakenUpPausedAndResumesInTheSameFile() throws Exception {
    Provider p = provider();
    LiveTranscript.Store s = store();
    LiveTranscript first = live(p, s, 50);
    first.start();
    until(() -> first.snapshot().connection() == LiveTranscript.Connection.OPEN);
    p.turn(0, true, "Before the crash.", "A");
    until(() -> first.snapshot().turns().size() == 1);
    Thread.sleep(30);
    String id = first.snapshot().id();
    LiveTranscript.Transcript saved = s.load(id);
    assertTrue("the time recorded is saved as it goes", saved.recordedMs > 0);
    first.close(); // The app is gone: no pause, nothing more saved.

    LiveTranscript again = live(p, s, 50);
    again.adopt(s.load(id), "Recording stopped around 14:05: Android closed the app.");
    assertEquals(LiveTranscript.State.PAUSED, again.snapshot().state());
    assertEquals(id, again.snapshot().id());
    assertTrue(again.snapshot().error().contains("Android closed the app"));
    again.start();
    until(() -> again.snapshot().connection() == LiveTranscript.Connection.OPEN);
    assertEquals("", again.snapshot().error());
    p.turn(0, true, "After it.", "A");
    until(() -> again.snapshot().turns().size() == 2);
    again.finish();
    assertEquals(2, s.load(id).turns().size());
    assertEquals(1, s.list(new ArrayList<>()).size());
  }

  @Test
  public void theListIsNewestFirstAndMarkdownGroupsASpeakersTurns() throws Exception {
    LiveTranscript.Store s = store();
    long at = java.time.LocalDateTime.of(2026, 12, 3, 14, 5).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    LiveTranscript.Transcript t = new LiveTranscript.Transcript("20261203-140500", at);
    t.endedAt = at + 600_000;
    t.recordedMs = 600_000;
    t.add(new LiveTranscript.Turn("A", "Hello.", at));
    t.add(new LiveTranscript.Turn("A", "Can you hear me?", at + 2000));
    t.add(new LiveTranscript.Turn("B", "Yes.", at + 60_000));
    s.save(t);
    LiveTranscript.Transcript older = new LiveTranscript.Transcript("20261202-090000", at - 86_400_000);
    older.endedAt = at - 86_000_000;
    s.save(older);
    java.nio.file.Files.write(new File(s.dir, "20261201-090000.json").toPath(), "{broken".getBytes(StandardCharsets.UTF_8));
    List<String> bad = new ArrayList<>();
    List<LiveTranscript.Summary> list = s.list(bad);
    assertEquals(List.of("20261203-140500", "20261202-090000"), list.stream().map(LiveTranscript.Summary::id).collect(java.util.stream.Collectors.toList()));
    assertEquals(List.of("20261201-090000"), bad); // Named, not left out silently.
    assertEquals(6, list.get(0).words());
    assertEquals("Hello. Can you hear me? Yes.", list.get(0).preview());
    assertEquals(
        "# Transcript, 3 December 2026, 14:05–14:15\n\n**Speaker A** (14:05)\n\nHello.\n\nCan you hear me?\n\n**Speaker B** (14:06)\n\nYes.\n",
        LiveTranscript.toMarkdown(s.load("20261203-140500")));
    assertThrows(IllegalArgumentException.class, () -> s.load("../prefs"));
  }

  @Test
  public void aStretchWithoutConnectionIsMarkedInTheTranscript() throws Exception {
    Provider p = provider();
    AtomicLong now = new AtomicLong(System.currentTimeMillis());
    LiveTranscript l = new LiveTranscript("k", store(), log::add, () -> {}, p.url(), now::get, (u, h, li, t) -> WebSocket.open(u, h, li, t), 1500); // Tried again only after the clock moved on.
    closing.add(l::close);
    l.start();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    p.turn(0, true, "Before.", "A");
    until(() -> l.snapshot().turns().size() == 1);
    p.abort();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.RETRYING);
    assertTrue(l.snapshot().error().isEmpty() || l.snapshot().error().contains("isn't written down"));
    now.addAndGet(90_000); // A minute and a half without a connection.
    until(() -> p.connections.get() == 2 && l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    List<LiveTranscript.Turn> turns = l.snapshot().turns();
    assertEquals(2, turns.size());
    assertTrue(turns.get(1).gap());
    assertTrue(turns.get(1).text(), turns.get(1).text().matches("No connection \\d\\d:\\d\\d–\\d\\d:\\d\\d: words said then may be missing\\."));
    p.turn(0, true, "After.", "A");
    until(() -> l.snapshot().turns().size() == 3);
    String md = LiveTranscript.turnsMarkdown(l.snapshot().turns());
    assertTrue(md, md.matches("(?s)\\*\\*Speaker A\\*\\* \\(\\d\\d:\\d\\d\\)\\n\\nBefore\\.\\n\\n_\\[No connection .*\\]_\\n\\n\\*\\*Speaker A\\*\\* .*After\\."));
    assertEquals(2, LiveTranscript.summary(l.transcript()).words()); // A gap isn't words.
    l.finish();
  }

  @Test
  public void aConnectionThatGoesQuietIsOpenedAgainVisibly() throws Exception {
    long ping = LiveTranscript.PING_MS, quiet = LiveTranscript.QUIET_MS;
    LiveTranscript.PING_MS = 100_000;
    LiveTranscript.QUIET_MS = 1500;
    try {
      Provider p = provider();
      LiveTranscript l = live(p, store(), 50);
      l.start();
      until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
      // The fake never answers pings: after QUIET_MS the connection counts as dead.
      for (int i = 0; i < 200 && p.connections.get() < 2; i++) Thread.sleep(20);
      assertEquals(2, p.connections.get());
      assertTrue(String.join("\n", log), log.stream().anyMatch(x -> x.contains("AssemblyAI stopped answering")));
      l.finish();
    } finally {
      LiveTranscript.PING_MS = ping;
      LiveTranscript.QUIET_MS = quiet;
    }
  }

  @Test
  public void aBusyOrBrokenAssemblyAiIsTriedAgainNotPaused() {
    assertFalse(LiveTranscript.refused(new java.io.IOException("HTTP 503 Service Unavailable")));
    assertFalse(LiveTranscript.refused(new java.io.IOException("HTTP 429 Too Many Requests: slow down")));
    assertTrue(LiveTranscript.refused(new java.io.IOException("HTTP 401 Unauthorized: Invalid key.")));
    assertTrue(LiveTranscript.refused(new java.io.IOException("HTTP 402 Payment Required")));
    assertFalse(LiveTranscript.refused(new java.io.IOException("connect timed out")));
  }

  @Test
  public void endingKeepsWhatWasStillBeingSaidAndNothingOfItReachesTheNextTranscript() throws Exception {
    Provider p = provider();
    LiveTranscript.Store s = store();
    LiveTranscript l = live(p, s, 50);
    l.start();
    until(() -> l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    p.turn(0, false, "And the last point is", "B");
    until(() -> l.snapshot().partial() != null);
    LiveTranscript.Transcript ended = l.finish();
    assertEquals(List.of("And the last point is"), ended.turns().stream().map(LiveTranscript.Turn::text).collect(java.util.stream.Collectors.toList()));
    p.turn(0, true, "And the last point is the budget.", "B"); // Its final, after Terminate: the turn is kept already.
    Thread.sleep(100);
    l.start(); // At once, while the old connection waits for its last words.
    until(() -> p.connections.get() == 2 && l.snapshot().connection() == LiveTranscript.Connection.OPEN);
    Thread.sleep(100);
    assertTrue("nothing of the old meeting in the new one", l.snapshot().turns().isEmpty());
    assertNull(l.snapshot().partial());
    assertEquals(1, s.load(ended.id).turns().size());
    l.finish();
  }
}
