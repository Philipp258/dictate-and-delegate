package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.os.*;
import android.widget.*;
import java.io.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/**
 * Writes recordings down with the accurate speech model once they're over: a chat's final text
 * (ChatHub hands over the sound), a recording kept to retry, a redo with another model. In the
 * background, each on its own, with its tries and errors on the note. What a note is for goes on
 * from there: to its assistant (NoteFlow), or back to its chat (ChatHub.written). Also the home of
 * the notes' common helpers.
 */
public final class DictationService extends Service {
  static final String RETRY = "retry",
      DISCARD = "discard",
      COMPARE = "compare";

  /** Notes change from several threads (upload, Refine, the assistant, the app); one at a time. */
  static final Object NOTES = new Object();

  static volatile DictationService instance;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService actions = Executors.newFixedThreadPool(3);
  /** Recordings being written down, each on its own thread: none waits for another. */
  private final ExecutorService transcribers = Executors.newCachedThreadPool();
  /** Jobs done whose result the main thread hasn't taken yet: the service waits for them too. */
  private final java.util.concurrent.atomic.AtomicInteger reporting = new java.util.concurrent.atomic.AtomicInteger();
  private volatile boolean alive;
  private Vault vault;
  private SharedPreferences prefs;
  /** Messages on their way; the service waits for them. */
  private int working;

  static File audio(Context context) {
    return new File(context.getNoBackupFilesDir(), "pending.pcm");
  }

  /** Writes a kept recording down (again), in the background. */
  static void write(Context c, String noteId) {
    Intent i = new Intent(c, DictationService.class).setAction(RETRY).putExtra("noteId", noteId);
    if (instance == null) c.startForegroundService(i);
    else c.startService(i);
  }

  @Override
  public void onCreate() {
    super.onCreate();
    alive = true;
    instance = this;
    I18n.init(this);
    vault = new Vault(this);
    prefs = getSharedPreferences("settings", MODE_PRIVATE);
    QuietNotifications.initialize(this);
    // Left from before: a recording an older version of the app was stopped in, and ones whose
    // writing down was cut off become notes to retry; none blocks.
    adoptLeftover();
    resume(markOrphans(this));
  }

