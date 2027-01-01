package app.driftdictation;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The other end of a link, for the tests: the protocol's mailbox (numbered items kept until the app
 * is past them, a message taken once however often it comes) over real sockets, which can be cut,
 * played dead or made to refuse at any moment. It answers nothing by itself.
 */
final class FakeLink implements Closeable {
  static final String KEY = "test-key";

  /** What came, in order, each once (by its ID), and every frame as it came. */
  final List<JSONObject> taken = new java.util.concurrent.CopyOnWriteArrayList<>(), frames = new java.util.concurrent.CopyOnWriteArrayList<>();
  final Map<String, byte[]> files = new LinkedHashMap<>();
  /** Whatever broke the protocol. */
  final List<String> wrong = new java.util.concurrent.CopyOnWriteArrayList<>();
  final TreeMap<Long, JSONObject> items = new TreeMap<>();
  int connections;
  String box = "box-1", name = "Ada", open = "https://example.org/chat", key = KEY;
  /** What a file is answered with instead, 0 for as it should be. */
  volatile int fileStatus;
  /** The same for one that is brought, and how often one was. */
  volatile int uploadStatus, uploads;
  /** Not empty: the key is an invitation; this one comes with the welcome and, once used, is the only one. */
  volatile String newKey = "";
  JSONArray accepts = new JSONArray().put("files").put("report").put("data").put("meeting");

  /** The connection is cut when this holds for a frame, before it's taken; or after it is, before its "got". */
  Predicate<JSONObject> cutBefore = f -> false, cutAfter = f -> false;
  /** The reason a frame is refused with, null when it isn't; again: trying later helps. */
  java.util.function.Function<JSONObject, String> refuse = f -> null;
  boolean refuseAgain, refuseVersion;
  volatile boolean mute, down;
  /** Called with each frame taken. */
  java.util.function.Consumer<JSONObject> onTaken = f -> {};

  /** The page of a meeting changed: its file here, and the news of it. */
  void page(String meeting, String file, String html, String open) {
    synchronized (this) {
      if (html != null) files.put(file, html.getBytes(StandardCharsets.UTF_8));
    }
    item(json("t", "page", "meeting", meeting, "file", file, "size", html == null ? 9 : html.length(), "open", open == null ? JSONObject.NULL : open));
  }

  private final ServerSocket server;
  private long n;
  private Peer peer;

  FakeLink() throws IOException {
    this(0);
  }

  FakeLink(int port) throws IOException {
    server = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"));
    thread("fake-link", () -> {
      while (!server.isClosed())
        try {
          Socket s = server.accept();
          thread("fake-link-peer", () -> serve(s));
        } catch (IOException closed) {
          return;
        }
    });
  }

