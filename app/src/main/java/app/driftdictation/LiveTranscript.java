package app.driftdictation;

import static app.driftdictation.I18n.tr;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Live transcript (a port of the Mac's core/live-transcript.js): the microphone, and what the phone
 * plays where Android lets it be recorded, mixed into one stream, written down live by AssemblyAI
 * with speaker labels ("Speaker A", "Speaker B"), and kept as a transcript to browse and export.
 * Pausing closes the connection (AssemblyAI bills while it's open); a connection that drops opens
 * again by itself. Another service can write instead (speech(): Soniox or Scribe, with
 * own keys or through the cloud); it keeps up to 90 s of sound while the connection is away. Speakers are told apart by voice only, so "me" and "them" aren't separate:
 * labels are AssemblyAI's guess, and start afresh after a pause.
 */
final class LiveTranscript {
  /** AssemblyAI's streaming model for meetings and notes (November 2026), with speaker labels. */
  static final String MODEL = "assemblyai-stt-3-7-realtime";
  /** What it costs an hour while connected: the model, plus speaker labels (AssemblyAI's list prices). */
  static final double PER_HOUR = 0.3 + 0.12;
  /** 100 ms of 16 kHz 16-bit mono audio: what goes out at a time. */
  static final int CHUNK_BYTES = 3200;
  /** Audio kept while the connection opens, sent first once it's open: 2 s. */
  static final int RING_CHUNKS = 20;
  /** A dropped or unreachable connection is tried again this long after. */
  static final long RETRY_MS = 2000;
  /** After Terminate, the last words are waited for this long at most. */
  static final long TERMINATE_WAIT_MS = 3000;

  // ------------------------------------------------------------------ the transcript

  /** One finished turn: who (AssemblyAI's label, "" when it gave none), what, when it ended. */
  record Turn(String speaker, String text, long at) {
    /** A stretch with no connection: what was said then may be missing (not a speaker's words). */
    boolean gap() {
      return GAP.equals(speaker);
    }
  }

  /** The speaker of a gap line. */
  static final String GAP = "~gap";

  /** The gap line's text: "No connection 14:05–14:07: words said then may be missing." (English: the assistant reads it too). */
  static String gapText(long from, long to) {
    return "No connection " + clockTime(from) + "–" + clockTime(to) + ": words said then may be missing.";
  }

  /** A transcript as it's saved: { id, startedAt, endedAt, recordedMs, turns, meeting }. */
  static final class Transcript {
    final String id;
    final long startedAt;
    long endedAt, recordedMs;
    private final List<Turn> turns = new ArrayList<>();
    /** How an assistant follows it or did, null when none ever did. */
    volatile Meeting.Kept meeting;
    /** A conversation of the translator as it was (Talk.json), null for a live transcript. */
    volatile JSONObject talk;

    Transcript(String id, long startedAt) {
      this.id = id;
      this.startedAt = startedAt;
      this.endedAt = startedAt;
    }

    synchronized void add(Turn t) {
      turns.add(t);
    }

    /** A conversation: all of it anew, a line's translation can come or change later. */
    synchronized void replace(List<Turn> all, JSONObject conversation) {
      turns.clear();
      turns.addAll(all);
      talk = conversation;
    }

    synchronized List<Turn> turns() {
      return new ArrayList<>(turns);
    }

    synchronized int count() {
      return turns.size();
    }

    synchronized JSONObject json() {
      try {
        JSONArray a = new JSONArray();
        for (Turn t : turns) a.put(new JSONObject().put("speaker", t.speaker()).put("text", t.text()).put("at", t.at()));
        JSONObject o = new JSONObject().put("id", id).put("startedAt", startedAt).put("endedAt", endedAt).put("recordedMs", recordedMs).put("turns", a);
        if (meeting != null) o.put("meeting", meeting.json());
        if (talk != null) o.put("talk", talk);
        return o;
      } catch (org.json.JSONException ex) {
        throw new IllegalStateException(ex);
      }
    }

    static Transcript from(JSONObject o) {
      Transcript t = new Transcript(o.optString("id"), o.optLong("startedAt"));
      t.endedAt = o.optLong("endedAt", t.startedAt);
      t.recordedMs = o.optLong("recordedMs");
      JSONArray a = o.optJSONArray("turns");
      for (int i = 0; a != null && i < a.length(); i++) {
        JSONObject x = a.optJSONObject(i);
        if (x != null) t.turns.add(new Turn(x.optString("speaker"), x.optString("text"), x.optLong("at")));
      }
      JSONObject m = o.optJSONObject("meeting");
      if (m != null) t.meeting = Meeting.Kept.from(m);
      t.talk = o.optJSONObject("talk");
      return t;
    }
  }

  /** What the list shows of a transcript (text: all its words, for search; talk: a conversation's languages, "" for a live transcript). */
  record Summary(String id, long startedAt, long endedAt, long recordedMs, int words, String preview, String text, boolean meeting, String talk) {}

  static Summary summary(Transcript t) {
    StringBuilder all = new StringBuilder();
    int words = 0;
    for (Turn x : t.turns()) {
      if (x.gap()) continue;
      all.append(all.length() == 0 ? "" : " ").append(x.text());
      for (String w : x.text().trim().split("\\s+")) if (!w.isEmpty()) words++;
    }
    String text = all.toString();
    return new Summary(t.id, t.startedAt, t.endedAt, t.recordedMs, words, text.length() > 140 ? text.substring(0, 140) : text, text, t.meeting != null, t.talk == null ? "" : TalkKeep.languages(Talk.config(t.talk)));
  }

  /** Each transcript one JSON file in dir. */
  static final class Store {
    final File dir;

    Store(File dir) {
      this.dir = dir;
      //noinspection ResultOfMethodCallIgnored
      dir.mkdirs();
    }

    File file(String id) {
      if (!id.matches("[\\w-]+")) throw new IllegalArgumentException("Not a transcript: " + id);
      return new File(dir, id + ".json");
    }

    /** Written whole to a temporary file that then takes its place: a crash never leaves half a file. */
    synchronized void save(Transcript t) throws IOException {
      File temp = new File(dir, t.id + ".json.tmp");
      Files.write(temp.toPath(), t.json().toString().getBytes(StandardCharsets.UTF_8));
      Files.move(temp.toPath(), file(t.id).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    Transcript load(String id) throws IOException {
      try {
        return Transcript.from(new JSONObject(new String(Files.readAllBytes(file(id).toPath()), StandardCharsets.UTF_8)));
      } catch (org.json.JSONException ex) {
        throw new IOException(tr("The transcript %1$s can't be read: %2$s", id, String.valueOf(ex.getMessage())), ex);
      }
    }

    boolean exists(String id) {
      return file(id).exists();
    }

    /** Newest first; one that can't be read is named in unreadable, not left out silently. */
    List<Summary> list(List<String> unreadable) {
      List<Summary> out = new ArrayList<>();
      File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
      for (File f : files == null ? new File[0] : files) {
        String id = f.getName().substring(0, f.getName().length() - 5);
        try {
          out.add(summary(load(id)));
        } catch (Exception ex) {
          unreadable.add(id);
        }
      }
      out.sort((a, b) -> Long.compare(b.startedAt(), a.startedAt()));
      return out;
    }

    void remove(String id) {
      //noinspection ResultOfMethodCallIgnored
      file(id).delete();
    }
  }

  /** "20261203-140512": when it started, sortable and safe as a file name. */
  static String newId(long ms) {
    java.time.LocalDateTime d = java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), java.time.ZoneId.systemDefault());
    return d.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT));
  }

  static String clockTime(long ms) {
    java.time.LocalTime d = java.time.LocalTime.ofInstant(java.time.Instant.ofEpochMilli(ms), java.time.ZoneId.systemDefault());
    return String.format(Locale.ROOT, "%02d:%02d", d.getHour(), d.getMinute());
  }

  /** "Speaker A"; English, as in the Markdown and what the assistant gets of a meeting. */
  static String speakerName(String label) {
    return label == null || label.isEmpty() ? "Speaker" : "Speaker " + label;
  }

  static String markdownDate(long ms) {
    java.time.LocalDate d = java.time.LocalDate.ofInstant(java.time.Instant.ofEpochMilli(ms), java.time.ZoneId.systemDefault());
    return d.format(java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH));
  }

  /** The transcript as Markdown: a heading with its date, then each speaker's turns under their name. */
  static String toMarkdown(Transcript t) {
    if (t.talk != null) return TalkKeep.markdown(t);
    String date = markdownDate(t.startedAt);
    String body = turnsMarkdown(t.turns());
    return "# Transcript, " + date + ", " + clockTime(t.startedAt) + "–" + clockTime(t.endedAt == 0 ? t.startedAt : t.endedAt) + "\n" + (body.isEmpty() ? "" : "\n" + body + "\n");
  }

  /** Turns as Markdown: each speaker's turns under their name and the time they began. */
  static String turnsMarkdown(List<Turn> turns) {
    StringBuilder b = new StringBuilder();
    String last = null;
    for (Turn turn : turns) {
      if (turn.gap()) {
        b.append("_[").append(turn.text()).append("]_\n\n");
        last = null; // The speaker is named again after it.
        continue;
      }
      if (!turn.speaker().equals(last)) {
        b.append("**").append(speakerName(turn.speaker())).append("** (").append(clockTime(turn.at())).append(")\n\n");
        last = turn.speaker();
      }
      b.append(turn.text()).append("\n\n");
    }
    return b.toString().stripTrailing();
  }

  // ------------------------------------------------------------------ recording

  /** How a connection is opened (tests open one to a fake AssemblyAI the same way). */
  interface Opener {
    WebSocket open(String url, Map<String, String> headers, WebSocket.Listener listener, int timeoutMs) throws IOException;
  }

  enum State {
    IDLE,
    RECORDING,
    PAUSED
  }

  enum Connection {
    CLOSED,
    CONNECTING,
    OPEN,
    RETRYING
  }

  /** The turn being spoken, not final yet. */
  record Partial(String key, String speaker, String text) {}

  /** What the screen shows: a copy, safe to read on any thread. */
  /** lastWords: when words last came from AssemblyAI in this recording (0: none yet). */
  record Snapshot(State state, Connection connection, String error, String id, long startedAt, long recordedMs, List<Turn> turns, Partial partial, Meeting.Kept meeting, long lastWords) {}

  private volatile String key;
  private final Store store;
  private final Consumer<String> log;
  private final Runnable onChange;
  private final String url;
  private final LongSupplier clock;
  private final Opener opener;
  private final long retryMs;

  private State state = State.IDLE;
  private Connection connection = Connection.CLOSED;
  private String error = "";
  private Transcript transcript;
  private Partial partial;
  private WebSocket ws;
  /** Each connection's turns are numbered from 0: a turn is known by its session and number. */
  private int session;
  private final Set<String> finals = new HashSet<>();
  private final java.io.ByteArrayOutputStream chunk = new java.io.ByteArrayOutputStream();
  private final ArrayDeque<byte[]> ring = new ArrayDeque<>();
  private long recordingSince;
  /** When the connection was lost while recording (0: it wasn't), and when words last came. */
  private long lostSince, lastWords;
  /** AssemblyAI refused the key at the last connection (the screen offers its settings). */
  private volatile boolean keyRefused;

  boolean keyRefused() {
    return keyRefused;
  }
  private ScheduledFuture<?> retryTimer;
  /** Timers, connecting and sending: each on its own thread, so a slow network never holds the microphone. */
  private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "transcript-timer"));
  private final ExecutorService connector = Executors.newCachedThreadPool(r -> new Thread(r, "transcript-connect"));
  private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> new Thread(r, "transcript-send"));

  /** A ping goes out this often while connected; with nothing back for QUIET_MS, the connection counts as dead. */
  static volatile long PING_MS = 10_000, QUIET_MS = 25_000;

  private long lastPing;

  /** Another service than AssemblyAI (null: AssemblyAI), from the next Start on. */
  private volatile SpeechLine.Service service;
  /** What a refusal or a break of that service means, in words: code, detail. */
  private volatile java.util.function.BinaryOperator<String> words = (code, detail) -> code + " " + detail;
  /** The connection to that service, null when AssemblyAI is used or nothing records. */
  private SpeechLine line;

  void speech(SpeechLine.Service s, java.util.function.BinaryOperator<String> says) {
    service = s;
    if (says != null) words = says;
  }

  LiveTranscript(String key, Store store, Consumer<String> log, Runnable onChange, String url, LongSupplier clock, Opener opener, long retryMs) {
    this.key = key;
    this.store = store;
    this.log = log;
    this.onChange = onChange;
    this.url = url;
    this.clock = clock;
    this.opener = opener;
    this.retryMs = retryMs;
    timers.scheduleWithFixedDelay(this::watch, 1000, 1000, TimeUnit.MILLISECONDS);
  }

  LiveTranscript(String key, Store store, Consumer<String> log, Runnable onChange) {
    this(key, store, log, onChange, StreamingSpeech.assemblyAiUrl, System::currentTimeMillis, (u, h, l, t) -> WebSocket.open("live transcript", u, h, l, t), RETRY_MS);
  }

  /** The AssemblyAI key the next connection uses (read again at each Start). */
  void key(String key) {
    this.key = key;
  }

  /**
   * Takes up a transcript whose recording was cut off (the app was closed while it recorded): it
   * shows as paused, saying so, and Resume goes on in it.
   */
  synchronized void adopt(Transcript t, String why) {
    if (state == State.RECORDING) return;
    transcript = t;
    state = State.PAUSED;
    error = why;
    partial = null;
    changed();
  }

  /** Starts recording: a new transcript, or the paused one goes on. */
  void start() {
    synchronized (this) {
      if (state == State.RECORDING) return;
      long now = clock.getAsLong();
      error = "";
      if (transcript == null) {
        // Ended and started again within the same second: a new name, never over the one just ended.
        String id = newId(now);
        for (int n = 2; store.exists(id); n++) id = newId(now) + "-" + n;
        transcript = new Transcript(id, now);
        saveQuietly(transcript);
        log.accept("live transcript: started " + transcript.id);
      } else log.accept("live transcript: resumed " + transcript.id);
      state = State.RECORDING;
      recordingSince = now;
      lastWords = 0;
      lostSince = 0;
      keyRefused = false;
      WebSocket ending = ws;
      if (ending != null) {
        // Started again while the last connection still waits for its last words: what it has is
        // kept, and a new connection starts.
        keepPartial(transcript);
        ws = null;
        session++;
        ending.close();
      }
      line = null; // One that still waits for its last words does so by itself, for its transcript.
      partial = null;
      if (service != null) {
        connection = Connection.CONNECTING;
        SpeechLine[] l = {null};
        line = l[0] = new SpeechLine(service, events(transcript, l), opener);
        line.start();
      } else connect();
    }
    changed();
  }

  /** Pauses: the last words are written down, then the connection closes. */
  void pause() {
    synchronized (this) {
      if (state != State.RECORDING) return;
      pauseLocked();
      log.accept("live transcript: paused " + transcript.id);
    }
    changed();
  }

  /** The next start begins a new transcript; this one stays as it is. Returns the one it ended. */
  Transcript finish() {
    Transcript t;
    pause();
    synchronized (this) {
      t = transcript;
      // What was still being said is kept in this transcript now; its final, if it comes, is
      // ignored (same turn), and nothing of it reaches the next transcript.
      if (line == null) keepPartial(t);
      partial = null;
      transcript = null;
      state = State.IDLE;
      error = "";
    }
    changed();
    return t;
  }

  /** It can't record any more (the microphone failed): paused, saying why. */
  void stopWith(String why) {
    log.accept("live transcript: " + why);
    pause();
    synchronized (this) {
      error = why;
    }
    changed();
  }

  // ------------------------------------------------------------------ another service

  /** Soniox numbers the voices 1, 2, … on each connection ("2.1"): shown as A, B, … */
  static String letter(String voice) {
    try {
      int n = Integer.parseInt(voice.substring(voice.indexOf('.') + 1));
      return n >= 1 && n <= 26 ? String.valueOf((char) ('A' + n - 1)) : String.valueOf(n);
    } catch (NumberFormatException none) {
      return "";
    }
  }

  private SpeechLine.Events events(Transcript t, SpeechLine[] l) {
    return new SpeechLine.Events() {
      /** The words being spoken, kept if no line comes of them. */
      private Partial open;

      private boolean mine() {
        return line == l[0] && t == transcript;
      }

      public void partial(String text, String lang, String voice, String tr) {
        synchronized (LiveTranscript.this) {
          open = text.isEmpty() ? null : new Partial("live", letter(voice), text);
          if (!mine()) return;
          if (open != null) lastWords = clock.getAsLong();
          partial = open;
        }
        changed();
      }

      public void line(LiveSpeech.Line x) {
        synchronized (LiveTranscript.this) {
          open = null;
          if (mine()) {
            lastWords = clock.getAsLong();
            partial = null;
          }
          t.add(new Turn(letter(x.voice()), x.text(), clock.getAsLong()));
          save(t);
        }
        changed();
      }

      public void moreTranslation(String text, String voice) {}

      public void nothing() {}

      public void state(SpeechLine.State s, String code, String detail) {
        synchronized (LiveTranscript.this) {
          if (s == SpeechLine.State.REFUSED && !mine()) ended();
          if (!mine()) return;
          switch (s) {
            case OPEN -> {
              connection = Connection.OPEN;
              if (state == State.RECORDING) error = "";
            }
            case RETRYING -> {
              connection = Connection.RETRYING;
              if (lostSince == 0) lostSince = clock.getAsLong();
              if (state == State.RECORDING) error = tr("No connection (%1$s). What's said is kept for up to 90 seconds and written down once it's back.", words.apply(code, detail));
            }
            case REFUSED -> {
              log.accept("live transcript: refused: " + code + " " + detail);
              keyRefused = code.equals("key_refused") || code.equals("signed_out");
              pauseLocked();
              error = words.apply(code, detail);
              ended();
            }
            default -> {}
          }
        }
        changed();
      }

      public void back(long lostMs, boolean again) {
        synchronized (LiveTranscript.this) {
          if (!again) keepOpen();
          open = null;
          if (!mine()) return;
          partial = null;
          long since = lostSince;
          lostSince = 0;
          if (lostMs <= 0) return;
          t.add(new Turn(GAP, gapText(since, since + lostMs), clock.getAsLong()));
          save(t);
        }
        changed();
      }

      public void credits(long left, boolean low) {
        Cloud.heard(left, low);
      }

      public void drained(boolean complete) {
        synchronized (LiveTranscript.this) {
          if (!complete) log.accept("live transcript: the last words may be missing");
          ended();
        }
        changed();
      }

      /** Under the lock. */
      private void ended() {
        keepOpen();
        l[0].close();
        if (line != l[0]) return;
        line = null;
        connection = Connection.CLOSED;
        lostSince = 0;
        partial = null;
      }

      private void keepOpen() {
        if (open == null) return;
        t.add(new Turn(open.speaker(), open.text(), clock.getAsLong()));
        open = null;
        save(t);
      }

      public void log(String text) {
        log.accept("live transcript: " + text);
      }
    };
  }

  /** The phone has a network again. */
  void networkChanged() {
    SpeechLine l;
    synchronized (this) {
      l = line;
    }
    if (l != null) l.networkChanged();
  }

  /** Ends its threads (the app's process stays; tests end each one). */
  void close() {
    synchronized (this) {
      if (line != null) line.close();
      line = null;
    }
    timers.shutdownNow();
    connector.shutdownNow();
    sender.shutdownNow();
    WebSocket w;
    synchronized (this) {
      w = ws;
      ws = null;
      session++;
    }
    if (w != null) w.close();
  }

  /** A 20 ms frame of 16 kHz 16-bit mono PCM: sent in 100 ms chunks while recording. */
  void audio(byte[] frame, int length) {
    byte[] c;
    WebSocket w;
    synchronized (this) {
      if (state != State.RECORDING) return;
      if (line != null) {
        line.audio(frame, length);
        return;
      }
      chunk.write(frame, 0, length);
      if (chunk.size() < CHUNK_BYTES) return;
      c = chunk.toByteArray();
      chunk.reset();
      w = ws;
      if (w == null || !w.open()) {
        ring.addLast(c);
        while (ring.size() > RING_CHUNKS) ring.removeFirst();
        return;
      }
    }
    try {
      sender.execute(
          () -> {
            try {
              w.send(c, 0, c.length);
            } catch (IOException lost) {
              // The connection ended: its listener says so and decides (connect again, or stop).
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException closed) {
      /* Closed. */
    }
  }

  synchronized Snapshot snapshot() {
    Transcript t = transcript;
    long recorded = t == null ? 0 : t.recordedMs + (recordingSince > 0 ? clock.getAsLong() - recordingSince : 0);
    return new Snapshot(state, connection, error, t == null ? "" : t.id, t == null ? 0 : t.startedAt, recorded, t == null ? List.of() : t.turns(), partial, t == null ? null : t.meeting, lastWords);
  }

  /** The transcript recording now (or paused), null when there's none. */
  synchronized Transcript transcript() {
    return transcript;
  }

  synchronized State state() {
    return state;
  }

  /** Stopped, but its last words can still come. */
  synchronized boolean closing() {
    return state != State.RECORDING && (ws != null || line != null);
  }

  synchronized Partial partial() {
    return partial;
  }

  synchronized void setError(String why) {
    error = why;
  }

  String address() {
    return url + "?sample_rate=16000&encoding=pcm_s16le&speech_model=" + MODEL + "&speaker_labels=true";
  }

  /** Under the lock. */
  private void connect() {
    if (connection == Connection.CONNECTING || ws != null && ws.open()) return;
    final int s = ++session;
    // Its words go to the transcript it was opened for, also when they come after New.
    final Transcript t = transcript;
    connection = Connection.CONNECTING;
    try {
      connector.execute(() -> open(s, t));
    } catch (java.util.concurrent.RejectedExecutionException closed) {
      connection = Connection.CLOSED;
    }
  }

  private void open(int s, Transcript t) {
    WebSocket w;
    try {
      w =
          opener.open(
              address(),
              Map.of("Authorization", key),
              new WebSocket.Listener() {
                public void message(String text) {
                  if (current(s)) LiveTranscript.this.message(text, s, t);
                }

                public void ended(int code, String why) {
                  if (current(s)) LiveTranscript.this.ended(code, why, t);
                }
              },
              10_000);
    } catch (IOException ex) {
      synchronized (this) {
        if (s != session) return;
        connection = Connection.CLOSED;
        if (state != State.RECORDING) return;
        if (refused(ex)) {
          keyRefused = true;
          String why = tr("AssemblyAI refused the connection (%1$s). Check your key in Settings → Hands-free → Live transcription model, then press Resume.", String.valueOf(ex.getMessage()));
          log.accept("live transcript: " + why);
          pauseLocked();
          error = why;
        } else retry(tr("No connection to AssemblyAI (%1$s)", String.valueOf(ex.getMessage())));
      }
      changed();
      return;
    }
    synchronized (this) {
      if (s != session || state != State.RECORDING || connection == Connection.RETRYING || !w.open()) {
        // Closed meanwhile (its end was heard and decided: tried again or paused), or not wanted.
        w.close();
        return;
      }
      ws = w;
      lastPing = clock.getAsLong();
      connection = Connection.OPEN;
      error = "";
      if (lostSince > 0 && transcript != null) {
        // Only the last 2 s before it opened again went out: the stretch before may be missing.
        long since = lostSince;
        lostSince = 0;
        if (clock.getAsLong() - since > RING_CHUNKS * 100L) {
          transcript.add(new Turn(GAP, gapText(since, clock.getAsLong()), clock.getAsLong()));
          save(transcript);
        }
      }
      while (!ring.isEmpty()) {
        byte[] c = ring.removeFirst();
        if (!sender.isShutdown()) sender.execute(
            () -> {
              try {
                w.send(c, 0, c.length);
              } catch (IOException lost) {
                /* Its listener hears it. */
              }
            });
      }
    }
    changed();
  }

  /**
   * A connection that went quiet (a network handover can leave it half open, with no error for
   * many minutes) is noticed: a ping every PING_MS, and with nothing back for QUIET_MS it's
   * closed and opened again, said on screen.
   */
  private void watch() {
    WebSocket dead = null;
    WebSocket ping = null;
    synchronized (this) {
      WebSocket w = ws;
      if (state != State.RECORDING || w == null || connection != Connection.OPEN) return;
      long now = clock.getAsLong();
      if (System.currentTimeMillis() - w.lastFrameAt > QUIET_MS) {
        keepPartial(transcript);
        ws = null;
        session++;
        dead = w;
        retry(tr("AssemblyAI stopped answering (nothing back for %1$d s)", QUIET_MS / 1000));
      } else if (now - lastPing >= PING_MS) {
        lastPing = now;
        ping = w;
      }
    }
    if (dead != null) {
      dead.close();
      changed();
    }
    if (ping != null) {
      WebSocket p = ping;
      try {
        sender.execute(() -> {
          try {
            p.ping();
          } catch (IOException lost) {
            /* Its listener hears it. */
          }
        });
      } catch (java.util.concurrent.RejectedExecutionException closed) {
        /* Closed. */
      }
    }
  }

  /** The provider answered and said no (a status, not a WebSocket): a bad key, no credit. Else unreached. */
  static boolean refused(IOException ex) {
    String m = String.valueOf(ex.getMessage());
    // 429 and 5xx are AssemblyAI busy or down for a moment: tried again, visibly.
    if (m.matches("HTTP (429|5\\d\\d)\\b.*")) return false;
    return m.startsWith("HTTP ") || m.startsWith("not a WebSocket answer") || m.contains("certificate");
  }

  private synchronized boolean current(int s) {
    return s == session;
  }

  /** Tried again in a moment, recording on: a dropped connection or no internet (under the lock). */
  private void retry(String why) {
    connection = Connection.RETRYING;
    if (lostSince == 0) lostSince = clock.getAsLong();
    error = tr("%1$s. What's said until it's back isn't written down; it's tried again every few seconds.", why);
    log.accept("live transcript: " + why + "; trying again in " + retryMs / 1000.0 + " s");
    if (retryTimer != null) retryTimer.cancel(false);
    try {
      retryTimer =
          timers.schedule(
              () -> {
                synchronized (this) {
                  if (state == State.RECORDING && connection == Connection.RETRYING) {
                    connection = Connection.CLOSED;
                    connect();
                  }
                }
                changed();
              },
              retryMs,
              TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException closed) {
      /* Closed. */
    }
  }

  /** pause() under the lock, without telling (the caller does). */
  private void pauseLocked() {
    if (state != State.RECORDING) return;
    state = State.PAUSED;
    transcript.recordedMs += clock.getAsLong() - recordingSince;
    recordingSince = 0;
    // With another service the words said meanwhile still come: drained() says when they couldn't.
    if (line == null && lostSince > 0 && clock.getAsLong() - lostSince > RING_CHUNKS * 100L)
      transcript.add(new Turn(GAP, gapText(lostSince, clock.getAsLong()), clock.getAsLong()));
    lostSince = 0;
    if (retryTimer != null) retryTimer.cancel(false);
    chunk.reset();
    ring.clear();
    endSession();
    save(transcript);
  }

  /** Asks AssemblyAI for the last words (Terminate), and closes once they came or after a while (under the lock). */
  private void endSession() {
    if (line != null) {
      SpeechLine l = line;
      // Not under this lock: it may tell drained() at once.
      connector.execute(l::drain);
      return;
    }
    WebSocket w = ws;
    if (w == null) {
      session++; // A connection still opening is closed when it opens.
      connection = Connection.CLOSED;
      return;
    }
    try {
      sender.execute(
          () -> {
            try {
              w.send("{\"type\":\"Terminate\"}");
            } catch (IOException closed) {
              /* Closed already. */
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException closed) {
      /* Closed. */
    }
    final int s = session;
    final Transcript t = transcript;
    try {
      timers.schedule(
          () -> {
            boolean was;
            synchronized (this) {
              was = s == session && ws == w;
              if (was) {
                keepPartial(t);
                ws = null;
                connection = Connection.CLOSED;
              }
            }
            if (was) {
              w.close();
              changed();
            }
          },
          TERMINATE_WAIT_MS,
          TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException closed) {
      w.close();
    }
  }

  private void ended(int code, String why, Transcript t) {
    synchronized (this) {
      ws = null;
      keepPartial(t);
      if (state != State.RECORDING) connection = Connection.CLOSED;
      else if (code == 1000 || code == 1005 || code == 1006) retry(tr("The connection to AssemblyAI ended (%1$s)", why.isEmpty() ? String.valueOf(code) : why));
      else {
        String reason = tr("AssemblyAI closed the connection: %1$s (%2$d)", why.isEmpty() ? tr("no reason given") : why, code);
        log.accept("live transcript: " + reason);
        pauseLocked();
        error = reason;
      }
    }
    changed();
  }

  private void message(String text, int s, Transcript t) {
    JSONObject m;
    try {
      m = new JSONObject(text);
    } catch (org.json.JSONException ex) {
      log.accept("live transcript: a message not understood, " + text.length() + " characters");
      return;
    }
    String type = m.optString("type");
    if (type.equals("Begin")) {
      JSONObject config = m.optJSONObject("configuration");
      String used = config == null ? "" : config.optString("model");
      log.accept("live transcript: AssemblyAI uses " + (used.isEmpty() ? "an unnamed model" : used) + (!used.isEmpty() && !used.equals(MODEL) ? ", not " + MODEL + " as asked" : ""));
      return;
    }
    if (type.equals("Error") || m.has("error")) {
      String why = tr("AssemblyAI: %1$s", m.has("error") ? m.optString("error") : text);
      synchronized (this) {
        log.accept("live transcript: " + why);
        pauseLocked();
        error = why;
      }
      changed();
      return;
    }
    if (!type.equals("Turn")) return;
    String key = s + ":" + m.optInt("turn_order", -1);
    String words = m.optString("transcript").trim();
    String speaker = m.isNull("speaker_label") ? "" : m.optString("speaker_label");
    synchronized (this) {
      if (finals.contains(key)) return;
      if (!words.isEmpty()) lastWords = clock.getAsLong();
      if (t != transcript) {
        // A late message for a transcript already ended: only its final words count, kept there.
        if (m.optBoolean("end_of_turn") && !words.isEmpty() && finals.add(key)) {
          t.add(new Turn(speaker, words, clock.getAsLong()));
          save(t);
        }
        return;
      }
      // A partial of another turn that never got its final (the turn moved on): kept, not dropped.
      if (partial != null && !partial.key().equals(key)) keepPartial(t);
      if (m.optBoolean("end_of_turn")) {
        finals.add(key);
        if (partial != null && partial.key().equals(key)) partial = null;
        if (!words.isEmpty()) {
          t.add(new Turn(speaker, words, clock.getAsLong()));
          save(t);
        }
      } else partial = words.isEmpty() ? null : new Partial(key, speaker, words);
    }
    changed();
  }

  /** The words of a turn the connection ended in are kept, not lost (under the lock). */
  private void keepPartial(Transcript t) {
    Partial p = partial;
    partial = null;
    if (p == null || t == null) return;
    finals.add(p.key());
    t.add(new Turn(p.speaker(), p.text(), clock.getAsLong()));
    save(t);
  }

  /** Under the lock: endedAt and recordedMs as of now, so a recording cut off keeps its length. */
  private void save(Transcript t) {
    t.endedAt = clock.getAsLong();
    long kept = t.recordedMs;
    if (t == transcript && recordingSince > 0) t.recordedMs += clock.getAsLong() - recordingSince;
    try {
      saveQuietly(t);
    } finally {
      t.recordedMs = kept;
    }
  }

  private void saveQuietly(Transcript t) {
    try {
      store.save(t);
    } catch (IOException | RuntimeException ex) {
      // Shown: words that aren't saved would be lost with the app.
      error = tr("The transcript couldn't be saved on this phone: %1$s", String.valueOf(ex.getMessage()));
      log.accept("live transcript: " + error);
    }
  }

  /** Saves the transcript as it is (after its meeting link changed). */
  synchronized void saveNow(Transcript t) {
    save(t);
  }

  private void changed() {
    try {
      onChange.run();
    } catch (RuntimeException ex) {
      log.accept("live transcript: the screen failed to update: " + ex);
    }
  }
}
