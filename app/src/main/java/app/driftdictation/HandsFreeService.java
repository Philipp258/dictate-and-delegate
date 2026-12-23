package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.view.KeyEvent;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * Hands-free mode as a foreground service: the microphone (with the phone's echo cancelling, so a
 * reply read aloud isn't heard as you), a HandsFreeSession, the chief's spoken replies from ntfy,
 * the voice and quiet sounds for the key moments. Send and end work from the screen, the
 * notification (also on the lock screen) and the headset or car media button, which sends (a reply
 * playing plays on). A call is with one assistant (Assistants): its messages go to that assistant's
 * chief, and only that assistant's ntfy topic is read for replies, so another assistant's reply is
 * never read out in it.
 */
public final class HandsFreeService extends Service {
  static final String START = "start", SEND = "send", END = "end";

  /** START extra: a PCM file with what was said before (a dictation switched to hands-free). */
  static final String SEED = "seed";

  /** Extras of START: where the dictation panel was, so the call panel takes its place. */
  static final String AT_X = "atX", AT_Y = "atY";

  /** Extra of START: the assistant the call is with (the first without it). */
  static final String ASSISTANT = RecordActivity.ASSISTANT;

  /** The assistant this call is with, fixed when it starts; its name when there are several, else "". */
  private volatile int assistant;

  private volatile String withName = "";

  /**
   * The assistant the call going on is with, also while its end is still being delivered (the
   * service stays until then); -1 without a call.
   */
  static int callWith() {
    HandsFreeService s = instance;
    return s == null ? -1 : s.assistant;
  }
  /**
   * A call is going on (not one that ended and is still telling its chief so): what the volume
   * keys, Home and the panels go by. A call that ended never blocks the next one.
   */
  static boolean inCall() {
    HandsFreeService s = instance;
    return s != null && s.session != null && !s.callEnded;
  }

  /** The assistant of the call going on (inCall), -1 without one. */
  static int activeWith() {
    HandsFreeService s = instance;
    return s != null && s.session != null && !s.callEnded ? s.assistant : -1;
  }

  static final String CHANNEL = "hands_free";

  static volatile HandsFreeService instance;

  /** For the device tests: a session without the microphone, fed by the test. */
  static volatile boolean noMicrophone;

  private final Handler main = new Handler(Looper.getMainLooper());
  private HandsFreeSession session;
  private AudioRecord recorder;
  private Thread reader;
  private volatile boolean running;
  private ChiefText.Replies replies;
  private Voice voice;

  /** This call's talker thread (Settings → Hands-free), fixed when the call starts; "" for none. */
  private volatile String talker = "";
  private MediaSession media;
  private HandsFreePanel panel;
  private Cues cues;
  private CallAudio callAudio;
  private PowerManager.WakeLock wake;
  private BigDecimal cost = BigDecimal.ZERO;
  /** Everything this call cost on OpenRouter: transcription and the voice. */
  static volatile BigDecimal callCost = BigDecimal.ZERO;
  private boolean unpriced;
  private double seconds;

  static HandsFreeSession session() {
    HandsFreeService s = instance;
    return s == null ? null : s.session;
  }

  /** Takes the call panel off while a file picker is open, and back (see DictationService.picking). */
  static void panelHidden(boolean hidden) {
    HandsFreeService s = instance;
    if (s == null) return;
    s.main.post(
        () -> {
          if (s.panel == null) return;
          try {
            if (hidden) s.panel.hide();
            else s.panel.show();
          } catch (RuntimeException ignored) {
            /* The overlay permission went meanwhile. */
          }
        });
  }

  /** Whether the call panel shows every button whole on screen (for the device tests). */
  static boolean panelFits() {
    HandsFreeService s = instance;
    return s != null && s.panel != null && s.panel.fits();
  }

  /** Where the call panel is (x, y), or null without one (for the device tests). */
  static int[] panelPosition() {
    HandsFreeService s = instance;
    HandsFreePanel p = s == null ? null : s.panel;
    return p == null ? null : p.position();
  }

  static void send(Context context, String action) {
    Intent i = new Intent(context, HandsFreeService.class).setAction(action);
    if (START.equals(action)) context.startForegroundService(i);
    else if (instance != null) context.startService(i);
  }

  /** Starts a call with an assistant. */
  static void start(Context context, int assistant) {
    context.startForegroundService(new Intent(context, HandsFreeService.class).setAction(START).putExtra(ASSISTANT, assistant));
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    I18n.init(this);
    instance = this;
    NotificationChannel channel =
        new NotificationChannel(CHANNEL, tr("Hands-free mode"), NotificationManager.IMPORTANCE_LOW);
    channel.setSound(null, null);
    channel.enableVibration(false);
    channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
    getSystemService(NotificationManager.class).createNotificationChannel(channel);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    String action = intent == null ? START : String.valueOf(intent.getAction());
    switch (action) {
      case START ->
          start(
              intent == null ? null : intent.getStringExtra(SEED),
              intent == null ? -1 : intent.getIntExtra(AT_X, -1),
              intent == null ? -1 : intent.getIntExtra(AT_Y, -1),
              Assistants.clamp(intent == null ? 0 : intent.getIntExtra(ASSISTANT, 0)));
      case SEND -> {
        if (session != null) session.sendNow();
      }
      case END -> {
        // End always works: during a call it ends it; once ended (still telling the chief), a
        // second End stops that too, at once.
        if (callEnded || session == null) stopNow();
        else finish();
      }
      default -> {}
    }
    return START_NOT_STICKY;
  }

  private void start(String seed, int atX, int atY, int with) {
    startForeground(
        4,
        notification(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
    if (session != null && !callEnded) {
      // One call at a time: a call with the other assistant waits until this one ends. Its call
      // bar comes back, so it can be seen and ended.
      if (with != assistant)
        android.widget.Toast.makeText(this, tr("A call with %1$s is on. End it first.", Assistants.name(this, assistant)), android.widget.Toast.LENGTH_LONG).show();
      if (panel != null)
        try {
          panel.show();
        } catch (RuntimeException ex) {
          noPanel(ex.getMessage());
        }
      else noPanel(null);
      return;
    }
    if (!BbBridge.ready(this, with)) {
      // Not set up: no call at all, said at once.
      refused(tr("%1$s isn't set up: Settings → bb. No call was started.", Assistants.name(this, with)));
      return;
    }
    try {
      startCall(seed, atX, atY, with);
    } catch (RuntimeException ex) {
      event("couldn't start the call: " + ex);
      HandsFreeSession s = session;
      if (s != null) {
        callDropped.set(true);
        finish(true, tr("Couldn't start the call: %1$s. Nothing was sent.", String.valueOf(ex.getMessage())), true);
      } else refused(tr("Couldn't start the call: %1$s. Nothing was sent.", String.valueOf(ex.getMessage())));
    }
  }

  private void startCall(String seed, int atX, int atY, int with) {
    callEnded = false;
    reached = false;
    callDropped = new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.atomic.AtomicBoolean dropped = callDropped;
    startedAt = android.os.SystemClock.elapsedRealtime();
    assistant = with;
    withName = Assistants.several(this) ? Assistants.name(this, assistant) : "";
    SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
    BbBridge bb = new BbBridge(this, assistant);
    talker = bb.talkerId();
    // This call's own: its messages, notes and failures stay with them even when they're still
    // being sent after its end, while the next call (maybe with the other assistant) starts.
    final int callAssistant = with;
    final String callTalker = talker;
    voice = new Voice(this);
    // The call's audio stays open (silent) for the whole call: a reply starts without a new track
    // and its warm-up. Opened first, so even the first reply finds it.
    if (prefs.getBoolean(HandsFree.OPEN_AUDIO, true)) voice.openCall();
    voice.androidStatus = status -> event("Android's voice: " + status);
    Voice.Choice choice = Voice.choice(prefs.getString(HandsFree.VOICE, Voice.DEFAULT.id()));
    Profile profile = new Profile(prefs);
    String model = profile.fixedModel();
    // The send and end words are hints for the speech model, so a short "over" isn't dropped.
    java.util.List<String> hints = new java.util.ArrayList<>(profile.hintWords());
    for (String w : HandsFree.words(prefs, HandsFree.SEND_WORDS, HandsFree.DEFAULT_SEND)) if (!hints.contains(w)) hints.add(w);
    for (String w : HandsFree.list(HandsFree.endSetting(prefs))) if (!hints.contains(w)) hints.add(w);
    cues = new Cues(this);
    java.util.concurrent.atomic.AtomicReference<HandsFreeSession> mine = new java.util.concurrent.atomic.AtomicReference<>();
    session =
        new HandsFreeSession(
            HandsFree.pauseMs(prefs),
            HandsFree.takeMs(prefs),
            HandsFree.gate(prefs),
            HandsFree.LEVEL,
            HandsFree.words(prefs, HandsFree.SEND_WORDS, HandsFree.DEFAULT_SEND),
            HandsFree.list(HandsFree.endSetting(prefs)),
            wav -> {
              // In a call a turn can't wait long: tries again for 20 s, not a recording's 90.
              OpenRouter.Result r = new OpenRouter(this).transcribe(wav, model, hints, new OpenRouter.Control(20_000));
              // Turns and words said over a reply are written down on different threads.
              synchronized (this) {
                seconds += (wav.length - 44) / (double) AudioFiles.BYTES_PER_SECOND;
                if (r.cost() == null) unpriced = true;
                else {
                  cost = cost.add(r.cost());
                  callCost = callCost.add(r.cost());
                }
              }
              event(String.format(java.util.Locale.ROOT, "speech model %s: %.1f s, %s", model, (wav.length - 44) / (double) AudioFiles.BYTES_PER_SECOND, r.cost() == null ? "cost unknown" : "$" + r.cost().stripTrailingZeros().toPlainString()));
              return r.text();
            },
            (said, request) -> {
              // A call that was cancelled or couldn't reach its assistant sends nothing, also
              // what was already on its way.
              if (dropped.get()) throw new java.io.IOException("the call was cancelled: not sent");
              long asked = android.os.SystemClock.elapsedRealtime();
              HandsFreeSession from = mine.get();
              long over = from == null ? System.currentTimeMillis() : from.overAt(request);
              int tries = from == null ? 1 : from.tries(request);
              java.util.function.Consumer<Throwable> done =
                  why -> {
                    Telemetry.message(callAssistant, null, request, android.os.SystemClock.elapsedRealtime() - asked, System.currentTimeMillis() - over, tries, true, why);
                    // The words of a message that failed go with the next: with this one they arrived.
                    if (why == null) Outbox.callsArrive(this, callAssistant);
                  };
              try {
                if (callTalker.isEmpty()) {
                  bb.sendHandsFree(bb.chiefId(), said, request);
                  done.accept(null);
                  keepNote(said, request, model, callAssistant);
                  return;
                }
                sendBoth(bb, said, request, model, callTalker, callAssistant);
                done.accept(null);
              } catch (HandsFreeSession.PartlySent p) {
                done.accept(p.chiefMissed ? p : null);
                if (p.chiefMissed) Outbox.failure(this, "call:" + request, "call", "Hands-free message " + request + " (the talker got it)", p.getMessage(), p, callAssistant);
                throw p;
              } catch (Exception ex) {
                // Your words are kept by the call and go with the next message; this is for the report.
                done.accept(ex);
                Outbox.failure(this, "call:" + request, "call", "Hands-free message " + request, DictationService.friendly(ex), ex, callAssistant);
                throw ex;
              }
            },
            new HandsFreeSession.Speaker() {
              public Object prepare(String request, String text) {
                Voice.Choice c = Voice.choice(prefs.getString(HandsFree.VOICE, Voice.DEFAULT.id()));
                long asked = android.os.SystemClock.elapsedRealtime();
                // A voice model slower than this to answer: Android's voice reads the reply instead.
                // Without Android's voice on this phone there's nothing to fall back to: the voice
                // model is waited for (its second and third requests still race the first).
                Voice.Prepared p = voice.prepare(c, text, voice.androidUnavailable ? 30_000 : HandsFree.voiceWaitMs(prefs));
                long ms = android.os.SystemClock.elapsedRealtime() - asked;
                if (p.stream() != null) {
                  // It plays as it comes: when enough was in to start, and later when all of it was.
                  event(String.format(java.util.Locale.ROOT, "voice %s for %s: first byte after %d ms, playable after %d ms%s", c.tag(), request, p.firstByteMs(), p.playableMs(),
                      p.how().isEmpty() ? "" : " · " + p.how()));
                  p.stream().whenDone(
                      s ->
                          event(s.failed() == null
                              ? String.format(java.util.Locale.ROOT, "voice for %s: all of it after %d ms (%.1f s of audio)", request, s.allMs(), s.audioMs() / 1000.0)
                              : String.format(java.util.Locale.ROOT, "voice for %s: its audio stopped after %.1f s of it: %s", request, s.audioMs() / 1000.0, s.failed())));
                  chargeVoice(request, c, text, p.generation(), ms);
                } else if (p.audio() != null) {
                  event(String.format(java.util.Locale.ROOT, "voice %s for %s: first byte after %d ms, all of it after %d ms%s", c.tag(), request, p.firstByteMs(), p.playableMs(),
                      p.how().isEmpty() ? "" : " · " + p.how()));
                  chargeVoice(request, c, text, p.generation(), ms);
                } else if (!c.model().isEmpty()) {
                  boolean android = !voice.androidUnavailable;
                  event("voice " + c.tag() + " for " + request + " failed: " + p.fallback() + (p.how().isEmpty() ? "" : " · " + p.how())
                      + " (first byte " + p.firstByteMs() + " ms)" + (android ? ": Android's voice reads it" : ": no Android voice on this phone"));
                  HandsFreeSession s = session;
                  if (s != null) s.voiceFailed(p.fallback(), android);
                  if (callAssistant == 0) Telemetry.problem("voice", "voice", android ? "read by the Android voice" : "not read");
                }
                // It works, or you chose Android's voice since.
                if ((p.ready() || c.model().isEmpty()) && callAssistant == 0) Telemetry.settled("voice", "voice");
                return p;
              }

              public void play(String request, String text, Object prepared, HandsFreeSession.Playback playback) {
                voice.play(
                    prepared instanceof Voice.Prepared p ? p : new Voice.Prepared(null, ""),
                    text,
                    new Voice.Playback() {
                      public void started(long durationMs) {
                        playback.started(durationMs);
                      }

                      public void ended(boolean played) {
                        playback.ended(played);
                      }
                    });
              }

              public boolean playing() {
                return voice.playing();
              }


              public int heardChars() {
                return voice.heardChars();
              }

              public void drop(Object prepared) {
                Voice.drop(prepared);
              }

              public void stop() {
                voice.stop();
              }
            },
            () -> main.post(this::changed));
    mine.set(session);
    callId = UUID.randomUUID().toString();
    startedWall = System.currentTimeMillis();
    session.keepIn(CallLeftovers.open(this, callId));
    session.onEvent(this::event);
    // At each longer pause Jev says whether the turn is done (sent) or you want to end the call.
    java.util.List<String> sendWords = session.sendWords, endWords = session.endWords;
    session.judge =
        (said, ending) -> {
          HandsFreeSession.Verdict v = Jev.turn(this, said, sendWords, endWords, ending);
          if (v.cost() != null)
            synchronized (this) {
              cost = cost.add(v.cost());
              callCost = callCost.add(v.cost());
            }
          return v;
        };
    session.cues = c -> prefs.getBoolean(HandsFree.SOUNDS, true) && cues.play(c);
    session.say = text -> voice.notice(text);
    watchNetwork(session);
    String live = startLive(prefs, sendWords, endWords);
    if (!choice.model().isEmpty()) voice.warm();
    callCost = BigDecimal.ZERO;
    HandsFreeLog.append(logFile(this), HandsFreeLog.callStarted(new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(new java.util.Date())));
    event(HandsFreeLog.with(callAssistant));
    if (!withName.isEmpty()) event("with assistant " + (assistant + 1) + " (" + Assistants.name(prefs, assistant) + "), chief " + bb.chiefId() + ", replies from its topic only");
    NetLog.callStarted();
    event(
        String.format(
            java.util.Locale.ROOT,
            "started · send %s · end %s · voice %s · live transcription %s · pause %d ms · take %d ms in %d ms · gate ×%.1f",
            session.sendWords,
            session.endWords,
            choice.tag(),
            live,
            HandsFree.pauseMs(prefs),
            HandsFree.takeMs(prefs),
            Math.max(HandsFree.Segmenter.WINDOW_MS, HandsFree.takeMs(prefs) * 3 / 2),
            HandsFree.gate(prefs)));
    if (!talker.isEmpty()) event("talker " + talker + ": every message goes to it and to the chief");
    reach(bb, callId);
    if (seed != null) {
      try {
        java.io.File f = new java.io.File(seed);
        byte[] pcm = java.nio.file.Files.readAllBytes(f.toPath());
        f.delete();
        session.seed(pcm);
      } catch (Exception ex) {
        event("couldn't take over the dictation: " + ex.getMessage());
      }
    }
    try {
      if (bb.fromChat())
        Answers.ear(
            this,
            callAssistant,
            new Answers.Ear() {
              @Override
              public void say(String request, String text, long at) {
                HandsFreeSession s = session;
                String to = s == null ? "" : request.isEmpty() ? s.lastRequest() : request;
                if (s != null && (request.isEmpty() || s.ours(to))) s.reply(to, text, at, request.isEmpty());
              }

              @Override
              public void trouble(String why) {
                HandsFreeSession s = session;
                if (s != null) s.answersOff(why);
              }

              @Override
              public boolean ours(String request) {
                HandsFreeSession s = session;
                return s != null && s.ours(request);
              }
            });
      // Only this assistant's topic: another assistant's replies never reach this call.
      else replies =
          new ChiefText.Replies(
              bb.ntfyServer(),
              bb.ntfyTopic(),
              System.currentTimeMillis() / 1000 - 5,
              request -> session != null && session.ours(request),
              // Spoken updates without a request ID (from the talker, or from the chief in a call without one) answer the latest request.
              () -> {
                HandsFreeSession s = session;
                return s == null ? "" : s.lastRequest();
              },
              (request, text, published, untagged) -> {
                HandsFreeSession s = session;
                if (s != null) s.reply(request, text, published, untagged);
              });
      if (replies != null) replies.start();
    } catch (Exception ex) {
      /* No topic: replies can't be read aloud; messages still go. */
    }
    startMedia();
    // A call: replies on the communication path, so echo cancellation takes them out of the mic.
    callAudio = new CallAudio(this, this::event, wrong -> {
      HandsFreeSession s = session;
      if (s != null) s.microphoneNotAsAsked(wrong);
    });
    try {
      callAudio.start();
    } catch (RuntimeException ex) {
      event("audio: couldn't switch to call mode: " + ex.getMessage());
    }
    if (prefs.getBoolean(HandsFree.OPEN_AUDIO, true))
      event(voice.callOpen() ? "audio: kept open for the call" : "audio: couldn't be kept open: each reply opens its own");
    wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dictate & Delegate:hands-free");
    wake.setReferenceCounted(false);
    keepAwake();
    if (!noMicrophone) startMicrophone();
    if (callEnded) return; // The microphone failed: the call ended (said why); no call bar for it.
    // The call floats over other apps (with the overlay permission the dictation panel uses too).
    if (android.provider.Settings.canDrawOverlays(this)) {
      panel =
          new HandsFreePanel(
              this,
              new HandsFreePanel.Actions() {
                public void open() {
                  startActivity(
                      new Intent(HandsFreeService.this, MainActivity.class)
                          .putExtra("open", "handsfree")
                          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                }

                public void send() {
                  HandsFreeSession s = session;
                  if (s != null) s.sendNow();
                }

                public void end() {
                  finish();
                }
              },
              atX,
              atY);
      panel.with(withName, Assistants.initials(Assistants.names(this))[Assistants.clamp(assistant)], Assistants.bright(assistant));
      try {
        panel.show();
      } catch (RuntimeException ex) {
        panel = null;
        noPanel(ex.getMessage());
      }
    } else noPanel(null);
    main.post(ticker);
    main.post(meterTicker);
    changed();
  }

  @SuppressLint("MissingPermission") // Checked right here.
  private void startMicrophone() {
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      callDropped.set(true);
      finish(true, tr("Couldn't start the call: %1$s. Nothing was sent.", tr("no permission to use the microphone")), true);
      return;
    }
    int minimum =
        AudioRecord.getMinBufferSize(AudioFiles.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
    // VOICE_COMMUNICATION: the phone cancels its own speaker's sound, so a reply read aloud
    // doesn't count as speech.
    recorder =
        new AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            AudioFiles.RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            Math.max(minimum * 2, 8192));
    if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
      recorder.release();
      recorder = null;
      callDropped.set(true);
      finish(true, tr("Couldn't start the call: %1$s. Nothing was sent.", tr("the microphone couldn't be opened")), true);
      return;
    }
    // Talking over a reply relies on it: say in the log whether this phone has it.
    String echo = "not available on this phone";
    if (AcousticEchoCanceler.isAvailable()) {
      AcousticEchoCanceler aec = AcousticEchoCanceler.create(recorder.getAudioSessionId());
      echo = aec != null && aec.setEnabled(true) == AcousticEchoCanceler.SUCCESS && aec.getEnabled() ? "on" : "couldn't be turned on";
    }
    event("audio: echo cancellation " + echo);
    if (callAudio != null) callAudio.microphone(recorder);
    recorder.startRecording();
    running = true;
    reader =
        new Thread(
            () -> {
              byte[] frame = new byte[AudioFiles.RATE * 2 * HandsFree.Segmenter.FRAME_MS / 1000];
              while (running) {
                int n = 0;
                while (running && n < frame.length) {
                  int r = recorder.read(frame, n, frame.length - n);
                  if (r <= 0) break;
                  n += r;
                }
                if (n == frame.length) {
                  HandsFreeSession s = session;
                  if (s != null) s.frame(frame);
                }
              }
            },
            "hands-free-mic");
    reader.start();
  }

  /** The headset or car button sends. */
  private void startMedia() {
    media = new MediaSession(this, "Dictate & Delegate hands-free");
    media.setCallback(
        new MediaSession.Callback() {
          @Override
          public boolean onMediaButtonEvent(Intent intent) {
            KeyEvent e = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class);
            if (e == null || e.getAction() != KeyEvent.ACTION_UP) return true;
            mediaButton();
            return true;
          }

          @Override
          public void onPlay() {
            mediaButton();
          }

          @Override
          public void onPause() {
            mediaButton();
          }
        });
    // The volume keys change the replies' volume while a call is on: the call volume.
    media.setPlaybackToLocal(Voice.attributes());
    media.setPlaybackState(
        new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE)
            .setState(PlaybackState.STATE_PLAYING, 0, 1)
            .build());
    media.setActive(true);
  }

  /** The headset or car button sends (also while a reply plays, which plays on). */
  void mediaButton() {
    HandsFreeSession s = session;
    if (s != null) s.sendNow();
  }

  /**
   * The phone stays awake as long as the call goes on, however long (nothing but you ends it).
   * Held for WAKE_MS and renewed by the ticker, so an app that hangs doesn't hold it for good.
   */
  static final long WAKE_MS = 4 * 60 * 60_000L, WAKE_RENEW_MS = 60 * 60_000L;
  private long wakeAt;

  private void keepAwake() {
    long now = android.os.SystemClock.elapsedRealtime();
    if (wake == null || wake.isHeld() && now - wakeAt < WAKE_RENEW_MS) return;
    wake.acquire(WAKE_MS);
    wakeAt = now;
  }

  private final Runnable ticker =
      new Runnable() {
        public void run() {
          HandsFreeSession s = session;
          if (s == null) return;
          keepAwake();
          s.tick();
          if (panel != null) panel.render(s, true);
          main.postDelayed(this, 1000);
        }
      };

  /**
   * The call bar's level meter moves with the microphone, and its live line moves on by itself
   * ("Hearing you" ends a moment after your voice): rendered ten times a second.
   */
  static final long METER_MS = 100;

  private final Runnable meterTicker =
      new Runnable() {
        public void run() {
          HandsFreeSession s = session;
          if (s == null) return;
          // With the screen off nobody sees it: only checked once a second then.
          boolean on = getSystemService(PowerManager.class).isInteractive();
          if (panel != null && on) panel.render(s);
          main.postDelayed(this, on ? METER_MS : 1000);
        }
      };

  /**
   * What reading a reply cost, as OpenRouter reports it for its generation (looked up after it's
   * done), else at the model's price per character: added to the note of the message it answers.
   */
  /**
   * Live transcription for this call, if it's on and its provider's key is there: connected now,
   * so your first words don't wait for it. Its text goes to the session as it comes. Returns what
   * the call's start line says about it.
   */
  private String startLive(SharedPreferences prefs, java.util.List<String> sendWords, java.util.List<String> endWords) {
    if (!prefs.getBoolean(HandsFree.LIVE, true)) {
      if (assistant == 0) Telemetry.settled("live text", "live text"); // You don't use it any more.
      return "off";
    }
    StreamingSpeech.Choice c = StreamingSpeech.choice(prefs.getString(HandsFree.LIVE_MODEL, StreamingSpeech.DEFAULT.id()));
    String key;
    try {
      key = new Vault(this).get(StreamingSpeech.keyName(c));
    } catch (Exception ex) {
      key = null;
    }
    if (key == null || key.isEmpty()) {
      String provider = c.provider().equals(StreamingSpeech.ELEVENLABS) ? "ElevenLabs" : "AssemblyAI";
      session.liveKeyMissing(provider);
      return "on, but no " + provider + " key: written down from audio";
    }
    // The send and end words as key terms, so a short "over" is heard as that.
    java.util.List<String> terms = new java.util.ArrayList<>(sendWords);
    for (String w : endWords) if (!terms.contains(w)) terms.add(w);
    StreamingSpeech s = StreamingSpeech.create(c, key, terms);
    s.events = this::event;
    s.changed =
        text -> {
          HandsFreeSession h = session;
          if (h != null) h.liveText(text);
        };
    s.onFailure =
        why -> {
          HandsFreeSession h = session;
          if (h != null) h.liveFailed(why);
          if (callWith() == 0) Telemetry.problem("live text", "live text", "given up"); // The network log's lines say why.
        };
    s.onDropped =
        why -> {
          HandsFreeSession h = session;
          if (h != null) h.liveDropped(why);
        };
    s.onOpened =
        () -> {
          HandsFreeSession h = session;
          if (h != null) h.liveOpened();
          if (callWith() == 0) Telemetry.settled("live text", "live text");
        };
    session.live = s;
    s.speech(); // Open now.
    return c.model() + " (" + c.provider() + ")";
  }

  private void chargeVoice(String request, Voice.Choice c, String text, String generation, long ms) {
    String call = callId;
    new Thread(
            () -> {
              Voice.Generation g = Voice.generation(this, generation);
              BigDecimal price = g == null ? null : g.cost();
              boolean exact = price != null;
              if (price == null) price = c.perCharacter().multiply(BigDecimal.valueOf(text.length()));
              // Looked up a few seconds later: only this call's total, not the next one's.
              if (call.equals(callId)) callCost = callCost.add(price);
              event(String.format(
                  java.util.Locale.ROOT,
                  "voice %s: %d characters, $%s%s%s",
                  c.tag(),
                  text.length(),
                  price.stripTrailingZeros().toPlainString(),
                  exact ? "" : " (at list price)",
                  g == null || g.provider().isEmpty() ? "" : ", served by " + g.provider() + (g.latencyMs() < 0 ? "" : " (its latency " + g.latencyMs() + " ms)")));
              BigDecimal charged = price;
              try {
                DictationService.updateByRequest(
                    this,
                    request,
                    e -> {
                      e.charge(charged);
                      e.addCost("voiceCost", charged);
                      e.json.put("voiceModel", c.model());
                      e.step("voice", c.model(), ms, charged, null);
                    });
              } catch (Exception ex) {
                event("voice cost not kept: " + ex.getMessage());
              }
              main.post(this::changed);
            },
            "voice-cost")
        .start();
  }

  /**
   * A message of a call with a talker: to the chief and the talker at once, the same text and
   * request ID. Throws when neither got it (your words are kept); PartlySent when one did.
   */
  private void sendBoth(BbBridge bb, String said, String request, String model, String talker, int callAssistant) throws Exception {
    String chief = bb.chiefId(), message = BbBridge.handsFreeMessage(said, request);
    java.util.Map<String, Long> took = new java.util.HashMap<>();
    java.util.Map<String, String> failed = bb.tellEach(bothTo(chief, talker, message, message), took);
    String chiefWhy = failed.get(chief), talkerWhy = failed.get(talker);
    if (chiefWhy != null) event("the chief didn't get " + request + ": " + chiefWhy);
    if (talkerWhy != null) event("the talker (" + talker + ") didn't get " + request + ": " + talkerWhy);
    if (chiefWhy != null && talkerWhy != null)
      throw new java.io.IOException(tr("neither the chief nor the talker got it: %1$s", chiefWhy));
    keepNote(said, request, model, callAssistant);
    if (chiefWhy != null) throw new HandsFreeSession.PartlySent(request, true, chiefWhy);
    if (talkerWhy != null) throw new HandsFreeSession.PartlySent(request, false, talkerWhy);
    event(String.format(java.util.Locale.ROOT, "sent %s to the talker too (bb took %d ms for the talker, %d ms for the chief)", request, took.get(talker), took.get(chief)));
  }

  /**
   * The talker's and the chief's messages, the talker's first: tellEach sends the first on the
   * calling thread, which a real bb took first more often (it takes the two about 25 ms apart).
   */
  static java.util.Map<String, String> bothTo(String chief, String talker, String toChief, String toTalker) {
    java.util.Map<String, String> to = new java.util.LinkedHashMap<>();
    if (!talker.isEmpty()) to.put(talker, toTalker);
    to.put(chief, toChief);
    return to;
  }

  /**
   * Tells the chief a call started or ended, so it knows whether spoken messages are heard; and the
   * talker, with one. In the background; returns the thread doing it, or null without a chief.
   */
  private Thread signal(BbBridge bb, String line) {
    return signal(bb, line, null, java.util.List.of());
  }

  /** As above, after the messages still on their way in that session are delivered (in order). */
  private Thread signal(BbBridge bb, String line, HandsFreeSession after, java.util.List<String> openThen) {
    String thisCall = callId;
    long hungUp = System.currentTimeMillis();
    String chief = bb.chiefId(), talker = this.talker;
    int callAssistant = bb.assistant;
    if (chief.isEmpty()) return null;
    Thread t =
        new Thread(
            () -> {
              long began = android.os.SystemClock.elapsedRealtime();
              String said = line, chiefSaid = null;
              if (after != null) {
                // Within END_BUDGET_MS: the messages on their way, the words a failed one left
                // (tried a few times), then the end itself.
                long start = android.os.SystemClock.elapsedRealtime();
                if (!after.awaitDelivered(SETTLE_MS)) event("a message was still on its way when the call ended");
                after.sendLeftover(after.clock.getAsLong() + LEFTOVER_MS - (android.os.SystemClock.elapsedRealtime() - start));
                said = line + after.endNote();
                chiefSaid = line + after.endNoteForChief(); // With last words only the talker got.
                if (bb.fromChat()) {
                  // Answers still to come, or written in the moment of hanging up: the agent then sees to it that they aren't lost.
                  java.util.Set<String> open = new java.util.LinkedHashSet<>(openThen);
                  open.addAll(Answers.open(this, callAssistant));
                  open.removeIf(r -> !after.ours(r));
                  chiefSaid += ChatAnswers.unanswered(open);
                  // Words of yours are a message like any other. Its ID is new each time: two calls can end with the same words.
                  if (chiefSaid.contains("[my last words, not sent before the end:")) chiefSaid += "\n\n[request: end" + ChatAnswers.fresh() + "]";
                }
              }
              // The call start names the talker for the chief; the talker learns it's the talker
              // (told to use its skill first, if it wasn't told yet).
              boolean starting = said.equals(HandsFree.CALL_STARTED);
              String chiefLine = starting ? HandsFree.callStarted(talker) : chiefSaid != null ? chiefSaid : said;
              String talkerLine = starting ? HandsFree.TALKER_CALL_STARTED : said;
              if (starting && !talker.isEmpty()) ChiefSkills.safelyTellTalker(this, callAssistant);
              java.util.Map<String, String> to = bothTo(chief, talker, chiefLine, talkerLine);
              java.util.Map<String, String> failed = bb.tellEach(to);
              long deadline = began + END_BUDGET_MS;
              String forCall = callId;
              for (int attempt = 1; attempt <= 2 && !failed.isEmpty(); attempt++) {
                if (android.os.SystemClock.elapsedRealtime() + 3000L * attempt + TELL_MAX_MS > deadline) {
                  event("couldn't tell " + failed.size() + " of them: no time left to try again");
                  break;
                }
                if (after != null && session != null && session != after || !java.util.Objects.equals(forCall, callId)) {
                  event("not tried again: the next call has started");
                  break;
                }
                event("couldn't tell " + failed.size() + " of them (" + failed.values().iterator().next() + "): trying again in " + 3 * attempt + " s");
                try {
                  Thread.sleep(3000L * attempt);
                } catch (InterruptedException ex) {
                  break;
                }
                java.util.Map<String, String> again = new java.util.LinkedHashMap<>();
                for (String id : failed.keySet()) again.put(id, to.get(id));
                failed = bb.tellEach(again);
              }
              for (String id : to.keySet()) {
                String who = id.equals(chief) ? "the chief" : "the talker (" + id + ")";
                if (failed.containsKey(id)) event("couldn't tell " + who + " " + to.get(id) + ": " + failed.get(id));
                else event("told " + who + ": " + to.get(id));
              }
              if (after != null) after.endTold(!failed.containsKey(chief));
              if (failed.containsKey(chief)) CallEnds.owed(this, callAssistant, thisCall, to.get(chief), hungUp);
              else CallEnds.settled(this, callAssistant, thisCall);
            },
            "call-signal");
    t.start();
    return t;
  }

  // ------------------------------------------------------------------ the log

  /** The last events of hands-free mode (Settings → Hands-free), to see what went wrong in a turn. */
  static java.io.File logFile(Context context) {
    return new java.io.File(context.getFilesDir(), "handsfree.log");
  }

  static String log(Context context) {
    return HandsFreeLog.read(logFile(context));
  }

  private static final int NOTE_LINES = 1000;
  private final java.util.List<String> sinceLastNote = new java.util.ArrayList<>();

  /**
   * This call's ID: its messages' notes carry it, so the notes list shows the call as one entry.
   * Static like callCost: a late voice cost from an earlier call (another instance) mustn't count.
   */
  private static volatile String callId = "";

  /**
   * Not under the service's lock: the session logs while it holds its own locks, and finish() holds
   * the service's while it ends the session (the two would wait for each other).
   */
  void event(String e) {
    String line =
        new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date()) + " " + e;
    synchronized (sinceLastNote) {
      sinceLastNote.add(line);
      // A call can go on for hours without a message: the note gets the last of it, the log has all.
      if (sinceLastNote.size() > 2 * NOTE_LINES) sinceLastNote.subList(0, NOTE_LINES).clear();
    }
    HandsFreeLog.append(logFile(this), line); // Appended under the app's one lock for the log.
  }

  /** Each message is kept as a note, with its transcription cost, like a dictation sent to the chief. */
  private void keepNote(String said, String request, String model, int callAssistant) throws Exception {
    BbBridge bb = new BbBridge(this, callAssistant);
    HistoryEntry e = HistoryEntry.create(UUID.randomUUID().toString(), model, seconds);
    e.json
        .put("text", said)
        .put("raw", said)
        .put("original", said)
        .put("status", "complete")
        .put("requests", 1)
        .put("handsFree", true)
        .put("call", callId)
        .put("route", "chief")
        .put("assistant", callAssistant)
        .put("chiefThread", bb.chiefId())
        .put("chiefLink", bb.threadLink(bb.chiefId()))
        .put("chiefSent", System.currentTimeMillis())
        .put("chiefRequest", request);
    synchronized (sinceLastNote) {
      // What happened in this turn, for a failed one: Activity shows the note, the log its events.
      e.json.put("handsFreeLog", new org.json.JSONArray(sinceLastNote));
      sinceLastNote.clear();
    }
    synchronized (this) {
      e.charge(unpriced ? null : cost);
      e.step("speech", model, 0, unpriced ? null : cost, null);
      cost = BigDecimal.ZERO;
      unpriced = false;
      seconds = 0;
    }
    e.step(DictationService.CHIEF_STEP, DictationService.CHIEF_TARGET, 0, null, null);
    try (HistoryStore h = new HistoryStore(this)) {
      h.save(e);
    }
    getSharedPreferences("settings", MODE_PRIVATE).edit().putLong("historyRevision", System.nanoTime()).apply();
  }

  private void changed() {
    HandsFreeSession s = session;
    if (s != null && s.state() == HandsFreeSession.State.ENDED) {
      finish();
      return;
    }
    if (callEnded) return; // What still goes on after the end (its messages) mustn't post the call again.
    getSystemService(NotificationManager.class).notify(4, notification());
    if (panel != null && s != null) panel.render(s);
  }

  /**
   * Send now is offered while you can talk and nothing is on its way, and while a reply plays if
   * you have unsent words.
   */
  static boolean canSend(HandsFreeSession s) {
    HandsFreeSession.Phase p = s.phase();
    return p == HandsFreeSession.Phase.LISTENING || p == HandsFreeSession.Phase.WORKING || p == HandsFreeSession.Phase.READING && !s.pending().isEmpty();
  }

  /** What's happening right now, in full: the screen's live line, the notification, TalkBack. */
  static String liveLabel(HandsFreeSession s) {
    HandsFreeSession.Live live = s.live();
    String failed = voiceFailure(s);
    if (failed != null) return tr("Voice failed: %1$s", failed);
    if (s.reaching() && live != HandsFreeSession.Live.ENDED) return tr("Connecting to your chief…");
    return switch (live) {
      case HEARING -> tr("Hearing you");
      case WRITING ->
          switch (s.checkStep()) {
            case "asking" -> tr("Checking whether you're done…");
            case "pause" -> tr("Heard %1$s · waiting for a pause", "\"" + s.phraseWaiting() + "\"");
            default -> tr("Writing down… %1$d s", Math.max(1, (s.writingMs() + 999) / 1000));
          };
      case WAITING_SEND -> tr("Listening · not sent yet");
      case SENDING -> tr("Sending…");
      case SENT -> tr("Sent ✓");
      case WAITING_CHIEF -> tr("Waiting for the chief · you can talk");
      case REPLY_WAITING -> tr("Reply waiting · plays when your turn is over");
      case REPLY_COMING -> tr("Reply coming…");
      case PLAYING -> tr("Playing the reply");
      case MUTED -> tr("Mic paused after the reply");
      case ENDED -> tr("Ended");
      default -> tr("Listening");
    };
  }

  /** The same, short, for the call bar. */
  static String shortLabel(HandsFreeSession s) {
    String failed = voiceFailure(s);
    if (failed != null) return tr("Voice failed · %1$s", brief(failed));
    if (s.reaching() && s.live() != HandsFreeSession.Live.ENDED) return tr("Connecting…");
    if (liveOffShown(s)) return tr("Live off · no %1$s key", s.liveKeyMissing());
    if (troubleShown(s)) return s.troubleShort();
    return switch (s.live()) {
      case HEARING -> tr("Hearing you");
      case WRITING ->
          switch (s.checkStep()) {
            case "asking" -> tr("Checking…");
            case "pause" -> tr("Heard %1$s…", "\"" + s.phraseWaiting() + "\"");
            default -> tr("Writing… %1$d s", Math.max(1, (s.writingMs() + 999) / 1000));
          };
      case WAITING_SEND -> tr("Not sent yet");
      case SENDING -> tr("Sending…");
      case SENT -> tr("Sent ✓");
      case WAITING_CHIEF -> tr("Waiting for the reply");
      case REPLY_WAITING -> tr("Reply waiting");
      case REPLY_COMING -> tr("Reply coming");
      case PLAYING -> tr("Playing the reply");
      case MUTED -> tr("Mic paused");
      case ENDED -> tr("Ended");
      default -> tr("Listening");
    };
  }

  /**
   * The call bar says live transcription is off for a missing key: in the call's first minute,
   * while nothing more important is going on (as a voice failure, which goes first).
   */
  static boolean liveOffShown(HandsFreeSession s) {
    if (!s.liveOffRecent()) return false;
    return switch (s.live()) {
      case LISTENING, WAITING_CHIEF, REPLY_WAITING, REPLY_COMING, SENT -> true;
      default -> false;
    };
  }

  /**
   * The call bar says why your words may not be coming through (HandsFreeSession.troubleShort)
   * while it's listening or hearing you: not over a reply or a check, which say more.
   */
  static boolean troubleShown(HandsFreeSession s) {
    if (s.troubleShort().isEmpty()) return false;
    return switch (s.live()) {
      case LISTENING, HEARING, WAITING_SEND, WAITING_CHIEF, SENT -> true;
      default -> false;
    };
  }

  /**
   * The call bar's second line: the last words heard (also what live transcription hears that
   * doesn't count as you), or, without live text, that your words come at your pause; "" none.
   */
  static String wordsLine(HandsFreeSession s) {
    HandsFreeSession.Live live = s.live();
    if (live == HandsFreeSession.Live.PLAYING || live == HandsFreeSession.Live.REPLY_COMING || live == HandsFreeSession.Live.ENDED) return "";
    HandsFreeSession.Heard h = s.heard();
    if (h != null) return h.counted() ? "“" + h.words() + "”" : tr("Not counted as you: %1$s", "“" + h.words() + "”");
    if (live == HandsFreeSession.Live.HEARING && !s.liveWords()) return s.catchingUp() ? tr("Your words come once live text is back") : tr("Your words come at your pause");
    return "";
  }

  /** In full, for TalkBack and the call bar's tooltip. */
  static String liveOffText(HandsFreeSession s) {
    return tr("Live transcription is off: no %1$s key (Settings → Hands-free)", s.liveKeyMissing());
  }

  /**
   * Why the voice model just failed (shown a while, while nothing more important is going on:
   * you talking, a reply playing), or null.
   */
  static String voiceFailure(HandsFreeSession s) {
    String failed = s.voiceError();
    if (failed.isEmpty()) return null;
    return switch (s.live()) {
      case LISTENING, WAITING_CHIEF, REPLY_WAITING, REPLY_COMING, SENT -> failed;
      default -> null;
    };
  }

  /** "Kokoro: HTTP 503: Service unavailable" → "Kokoro: HTTP 503": short enough for the call bar. */
  static String brief(String failed) {
    String[] parts = failed.split(": ", 3);
    return parts.length < 2 ? failed : parts[0] + ": " + parts[1];
  }

  private PendingIntent action(String a, int code) {
    return PendingIntent.getService(
        this, code, new Intent(this, HandsFreeService.class).setAction(a), PendingIntent.FLAG_IMMUTABLE);
  }

  private Notification notification() {
    HandsFreeSession s = session;
    java.util.List<HandsFreeSession.Reason> why = s == null ? java.util.List.of() : s.reasons();
    // Collapsed: the state and the last words heard; expanded also what's wrong, all your unsent
    // words and the latest decision.
    String words = s == null ? "" : wordsLine(s), trouble = s == null ? "" : s.trouble();
    String first = s == null ? (callEnded ? tr("Ended") : tr("Starting…")) : liveLabel(s) + (words.isEmpty() ? "" : " · " + words);
    String text =
        s == null
            ? first
            : first
                + (trouble.isEmpty() ? "" : "\n⚠ " + trouble)
                + (s.pending().isEmpty() ? "" : "\n" + tr("You: %1$s", s.pending()))
                + (why.isEmpty() ? "" : "\n" + why.get(0).text());
    PendingIntent open =
        PendingIntent.getActivity(
            this,
            0,
            new Intent(this, MainActivity.class).putExtra("open", "handsfree").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification.Builder b =
        new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(withName.isEmpty() ? tr("Hands-free with your chief") : tr("Hands-free with %1$s", withName))
            .setContentText(first)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open);
    // Only what fits now: while listening, Send now; a reply is stopped by saying "stop" or the
    // headset button.
    if (s != null && HandsFreeService.canSend(s))
      b.addAction(new Notification.Action.Builder(null, tr("Send now"), action(SEND, 1)).build());
    b.addAction(new Notification.Action.Builder(null, tr("End"), action(END, 3)).build());
    return b.build();
  }

  /**
   * The call's end: messages on their way get SETTLE_MS, words a failed one left are tried until
   * LEFTOVER_MS from the end, and the service stays in the foreground END_BUDGET_MS at most, so
   * the end line itself (a bb call of a second or two) fits too.
   */
  static final long SETTLE_MS = 20_000, LEFTOVER_MS = 30_000, END_BUDGET_MS = 45_000;

  /** The call ended (finish), until the next one starts. */
  private volatile boolean callEnded;

  /** The chief was told the call started (reach): it's reachable. */
  private volatile boolean reached;

  /** The call whose start the chief heard; the cancelled call whose end waits for its start. */
  private volatile String startToldFor = "", endSkippedFor = "";

  /** This call sends nothing more (cancelled, or its assistant unreachable): checked before each message. */
  private volatile java.util.concurrent.atomic.AtomicBoolean callDropped = new java.util.concurrent.atomic.AtomicBoolean();

  /** When this call started (elapsedRealtime). */
  private volatile long startedAt;

  /** The same on the clock on the wall. */
  private volatile long startedWall;

  /**
   * How long what has waited since then still waits for the call with this assistant (any: -1); 0
   * without one, or once the call is quiet or it waited its longest (CallWait).
   */
  static long wait(int with, long since, long longest) {
    HandsFreeService service = instance;
    if (service == null || with >= 0 && service.assistant != with) return 0;
    HandsFreeSession s = service.session;
    if (s == null || service.callEnded) return CallWait.AGAIN_MS; // It ends right now: its last words first.
    return CallWait.ms(s.quietMs(), s.working(), s.onItsWay(), System.currentTimeMillis() - Math.max(since, service.startedWall), longest);
  }

  /** How long the chief may take to hear the call started before the call ends as unreachable. */
  static final long REACH_MS = 25_000;

  /** About the longest one tell to bb takes when it fails slowly (its connect and read timeouts). */
  static final long TELL_MAX_MS = 15_000;

  /** Ended this soon after its start, with nothing sent yet: a cancelled call, nothing of it goes. */
  static final long CANCEL_MS = 15_000;

  /**
   * Tells the chief the call started; if that fails (or takes past REACH_MS), the assistant isn't
   * reachable: the call ends at once, heard and seen, and nothing of it is sent.
   */
  private void reach(BbBridge bb, String call) {
    HandsFreeSession s = session;
    if (s != null) s.reaching(true);
    String chief = bb.chiefId(), callTalker = talker;
    int callAssistant = bb.assistant;
    Runnable late = () -> unreachable(call, tr("no answer in %1$d s", (int) (REACH_MS / 1000)));
    main.postDelayed(late, REACH_MS);
    new Thread(
            () -> {
              java.util.Map<String, String> failed;
              java.util.Map<String, String> to = bothTo(chief, callTalker, HandsFree.callStarted(callTalker), HandsFree.TALKER_CALL_STARTED);
              try {
                if (!callTalker.isEmpty()) ChiefSkills.safelyTellTalker(this, callAssistant);
                CallEnds.starting(this, callAssistant, chief, call);
                failed = bb.tellEach(to);
              } catch (RuntimeException ex) {
                failed = java.util.Map.of(chief, String.valueOf(ex.getMessage()));
              }
              for (String id : to.keySet()) {
                String who = id.equals(chief) ? "the chief" : "the talker (" + id + ")";
                if (failed.containsKey(id)) event("couldn't tell " + who + " " + to.get(id) + ": " + failed.get(id));
                else event("told " + who + ": " + to.get(id));
              }
              String why = failed.get(chief);
              if (why != null) CallEnds.settled(this, callAssistant, call);
              boolean endNow;
              synchronized (HandsFreeService.this) {
                if (why == null) startToldFor = call;
                endNow = why == null && call.equals(endSkippedFor) && call.equals(callId); // Not once the next call started.
              }
              if (endNow) {
                event("the call ended before the chief heard it started: told it the call ended too");
                signal(bb, HandsFree.CALL_ENDED);
              }
              main.post(
                  () -> {
                    main.removeCallbacks(late);
                    if (why != null) {
                      unreachable(call, why);
                      return;
                    }
                    if (!call.equals(callId) || callEnded) return;
                    reached = true;
                    HandsFreeSession now = session;
                    if (now != null) now.reaching(false);
                    changed();
                  });
            },
            "call-reach")
        .start();
  }

  /** The call's assistant can't be reached: the call ends now, nothing of it is sent. */
  private void unreachable(String call, String why) {
    if (!call.equals(callId) || callEnded || reached) return;
    String name = Assistants.name(this, assistant);
    event("couldn't reach " + name + " (" + why + "): the call ends, nothing of it is sent");
    callDropped.set(true);
    finish(true, tr("Couldn't reach %1$s: %2$s. The call ended; nothing was sent.", name, why), true);
  }

  /** No call at all (not set up, couldn't start): said at once, on screen and as a notification. */
  private void refused(String why) {
    event(why);
    problem(why);
    if (session == null) {
      stopForeground(STOP_FOREGROUND_REMOVE);
      stopSelf();
    }
  }

  /** The call bar can't show: said, so the call is never on without a way to see and end it. */
  private void noPanel(String why) {
    event("the call bar can't show" + (why == null ? ": no permission to display over other apps" : ": " + why));
    android.widget.Toast.makeText(this, tr("The call bar can't show over other apps. End the call from its notification or on Home."), android.widget.Toast.LENGTH_LONG).show();
  }

  /** A failure to start or keep a call: a toast now, and a notification that stays until tapped. */
  private void problem(String text) {
    android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show();
    try {
      NotificationManager m = getSystemService(NotificationManager.class);
      if (m.getNotificationChannel(PROBLEMS) == null)
        m.createNotificationChannel(new NotificationChannel(PROBLEMS, tr("Calls that failed"), NotificationManager.IMPORTANCE_DEFAULT));
      PendingIntent open =
          PendingIntent.getActivity(
              this, 5, new Intent(this, MainActivity.class).putExtra("open", "handsfree").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
      m.notify(
          5,
          new Notification.Builder(this, PROBLEMS)
              .setSmallIcon(R.drawable.ic_mic)
              .setContentTitle(tr("Call failed"))
              .setContentText(text)
              .setStyle(new Notification.BigTextStyle().bigText(text))
              .setContentIntent(open)
              .setAutoCancel(true)
              .build());
    } catch (RuntimeException ignored) {
      /* No permission to post: the toast and the call log say it. */
    }
  }

  static final String PROBLEMS = "call_problems";

  /** A second End once the call ended: what it still had to tell its chief is let go, now. */
  private void stopNow() {
    event("stopped at once: what the ended call still had to tell its chief was let go");
    main.removeCallbacksAndMessages(null);
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  /** The call's watch on the internet connection: offline, what you say is kept until it's back. */
  private android.net.ConnectivityManager.NetworkCallback network;

  /**
   * Tells the session when the phone's default network is gone and when one with internet is back,
   * from what the callback says (asking NetState inside it could still see the old network).
   */
  private void watchNetwork(HandsFreeSession s) {
    android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
    if (cm == null) {
      event("network: can't watch the connection (no ConnectivityManager)");
      return;
    }
    network =
        new android.net.ConnectivityManager.NetworkCallback() {
          @Override
          public void onAvailable(android.net.Network n) {
            s.connection(true);
          }

          @Override
          public void onLost(android.net.Network n) {
            s.connection(false); // A new default network, if any, comes with onAvailable.
          }

          @Override
          public void onCapabilitiesChanged(android.net.Network n, android.net.NetworkCapabilities caps) {
            s.connection(caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET));
          }
        };
    try {
      cm.registerDefaultNetworkCallback(network);
    } catch (RuntimeException ex) {
      network = null;
      event("network: can't watch the connection (" + ex.getMessage() + "): no internet isn't said in this call");
      return;
    }
    if (NetState.describe(this).equals("offline")) s.connection(false);
  }

  private void unwatchNetwork() {
    android.net.ConnectivityManager.NetworkCallback n = network;
    network = null;
    if (n == null) return;
    android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
    try {
      if (cm != null) cm.unregisterNetworkCallback(n);
    } catch (RuntimeException ignored) {
      /* Not registered. */
    }
  }

  /** End: a call ended right after it started with nothing sent yet is cancelled, nothing of it goes. */
  private void finish() {
    HandsFreeSession s = session;
    if (s != null && !callEnded && !s.sentAny() && android.os.SystemClock.elapsedRealtime() - startedAt < CANCEL_MS) {
      callDropped.set(true);
      finish(true, tr("Call cancelled: nothing was sent."), false);
    } else finish(false, null, false);
  }

  /**
   * Ends the call. discard: nothing more of it is sent (no last words, no end line unless the
   * chief was told it started). why: said on screen (and as a notification and a sound if failed).
   */
  private synchronized void finish(boolean discard, String why, boolean failed) {
    // Once per call: a second End (or an end the session reported meanwhile) mustn't stop the
    // service at once and cut the end's messages short.
    if (callEnded) return;
    callEnded = true;
    running = false;
    HandsFreeSession s = session;
    // Now, not when the end goes: what is read from here on reaches nobody.
    java.util.List<String> open = s == null ? java.util.List.of() : Answers.open(this, assistant);
    session = null;
    if (s != null) s.end(!discard);
    if (s != null && !discard)
      Telemetry.call(assistant, android.os.SystemClock.elapsedRealtime() - startedAt, s.messages(), !s.endedBy.isEmpty() ? s.endedBy : failed ? "error" : "by hand",
          s.live instanceof StreamingSpeech l ? l.lost() : 0, s.live instanceof StreamingSpeech l ? l.model() : "");
    if (failed && cues != null && prefsSounds()) cues.play(HandsFreeSession.Cue.FAILED);
    if (why != null) {
      event(why);
      if (failed) problem(why);
      else android.widget.Toast.makeText(this, why, android.widget.Toast.LENGTH_LONG).show();
    }
    if (recorder != null) {
      try {
        recorder.stop();
      } catch (IllegalStateException ignored) {
        /* Never started. */
      }
      recorder.release();
      recorder = null;
    }
    event("call ended · $" + callCost.stripTrailingZeros().toPlainString() + " on OpenRouter");
    // With the end, once: the replies that never reached you.
    // After the messages on their way: words a failed one left go first, then the notes left.
    boolean noEnd = s == null || discard && !reached && !callId.equals(startToldFor);
    if (s != null && noEnd) endSkippedFor = callId; // Its start still on its way: the end follows it (reach).
    Thread ended = noEnd ? null : signal(new BbBridge(this, assistant), HandsFree.CALL_ENDED, discard ? null : s, open);
    if (s != null) keepLeftovers(s, ended);
    if (replies != null) replies.finish();
    Answers.ear(this, assistant, null);
    unwatchNetwork();
    if (voice != null) voice.shutdown();
    if (cues != null) cues.release();
    if (callAudio != null) {
      try {
        callAudio.stop();
      } catch (RuntimeException ex) {
        event("audio: couldn't leave call mode: " + ex.getMessage());
      }
      callAudio = null;
    }
    if (media != null) media.release();
    if (panel != null) {
      panel.hide();
      panel = null;
    }
    if (wake != null && wake.isHeld()) wake.release();
    main.removeCallbacks(ticker);
    main.removeCallbacks(meterTicker);
    if (ended == null) {
      stopForeground(STOP_FOREGROUND_REMOVE);
      stopSelf();
      return;
    }
    // The notification says it ended (its End stops at once now), not that a call is starting.
    try {
      getSystemService(NotificationManager.class).notify(4, notification());
    } catch (RuntimeException ignored) {
      /* It goes with the service. */
    }
    // Stays a foreground service until the chief knows the call ended, so the process isn't
    // frozen or killed with the message unsent (at most END_BUDGET_MS, messages still on their way first).
    new Thread(
            () -> {
              try {
                ended.join(END_BUDGET_MS); // Your last words written down and sent first.
              } catch (InterruptedException ignored) {
                /* Stop now. */
              }
              main.post(
                  () -> {
                    if (session != null) return; // A new call started meanwhile.
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                  });
            },
            "call-end")
        .start();
  }

  /** Once nothing of the ended call is on its way any more: what is left of it becomes a note to retry. */
  private void keepLeftovers(HandsFreeSession s, Thread ended) {
    Context c = getApplicationContext();
    new Thread(
            () -> {
              try {
                s.awaitSettled(2 * 3600_000L);
                if (ended != null) ended.join();
              } catch (InterruptedException ignored) {
                /* What there is now. */
              }
              CallLeftovers.close(c, s.sounds);
              s.soundsClosed();
            },
            "call-leftovers")
        .start();
  }

  private boolean prefsSounds() {
    return getSharedPreferences("settings", MODE_PRIVATE).getBoolean(HandsFree.SOUNDS, true);
  }

  @Override
  public void onDestroy() {
    if (session != null) finish();
    instance = null;
    // The call's failures, if any, go to the chief once the end of the call is through.
    if (Outbox.failuresWaiting(this) > 0) Outbox.schedule(this, 60_000);
    super.onDestroy();
  }
}
