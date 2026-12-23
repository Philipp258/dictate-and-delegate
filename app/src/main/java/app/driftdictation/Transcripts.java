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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The live transcript for the whole app: the one transcript recording or paused (LiveTranscript) and
 * the saved ones. The screen (TranscriptActivity) and the recording service (TranscriptService)
 * both work through it, so recording goes on with the screen closed.
 *
 * <p>A recording the app was closed in (Android ended the process) is found at the next start and
 * shown as stopped, saying so, with Resume.
 */
final class Transcripts {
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
  final File log;
  private final SharedPreferences state;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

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

  private Transcripts(Context app) {
    this.app = app;
    I18n.init(app);
    store = new LiveTranscript.Store(new File(app.getFilesDir(), "transcripts"));
    log = new File(app.getFilesDir(), "transcript.log");
    state = app.getSharedPreferences("transcripts", Context.MODE_PRIVATE);
    live = new LiveTranscript(null, store, this::log, this::changed);
    recover();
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

  /** Ends this transcript: the next Start begins a new one. */
  void newTranscript() {
    userStop = true;
    TranscriptService.stop(app);
    live.finish();
    state.edit().remove("recording").remove("current").apply();
    audioWarning = phoneNote = "";
  }

  // ------------------------------------------------------------------ transcripts

  /** A saved transcript, or the one recording now (its turns as they are). */
  LiveTranscript.Transcript load(String id) throws IOException {
    LiveTranscript.Transcript t = live.transcript();
    if (t != null && t.id.equals(id)) return t;
    return store.load(id);
  }

  void remove(String id) throws IOException {
    LiveTranscript.Transcript t = live.transcript();
    if (t != null && t.id.equals(id)) throw new IOException(tr("This transcript is still the current one: press End first, then delete it."));
    store.remove(id);
    log("live transcript: deleted " + id);
  }

  /** Delete local data: every transcript and the log (nothing may be recording). */
  static void deleteAll(Context context) {
    Transcripts t = get(context);
    t.userStop = true;
    TranscriptService.stop(context);
    t.live.finish();
    t.state.edit().clear().apply();
    t.phoneNote = t.audioWarning = t.recoverError = "";
    for (File dir : new File[] {t.store.dir, new File(t.app.getFilesDir(), "meeting-pages") /* Pages kept by an app before 4.0. */}) {
      File[] files = dir.listFiles();
      if (files != null) for (File f : files) //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
    //noinspection ResultOfMethodCallIgnored
    t.log.delete();
  }

  /** "Wed 16 Dec, 14:05" in the phone's language. */
  static String when(long ms) {
    return new java.text.SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(new java.util.Date(ms));
  }
}
