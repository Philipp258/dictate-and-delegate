package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

/**
 * Keeps a recording going with another app in front or the screen off: a foreground service with the
 * microphone (and the phone's own sound when you allowed it), a notification with Stop, and the small
 * window. After Stop it stays as long as the window is there or something of the chat is still under
 * way. ChatHub holds the chat.
 */
public final class ChatService extends Service {
  static final String START = "app.driftdictation.chat.START", STOP = "app.driftdictation.chat.STOP", PHONE = "app.driftdictation.chat.PHONE", SHOW = "app.driftdictation.chat.SHOW";
  private static final String ASSISTANT = "assistant", GO_ON = "goOn", CODE = "code", DATA = "data";
  private static final int ID = 34;
  private static final Handler MAIN = new Handler(Looper.getMainLooper());

  private static volatile ChatService instance;
  /** The file picker is open: some take no taps under another window. */
  static volatile boolean picking;

  private ChatHub hub;
  private ChatAudio audio;
  private MediaProjection projection;
  private CallAudio call;
  /** The screen while it's recorded, and where it's drawn: Android gives one for each time you allow it, so it's kept as long as that. */
  private ScreenRecorder recorder;
  private VirtualDisplay display;
  private final MediaProjection.Callback sharing =
      new MediaProjection.Callback() {
        @Override
        public void onStop() {
          stopScreen(tr("Android stopped the sharing (the screen locked, or it was stopped from the status bar)."));
          release();
        }
      };
  private ChatPanel panel;
  private PowerManager.WakeLock wake;
  private String notified = "";
  /** How often in a row the microphone couldn't be opened, or gave nothing. */
  private volatile int deaf;
  private boolean closing;

  /** From something visible: Android allows the microphone only then. goOn: the chat it goes on in, "" a new one. */
  static void start(Context c, int assistant, String goOn) {
    c.startForegroundService(new Intent(c, ChatService.class).setAction(START).putExtra(ASSISTANT, assistant).putExtra(GO_ON, goOn == null ? "" : goOn));
  }

  static void picking(boolean open) {
    picking = open;
    update();
  }

  /** The chat changed: the window and the notification follow. On the main thread. */
  static void update() {
    ChatService s = instance;
    if (s != null) s.follow();
  }

  /** Reading aloud was switched: the microphone is opened the other way (with or without echo cancellation). */
  static void microphone() {
    ChatService s = instance;
    if (s != null) MAIN.post(s::reopen);
  }

  /** The recording is over. Waits for the microphone to be closed. */
  static void closeMicrophone() {
    ChatService s = instance;
    if (s != null) MAIN.post(s::close);
  }

