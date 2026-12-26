package app.driftdictation;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The connection to a live speech service, for as long as a conversation runs. Sound goes in without
 * a gap; when the connection breaks, it is kept and sent once there's a new one, from the end of the
 * last finished line on, so nothing said is lost and nothing comes twice. Times are ms of the sound
 * given to audio(). No Android in here.
 */
final class SpeechLine implements Hearing {
  enum State {
    CONNECTING,
    OPEN,
    /** Broken; tried again by itself. */
    RETRYING,
    /** Refused: it doesn't try again until resume(). */
    REFUSED,
    CLOSED
  }

  /** What to connect to, asked for each connection. */
  interface Service {
    LiveSpeech speech();

    String url() throws IOException;

    Map<String, String> headers() throws IOException;

    /** What the connection to this service (TalkAccess's names) has cost since it was last told, in dollars, at list price. From any thread. */
    default void used(String service, BigDecimal dollars) {}
  }

  /** Told in order, never with a lock of this class held. */
  interface Events {
    void partial(String text, String lang, String voice, String tr);

    void line(LiveSpeech.Line line);

    void moreTranslation(String text, String voice);

    void nothing();

    /** code and detail say why (LiveSpeech.Out.problem, "offline" without a connection). */
    void state(State state, String code, String detail);

    /** It's back, or connected anew (renew). again: the words left unfinished are heard again. */
    void back(boolean again);

    /** This stretch of the sound got to no connection and won't: it isn't written down. */
    void lost(long fromMs, long toMs);

    void credits(long left, boolean low);

    /** After drain(): everything said is in, or couldn't be got (complete false). */
    void drained(boolean complete);

    void log(String line);
  }

  static final int CHUNK_MS = 100, CHUNK = CHUNK_MS * LiveSpeech.BYTES_PER_MS;
  /** Sound kept: a minute without a connection, and what was unfinished before. */
  static final int KEEP_CHUNKS = 900;
  static final int BEFORE_MS = 30_000;
  /** Without a voice for this long the connection is closed (it's billed by the minute); the next voice opens it again. */
  static volatile long QUIET_MS = 150_000;
  /** The service is to be asked for something else (renew): what it was asked for last, and is to be. */
  private int wanted, asked;
  /** Sent along from before that voice. */
  static final int LEAD_MS = 2000;
  static volatile long[] RETRY_MS = {1000, 2000, 4000, 8000};
  /**
   * OpenRouter sets $0.50 aside for each live connection, and all of them must fit in half the
   * balance: it refuses with 402 below about $1, or while others are open or just closed.
   */
  static final String HELD = "credit_held";
  static volatile long[] HELD_MS = {5000, 15_000, 30_000, 60_000};
  private boolean creditHeld;
  /** How often an open connection's cost so far is told. */
  static volatile long COUNT_MS = 10_000;
  static volatile long PING_MS = 3000, DEAD_MS = 10_000, LAST_WORDS_MS = 3000, IDLE_MS = 5000;

  private final class Connection {
    final int number;
    final LiveSpeech speech;
    WebSocket socket;
    /** The sound it was sent begins here. */
    long from;
    /** Sent so far. */
    long at;
    boolean ending;
    /** It ends so that the service finishes its words; a new connection goes on right behind it. */
    boolean turning, turn;
    long endedAt;
    long lastSent = System.currentTimeMillis(), lastPing = lastSent;
    final ArrayDeque<String> asks = new ArrayDeque<>();
    /** For its cost: when it opened (0 not yet), how much sound went out, what was told already, and that it ended. */
    private long openedAt, countedAt;
    private volatile long sound;
    private final Object costs = new Object();
    private BigDecimal told = BigDecimal.ZERO;
    private boolean counted;

    void opened() {
      synchronized (costs) {
        openedAt = countedAt = System.nanoTime();
      }
    }

