package app.driftdictation;

import static org.junit.Assert.*;

import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

/** The voices that read answers aloud: what they are asked for, what comes back, and where it is played. */
public class VoiceTest {


  @Test
  public void theVoiceRequestNamesModelAndVoice() throws Exception {
    JSONObject b = Voice.body(Voice.KOKORO, "Hello");
    assertEquals("hexgrad/kokoro-82m", b.getString("model"));
    assertEquals("af_heart", b.getString("voice"));
    assertEquals("mp3", b.getString("response_format"));
    assertEquals(Voice.KOKORO, Voice.choice("nonsense"));
    assertEquals(Voice.ELEVEN, Voice.choice("eleven"));
  }


  @Test
  public void rawSamplesBecomeAWavWithTheirRate() throws Exception {
    assertArrayEquals(new int[] {44100, 1}, Voice.pcmFormat("audio/pcm;rate=44100;channels=1"));
    assertArrayEquals(new int[] {24000, 1}, Voice.pcmFormat("audio/pcm; rate=24000"));
    assertNull(Voice.pcmFormat("audio/mpeg"));
    assertNull(Voice.pcmFormat("audio/pcm"));
    assertNull(Voice.pcmFormat(null));
    byte[] h = Voice.wavHeader(24000, 1, 48000);
    java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    assertEquals(44, h.length);
    assertEquals("RIFF", new String(h, 0, 4, java.nio.charset.StandardCharsets.US_ASCII));
    assertEquals(36 + 48000, b.getInt(4));
    assertEquals("WAVEfmt ", new String(h, 8, 8, java.nio.charset.StandardCharsets.US_ASCII));
    assertEquals(1, b.getShort(20)); // PCM
    assertEquals(1, b.getShort(22)); // mono
    assertEquals(24000, b.getInt(24));
    assertEquals(48000, b.getInt(28)); // bytes a second
    assertEquals(2, b.getShort(32));
    assertEquals(16, b.getShort(34));
    assertEquals("data", new String(h, 36, 4, java.nio.charset.StandardCharsets.US_ASCII));
    assertEquals(48000, b.getInt(40));
    // The same header as the app's own WAV files for 16 kHz mono.
    byte[] own = AudioFiles.wav(new byte[320]);
    assertArrayEquals(java.util.Arrays.copyOf(own, 44), Voice.wavHeader(AudioFiles.RATE, 1, 320));
  }

  @Test
  public void theNewVoicesAskForWhatTheySend() throws Exception {
    Voice.Choice gemini = Voice.choice("gemini-kore"), fish = Voice.choice("fish-drama"), mai = Voice.choice("mai-harper");
    JSONObject g = Voice.body(gemini, "Hi");
    assertEquals("google/gemini-3.8-flash-lite-tts", g.getString("model"));
    assertEquals("Kore", g.getString("voice"));
    assertEquals("pcm", g.getString("response_format"));
    assertEquals("pcm", Voice.body(Voice.choice("heygen-bram"), "Hi").getString("response_format"));
    JSONObject d = Voice.body(fish, "Hi");
    // Without a voice Fish picked another speaker for each reply: always one of its voice IDs.
    assertEquals("933563129e564b19a115bedd57b7406a", d.getString("voice"));
    assertEquals("mp3", d.getString("response_format"));
    for (Voice.Choice c : Voice.CHOICES) assertTrue("a fixed voice: " + c.id(), c.model().isEmpty() || !c.voice().isEmpty());
    assertEquals("fish-audio/drama-3 (933563129e564b19a115bedd57b7406a)", fish.tag());
    assertEquals("Android's voice", Voice.ANDROID.tag());
    assertEquals("en-US-Harper:MAI-Voice-2.1-Flash", Voice.body(mai, "Hi").getString("voice"));
    java.util.Set<String> ids = new java.util.HashSet<>();
    for (Voice.Choice c : Voice.CHOICES) assertTrue("twice: " + c.id(), ids.add(c.id()));
    assertTrue(ids.containsAll(List.of("kokoro", "eleven", "android"))); // Chosen before: still there.
  }

  @Test
  public void aVoiceThatFailsSaysWhy() throws Exception {
    assertEquals("HTTP 503: No provider available", Voice.httpError(503, "{\"error\":{\"message\":\"No provider available\",\"code\":503}}"));
    assertEquals("HTTP 502: Bad gateway", Voice.httpError(502, "Bad\n  gateway"));
    assertEquals("HTTP 500", Voice.httpError(500, ""));
    assertTrue(Voice.httpError(400, "x".repeat(500)).endsWith("…"));

  }

  @Test
  public void callAudioUsesAHeadsetElseTheSpeakerNeverTheEarpiece() {
    int earpiece = android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, speaker = android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        sco = android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, wired = android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET;
    assertEquals(speaker, CallAudio.pick(List.of(earpiece, speaker), CallAudio.BOTH));
    assertEquals(sco, CallAudio.pick(List.of(earpiece, speaker, wired, sco), CallAudio.BOTH));
    assertEquals(wired, CallAudio.pick(List.of(speaker, wired), CallAudio.BOTH));
    assertEquals(-1, CallAudio.pick(List.of(earpiece), CallAudio.BOTH));
  }

  @Test
  public void bluetoothInACallIsTheUsersChoice() {
    int speaker = android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, sco = android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        ble = android.media.AudioDeviceInfo.TYPE_BLE_HEADSET, wired = android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET;
    // Its sound only: still played there, heard by the phone. A wired headset keeps its own microphone.
    for (int bluetooth : new int[] {sco, ble}) {
      assertEquals(bluetooth, CallAudio.pick(List.of(speaker, bluetooth), CallAudio.SOUND));
      assertTrue(CallAudio.phoneMicrophone(bluetooth, CallAudio.SOUND));
      assertFalse(CallAudio.phoneMicrophone(bluetooth, CallAudio.BOTH));
      assertEquals(speaker, CallAudio.pick(List.of(speaker, bluetooth), CallAudio.NONE));
    }
    assertFalse(CallAudio.phoneMicrophone(wired, CallAudio.SOUND));
    // Not used: a wired headset still is.
    assertEquals(wired, CallAudio.pick(List.of(speaker, sco, wired), CallAudio.NONE));
    assertEquals(-1, CallAudio.pick(List.of(sco), CallAudio.NONE));
  }
}
