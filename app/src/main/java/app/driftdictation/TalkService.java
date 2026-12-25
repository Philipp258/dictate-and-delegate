package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * Keeps a conversation going with the screen off or another app in front: a foreground service with
 * the microphone (and, for subtitles, the phone's sound when the user allowed it), a notification
 * with Pause and End, and the floating window. TalkHub holds the conversation.
 */
public final class TalkService extends Service {
  static final String START = "app.driftdictation.talk.START", PAUSE = "app.driftdictation.talk.PAUSE", RESUME = "app.driftdictation.talk.RESUME", END = "app.driftdictation.talk.END";
  private static final String LISTEN = "listen", CHANNEL = "translator";
  private static final int ID = 33;
  private static final Handler MAIN = new Handler(Looper.getMainLooper());

  private static volatile TalkService instance;
  private TranscriptAudio audio;
  private MediaProjection projection;
  private CallAudio call;
  private TalkOverlay overlay;
  private PowerManager.WakeLock wake;
  private String notified = "";
  private long failedAt;

  static boolean running() {
    return instance != null;
  }

  /** From the screen, which is in front: Android allows the microphone then. */
  static void start(Context context, boolean listen, int resultCode, Intent data) {
    Intent i = new Intent(context, TalkService.class).setAction(START).putExtra(LISTEN, listen);
    if (data != null) i.putExtra(TranscriptService.RESULT_CODE, resultCode).putExtra(TranscriptService.RESULT_DATA, data);
    context.startForegroundService(i);
  }

  static void stop() {
    TalkService s = instance;
    if (s != null) MAIN.post(s::end);
  }

  /** The conversation changed: notification, floating window, and the microphone (off while paused). */
  static void update() {
    TalkService s = instance;
    if (s != null) s.follow();
  }

  /** The voice was turned on or off: the microphone is opened again the other way. */
  static void microphone(Context context) {
    TalkService s = instance;
    if (s != null) MAIN.post(s::reopen);
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    I18n.init(this);
    NotificationChannel channel = new NotificationChannel(CHANNEL, tr("Conversation"), NotificationManager.IMPORTANCE_LOW);
    channel.setSound(null, null);
    channel.enableVibration(false);
    getSystemService(NotificationManager.class).createNotificationChannel(channel);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    TalkSession s = TalkHub.get(this).session;
    switch (intent == null ? "" : String.valueOf(intent.getAction())) {
      case START -> begin(intent);
      case PAUSE -> {
        if (s != null) s.pause();
      }
      case RESUME -> resume();
      case END -> {
        if (s != null) s.end();
      }
      default -> {
        if (instance == null) stopSelf();
      }
    }
    return START_NOT_STICKY;
  }

  private void begin(Intent intent) {
    TalkHub hub = TalkHub.get(this);
    Intent data = intent.getParcelableExtra(TranscriptService.RESULT_DATA, Intent.class);
    try {
      startForeground(ID, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | (data != null ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : 0));
    } catch (RuntimeException ex) {
      hub.log("translator: the service couldn't start: " + ex);
      hub.startError = tr("Android didn't let the conversation start: %1$s", String.valueOf(ex.getMessage()));
      hub.changed();
      stopSelf();
      return;
    }
    if (instance != null && hub.session != null) return;
    instance = this;
    hub.start(TalkHub.config(this, intent.getBooleanExtra(LISTEN, false)));
    if (data != null)
      try {
        projection = getSystemService(MediaProjectionManager.class).getMediaProjection(intent.getIntExtra(TranscriptService.RESULT_CODE, 0), data);
        if (projection == null) hub.phoneNote = tr("Android didn't hand over the phone's sound. Only the microphone is heard.");
      } catch (RuntimeException ex) {
        hub.phoneNote = tr("The phone's sound can't be used (%1$s). The microphone goes on.", String.valueOf(ex.getMessage()));
      }
    overlay = new TalkOverlay(this, hub);
    wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dictate & Delegate:translator");
    wake.acquire(12 * 60 * 60_000L);
    open();
    hub.changed();
  }

  static void resumeTalk(Context context) {
    context.startService(new Intent(context, TalkService.class).setAction(RESUME));
  }

  private void resume() {
    TalkSession s = TalkHub.get(this).session;
    if (s == null) return;
    TalkHub.get(this).warning = "";
    if (audio == null && !open()) return;
    s.resume();
  }

  /** false: the microphone isn't to be had; the conversation says why. */
  private boolean open() {
    TalkHub hub = TalkHub.get(this);
    TalkSession s = hub.session;
    if (s == null) return false;
    if (hub.aloud()) {
      call = new CallAudio(this, hub::log, wrong -> {});
      call.start();
    }
    TranscriptAudio[] mine = {null};
    TranscriptAudio a =
        mine[0] =
            new TranscriptAudio(
                this,
                projection,
                new TranscriptAudio.Sink() {
                  public void frame(byte[] pcm, int length) {
                    s.audio(pcm, length);
                  }

                  public void failed(String why) {
                    MAIN.post(
                        () -> {
                          if (audio != mine[0]) return;
                          close();
                          long now = System.currentTimeMillis();
                          boolean again = now - failedAt > 60_000 && projection == null;
                          failedAt = now;
                          hub.log("translator: the microphone stopped" + (again ? ", opened again" : "") + ": " + why);
                          // Once by itself, with a mark; soon after that again: it says so and waits.
                          if (!again) s.microphone(why);
                          else MAIN.postDelayed(() -> {
                            if (instance == TalkService.this && audio == null && open()) s.missed(now);
                          }, 500);
                        });
                  }

                  public void warning(String why) {
                    hub.warning = why;
                    hub.changed();
                  }

                  public void phoneSoundStopped(String why) {
                    hub.phoneSound = false;
                    if (why != null) hub.phoneNote = why;
                    hub.changed();
                  }

                  public void log(String line) {
                    hub.log(line);
                  }
                },
                call);
    try {
      a.start();
    } catch (Exception ex) {
      closeCall();
      s.microphone(String.valueOf(ex.getMessage()));
      return false;
    }
    audio = a;
    hub.phoneSound = a.phoneSound();
    return true;
  }

  private void closeCall() {
    if (call != null) call.stop();
    call = null;
  }

  private void close() {
    TranscriptAudio a = audio;
    audio = null;
    if (a != null) a.stop();
    closeCall();
  }

  private void reopen() {
    if (audio == null || projection != null || call != null == TalkHub.get(this).aloud()) return;
    close();
    open();
  }

  private void follow() {
    TalkSession s = TalkHub.get(this).session;
    if (s == null) return;
    TalkSession.View v = s.view();
    boolean off = v.state() == TalkSession.State.PAUSED || v.state() == TalkSession.State.REFUSED || v.state() == TalkSession.State.ENDING;
    // Android's permission for the phone's sound holds once: with it, the microphone stays open and is ignored.
    if (off && audio != null && projection == null) close();
    if (overlay != null) overlay.update(v);
    String now = v.state() + v.problem();
    if (now.equals(notified)) return;
    notified = now;
    try {
      getSystemService(NotificationManager.class).notify(ID, notification(v));
    } catch (RuntimeException ignored) {
      /* Not allowed to post: the screen shows the same. */
    }
  }

  private void end() {
    if (overlay != null) overlay.hide();
    overlay = null;
    close();
    projection = null;
    if (wake != null && wake.isHeld()) wake.release();
    wake = null;
    instance = null;
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  @Override
  public void onDestroy() {
    if (instance == this) {
      // Android ended the service in the middle: what was said is saved, and it says so.
      TalkSession s = TalkHub.get(this).session;
      end();
      if (s != null) s.microphone(tr("Android stopped listening."));
    }
    super.onDestroy();
  }

  private PendingIntent action(String a, int code) {
    return PendingIntent.getService(this, code, new Intent(this, TalkService.class).setAction(a), PendingIntent.FLAG_IMMUTABLE);
  }

  private Notification notification(TalkSession.View v) {
    boolean off = v != null && (v.state() == TalkSession.State.PAUSED || v.state() == TalkSession.State.REFUSED);
    String line = v == null ? tr("Connecting…") : v.problem().isEmpty() ? TalkHub.stateLine(v) : v.problem();
    return new Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_mic)
        .setContentTitle(v != null && v.talk().config().listen() ? tr("Subtitles") : tr("Conversation"))
        .setContentText(line)
        .setStyle(new Notification.BigTextStyle().bigText(line))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 40, new Intent(this, TalkActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
        .addAction(new Notification.Action.Builder(null, off ? tr("Resume") : tr("Pause"), action(off ? RESUME : PAUSE, off ? 41 : 42)).build())
        .addAction(new Notification.Action.Builder(null, tr("End"), action(END, 43)).build())
        .build();
  }
}
