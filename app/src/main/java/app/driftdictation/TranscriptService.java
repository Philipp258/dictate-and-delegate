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
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Records the live transcript in the background: a foreground service with the microphone (and,
 * when the user allowed it, the phone's sound through a media projection), showing a notification
 * with the time, the meeting agent, any warning, and Pause and Send now. It runs only while
 * recording; Transcripts holds the transcript itself.
 */
public final class TranscriptService extends Service {
  static final String START = "app.driftdictation.transcript.START",
      PAUSE = "app.driftdictation.transcript.PAUSE",
      SEND_NOW = "app.driftdictation.transcript.SEND_NOW";
  /** The media projection consent (Activity result code and data), absent for the microphone only. */
  static final String RESULT_CODE = "resultCode", RESULT_DATA = "resultData";
  static final String CHANNEL = "transcript";
  private static final int ID = 30;

  private static volatile TranscriptService instance;
  private MeetingAudio audio;
  private PowerManager.WakeLock wake;
  private long lastNotified;

  static boolean running() {
    return instance != null;
  }

  /** Starts recording (from the screen, which is in front: Android allows the microphone then). */
  static void start(Context context, int resultCode, Intent data) {
    Intent i = new Intent(context, TranscriptService.class).setAction(START);
    if (data != null) i.putExtra(RESULT_CODE, resultCode).putExtra(RESULT_DATA, data);
    context.startForegroundService(i);
  }

  static void stop(Context context) {
    TranscriptService s = instance;
    if (s != null) s.main(s::end);
  }

  /** The notification follows the recording (at most once a second). */
  static void update() {
    TranscriptService s = instance;
    if (s != null) s.main(() -> s.notifyNow(false));
  }

  private void main(Runnable r) {
    new android.os.Handler(getMainLooper()).post(r);
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    I18n.init(this);
    NotificationChannel channel = new NotificationChannel(CHANNEL, tr("Live transcript"), NotificationManager.IMPORTANCE_LOW);
    channel.setSound(null, null);
    channel.enableVibration(false);
    getSystemService(NotificationManager.class).createNotificationChannel(channel);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    String action = intent == null ? "" : String.valueOf(intent.getAction());
    Transcripts hub = Transcripts.get(this);
    switch (action) {
      case START -> begin(intent, hub);
      case PAUSE -> hub.pause();
      case SEND_NOW ->
          new Thread(
                  () -> {
                    try {
                      hub.sendNow();
                    } catch (Exception ex) {
                      // A failed send shows on the notification and the screen (feed.error); one
                      // refused because a send is on its way says so here.
                      main(() -> android.widget.Toast.makeText(this, String.valueOf(ex.getMessage()), android.widget.Toast.LENGTH_LONG).show());
                    }
                  },
                  "transcript-send-now")
              .start();
      default -> {
        // Started again by Android without a recording (it isn't sticky, but just in case): ends.
        if (audio == null) stopSelf();
      }
    }
    return START_NOT_STICKY;
  }

  private void begin(Intent intent, Transcripts hub) {
    Intent data = intent.getParcelableExtra(RESULT_DATA, Intent.class);
    int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | (data != null ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : 0);
    try {
      startForeground(ID, notification(), type);
    } catch (RuntimeException ex) {
      // Android refused (e.g. started from the background): nothing records, said on screen.
      hub.log("live transcript: the service couldn't start: " + ex);
      hub.failed(tr("Android didn't let the recording start: %1$s", String.valueOf(ex.getMessage())));
      stopSelf();
      return;
    }
    instance = this;
    if (audio != null) return; // Recording already.
    String key;
    try {
      key = hub.key();
    } catch (Exception ex) {
      hub.live.setError(ex.getMessage());
      hub.changed();
      end();
      return;
    }
    MediaProjection projection = null;
    if (data != null)
      try {
        projection = getSystemService(MediaProjectionManager.class).getMediaProjection(intent.getIntExtra(RESULT_CODE, 0), data);
        if (projection == null) hub.phoneNote = tr("Android didn't hand over the phone's sound. Only the microphone is recorded.");
      } catch (RuntimeException ex) {
        hub.phoneNote = tr("The phone's sound can't be recorded (%1$s). The microphone goes on.", String.valueOf(ex.getMessage()));
        hub.log("live transcript: " + hub.phoneNote);
      }
    hub.start(key);
    audio =
        new MeetingAudio(
            this,
            projection,
            new MeetingAudio.Sink() {
              public void frame(byte[] pcm, int length) {
                hub.live.audio(pcm, length);
              }

              public void failed(String why) {
                hub.failed(why);
              }

              public void warning(String why) {
                hub.audioWarning = why;
                hub.changed();
              }

              public void phoneSoundStopped(String why) {
                hub.phoneSound = false;
                if (why != null) {
                  hub.phoneNote = why;
                  hub.log("live transcript: " + why);
                }
                hub.changed();
              }

              public void log(String line) {
                hub.log(line);
              }
            });
    try {
      audio.start();
      hub.phoneSound = audio.phoneSound();
    } catch (Exception ex) {
      audio = null;
      // Android's sharing would stay on without a recording.
      if (projection != null)
        try {
          projection.stop();
        } catch (RuntimeException ignored) {
          /* Stopped already. */
        }
      hub.failed(String.valueOf(ex.getMessage()));
      return;
    }
    wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dictate & Delegate:transcript");
    wake.acquire(12 * 60 * 60_000L);
    hub.changed();
  }

  /** Recording stopped (Pause, New, a failure): the microphone and the notification go. */
  private void end() {
    MeetingAudio a = audio;
    audio = null;
    if (a != null) a.stop();
    Transcripts.get(this).phoneSound = false;
    if (wake != null && wake.isHeld()) wake.release();
    wake = null;
    instance = null;
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  @Override
  public void onDestroy() {
    if (audio != null) {
      // Android stopped the service while recording: the recording stops, said on screen.
      MeetingAudio a = audio;
      audio = null;
      a.stop();
      Transcripts.get(this).failed(tr("Android stopped the recording service."));
    }
    instance = null;
    super.onDestroy();
  }

  private boolean notifyQueued;

  /** At most once a second; a change within that second shows at its end. */
  private void notifyNow(boolean force) {
    long now = System.currentTimeMillis();
    if (!force && now - lastNotified < 1000) {
      if (!notifyQueued) {
        notifyQueued = true;
        new android.os.Handler(getMainLooper()).postDelayed(() -> {
          notifyQueued = false;
          if (instance == this) notifyNow(true);
        }, 1000 - (now - lastNotified));
      }
      return;
    }
    lastNotified = now;
    try {
      getSystemService(NotificationManager.class).notify(ID, notification());
    } catch (RuntimeException ignored) {
      /* No permission to post: the screen shows the same. */
    }
  }

  private PendingIntent action(String a, int code) {
    return PendingIntent.getService(this, code, new Intent(this, TranscriptService.class).setAction(a), PendingIntent.FLAG_IMMUTABLE);
  }

  private Notification notification() {
    Transcripts hub = Transcripts.get(this);
    LiveTranscript.Snapshot s = hub.live.snapshot();
    String line = TranscriptActivity.statusLine(s);
    // Folded, the notification shows one line: a warning goes first, so it isn't hidden.
    String folded = line;
    StringBuilder more = new StringBuilder(line);
    if (s.meeting() != null) more.append("\n").append(tr("Meeting agent: %1$s", s.meeting().name())).append(" · ").append(TranscriptActivity.sentLine(s.meeting(), hub.feed, true, s.turns().size()));
    for (String w : new String[] {s.error(), hub.feed.error, hub.audioWarning, hub.phoneNote})
      if (w != null && !w.isEmpty()) {
        more.append("\n⚠ ").append(w);
        if (folded == line) folded = "⚠ " + w;
      }
    Notification.Builder b =
        new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(s.meeting() == null ? tr("Live transcript") : s.meeting().created ? s.meeting().name() : tr("Meeting: %1$s", s.meeting().name()))
            .setContentText(folded)
            .setStyle(new Notification.BigTextStyle().bigText(more.toString()))
            .setOngoing(true)
            // The time recorded, counting up.
            .setUsesChronometer(s.state() == LiveTranscript.State.RECORDING)
            .setShowWhen(s.state() == LiveTranscript.State.RECORDING)
            .setWhen(System.currentTimeMillis() - s.recordedMs())
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, TranscriptActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
            .addAction(new Notification.Action.Builder(null, tr("Pause"), action(PAUSE, 1)).build());
    if (s.meeting() != null && s.state() == LiveTranscript.State.RECORDING) b.addAction(new Notification.Action.Builder(null, tr("Send now"), action(SEND_NOW, 2)).build());
    return b.build();
  }
}
