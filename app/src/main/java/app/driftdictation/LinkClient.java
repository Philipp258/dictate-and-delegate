package app.driftdictation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One link: the app's one connection to whatever is behind an address, without knowing what that
 * is (protocol version 1 of dictate-and-delegate-link). It opens a WebSocket while something needs it
 * (holds, messages on their way, answers awaited), keeps what goes out until the other side has it on
 * its disk ("got"), sends it again with the same ID after a drop, and reads what comes back by number,
 * so nothing is lost and nothing comes twice. No Android in here.
 *
 * <p>Locks: only this object's; nothing is called from while it's held (the disk aside).
 */
final class LinkClient {
  /** Where the state is kept across restarts of the app: one JSON text. */
  interface Disk {
    String load() throws IOException;

    void save(String state, boolean hard) throws IOException;
  }

  /** What comes, in order, on one thread at a time. */
  interface Listener {
    /** The link was an invitation, which works once: from now on this key counts. True: it's stored. */
    boolean key(String key);

    void welcome(String name, String open, List<String> accepts);

    /** The connection is there again, or gone (why) for longer than a moment. */
    void connection(boolean up, String why);

    /** To be read aloud, if its call is the one going on. */
    void say(long n, String to, String call, String text, long at);

    /** False: it couldn't be kept, so it comes again. */
    boolean insert(long n, String to, String title, String text, long at);

    /** The answer to a message is complete; or none will come (why). */
    void done(String to);

    void failed(String to, String why, boolean again);

    /** How far a message is on the other side: waiting, delivered, working. */
    void state(String to, String what, String why);

    /** A message nobody waits for any more (await) arrived after all. */
    void arrived(JSONObject said, long made);

    /** A message kept here that doesn't go by itself any more: refused, or too old. False: it couldn't be kept elsewhere. */
    boolean stays(JSONObject said, long made, String why);
  }

  /** An address and its key, from the one link the user gets. */
  record Address(String base, String key) {
    /** The scheme that opens the app: the link with this instead of https. */
    static final String SCHEME = "dictate-delegate";

    /** null when it isn't a complete link. */
    static Address parse(String link) {
      String l = link == null ? "" : link.trim();
      if (l.regionMatches(true, 0, SCHEME + "://", 0, SCHEME.length() + 3)) l = "https" + l.substring(SCHEME.length());
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)^(https?)://([^\\s#?@]+)#([\\x21-\\x7e]+)$").matcher(l);
      if (!m.matches()) return null;
      String base = m.group(1).toLowerCase(java.util.Locale.ROOT) + "://" + m.group(2).replaceAll("/+$", "");
      try {
        if (java.net.URI.create(base).getHost() == null) return null;
      } catch (IllegalArgumentException ex) {
        return null;
      }
      return new Address(base, m.group(3));
    }

    String host() {
      return java.net.URI.create(base).getHost();
    }

    /** Without encryption only to this device itself. */
    boolean safe() {
      return base.startsWith("https://") || host().equals("127.0.0.1") || host().equals("localhost");
    }

    String socket() {
      return "ws" + base.substring(4) + "/v1/ws";
    }

