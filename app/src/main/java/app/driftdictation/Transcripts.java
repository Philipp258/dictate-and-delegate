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
 * transcript recording or paused (LiveTranscript), what an assistant gets of it (Meeting.Feed), the saved
 * transcripts, and the pages of meetings. The screen (TranscriptActivity) and the recording service
 * (TranscriptService) both work through it, so recording goes on with the screen closed.
 *
 * <p>Every 15 s it looks whether the next part of a meeting is due. A recording the app was closed in (Android ended the process) is found at the
 * next start and shown as stopped, saying so, with Resume.
 */
final class Transcripts {
  /** How often it looks whether the next part of a meeting is due. */
  static final long TICK_MS = 15_000;
  /** The notification that says a recording stopped by itself. */
  static final String PROBLEM_CHANNEL = "transcript_problems";

  private static Transcripts instance;

  static synchronized Transcripts get(Context context) {
    if (instance == null) instance = new Transcripts(context.getApplicationContext());
    return instance;
  }

  /** There is a (new) network: a broken connection is tried at once. */
  static void networkChanged() {
    Transcripts t;
    synchronized (Transcripts.class) {
      t = instance;
    }
    if (t != null) t.live.networkChanged();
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

  /** Pages are fetched on a thread of their own: a slow line holds up nothing else. */
  private final java.util.concurrent.ExecutorService fetcher = Executors.newSingleThreadExecutor(r -> new Thread(r, "meeting-page"));
  /** Held while one of the lists in state is changed. */
  private final Object lists = new Object();

  /** The transcript the screen shows ("" = the one recording), and whether the screen is open. */
  volatile String viewed = "";
  volatile boolean screenOpen;
  /** What's wrong with the audio now (a call, a silenced microphone): "" when nothing. */
  volatile String audioWarning = "";
  /** Whether the phone's sound is recorded, and why not when it stopped ("" when nothing to say). */
  volatile boolean phoneSound;
  volatile String phoneNote = "";
  /** The user paused (not a failure): no "stopped" notification. */
  private volatile boolean userStop;
  private LiveTranscript.State lastState = LiveTranscript.State.IDLE;
  private final java.util.concurrent.atomic.AtomicBoolean pushQueued = new java.util.concurrent.atomic.AtomicBoolean();
  /** A recording cut off that couldn't be read back ("" when none): said on screen. */
  volatile String recoverError = "";
  /** The transcript just ended (late words may still come into it): one copy in memory, not a second from the file. */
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
    feed = new Meeting.Feed(ends(), files(), this::log, System::currentTimeMillis, this::changed, why -> notifyProblem(tr("The meeting isn't finished"), why + " " + tr("Live transcript → this meeting → Send again.")));
    recover();
    for (String ending : state.getStringSet("endings", java.util.Set.of())) came(f -> end(ending)); // The app was stopped while it told that a meeting is over.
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

  /** The assistants' links, for the feed. */
  private Meeting.Ends ends() {
    return new Meeting.Ends() {
      public String name(int assistant) {
        return Assistants.name(app, assistant);
      }

      public String host(int assistant) {
        return Link.identity(app, assistant);
      }

      public boolean takesMeetings(int assistant) {
        return Link.ready(app, assistant) && Link.accepts(app, assistant, "meeting");
      }

      public void send(int assistant, org.json.JSONObject frame) throws IOException {
        Link.need(app, assistant).meeting(frame);
      }

      public String page(int assistant, String file) throws IOException {
        try {
          return Link.need(app, assistant).client.download(file, Meeting.PAGE_MAX);
        } catch (LinkClient.FileRefused no) {
          if (no.status == 404) return null;
          throw no;
        }
      }

      public boolean going(int assistant, String meeting) {
        Link l = Link.quietly(app, assistant);
        return l != null && l.client.going(meeting);
      }

      public String trouble(int assistant) {
        Link l = Link.quietly(app, assistant);
        return l == null ? "" : l.trouble();
      }
    };
  }

  private Meeting.Store files() {
    return new Meeting.Store() {
      public LiveTranscript.Transcript load(String id) throws IOException {
        return Transcripts.this.load(id);
      }

      public void save(LiveTranscript.Transcript t) {
        Transcripts.this.save(t);
      }

      public void page(String id, String html) throws IOException {
        File f = pageFile(id), temp = new File(f.getPath() + ".tmp");
        Files.write(temp.toPath(), html.getBytes(StandardCharsets.UTF_8));
        Files.move(temp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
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
    notifyProblem(title, text, TranscriptActivity.class, 31);
  }

  void notifyProblem(String title, String text, Class<?> screen, int id) {
    try {
      NotificationManager m = app.getSystemService(NotificationManager.class);
      if (m == null) return;
      if (m.getNotificationChannel(PROBLEM_CHANNEL) == null)
        m.createNotificationChannel(new NotificationChannel(PROBLEM_CHANNEL, tr("Live transcript problems"), NotificationManager.IMPORTANCE_DEFAULT));
      PendingIntent tap = PendingIntent.getActivity(app, id == 31 ? 7 : id, new Intent(app, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
      m.notify(
          id,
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

  /** The translator's service writes, in cloud mode and without an AssemblyAI key. */
  boolean otherService() {
    return Cloud.on() || !hasKey(StreamingSpeech.ASSEMBLYAI_KEY) && TalkAccess.missing(app).isEmpty();
  }

  private boolean hasKey(String name) {
    try {
      String k = new Vault(app).get(name);
      return k != null && !k.isBlank();
    } catch (Exception ex) {
      return true; // Can't be read: key() says so.
    }
  }

  /** The AssemblyAI key ("" when another service writes), or why there's none. */
  String key() throws IOException {
    if (otherService()) {
      String why = TalkAccess.missing(app);
      if (!why.isEmpty()) throw new IOException(why);
      return "";
    }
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
    if (otherService()) {
      boolean soniox = TalkAccess.soniox(app);
      live.speech(TalkAccess.service(app, soniox, "transcript", () -> soniox ? new LiveSpeech.Soniox(null, null, 1500) : new LiveSpeech.Scribe()), TalkSession::words);
    } else live.speech(null, null);
    live.key(key);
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
   * Ends this transcript: the next Start begins a new one. If an assistant follows it, the rest goes
   * there, with its last words, and that it's over. Not on the main thread.
   */
  void newTranscript() {
    userStop = true;
    TranscriptService.stop(app);
    boolean followed = Meeting.followed(live.transcript());
    live.pause();
    long until = System.currentTimeMillis() + 3_500;
    while (followed && live.closing() && System.currentTimeMillis() < until) android.os.SystemClock.sleep(50);
    LiveTranscript.Transcript t = live.transcript();
    if (followed) {
      ended = t;
      ending(t.id, true);
    }
    state.edit().remove("recording").remove("current").commit();
    live.finish();
    audioWarning = phoneNote = "";
    if (followed) end(t.id);
  }

  /** The assistant that follows it gets the rest, and that it's over. What can't be stored is said, and tried at the next start. */
  private void end(String id) {
    try {
      feed.end(id);
      ending(id, false);
    } catch (IOException ex) {
      log("meeting: the end of " + id + " couldn't be told: " + ex.getMessage());
      if (!store.exists(id)) ending(id, false);
      else notifyProblem(tr("The meeting isn't finished"), String.valueOf(ex.getMessage()));
    }
  }

  void sendNow() throws IOException {
    LiveTranscript.Transcript t = live.transcript();
    if (t == null) throw new IOException(tr("Nothing is being recorded."));
    feed.send(t.id, true, live.partial());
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
        notifyProblem(tr("Live transcript"), tr("The transcript couldn't be saved on this phone: %1$s", String.valueOf(ex.getMessage())));
      }
  }

  Meeting.Kept meetingOf(String id) {
    try {
      return load(id).meeting;
    } catch (IOException unreadable) {
      return null; // It can be deleted all the same.
    }
  }

  void remove(String id) throws IOException {
    if (TalkHub.get(app).running(id)) throw new IOException(tr("This conversation is still going on. End it first, then delete it."));
    LiveTranscript.Transcript t = live.transcript();
    if (t != null && t.id.equals(id)) throw new IOException(tr("This transcript is still the current one: press End first, then delete it."));
    LiveTranscript.Transcript e = ended;
    if (e != null && e.id.equals(id)) {
      ended = null;
    }
    Meeting.Kept m = meetingOf(id);
    Link l = m == null ? null : Link.quietly(app, m.assistant);
    if (l != null) l.client.forgetWords(m.id); // What was said and hasn't gone doesn't go any more.
    feed.delete(id, () -> {
      store.remove(id);
      //noinspection ResultOfMethodCallIgnored
      pageFile(id).delete();
    });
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
    t.phoneNote = t.audioWarning = t.recoverError = "";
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

  /** When the page of a transcript was stored, 0 before there is one. */
  long pageAt(String id) {
    return id.isEmpty() ? 0 : pageFile(id).lastModified();
  }

  boolean hasPage(String id) {
    return !id.isEmpty() && pageFile(id).exists();
  }

  /** The page of a transcript's meeting, "" before there is one. Reads up to 2 MB: not on the main thread. */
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

  /** The assistant follows the transcript being recorded, from now on. */
  void follow(int assistant) throws IOException {
    LiveTranscript.Transcript t = live.transcript();
    if (t == null) throw new IOException(tr("Nothing is being recorded."));
    feed.follow(t, assistant);
  }

  /** Something of a meeting came from a link: seen to on the timer's thread, in order (the link may hold its locks). */
  void came(java.util.function.Consumer<Meeting.Feed> what) {
    ticker.execute(
        () -> {
          try {
            what.accept(feed);
          } catch (RuntimeException ex) {
            log("meeting: " + ex);
          }
        });
  }

  /** The page changed: which file it is is kept before the link takes the news for received, then it's fetched. */
  void page(String meeting, String file, String open) {
    String id = feed.page(meeting, file, open);
    if (id.isEmpty()) return;
    synchronized (lists) {
      java.util.Set<String> ids = new java.util.HashSet<>(state.getStringSet("pages", java.util.Set.of()));
      if (ids.add(id)) state.edit().putStringSet("pages", ids).commit();
    }
    fetcher.execute(this::fetchPages);
  }

  /** A page is still to be fetched, also from before the app was stopped. */
  boolean fetching() {
    return !state.getStringSet("pages", java.util.Set.of()).isEmpty();
  }

  /** A link is connected again. */
  void online() {
    if (!fetching()) return;
    feed.hurry();
    fetcher.execute(this::fetchPages);
  }

  private void fetchPages() {
    for (String id : new java.util.ArrayList<>(state.getStringSet("pages", java.util.Set.of())))
      try {
        if (feed.fetches(id, true)) {
          if (feed.fetch(id))
            main.post(() -> {
              for (java.util.function.Consumer<String> l : pageListeners) l.accept(id);
            });
          if (feed.fetches(id, false)) ticker.schedule(() -> fetcher.execute(this::fetchPages), feed.fetchIn(id) + 50, TimeUnit.MILLISECONDS);
        }
        synchronized (lists) {
          if (feed.fetches(id, false)) continue; // Again later.
          java.util.Set<String> ids = new java.util.HashSet<>(state.getStringSet("pages", java.util.Set.of()));
          ids.remove(id);
          state.edit().putStringSet("pages", ids).apply();
        }
      } catch (RuntimeException ex) {
        log("meeting: the page of " + id + ": " + ex);
      }
  }

  /** The end of a meeting that isn't finished, once more; should the app be stopped meanwhile, at its next start. */
  void sendAgain(String id) throws IOException {
    ending(id, true);
    feed.again(id);
    ending(id, false);
  }

  /** Notes that this meeting's end is still to be told (on: before it's tried), so it isn't lost with the app. */
  private void ending(String id, boolean on) {
    synchronized (lists) {
      java.util.Set<String> ids = new java.util.HashSet<>(state.getStringSet("endings", java.util.Set.of()));
      if (on ? ids.add(id) : ids.remove(id)) state.edit().putStringSet("endings", ids).commit();
    }
  }

  /** The screen shows this transcript now ("" = the one recording): a page that waits is fetched at once. */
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

  /** Sends what's new when it's due, and keeps the connection while a meeting is recorded or looked at. */
  private void tick() {
    if (fetching()) fetcher.execute(this::fetchPages);
    LiveTranscript.Transcript t = live.transcript();
    boolean recording = live.state() == LiveTranscript.State.RECORDING;
    if (recording && Meeting.followed(t)) {
      connected(t.meeting, Meeting.AFTER_MS);
      if (feed.due(t))
        try {
          feed.send(t.id, false, null);
        } catch (IOException ex) {
          log("meeting: " + ex.getMessage()); // Shown (feed.error); tried again at the next tick.
        }
    }
    if (!screenOpen) return;
    LiveTranscript.Transcript shown = t;
    if (!viewed.isEmpty())
      try {
        shown = load(viewed);
      } catch (IOException deleted) {
        return;
      }
    if (shown == null || shown.meeting == null || shown.meeting.id.isEmpty()) return;
    if (shown.meeting.host.equals(Link.identity(app, shown.meeting.assistant))) connected(shown.meeting, 60_000);
    changed(); // Whether the connection is there.
  }

  private void connected(Meeting.Kept m, long ms) {
    Link l = Link.quietly(app, m.assistant);
    if (l != null) l.client.hold(ms == Meeting.AFTER_MS ? "meeting" : "meeting page", ms);
  }

  /** "Wed 16 Dec, 14:05" in the phone's language. */
  static String when(long ms) {
    return new java.text.SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(new java.util.Date(ms));
  }
}
