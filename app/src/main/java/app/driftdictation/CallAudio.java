package app.driftdictation;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioRecord;
import java.util.List;

/**
 * A hands-free call's audio is a call: the phone is in communication mode while it lasts, so the
 * replies (call audio) are taken out of the microphone by its echo cancellation. It plays on a
 * headset when one is connected (Bluetooth, else wired or USB), else on the speaker, never the
 * earpiece; a headset that connects or goes away during the call takes over or hands back.
 *
 * <p>What a Bluetooth device is used for is the user's choice (BLUETOOTH, Settings → Hands-free):
 * many cars and speakers play well and hear badly. A change counts at once, also while recording.
 */
final class CallAudio {
  /** Communication devices in the order they're wanted; the earpiece isn't among them. */
  static final int[] PREFERRED = {
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
  };

  /** The setting: BOTH (sound and microphone, as in a phone call), SOUND (the phone's microphone) or NONE. */
  static final String BLUETOOTH = "hfBluetooth", BOTH = "both", SOUND = "sound", NONE = "none";

  static String bluetooth(SharedPreferences prefs) {
    String v = prefs.getString(BLUETOOTH, BOTH);
    return SOUND.equals(v) || NONE.equals(v) ? v : BOTH;
  }

  static boolean isBluetooth(int type) {
    return type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO;
  }

  /** Which of the device types to use: the first preferred one there is, -1 if none. */
  static int pick(List<Integer> types, String bluetooth) {
    for (int t : PREFERRED) if (types.contains(t) && !(isBluetooth(t) && NONE.equals(bluetooth))) return t;
    return -1;
  }

  /** The phone's own microphone, though the call plays on this device? Else the device's (Android's choice). */
  static boolean phoneMicrophone(int type, String bluetooth) {
    return isBluetooth(type) && SOUND.equals(bluetooth);
  }

  static String name(int type) {
    return switch (type) {
      case AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE headset";
      case AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset (SCO: call quality)";
      case AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset";
      case AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset";
      case AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired headphones";
      case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker";
      case AudioDeviceInfo.TYPE_BUILTIN_MIC -> "phone's microphone";
      default -> "device type " + type;
    };
  }

  private final AudioManager audio;
  private final java.util.function.Consumer<String> log;
  private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
  private int mode = AudioManager.MODE_NORMAL;
  private boolean on;
  private String routed = "", heard = "";
  private final java.util.function.Consumer<Boolean> wrong;
  private final SharedPreferences prefs;
  private AudioRecord microphone;
  private boolean wantPhone, told;
  /** Android moves the microphone a moment after it's asked: only then is it known which one it is. */
  private static final int SETTLE_MS = 2000;
  private final Runnable check = this::checkMicrophone;
  /** Held here: the preferences keep only a weak reference. */
  private final SharedPreferences.OnSharedPreferenceChangeListener changed =
      (p, key) -> {
        if (BLUETOOTH.equals(key)) route();
      };

  private final AudioDeviceCallback devices =
      new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
          route();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
          route();
        }
      };

  /** wrong: told whether the microphone isn't the chosen one, each time that is looked at. */
  CallAudio(Context context, java.util.function.Consumer<String> log, java.util.function.Consumer<Boolean> wrong) {
    this.wrong = wrong;
    prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    audio = context.getSystemService(AudioManager.class);
    this.log = log;
  }

  /** The call starts: communication mode, and the best device. */
  void start() {
    if (on) return;
    on = true;
    mode = audio.getMode();
    audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
    route();
    audio.registerAudioDeviceCallback(devices, main);
    prefs.registerOnSharedPreferenceChangeListener(changed);
  }

  /** The call's recorder, before it starts: it gets the microphone the setting asks for. */
  synchronized void microphone(AudioRecord recorder) {
    microphone = recorder;
    // Android may also move it later, by itself.
    recorder.addOnRoutingChangedListener((android.media.AudioRouting.OnRoutingChangedListener) r -> checkMicrophone(), main);
    route();
  }

  /** Asks for the phone's microphone, or leaves it to Android (the device the call plays on). */
  private void chooseMicrophone(int type) {
    if (microphone == null) return;
    wantPhone = phoneMicrophone(type, bluetooth(prefs));
    AudioDeviceInfo phone = null;
    if (wantPhone)
      for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_INPUTS))
        if (phone == null && d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) phone = d;
    try {
      if (!microphone.setPreferredDevice(phone)) log.accept("audio: the choice of microphone was refused");
    } catch (RuntimeException ex) {
      log.accept("audio: the choice of microphone failed: " + ex.getMessage());
    }
    main.removeCallbacks(check);
    main.postDelayed(check, SETTLE_MS);
  }

  /** Which microphone it really is, for the call's log; said when it isn't the chosen one. */
  private synchronized void checkMicrophone() {
    if (!on || microphone == null) return;
    AudioDeviceInfo d;
    try {
      d = microphone.getRoutedDevice();
    } catch (RuntimeException ex) {
      return; // The recorder is gone: the call is ending.
    }
    String now = d == null ? "unknown" : name(d.getType());
    if (!now.equals(heard)) log.accept("audio: microphone: " + now);
    heard = now;
    if (d == null) return; // Not known yet: the routing listener comes again.
    boolean other = wantPhone && isBluetooth(d.getType());
    if (other && !told) log.accept("audio: the phone's microphone was asked for, but Android uses the " + now);
    if (other != told) main.post(() -> wrong.accept(other)); // Not under this lock.
    told = other;
  }

  /** Picks the device again (one connected or went away). */
  private synchronized void route() {
    if (!on) return;
    List<AudioDeviceInfo> available = audio.getAvailableCommunicationDevices();
    List<Integer> types = new java.util.ArrayList<>();
    for (AudioDeviceInfo d : available) types.add(d.getType());
    int type = pick(types, bluetooth(prefs));
    String now = type < 0 ? "the phone's choice" : name(type);
    if (type >= 0) {
      for (AudioDeviceInfo d : available) {
        if (d.getType() != type) continue;
        if (!audio.setCommunicationDevice(d)) now = name(type) + " refused: the phone's choice";
        break;
      }
    }
    if (!now.equals(routed)) log.accept("audio: call mode, on the " + now);
    routed = now;
    chooseMicrophone(type);
  }

  /** The call ended: the device and mode the phone had before. */
  synchronized void stop() {
    if (!on) return;
    on = false;
    microphone = null;
    main.removeCallbacks(check);
    prefs.unregisterOnSharedPreferenceChangeListener(changed);
    audio.unregisterAudioDeviceCallback(devices);
    audio.clearCommunicationDevice();
    audio.setMode(mode);
  }
}