  /** The phone's sound too, or no more. Android asks you each time. */
  static void phoneSound(Context c, boolean on) {
    ChatService s = instance;
    if (s == null) return;
    if (on && s.projection != null) s.usePhone(); // It's shared already, for the screen.
    else if (on) c.startActivity(new Intent(c, PhoneSoundActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    else s.dropPhone();
  }

  /** The screen is recorded, or no more. Android asks you each time. */
  static void screen(Context c, boolean on) {
    ChatService s = instance;
    if (s == null) return;
    if (!on) s.stopScreen("");
    else if (s.recorder != null || s.hub.now == null || s.hub.now.stopped) return;
    else if (s.projection != null) s.startScreen(); // It's shared already, for the phone's sound.
    else c.startActivity(new Intent(c, PhoneSoundActivity.class).putExtra(PhoneSoundActivity.SCREEN, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  /** Android's answer: you allowed it (data), or not. */
  static void allowed(Context c, int code, Intent data, boolean screen) {
    ChatService s = instance;
    if (s == null) return;
    if (screen) s.addScreen(code, data);
    else s.addPhone(code, data);
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    I18n.init(this);
    hub = ChatHub.get(this);
    QuietNotifications.initialize(this);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    switch (intent == null ? "" : String.valueOf(intent.getAction())) {
      case START -> begin(intent.getIntExtra(ASSISTANT, Chat.NOBODY), intent.getStringExtra(GO_ON));
      case STOP -> hub.stop("");
      default -> {}
    }
    if (instance == null) stopSelf();
    return START_NOT_STICKY; // Never started again by itself after a crash or a force-stop.
  }

  private void begin(int assistant, String goOn) {
    try {
      startForeground(ID, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
    } catch (RuntimeException ex) {
      hub.log("chat: the service couldn't start: " + ex);
      Toast.makeText(this, tr("Android didn't let the recording start: %1$s", String.valueOf(ex.getMessage())), Toast.LENGTH_LONG).show();
      return;
    }
    if (instance != null && hub.now != null) return;
    instance = this;
    ChatHub.Recording r;
    try {
      r = hub.start(assistant, goOn);
    } catch (Exception ex) {
      hub.log("chat: not started: " + ex.getMessage());
      Toast.makeText(this, DictationService.friendly(ex), Toast.LENGTH_LONG).show();
      follow();
      return;
    }
    if (wake == null) wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dictate & Delegate:recording");
    if (!wake.isHeld()) wake.acquire(12 * 60 * 60_000L);
    notified = "";
    deaf = 0;
    String wrong = open(r);
    if (!wrong.isEmpty()) {
      hub.never(r);
      Toast.makeText(this, wrong, Toast.LENGTH_LONG).show();
    }
    if (panel == null) panel = new ChatPanel(this, hub);
    DictationTile.refresh(this);
    follow();
  }

  /** "" when it's open, else why not. */
  private String open(ChatHub.Recording r) {
    ChatSession.View v = r.session.view();
    if (v.aloud() && v.assistant() != Chat.NOBODY) {
      call = new CallAudio(this, hub::log, wrong -> {});
      call.start();
    }
    ChatAudio[] mine = {null};
    ChatAudio a =
        mine[0] =
            new ChatAudio(
                this,
                null,
                new ChatAudio.Sink() {
                  public void frame(byte[] pcm, int length, boolean phone) {
                    if (deaf > 0) { // Sound again.
                      deaf = 0;
                      r.warning = "";
                      hub.hears(r);
                      hub.log("chat: the microphone is back");
                      hub.changed();
                    }
                    r.audio(pcm, length, phone);
                  }

                  public void failed(String why) {
                    MAIN.post(() -> broke(r, mine[0], why));
                  }

                  public void warning(String why) {
                    r.warning = why;
                    hub.changed();
                  }

                  public void phoneSoundStopped(String why) {
                    r.phoneSound = false;
                    r.session.phone(false);
                    r.phoneNote = why == null ? "" : why;
                    hub.changed();
                  }

                  public void letGo(MediaProjection sharing) {
                    MAIN.post(() -> {
                      if (projection == sharing) letGoShared();
                      else stop(sharing);
                    });
                  }

                  public void log(String line) {
                    hub.log(line);
                  }
                },
                call);
    try {
      a.start();
    } catch (Exception ex) {
      if (call != null) call.stop();
      call = null;
      return DictationService.friendly(ex);
    }
    audio = a;
    MAIN.postDelayed(() -> {
      if (audio == a) r.input = a.inputName();
    }, 500);
    return "";
  }

  /** The microphone stopped. Only you end a recording: it says that nothing is recorded, and goes on when there's sound again. */
  private void broke(ChatHub.Recording r, ChatAudio which, String why) {
    if (audio != which || hub.now != r) return;
    boolean phone = r.phoneSound;
    closeAudio();
    if (phone) {
      r.phoneSound = false;
      r.session.phone(false);
    }
    if (phone) r.phoneNote = tr("The phone's sound is no longer heard: tap its button to switch it on again.");
    openAgain(r, why);
  }

  /** At once, then every two seconds, for as long as you let it record. */
  private void openAgain(ChatHub.Recording r, String why) {
    if (hub.now != r || r.stopped) return;
    if (deaf % 30 == 0) hub.log("chat: no sound from the microphone, trying again: " + why);
    r.warning = tr("Nothing is being recorded right now: %1$s It goes on by itself as soon as there is sound again.", why);
    hub.changed();
    if (deaf == 1) hub.deaf(r); // Not back at once: told also to whoever doesn't look at the window.
    MAIN.postDelayed(
        () -> {
          if (hub.now != r || r.stopped || audio != null) return;
          String wrong = open(r);
          if (!wrong.isEmpty()) openAgain(r, wrong);
        },
        deaf++ == 0 ? 400 : 2000);
  }

  private void addPhone(int code, Intent data) {
    ChatHub.Recording r = hub.now;
    if (r == null || audio == null) return;
    if (data == null) {
      r.phoneNote = "";
      hub.changed();
      return;
    }
    try {
      share(r, code, data);
    } catch (RuntimeException ex) {
      noPhone(r, ex);
      return;
    }
    usePhone();
  }

  private void noPhone(ChatHub.Recording r, RuntimeException ex) {
    r.phoneNote = tr("The phone's sound can't be used (%1$s). The microphone goes on.", String.valueOf(ex.getMessage()));
    hub.log("chat: " + r.phoneNote);
    hub.changed();
  }

  private void usePhone() {
    ChatHub.Recording r = hub.now;
    if (r == null || audio == null || projection == null) return;
    try {
      r.phoneNote = "";
      audio.addPhone(projection);
      r.phoneSound = audio.phoneSound();
      r.session.phone(r.phoneSound);
    } catch (RuntimeException ex) {
      noPhone(r, ex);
      letGoShared();
    }
    hub.changed();
  }

  private void dropPhone() {
    if (audio != null) audio.dropPhone();
  }

  // ------------------------------------------------------------------ what Android shares: the phone's sound, the screen

  private void share(ChatHub.Recording r, int code, Intent data) {
    startForeground(ID, notification(r.session.view()), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
    MediaProjection p = getSystemService(MediaProjectionManager.class).getMediaProjection(code, data);
    if (p == null) throw new IllegalStateException(tr("Android didn't hand it over"));
    release();
    projection = p;
    p.registerCallback(sharing, MAIN);
  }

  /** One of the two doesn't need it any more: it ends with the other. */
  private void letGoShared() {
    ChatHub.Recording r = hub.now;
    if (recorder == null && (r == null || !r.phoneSound || audio == null)) release();
  }

  private void release() {
    if (display != null) display.release();
    display = null;
    MediaProjection p = projection;
    projection = null;
    if (p == null) return;
    p.unregisterCallback(sharing);
    stop(p);
  }

  private static void stop(MediaProjection p) {
    try {
      p.stop();
    } catch (RuntimeException ignored) {
      /* Stopped already. */
    }
  }

  private void addScreen(int code, Intent data) {
    ChatHub.Recording r = hub.now;
    if (r == null || r.stopped || data == null || recorder != null) return;
    try {
      share(r, code, data);
    } catch (RuntimeException ex) {
      hub.noScreen(r.id, String.valueOf(ex.getMessage()));
      return;
    }
    startScreen();
  }

  private void startScreen() {
    ChatHub.Recording r = hub.now;
    if (r == null || r.stopped || recorder != null || ScreenVideo.waiting(this, r.id) != null) return;
    ScreenVideo video = null;
    ScreenRecorder rec = null;
    try {
      android.graphics.Rect b = getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
      video = ScreenVideo.create(this, r.id, r.part, System.currentTimeMillis());
      ScreenVideo v = video;
      ScreenRecorder[] mine = {null};
      rec =
          mine[0] =
              new ScreenRecorder(
                  v,
                  b.width(),
                  b.height(),
                  new ScreenRecorder.Listener() {
                    public void began(long ago) {
                      hub.screenBegan(r, v, Math.max(0, r.ms() - ago));
                    }

                    public void over(String why) {
                      hub.screenOver(r, v, why);
                      MAIN.post(() -> screenOver(r, mine[0]));
                    }
                  });
      int dpi = getResources().getConfiguration().densityDpi;
      if (display == null) display = projection.createVirtualDisplay("Dictate & Delegate", rec.width, rec.height, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rec.surface(), null, MAIN);
      else {
        display.resize(rec.width, rec.height, dpi);
        display.setSurface(rec.surface());
      }
      if (display == null) throw new IllegalStateException(tr("Android didn't hand it over"));
    } catch (Exception ex) {
      if (rec != null) rec.drop();
      if (video != null) video.delete();
      letGoShared();
      hub.noScreen(r.id, String.valueOf(ex.getMessage()));
      return;
    }
    recorder = rec;
    r.screenMs = rec::ms;
    r.screen = video;
    rec.start();
    hub.changed();
  }

  /** why: "" you did. It's over once the last pictures are on the disk. */
  private void stopScreen(String why) {
    if (recorder != null) recorder.stop(why);
  }

  private void screenOver(ChatHub.Recording r, ScreenRecorder which) {
    if (recorder != which) return;
    recorder = null;
    r.screen = null;
    if (display != null) display.setSurface(null);
    letGoShared();
    hub.changed();
  }

  private void closeAudio() {
    ChatAudio a = audio;
    audio = null;
    if (a != null) a.stop();
    if (call != null) call.stop();
    call = null;
  }

  private void close() {
    closeAudio();
    if (wake != null && wake.isHeld()) wake.release();
    DictationTile.refresh(this);
    follow();
  }

  private void reopen() {
    ChatHub.Recording r = hub.now;
    if (r == null || audio == null) return;
    ChatSession.View v = r.session.view();
    boolean aloud = v.aloud() && v.assistant() != Chat.NOBODY;
    if (call != null == aloud || r.phoneSound) return; // Android's permission for the phone's sound holds once.
    closeAudio();
    String wrong = open(r);
    if (!wrong.isEmpty()) openAgain(r, wrong);
  }

  private final Runnable tick =
      () -> {
        if (hub.now != null) hub.changed(); // The timer.
      };

  private void follow() {
    if (panel != null) panel.update();
    ChatHub.Recording r = hub.now;
    ChatSession.View v = r == null ? null : r.session.view();
    if (v != null && v.phase() != ChatSession.Phase.RECORDING && audio != null) closeAudio(); // You stopped: nothing more is heard.
    if (v == null || v.phase() != ChatSession.Phase.RECORDING) stopScreen(""); // Nor seen. It waits for your Delete or Send.
    MAIN.removeCallbacks(tick);
    if (r != null) MAIN.postDelayed(tick, 1000 - r.ms() % 1000 + 20);
    if (r == null && hub.shown.isEmpty() && !hub.working() && recorder == null) {
      end();
      return;
    }
    String now = v == null ? "over" + title() : v.phase() + r.warning + v.line() + title();
    if (now.equals(notified)) return;
    if (v == null && recorder != null) return; // Its end comes here.
    boolean over = v == null && !notified.startsWith("over");
    notified = now;
    try {
      if (over) startForeground(ID, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
      else getSystemService(android.app.NotificationManager.class).notify(ID, notification(v));
    } catch (RuntimeException ex) {
      hub.log("chat: the notification: " + ex.getMessage());
    }
  }

  private void end() {
    if (closing) return;
    closing = true;
    if (panel != null) panel.hide();
    panel = null;
    closeAudio();
    release();
    if (wake != null && wake.isHeld()) wake.release();
    instance = null;
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  @Override
  public void onConfigurationChanged(android.content.res.Configuration c) {
    super.onConfigurationChanged(c);
    I18n.init(this);
    follow();
  }

  @Override
  public void onDestroy() {
    if (instance == this) {
      ChatHub.Recording r = hub.now;
      if (panel != null) panel.hide();
      panel = null;
      closeAudio();
      stopScreen(tr("Android stopped the recording."));
      release();
      if (wake != null && wake.isHeld()) wake.release();
      instance = null;
      if (r != null) hub.stop(tr("Android stopped the recording."));
    }
    super.onDestroy();
  }

  /** What it is; that it's recorded shows Android itself, and Stop is there while it is. */
  private String title() {
    ChatHub.Recording r = hub.now;
    ChatHub.Shown s = r != null ? hub.of(r.id) : hub.shown.isEmpty() ? null : hub.of(hub.shown);
    return s == null ? "Dictate & Delegate" : hub.kind(s);
  }

  private Notification notification(ChatSession.View v) {
    boolean live = v != null || hub.now != null;
    String id = hub.shown;
    Notification.Builder b =
        new Notification.Builder(this, QuietNotifications.CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title())
            .setContentText(hub.now == null || hub.now.warning.isEmpty() ? null : hub.now.warning)
            .setOngoing(true)
            .setOnlyAlertOnce(true);
    if (!id.isEmpty()) b.setContentIntent(PendingIntent.getActivity(this, 40, ChatActivity.open(this, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    if (live) b.addAction(new Notification.Action.Builder(null, tr("Stop"), PendingIntent.getService(this, 41, new Intent(this, ChatService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build());
    return b.build();
  }
}
