package app.driftdictation;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class NetLogTest {
  private File dir, file;
  private final AtomicLong now = new AtomicLong(1793301303123L); // 2026-10-29T20:15:03.123+01:00
  private Fake server;

  /** A tiny HTTP server for one test: each request (method, path, body) to the answer's status, headers and body. */
  static final class Fake implements AutoCloseable {
    interface Handler {
      String[] answer(String method, String path, String body) throws Exception; // {status, extra headers, body}
    }

    final java.net.ServerSocket socket = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));

    Fake(Handler h) throws IOException {
      Thread t =
          new Thread(
              () -> {
                while (!socket.isClosed()) {
                  try (java.net.Socket s = socket.accept()) {
                    java.io.InputStream in = new java.io.BufferedInputStream(s.getInputStream());
                    String[] request = line(in).split(" ");
                    int length = 0;
                    for (String l; !(l = line(in)).isEmpty(); )
                      if (l.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(l.substring(15).trim());
                    String body = new String(in.readNBytes(length), StandardCharsets.UTF_8);
                    String[] a = h.answer(request[0], request[1], body);
                    byte[] b = a[2].getBytes(StandardCharsets.UTF_8);
                    s.getOutputStream().write(("HTTP/1.1 " + a[0] + " X\r\n" + a[1] + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    s.getOutputStream().write(b);
                  } catch (Exception ex) {
                    /* Closed, or a broken request: the next one. */
                  }
                }
              });
      t.setDaemon(true);
      t.start();
    }

    int port() {
      return socket.getLocalPort();
    }

    private static String line(java.io.InputStream in) throws IOException {
      StringBuilder b = new StringBuilder();
      for (int c; (c = in.read()) != -1 && c != '\n'; ) if (c != '\r') b.append((char) c);
      return b.toString();
    }

    @Override
    public void close() throws IOException {
      socket.close();
    }
  }

  @Before
  public void setUp() throws Exception {
    dir = Files.createTempDirectory("netlog").toFile();
    file = new File(dir, "network.log");
    NetLog.clock = now::get;
    NetLog.zone = ZoneId.of("Europe/Berlin");
    NetLog.init(file, () -> "wifi, v4+v6");
  }

  @After
  public void tearDown() {
    if (server != null)
      try {
        server.close();
      } catch (IOException ignored) {
        /* Closed. */
      }
    NetLog.init(null, null);
    NetLog.clock = System::currentTimeMillis;
    NetLog.zone = ZoneId.systemDefault();
  }

  // ------------------------------------------------------------------ redaction

  @Test
  public void anAddressKeepsHostAndPathButNoSecrets() {
    assertEquals("ntfy.sh/***/json?since=1793300000", NetLog.target("https://ntfy.sh/my-topic/json?since=1793300000", "my-topic"));
    // A long random topic is masked even when it isn't named.
    assertEquals("ntfy.sh/***/json?since=abc&poll=1", NetLog.target("https://ntfy.sh/example-AbC1_dEfGhIjK_lMnO2pQr_sT3u/json?since=abc&poll=1"));
    assertEquals("one.example/api/v1/plugins/tools/http/mcp", NetLog.target("https://user:pw@one.example/api/v1/plugins/tools/http/mcp"));
    assertEquals("api.example.com:8443/v1/stream?token=***&sample_rate=16000&keyterms_prompt=***",
        NetLog.target("wss://api.example.com:8443/v1/stream?token=sk-secret-1234&sample_rate=16000&keyterms_prompt=%5B%22Jev%22%5D"));
    assertEquals("openrouter.ai/api/v1/generation?id=gen-1", NetLog.target("https://openrouter.ai/api/v1/generation?id=gen-1"));
    assertEquals("(unreadable address)", NetLog.target("not a url"));
  }

  @Test
  public void theLinkIsLoggedWithoutItsKeyOrAnyText() throws Exception {
    FakeLink link = new FakeLink();
    String[] disk = {""};
    boolean[] came = {false};
    LinkClient c =
        new LinkClient(LinkClient.Address.parse(link.link()), "android", "4.0.0", "Test phone",
            new LinkClient.Disk() {
              public String load() {
                return disk[0];
              }

              public void save(String state, boolean hard) {
                disk[0] = state;
              }
            },
            new LinkClient.Listener() {
              public boolean key(String key) {
                return true;
              }

              public void welcome(String name, String open, List<String> accepts) {}

              public void connection(boolean up, String why) {}

              public void say(long n, String to, String call, String text, long at, boolean late) {}

              public boolean insert(long n, String to, String title, String text, long at) {
                came[0] = true;
                return true;
              }

              public void done(String to) {}

              public void failed(String to, String why, boolean again) {}

              public void state(String to, String what, String why) {}

              public void arrived(JSONObject said, long made) {}

              public boolean stays(JSONObject said, long made, String why) {
                return true;
              }

              public void meeting(String id, String why) {}

              public void page(String meeting, String html, String open) {}
            },
            System::currentTimeMillis);
    try {
      c.said("abc123", "dictation", "", "my private words", 1, List.of(), new org.json.JSONArray(), new org.json.JSONArray(), true);
      c.await("abc123", 5_000, 5_000);
      link.item("insert", "abc123", "", "an answer nobody else reads");
      FakeLink.until("the text", () -> came[0]);
    } finally {
      c.stop();
      link.close();
    }
    String log = NetLog.read();
    assertTrue(log, log.contains("abc123"));
    assertFalse(log, log.contains("private words"));
    assertFalse(log, log.contains("nobody else"));
    assertFalse(log, log.contains(link.link().replaceFirst(".*#", "")));
  }

  // ------------------------------------------------------------------ failures

  @Test
  public void failuresAreClassifiedWithoutTheirText() {
    assertEquals("DNS failure", NetLog.classify(new java.net.UnknownHostException("Unable to resolve host \"one.example\"")));
    assertEquals("connect timeout", NetLog.classify(new java.net.SocketTimeoutException("failed to connect to x/1.2.3.4 (port 443) after 15000ms")));
    assertEquals("read timeout", NetLog.classify(new java.net.SocketTimeoutException("Read timed out")));
    assertEquals("connection refused", NetLog.classify(new java.net.ConnectException("failed to connect: ECONNREFUSED (Connection refused)")));
    assertEquals("network unreachable", NetLog.classify(new java.net.ConnectException("ENETUNREACH (Network is unreachable)")));
    assertEquals("no route to host", NetLog.classify(new java.net.NoRouteToHostException("No route")));
    assertEquals("connection reset", NetLog.classify(new java.net.SocketException("Connection reset")));
    assertEquals("connection aborted", NetLog.classify(new java.net.SocketException("Software caused connection abort")));
    assertEquals("broken pipe", NetLog.classify(new java.net.SocketException("Broken pipe")));
    assertEquals("closed by the app", NetLog.classify(new java.net.SocketException("Socket closed")));
    assertEquals("TLS handshake failed", NetLog.classify(new javax.net.ssl.SSLHandshakeException("handshake")));
    assertEquals("TLS certificate error", NetLog.classify(new javax.net.ssl.SSLPeerUnverifiedException("peer")));
    assertEquals("TLS error", NetLog.classify(new javax.net.ssl.SSLException("bad record")));
    assertEquals("connection closed early", NetLog.classify(new java.io.EOFException()));
    assertEquals("connection closed early", NetLog.classify(new java.net.ProtocolException("unexpected end of stream on https://x/...")));
    assertEquals("cancelled", NetLog.classify(new java.io.InterruptedIOException("interrupted")));
    // A readable wrapper of ours: the cause says what happened.
    assertEquals("DNS failure", NetLog.classify(new IOException("The assistant isn't reachable right now.", new java.net.UnknownHostException("h"))));
    assertEquals("app error (IllegalStateException)", NetLog.classify(new IllegalStateException("my private words")));

    assertEquals("HTTP 502 bad gateway", NetLog.result(502, new IOException("The assistant isn't reachable right now (HTTP 502).")));
    assertEquals("HTTP 504 gateway timeout", NetLog.result(504, null));
    assertEquals("HTTP 200, then read timeout", NetLog.result(200, new java.net.SocketTimeoutException("Read timed out")));
    assertEquals("no answer", NetLog.result(0, null));
  }

  @Test
  public void aRefusedConnectionIsLoggedAsSuch() throws Exception {
    int port;
    try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
      port = s.getLocalPort();
    }
    String url = "http://127.0.0.1:" + port + "/x";
    try {
      NetLog.request(
          "test",
          "GET",
          url,
          2,
          net -> {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(2000);
            return net.status(c.getResponseCode());
          });
      fail("nothing listens there");
    } catch (java.net.ConnectException expected) {
      /* Thrown on, as it was. */
    }
    assertTrue(NetLog.read(), NetLog.read().contains(" | test | GET 127.0.0.1:" + port + "/x | connection refused | "));
    assertTrue(NetLog.read(), NetLog.read().contains(" | retry 2 | wifi, v4+v6"));
  }

  // ------------------------------------------------------------------ the line and the file

  @Test
  public void aLineSaysEverythingInOrder() {
    assertEquals(
        "2026-10-29T20:15:03.123+01:00 | link said | req abc123 | POST one.example/mcp | HTTP 200 | 412 ms | retry 1 | ↑1.2 kB ↓310 B | mobile Carrier (data SIM, slot 2), v6 only | tools/call run",
        NetLog.line(now.get(), "link said", "abc123", "POST", "one.example/mcp", "HTTP 200", 412, 1, "mobile Carrier (data SIM, slot 2), v6 only", 1234, 310, "tools/call run"));
    assertEquals(now.get(), NetLog.time(NetLog.stamp(now.get()) + " | x"));
    assertEquals(-1, NetLog.time("garbage | x"));
    // The network changing during a request shows both.
    String[] net = {"wifi, v4+v6"};
    NetLog.init(file, () -> net[0]);
    NetLog.Call c = NetLog.begin("x", "GET", "https://h/p");
    net[0] = "mobile";
    c.status(200).end();
    c.end(); // Once only.
    assertEquals(1, NetLog.read().split("\n").length);
    assertTrue(NetLog.read(), NetLog.read().contains(" | wifi, v4+v6 → mobile"));
  }

  @Test
  public void itKeepsTheLastThousandLinesOfTheLastSevenDaysAcrossRestarts() throws Exception {
    now.addAndGet(-8L * 24 * 3600 * 1000); // Eight days ago: dropped once trimmed.
    NetLog.append(NetLog.line(now.get(), "old", "", "GET", "h/old", "HTTP 200", 1, 0, "", -1, -1, ""));
    now.addAndGet(8L * 24 * 3600 * 1000);
    for (int i = 0; i < 1100; i++) {
      now.incrementAndGet();
      NetLog.append(NetLog.line(now.get(), "e" + i, "", "GET", "h/p", "HTTP 200", 1, 0, "", -1, -1, ""));
    }
    long fileLines = Files.readAllLines(file.toPath()).size();
    assertTrue("trimmed on the way: " + fileLines, fileLines < 1100);
    // A restart: the same file, read again.
    NetLog.init(null, null);
    NetLog.init(file, () -> "");
    String[] lines = NetLog.read().split("\n");
    assertEquals(NetLog.KEEP, lines.length);
    assertTrue(lines[0].contains(" | e100 | "));
    assertTrue(lines[lines.length - 1].contains(" | e1099 | "));
    assertFalse(NetLog.read().contains(" | old | "));
    // Seven days later, all of it is too old.
    now.addAndGet(NetLog.KEEP_MS + 1000);
    assertEquals("", NetLog.read());
  }

  @Test
  public void copyLastCallTakesTheEntriesSinceThatCallStarted() {
    NetLog.append(NetLog.line(now.get(), "before", "", "GET", "h/p", "HTTP 200", 1, 0, "", -1, -1, ""));
    NetLog.callStarted();
    NetLog.append(NetLog.line(now.get(), "first call", "", "GET", "h/p", "HTTP 200", 1, 0, "", -1, -1, ""));
    NetLog.callStarted();
    NetLog.append(NetLog.line(now.get(), "second call", "", "GET", "h/p", "HTTP 200", 1, 0, "", -1, -1, ""));
    String log = NetLog.read();
    String last = NetLog.lastCalls(log, 1);
    assertTrue(last, last.startsWith("2026-10-29T20:15:03.123+01:00 | ── hands-free call started ──\n"));
    assertTrue(last.contains("second call") && !last.contains("first call"));
    assertTrue(NetLog.lastCalls(log, 2).contains("first call") && !NetLog.lastCalls(log, 2).contains("before"));
    assertEquals(log, NetLog.lastCalls(log, 5));
    String report = NetLog.report("Dictate & Delegate 3.2.19", last);
    assertTrue(report, report.startsWith("Network log · Dictate & Delegate 3.2.19 · copied 2026-10-29T20:15:03.123+01:00 · 2 entries\nTimes: local (Europe/Berlin, UTC+01:00)"));
    NetLog.networkChanged("mobile");
    NetLog.networkChanged("mobile");
    assertEquals(1, NetLog.read().split("network now").length - 1);
  }
}
