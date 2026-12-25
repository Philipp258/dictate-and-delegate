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
 * is (protocol version 1 of dd-link). It opens a WebSocket while something needs it
 * (holds, messages on their way, answers awaited), keeps what goes out until the other side has it on
 * its disk ("got"), sends it again with the same ID after a drop, and reads what comes back by number,
 * so nothing is lost and nothing comes twice. No Android in here.
 *
 * <p>Locks: only this object's; nothing is called from while it's held, and the disk is written
 * outside of it (write), so neither the screen nor the voice ever waits for storage.
 */
final class LinkClient {
  /** Where the state is kept across restarts of the app: one JSON text. */
  interface Disk {
    String load() throws IOException;

    /** hard: also safe from a power cut (your words); else as soon as the system writes it. */
    void save(String state, boolean hard) throws IOException;
  }

  /** What comes, in order, on one thread at a time. */
  interface Listener {
    /** The link was an invitation, which works once: from now on this key counts. True: it's stored. */
    boolean key(String key);

    void welcome(String name, String open, List<String> accepts);

    /** The connection is there again, or gone (why) for longer than a moment. */
    void connection(boolean up, String why);

    /**
     * To be read aloud, if its call is the one going on. late: news from while there was no
     * connection, and you have said something since that the other side didn't have yet.
     */
    void say(long n, String to, String call, String text, long at, boolean late);

    /** False: it couldn't be kept, so it's handed over again later. */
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

    /** Something of a meeting (by its ID) is there, or (why, else null) will not be ("": it waited too long). */
    void meeting(String id, String why);

    /** The page of a meeting changed: the file to fetch it from (download). */
    void page(String meeting, String file, String open);
  }

  /** An address and its key, from the one link the user gets. */
  record Address(String base, String key) {
    /** The scheme that opens the app: the link with this instead of https. */
    static final String SCHEME = BuildConfig.SCHEME;

    /** null when it isn't a complete link. */
    static Address parse(String link) {
      String l = link == null ? "" : link.trim();
      // The normal app's links too: pasted into the beta they mean the same.
      for (String scheme : new String[] {SCHEME, "dictate-delegate"})
        if (l.regionMatches(true, 0, scheme + "://", 0, scheme.length() + 3)) l = "https" + l.substring(scheme.length());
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

  /** The slowest line that still counts as one: 4 KB a second. */
  static final int SLOW_BYTES_PER_MS = 4;

  /** What couldn't be kept is tried again after this. */
  static volatile long KEEP_AGAIN_MS = 60_000;

  /** The other side keeps nothing longer than this: nobody needs to hear then what became of it. */
  static final long GONE_FOR_GOOD_MS = 14 * 24 * 60 * 60_000L;

  /** A drop shorter than this isn't worth a word. */
  static volatile long GONE_MS = 2_000;

  /** Answers are waited for on the open connection this long. */
  static volatile long AWAIT_MS = 10 * 60_000;

  /** With no call on, what you said goes by itself only this long (NoteFlow.AUTO_MS). */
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

    /** Somebody's words, a meeting's too. */
    boolean words() {
      return said() || json.optString("t").equals("transcript");
    }

    /** The meeting it belongs to, "" for none. */
    String meeting() {
      return json.optString("meeting");
    }

    /** Large and in no hurry: nothing you said waits behind it. */
    boolean extra() {
      String t = json.optString("t");
      return t.equals("data") || t.equals("report");
    }

    /** Its size, once it went out. */
    int size;
  }

  // The state, all under this object's lock.
  private String box = "";

  /** The newest item taken; and those before it that couldn't be kept (its text null after a restart: it comes again). */
  private long seen, keepAgain;
  private final java.util.TreeMap<Long, JSONObject> unkept = new java.util.TreeMap<>();

