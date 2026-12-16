package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The live transcript and meeting mode for the whole app (the Mac's main/transcript.js): the one
 * transcript recording or paused (LiveTranscript), its meeting agent (Meeting.Feed), the saved
 * transcripts, and the agent's pages. The screen (TranscriptActivity) and the recording service
 * (TranscriptService) both work through it, so recording goes on with the screen closed.
 *
 * <p>Every 15 s it sends the agent what's new when it's due, and fetches the shown meeting's page
 * when it changed. A recording the app was closed in (Android ended the process) is found at the
 * next start and shown as stopped, saying so, with Resume.
 */
final class Transcripts {
  /** How often the timer checks whether the agent is due an update and whether its page changed. */
  static final long TICK_MS = 15_000;
  /** A meeting that just ended: its agent finishes the page after the last message, so it's fetched for a while still. */
  static final long ENDED_WATCH_MS = 10 * 60_000;
  /** The notification that says a recording stopped by itself. */
  static final String PROBLEM_CHANNEL = "transcript_problems";

  private static Transcripts instance;

  static synchronized Transcripts get(Context context) {
    if (instance == null) instance = new Transcripts(context.getApplicationContext());
    return instance;
  }

  final Context app;
  final LiveTranscript.Store store;
  final LiveTranscript live;
  final Meeting.Feed feed;
  final File log, pages;
  private final SharedPreferences state;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
  private final List<java.util.function.Consumer<String>> pageListeners = new CopyOnWriteArrayList<>();
  private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "transcript-tick"));

  /** The transcript the screen shows ("" = the one recording), and whether the screen is open. */
  volatile String viewed = "";
  volatile boolean screenOpen;
  /** What's wrong with the audio now (a call, a silenced microphone): "" when nothing. */
  volatile String audioWarning = "";
  /** Whether the phone's sound is recorded, and why not when it stopped ("" when nothing to say). */
  volatile boolean phoneSound;
  volatile String phoneNote = "";
  /** A meeting whose "[meeting ended]" didn't reach its agent (its ID, "" for none), and why. */
  volatile String endFailed = "", endError = "";
  private volatile String endedId = "";
  private volatile long endedUntil;
  /** The user paused (not a failure): no "stopped" notification. */
  private volatile boolean userStop;
  private LiveTranscript.State lastState = LiveTranscript.State.IDLE;
  private final java.util.concurrent.atomic.AtomicBoolean pushQueued = new java.util.concurrent.atomic.AtomicBoolean();
  /** A recording cut off that couldn't be read back ("" when none): said on screen. */
  volatile String recoverError = "";
  /** The transcript just ended (its last page still comes): one copy in memory, not a second from the file. */
  private volatile LiveTranscript.Transcript ended;

  private Transcripts(Context app) {
    this.app = app;
    I18n.init(app);
    store = new LiveTranscript.Store(new File(app.getFilesDir(), "transcripts"));
    pages = new File(app.getFilesDir(), "meeting-pages");
    //noinspection ResultOfMethodCallIgnored
    pages.mkdirs();
    log = new File(app.getFilesDir(), "transcript.log");
    state = app.getSharedPreferences("transcripts", Context.MODE_PRIVATE);
    live = new LiveTranscript(null, store, this::log, this::changed);
    feed =
        new Meeting.Feed(
            this::bb,
            this::save,
            this::log,
            System::currentTimeMillis,
            () -> app.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(ChiefSkills.USER_NAME, ""),
            this::changed,
            Meeting.EVERY_MS);
    endFailed = state.getString("endFailed", "");
    endError = state.getString("endError", "");
    recover();
    ticker.scheduleWithFixedDelay(this::tickQuietly, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
  }

  /** A transcript that was recording when the app was closed: taken up as stopped, saying so. */
  private void recover() {
    String cut = state.getString("recording", "");
    String id = state.getString("current", cut);
    state.edit().remove("recording").apply();
    if (id.isEmpty()) return;
    try {
      LiveTranscript.Transcript t = store.load(id);
      if (id.equals(cut)) {
        log("live transcript: " + id + " was recording when the app was closed; taken up as paused");
        live.adopt(t, tr("Recording stopped around %1$s: Android closed the app. Press Resume to go on in this transcript, or End.", LiveTranscript.clockTime(t.endedAt)));
        notifyProblem(tr("Live transcript paused"), tr("Recording stopped around %1$s: Android closed the app. Press Resume to go on in this transcript, or End.", LiveTranscript.clockTime(t.endedAt)));
      } else live.adopt(t, ""); // Paused when the app was closed: still the current one.
    } catch (Exception ex) {
      recoverError = tr("The transcript that was being recorded (%1$s) can't be read back: %2$s", id, String.valueOf(ex.getMessage()));
      log("live transcript: " + recoverError);
    }
  }

  private Meeting.Bb bb(int assistant) {
    BbBridge b = new BbBridge(app, Assistants.clamp(assistant));
    return new Meeting.Bb() {
      public org.json.JSONObject run(String code) throws Exception {
        return b.run(code);
      }

      public void tell(String threadId, String message) throws Exception {
        b.tell(threadId, message, List.of());
      }
    };
  }

  // ------------------------------------------------------------------ the log

  void log(String line) {
    HandsFreeLog.append(log, NetLog.stamp(System.currentTimeMillis()) + " " + line);
  }

  /** The last lines of the log, newest last. */
  String recentLog(int lines) {
    String all = HandsFreeLog.read(log);
    String[] l = all.split("\n");
    int from = Math.max(0, l.length - lines);
    return String.join("\n", java.util.Arrays.copyOfRange(l, from, l.length));
  }

  // ------------------------------------------------------------------ listening

  void listen(Runnable r) {
    listeners.add(r);
  }

  void unlisten(Runnable r) {
    listeners.remove(r);
  }

  void listenPages(java.util.function.Consumer<String> r) {
    pageListeners.add(r);
  }

  void unlistenPages(java.util.function.Consumer<String> r) {
    pageListeners.remove(r);
  }

  /** The screen and the notification hear each change, at most every 100 ms. */
  void changed() {
    if (!pushQueued.compareAndSet(false, true)) return;
    main.postDelayed(
        () -> {
          pushQueued.set(false);
          LiveTranscript.State s = live.state();
          if (lastState == LiveTranscript.State.RECORDING && s != LiveTranscript.State.RECORDING) stoppedRecording();
          lastState = s;
          TranscriptService.update();
          for (Runnable r : listeners) r.run();
        },
        100);
  }

  /** Recording ended: the service stops; when it wasn't the user, a notification says why. */
  private void stoppedRecording() {
    state.edit().remove("recording").apply();
    TranscriptService.stop(app);
    if (userStop) {
      userStop = false;
      return;
    }
    String why = live.snapshot().error();
    if (why.isEmpty()) why = tr("It stopped without saying why. The log on the transcript screen (⋯ → Recording log) has the details.");
    notifyProblem(tr("Live transcript paused"), why);
  }

  void notifyProblem(String title, String text) {
    try {
      NotificationManager m = app.getSystemService(NotificationManager.class);
      if (m == null) return;
      if (m.getNotificationChannel(PROBLEM_CHANNEL) == null)
        m.createNotificationChannel(new NotificationChannel(PROBLEM_CHANNEL, tr("Live transcript problems"), NotificationManager.IMPORTANCE_DEFAULT));
      PendingIntent tap = PendingIntent.getActivity(app, 7, new Intent(app, TranscriptActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
      m.notify(
          31,
          new Notification.Builder(app, PROBLEM_CHANNEL)
              .setSmallIcon(R.drawable.ic_mic)
              .setContentTitle(title)
              .setContentText(text)
              .setStyle(new Notification.BigTextStyle().bigText(text))
              .setContentIntent(tap)
              .setAutoCancel(true)
              .build());
    } catch (RuntimeException ex) {
      log("live transcript: couldn't post the notification (" + ex.getMessage() + ")");
    }
  }

  // ------------------------------------------------------------------ recording

  /** The AssemblyAI key, or why there's none. */
  String key() throws IOException {
    String k;
    try {
      k = new Vault(app).get(StreamingSpeech.ASSEMBLYAI_KEY);
    } catch (Exception ex) {
      throw new IOException(tr("The AssemblyAI key can't be read on this phone: %1$s. Save it again in Settings → Hands-free → Live transcription model.", String.valueOf(ex.getMessage())), ex);
    }
    if (k == null || k.trim().isEmpty()) throw new IOException(tr("Add your AssemblyAI key first: Settings → Hands-free → Live transcription model."));
    return k.trim();
  }

  /** Recording starts (the service has the microphone): a new transcript, or the paused one goes on. */
  void start(String key) {
    live.key(key);
    endFailed = "";
    userStop = false;
    audioWarning = "";
    live.start();
    LiveTranscript.Transcript t = live.transcript();
    if (t != null) state.edit().putString("recording", t.id).putString("current", t.id).apply();
  }

  /** The recording couldn't start or stopped (the microphone): paused, saying why. */
  void failed(String why) {
    live.stopWith(why);
  }

  void pause() {
    userStop = true;
    live.pause();
    state.edit().remove("recording").apply();
    TranscriptService.stop(app);
  }

  /**
   * Ends this transcript: the next Start begins a new one. A meeting's agent gets "[meeting
   * ended]" with what wasn't sent yet (blocking: bb is asked).
   */
  void newTranscript() throws Exception {
    userStop = true;
    TranscriptService.stop(app);
    LiveTranscript.Transcript t = live.finish();
    state.edit().remove("recording").remove("current").apply();
    audioWarning = phoneNote = "";
    if (t != null && t.meeting != null) {
      ended = t;
      endedId = t.id;
      endedUntil = System.currentTimeMillis() + ENDED_WATCH_MS;
      sendEnd(t);
    }
  }

  /** Sends "[meeting ended]" (again, after it failed). */
  void sendEnd(LiveTranscript.Transcript t) throws Exception {
    try {
      feed.send(t, false, true, null);
      if (t.id.equals(endFailed)) {
        endFailed = endError = "";
        state.edit().remove("endFailed").remove("endError").apply();
      }
    } catch (Exception ex) {
      endFailed = t.id;
      endError = feed.error.isEmpty() ? String.valueOf(ex.getMessage()) : feed.error;
      notifyProblem(tr("“[meeting ended]” didn't reach the meeting agent"), endError);
      state.edit().putString("endFailed", endFailed).putString("endError", endError).apply();
      throw ex;
    } finally {
      changed();
    }
  }

  void sendNow() throws Exception {
    LiveTranscript.Transcript t = live.transcript();
    if (t == null) throw new IOException(tr("Nothing is being recorded."));
    feed.send(t, true, false, live.partial());
  }

  // ------------------------------------------------------------------ transcripts

  /** A saved transcript, or the one recording now (its turns as they are). */
  LiveTranscript.Transcript load(String id) throws IOException {
    LiveTranscript.Transcript t = live.transcript();
    if (t != null && t.id.equals(id)) return t;
    LiveTranscript.Transcript e = ended;
    if (e != null && e.id.equals(id)) return e;
    return store.load(id);
  }

  private void save(LiveTranscript.Transcript t) {
    LiveTranscript.Transcript now = live.transcript();
    if (now == t) live.saveNow(t);
    else
      try {
        store.save(t);
      } catch (IOException ex) {
        log("live transcript: " + t.id + " couldn't be saved: " + ex.getMessage());
        feed.error = tr("The transcript couldn't be saved on this phone: %1$s", String.valueOf(ex.getMessage()));
      }
  }

  void remove(String id) throws IOException {
    LiveTranscript.Transcript t = live.transcript();
    if (t != null && t.id.equals(id)) throw new IOException(tr("This transcript is still the current one: press End first, then delete it."));
    LiveTranscript.Transcript e = ended;
    if (e != null && e.id.equals(id)) {
      ended = null;
      endedId = "";
    }
    store.remove(id);
    //noinspection ResultOfMethodCallIgnored
    pageFile(id).delete();
    log("live transcript: deleted " + id);
  }

  /** Delete local data: every transcript, page and the log (nothing may be recording). */
  static void deleteAll(Context context) {
    Transcripts t = get(context);
    t.userStop = true;
    TranscriptService.stop(context);
    t.live.finish();
    t.state.edit().clear().apply();
    t.ended = null;
    t.endedId = t.endFailed = t.endError = t.phoneNote = t.audioWarning = t.recoverError = "";
    t.feed.error = t.feed.pageError = "";
    for (File dir : new File[] {t.store.dir, t.pages}) {
      File[] files = dir.listFiles();
      if (files != null) for (File f : files) //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
    //noinspection ResultOfMethodCallIgnored
    t.log.delete();
  }

  File pageFile(String id) {
    if (!id.matches("[\\w-]+")) throw new IllegalArgumentException("Not a transcript: " + id);
    return new File(pages, id + ".html");
  }

  /** When the saved page was last written (0: none). */
  long pageTime(String id) {
    return id == null || id.isEmpty() ? 0 : pageFile(id).lastModified();
  }

  /** The agent's page for a transcript, "" before there is one. */
  String page(String id) {
    if (id == null || id.isEmpty()) return "";
    File f = pageFile(id);
    try {
      return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
    } catch (IOException ex) {
      log("meeting: the saved page of " + id + " can't be read: " + ex.getMessage());
      return "";
    }
  }

  // ------------------------------------------------------------------ meeting mode

  void link(String id, String idOrLink, int assistant) throws Exception {
    feed.link(load(id), idOrLink, assistant);
  }

  void startNew(String id, int assistant) throws Exception {
    feed.startNew(load(id), assistant);
  }

  void unlink(String id) throws Exception {
    feed.unlink(load(id));
    //noinspection ResultOfMethodCallIgnored
    pageFile(id).delete();
  }

  /** The screen shows this transcript now ("" = the one recording): its page is fetched at once. */
  void view(String id) {
    viewed = id;
    ticker.execute(this::tickQuietly);
  }

  private void tickQuietly() {
    try {
      tick();
    } catch (Throwable ex) {
      log("meeting: the 15 s check failed: " + ex);
    }
  }

  /** Sends the agent what's new when it's due, and fetches the shown meeting's page when it changed. */
  private void tick() { // One at a time: the ticker has one thread. Not under a lock: bb may take a minute.
    LiveTranscript.Transcript t = live.transcript();
    if (t != null && live.state() == LiveTranscript.State.RECORDING && feed.due(t))
      try {
        feed.send(t, false, false, null);
      } catch (Exception ex) {
        /* feed.error shows it; it's tried again at the next tick. */
      }
    if (!endedId.isEmpty() && System.currentTimeMillis() > endedUntil) endedId = "";
    java.util.Set<String> ids = new java.util.LinkedHashSet<>();
    if (screenOpen) ids.add(viewed.isEmpty() ? t == null ? "" : t.id : viewed);
    ids.add(endedId);
    for (String id : ids) {
      if (id.isEmpty()) continue;
      LiveTranscript.Transcript shown;
      try {
        shown = load(id);
      } catch (IOException ex) {
        continue;
      }
      if (shown.meeting == null) continue;
      try {
        Meeting.Page p = feed.page(shown);
        if (p != null && p.html() != null) Files.write(pageFile(id).toPath(), p.html().getBytes(StandardCharsets.UTF_8));
        if (p != null) main.post(() -> {
          for (java.util.function.Consumer<String> l : pageListeners) l.accept(id);
        });
      } catch (Exception ex) {
        /* feed.pageError shows it; tried again at the next tick. */
      }
      changed();
    }
  }

  /** "Wed 16 Dec, 14:05" in the phone's language. */
  static String when(long ms) {
    return new java.text.SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(new java.util.Date(ms));
  }
}