  /**
   * Recordings whose writing down was cut off (Android stopped the app) go on by themselves while
   * they're fresh (NoteFlow.AUTO_MS), in the background; older ones wait, visible, for Retry.
   */
  private void resume(java.util.List<String> cutOff) {
    long now = System.currentTimeMillis();
    for (String id : cutOff) {
      HistoryEntry e = load(this, id);
      if (e == null || e.json.optBoolean("interrupted") || now - NoteFlow.recordedAt(e.json) > NoteFlow.AUTO_MS) continue;
      try {
        update(this, id, n -> NoteFlow.event(n.json, now, "the app was stopped while writing it down; going on by itself"));
        requireKey(this);
        retryNote(id);
      } catch (Exception ignored) {
        /* It stays to retry, and says so. */
      }
    }
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    try {
      foreground();
      String action = intent == null ? "" : String.valueOf(intent.getAction());
      if (COMPARE.equals(action)) {
        String id = intent.getStringExtra("recordingId"), model = intent.getStringExtra("model");
        if (model == null || model.isBlank()) throw new IOException(tr("Choose a model first."));
        requireKey(this);
        File saved = new AudioArchive(this).get(id);
        if (saved == null)
          throw new IOException(tr("Audio has expired or was deleted. Text is still saved."));
        String session = intent.getStringExtra("sessionId");
        if (session == null || session.isBlank()) session = java.util.UUID.randomUUID().toString();
        recordings(this).mkdirs();
        java.nio.file.Files.copy(saved.toPath(), recording(this, session).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        synchronized (NOTES) {
          try (HistoryStore history = new HistoryStore(this)) {
            HistoryEntry entry = HistoryEntry.create(session, model, saved.length() / (double) AudioFiles.BYTES_PER_SECOND);
            entry.json.put("recordingId", id);
            history.save(entry);
          }
        }
        retryNote(session);
      } else if (RETRY.equals(action)) {
        // One note at a time, the one asked for: never all kept recordings at once (that sent an
        // old one in 3.7.2, see NoteFlow).
        adoptLeftover();
        String id = intent.getStringExtra("noteId");
        if (id == null || id.isEmpty()) throw new IOException(tr("Open the recording you want to retry and tap Retry there."));
        requireKey(this);
        retryNote(id);
      } else if (DISCARD.equals(action)) {
        String id = intent.getStringExtra("noteId");
        for (String i : id == null || id.isEmpty() ? unfinished(this) : java.util.List.of(id)) discard(this, i);
      }
    } catch (Exception ex) {
      Toast.makeText(this, friendly(ex), Toast.LENGTH_LONG).show();
      String id = intent == null ? null : intent.getStringExtra("noteId");
      if (id != null) ChatHub.get(this).written(id, friendly(ex));
    }
    finishIdle();
    return START_NOT_STICKY; // Never silently started again after a force-stop, crash or reboot.
  }

  private void foreground() {
    startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
  }

  private Notification notification() {
    return new Notification.Builder(this, QuietNotifications.CHANNEL)
        .setSmallIcon(app.driftdictation.R.drawable.ic_mic)
        .setContentTitle(tr("Writing down a recording"))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build();
  }

  /** Nothing is left to do: it ends by itself. */
  private void finishIdle() {
    if (working > 0 || !JOBS.isEmpty() || reporting.get() > 0) return;
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  @Override
  public void onConfigurationChanged(android.content.res.Configuration config) {
    super.onConfigurationChanged(config);
    I18n.init(this); // The language may have changed while the service runs.
  }

  // ------------------------------------------------------------------ notes

  interface Change {
    void apply(HistoryEntry e) throws Exception;
  }

  /** Loads a note, changes it and saves it, one change at a time. */
  static void update(Context context, String id, Change change) throws Exception {
    synchronized (NOTES) {
      try (HistoryStore h = new HistoryStore(context)) {
        HistoryEntry e = h.get(id);
        if (e == null) throw new IOException(tr("This recording was deleted."));
        change.apply(e);
        h.save(e);
      }
    }
  }

  /** The same for the note that sent a request (found by its ID); false when there is none. */
  static boolean changeByRequest(Context context, String request, Change change) throws Exception {
    synchronized (NOTES) {
      try (HistoryStore h = new HistoryStore(context)) {
        for (HistoryEntry e : h.list(300, 0))
          if (request.equals(e.json.optString("chiefRequest"))) {
            change.apply(e);
            h.save(e);
            revised(context);
            return true;
          }
      }
    }
    return false;
  }

  /** Saves a note that isn't from a recording. */
  static void save(Context context, HistoryEntry entry) throws Exception {
    synchronized (NOTES) {
      try (HistoryStore h = new HistoryStore(context)) {
        h.save(entry);
      }
    }
    revised(context);
  }

  /** The notes changed: whoever shows them reads them again. */
  private static void revised(Context context) {
    context.getSharedPreferences("settings", MODE_PRIVATE).edit().putLong("historyRevision", System.nanoTime()).apply();
  }

  static HistoryEntry load(Context context, String id) {
    synchronized (NOTES) {
      try (HistoryStore h = new HistoryStore(context)) {
        return h.get(id);
      } catch (Exception ex) {
        return null;
      }
    }
  }

  private static String text(Context context, String id) {
    HistoryEntry e = load(context, id);
    return e == null ? "" : e.text();
  }

  /**
   * Every call to OpenRouter starts here: recording, redo and processing again. Without a key
   * nothing is recorded that couldn't be transcribed.
   */
  static void requireKey(Context context) throws IOException {
    if (!OpenRouter.ready(context))
      throw new IOException(Cloud.on() ? Cloud.words("signed_out", "") : tr("Add your OpenRouter key in Dictate & Delegate's Settings first."));
  }

  /** What the activity log calls sending it to an assistant, and its target. */
  static final String LINK_STEP = "link", LINK_TARGET = "assistant";

  /** Notes being sent right now: a second send of one (Retry while the outbox tries) waits its turn. */
  private static final java.util.Set<String> SENDING = new java.util.HashSet<>();

  /**
   * Who asks for a send, which decides whether it may go (NoteFlow): AUTO only a fresh note that is
   * due (the flow by itself), NOW also one waiting for its next try (the assistant just took something), USER
   * any (the user tapped Send or the assistant button now: it's meant for the assistant from now on).
   */
  enum Send {
    AUTO,
    NOW,
    USER
  }

  /** The user's Send, to the assistant the note is meant for. */
  static String sendNote(Context context, String id) {
    return sendNote(context, id, -1, Send.USER);
  }

  /**
   * Hands what was said, with pasted text as context and the note's request ID, to the assistant of
   * an assistant (-1: the one it's meant for), if NoteFlow lets it go for who asks. On failure the
   * note keeps why; while it's fresh the outbox tries again by itself (same request ID, checked
   * first, so it never arrives twice). Returns null when it's there (now or before), else why not.
   */
  static String sendNote(Context context, String id, int assistant, Send mode) {
    synchronized (SENDING) {
      while (SENDING.contains(id))
        try {
          SENDING.wait();
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          return tr("It was interrupted. Try again.");
        }
      SENDING.add(id);
    }
    NetLog.forNote(id);
    try {
      return sendNoteOnce(context, id, assistant, mode);
    } finally {
      NetLog.forNote(null);
      synchronized (SENDING) {
        SENDING.remove(id);
        SENDING.notifyAll();
      }
    }
  }

  private static String sendNoteOnce(Context context, String id, int to, Send mode) {
    long now = System.currentTimeMillis();
    String[] claim = {null, null, null}; // request, "again", refusal
    int[] target = {0};
    try {
      // Claimed under the notes' lock: whether it may go, and its request ID saved before anything goes out.
      update(
          context,
          id,
          e -> {
            if (NoteFlow.sent(e.json)) {
              claim[2] = "";
              return;
            }
            if (mode == Send.USER) {
              int a = to >= 0 ? Assistants.clamp(to) : NoteFlow.assistant(e.json);
              if (!NoteFlow.meantForAssistant(e.json) || NoteFlow.assistant(e.json) != a) NoteFlow.wantSent(e.json, a, now);
              NoteFlow.confirm(e.json, now);
            }
            NoteFlow.Delivery d = NoteFlow.delivery(e.json, now);
            boolean may =
                d == NoteFlow.Delivery.DUE
                    || d == NoteFlow.Delivery.WAITING && mode != Send.AUTO
                    || d == NoteFlow.Delivery.NEEDS_OK && mode == Send.USER;
            if (!may) {
              claim[2] =
                  d == NoteFlow.Delivery.NEEDS_TRANSCRIPT
                      ? tr("It isn't written down yet.")
                      : d == NoteFlow.Delivery.SENDING
                          ? tr("It's being sent already.")
                          : d == NoteFlow.Delivery.NONE ? tr("It isn't meant for an assistant.") : tr("It waits for you: open the recording to read it, then send it.");
              return;
            }
            String request = e.json.optString("chiefRequest");
            claim[1] = request.isEmpty() ? null : "again";
            if (request.length() < 8) request = LinkClient.newId();
            target[0] = NoteFlow.assistant(e.json);
            NoteFlow.beginSend(e.json, request, target[0], now);
            claim[0] = request;
          });
    } catch (Exception ex) {
      return friendly(ex);
    }
    if (claim[2] != null) return claim[2].isEmpty() ? null : claim[2];
    String request = claim[0];
    boolean again = claim[1] != null;
    int assistant = target[0];
    HistoryEntry entry = load(context, id);
    if (entry == null) return tr("This recording was deleted.");
    // chiefText: the user sent it from a redo's version, whose words go.
    String said = entry.json.optString("chiefText", entry.json.optString("original", entry.text()));
    long asked = SystemClock.elapsedRealtime();
    String why = null;
    Exception cause = null;
    Link.Sent sent = null;
    try {
      Attachments attachments = new Attachments(context);
      sent = Link.need(context, assistant)
          .send(request, entry.json.optString("call"), said, NoteFlow.recordedAt(entry.json), attachments.pasted(entry.recordingId()), attachments.binaries(entry.recordingId()));
    } catch (Exception ex) {
      cause = ex;
      why = withDetail(friendly(ex), ex);
    }
    String failed = why;
    Link.Sent files = sent;
    boolean never = cause instanceof LinkClient.Refused no && !no.again; // Trying again doesn't help: your Send, after you read why.
    long ms = SystemClock.elapsedRealtime() - asked;
    long end = System.currentTimeMillis();
    Telemetry.message(assistant, id, request, ms, end - NoteFlow.waitingSince(entry.json), entry.json.optInt("chiefTries") + 1, false, cause);
    NoteFlow.Delivery after;
    HistoryEntry saved;
    try {
      update(
          context,
          id,
          e -> {
            if (!request.equals(e.json.optString("chiefRequest"))) return; // It got there, and "no answer comes" was here first.
            JSONObject step = e.step(LINK_STEP, LINK_TARGET, ms, null, failed);
            if (files != null && files.files() > 0) step.put("files", files.files());
            if (files != null && !files.failed().isEmpty()) step.put("filesFailed", String.join("; ", files.failed()));
            NoteFlow.log(e.json, end - ms, LINK_STEP, "assistant " + (assistant + 1) + " · request " + request + (again ? " (again)" : ""), ms, failed);
            if (never) NoteFlow.notSent(e.json, assistant, failed, end);
            else if (failed != null) NoteFlow.sendFailed(e.json, failed, end);
            else NoteFlow.sendDone(e.json, end);
          });
      saved = load(context, id);
    } catch (Exception ex) {
      return failed == null ? friendly(ex) : failed;
    }
    after = saved == null ? NoteFlow.Delivery.NONE : NoteFlow.delivery(saved.json, System.currentTimeMillis());
    String key = "chief:" + request;
    if (failed != null) {
      Outbox.failure(context, key, "chief", "Note, request " + request, failed, cause, assistant);
      if (saved != null && (after == NoteFlow.Delivery.NEEDS_OK || saved.json.optInt("chiefTries") >= 2))
        Problems.notSent(context, saved, failed);
    } else {
      Problems.clear(context, id);
      if (again || saved != null && saved.json.optInt("chiefTries") > 0) {
        Outbox.resolved(context, key);
        Outbox.worked(context, assistant);
      } else if (Outbox.failuresWaiting(context) > 0 || Outbox.waiting(context)) Outbox.worked(context, assistant); // Messages get through: what waits goes too.
    }
    return failed;
  }

  /** Plain words plus what technically went wrong, unless the words carry it already. */
  static String withDetail(String words, Throwable ex) {
    if (ex == null || words.contains("HTTP ") || ex.getClass() == IOException.class || ex instanceof Cloud.Refused) return words;
    String kind = NetLog.classify(ex);
    String message = ex.getMessage() == null ? "" : ex.getMessage().replaceAll("\\s+", " ").trim();
    if (message.length() > 300) message = message.substring(0, 300) + "…";
    if (kind.isEmpty() || kind.startsWith("app error"))
      return message.isEmpty() || words.contains(message) ? words + " (" + ex.getClass().getSimpleName() + ")" : words + " (" + message + ")";
    return words + " (" + kind + (message.isEmpty() || message.equals(kind) ? "" : ": " + message) + ")";
  }

  /** The note went to the assistant. */
  static boolean sentToAssistant(HistoryEntry entry) {
    return NoteFlow.sent(entry.json);
  }

  // ------------------------------------------------------------------ writing it down

  /**
   * A recording being written down, on its own thread (transcribers), so a new recording never
   * waits for one that is trying again. Its control stops it (Stop trying), also mid-upload.
   */
  static final class Job {
    final String id, recordingId;
    /** Why it was only silence (shown instead of "no speech"), or null. */
    volatile String silent;
    final OpenRouter.Control control = new OpenRouter.Control(OpenRouter.RETRY_BUDGET_MS);
    /** Discard while it ran: the audio goes once it stopped. */
    volatile boolean discard;
    /** Stop trying was tapped: an answer that still comes is kept, but nothing more is started. */
    volatile boolean stopped;
    /** Its thread runs (a job only registered isn't yet). */
    volatile boolean started;
    /** When you tapped stop (or Retry: again), and how many requests it took, for the technical data. */
    final long since = SystemClock.elapsedRealtime();
    volatile boolean again;
    volatile int parts, tries;
    volatile String used = "";

    Job(String id, String recordingId) {
      this.id = id;
      this.recordingId = recordingId;
    }
  }

  /** The recordings being written down now, by note ID. */
  static final java.util.Map<String, Job> JOBS = new ConcurrentHashMap<>();

  /**
   * Where a recording's audio waits until it's written down (then it moves to AudioArchive, whose
   * folder is "recordings" and is pruned: never the same).
   */
  static File recordings(Context context) {
    return new File(context.getNoBackupFilesDir(), "unsent");
  }

  static File recording(Context context, String id) {
    return new File(recordings(context), id + ".pcm");
  }

  /** The note (or a redo of it) is being written down right now. */
  static boolean transcribing(String noteId) {
    for (Job j : JOBS.values()) if (j.id.equals(noteId) || j.recordingId.equals(noteId)) return true;
    return false;
  }

  /** The recordings kept to retry: audio waiting, nothing writing it down. Newest first. */
  static java.util.List<String> unfinished(Context context) {
    File[] files = recordings(context).listFiles();
    java.util.List<File> kept = new java.util.ArrayList<>();
    if (files != null)
      for (File f : files)
        if (f.getName().endsWith(".pcm") && !JOBS.containsKey(f.getName().substring(0, f.getName().length() - 4))) kept.add(f);
    kept.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    java.util.List<String> ids = new java.util.ArrayList<>();
    for (File f : kept) ids.add(f.getName().substring(0, f.getName().length() - 4));
    return ids;
  }

  /**
   * The recording in pending.pcm becomes a note with its own audio file, with status: pending.pcm
   * is free for the next recording at once. What was attached while recording belongs to it.
   */
  private String handOver(String status) throws Exception {
    String id = prefs.getString("sessionId", "");
    if (id.isEmpty()) id = java.util.UUID.randomUUID().toString();
    String recordingId = prefs.getString("recordingId", "");
    return handOver(status, id, recordingId.isEmpty() ? id : recordingId);
  }

  private String handOver(String status, String id, String recordingId) throws Exception {
    File pcm = audio(this);
    String model = prefs.getString("sessionModel", new Profile(prefs).fixedModel());
    if (model.isEmpty()) model = new Profile(prefs).fixedModel();
    File to = recording(this, id);
    recordings(this).mkdirs();
    java.nio.file.Files.move(pcm.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    synchronized (NOTES) {
      try (HistoryStore history = new HistoryStore(this)) {
        HistoryEntry entry = history.get(id);
        if (entry == null) {
          entry = HistoryEntry.create(id, model, to.length() / (double) AudioFiles.BYTES_PER_SECOND);
          entry.json.put("recordingId", recordingId);
          entry.json.put("created", prefs.getLong("sessionCreated", System.currentTimeMillis()));
          entry.json.put("endedAt", System.currentTimeMillis()); // Your stop: from here on you wait.
          // Carry forward a version 1.0 checkpoint, whose billing metadata was not recorded.
          String legacy = vault.get("progress");
          if (!legacy.isEmpty()) {
            JSONObject old = new JSONObject(legacy);
            entry
                .json
                .put("offset", old.optLong("offset"))
                .put("text", old.optString("text"))
                .put("unpriced", old.optLong("offset") > 0 ? 1 : 0);
          }
        }
        entry.json.put("status", status);
        String input = prefs.getString("sessionInput", "");
        if (!input.isEmpty() && !entry.json.has("input")) entry.json.put("input", input);
        // Stopped without Stop (the app or the microphone): never sent anywhere without the user.
        if (status.equals("needs attention")) entry.json.put("interrupted", true);
        // The assistant button tapped while recording: the note is for that assistant.
        String chosen = prefs.getString("sessionIntent", "");
        if (!chosen.isEmpty()) {
          JSONObject c = new JSONObject(chosen);
          NoteFlow.wantSent(entry.json, Assistants.clamp(c.optInt("assistant")), c.optLong("at", System.currentTimeMillis()));
          NoteFlow.event(entry.json, c.optLong("at"), "you chose to send it to assistant " + (Assistants.clamp(c.optInt("assistant")) + 1) + " while recording");
        }
        if (recordingId.equals(id)) {
          Attachments attachments = new Attachments(this);
          attachments.claimPending(id);
          int attached = attachments.of(id).size();
          if (attached > 0) entry.json.put("attached", attached);
        }
        history.save(entry);
      }
    }
    vault.remove("progress");
    prefs
        .edit()
        .remove("sessionModel")
        .remove("sessionInput")
        .remove("sessionId")
        .remove("sessionCreated")
        .remove("recordingId")
        .remove("sessionIntent")
        .putLong("historyRevision", System.nanoTime())
        .commit();
    return id;
  }

  /** A recording left in pending.pcm while nothing records becomes a note to retry. */
  private void adoptLeftover() {
    File pcm = audio(this);
    if (!pcm.exists()) return;
    try {
      if (pcm.length() < 2) clearPending();
      else handOver("needs attention");
    } catch (Exception ignored) {
      /* It stays where it is; the next start tries again. */
    }
  }

  /**
   * Notes whose writing down was cut off (the app stopped) say so, and can be retried. Returns
   * them (not the ones that failed or were stopped on purpose).
   */
  static java.util.List<String> markOrphans(Context context) {
    java.util.List<String> ids = unfinished(context), cut = new java.util.ArrayList<>();
    if (ids.isEmpty()) return cut;
    synchronized (NOTES) {
      try (HistoryStore history = new HistoryStore(context)) {
        for (String id : ids) {
          HistoryEntry e = JOBS.containsKey(id) ? null : history.get(id);
          if (e != null && e.json.optString("status").equals("pending")) {
            e.json.put("status", "needs attention");
            NoteFlow.event(e.json, System.currentTimeMillis(), "writing it down was cut off (the app was stopped)");
            history.save(e);
            cut.add(id);
          }
        }
      } catch (Exception ignored) {
        /* They still show as unfinished. */
      }
    }
    return cut;
  }

  /**
   * Writes a kept recording down (again). What the note is meant for (NoteFlow) goes on once it's
   * written down.
   */
  private void retryNote(String id) throws IOException {
    if (JOBS.containsKey(id)) return;
    if (!recording(this, id).exists()) throw new IOException(tr("The audio of this recording is gone. Its text so far is in your recordings."));
    HistoryEntry e = load(this, id);
    if (e == null) throw new IOException(tr("This recording was deleted."));
    long now = System.currentTimeMillis();
    boolean again = e.json.has("transcribeFailed") || e.json.has("stoppedAt");
    if (again)
      try {
        update(
            this,
            id,
            n -> {
              n.json.remove("stoppedAt"); // Retry goes on from a Stop trying
              NoteFlow.event(n.json, now, "retry");
            });
      } catch (Exception ignored) {
        /* The retry still runs. */
      }
    Job job = new Job(id, e.recordingId());
    job.again = again;
    if (JOBS.putIfAbsent(id, job) != null) return;
    startJob(job);
  }

  /** Throws a kept recording's audio away (once it stopped, if it's being written down). */
  static void discard(Context context, String id) {
    Job j = JOBS.get(id);
    if (j != null) {
      j.discard = true;
      j.control.kill();
      return;
    }
    recording(context, id).delete();
    Problems.clear(context, id);
    synchronized (NOTES) {
      try (HistoryStore history = new HistoryStore(context)) {
        HistoryEntry e = history.get(id);
        if (e != null) Outbox.letGo(context, id, e.json);
        if (e != null && !e.json.optString("status").equals("complete") && !e.json.optString("status").equals("no speech")) {
          e.json.put("status", "audio discarded");
          long now = System.currentTimeMillis();
          NoteFlow.dropSend(e.json, now);
          NoteFlow.event(e.json, now, "you discarded the audio");
          history.save(e);
        }
      } catch (Exception ignored) {
        /* The audio is gone; the note may still say unfinished. */
      }
    }
    context.getSharedPreferences("settings", MODE_PRIVATE).edit().putLong("historyRevision", System.nanoTime()).apply();
  }

  /** Starts a job registered in JOBS. */
  private void startJob(Job job) {
    job.started = true;
    job.control.onRetry((attempt, waitMs, why) -> ChatHub.get(this).writing(job.id, why));
    prefs.edit().putLong("historyRevision", System.nanoTime()).apply();
    try {
      transcribers.execute(() -> transcribe(job));
    } catch (RejectedExecutionException ex) {
      JOBS.remove(job.id); // The service is going away; the note stays to retry.
    }
  }

  /** A tap (under 0.1 s: no word fits), or under a second of only digital silence (a microphone warming up). */
  static boolean nothingRecorded(File pcm) throws IOException {
    long bytes = pcm.exists() ? pcm.length() : -1;
    return bytes >= 0 && (bytes < AudioFiles.BYTES_PER_SECOND / 10 || bytes < AudioFiles.BYTES_PER_SECOND && AudioFiles.peak(pcm, true) <= AudioFiles.SILENT_PEAK);
  }

  /**
   * At the app's start: recordings with nothing in them that an earlier version marked "needs
   * attention" become "no speech". Their audio is kept like any other's.
   */
  static void settleNothing(Context context) {
    for (String id : unfinished(context)) {
      if (JOBS.containsKey(id)) continue;
      File pcm = recording(context, id);
      synchronized (NOTES) {
        try (HistoryStore history = new HistoryStore(context)) {
          HistoryEntry e = history.get(id);
          if (e == null || !e.json.optString("status").equals("needs attention") || e.offset() != 0 || !nothingRecorded(pcm)) continue;
          e.json.put("status", "no speech").put("offset", pcm.length() & ~1L);
          e.json.remove("transcribeFailed");
          NoteFlow.event(e.json, System.currentTimeMillis(), "nothing was recorded: settled as no speech");
          history.save(e);
          new AudioArchive(context).retain(e.recordingId(), pcm);
          pcm.delete();
          Outbox.resolved(context, "recording:" + id);
          Problems.clear(context, id);
        } catch (Exception ignored) {
          /* It stays as it was, to retry or discard. */
        }
      }
    }
  }

  /** Writes one recording down, chunk by chunk, resuming where an earlier try stopped. */
  private void transcribe(Job job) {
    String id = job.id;
    File pcm = recording(this, id);
    PowerManager.WakeLock lock =
        getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dictate & Delegate:transcribe");
    lock.setReferenceCounted(false);
    // Each 2-minute part may take a few minutes with busy retries.
    lock.acquire(Math.max(15 * 60_000L, (pcm.length() / AudioFiles.CHUNK_BYTES + 1) * 5 * 60_000L));
    long uploadStarted = SystemClock.elapsedRealtime();
    String failed = null, transcript = "";
    boolean cancelled = false, empty = false, redo = false;
    try (HistoryStore history = new HistoryStore(this)) {
      HistoryEntry entry;
      synchronized (NOTES) {
        entry = history.get(id);
      }
      if (entry == null) throw new IOException(tr("This recording was deleted."));
      if (entry.offset() == 0 && nothingRecorded(pcm)) {
        // A tap, or stopped before the microphone gave anything: like "no speech", also when Stop
        // trying came right after. Nothing to retry, so nothing "needs attention".
        NoteFlow.event(entry.json, System.currentTimeMillis(), "nothing recorded (" + pcm.length() * 1000 / AudioFiles.BYTES_PER_SECOND + " ms): not sent to the speech model");
        entry.json.put("offset", pcm.length() & ~1L);
      } else if (job.control.cancelled()) throw new OpenRouter.Cancelled(null);
      if (!pcm.exists()) throw new IOException(tr("The audio of this recording is gone. Its text so far is in your recordings."));
      // Only silence (digital zeros, as from a muted or blocked microphone): not sent to the speech
      // model, which would only say "no speech" (a headphone jack's input once recorded zeros, and
      // every note said "No speech recognized"). A final result, like no speech: nothing to retry.
      // Not under a second (a tap; a microphone warming up).
      int peak = entry.offset() == 0 && pcm.length() >= AudioFiles.BYTES_PER_SECOND ? AudioFiles.peak(pcm, true) : Integer.MAX_VALUE;
      if (peak <= AudioFiles.SILENT_PEAK) {
        String input = entry.json.optString("input");
        String silentWhy = input.isEmpty()
            ? tr("Only silence from the mic, not sent. Mic off in Quick Settings, or used by another app?")
            : tr("Only silence (%1$s), not sent. Mic off in Quick Settings, or used by another app?", input);
        entry.json.put("silent", silentWhy);
        job.silent = silentWhy;
        NoteFlow.event(entry.json, System.currentTimeMillis(), "the recording is only silence (peak " + peak + (input.isEmpty() ? "" : ", input " + input) + "): not sent to the speech model");
        entry.json.put("offset", pcm.length() & ~1L); // Nothing of it to write down.
        save(history, entry);
      }
      if (entry.json.optString("status").equals("needs attention")) entry.json.put("status", "pending");
      entry.json.remove("transcribeFailed");
      entry.json.remove("speechAskedAt");
      // Meant for an assistant: should Android stop the app mid-way, the outbox's look in a few minutes says so.
      if (NoteFlow.meantForAssistant(entry.json)) Outbox.soon(this, 5 * 60_000L);
      String model = entry.model();
      OpenRouter openRouter = new OpenRouter(this);
      // No language: the speech models detect it, also when you switch mid-note.
      java.util.List<String> words = new Profile(prefs).hintWords();
      // Busy answers (429, 5xx) are tried again here, switching to the fallback model, not inside the call.
      job.control.busyTries = 0;
      String[] plan = OpenRouter.busyPlan(model, new Profile(prefs).fallbackModel(model));
      NetLog.forNote(id);
      int chunks = 0;
      while (entry.offset() < (pcm.length() & ~1L)) {
        if (job.control.cancelled() || !alive) throw new OpenRouter.Cancelled(null);
        AudioFiles.Chunk chunk = AudioFiles.readChunk(pcm, entry.offset());
        chunks++;
        OpenRouter.Result result = null;
        long firstTry = System.currentTimeMillis();
        for (int round = 0; result == null; round++) {
          String use = plan[2 * round];
          entry.beginRequest();
          save(history, entry); // A lost response leaves an explicit unknown charge.
          long asked = SystemClock.elapsedRealtime(), at = System.currentTimeMillis();
          job.parts = chunks;
          job.tries++;
          job.used = use;
          String target = use + " · part " + chunks + " · " + AudioFiles.elapsed((chunk.nextOffset() - entry.offset()) * 1000 / AudioFiles.BYTES_PER_SECOND);
          try {
            result = openRouter.transcribe(chunk.wav(), use, words, job.control);
          } catch (OpenRouter.Busy busy) {
            // Nothing was written down; a 429 or 503 wasn't run, so it wasn't charged either.
            long ms = SystemClock.elapsedRealtime() - asked;
            if (OpenRouter.notRun(busy.status)) entry.json.put("unconfirmed", Math.max(0, entry.json.optInt("unconfirmed") - 1));
            entry.step("speech", use, ms, null, busy.getMessage());
            NoteFlow.log(entry.json, at, "speech", target + " · try " + (round + 1), ms, busy.getMessage());
            save(history, entry);
            if (2 * (round + 1) >= plan.length)
              throw new IOException(
                  tr("Tried %1$d times over %2$d s (%3$s), all busy. Last answer: %4$s", round + 1, (System.currentTimeMillis() - firstTry + 999) / 1000, models(plan), busy.getMessage()), busy);
            String next = plan[2 * (round + 1)];
            long pause = Math.max(Long.parseLong(plan[2 * (round + 1) + 1]), next.equals(use) ? Math.min(busy.retryAfterMs, 60_000) : 0);
            plan[2 * (round + 1) + 1] = Long.toString(pause);
            job.control.retrying(round + 1, pause, busy.shortWhy() + (next.equals(use) ? "" : ", " + tr("now with %1$s", shortModel(next))));
            if (pause > 0) job.control.pause(pause);
            continue;
          } catch (Exception failure) {
            long ms = SystemClock.elapsedRealtime() - asked;
            String why = withDetail(friendly(failure), failure);
            if (!job.control.formatNote.isEmpty()) NoteFlow.event(entry.json, at, job.control.formatNote);
            entry.step("speech", use, ms, null, why);
            NoteFlow.log(entry.json, at, "speech", target + " · try " + (round + 1), ms, why);
            save(history, entry);
            throw failure;
          }
          long ms = SystemClock.elapsedRealtime() - asked;
          if (!job.control.formatNote.isEmpty()) NoteFlow.event(entry.json, at, job.control.formatNote);
          entry.accept(result, chunk.nextOffset());
          entry.step("speech", use, ms, result.cost(), null);
          NoteFlow.log(entry.json, at, "speech", target + " · try " + (round + 1), ms, null);
          if (!use.equals(model)) entry.json.put("fallbackUsed", use);
          save(history, entry); // Text, cost, and resume offset commit together.
        }
      }
      empty = entry.text().isBlank();
      if (!empty && !entry.json.has("raw")) {
        // "raw" stays what the speech model wrote; "original" and "processed" are the two
        // versions you can switch between and edit.
        entry.json.put("raw", entry.text()).put("original", entry.text());
      }
      entry.json.put("status", empty ? "no speech" : "complete");
      NoteFlow.speechDone(entry.json);
      entry.json.put("processingMs", entry.json.optLong("processingMs") + SystemClock.elapsedRealtime() - uploadStarted);
      save(history, entry);
      Outbox.resolved(this, "recording:" + id);
      Telemetry.dictation(id, job.used, job.control.format, Math.round(entry.duration() * 1000), SystemClock.elapsedRealtime() - job.since, chunks, job.tries, job.again, empty ? "no speech" : "ok", null);
      Problems.clear(this, id);
      // Meant for an assistant: should the panel not send it (the app stopped meanwhile), the outbox does.
      if (NoteFlow.meantForAssistant(entry.json)) Outbox.soon(this, 45_000);
      redo = !entry.recordingId().equals(entry.id());
      synchronized (NOTES) {
        // Deleted right after the last save: nothing of it is kept.
        if (history.get(id) == null) throw new IOException(tr("This recording was deleted."));
        if (!empty && redo) history.prefer(entry);
        new AudioArchive(this).retain(entry.recordingId(), pcm);
      }
      pcm.delete();
      transcript = entry.text();
    } catch (Exception ex) {
      cancelled = ex instanceof OpenRouter.Cancelled || job.control.cancelled() || job.discard;
      // The service went away (Android, an update): cut off, not stopped by the user. It stays
      // "pending", so the next start goes on with it (markOrphans, resume) or the outbox says so.
      boolean shutdown = !alive && !job.stopped && !job.discard;
      failed = withDetail(friendly(ex), ex);
      synchronized (NOTES) {
        try (HistoryStore history = new HistoryStore(this)) {
          HistoryEntry entry = history.get(id);
          if (entry != null
              && !shutdown
              && !entry.json.optString("status").equals("complete")
              && !entry.json.optString("status").equals("no speech")) {
            entry.json.put("status", "needs attention");
            if (cancelled) {
              entry.json.put("transcribeFailed", failed);
              NoteFlow.event(entry.json, System.currentTimeMillis(), "writing it down stopped: " + failed);
            } else NoteFlow.speechFailed(entry.json, failed, System.currentTimeMillis());
            history.save(entry);
          }
        } catch (Exception ignored) {
          /* Keep the original error and recoverable audio. */
        }
      }
      Telemetry.dictation(id, job.used, job.control.format, pcm.length() * 1000 / AudioFiles.BYTES_PER_SECOND, SystemClock.elapsedRealtime() - job.since, job.parts, job.tries, job.again, cancelled ? "stopped" : "failed", cancelled ? null : ex);
      // For the next failure report: the recording is kept for Retry. Stop trying is yours.
      if (!cancelled)
        Outbox.failure(this, "recording:" + id, "recording", "Recording (writing it down)", failed, ex, Outbox.NONE);
    } finally {
      NetLog.forNote(null);
      reporting.incrementAndGet(); // the service stays until finished() took the result
      JOBS.remove(id);
      if (job.discard) discard(this, id);
      if (lock.isHeld()) lock.release();
      prefs.edit().putLong("historyRevision", System.nanoTime()).apply();
      String why = failed, text = transcript;
      boolean stopped = cancelled, nothing = empty, again = redo;
      main.post(() -> finished(job, why, stopped, nothing, text, again));
    }
  }

  /**
   * Saves the job's copy of its note, unless the note was deleted meanwhile (then it stops). What
   * the note is for and its delivery (NoteFlow.OWNED) come from the saved note: a choice made while
   * it's written down is never overwritten by this copy.
   */
  private static void save(HistoryStore history, HistoryEntry entry) throws Exception {
    synchronized (NOTES) {
      HistoryEntry saved = history.get(entry.id());
      if (saved == null) throw new IOException(tr("This recording was deleted."));
      NoteFlow.merge(entry.json, saved.json);
      history.save(entry);
    }
  }

  /** "mai-transcribe-2 and gpt-transcribe": the models a plan uses. */
  private static String models(String[] plan) {
    java.util.LinkedHashSet<String> m = new java.util.LinkedHashSet<>();
    for (int i = 0; i < plan.length; i += 2) m.add(shortModel(plan[i]));
    return String.join(" " + tr("and") + " ", m);
  }

  static String shortModel(String id) {
    int slash = id.indexOf('/');
    return slash < 0 ? id : id.substring(slash + 1);
  }

  /** A recording is written down (or not): its chat hears of it, and what it's for goes on. */
  private void finished(Job job, String failed, boolean cancelled, boolean empty, String transcript, boolean redo) {
    reporting.decrementAndGet();
    if (!alive) return;
    boolean shown = !redo && ChatHub.get(this).written(job.id, failed);
    if (failed == null && !empty) {
      if (!shown && !redo) Toast.makeText(this, tr("An earlier recording is written down. It's in your recordings."), Toast.LENGTH_LONG).show();
      // After Stop trying the text is kept (it was paid for), but nothing starts by itself. What
      // the note is for comes from the note: a retry from anywhere, or after the app was stopped,
      // goes on to the assistant it was meant for.
      HistoryEntry e = job.stopped ? null : load(this, job.id);
      long now = System.currentTimeMillis();
      NoteFlow.Delivery d = e == null ? NoteFlow.Delivery.NONE : NoteFlow.delivery(e.json, now);
      if (d == NoteFlow.Delivery.DUE) deliver(job.id, Send.AUTO);
      else if (d == NoteFlow.Delivery.NEEDS_OK) Problems.waitsForYou(this, e);
    } else if (failed == null) {
      if (job.silent != null) Problems.silent(this, job.id, job.silent);
    } else if (!cancelled && !job.discard) {
      HistoryEntry e = load(this, job.id);
      if (redo) {
        // A redo that failed: the note stays as it was, its audio is still in the archive, so the
        // copy goes and Redo can be tapped again. Said on the note page and here.
        recording(this, job.id).delete();
        try {
          update(this, job.id, n -> n.json.put("status", "redo failed").put("transcribeFailed", failed));
        } catch (Exception ignored) {
          /* Deleted meanwhile. */
        }
        Toast.makeText(this, tr("Redo failed: %1$s The text is unchanged; you can try again.", failed), Toast.LENGTH_LONG).show();
      } else if (e != null) Problems.notWritten(this, e, failed); // Fail loudly, until it's written down or discarded.
    }
    finishIdle();
  }

  private void deliver(String id, Send mode) {
    working++;
    actions.execute(
        () -> {
          try {
            sendNote(this, id, -1, mode);
          } finally {
            main.post(
                () -> {
                  working--;
                  finishIdle();
                });
          }
        });
  }

  static void copy(Context context, String text) {
    ClipData clip = ClipData.newPlainText("Dictate & Delegate transcript", text);
    PersistableBundle extras = new PersistableBundle();
    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
    clip.getDescription().setExtras(extras);
    context.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
  }

  private void clearPending() throws IOException {
    if (audio(this).exists() && !audio(this).delete())
      throw new IOException(tr("Could not delete saved audio. Try again after restarting Dictate & Delegate."));
    try (HistoryStore history = new HistoryStore(this)) {
      HistoryEntry entry = history.get(prefs.getString("sessionId", ""));
      if (entry != null
          && !entry.json.optString("status").equals("complete")
          && !entry.json.optString("status").equals("no speech")) {
        entry.json.put("status", "audio discarded");
        history.save(entry);
      }
    } catch (Exception ex) {
      throw new IOException(tr("Could not update history."), ex);
    }
    vault.remove("progress");
    prefs
        .edit()
        .remove("sessionModel")
        .remove("sessionInput")
        .remove("sessionId")
        .remove("sessionCreated")
        .remove("recordingId")
        .remove("sessionIntent")
        .putLong("historyRevision", System.nanoTime())
        .commit();
  }

  static String friendly(Exception ex) {
    // Dictate & Delegate's own errors are plain IOExceptions with a translated message. Subclasses come from
    // the network stack (connection reset, TLS, timeouts) and carry raw English, if anything.
    if (ex.getClass() == IOException.class && ex.getMessage() != null) return ex.getMessage();
    // These come with words that say what to do.
    if ((ex instanceof Cloud.Refused || ex instanceof OpenRouter.KeyRefused) && ex.getMessage() != null) return ex.getMessage();
    if (ex instanceof LinkClient.Later) return tr("No connection: %1$s.", Link.words(String.valueOf(ex.getMessage())));
    if (ex instanceof LinkClient.Refused) return tr("It wasn't taken: %1$s.", ex.getMessage());
    if (ex instanceof OpenRouter.Cancelled || ex instanceof OpenRouter.Busy || ex instanceof OpenRouter.Refused) return ex.getMessage();
    if (ex instanceof java.io.FileNotFoundException
        || ex instanceof java.nio.file.FileSystemException
        || ex instanceof java.io.EOFException
        || (ex.getMessage() != null && ex.getMessage().contains("ENOSPC")))
      return tr("Dictate & Delegate couldn't read or write its files. Check available storage, then retry.");
    if (ex instanceof IOException)
      return tr("The connection to OpenRouter was lost. Check your internet connection, then retry.");
    return tr(
            "Could not complete this action. Check microphone permission, available storage and"
                + " your saved key, then retry.");
  }

  @Override
  public void onDestroy() {
    alive = false;
    main.removeCallbacksAndMessages(null);
    // What's being written down stops and stays in the notes, to retry.
    for (Job j : JOBS.values()) {
      j.control.kill();
      if (!j.started) JOBS.remove(j.id); // registered, never run: kept in the notes to retry
    }
    transcribers.shutdownNow();
    actions.shutdown(); // A message on its way still goes.
    instance = null;
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