  private final Map<String, Frame> frames = new LinkedHashMap<>();
  /** The latest messages that are there: "got" may come before whoever sent one waits for it. */
  private final Map<String, Boolean> there =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
          return size() > 100;
        }
      };
  /** The latest messages answered to the end: sent again (their "got" was lost), nothing more is to come. Kept over a restart. */
  private final java.util.Set<String> answered = new java.util.LinkedHashSet<>();

  /** Messages you let go that had gone out already: if an answer comes, they were there after all. */
  private final Map<String, Frame> letGo =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Frame> eldest) {
          return size() > 20;
        }
      };

  /** Messages the other side has, whose answer isn't complete: ID → when (wall clock). */
  private final Map<String, Long> open = new LinkedHashMap<>();
  /** Those of them whose answer waits, as the other side last said: why. */
  private final Map<String, String> waits = new java.util.HashMap<>();
  /** The call going on ("" none), and earlier ones whose end wasn't told yet (its last words are on their way). */
  private String call = "";
  private final java.util.Set<String> ending = new java.util.LinkedHashSet<>();

  /** What of an item of a call was heard ("" nothing, null not known). */
  private record Say(String call, String upTo) {}

  /** The items of those calls that weren't heard to the end nor reported. */
  private final java.util.TreeMap<Long, Say> says = new java.util.TreeMap<>();

  private final Map<String, Long> holds = new java.util.HashMap<>();
  private Conn conn;
  private Thread keeper;
  private boolean stopped, told = true;
  /** Counts the changes of the state: how many there were, are on the disk, and were tried by the keeper. */
  private long changed, tried;
  private volatile long stored;
  private int tries, dead;
  private long nextTry;
  // Read without the lock: the screen asks every second.
  private volatile boolean up;
  private volatile long downSince;
  private volatile String why = "";
  private volatile Block block = Block.NONE;

  /** Why the stored state couldn't be read: what had waited in it is gone. null: it was. */
  final String broken;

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
    String unreadable = null;
    if (saved != null && !saved.isEmpty()) try {
      JSONObject o = new JSONObject(saved);
      box = o.optString("box");
      seen = Math.max(o.optLong("after"), o.optLong("seen"));
      JSONArray u = o.optJSONArray("unkept"), e = o.optJSONArray("ending"), d = o.optJSONArray("answered");
      for (int i = 0; d != null && i < d.length(); i++) {
        answered.add(d.getString(i));
        there.put(d.getString(i), true);
      }
      for (int i = 0; u != null && i < u.length(); i++) unkept.put(u.getLong(i), null);
      for (int i = 0; e != null && i < e.length(); i++) ending.add(e.getString(i));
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
      for (int i = 0; s != null && i < s.length(); i++) {
        JSONObject x = s.getJSONObject(i);
        says.put(x.getLong("n"), new Say(x.optString("call", call), x.isNull("upTo") ? null : x.getString("upTo")));
      }
    } catch (JSONException ex) {
      // Rather a link that begins anew than one that never works again.
      unreadable = String.valueOf(ex.getMessage());
      NetLog.event("link: state not readable", "", "begins anew", "", "");
      box = call = "";
      answered.clear();
      there.clear();
      seen = 0;
      unkept.clear();
      frames.clear();
      open.clear();
      waits.clear();
      ending.clear();
      says.clear();
    }
    broken = unreadable;
  }

  /** Under the lock: the number everything before and with it is done with. */
  private long past() {
    return unkept.isEmpty() ? seen : unkept.firstKey() - 1;
  }

  /** Under the lock. */
  private String state() {
    try {
      JSONArray f = new JSONArray(), s = new JSONArray();
      for (Frame x : frames.values())
        if (x.keep) f.put(new JSONObject().put("f", x.json).put("made", x.made).put("went", x.went).putOpt("refused", x.refused == null ? null : String.valueOf(x.refused.getMessage())));
      for (Map.Entry<Long, Say> x : says.entrySet())
        s.put(new JSONObject().put("n", x.getKey()).put("call", x.getValue().call()).put("upTo", x.getValue().upTo() == null ? JSONObject.NULL : x.getValue().upTo()));
      return new JSONObject().put("box", box).put("after", past()).put("seen", seen).put("unkept", new JSONArray(unkept.keySet())).put("call", call).put("ending", new JSONArray(ending)).put("frames", f)
          .put("open", new JSONObject(open)).put("waits", new JSONObject(waits)).put("answered", new JSONArray(answered)).put("says", s).toString();
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** Held while the state is written: one at a time, the newest last. Taken before this object's lock, never while holding it. */
  private final Object writing = new Object();

  /** Writes the state, if it isn't on the disk as it is. Never under the lock. Throws when it couldn't be. */
  private void write() throws IOException {
    synchronized (writing) {
      long now;
      String state;
      boolean words = false; // What you said must survive a power cut too, in every file that replaces the last.
      synchronized (this) {
        if (stopped || stored >= changed) return;
        now = tried = changed;
        for (Frame f : frames.values()) if (f.keep && f.words()) words = true;
        state = state();
      }
      disk.save(state, words);
      stored = now; // Only here, under "writing".
    }
  }

  /** The same, where what isn't written now is written with the next change (it's only read again after a restart). */
  private void writeNow() {
    try {
      write();
    } catch (IOException ex) {
      NetLog.event("link: state not stored", "", String.valueOf(ex.getMessage()), "", "");
    }
  }

  /** Under the lock: the state changed. Written by the keeper in a moment, unless write is called sooner. */
  private void change() {
    changed++;
    notifyAll();
  }

  static String newId() {
    byte[] b = new byte[12];
    new java.security.SecureRandom().nextBytes(b);
    return "m" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  // ------------------------------------------------------------------ who needs the connection

  /** Something needs the connection for ms (0: until release). It's something you did: a stopped connection starts again. */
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

  /** Under the lock: you did something that needs it now. */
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
  void stop() {
    synchronized (this) {
      stopped = true;
      if (conn != null) drop("closed", false);
      notifyAll();
    }
    synchronized (writing) {
      // From here on nothing is written any more: its file can go.
    }
  }

  boolean connected() {
    return up;
  }

  /** Why there's no connection right now; "" while there is one. */
  String why() {
    return up ? "" : why;
  }

  Block block() {
    return block;
  }

  /** A connection was tried and didn't come about, or broke, and isn't back. */
  boolean gone() {
    return !up && (block != Block.NONE || !why.isEmpty() && clock.getAsLong() - downSince >= GONE_MS);
  }

  /** Messages whose answers aren't complete, as far as the app knows, or a text that couldn't be kept. */
  synchronized boolean awaits() {
    return !open.isEmpty() || !unkept.isEmpty();
  }

  /** Something kept here hasn't arrived yet. */
  synchronized boolean pending() {
    for (Frame f : frames.values()) if (f.refused == null) return true;
    return false;
  }

  /** What was said in this meeting isn't sent any more, as far as it hasn't gone (that it began and is over still is). */
  void forgetWords(String meeting) {
    synchronized (this) {
      if (frames.values().removeIf(f -> f.meeting().equals(meeting) && f.json.optString("t").equals("transcript"))) change();
    }
    writeNow();
  }

  /** Something of this meeting is still on its way. */
  synchronized boolean going(String meeting) {
    for (Frame f : frames.values()) if (f.meeting().equals(meeting)) return true;
    return false;
  }

  /** How long the newest of it has waited, ms: an old leftover doesn't set the pace for what you just said. */
  synchronized long waiting() {
    long newest = 0;
    for (Frame f : frames.values()) if (f.refused == null) newest = Math.max(newest, f.made);
    return Math.max(0, wallNow() - newest);
  }

  /** It went out and wasn't confirmed: it may be there. */
  synchronized boolean mayBeThere(String id) {
    Frame f = frames.get(id);
    return f != null && f.went;
  }

  /** It's here to go by itself, or arrived since the app started. */
  synchronized boolean has(String id) {
    return frames.containsKey(id) || there.containsKey(id);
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
      List<JSONObject> again = new ArrayList<>();
      boolean write;
      synchronized (this) {
        if (stopped) return;
        write = changed > tried;
        old = tooOld();
        if (!unkept.isEmpty() && clock.getAsLong() >= keepAgain) {
          keepAgain = clock.getAsLong() + KEEP_AGAIN_MS;
          for (JSONObject x : unkept.values()) if (x != null) again.add(x);
        }
      }
      if (write) writeNow();
      for (Frame f : old) leave(f, "");
      for (JSONObject x : again) if (insert(x)) kept(x.optLong("n"));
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
            // Open, and no welcome: as dead as one that goes silent later.
            long until = c.greeted == 0 ? c.began + CONNECT_MS : c.greeted + ANSWER_MS[Math.min(dead, ANSWER_MS.length - 1)];
            if (now >= until) {
              if (c.greeted != 0) dead++;
              drop("no answer", true);
            } else next = until;
          } else {
            long quiet = wall - c.socket.lastFrameAt;
            answered(c);
            long answer = ANSWER_MS[Math.min(dead, ANSWER_MS.length - 1)] + underWay(c);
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
        for (JSONObject x : unkept.values()) if (x != null) next = Math.min(next, Math.max(now + 1, keepAgain));
        for (Frame f : frames.values()) if (f.notBefore > wallNow()) next = Math.min(next, now + f.notBefore - wallNow());
        for (Frame f : frames.values()) if (f.keptUntil > wallNow()) next = Math.min(next, now + f.keptUntil - wallNow());
        if (start == null && tell == null && changed <= tried && tooOld().isEmpty()) {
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

  /** Under the lock: everything asked on this connection was answered, so it isn't a dead one. */
  private void answered(Conn c) {
    if (c.ready && c.pings > 0 && !c.unanswered()) dead = 0;
  }

  /** Under the lock: how much longer an answer may take for what is on its way on a slow line. What you said doesn't wait that long for the rest. */
  private long underWay(Conn c) {
    long words = 0, extra = 0;
    boolean waiting = false;
    for (Frame f : frames.values()) {
      if (f.refused != null || f.notBefore > wallNow()) continue;
      if (!f.extra()) waiting = true;
      if (!c.out.contains(f.id)) continue;
      if (f.extra()) extra += f.size;
      else words += f.size;
    }
    return Math.min(35_000, (waiting ? words : words + extra) / SLOW_BYTES_PER_MS);
  }

  private static long wallNow() {
    return System.currentTimeMillis();
  }

  /** Under the lock: what you said that was refused with nobody waiting for it, or has waited too long, unless its call is still on. */
  private List<Frame> tooOld() {
    List<Frame> out = new ArrayList<>();
    if (frames.values().removeIf(f -> f.keep && !f.said() && f.meeting().isEmpty() && wallNow() - f.made >= GONE_FOR_GOOD_MS)) change();
    boolean on = holds.containsKey(CALL);
    for (Frame f : frames.values())
      if (!f.meeting().isEmpty() && wallNow() - f.made >= GONE_FOR_GOOD_MS) out.add(f);
      else if (f.keep && f.said() && f.waiters == 0 && !f.mine && wallNow() >= f.keptUntil && (f.refused != null || !(on && f.json.optString("call").equals(call)) && wallNow() - f.made >= FRESH_MS)) out.add(f);
    return out;
  }

  /** It doesn't go by itself any more: whoever listens keeps it, then it's let go here. */
  private void leave(Frame f, String reason) {
    boolean meeting = !f.meeting().isEmpty(), taken = meeting || listener.stays(f.json, f.made, f.refused != null ? String.valueOf(f.refused.getMessage()) : reason);
    synchronized (this) {
      if (!taken) {
        f.keptUntil = wallNow() + KEEP_AGAIN_MS;
        return;
      }
      frames.remove(f.id);
      if (!meeting) untell(f);
      change();
    }
    writeNow();
    if (meeting) listener.meeting(f.id, reason);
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

    /** When it was open and hello went out; 0: not yet. */
    long greeted;
    long readyAt, pinged;

    /** The newest item when it opened: up to this one they are from before it. */
    long newest;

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
              .put("box", box.isEmpty() ? JSONObject.NULL : box).put("after", past());
          past = past();
          greeted = clock.getAsLong();
          LinkClient.this.notifyAll(); // The keeper watches for the welcome.
        }
        s.send(hello.toString());
        while (true) {
          String text = null;
          boolean ask = false, first = false;
          long number = 0;
          synchronized (LinkClient.this) {
            while (text == null && !ask) {
              if (over) return;
              if (ready) {
                long now = System.currentTimeMillis();
                Frame go = null;
                for (Frame f : frames.values()) {
                  if (f.got || f.refused != null || f.notBefore > now || out.contains(f.id)) continue;
                  if (go == null || go.extra() && !f.extra()) go = f;
                  if (!go.extra()) break;
                }
                if (go != null) {
                  out.add(go.id);
                  if (!go.went) {
                    go.went = true;
                    if (go.keep) change();
                    first = go.keep && go.json.optString("t").equals("call"); // Whether its end must be told hangs on it.
                  }
                  text = go.json.toString();
                  go.size = text.length();
                  ask = true;
                }
                if (text == null && past < past()) {
                  past = past();
                  text = new JSONObject().put("t", "past").put("n", past).toString();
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
          if (first) writeNow();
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
        drop(block == Block.VERSION && !why.isEmpty() ? why : block == Block.REPLACED ? "another device uses this link now" : reason.isEmpty() ? "the connection was lost" : reason, true);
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
        answered(this);
      }
      switch (m.optString("t")) {
        case "welcome" -> welcomed(this, m);
        case "got" -> got(m.optString("id"));
        case "refused" -> refused(this, m);
        case "state" -> state(str(m, "to"), m.optString("what"), str(m, "why"));
        case "say", "insert", "done", "failed", "page" -> item(this, m);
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
    List<JSONObject> texts = new ArrayList<>(); // Of the old mailbox, not stored yet: a last try.
    synchronized (this) {
      if (conn != c || c.ready) return;
      String now = m.optString("box");
      if (!now.equals(box)) {
        // Another mailbox: what was awaited from the old one never comes.
        lost.addAll(open.keySet());
        says.clear();
        box = now;
        seen = m.optLong("n");
        for (JSONObject x : unkept.values()) if (x != null) texts.add(x);
        unkept.clear();
        change();
      }
      c.newest = m.optLong("n");
      c.past = past();
    }
    writeNow();
    JSONArray a = m.optJSONArray("accepts");
    for (int i = 0; a != null && i < a.length(); i++) accepts.add(a.optString(i));
    listener.welcome(str(m, "name"), str(m, "open"), accepts);
    for (JSONObject x : texts) if (!insert(x)) NetLog.event("link: a text not stored", "", "its mailbox is gone", "", "");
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
          if (!why.equals(waits.put(to, why))) change();
        } else if (waits.remove(to) != null) {
          open.put(to, wallNow()); // It goes on: from now on an answer can come.
          change();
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
      change();
    }
    writeNow();
  }

  private void got(String id) {
    Frame f;
    boolean waited;
    synchronized (this) {
      f = frames.get(id);
      if (f == null || f.refused != null) return;
      f.got = true;
      frames.remove(id);
      there.put(id, true);
      if (f.said() && !answered.contains(id)) open.put(id, System.currentTimeMillis());
      change();
      waited = f.waiters > 0 || f.mine;
    }
    writeNow();
    sent(f, "there");
    if (!waited && f.said()) listener.arrived(f.json, f.made);
    if (!f.meeting().isEmpty()) listener.meeting(id, null);
  }

  /** What became of something sent, in the technical log: its kind, ID and time, never its words. */
  private static void sent(Frame f, String result) {
    NetLog.event("link send", "", result, f.id, f.json.optString("t") + ", " + (System.currentTimeMillis() - f.made) + " ms");
  }

  private void refused(Conn c, JSONObject m) {
    String id = str(m, "id"), reason = str(m, "why");
    boolean again = m.optBoolean("again"), lost;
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
      // What was said in a meeting goes again with its next part, not by itself.
      boolean retry = again && !f.said() && f.keep && !f.json.optString("t").equals("transcript");
      if (retry) {
        f.notBefore = System.currentTimeMillis() + 30_000;
        c.out.remove(id);
      } else {
        f.refused = new Refused(reason.isEmpty() ? "refused" : reason, again);
        // What you said stays till someone has it (back, stays); the rest is over.
        // What isn't kept has someone waiting for it (await), who takes it away.
        if (f.keep && !f.said()) frames.remove(id);
        else f.went = false;
        change();
      }
      lost = !retry && !f.meeting().isEmpty();
      notifyAll();
    }
    writeNow();
    if (lost) listener.meeting(id, reason.isEmpty() ? "refused" : reason);
  }

  private void item(Conn c, JSONObject m) {
    long n = m.optLong("n");
    String t = m.optString("t"), to = str(m, "to"), of = str(m, "call");
    boolean say = t.equals("say"), late = false;
    synchronized (this) {
      if (conn != c || n <= seen && !unkept.containsKey(n)) return;
      if (say) {
        // Written down before it can play: what the app is stopped over isn't taken for heard.
        if (!of.isEmpty() && (of.equals(call) || ending.contains(of))) says.put(n, new Say(of, ""));
        seen = Math.max(seen, n);
        change();
        if (to.isEmpty() && n <= c.newest) for (Frame f : frames.values()) if (f.said() && f.refused == null && f.json.optString("call").equals(of)) late = true;
      }
    }
    if (say) writeNow();
    if (!to.isEmpty()) {
      got(to); // What is answered is there: its "got" was lost with a connection.
      Frame gone;
      synchronized (this) {
        there.put(to, true); // Also one nobody waits for here any more: not sent again.
        gone = letGo.remove(to);
      }
      if (gone != null) listener.arrived(gone.json, gone.made);
    }
    boolean kept = true;
    switch (t) {
      case "say" -> listener.say(n, to, of, m.optString("text"), m.optLong("at"), late);
      case "insert" -> kept = insert(m);
      case "done" -> listener.done(to);
      case "page" -> listener.page(str(m, "meeting"), str(m, "file"), str(m, "open"));
      default -> listener.failed(to, str(m, "why"), m.optBoolean("again"));
    }
    synchronized (this) {
      if (t.equals("done") || t.equals("failed")) {
        open.remove(to);
        waits.remove(to);
        if (!to.isEmpty() && answered.add(to) && answered.size() > 50) answered.remove(answered.iterator().next());
      }
      // After it was taken: rather twice than never (those who take it know it by n). One that
      // couldn't be kept holds up nothing behind it.
      if (!kept) {
        unkept.put(n, m);
        keepAgain = clock.getAsLong() + KEEP_AGAIN_MS;
      }
      seen = Math.max(seen, n);
      change();
    }
    if (kept) kept(n);
    writeNow();
  }

  private boolean insert(JSONObject m) {
    return listener.insert(m.optLong("n"), str(m, "to"), str(m, "title"), m.optString("text"), m.optLong("at"));
  }

  /** A text that couldn't be kept before is now. */
  private synchronized void kept(long n) {
    if (!unkept.containsKey(n)) return;
    unkept.remove(n);
    change();
  }

  // ------------------------------------------------------------------ what goes

  private JSONObject frame(String t, String id) throws JSONException {
    return new JSONObject().put("t", t).put("id", id);
  }

  /** Under the lock: from here on it goes by itself; one that is kept also after a restart, once it's written (write). */
  private void put(Frame f) {
    frames.put(f.id, f);
    if (conn != null) conn.out.remove(f.id); // Refused or given up before, on this very connection: it goes again.
    if (f.keep) change();
    act();
  }

  /** An item you didn't hear to its end: the words you did hear ("" none, null: not known). */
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

  /** You finished: it's kept until the other side has it. The same id again is the same message. Throws when it couldn't be kept. */
  void said(String id, String from, String ofCall, String text, long at, List<Missed> missed, JSONArray parts, JSONArray files, boolean keep) throws IOException {
    Frame frame;
    synchronized (this) {
      if (there.containsKey(id)) return;
      if (frames.containsKey(id)) {
        act();
        return;
      }
      try {
        JSONObject f = frame("said", id).put("from", from).put("call", ofCall.isEmpty() ? JSONObject.NULL : ofCall).put("text", text).put("at", at);
        JSONArray m = tell(missed);
        if (m.length() > 0) f.put("missed", m);
        if (parts != null && parts.length() > 0) f.put("parts", parts);
        if (files != null && files.length() > 0) f.put("files", files);
        frame = new Frame(f, System.currentTimeMillis(), keep);
        frame.mine = true;
        put(frame); // It may go while it's written.
      } catch (JSONException impossible) {
        throw new IllegalStateException(impossible);
      }
    }
    if (keep)
      try {
        write();
      } catch (IOException ex) {
        synchronized (this) {
          if (frames.remove(id, frame)) untell(frame);
        }
        throw ex;
      }
  }

  synchronized void report(String id, String text, JSONArray files) {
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
  synchronized void data(String id, JSONObject envelope) {
    if (frames.containsKey(id)) return;
    try {
      put(new Frame(new JSONObject(envelope.toString()).put("t", "data").put("id", id), System.currentTimeMillis(), false));
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** Something of a meeting (it has its ID already): kept until the other side has it. Throws when it couldn't be kept. */
  void meeting(JSONObject frame) throws IOException {
    Frame f = new Frame(frame, System.currentTimeMillis(), true);
    synchronized (this) {
      put(f); // It may go while it's written.
    }
    try {
      write();
    } catch (IOException ex) {
      synchronized (this) {
        if (!f.went && frames.remove(f.id, f)) throw ex;
      }
      // On its way already: it isn't told as lost, or it would be there twice.
    }
  }

  /** The hold a call has on the connection. */
  static final String CALL = "call";

  /** A call begins. One the app was stopped in ends first; one whose end is still being told goes on ending. */
  void callStarted(String id, long at) throws IOException {
    Frame f;
    synchronized (this) {
      if (!holds.containsKey(CALL)) lost();
      else if (!call.isEmpty()) ending.add(call);
      call = id;
      try {
        f = new Frame(frame("call", newId()).put("call", id).put("state", "started").put("at", at), System.currentTimeMillis(), true);
      } catch (JSONException impossible) {
        throw new IllegalStateException(impossible);
      }
      put(f);
      hold(CALL, 0);
    }
    try {
      write();
    } catch (IOException ex) {
      synchronized (this) {
        if (frames.remove(f.id, f) && !f.went) call = "";
        holds.remove(CALL);
      }
      throw ex;
    }
  }

  /**
   * The call is over. missed: how far the items not heard to the end were heard; the others of the
   * call weren't at all. If the other side never heard it start, it needn't hear of its end. Returns
   * the frame's ID to wait for, "" when there is nothing to tell.
   */
  String callEnded(String id, long at, List<Missed> missed) {
    String frame;
    synchronized (this) {
      if (!call.equals(id) && !ending.contains(id)) return "";
      for (Missed m : missed) if (says.containsKey(m.n())) says.put(m.n(), new Say(id, m.upTo()));
      frame = endCall(id, at);
    }
    writeNow(); // Not written, it's told again at the next start.
    return frame;
  }

  /** At the app's start: a call it was stopped in is over. */
  void callLost() {
    synchronized (this) {
      if (holds.containsKey(CALL)) return;
      lost();
    }
    writeNow();
  }

  /** Under the lock. */
  private void lost() {
    if (!call.isEmpty()) ending.add(call);
    for (String id : new ArrayList<>(ending)) endCall(id, 0);
  }

  /** The app reads this item aloud now: how far it came isn't known, should the app be stopped meanwhile. */
  synchronized void reading(long n) {
    Say s = says.get(n);
    if (s == null) return;
    says.put(n, new Say(s.call(), null));
    change();
  }

  /** Under the lock. */
  private String endCall(String id, long at) {
    Frame started = null;
    boolean said = false;
    for (Frame f : frames.values()) {
      if (f.json.optString("t").equals("call") && f.json.optString("call").equals(id) && f.json.optString("state").equals("started")) started = f;
      if (f.said() && f.json.optString("call").equals(id)) said = true;
    }
    List<Missed> all = new ArrayList<>();
    for (Map.Entry<Long, Say> x : says.entrySet()) if (x.getValue().call().equals(id)) all.add(new Missed(x.getKey(), x.getValue().upTo()));
    if (call.equals(id)) call = "";
    ending.remove(id);
    change();
    try {
      JSONArray missed = tell(all);
      if (started != null && !started.went && !said) {
        frames.remove(started.id);
        return "";
      }
      Frame f = new Frame(frame("call", newId()).put("call", id).put("state", "ended").put("at", at == 0 ? JSONObject.NULL : at).put("missed", missed), System.currentTimeMillis(), true);
      put(f);
      return f.id;
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** Read aloud to the end, or you took it. */
  synchronized void heard(long n) {
    if (n <= 0) return;
    says.remove(n);
    try {
      put(new Frame(frame("heard", newId()).put("ns", new JSONArray().put(n)), System.currentTimeMillis(), true));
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

  /** A refused message is in your hands again (its words are kept there): what it told of items not heard is untold. */
  void back(String id) {
    synchronized (this) {
      Frame f = frames.get(id);
      if (f == null || f.refused == null) return;
      frames.remove(id);
      untell(f);
      change();
    }
    writeNow();
  }

  /** Under the lock: a message didn't arrive, so neither did what it told of items not heard. */
  private void untell(Frame f) {
    JSONArray m = f.json.optJSONArray("missed");
    String of = f.json.optString("call");
    if (!of.isEmpty() && (of.equals(call) || ending.contains(of)))
      for (int i = 0; m != null && i < m.length(); i++) says.put(m.optJSONObject(i).optLong("n"), new Say(of, m.optJSONObject(i).isNull("upTo") ? null : m.optJSONObject(i).optString("upTo")));
  }

  /** A refused message whose words nobody has any more: the listener keeps it (stays). */
  synchronized void leaveIt(String id) {
    Frame f = frames.get(id);
    if (f == null) return;
    f.mine = false;
    untell(f);
    f.json.remove("missed");
    change();
  }

  /** You don't want it sent any more. */
  void take(String id) {
    synchronized (this) {
      Frame f = frames.remove(id);
      if (f == null) return;
      if (f.went) letGo.put(id, f);
      untell(f);
      change();
    }
    writeNow();
  }

  /** The link is given up: what you said and hasn't arrived is handed to the listener (stays) first; then that no answer comes any more to what did (failed). A text that couldn't be stored gets a last try. False: something couldn't be kept. */
  boolean giveUp(String reason, String unanswered) {
    List<Frame> left = new ArrayList<>(), meetings = new ArrayList<>();
    synchronized (this) {
      for (Frame f : frames.values()) if (f.keep && f.said()) left.add(f);
        else if (!f.meeting().isEmpty()) meetings.add(f);
    }
    for (Frame f : left) leave(f, reason);
    List<String> awaited;
    List<JSONObject> texts = new ArrayList<>();
    synchronized (this) {
      for (Frame f : left) if (frames.containsKey(f.id)) return false;
      awaited = new ArrayList<>(open.keySet());
      for (JSONObject x : unkept.values()) if (x != null) texts.add(x);
    }
    for (JSONObject x : texts) {
      if (!insert(x)) return false;
      kept(x.optLong("n"));
    }
    for (String id : awaited) failed(id, unanswered, false);
    for (Frame f : meetings) listener.meeting(f.id, reason);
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

  /** Fetches a text file from the other side, beside the connection. One larger than max comes cut off, just over it. */
  String download(String id, int max) throws IOException {
    if (!id.matches("[\\w-]+")) throw new IOException("not a file's ID");
    return NetLog.request(
        "link file", "GET", address.file(id),
        net -> {
          java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(address.file(id)).openConnection();
          try {
            c.setConnectTimeout(15_000);
            c.setReadTimeout(30_000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Authorization", "Bearer " + address.key());
            int status = c.getResponseCode();
            net.status(status);
            if (status != 200) throw new FileRefused(status);
            try (java.io.InputStream in = c.getInputStream()) {
              byte[] all = in.readNBytes(max + 1);
              net.received(all.length);
              long said = c.getContentLengthLong();
              if (all.length <= max && said >= 0 && all.length < said) throw new IOException("cut off");
              return new String(all, java.nio.charset.StandardCharsets.UTF_8);
            }
          } finally {
            c.disconnect();
          }
        });
  }

  /** The other side answered, but didn't take or give a file. */
  static final class FileRefused extends IOException {
    final int status;

    FileRefused(int status) {
      super("HTTP " + status);
      this.status = status;
    }
  }
}
