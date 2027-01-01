package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import java.io.IOException;

/**
 * A recording's audio: the microphone, and what the phone plays where Android lets it be
 * recorded (AudioPlaybackCapture through a MediaProjection the user allowed), mixed into one 16 kHz
 * mono stream of 20 ms frames, as the Mac app does.
 *
 * <p>What Android lets an app record of another app's sound (developer.android.com, "Capture video
 * and audio playback"): only players with usage MEDIA, GAME or UNKNOWN whose app allows capture
 * (the default for apps targeting Android 10 or later). Calls and meeting apps play with usage
 * VOICE_COMMUNICATION, which ordinary apps can't record; and while a call is on, the call gets the
 * microphone and other apps get silence ("Sharing audio input"). Both are said on screen, never
 * left silently missing: a call shows as a warning, and silence from the microphone too.
 */
final class ChatAudio {
  interface Sink {
    /** A 20 ms frame of 16 kHz 16-bit mono PCM (on the microphone's thread). phone: the phone itself plays something in it. */
    void frame(byte[] pcm, int length, boolean phone);

    /** The microphone stopped (why): the recording can't go on. */
    void failed(String why);

    /** What's wrong with the audio right now ("" when nothing): shown while it lasts. */
    void warning(String why);

    /** The phone's sound is no longer recorded (why); the microphone goes on. */
    void phoneSoundStopped(String why);

    /** Android's sharing isn't needed for the sound any more. */
    void letGo(MediaProjection sharing);

    void log(String line);
  }

  static final int RATE = 16_000, FRAME = 320; // 20 ms
  /** A second of sound: none is lost when a slow phone falls behind for a moment. */
  private static final int MIC_BUFFER = RATE * 2;
  /** The microphone counts as silenced after this many frames of exact zeros (2 s). */
  static final int SILENT_FRAMES = 100;

  private final Context context;
  private MediaProjection projection;
  private final Sink sink;
  /** The app itself speaks meanwhile, as in a call: what it plays is taken out of the microphone. null: it doesn't. */
  private final CallAudio call;
  private AudioRecord mic, phone;
  private volatile boolean running, phoneOn, silencedByAndroid;
  private Thread micThread, phoneThread;
  /** The phone's sound waiting to be mixed in: at most a second, the oldest dropped. */
  private final short[] ring = new short[RATE];
  private int ringStart, ringSize;
  private String warning = "";
  private final MediaProjection.Callback stopped =
      new MediaProjection.Callback() {
        @Override
        public void onStop() {
          if (running && phoneOn) stopPhone(tr("The phone's sound is no longer recorded: Android stopped the sharing (the screen locked, or it was stopped from the status bar). The microphone goes on."));
        }
      };

  /** projection: what the user allowed for the phone's sound, null for the microphone only. */
  ChatAudio(Context context, MediaProjection projection, Sink sink) {
    this(context, projection, sink, null);
  }

  ChatAudio(Context context, MediaProjection projection, Sink sink, CallAudio call) {
    this.call = call;
    this.context = context;
    this.projection = projection;
    this.sink = sink;
  }

  boolean phoneSound() {
    return phoneOn;
  }

