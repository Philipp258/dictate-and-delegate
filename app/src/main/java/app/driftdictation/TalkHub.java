package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The conversation going on, for the whole app: the screen, the floating window and the service
 * that has the microphone all work through it. What's said is saved while it's said, in the same
 * place as the live transcripts; one the app was closed in is found there at the next start.
 */
final class TalkHub {
  private static TalkHub instance;

  static synchronized TalkHub get(Context context) {
    if (instance == null) instance = new TalkHub(context.getApplicationContext());
    return instance;
  }

  static void networkChanged() {
    TalkHub h;
    synchronized (TalkHub.class) {
      h = instance;
    }
    TalkSession s = h == null ? null : h.session;
    if (s != null) s.networkChanged();
  }

  // Settings
  static final String MINE = "talkMine", THEIRS = "talkTheirs", INTO = "talkInto", ALOUD = "talkAloud", SILENCE = "talkSilenceMs", ROLE = "talkRole",
      PHONE_SOUND = "talkPhoneSound", TEXT_SIZE = "talkTextSize", FLOAT = "talkFloat";
  static final long DEFAULT_SILENCE = 2000;

  final Context app;
  private final SharedPreferences state;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ScheduledExecutorService saver = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "talk-save"));
  private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
  private final AtomicBoolean pushQueued = new AtomicBoolean(), saveQueued = new AtomicBoolean();

  /** null: none is going on. */
  volatile TalkSession session;
  private volatile LiveTranscript.Transcript kept;
  private volatile TalkReader reader;
  /** The last one that ended ("" when nothing was said in it), for the screen. */
  volatile String ended;
  /** What's wrong with the sound, with the phone's sound, with reading aloud, with saving: "" nothing. */
  volatile String warning = "", phoneNote = "", voiceNote = "", saveError = "";
  /** Why the last start came to nothing. */
  volatile String startError = "";
  volatile boolean phoneSound;
  /** The conversation's own screen is in front: no floating window. */
  volatile boolean screenOpen;
  private TalkSession.State told = TalkSession.State.CONNECTING;

  private TalkHub(Context app) {
    this.app = app;
    I18n.init(app);
    state = app.getSharedPreferences("talk", Context.MODE_PRIVATE);
    String cut = state.getString("running", "");
    if (cut.isEmpty()) return;
    state.edit().remove("running").apply();
    try {
      LiveTranscript.Transcript t = store().load(cut);
      if (t.turns().isEmpty()) store().remove(cut);
      else hub().notifyProblem(tr("Conversation ended"), tr("It ended around %1$s: Android closed the app. What was said until then is kept with your transcripts.", LiveTranscript.clockTime(t.endedAt)), TalkActivity.class, 32);
    } catch (IOException ex) {
      log("translator: the conversation cut off can't be read back: " + ex.getMessage());
    }
  }

  private Transcripts hub() {
    return Transcripts.get(app);
  }

  private LiveTranscript.Store store() {
    return hub().store;
  }

  void log(String line) {
    hub().log(line);
  }

  void listen(Runnable r) {
    listeners.add(r);
  }

  void unlisten(Runnable r) {
    listeners.remove(r);
  }

  boolean running(String id) {
    LiveTranscript.Transcript t = kept;
    return session != null && t != null && t.id.equals(id);
  }

  static SharedPreferences prefs(Context c) {
    return TalkAccess.prefs(c);
  }

  /** What the settings say; a language is always there. */
  static Talk.Config config(Context c, boolean listen) {
    SharedPreferences p = prefs(c);
    String phone = java.util.Locale.getDefault().getLanguage();
    String own = Languages.known(phone) ? phone : "en";
    String mine = p.getString(listen ? INTO : MINE, own), theirs = p.getString(THEIRS, own.equals("en") ? "es" : "en");
    Talk.Role role = Talk.Role.NONE;
    try {
      role = Talk.Role.valueOf(p.getString(ROLE, "NONE"));
    } catch (IllegalArgumentException other) {
      /* None. */
    }
    boolean text = TalkAccess.text(c);
    // The voice can be turned on at any time where there is one; muted says whether it's on.
    boolean voice = !listen && text && !mine.equals(theirs);
    return new Talk.Config(listen, mine, theirs, listen || !text ? Talk.Role.NONE : role, voice, Math.max(1000, Math.min(3000, p.getInt(SILENCE, (int) DEFAULT_SILENCE))));
  }

  /** Why no conversation can start now, "" when it can. */
  String blocked() {
    if (TranscriptService.running()) return tr("The live transcript is recording. Pause or end it first.");
    if (HandsFreeService.inCall()) return tr("A hands-free call is on. End it first.");
    return TalkAccess.missing(app);
  }

  /** It begins: the service has the microphone or is about to. */
  synchronized TalkSession start(Talk.Config c) {
    if (session != null) return session;
    boolean soniox = TalkAccess.soniox(app), cloud = Cloud.on();
    long now = System.currentTimeMillis();
    String id = LiveTranscript.newId(now);
    for (int n = 2; store().exists(id); n++) id = LiveTranscript.newId(now) + "-" + n;
    LiveTranscript.Transcript t = new LiveTranscript.Transcript(id, now);
    kept = t;
    ended = null;
    warning = phoneNote = voiceNote = saveError = startError = "";
    told = TalkSession.State.CONNECTING;
    state.edit().putString("running", id).apply();
    if (c.aloud()) reader = new TalkReader(app, this::log, this::voice);
    TalkReader voice = reader;
    TalkText.Models models = TalkAccess.models(app);
    java.util.function.Supplier<LiveSpeech> speech =
        soniox
            ? () -> new LiveSpeech.Soniox(c.mine(), c.listen() ? null : c.theirs(), c.silenceMs())
            : LiveSpeech.Scribe::new;
    SpeechLine.Service service = TalkAccess.service(app, soniox, "translate", speech);
    TalkSession[] self = {null};
    TalkSession s =
        new TalkSession(
            c,
            soniox,
            new TalkSession.Parts() {
              public SpeechLine.Service service() {
                return service;
              }

              public LiveTranscript.Opener opener() {
                return (u, h, l, ms) -> WebSocket.open("translator", u, h, l, ms);
              }

              public TalkText.Models models() {
                return models;
              }

              public void read(Talk.Reading r, Runnable done) {
                if (voice == null) done.run();
                else voice.read(r, done);
              }

              public void stopReading() {
                if (voice != null) voice.stop();
              }

              public void changed(boolean words) {
                if (words) save(self[0], t);
                TalkHub.this.changed();
              }

              public void ended() {
                over(self[0], t);
              }

              public void log(String line) {
                TalkHub.this.log(line);
              }
            });
    self[0] = s;
    session = s;
    if (c.aloud()) s.mute(!prefs(app).getBoolean(ALOUD, false));
    log("translator: " + (c.listen() ? "subtitles" : "conversation") + " started, " + (soniox ? "Soniox" : "Scribe") + (cloud ? " through the cloud" : " with own key"));
    s.start();
    changed();
    return s;
  }

  private void voice(String trouble) {
    String was = voiceNote;
    voiceNote =
        switch (trouble) {
          case "device" -> tr("The chosen voice doesn't answer: the phone's own voice reads.");
          case "none" -> tr("Reading aloud doesn't work right now: the voice doesn't answer, and this phone has no own voice for this language.");
          default -> "";
        };
    if (!was.equals(voiceNote)) changed();
  }

  /** The voice on or off, kept for the next conversation. */
  void aloud(boolean on) {
    prefs(app).edit().putBoolean(ALOUD, on).apply();
    TalkSession s = session;
    if (s != null) s.mute(!on);
    TalkService.microphone(app); // Its sound has to be taken out of the microphone, or needn't.
  }

  boolean aloud() {
    TalkSession s = session;
    return s != null && s.config().aloud() && prefs(app).getBoolean(ALOUD, false);
  }

  // ------------------------------------------------------------------ keeping it

  /** At most once a second, on its own thread. */
  private void save(TalkSession s, LiveTranscript.Transcript t) {
    if (s == null || !saveQueued.compareAndSet(false, true)) return;
    saver.schedule(
        () -> {
          saveQueued.set(false);
          if (kept == t && session == s) write(s, t);
        },
        1,
        TimeUnit.SECONDS);
  }

  private synchronized void write(TalkSession s, LiveTranscript.Transcript t) {
    try {
      TalkSession.View v = s.view();
      t.endedAt = System.currentTimeMillis();
      t.recordedMs = v.talkedMs();
      TalkKeep.put(t, s.config(), v.talk().items());
      if (TalkKeep.any(v.talk().items())) store().save(t);
      saveError = "";
    } catch (IOException | RuntimeException ex) {
      saveError = tr("What is said couldn't be saved on this phone: %1$s", String.valueOf(ex.getMessage()));
      log("translator: " + saveError);
      changed();
    }
  }

  private void over(TalkSession s, LiveTranscript.Transcript t) {
    write(s, t);
    boolean any = TalkKeep.any(s.items());
    log("translator: ended " + t.id + (any ? "" : ", nothing was said"));
    if (!saveError.isEmpty()) hub().notifyProblem(tr("Conversation"), saveError, TalkActivity.class, 32);
    state.edit().remove("running").apply();
    TalkReader v = reader;
    synchronized (this) {
      session = null;
      reader = null;
      ended = any ? t.id : "";
    }
    if (v != null) v.close();
    TalkService.stop();
    changed();
  }

  /** "" when it worked now. */
  String saveAgain() {
    TalkSession s = session;
    LiveTranscript.Transcript t = kept;
    if (t == null) return "";
    if (s != null) write(s, t);
    else
      try {
        store().save(t);
        saveError = "";
      } catch (IOException | RuntimeException ex) {
        saveError = tr("What is said couldn't be saved on this phone: %1$s", String.valueOf(ex.getMessage()));
      }
    changed();
    return saveError;
  }

  /** The one that just ended is still in memory as it was. */
  LiveTranscript.Transcript load(String id) throws IOException {
    LiveTranscript.Transcript t = kept;
    if (t != null && t.id.equals(id)) return t;
    return store().load(id);
  }

  /** Delete local data (nothing may be running). */
  static void deleteAll(Context c) {
    TalkHub h = get(c);
    h.kept = null;
    h.ended = null;
    h.state.edit().clear().apply();
  }

  // ------------------------------------------------------------------ telling

  /** At most every 80 ms, on the main thread. */
  void changed() {
    if (!pushQueued.compareAndSet(false, true)) return;
    main.postDelayed(
        () -> {
          pushQueued.set(false);
          tellProblem();
          TalkService.update();
          for (Runnable r : listeners) r.run();
        },
        80);
  }

  /** It stopped by itself while nobody looks at it: a notification says why. */
  private void tellProblem() {
    TalkSession s = session;
    if (s == null) return;
    TalkSession.View v = s.view();
    if (v.state() == told) return;
    told = v.state();
    if (told == TalkSession.State.REFUSED && !screenOpen) hub().notifyProblem(tr("Conversation paused"), v.problem(), TalkActivity.class, 32);
  }

  /** What to say above the conversation: the first thing wrong, "" nothing. */
  String trouble(TalkSession.View v) {
    for (String w : new String[] {v.problem(), v.state() == TalkSession.State.LISTENING ? warning : "", saveError, phoneNote, voiceNote, v.notice()}) if (w != null && !w.isEmpty()) return w;
    return "";
  }

  /** "Listening", "Paused": the state in a word or two. */
  static String stateLine(TalkSession.View v) {
    return switch (v.state()) {
      case CONNECTING -> tr("Connecting…");
      case LISTENING -> v.talk().reading() ? tr("Reading aloud…") : tr("Listening");
      case RETRYING -> tr("No connection");
      case PAUSED -> tr("Paused");
      case REFUSED -> tr("Stopped");
      case ENDING -> tr("Writing down the last words…");
      case ENDED -> tr("Ended");
    };
  }
}