    /** Tells what it cost: now and then while it's open, so little is missing if the app is killed, and at its end once. */
    void count(boolean end) {
      BigDecimal more;
      synchronized (costs) {
        long t = System.nanoTime();
        if (openedAt == 0 || counted || !end && t - countedAt < COUNT_MS * 1_000_000) return;
        counted = end;
        countedAt = t;
        BigDecimal all = speech.price(sound, (t - openedAt) / 1_000_000);
        more = all.subtract(told);
        told = all;
      }
      if (more.signum() > 0)
        try {
          service.used(speech.service(), more);
        } catch (RuntimeException ex) { // Counting never stops the line.
          android.util.Log.w("SpeechLine", "a cost couldn't be counted", ex);
        }
    }

    /** Closed by the app. */
    void close() {
      if (socket != null) socket.close();
      count(true);
    }

    Connection(int number, LiveSpeech speech) {
      this.number = number;
      this.speech = speech;
    }
  }

  private final Service service;
  private final Events events;
  private final Opener opener;
  private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "speech-timer"));

  private final ArrayDeque<byte[]> kept = new ArrayDeque<>();
  private long keptFrom;
  private final byte[] chunk = new byte[CHUNK];
  private int filled;

  private Connection now;
  private State state = State.CLOSED;
  private int numbers, tries;
  private ScheduledFuture<?> retry;
  /** Every word up to here is in finished lines. */
  private long done;
  /** Words are open that aren't in a line. */
  private boolean open;
  private boolean draining, closed, wasOpen;
  /** Closed because nobody speaks; not an error. */
  private boolean resting;
  /** Between two connections of its own making (finish), not a break. */
  private boolean turned;
  private final Vad vad = new Vad();
  private int voiced;
  private long lastVoice;
  /** How far a connection got before it broke, -1 while none is broken. */
  private long brokenAt = -1;

  SpeechLine(Service service, Events events, Opener opener) {
    this.service = service;
    this.events = events;
    this.opener = opener;
    timer.scheduleWithFixedDelay(this::watch, 500, 500, TimeUnit.MILLISECONDS);
  }

  private static Thread daemon(Runnable r, String name) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    return t;
  }

  public synchronized State state() {
    return turned ? State.OPEN : state;
  }

  /** ms of sound with a voice in it that no connection got: what ending at once would lose. */
  synchronized long unsent() {
    long got = Math.max(done, now == null ? brokenAt : now.at);
    return closed || resting || lastVoice <= got ? 0 : end() - got;
  }

  /** Every word up to here is in finished lines. */
  public synchronized long written() {
    return resting ? end() : done;
  }

  /** All the sound so far, ms. */
  public synchronized long length() {
    return end() + filled / LiveSpeech.BYTES_PER_MS;
  }

  /**
   * The service is asked for something else from now on (Service.speech): a new connection, which
   * hears again what isn't in a finished line, so no word is lost.
   */
  public void renew() {
    Connection c;
    synchronized (this) {
      if (closed || draining) return;
      wanted++;
      c = now;
    }
    if (c != null && leave(c)) connect(); // Otherwise the next connection asks for it.
  }

  private synchronized long end() {
    return keptFrom + (long) kept.size() * CHUNK_MS;
  }

  /** 16 kHz mono 16-bit sound, any length. */
  public void audio(byte[] pcm, int length) {
    boolean wake;
    synchronized (this) {
      if (closed || draining) return;
      take(pcm, length);
      vad.add(pcm, length, voice -> voiced = voice ? voiced + 1 : 0);
      if (voiced >= 3) lastVoice = end();
      wake = resting && voiced >= 3;
      if (wake) {
        resting = false;
        done = Math.max(done, end() - LEAD_MS);
      }
    }
    if (wake) {
      events.log("speech: a voice again, connecting");
      connect();
    }
  }

  private void take(byte[] pcm, int length) {
    for (int i = 0; i < length; ) {
      int n = Math.min(length - i, CHUNK - filled);
      System.arraycopy(pcm, i, chunk, filled, n);
      filled += n;
      i += n;
      if (filled == CHUNK) keep();
    }
  }

  private void keep() {
    java.util.Arrays.fill(chunk, filled, CHUNK, (byte) 0);
    filled = 0;
    kept.addLast(chunk.clone());
    while (kept.size() > KEEP_CHUNKS) {
      kept.removeFirst();
      keptFrom += CHUNK_MS;
    }
    notifyAll();
  }

  public void start() {
    synchronized (this) {
      if (closed || now != null || state == State.CONNECTING) return;
      draining = false;
      tries = 0;
    }
    connect();
  }

  /** Goes on after drain() or a refusal: a new connection, with what wasn't written down yet. */
  public void resume() {
    Connection old;
    synchronized (this) {
      if (closed) return;
      draining = resting = turned = false;
      lastVoice = end();
      if (retry != null) retry.cancel(false);
      old = now;
      now = null;
      state = State.CLOSED;
      notifyAll();
    }
    if (old != null) old.close();
    start();
  }

  /** There's a network again, or another one: tried at once. */
  public void networkChanged() {
    synchronized (this) {
      if (closed) return;
      if (now != null) {
        now.lastPing = 0; // Asked at once whether it still works.
        return;
      }
      if (state != State.RETRYING) return;
      if (retry != null) retry.cancel(false);
      tries = 0;
    }
    connect();
  }

  /** Has the service finish the words it has heard. */
  public synchronized void finish() {
    if (now == null || now.ending) return;
    String ask = now.speech.finish();
    if (ask == null) now.turn = true;
    else now.asks.add(ask);
    notifyAll();
  }

  /**
   * No more sound: what's there is still sent, also when the connection has to come back first, the
   * last words are waited for, then it closes and drained() is told.
   */
  public void drain() {
    boolean nothing;
    synchronized (this) {
      if (closed || draining) return;
      if (filled > 0) keep();
      draining = true;
      if (resting) done = end();
      if (now == null && state == State.RETRYING && creditHeld) {
        if (retry != null) retry.cancel(false);
        state = State.REFUSED;
      }
      nothing = now == null && (state == State.REFUSED || state == State.CLOSED);
      notifyAll();
    }
    if (nothing) events.drained(end() <= done);
  }

  /** The end, whatever is still on its way. */
  public void close() {
    Connection c;
    synchronized (this) {
      closed = true;
      turned = false;
      c = now;
      now = null;
      state = State.CLOSED;
      notifyAll();
    }
    timer.shutdownNow();
    if (c != null) c.close();
  }

  private void state(State s, String code, String detail) {
    synchronized (this) {
      turned = false;
      state = s;
    }
    events.state(s, code, detail);
  }

  // ------------------------------------------------------------------ connecting

  private void connect() {
    synchronized (this) {
      if (closed || now != null || state == State.CONNECTING) return;
      state = State.CONNECTING;
    }
    if (tries == 0 && !wasOpen) events.state(State.CONNECTING, "", "");
    daemon(this::open, "speech-connect").start();
  }

  private void open() {
    Connection c;
    synchronized (this) {
      asked = wanted;
      c = new Connection(++numbers, service.speech());
    }
    WebSocket socket;
    try {
      socket =
          opener.open(
              service.url(),
              service.headers(),
              new WebSocket.Listener() {
                public void message(String text) {
                  heard(c, text);
                }

                public void ended(int code, String why) {
                  lost(c, code + (why.isEmpty() ? "" : " " + why));
                }
              },
              10_000);
      c.socket = socket;
      c.opened();
      String hello = c.speech.hello();
      if (hello != null) socket.send(hello);
    } catch (IOException ex) {
      c.close();
      failed(ex, c.speech);
      return;
    }
    long lostFrom = 0, lostTo = 0;
    boolean back, again = true, renew, quietly;
    synchronized (this) {
      if (closed || state != State.CONNECTING) {
        c.close();
        return;
      }
      long end = end(), from = done;
      if (brokenAt >= 0) {
        // Long quiet before the break: there's no need to hear all of it again.
        if (!open || brokenAt - from > BEFORE_MS) from = Math.max(from, Math.min(brokenAt, end) - (open ? BEFORE_MS : 2000));
        if (keptFrom > brokenAt) {
          lostFrom = open ? done : brokenAt; // Words left open had begun after the last finished line.
          lostTo = keptFrom;
        }
      }
      again = !open || Math.max(from, keptFrom) <= done + CHUNK_MS;
      from = Math.min(end, Math.max(from, keptFrom)) / CHUNK_MS * CHUNK_MS;
      c.from = c.at = Math.max(keptFrom, from);
      quietly = turned;
      turned = false;
      back = wasOpen && !quietly;
      open = false;
      wasOpen = true;
      brokenAt = -1;
      now = c;
      state = State.OPEN;
      renew = asked != wanted;
      if (end > c.at + CHUNK_MS) events.log("speech: sending " + (end - c.at) / 1000.0 + " s of kept sound");
    }
    if (lostTo > lostFrom) events.lost(lostFrom, lostTo);
    if (back) events.back(again);
    if (!quietly) events.state(State.OPEN, "", "");
    if (!socket.open()) { // It ended before it was taken up.
      lost(c, "closed at once");
      return;
    }
    if (renew && leave(c)) {
      connect();
      return;
    }
    daemon(() -> send(c), "speech-send").start();
  }

  /** What the cloud or the service said to a connection it didn't take: "HTTP 402: {json}". */
  static String[] refusal(IOException ex) {
    String m = String.valueOf(ex.getMessage());
    java.util.regex.Matcher h = java.util.regex.Pattern.compile("^HTTP (\\d{3})").matcher(m);
    if (!h.find()) return m.contains("certificate") ? new String[] {"certificate", m} : null;
    int status = Integer.parseInt(h.group(1));
    int json = m.indexOf('{');
    if (json >= 0)
      try {
        JSONObject e = new JSONObject(m.substring(json)).optJSONObject("error");
        // The cloud's codes are words, a service's own are numbers.
        if (e != null && e.opt("code") instanceof String code) return new String[] {code, e.optString("message", m)};
      } catch (JSONException cut) {
        /* The status says enough. */
      }
    String code =
        status == 401 || status == 403 ? "key_refused"
            : status == 402 ? m.contains("openrouter_key_limit") ? "key_limit" : "credit_held"
            : status == 408 || status == 429 || status >= 500 ? "provider_down"
            : "provider_refused";
    return new String[] {code, m};
  }

  private void failed(IOException ex, LiveSpeech speech) {
    String[] no = refusal(ex);
    java.util.regex.Matcher status = java.util.regex.Pattern.compile("^HTTP (\\d{3})").matcher(String.valueOf(ex.getMessage()));
    String own = status.find() ? speech.refused(Integer.parseInt(status.group(1)), ex.getMessage()) : null;
    if (own != null) no = new String[] {own, ex.getMessage()};
    if (no != null && !code(no[0])) refuse(no[0], no[1]);
    else again(no == null ? "offline" : no[0], no == null ? String.valueOf(ex.getMessage()) : no[1]);
  }

  /** Is this worth trying again by itself? */
  private static boolean code(String code) {
    return !code.equals("key_refused") && !code.equals("key_limit") && !code.equals("service_no_credit") && !code.equals("no_key") && !code.equals("certificate") && !code.startsWith("vercel_") && LiveSpeech.again(code);
  }

  private void again(String code, String detail) {
    long[] waits = code.equals(HELD) ? HELD_MS : RETRY_MS;
    long wait = 0;
    boolean stopped;
    synchronized (this) {
      if (closed) return;
      turned = false;
      creditHeld = code.equals(HELD);
      stopped = creditHeld && draining; // The rest is written down from the recording: nobody waits for this.
      if (!stopped) {
        wait = waits[Math.min(tries++, waits.length - 1)];
        state = State.RETRYING;
        try {
          retry = timer.schedule(this::connect, wait, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ended) {
          return;
        }
      }
    }
    if (stopped) {
      refuse(code, detail);
      return;
    }
    events.log("speech: " + code + ": " + detail + "; again in " + wait / 1000.0 + " s");
    events.state(State.RETRYING, code, detail);
  }

  private void refuse(String code, String detail) {
    boolean waiting;
    synchronized (this) {
      if (closed) return;
      waiting = draining;
    }
    events.log("speech: refused: " + code + ": " + detail);
    state(State.REFUSED, code, detail);
    if (waiting) events.drained(false);
  }

  // ------------------------------------------------------------------ sending

  /** One thread per connection: the kept sound, then what comes, and what is asked, in order. */
  private void send(Connection c) {
    try {
      while (true) {
        Object what = null;
        boolean ping = false;
        long droppedFrom = 0, droppedTo = 0;
        synchronized (this) {
          if (c != now) return;
          int i = (int) ((c.at - keptFrom) / CHUNK_MS);
          if (i < 0) { // Slower than people talk, for over a minute: said as lost by whoever counts.
            events.log("speech: " + -i * CHUNK_MS + " ms of sound dropped, the connection is too slow");
            droppedFrom = c.at;
            droppedTo = keptFrom;
            c.from += keptFrom - c.at; // Times go on counting from what is really sent.
            c.at = keptFrom;
            i = 0;
          }
          long t = System.currentTimeMillis();
          if (i < kept.size() && !c.turning) {
            what = c.speech.audio(at(i));
            c.at += CHUNK_MS;
            c.sound += CHUNK_MS;
            c.lastSent = t;
          } else if (!c.asks.isEmpty()) {
            what = c.asks.poll();
          } else if (c.turn && !draining && !c.ending) {
            c.ending = c.turning = true;
            c.endedAt = t;
            what = c.speech.end();
          } else if (draining && !c.ending) {
            c.ending = true;
            c.endedAt = t;
            what = c.speech.end();
            String more = c.speech.endAgain();
            if (more != null) c.asks.add(more);
          } else if (t - c.lastSent > IDLE_MS && !c.ending && c.speech.keepAlive() != null) {
            c.lastSent = t;
            what = c.speech.keepAlive();
            if (what instanceof byte[] quiet) c.sound += quiet.length / LiveSpeech.BYTES_PER_MS;
          } else if (t - c.lastPing > PING_MS) ping = true;
          else {
            wait(200);
            continue;
          }
          if (ping) c.lastPing = t;
        }
        if (droppedTo > droppedFrom) events.lost(droppedFrom, droppedTo);
        if (ping) c.socket.ping();
        else if (what instanceof byte[] b) c.socket.send(b, 0, b.length);
        else c.socket.send((String) what);
      }
    } catch (IOException ex) {
      lost(c, String.valueOf(ex.getMessage()));
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
  }

  private byte[] at(int index) {
    if (index == kept.size() - 1) return kept.peekLast();
    int i = 0;
    for (byte[] b : kept) if (i++ == index) return b;
    throw new IndexOutOfBoundsException(index);
  }

  private void watch() {
    Connection c;
    String why = null;
    synchronized (this) {
      c = now;
      if (c == null || c.socket == null) return;
      long t = System.currentTimeMillis();
      if (c.ending && t - c.endedAt > LAST_WORDS_MS) why = "";
      else if (t - Math.max(c.socket.lastFrameAt, c.lastSent > t - 1000 && c.at < end() ? t : 0) > DEAD_MS) why = "nothing came back for " + DEAD_MS / 1000 + " s";
    }
    c.count(false);
    if (why == null) {
      rest(c);
      return;
    }
    if (why.isEmpty()) {
      if (c.turning) lost(c, "the last words didn't come");
      else drained(c, false);
    }
    else lost(c, why);
  }

  private void rest(Connection c) {
    synchronized (this) {
      if (c != now || draining || open || end() - lastVoice < QUIET_MS || c.at < end() - 5 * CHUNK_MS) return;
      now = null;
      state = State.CLOSED;
      resting = true;
      done = Math.max(done, c.at);
      notifyAll();
    }
    events.log("speech: nobody spoke for " + QUIET_MS / 1000 + " s, disconnected until someone does");
    c.close();
  }

  // ------------------------------------------------------------------ hearing

  private boolean current(Connection c) {
    synchronized (this) {
      return c == now || now == null && state == State.CONNECTING && c.number == numbers;
    }
  }

  private void heard(Connection c, String text) {
    if (!current(c)) return;
    c.speech.message(
        text,
        new LiveSpeech.Out() {
          public void partial(String t, String lang, String voice, String tr) {
            synchronized (SpeechLine.this) {
              open = !t.isEmpty();
              if (open) tries = 0;
            }
            events.partial(t, lang, voice(voice), tr);
          }

          public void line(LiveSpeech.Line l) {
            synchronized (SpeechLine.this) {
              tries = 0;
              if (l.endMs() >= 0) done = Math.max(done, c.from + l.endMs());
            }
            events.line(new LiveSpeech.Line(l.text(), l.lang(), voice(l.voice()), l.tr(), l.startMs() < 0 ? -1 : c.from + l.startMs(), l.endMs() < 0 ? -1 : c.from + l.endMs()));
          }

          public void moreTranslation(String t, String voice) {
            events.moreTranslation(t, voice(voice));
          }

          public void nothing() {
            events.nothing();
          }

          public void done(long ms) {
            synchronized (SpeechLine.this) {
              // Without times: the line came about a second after its last word.
              done = Math.max(done, ms >= 0 ? c.from + ms : c.at - 1000);
            }
          }

          public void problem(String code, String detail, boolean again) {
            if (code.equals("not_understood")) {
              events.log("speech: a message not understood, " + detail.length() + " characters"); // Not what it says: it can be what someone said.
              return;
            }
            if (again) {
              lost(c, code, detail);
              return;
            }
            if (!leave(c)) return;
            refuse(code, detail);
          }

          public void credits(long left, boolean low) {
            events.credits(left, low);
          }

          private String voice(String v) {
            return v == null || v.isEmpty() ? "" : c.number + "." + v;
          }
        });
    if (c.speech.finished() && c.ending) {
      if (c.turning) turned(c);
      else drained(c, true);
    }
  }

  /** This connection is over: taken away, once. */
  private boolean leave(Connection c) {
    synchronized (this) {
      if (closed || c != now) return false;
      now = null;
      state = State.CLOSED;
      if (brokenAt < 0) brokenAt = c.at;
      notifyAll();
    }
    c.close();
    return true;
  }

  private void lost(Connection c, String why) {
    lost(c, "offline", why);
  }

  private void lost(Connection c, String code, String why) {
    boolean ending;
    synchronized (this) {
      ending = c.ending && !c.turning && c == now;
    }
    if (ending) { // The service closes after the last words.
      drained(c, true);
      return;
    }
    if (leave(c)) again(code, why);
  }

  /** Its words are finished: what was said since it was asked goes to a new connection. */
  private void turned(Connection c) {
    boolean over;
    synchronized (this) {
      if (closed || c != now) return;
      now = null;
      done = Math.max(done, c.at);
      brokenAt = -1;
      open = false;
      over = draining && end() <= done;
      turned = !over;
      state = over ? State.CLOSED : State.CONNECTING;
      if (over) wasOpen = false;
      notifyAll();
    }
    c.close();
    if (over) {
      events.drained(true);
      return;
    }
    events.nothing();
    daemon(this::open, "speech-connect").start();
  }

  private void drained(Connection c, boolean complete) {
    synchronized (this) {
      if (c != now) return;
      done = c.at;
      brokenAt = -1;
      open = false;
    }
    if (!leave(c)) return;
    synchronized (this) {
      brokenAt = -1;
      wasOpen = false; // Going on after a pause isn't a break.
    }
    events.drained(complete);
  }

  /** How a connection is opened (tests open one to a fake service the same way). */
  interface Opener {
    WebSocket open(String url, java.util.Map<String, String> headers, WebSocket.Listener listener, int timeoutMs) throws java.io.IOException;
  }
}