  @SuppressLint("MissingPermission") // Checked before the service starts it.
  void start() throws IOException {
    int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
    if (min <= 0) throw new IOException(tr("Microphone does not support 16 kHz audio."));
    try {
      mic = new AudioRecord(call == null ? MediaRecorder.AudioSource.MIC : MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, MIC_BUFFER));
    } catch (RuntimeException ex) {
      throw new IOException(tr("Microphone is unavailable."), ex);
    }
    if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
      mic.release();
      mic = null;
      throw new IOException(tr("Microphone is unavailable."));
    }
    // Android says when it gives this recording silence (a call, or another app, has the microphone).
    mic.registerAudioRecordingCallback(
        context.getMainExecutor(),
        new AudioManager.AudioRecordingCallback() {
          @Override
          public void onRecordingConfigChanged(java.util.List<AudioRecordingConfiguration> configs) {
            AudioRecordingConfiguration c = mic == null ? null : mic.getActiveRecordingConfiguration();
            boolean silenced = c != null && c.isClientSilenced();
            if (silenced != silencedByAndroid) sink.log("audio: Android " + (silenced ? "silences" : "no longer silences") + " the microphone");
            silencedByAndroid = silenced;
          }
        });
    if (call != null) {
      String echo = "not available on this phone";
      if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
        var aec = android.media.audiofx.AcousticEchoCanceler.create(mic.getAudioSessionId());
        echo = aec != null && aec.setEnabled(true) == android.media.audiofx.AcousticEchoCanceler.SUCCESS && aec.getEnabled() ? "on" : "couldn't be turned on";
      }
      sink.log("audio: echo cancellation " + echo);
      call.microphone(mic);
    }
    try {
      mic.startRecording();
    } catch (RuntimeException ex) {
      mic.release();
      mic = null;
      throw new IOException(tr("Could not start microphone."), ex);
    }
    running = true;
    minimum = min;
    if (projection != null) startPhone(min);
    micThread = new Thread(this::readMic, "chat-mic");
    micThread.start();
  }

  private int minimum;

  /** The phone's sound too, from now on. */
  void addPhone(MediaProjection allowed) {
    projection = allowed;
    startPhone(minimum);
  }

  /** The phone's sound no more; the microphone goes on. */
  void dropPhone() {
    if (phoneOn) stopPhone("");
  }

  @SuppressLint("MissingPermission")
  private void startPhone(int min) {
    try {
      projection.registerCallback(stopped, new android.os.Handler(android.os.Looper.getMainLooper()));
      AudioPlaybackCaptureConfiguration config =
          new AudioPlaybackCaptureConfiguration.Builder(projection)
              .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
              .addMatchingUsage(AudioAttributes.USAGE_GAME)
              .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
              .build();
      phone =
          new AudioRecord.Builder()
              .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
              .setBufferSizeInBytes(Math.max(min * 2, 8192))
              .setAudioPlaybackCaptureConfig(config)
              .build();
      if (phone.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("not initialised");
      phone.startRecording();
      phoneOn = true;
      phoneThread = new Thread(this::readPhone, "chat-phone");
      phoneThread.start();
      sink.log("audio: recording the phone's sound (media, games, unknown usage)");
    } catch (RuntimeException ex) {
      if (phone != null) phone.release();
      phone = null;
      stopPhone(tr("The phone's sound can't be recorded (%1$s). The microphone goes on.", String.valueOf(ex.getMessage())));
    }
  }

  private void stopPhone(String why) {
    boolean was = phoneOn;
    phoneOn = false;
    AudioRecord p = phone;
    phone = null;
    if (p != null)
      try {
        p.stop();
      } catch (RuntimeException ignored) {
        /* Stopped already. */
      } finally {
        p.release();
      }
    projection.unregisterCallback(stopped);
    sink.letGo(projection);
    if (was || why != null) sink.phoneSoundStopped(why);
  }

  private void readPhone() {
    short[] b = new short[FRAME];
    AudioRecord p = phone;
    while (running && phoneOn && p != null) {
      int n = p.read(b, 0, b.length);
      if (n < 0) {
        if (running && phoneOn) stopPhone(tr("The phone's sound stopped (Android error %1$d). The microphone goes on.", n));
        return;
      }
      synchronized (ring) {
        for (int i = 0; i < n; i++) {
          if (ringSize == ring.length) {
            ringStart = (ringStart + 1) % ring.length;
            ringSize--;
          }
          ring[(ringStart + ringSize++) % ring.length] = b[i];
        }
      }
    }
  }

  private void readMic() {
    short[] s = new short[FRAME];
    byte[] out = new byte[FRAME * 2];
    int zeros = 0;
    long lastModeCheck = 0;
    AudioManager am = context.getSystemService(AudioManager.class);
    while (running) {
      int n;
      try {
        n = mic.read(s, 0, FRAME);
      } catch (RuntimeException ex) {
        n = -1;
      }
      if (n < 0) {
        if (running) {
          running = false;
          sink.failed(tr("The microphone stopped (Android error %1$d).", n));
        }
        return;
      }
      boolean silent = true;
      for (int i = 0; i < n; i++)
        if (s[i] != 0) {
          silent = false;
          break;
        }
      zeros = silent ? zeros + 1 : 0;
      long mine = 0, phones = 0;
      synchronized (ring) {
        for (int i = 0; i < n; i++) {
          int v = s[i];
          mine += Math.abs(v);
          if (ringSize > 0) {
            phones += Math.abs(ring[ringStart]);
            v += ring[ringStart];
            ringStart = (ringStart + 1) % ring.length;
            ringSize--;
          }
          v = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
          out[2 * i] = (byte) v;
          out[2 * i + 1] = (byte) (v >> 8);
        }
      }
      sink.frame(out, n * 2, phones > 150L * n && phones > mine);
      long now = android.os.SystemClock.elapsedRealtime();
      if (now - lastModeCheck >= 1000) {
        lastModeCheck = now;
        int mode = am == null ? AudioManager.MODE_NORMAL : am.getMode();
        // In communication mode because of this app itself: no call. Echo cancellation can give silence for a while too.
        boolean own = this.call != null;
        int silentAfter = own ? 5 * SILENT_FRAMES : SILENT_FRAMES;
        boolean call = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION && !own || mode == AudioManager.MODE_CALL_SCREENING;
        String w = "";
        if (call && (silencedByAndroid || zeros >= silentAfter))
          w = tr("A call is on this phone: Android gives the call the microphone, so this recording gets only silence until the call ends. Its sound can't be recorded either.");
        else if (call)
          w = tr("A call is on this phone: Android doesn't let other apps record a call's sound. Only what the microphone hears is written down.");
        else if (silencedByAndroid || zeros >= silentAfter)
          w = tr("The microphone gets only silence: another app is using it, or Android's microphone access is off. Nothing is written down meanwhile.");
        if (!w.equals(warning)) {
          warning = w;
          sink.log("audio: " + (w.isEmpty() ? "the audio warning ended" : w));
          sink.warning(w);
        }
      }
    }
  }

  /** The input the sound comes from (its name and kind), "" when Android doesn't say: named when a recording was only silence. */
  String inputName() {
    AudioRecord r = mic;
    try {
      android.media.AudioDeviceInfo d = r == null ? null : r.getRoutedDevice();
      if (d == null) return "";
      String kind =
          switch (d.getType()) {
            case android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC -> tr("built-in mic");
            case android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> tr("wired headset");
            case android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET -> tr("Bluetooth");
            case android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> tr("USB");
            default -> "";
          };
      String name = String.valueOf(d.getProductName()).trim();
      return kind.isEmpty() ? name : name.isEmpty() ? kind : name + " · " + kind;
    } catch (RuntimeException ex) {
      return "";
    }
  }

  void stop() {
    running = false;
    AudioRecord m = mic;
    if (m != null)
      try {
        m.stop();
      } catch (RuntimeException ignored) {
        /* Stopped already. */
      }
    if (phoneOn) {
      phoneOn = false;
      AudioRecord p = phone;
      phone = null;
      if (p != null)
        try {
          p.stop();
        } catch (RuntimeException ignored) {
          /* Stopped already. */
        } finally {
          p.release();
        }
    }
    if (projection != null)
      {
        projection.unregisterCallback(stopped);
        sink.letGo(projection);
      }
    try {
      if (micThread != null) micThread.join(2000);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
    if (m != null) m.release();
    mic = null;
  }
}