  private static void thread(String name, Runnable r) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    t.start();
  }

  String link() {
    return "http://127.0.0.1:" + server.getLocalPort() + "/#" + key;
  }

  @Override
  public void close() throws IOException {
    server.close();
    cut();
  }

  // ------------------------------------------------------------------ what the tests do

  synchronized void cut() {
    if (peer != null) peer.cut();
    peer = null;
  }

  synchronized boolean connected() {
    return peer != null;
  }

  /** Replaces the connection, as another device with the same key would. */
  synchronized void replace() {
    if (peer != null) peer.close(4409, "replaced");
    peer = null;
  }

  synchronized long item(String t, String to, String call, String text) {
    return item(json("t", t, "to", nul(to), "call", nul(call), "text", text));
  }

  synchronized long item(JSONObject o) {
    try {
      o.put("n", ++n).put("at", System.currentTimeMillis());
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
    items.put(n, o);
    if (peer != null) peer.send(o);
    return n;
  }

  synchronized void state(String to, String what, String why) {
    if (peer != null) peer.send(json("t", "state", "to", to, "what", what, "why", nul(why)));
  }

  /** An object of names and values, in pairs. */
  static JSONObject json(Object... pairs) {
    try {
      JSONObject o = new JSONObject();
      for (int i = 0; i < pairs.length; i += 2) o.put((String) pairs[i], pairs[i + 1]);
      return o;
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static JSONObject with(JSONObject o, String name, Object value) {
    try {
      return o.put(name, value);
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static Object nul(String s) {
    return s == null ? JSONObject.NULL : s;
  }

  synchronized List<JSONObject> taken(String t) {
    List<JSONObject> out = new ArrayList<>();
    for (JSONObject f : taken) if (f.optString("t").equals(t)) out.add(f);
    return out;
  }

  /** "call started", "said Hello", "heard [3]", "call ended", in the order they were taken. */
  synchronized List<String> story() {
    List<String> out = new ArrayList<>();
    for (JSONObject f : taken)
      out.add(switch (f.optString("t")) {
        case "call" -> "call " + f.optString("state");
        case "said" -> "said " + f.optString("text");
        case "heard" -> "heard " + f.optJSONArray("ns");
        case "meeting" -> "meeting " + f.optString("state");
        case "transcript" -> "part " + f.optInt("part") + (f.optBoolean("now") ? " now" : "") + ": " + f.optString("text");
        default -> f.optString("t");
      });
    return out;
  }

  static void until(String what, java.util.function.BooleanSupplier yes) {
    long end = System.nanoTime() + 20_000_000_000L;
    while (!yes.getAsBoolean()) {
      if (System.nanoTime() > end) throw new AssertionError("never came: " + what);
      try {
        Thread.sleep(5);
      } catch (InterruptedException ex) {
        throw new AssertionError(ex);
      }
    }
  }

  void until(String story) {
    until(story + ", only " + story(), () -> story().contains(story));
  }

  // ------------------------------------------------------------------ the protocol

  private static String line(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    for (int c; (c = in.read()) != '\n'; ) {
      if (c < 0) throw new IOException("closed");
      if (c != '\r') b.write(c);
    }
    return b.toString(StandardCharsets.UTF_8);
  }

  private static byte[] bytes(InputStream in, int n) throws IOException {
    byte[] b = in.readNBytes(n);
    if (b.length < n) throw new IOException("closed");
    return b;
  }

  private void serve(Socket s) {
    try (s) {
      InputStream in = new BufferedInputStream(s.getInputStream());
      OutputStream out = s.getOutputStream();
      String[] request = line(in).split(" ");
      Map<String, String> h = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      for (String l; !(l = line(in)).isEmpty(); ) h.put(l.substring(0, l.indexOf(':')).trim(), l.substring(l.indexOf(':') + 1).trim());
      if (down) return;
      if (!newKey.isEmpty() && ("Bearer " + newKey).equals(h.get("Authorization"))) {
        key = newKey;
        newKey = "";
      }
      if (!("Bearer " + key).equals(h.get("Authorization"))) {
        out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        return;
      }
      if (request[0].equals("PUT") && request[1].startsWith("/v1/files/")) {
        byte[] body = bytes(in, Integer.parseInt(h.get("Content-Length")));
        uploads++;
        if (uploadStatus > 0) {
          out.write(("HTTP/1.1 " + uploadStatus + " x\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
          return;
        }
        synchronized (this) {
          files.put(request[1].substring(10), body);
        }
        out.write("HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        return;
      }
      if (request[0].equals("GET") && request[1].startsWith("/v1/files/")) {
        byte[] body;
        synchronized (this) {
          body = files.get(request[1].substring(10));
        }
        int status = fileStatus > 0 ? fileStatus : body == null ? 404 : 200;
        out.write(("HTTP/1.1 " + status + " x\r\nContent-Type: text/html\r\nContent-Length: " + (status == 200 ? body.length : 0) + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        if (status == 200) out.write(body);
        out.flush();
        return;
      }
      if (!request[1].equals("/v1/ws")) {
        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        return;
      }
      String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((h.get("Sec-WebSocket-Key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
      out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      new Peer(s, in, out).read();
    } catch (Exception gone) {
      /* The app closed it, or the test cut it. */
    }
  }

  private final class Peer {
    final Socket socket;
    final InputStream in;
    final OutputStream out;
    boolean hello;

    Peer(Socket socket, InputStream in, OutputStream out) {
      this.socket = socket;
      this.in = in;
      this.out = out;
    }

    void cut() {
      try {
        socket.setSoLinger(true, 0); // Reset, as a lost network ends it.
        socket.close();
      } catch (IOException ignored) {
        /* Gone already. */
      }
    }

    synchronized void write(int op, byte[] data) {
      try {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | op);
        if (data.length < 126) f.write(data.length);
        else if (data.length < 65536) {
          f.write(126);
          f.write(data.length >> 8);
          f.write(data.length);
        } else {
          f.write(127);
          for (int i = 7; i >= 0; i--) f.write((int) ((long) data.length >> 8 * i));
        }
        f.write(data);
        byte[] all = f.toByteArray();
        out.write(all);
        out.flush();
      } catch (IOException ignored) {
        /* It reconnects. */
      }
    }

    void send(JSONObject o) {
      if (!mute) write(1, o.toString().getBytes(StandardCharsets.UTF_8));
    }

    void close(int code, String why) {
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      b.write(code >> 8);
      b.write(code);
      b.writeBytes(why.getBytes(StandardCharsets.UTF_8));
      write(8, b.toByteArray());
    }

    void read() throws IOException {
      ByteArrayOutputStream text = new ByteArrayOutputStream();
      while (true) {
        int a = in.read(), b = in.read();
        if (a < 0 || b < 0) return;
        long len = b & 127;
        if (len == 126) len = (in.read() << 8) | in.read();
        else if (len == 127) {
          len = 0;
          for (int i = 0; i < 8; i++) len = len << 8 | in.read();
        }
        byte[] mask = bytes(in, 4), data = bytes(in, (int) len);
        for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
        int op = a & 15;
        if (op == 8) return;
        if (op == 9 && !mute) write(10, data);
        if (op > 2) continue;
        text.writeBytes(data);
        if ((a & 128) == 0) continue;
        JSONObject f;
        try {
          f = new JSONObject(text.toString(StandardCharsets.UTF_8));
        } catch (JSONException ex) {
          wrong.add("not JSON: " + text);
          return;
        }
        text.reset();
        if (!mute && !frame(f)) return;
      }
    }

    /** False: this connection is over. */
    boolean frame(JSONObject f) {
      synchronized (FakeLink.this) {
        frames.add(f);
        String t = f.optString("t"), id = f.optString("id");
        if (cutBefore.test(f)) {
          cut();
          return false;
        }
        if (!hello) {
          if (!t.equals("hello")) wrong.add("first frame: " + f);
          hello = true;
          if (refuseVersion) {
            send(json("t", "refused", "why", "it speaks version 2", "again", false));
            close(4400, "version");
            return false;
          }
          if (peer != null && peer != this) peer.close(4409, "replaced");
          peer = this;
          connections++;
          JSONObject hi = json("t", "welcome", "v", 1, "box", box, "n", n, "name", name, "open", nul(open), "accepts", accepts);
          send(newKey.isEmpty() ? hi : with(hi, "key", newKey));
          if (box.equals(f.optString("box"))) for (JSONObject o : items.tailMap(f.optLong("after"), false).values()) send(o);
          if (cutAfter.test(f)) {
            cut();
            return false;
          }
          return true;
        }
        if (t.equals("past")) {
          items.headMap(f.optLong("n"), true).clear();
          return true;
        }
        if (!id.matches("[A-Za-z0-9_-]{8,64}")) wrong.add("id: " + f);
        String why = refuse.apply(f);
        if (why != null) {
          send(json("t", "refused", "id", id, "why", why, "again", refuseAgain));
          return true;
        }
        boolean known = false;
        for (JSONObject x : taken)
          if (x.optString("id").equals(id)) {
            known = true;
            if (!x.toString().equals(f.toString())) wrong.add("another text with the same id: " + x + " / " + f);
          }
        if (!known) {
          taken.add(f);
          onTaken.accept(f);
        }
        if (cutAfter.test(f)) {
          cut();
          return false;
        }
        send(json("t", "got", "id", id));
        return true;
      }
    }
  }
}