    String file(String id) {
      return base + "/v1/files/" + id;
    }
  }

  /** Why no connection is tried by itself any more, or only a slow one. */
  enum Block {
    NONE,
    /** The key isn't accepted (HTTP 401). */
    KEY,
    /** The other side speaks another version. */
    VERSION,
    /** Another device took this link over. */
    REPLACED,
    /** Something else answers there. */
    NOT_IT
  }

  /** It isn't there yet and stays kept: it goes by itself once the connection is back. */
  static final class Later extends Exception {
    Later(String why) {
      super(why);
    }
  }

  /** It was refused: it isn't there, and doesn't go again by itself. */
  static final class Refused extends IOException {
    final boolean again;

    Refused(String why, boolean again) {
      super(why);
      this.again = again;
    }
  }

  static final int VERSION = 1, REPLACED_CODE = 4409, VERSION_CODE = 4400;

  // Lowered by tests.
  static volatile long[] AGAIN_MS = {0, 1_000, 2_000, 5_000, 10_000};
  static volatile long PING_MS = 20_000, SILENT_MS = 45_000, CONNECT_MS = 15_000;

  /** Something went out and nothing at all came since: the connection is dead (longer each time in a row). */
  static volatile long[] ANSWER_MS = {5_000, 10_000, 20_000};

  /** A drop shorter than this isn't worth a word. */
  static volatile long GONE_MS = 2_000;

  /** Answers are waited for on the open connection this long. */
  static volatile long AWAIT_MS = 10 * 60_000;

  static volatile long FRESH_MS = 15 * 60_000;

  /** Its key changes once when the link was an invitation. */
  private volatile Address address;
  private final String app, version, device;
  private final Disk disk;
  private final Listener listener;

  /** The time for waits (one that counts on while the phone sleeps), ms. */
  private final LongSupplier clock;

  /** Something on its way out, until "got" or "refused". */
  private static final class Frame {
    final JSONObject json;
    final String id;
    final long made;

    /** Kept on the disk (else whoever sends it keeps it). */
    final boolean keep;

    /** It went out on some connection: it may have arrived. */
    boolean went;

    /** Someone waits for its outcome (await). */
    int waiters;
    boolean got;
    Refused refused;

    /** Not again before then (a refusal that says trying later helps). */
    long notBefore;

    /** Whoever sent it waits for its outcome (await) and, if it's refused, decides about it: back or leaveIt. */
    boolean mine;

    /** Nobody could keep it elsewhere (stays): asked again then. */
    long keptUntil;

    Frame(JSONObject json, long made, boolean keep) {
      this.json = json;
      this.id = json.optString("id");
      this.made = made;
      this.keep = keep;
    }

    boolean said() {
      return json.optString("t").equals("said");
    }
  }

  // The state, all under this object's lock.
  private String box = "";
  private long after;
  private final Map<String, Frame> frames = new LinkedHashMap<>();
  /** The latest messages that are there: "got" may come before whoever sent one waits for it. */
  private final Map<String, Boolean> there =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
          return size() > 100;
        }
      };
  /** Messages the other side has, whose answer isn't complete: ID → when (wall clock). */
  private final Map<String, Long> open = new LinkedHashMap<>();
  /** Those of them whose answer waits, as the other side last said: why. */
  private final Map<String, String> waits = new java.util.HashMap<>();
  /** The call going on ("" none), and its items that weren't heard to the end nor reported: n → the words heard. */
  private String call = "";
  private final java.util.TreeMap<Long, String> says = new java.util.TreeMap<>();

  private final Map<String, Long> holds = new java.util.HashMap<>();
  private Conn conn;
  private Thread keeper;
  private boolean stopped, up, told = true, dirty;
  private int tries, dead;
  private long nextTry, downSince;
  private String why = "";
  private Block block = Block.NONE;

  LinkClient(Address address, String app, String version, String device, Disk disk, Listener listener, LongSupplier clock) throws IOException {
    this.address = address;
    this.app = app;
    this.version = version;
    this.device = device;
    this.disk = disk;
    this.listener = listener;
    this.clock = clock;
    downSince = clock.getAsLong();
    String saved = disk.load();
    if (saved == null || saved.isEmpty()) return;
    try {
      JSONObject o = new JSONObject(saved);
      box = o.optString("box");
      after = o.optLong("after");
      call = o.optString("call");
      JSONArray f = o.optJSONArray("frames");
      for (int i = 0; f != null && i < f.length(); i++) {
        JSONObject x = f.getJSONObject(i);
        Frame frame = new Frame(x.getJSONObject("f"), x.optLong("made"), true);
        frame.went = x.optBoolean("went");
        if (x.has("refused")) frame.refused = new Refused(x.optString("refused"), true);
        frames.put(frame.id, frame);
      }
      JSONObject a = o.optJSONObject("open");
      if (a != null) for (java.util.Iterator<String> i = a.keys(); i.hasNext(); ) {
        String id = i.next();
        open.put(id, a.optLong(id));
      }
      JSONObject w = o.optJSONObject("waits");
      if (w != null) for (java.util.Iterator<String> i = w.keys(); i.hasNext(); ) {
        String id = i.next();
        waits.put(id, w.optString(id));
      }
      JSONArray s = o.optJSONArray("says");
      for (int i = 0; s != null && i < s.length(); i++) says.put(s.getJSONObject(i).getLong("n"), s.getJSONObject(i).isNull("upTo") ? null : s.getJSONObject(i).getString("upTo"));
    } catch (JSONException ex) {
      throw new IOException("the link's state can't be read: " + ex.getMessage());
    }
  }

  /** Under the lock. */
  private void save(boolean hard) throws IOException {
    dirty = false;
    try {
      JSONArray f = new JSONArray(), s = new JSONArray();
      for (Frame x : frames.values())
        if (x.keep) f.put(new JSONObject().put("f", x.json).put("made", x.made).put("went", x.went).putOpt("refused", x.refused == null ? null : String.valueOf(x.refused.getMessage())));
      for (Map.Entry<Long, String> x : says.entrySet()) s.put(new JSONObject().put("n", x.getKey()).put("upTo", x.getValue() == null ? JSONObject.NULL : x.getValue()));
      disk.save(new JSONObject().put("box", box).put("after", after).put("call", call).put("frames", f).put("open", new JSONObject(open)).put("waits", new JSONObject(waits)).put("says", s).toString(), hard);
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** The same, where what isn't written now is written with the next change (it's only read again after a restart). */
  private void saveNow() {
    try {
      save(false);
    } catch (IOException ex) {
      NetLog.event("link: state not stored", "", String.valueOf(ex.getMessage()), "", "");
    }
  }

  /** Written by the keeper in a moment: nothing that plays or listens waits for the disk. */
  private void saveSoon() {
    dirty = true;
    notifyAll();
  }

  static String newId() {
    byte[] b = new byte[12];
    new java.security.SecureRandom().nextBytes(b);
    return "m" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  // ------------------------------------------------------------------ who needs the connection

  void hold(String who, long ms) {
    synchronized (this) {
      holds.put(who, ms == 0 ? Long.MAX_VALUE : clock.getAsLong() + ms);
      act();
    }
  }

  synchronized void release(String who) {
    holds.remove(who);
    notifyAll();
  }

  private void act() {
    if (stopped) return;
    if (!up && why.isEmpty()) downSince = clock.getAsLong(); // Nobody missed it until now.
    if (block != Block.NONE || conn == null) {
      block = Block.NONE;
      tries = 0;
      nextTry = 0;
    }
    if (keeper == null) {
      keeper = new Thread(this::keep, "link");
      keeper.setDaemon(true);
      keeper.start();
    }
    notifyAll();
  }

  /** The phone's network is another one now: the connection over the old one is no good any more. */
  synchronized void networkChanged() {
    if (keeper == null || stopped) return;
    if (conn != null) drop("the network changed", false);
    tries = 0;
    nextTry = 0;
    notifyAll();
  }

  /** Stops for good (the link was changed or forgotten). */
  synchronized void stop() {
    stopped = true;
    if (conn != null) drop("closed", false);
    notifyAll();
  }

  synchronized boolean connected() {
    return up;
  }

  /** Why there's no connection right now; "" while there is one. */
  synchronized String why() {
    return up ? "" : why;
  }

  synchronized Block block() {
    return block;
  }

  /** A connection was tried and didn't come about, or broke, and isn't back. */
  synchronized boolean gone() {
    return !up && (block != Block.NONE || !why.isEmpty() && clock.getAsLong() - downSince >= GONE_MS);
  }

  /** Messages whose answers aren't complete, as far as the app knows. */
  synchronized boolean awaits() {
    return !open.isEmpty();
  }

  /** Something kept here hasn't arrived yet. */
  synchronized boolean pending() {
    for (Frame f : frames.values()) if (f.refused == null) return true;
    return false;
  }

  /** Under the lock. */
  private boolean wanted(long now) {
    holds.values().removeIf(until -> until <= now);
    if (!holds.isEmpty()) return true;
    long wall = System.currentTimeMillis();
    for (Frame f : frames.values()) if (f.refused == null && (f.waiters > 0 || wall - f.made < FRESH_MS)) return true;
    for (long at : open.values()) if (wall - at < AWAIT_MS) return true;
    return false;
  }

  /** Tries, watches and ends connections, on its own thread. */
  private void keep() {
    while (true) {
      Conn start = null;
      Boolean tell = null;
      String reason = "";
      List<Frame> old;
      synchronized (this) {
        if (dirty) saveNow();
        if (stopped) return;
        old = tooOld();
      }
      for (Frame f : old) leave(f, "");
      synchronized (this) {
        if (stopped) return;
        long now = clock.getAsLong(), next = Long.MAX_VALUE;
        if (!wanted(now)) {
          if (conn != null) drop("", false); // Nobody needs it any more: no failure.
          why = "";
          told = true; // Nobody has to hear that.
        } else if (conn == null) {
          if (block == Block.NONE || block == Block.KEY && !call.isEmpty()) {
            if (now >= nextTry) {
              nextTry = now + AGAIN_MS[Math.min(++tries, AGAIN_MS.length - 1)];
              conn = start = new Conn(now);
            } else next = nextTry;
          }
        } else {
          Conn c = conn;
          long wall = System.currentTimeMillis();
          if (!c.ready) {
            if (now - c.began >= CONNECT_MS) drop("no answer", true);
            else next = c.began + CONNECT_MS;
          } else {
            long quiet = wall - c.socket.lastFrameAt;
            long answer = ANSWER_MS[Math.min(dead, ANSWER_MS.length - 1)];
            if (quiet >= SILENT_MS || c.unanswered() && wall - c.silentSince() >= answer) {
              dead++;
              drop("no answer", true);
            } else {
              if (now - c.pinged >= PING_MS) {
                c.pinged = now;
                c.ping = true;
              }
              next = Math.min(c.pinged + PING_MS, now + Math.max(1, SILENT_MS - quiet));
              if (c.unanswered()) next = Math.min(next, now + Math.max(1, answer - (wall - c.silentSince())));
            }
          }
        }
        if (conn == null && start == null && next == Long.MAX_VALUE && block == Block.NONE && wanted(now)) next = Math.max(now, nextTry);
        if (up != told && (up || gone())) {
          tell = told = up;
          reason = why;
        } else if (!up && told && !why.isEmpty()) next = Math.min(next, Math.max(now + 1, downSince + GONE_MS));
        // Holds, awaited answers and messages run out: looked at again now and then.
        next = Math.min(next, now + (wanted(now) ? 30_000 : Long.MAX_VALUE / 4));
        for (Frame f : frames.values()) if (f.notBefore > wallNow()) next = Math.min(next, now + f.notBefore - wallNow());
        if (start == null && tell == null && !dirty) {
          notifyAll(); // Its writer: a ping may be due.
          try {
            wait(Math.max(1, next - now));
          } catch (InterruptedException ex) {
            return;
          }
        }
      }
      if (start != null) start.begin();
      if (tell != null) listener.connection(tell, reason);
    }
  }

  private static long wallNow() {
    return System.currentTimeMillis();
  }

  private List<Frame> tooOld() {
    List<Frame> out = new ArrayList<>();
    boolean call = holds.containsKey(CALL);
    for (Frame f : frames.values()) if (f.keep && f.said() && f.waiters == 0 && !f.mine && wallNow() >= f.keptUntil && (f.refused != null || !call && wallNow() - f.made >= FRESH_MS)) out.add(f);
    return out;
  }

  /** It doesn't go by itself any more: whoever listens keeps it, then it's let go here. */
  private void leave(Frame f, String reason) {
    boolean taken = listener.stays(f.json, f.made, f.refused != null ? String.valueOf(f.refused.getMessage()) : reason);
    synchronized (this) {
      if (!taken) {
        f.keptUntil = wallNow() + 60_000;
        return;
      }
      frames.remove(f.id);
      untell(f);
      saveNow();
      notifyAll();
    }
  }

  /** Under the lock: this connection is over. */
  private void drop(String reason, boolean failed) {
    Conn c = conn;
    conn = null;
    if (up || downSince == 0) downSince = clock.getAsLong();
    if (up && clock.getAsLong() - c.readyAt > 5_000) { // It worked: again at once. One that only just opened waits its turn.
      tries = 0;
      nextTry = 0;
    }
    up = false;
    if (!reason.isEmpty()) why = reason;
    if (c != null) c.close();
    notifyAll();
  }

  // ------------------------------------------------------------------ one connection

  private final class Conn implements WebSocket.Listener {
    final long began;
    volatile WebSocket socket;
    boolean ready, ping, over;
    long readyAt, pinged;

    /** When the first thing still unanswered went out (wall clock). */
    long asked;

    /** The number of the last ping: one goes with everything that wants an answer. */
    long pings;

    /** The last ping isn't answered: the other side hasn't read what went before it. */
    boolean unanswered() {
      return ready && socket.ponged < pings;
    }

    /** Since when nothing at all came though something is unanswered (wall clock). */
    long silentSince() {
      return Math.max(asked, socket.lastFrameAt);
    }

    final java.util.Set<String> out = new java.util.HashSet<>();
    long past;

    Conn(long now) {
      began = now;
    }

    void begin() {
      Thread t = new Thread(this::run, "link-out");
      t.setDaemon(true);
      t.start();
    }

    void close() {
      over = true;
      WebSocket s = socket;
      if (s != null) s.close(); // Never waits.
    }

    /** Opens it, then writes what is to go, in order. */
    private void run() {
      try {
        WebSocket s = WebSocket.open("link", address.socket(), Map.of("Authorization", "Bearer " + address.key()), this, (int) CONNECT_MS);
        JSONObject hello;
        synchronized (LinkClient.this) {
          socket = s;
          if (over) {
            s.close();
            return;
          }
          hello = new JSONObject().put("t", "hello").put("v", VERSION).put("app", app).put("version", version).put("device", device)
              .put("box", box.isEmpty() ? JSONObject.NULL : box).put("after", after);
          past = after;
        }
        s.send(hello.toString());
        while (true) {
          String text = null;
          boolean ask = false;
          long number = 0;
          synchronized (LinkClient.this) {
            while (text == null && !ask) {
              if (over) return;
              if (ready) {
                long now = System.currentTimeMillis();
                for (Frame f : frames.values()) {
                  if (f.got || f.refused != null || f.notBefore > now || out.contains(f.id)) continue;
                  out.add(f.id);
                  if (!f.went) {
                    f.went = true;
                    if (f.keep) saveNow();
                  }
                  text = f.json.toString();
                  ask = true;
                  break;
                }
                if (text == null && past < after) {
                  past = after;
                  text = new JSONObject().put("t", "past").put("n", after).toString();
                }
                if (ping) ask = true;
                ping = false;
              }
              if (ask) {
                if (!unanswered()) asked = now();
                number = ++pings;
              }
              if (text == null && !ask) LinkClient.this.wait();
            }
            if (ask) LinkClient.this.notifyAll(); // The keeper watches for an answer.
          }
          if (text != null) s.send(text);
          if (ask) s.ping(number); // Answered at once, also while the other side is busy with it.
        }
      } catch (InterruptedException | JSONException ex) {
        ended(1006, String.valueOf(ex.getMessage()));
      } catch (IOException ex) {
        String m = String.valueOf(ex.getMessage());
        synchronized (LinkClient.this) {
          if (conn != this) return;
          if (m.startsWith("HTTP 401")) block = Block.KEY;
          else if (m.startsWith("HTTP 2") || m.startsWith("HTTP 3") || m.startsWith("HTTP 400") || m.startsWith("HTTP 404") || m.startsWith("HTTP 405") || m.startsWith("HTTP 426") || m.startsWith("not a WebSocket"))
            block = Block.NOT_IT;
          boolean stop = block == Block.NOT_IT && box.isEmpty(); // Once it was the right one, a wrong answer is a passing fault.
          if (block == Block.NOT_IT && !stop) block = Block.NONE;
          drop(m.startsWith("HTTP ") ? m.replaceAll("(?s)^(HTTP \\d{3}).*", "$1") : reason(ex), true);
        }
      }
    }

    private long now() {
      return System.currentTimeMillis();
    }

    @Override
    public void ended(int code, String reason) {
      synchronized (LinkClient.this) {
        if (conn != this) return;
        if (code == REPLACED_CODE) block = Block.REPLACED;
        if (code == VERSION_CODE) block = Block.VERSION;
        drop(block == Block.VERSION && !why.isEmpty() ? why : reason.isEmpty() ? "the connection was lost" : reason, true);
      }
    }

    @Override
    public void message(String text) {
      JSONObject m;
      try {
        m = new JSONObject(text);
      } catch (JSONException ex) {
        NetLog.event("link: not understood", "", "a frame that isn't JSON", "", "");
        return;
      }
      synchronized (LinkClient.this) {
        if (conn != this) return;
        dead = 0;
      }
      switch (m.optString("t")) {
        case "welcome" -> welcomed(this, m);
        case "got" -> got(m.optString("id"));
        case "refused" -> refused(this, m);
        case "state" -> state(str(m, "to"), m.optString("what"), str(m, "why"));
        case "say", "insert", "done", "failed" -> item(this, m);
        default -> NetLog.event("link: unknown", "", Telemetry.code(m.optString("t")), "", "");
      }
    }
  }

  /** Why a connection failed, in few words. */
  static String reason(IOException ex) {
    if (ex instanceof java.net.UnknownHostException) return "address not found";
    if (ex instanceof java.net.SocketTimeoutException) return "no answer";
    if (ex instanceof java.net.ConnectException) return "connection refused";
    if (ex instanceof javax.net.ssl.SSLException) return "no secure connection";
    String m = ex.getMessage();
    return m == null || m.isEmpty() ? "the connection was lost" : m;
  }

  private static String str(JSONObject o, String name) {
    return o.isNull(name) ? "" : o.optString(name);
  }

  // ------------------------------------------------------------------ what comes

  private void welcomed(Conn c, JSONObject m) {
    String key = str(m, "key");
    if (!key.isEmpty()) {
      // Before anything else. When it can't be stored the invitation stays in use: it works until the new key does.
      Address a = Address.parse(address.base() + "/#" + key);
      boolean stored = a != null && listener.key(key);
      if (stored) address = a;
      else NetLog.event("link: new key", "", a == null ? "not a key" : "not stored", "", "");
    }
    List<String> lost = new ArrayList<>(), accepts = new ArrayList<>();
    synchronized (this) {
      if (conn != c || c.ready) return;
      String now = m.optString("box");
      if (!now.equals(box)) {
        // Another mailbox: what was awaited from the old one never comes.
        lost.addAll(open.keySet());
        says.clear();
        box = now;
        after = m.optLong("n");
        saveNow();
      }
      c.past = after;
    }
    JSONArray a = m.optJSONArray("accepts");
    for (int i = 0; a != null && i < a.length(); i++) accepts.add(a.optString(i));
    listener.welcome(str(m, "name"), str(m, "open"), accepts);
    for (String id : lost) failed(id, "it was set up anew and no longer has this message", true);
    synchronized (this) {
      if (conn != c) return;
      c.ready = true;
      c.readyAt = c.pinged = clock.getAsLong();
      up = true;
      block = Block.NONE;
      why = "";
      notifyAll();
    }
  }

  /** How far a message is: one that waits may get its answer hours from now. */
  private void state(String to, String what, String why) {
    synchronized (this) {
      if (open.containsKey(to)) {
        if (what.equals("waiting")) {
          if (!why.equals(waits.put(to, why))) saveSoon();
        } else if (waits.remove(to) != null) {
          open.put(to, wallNow()); // It goes on: from now on an answer can come.
          saveSoon();
        }
      }
    }
    listener.state(to, what, why);
  }

  /** Why the answer to this message waits, as last heard ("" without a reason); null when it doesn't. */
  synchronized String waits(String id) {
    return waits.get(id);
  }

  private void failed(String id, String reason, boolean again) {
    listener.failed(id, reason, again);
    synchronized (this) {
      open.remove(id);
      waits.remove(id);
      saveNow();
      notifyAll();
    }
  }

  private void got(String id) {
    Frame f;
    boolean waited;
    synchronized (this) {
      f = frames.get(id);
      if (f == null) return;
      f.got = true;
      frames.remove(id);
      there.put(id, true);
      if (f.said()) open.put(id, System.currentTimeMillis());
      saveNow();
      waited = f.waiters > 0 || f.mine;
      notifyAll();
    }
    sent(f, "there");
    if (!waited && f.said()) listener.arrived(f.json, f.made);
  }

  /** What became of something sent, in the technical log: its kind, ID and time, never its words. */
  private static void sent(Frame f, String result) {
    NetLog.event("link send", "", result, f.id, f.json.optString("t") + ", " + (System.currentTimeMillis() - f.made) + " ms");
  }

  private void refused(Conn c, JSONObject m) {
    String id = str(m, "id"), reason = str(m, "why");
    boolean again = m.optBoolean("again");
    synchronized (this) {
      if (id.isEmpty()) { // Not a message: this app as it is. Its close follows.
        if (!again) block = Block.VERSION;
        why = reason;
        if (conn == c) drop(reason, true);
        return;
      }
      Frame f = frames.get(id);
      if (f == null) return;
      sent(f, "refused" + (reason.isEmpty() ? "" : ": " + reason));
      boolean retry = again && !f.said() && f.keep;
      if (retry) {
        f.notBefore = System.currentTimeMillis() + 30_000;
        c.out.remove(id);
      } else {
        f.refused = new Refused(reason.isEmpty() ? "refused" : reason, again);
        if (f.keep && !f.said()) frames.remove(id);
        else f.went = false;
        saveNow();
      }
      notifyAll();
    }
  }

  private void item(Conn c, JSONObject m) {
    long n = m.optLong("n");
    String t = m.optString("t"), to = str(m, "to"), text = m.optString("text"), of = str(m, "call");
    synchronized (this) {
      if (conn != c || n <= after) return;
      if (t.equals("say")) {
        // Written down before it can play: what the app is stopped over isn't taken for heard.
        if (!call.isEmpty() && of.equals(call)) says.put(n, "");
        after = n;
        saveNow();
      }
    }
    switch (t) {
      case "say" -> listener.say(n, to, of, text, m.optLong("at"));
      case "insert" -> {
        if (!listener.insert(n, to, str(m, "title"), text, m.optLong("at"))) {
          synchronized (this) {
            if (conn == c) {
              nextTry = clock.getAsLong() + AGAIN_MS[AGAIN_MS.length - 1];
              drop("a text couldn't be stored on this device", true);
            }
          }
          return;
        }
      }
      case "done" -> listener.done(to);
      default -> listener.failed(to, str(m, "why"), m.optBoolean("again"));
    }
    synchronized (this) {
      if (t.equals("done") || t.equals("failed")) {
        open.remove(to);
        waits.remove(to);
      }
      after = Math.max(after, n); // After it was taken: rather twice than never (those who take it know it by n).
      saveNow();
      notifyAll();
    }
  }

  // ------------------------------------------------------------------ what goes

  private JSONObject frame(String t, String id) throws JSONException {
    return new JSONObject().put("t", t).put("id", id);
  }

  /** Under the lock: from here on it goes by itself (keep: also after a restart). */
  private void put(Frame f) throws IOException {
    frames.put(f.id, f);
    if (conn != null) conn.out.remove(f.id); // Refused or given up before, on this very connection: it goes again.
    if (f.keep)
      try {
        save(f.said());
      } catch (IOException ex) {
        frames.remove(f.id);
        throw ex;
      }
    act();
  }

  record Missed(long n, String upTo) {}

  /** Under the lock: those of the call that aren't told yet; they're told with this. */
  private JSONArray tell(List<Missed> missed) throws JSONException {
    JSONArray out = new JSONArray();
    for (Missed m : missed)
      if (says.containsKey(m.n())) {
        says.remove(m.n());
        out.put(new JSONObject().put("n", m.n()).put("upTo", m.upTo() == null ? JSONObject.NULL : m.upTo()));
      }
    return out;
  }

  /** He finished: it's kept until the other side has it. The same id again is the same message. */
  synchronized void said(String id, String from, String ofCall, String text, long at, List<Missed> missed, JSONArray parts, JSONArray files, boolean keep) throws IOException {
    if (there.containsKey(id)) return;
    if (frames.containsKey(id)) {
      act();
      return;
    }
    try {
      java.util.TreeMap<Long, String> before = new java.util.TreeMap<>(says);
      JSONObject f = frame("said", id).put("from", from).put("call", ofCall.isEmpty() ? JSONObject.NULL : ofCall).put("text", text).put("at", at);
      JSONArray m = tell(missed);
      if (m.length() > 0) f.put("missed", m);
      if (parts != null && parts.length() > 0) f.put("parts", parts);
      if (files != null && files.length() > 0) f.put("files", files);
      try {
        Frame frame = new Frame(f, System.currentTimeMillis(), keep);
        frame.mine = true;
        put(frame);
      } catch (IOException ex) {
        says.clear();
        says.putAll(before);
        throw ex;
      }
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  synchronized void report(String id, String text, JSONArray files) throws IOException {
    if (frames.containsKey(id)) return;
    try {
      JSONObject f = frame("report", id).put("text", text);
      if (files != null && files.length() > 0) f.put("files", files);
      put(new Frame(f, System.currentTimeMillis(), false));
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** Technical data, in the app's envelope: its fields go beside "events". */
  synchronized void data(String id, JSONObject envelope) throws IOException {
    if (frames.containsKey(id)) return;
    try {
      put(new Frame(new JSONObject(envelope.toString()).put("t", "data").put("id", id), System.currentTimeMillis(), false));
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** The hold a call has on the connection. */
  static final String CALL = "call";

  /** A call begins. One the app was stopped in ends first. */
  synchronized void callStarted(String id, long at) throws IOException {
    callLost();
    call = id;
    says.clear();
    try {
      put(new Frame(frame("call", newId()).put("call", id).put("state", "started").put("at", at), System.currentTimeMillis(), true));
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
    hold(CALL, 0);
  }

  /**
   * The call is over. missed: how far the items not heard to the end were heard; the others of the
   * call weren't at all. If the other side never heard it start, it needn't hear of its end. Returns
   * the frame's ID to wait for, "" when there is nothing to tell.
   */
  synchronized String callEnded(String id, long at, List<Missed> missed) throws IOException {
    if (!call.equals(id)) return "";
    for (Missed m : missed) if (says.containsKey(m.n())) says.put(m.n(), m.upTo());
    return endCall(at);
  }

  /** At the app's start: a call it was stopped in is over. */
  synchronized void callLost() throws IOException {
    if (!call.isEmpty() && !holds.containsKey(CALL)) endCall(0);
  }

  /** The app reads this item aloud now: how far it came isn't known, should the app be stopped meanwhile. */
  synchronized void reading(long n) {
    if (!says.containsKey(n)) return;
    says.put(n, null);
    saveSoon();
  }

  private String endCall(long at) throws IOException {
    Frame started = null;
    boolean said = false;
    for (Frame f : frames.values()) {
      if (f.json.optString("t").equals("call") && f.json.optString("call").equals(call) && f.json.optString("state").equals("started")) started = f;
      if (f.said() && f.json.optString("call").equals(call)) said = true;
    }
    String was = call;
    if (started != null && !started.went && !said) {
      frames.remove(started.id);
      call = "";
      says.clear();
      saveNow();
      return "";
    }
    try {
      List<Missed> all = new ArrayList<>();
      for (Map.Entry<Long, String> x : says.entrySet()) all.add(new Missed(x.getKey(), x.getValue()));
      JSONObject f = frame("call", newId()).put("call", was).put("state", "ended").put("at", at == 0 ? JSONObject.NULL : at).put("missed", tell(all));
      call = "";
      put(new Frame(f, System.currentTimeMillis(), true));
      return f.getString("id");
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    } catch (IOException ex) {
      call = was; // It's told at the next start.
      throw ex;
    }
  }

  /** Read aloud to the end, or he took it. */
  synchronized void heard(long n) {
    if (n <= 0) return;
    says.remove(n);
    try {
      Frame f = new Frame(frame("heard", newId()).put("ns", new JSONArray().put(n)), System.currentTimeMillis(), true);
      frames.put(f.id, f);
      saveSoon();
      act();
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /**
   * Waits until the other side has it. Throws Refused, or, when that takes longer (goneMs without a
   * connection, ms in all), Later: kept, it goes by itself; not kept, it doesn't go any more.
   */
  void await(String id, long goneMs, long ms) throws Exception {
    long until = clock.getAsLong() + ms;
    synchronized (this) {
      Frame f = frames.get(id);
      if (f == null) return; // It went meanwhile.
      f.waiters++;
      try {
        while (true) {
          if (f.got) return;
          if (f.refused != null) {
            if (!f.keep) frames.remove(id);
            throw f.refused;
          }
          long now = clock.getAsLong(), left = until - now;
          if (!up) {
            boolean stuck = block != Block.NONE && conn == null;
            left = stuck ? 0 : Math.min(left, why.isEmpty() ? left : Math.max(downSince, until - ms) + goneMs - now);
          }
          if (left <= 0 || stopped) {
            if (!f.keep) frames.remove(id);
            f.mine = false;
            throw new Later(up || why.isEmpty() ? "no answer" : why);
          }
          wait(Math.min(left, 1_000));
        }
      } finally {
        f.waiters--;
        notifyAll();
      }
    }
  }

  /** A refused message is in his hands again (its words are kept there): what it told of items not heard is untold. */
  synchronized void back(String id) {
    Frame f = frames.get(id);
    if (f == null || f.refused == null) return;
    frames.remove(id);
    untell(f);
    saveNow();
  }

  /** Under the lock: a message didn't arrive, so neither did what it told of items not heard. */
  private void untell(Frame f) {
    JSONArray m = f.json.optJSONArray("missed");
    if (!call.isEmpty() && f.json.optString("call").equals(call))
      for (int i = 0; m != null && i < m.length(); i++) says.put(m.optJSONObject(i).optLong("n"), m.optJSONObject(i).isNull("upTo") ? null : m.optJSONObject(i).optString("upTo"));
  }

  /** A refused message whose words nobody has any more: the listener keeps it (stays). */
  synchronized void leaveIt(String id) {
    Frame f = frames.get(id);
    if (f == null) return;
    f.mine = false;
    untell(f);
    f.json.remove("missed");
    saveSoon();
  }

  /** He doesn't want it sent any more. */
  synchronized void take(String id) {
    Frame f = frames.remove(id);
    if (f == null) return;
    untell(f);
    saveNow();
    notifyAll();
  }

  boolean giveUp(String reason) {
    List<Frame> left = new ArrayList<>();
    synchronized (this) {
      for (Frame f : frames.values()) if (f.keep && f.said()) left.add(f);
    }
    for (Frame f : left) leave(f, reason);
    synchronized (this) {
      for (Frame f : left) if (frames.containsKey(f.id)) return false;
    }
    return true;
  }

  /** Waits until everything kept went, or ms are over. */
  void flush(long ms) throws InterruptedException {
    hold("flush", ms);
    long until = clock.getAsLong() + ms;
    synchronized (this) {
      while (pending() && !stopped && block == Block.NONE) {
        long left = until - clock.getAsLong();
        if (left <= 0) break;
        wait(Math.min(left, 1_000));
      }
    }
    release("flush");
  }

  // ------------------------------------------------------------------ files

  /** Stores a file on the other side, for a message that names it. */
  void upload(String id, byte[] data, String type) throws IOException {
    NetLog.request(
        "link file", "PUT", address.file(id),
        net -> {
          java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(address.file(id)).openConnection();
          long[] moved = {System.nanoTime()};
          boolean[] over = {false};
          // Android's HTTP has no limit on writing: one that stands still is broken off.
          Thread watch =
              new Thread(
                  () -> {
                    synchronized (moved) {
                      while (!over[0]) {
                        long left = OpenRouter.STALL_MS - (System.nanoTime() - moved[0]) / 1_000_000;
                        if (left <= 0) {
                          c.disconnect();
                          return;
                        }
                        try {
                          moved.wait(left);
                        } catch (InterruptedException ex) {
                          return;
                        }
                      }
                    }
                  },
                  "link-file");
          watch.setDaemon(true);
          try {
            c.setConnectTimeout(15_000);
            c.setReadTimeout(60_000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("PUT");
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", "Bearer " + address.key());
            c.setRequestProperty("Content-Type", type);
            c.setFixedLengthStreamingMode(data.length);
            net.sent(data.length);
            watch.start();
            try (java.io.OutputStream out = c.getOutputStream()) {
              for (int i = 0; i < data.length; i += 16_384) {
                out.write(data, i, Math.min(16_384, data.length - i));
                synchronized (moved) {
                  moved[0] = System.nanoTime();
                }
              }
            }
            synchronized (moved) {
              over[0] = true;
              moved.notifyAll();
            }
            int status = c.getResponseCode();
            net.status(status);
            if (status >= 300) throw new FileRefused(status);
            return null;
          } finally {
            synchronized (moved) {
              over[0] = true;
              moved.notifyAll();
            }
            c.disconnect();
          }
        });
  }

  /** The other side answered, but didn't take a file. */
  static final class FileRefused extends IOException {
    final int status;

    FileRefused(int status) {
      super("HTTP " + status);
      this.status = status;
    }
  }
}
