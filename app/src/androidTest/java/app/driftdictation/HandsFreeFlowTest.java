package app.driftdictation;

import static org.junit.Assert.*;

import android.content.*;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;

/**
 * Hands-free mode against the fakes: the microphone is replaced by frames the test feeds, speech
 * and the voice come from the fake OpenRouter, the assistant is FakeLink, on this device itself.
 */
@RunWith(AndroidJUnit4.class)
public class HandsFreeFlowTest {
  /** The assistant "Ada" behind the first link, and a second one at a link of its own where a test sets it up. */
  FakeLink link, work;
  Context context;
  UiDevice device;
  SharedPreferences prefs;

  @Before
  public void setup() throws Exception {
    context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
    prefs = context.getSharedPreferences("settings", 0);
    device.executeShellCommand("pm grant app.driftdictation android.permission.RECORD_AUDIO");
    device.executeShellCommand("cmd locale set-app-locales app.driftdictation --locales en-US");
    device.executeShellCommand("input keyevent KEYCODE_WAKEUP");
    TestServer.reset();
    TestServer.useKey(context);
    prefs
        .edit()
        .putBoolean("onboarded", true)
        .putInt(HandsFree.PAUSE_MS, 1000)
        .remove(HandsFree.SEND_WORDS)
        .remove(HandsFree.END_WORDS)
        .putString(HandsFree.VOICE, Voice.KOKORO.id())
        .putBoolean(HandsFree.LIVE, false)
        .remove(HandsFree.LIVE_MODEL)
        .remove(HandsFree.OPEN_AUDIO)
        .commit();
    // Live transcription only where a test turns it on (with a key for the fake).
    new Vault(context).remove(StreamingSpeech.ASSEMBLYAI_KEY);
    new Vault(context).remove(StreamingSpeech.ELEVENLABS_KEY);
    TestServer.liveReset();
    Link.forget(context, 0);
    link = new FakeLink();
    Link.connect(context, 0, link.link());
    HandsFreeService.noMicrophone = true;
  }

  @After
  public void tearDown() throws Exception {
    HandsFreeService.send(context, HandsFreeService.END);
    until(() -> HandsFreeService.instance == null, "hands-free ended");
    HandsFreeService.noMicrophone = false;
    for (int a : new int[] {1, 0}) Link.forget(context, a);
    for (FakeLink l : new FakeLink[] {link, work})
      if (l != null) {
        l.close();
        assertEquals(List.of(), l.wrong);
      }
  }

  void connectWork() throws Exception {
    work = new FakeLink();
    work.name = "Work";
    Link.connect(context, 1, work.link());
  }

  /** What was said over the link, oldest first. */
  static List<JSONObject> said(FakeLink l) {
    return l.taken("said");
  }

  /** The last message's words, "" before the first. */
  String lastSaid() {
    List<JSONObject> all = said(link);
    return all.isEmpty() ? "" : all.get(all.size() - 1).optString("text");
  }

  String lastRequest() {
    List<JSONObject> all = said(link);
    return all.get(all.size() - 1).optString("id");
  }

  /** The assistant answers a message of the call going on. */
  long say(String to, String text) {
    return say(link, to, text);
  }

  static long say(FakeLink l, String to, String text) {
    List<JSONObject> calls = l.taken("call");
    return l.item("say", to, calls.get(calls.size() - 1).optString("call"), text);
  }

  @Test
  public void eachAssistantHasItsOwnCallsAndIsHeardOnlyInThem() throws Exception {
    connectWork();
    HandsFreeService.logFile(context).delete();
    TestServer.transcripts("Is the deploy done? Over.", "Is the deploy done? Over.");
    HandsFreeService.start(context, 1);
    until(() -> HandsFreeService.session() != null, "the call with the second started");
    assertEquals(1, HandsFreeService.callWith());
    until(() -> work.story().contains("call started"), "the second told the call started");
    talk();
    until(() -> !said(work).isEmpty(), "the message sent to the second");
    String request = said(work).get(0).getString("id"), call = said(work).get(0).getString("call");
    // The first says something, even with this call's IDs: it isn't heard here.
    link.item("say", request, call, "Wrong call.");
    say(work, request, "Yes, the deploy is done.");
    until(() -> spoken().contains("Yes, the deploy is done."), "the second's reply");
    assertFalse(spoken().contains("Wrong call."));
    try (HistoryStore h = new HistoryStore(context)) {
      assertEquals(1, h.list(1, 0).get(0).json.optInt("assistant"));
    }
    HandsFreeService.send(context, HandsFreeService.END);
    until(() -> HandsFreeService.instance == null, "ended");
    until(() -> work.story().contains("call ended"), "the second told the call ended");
    assertEquals(List.of(), link.taken("call"));
  }

  @Test
  public void wordsNotSentWhenTheCallEndsGoBeforeItsEnd() throws Exception {
    TestServer.transcripts("And also look at the latency");
    TestServer.turns("more"); // Not done at the pause.
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    talk();
    until(() -> HandsFreeService.session().pending().equals("And also look at the latency"), "the words");
    HandsFreeService.send(context, HandsFreeService.END);
    until(() -> link.story().contains("call ended"), "the call's end told");
    assertEquals(List.of("call started", "said And also look at the latency", "call ended"), link.story());
  }

  /** The network goes away in a call and comes back: what was said meanwhile goes by itself, and the answer is read. */
  @Test
  public void aConnectionLostInACallShowsWhyAndHealsByItself() throws Exception {
    TestServer.transcripts("Is the table booked? Over.", "Is the table booked? Over.");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    until(() -> link.story().contains("call started"), "the call's start told");
    link.down = true;
    link.cut();
    until(() -> !HandsFreeService.session().trouble().isEmpty(), "the call says the connection is gone");
    Thread.sleep(HandsFreeSession.NOTICE_MS + 300); // It's said aloud: the microphone is off meanwhile.
    talk();
    until(() -> reasons().contains("Not sent yet"), "the message waits");
    link.down = false;
    until(() -> lastSaid().contains("Is the table booked?"), "it went by itself");
    until(() -> HandsFreeService.session().trouble().isEmpty(), "the connection is back");
    say(lastRequest(), "Yes, for eight.");
    until(() -> spoken().contains("Yes, for eight."), "the answer read aloud");
  }

  @Test
  public void aReplyToAnOlderMessageIsNeverPlayedAndTheNextMessageSaysSo() throws Exception {
    TestServer.transcripts("Book a table for Friday. Over.", "And the train to Lisbon. Over.", "Anything else? Over.");
    TestServer.turns("over", "over", "over");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    talk();
    until(() -> said(link).size() == 1, "the first message sent");
    String first = lastRequest();
    Thread.sleep(HandsFreeSession.TAIL_MS + 300);
    talk();
    until(() -> said(link).size() == 2, "the second message sent");
    long old = say(first, "Yes, the table is booked for eight.");
    say(lastRequest(), "The train leaves at nine.");
    until(() -> spoken().contains("The train leaves at nine."), "the new turn's reply read aloud");
    assertFalse(spoken().contains("Yes, the table is booked for eight."));
    until(() -> HandsFreeService.session().state() == HandsFreeSession.State.LISTENING, "listening again");
    Thread.sleep(HandsFreeSession.TAIL_MS + 300);
    talk();
    until(() -> said(link).size() == 3, "the third message sent");
    assertEquals("[{\"n\":" + old + ",\"upTo\":\"\"}]", said(link).get(2).getJSONArray("missed").toString());
  }

  @Test
  public void aReplyArrivingDuringYourUnsentWordsNeverPlaysAfterThem() throws Exception {
    TestServer.transcripts("Book a table for Friday. Over.", "Hmm, and also");
    TestServer.turns("over", "more");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    talk();
    until(() -> said(link).size() == 1, "the first message sent");
    Thread.sleep(HandsFreeSession.TAIL_MS + 300);
    // Words not sent yet (Jev: more to say), then you think.
    talk();
    until(() -> HandsFreeService.session().pending().equals("Hmm, and also"), "your words, unsent");
    long late = say(lastRequest(), "The table is booked.");
    until(() -> HandsFreeService.session().held() == 1, "it waits");
    HandsFreeService.send(context, HandsFreeService.SEND);
    until(() -> said(link).size() == 2, "your words sent");
    assertEquals("Hmm, and also", lastSaid());
    assertEquals("[{\"n\":" + late + ",\"upTo\":\"\"}]", said(link).get(1).getJSONArray("missed").toString());
    Thread.sleep(3000);
    assertFalse("never played after your turn", spoken().contains("The table is booked."));
  }

  void until(Callable<Boolean> c, String what) throws Exception {
    long deadline = SystemClock.elapsedRealtime() + 20_000;
    while (SystemClock.elapsedRealtime() < deadline) {
      if (c.call()) return;
      Thread.sleep(100);
    }
    fail("Never happened: " + what);
  }

  /** 1.2 s of speech (enough to take the turn), then a second and a half of quiet: one part. */
  /** Each stretch of speech a little louder than the last, so no two parts are the same audio. */
  private int stretches;

  void talk() throws Exception {
    HandsFreeSession s = HandsFreeService.session();
    assertNotNull(s);
    int level = 6000 + 10 * stretches++;
    for (int i = 0; i < 60; i++) s.frame(HandsFreeTestFrames.frame(level));
    for (int i = 0; i < 75; i++) s.frame(HandsFreeTestFrames.frame(50));
  }

  String reasons() {
    StringBuilder out = new StringBuilder();
    for (HandsFreeSession.Reason r : HandsFreeService.session().reasons()) out.append(r.text()).append('\n');
    return out.toString();
  }

  @Test
  public void talkSendByWordHearTheReplyThenEndByWord() throws Exception {
    // At each longer pause the new part is written down and Jev asked whether the turn is done;
    // what's sent is the whole turn written down in one pass.
    TestServer.transcripts(
        "I've been thinking about the trip.",
        "Book a table for Friday. Over.",
        "End the call.");
    TestServer.turns("unfinished", "over", "end");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    talk();
    until(() -> HandsFreeService.session().pending().equals("I've been thinking about the trip."), "the first part");
    assertEquals("", lastSaid());
    talk();
    until(() -> !lastSaid().isEmpty(), "the message sent");
    String tell = lastSaid();
    // The whole turn's text, from its own pass.
    assertTrue(tell, tell.contains("I've been thinking about the trip. Book a table for Friday."));
    assertFalse(tell, tell.contains("Over"));
    String request = lastRequest();
    // Each part written down once at its pause, the whole turn once more, and Jev asked each time.
    JSONArray r = TestServer.requests();
    int transcriptions = 0, wholes = 0, decisions = 0;
    for (int i = 0; i < r.length(); i++) {
      if (r.getJSONObject(i).getString("kind").equals("transcribe")) {
        if (r.getJSONObject(i).getJSONObject("body").optBoolean("whole")) wholes++;
        else transcriptions++;
      }
      if (r.getJSONObject(i).getString("kind").equals("decide")) decisions++;
    }
    assertEquals(2, transcriptions);
    assertEquals(1, wholes);
    assertEquals(2, decisions);
    // The note keeps it, with its ID.
    try (HistoryStore h = new HistoryStore(context)) {
      HistoryEntry e = h.list(1, 0).get(0);
      assertTrue(e.json.optBoolean("handsFree"));
      assertEquals(request, e.json.optString("chiefRequest"));
    }
    // A quick reaction is read aloud, then it listens again.
    say("notours", "Not for this session.");
    say(request, "Good idea, let me check.");
    until(
        () -> {
          JSONArray all = TestServer.requests();
          for (int i = 0; i < all.length(); i++) {
            JSONObject q = all.getJSONObject(i);
            if (q.getString("kind").equals("speech")) return q.getJSONObject("body").getString("input").equals("Good idea, let me check.");
          }
          return false;
        },
        "the reply sent to the voice model");
    // Its audio is fetched first (the floor stays open meanwhile), then it's read.
    until(() -> HandsFreeService.session().state() == HandsFreeSession.State.READING, "reading the reply");
    until(() -> HandsFreeService.session().state() == HandsFreeSession.State.LISTENING, "listening again after reading");
    // Reading it cost $0.0001 (the fake's generation); the note of that message has it, on top of
    // the three transcriptions (two parts and the whole turn, $0.001 each) and Jev's two answers
    // ($0.00002 each); the call total counts them all.
    until(
        () -> {
          try (HistoryStore h = new HistoryStore(context)) {
            HistoryEntry e = h.list(1, 0).get(0);
            return e.voiceCost().compareTo(new java.math.BigDecimal("0.0001")) == 0;
          }
        },
        "the voice's cost on the note");
    try (HistoryStore h = new HistoryStore(context)) {
      HistoryEntry e = h.list(1, 0).get(0);
      assertEquals(0, new java.math.BigDecimal("0.00314").compareTo(e.cost()));
      assertEquals("hexgrad/kokoro-82m", e.json.optString("voiceModel"));
      JSONArray steps = e.json.getJSONArray("steps");
      assertEquals("voice", steps.getJSONObject(steps.length() - 1).getString("kind"));
      assertTrue(e.json.getJSONArray("handsFreeLog").length() > 0);
      assertFalse(e.json.optString("call").isEmpty());
    }
    assertEquals(0, new java.math.BigDecimal("0.00314").compareTo(HandsFreeService.callCost));
    int speech = 0;
    JSONArray all = TestServer.requests();
    for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).getString("kind").equals("speech")) speech++;
    assertEquals(1, speech);
    // "End the call" ends hands-free (once the microphone is back after the reply's tail).
    Thread.sleep(HandsFreeSession.TAIL_MS + 300);
    talk();
    until(() -> HandsFreeService.instance == null, "hands-free ended by the end word");
    // The assistant was told when the call started and ended.
    assertTrue(link.story().contains("call started"));
    until(() -> link.story().contains("call ended"), "the call's end told");
  }

  @Test
  public void theScreenStartsSendsAndEnds() throws Exception {
    TestServer.transcripts("Remind me to call Jana");
    TestServer.turns("unfinished"); // Not done at the pause: Send sends it.
    context.startActivity(
        new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    UiObject2 entry = device.wait(Until.findObject(By.text("🎧 Hands-free with Ada")), 8000);
    assertNotNull(entry);
    entry.click();
    UiObject2 start = device.wait(Until.findObject(By.text("Start hands-free")), 5000);
    assertNotNull(start);
    start.click();
    // Android asks for notifications (the lock-screen controls); the mode works either way.
    UiObject2 deny = device.wait(Until.findObject(By.textStartsWith("Don")), 3000);
    if (deny != null) deny.click();
    until(() -> HandsFreeService.session() != null, "hands-free started");
    // Speech without a send word, then the screen's Send now.
    HandsFreeSession s = HandsFreeService.session();
    for (int i = 0; i < 60; i++) s.frame(HandsFreeTestFrames.frame(6000));
    for (int i = 0; i < 75; i++) s.frame(HandsFreeTestFrames.frame(50));
    until(() -> HandsFreeService.session().pending().equals("Remind me to call Jana"), "the part");
    UiObject2 send = device.wait(Until.findObject(By.text("Send now")), 5000);
    if (send == null) {
      StringBuilder seen = new StringBuilder();
      for (UiObject2 o : device.findObjects(By.textContains(""))) seen.append(" | ").append(o.getText());
      fail("No Send now; saw" + seen);
    }
    send.click();
    until(() -> lastSaid().contains("Remind me to call Jana"), "sent by the button");
    device.wait(Until.findObject(By.text("End hands-free")), 5000).click();
    until(() -> HandsFreeService.instance == null, "ended on screen");
  }

  private static int count(String log, String what) {
    return log.split(java.util.regex.Pattern.quote(what), -1).length - 1;
  }

  /** One message out ("over"), then the spoken reply to it; returns the hands-free log afterwards. */
  private String callWithOneReply(String reply, long waitForMs, String expect) throws Exception {
    HandsFreeService.logFile(context).delete();
    TestServer.transcripts("Is the table booked? Over.", "Is the table booked? Over.");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    talk();
    until(() -> !lastSaid().isEmpty(), "the message sent");
    String request = lastRequest();
    say(request, reply);
    long deadline = SystemClock.elapsedRealtime() + waitForMs;
    while (SystemClock.elapsedRealtime() < deadline && !HandsFreeService.log(context).contains(expect)) Thread.sleep(200);
    String log = HandsFreeService.log(context);
    HandsFreeService.send(context, HandsFreeService.END);
    until(() -> HandsFreeService.instance == null, "ended");
    return log;
  }

  @Test
  public void aSlowVoiceAnswerIsBeatenByASecondRequest() throws Exception {
    // OpenRouter's voice stalls now and then (seconds, any provider): a second request after 1 s
    // wins, and the reply is still read in the chosen voice, not Android's.
    TestServer.script("speech", new JSONObject().put("delay", 4));
    String log = callWithOneReply("The table is booked for Friday at eight.", 15_000, "reply played to the end");
    assertTrue(log, log.contains("second request won"));
    assertFalse(log, log.contains("Android's voice reads it"));
    assertTrue(log, log.contains("reply played to the end"));
  }

  @Test
  public void whenTheVoiceModelNeverAnswersAndroidsVoiceReadsTheWholeReply() throws Exception {
    // 3.2.7: Kokoro never answered, and Android's voice then failed too ("the voice stopped").
    for (int i = 0; i < 3; i++) TestServer.script("speech", new JSONObject().put("delay", 30));
    String log = callWithOneReply("The table is booked for Friday at eight.", 40_000, "reply played to the end");
    assertTrue(log, log.contains("Android's voice reads it"));
    assertTrue(log, log.contains("audio started"));
    assertTrue(log, log.contains("reply played to the end"));
    assertFalse(log, log.contains("trying again"));
    assertFalse(log, log.contains("reply not heard"));
  }

  @Test
  public void onAPhoneWithoutAndroidsVoiceASlowReplyIsWaitedForNotLost() throws Exception {
    // Some phones (GrapheneOS) have no text-to-speech engine: falling back to it lost the reply.
    device.executeShellCommand("pm disable-user --user 0 com.google.android.tts");
    try {
      Thread.sleep(500);
      TestServer.script("speech", new JSONObject().put("delay", 5));
      String log = callWithOneReply("The table is booked for Friday at eight.", 30_000, "reply played to the end");
      assertTrue(log, log.contains("Android's voice: not available"));
      assertTrue(log, log.contains("reply played to the end"));
      assertFalse(log, log.contains("Android's voice reads it") || log.contains("reply not heard"));
    } finally {
      device.executeShellCommand("pm enable com.google.android.tts");
    }
  }

  @Test
  public void androidsVoiceReadsOneReplyAfterAnother() throws Exception {
    // The second reply read by Android's voice must not be ended by the first one's engine.
    for (int i = 0; i < 6; i++) TestServer.script("speech", new JSONObject().put("delay", 30));
    HandsFreeService.logFile(context).delete();
    TestServer.transcripts("Is the table booked? Over.");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    talk();
    until(() -> !lastSaid().isEmpty(), "the message sent");
    String request = lastRequest();
    say(request, "First, the table is booked.");
    say(request, "Second, it's for Friday at eight.");
    long deadline = SystemClock.elapsedRealtime() + 40_000;
    while (SystemClock.elapsedRealtime() < deadline && count(HandsFreeService.log(context), "reply played to the end") < 2) Thread.sleep(200);
    String log = HandsFreeService.log(context);
    assertEquals(log, 2, count(log, "reply played to the end"));
    assertFalse(log, log.contains("trying again") || log.contains("reply not heard"));
  }

  @Test
  public void onlyWhenEveryVoiceRequestIsSlowAndroidsVoiceReads() throws Exception {
    TestServer.script("speech", new JSONObject().put("delay", 6));
    TestServer.script("speech", new JSONObject().put("delay", 6));
    TestServer.script("speech", new JSONObject().put("delay", 6));
    String log = callWithOneReply("The table is booked for Friday at eight.", 20_000, "Android's voice reads it");
    assertTrue(log, log.contains("Kokoro: no answer in 3.0 s"));
    assertTrue(log, log.contains("Android's voice reads it"));
  }

  @Test
  public void aVoiceThatSendsRawSamplesIsPlayedToTheEnd() throws Exception {
    // Gemini and HeyGen send only PCM: wrapped as WAV at the rate their Content-Type says.
    prefs.edit().putString(HandsFree.VOICE, "gemini-kore").commit();
    try {
      String log = callWithOneReply("The table is booked for Friday at eight.", 15_000, "reply played to the end");
      assertTrue(log, log.contains("voice google/gemini-3.8-flash-lite-tts (Kore) for"));
      assertTrue(log, log.contains("reply played to the end"));
      assertFalse(log, log.contains("Voice failed") || log.contains("Android's voice reads it"));
      JSONArray all = TestServer.requests();
      boolean pcm = false;
      for (int i = 0; i < all.length(); i++)
        if (all.getJSONObject(i).getString("kind").equals("speech")) pcm |= all.getJSONObject(i).getJSONObject("body").optString("response_format").equals("pcm");
      assertTrue("asked for PCM", pcm);
    } finally {
      prefs.edit().putString(HandsFree.VOICE, Voice.KOKORO.id()).commit();
    }
  }

  /** The reply's audio started playing before all of it was in (by the log's order and times). */
  private static void playedWhileComing(String log) {
    Matcher playable = Pattern.compile("playable after (\\d+) ms").matcher(log), all = Pattern.compile("all of it after (\\d+) ms").matcher(log);
    assertTrue(log, playable.find() && all.find());
    assertTrue(log, Long.parseLong(playable.group(1)) < 1500);
    assertTrue(log, Long.parseLong(all.group(1)) >= 2000);
    assertTrue(log, log.indexOf("audio started") < log.indexOf("all of it after"));
    assertTrue(log, log.contains("reply played to the end"));
    assertFalse(log, log.contains("Android's voice reads it") || log.contains("trying again"));
  }

  @Test
  public void aReplyPlaysWhileItsAudioStillComesIn() throws Exception {
    // Fish sent its first audio after 0.4 s and the rest over 4 s: playing starts with the first.
    TestServer.script("speech", new JSONObject().put("parts", 4).put("every", 0.8));
    playedWhileComing(callWithOneReply("The table is booked for Friday at eight.", 20_000, "reply played to the end"));
  }

  @Test
  public void aVoiceThatSendsRawSamplesPlaysWhileTheyStillComeIn() throws Exception {
    prefs.edit().putString(HandsFree.VOICE, "gemini-kore").commit();
    try {
      TestServer.script("speech", new JSONObject().put("parts", 4).put("every", 0.8));
      playedWhileComing(callWithOneReply("The table is booked for Friday at eight.", 20_000, "reply played to the end"));
    } finally {
      prefs.edit().putString(HandsFree.VOICE, Voice.KOKORO.id()).commit();
    }
  }

  @Test
  public void aReplyWhoseAudioStopsComingPartWayIsNotPlayedAgain() throws Exception {
    // Its first part plays, then nothing comes for longer than Voice.STALL_MS: it's given up, not
    // played again from its start (you heard that already); your next message says how far.
    TestServer.script("speech", new JSONObject().put("parts", 4).put("stall", 12));
    String log = callWithOneReply("The table is booked for Friday at eight.", 30_000, "reply stopped part-way");
    assertTrue(log, log.contains("its audio stopped coming for 5 s"));
    assertTrue(log, log.contains("reply stopped part-way"));
    assertFalse(log, log.contains("trying again"));
  }

  @Test
  public void anMp3WhoseFirstPieceIsLessThanAFrameStillPlays() throws Exception {
    // The decoder was used before it existed when the first bytes held no whole frame.
    TestServer.script("speech", new JSONObject().put("first", 50).put("every", 0.3));
    String log = callWithOneReply("The table is booked for Friday at eight.", 20_000, "reply played to the end");
    assertTrue(log, log.contains("playable after"));
    assertTrue(log, log.contains("reply played to the end"));
    assertFalse(log, log.contains("Voice failed") || log.contains("Android's voice reads it"));
  }

  /** Live transcription with this model, and a key the fake takes. */
  private void liveOn(String model) throws Exception {
    prefs.edit().putBoolean(HandsFree.LIVE, true).putString(HandsFree.LIVE_MODEL, model).commit();
    new Vault(context).put(StreamingSpeech.keyName(StreamingSpeech.choice(model)), "fake-key");
  }

  private static int count(JSONArray requests, String kind) throws Exception {
    int n = 0;
    for (int i = 0; i < requests.length(); i++) if (requests.getJSONObject(i).getString("kind").equals(kind)) n++;
    return n;
  }

  /** A turn ending in a send phrase goes as soon as live transcription has it and Jev agrees: no pause. */
  private void sendPhraseSendsAtOnce(String model, String path) throws Exception {
    liveOn(model);
    TestServer.liveTexts("Book a table for Friday. Over.");
    TestServer.turns("over");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    HandsFreeSession s = HandsFreeService.session();
    for (int i = 0; i < 60; i++) s.frame(HandsFreeTestFrames.frame(6000)); // Speech,
    for (int i = 0; i < 25; i++) s.frame(HandsFreeTestFrames.frame(50)); // then half a second of quiet: not yet a pause.
    until(() -> !lastSaid().isEmpty(), "the message sent");
    String tell = lastSaid(), log = HandsFreeService.log(context);
    assertTrue(tell, tell.contains("Book a table for Friday."));
    assertFalse(tell, tell.contains("Over"));
    assertTrue(log, log.contains("live transcription " + StreamingSpeech.choice(model).model()));
    assertTrue(log, log.contains("send phrase: quiet "));
    assertTrue(log, log.contains("ms after the phrase was heard)"));
    JSONArray r = TestServer.requests();
    assertEquals("nothing written down from audio", 0, count(r, "transcribe"));
    assertEquals("Jev asked once, on the send word", 1, count(r, "decide"));
    assertTrue(log, log.contains("Jev on the send phrase in "));
    JSONArray live = TestServer.liveLog();
    assertEquals(path, live.getJSONObject(0).getString("path"));
    android.util.Log.i("HandsFreeTimings", model + ": " + log.replaceAll("(?s).*(send phrase: final text in [^\n]*).*", "$1"));
  }

  @Test
  public void withAssemblyAiTheSendPhraseSendsAtOnce() throws Exception {
    sendPhraseSendsAtOnce("aai-pro", "/v3/ws");
  }

  @Test
  public void withElevenLabsTheSendPhraseSendsAtOnce() throws Exception {
    sendPhraseSendsAtOnce("eleven", "/v1/speech-to-text/realtime");
  }

  @Test
  public void whenLiveTranscriptionDropsMidCallYourWordsAreWrittenDownAndStillGo() throws Exception {
    liveOn("aai-pro");
    TestServer.liveTexts((String) null); // The connection drops as you start.
    TestServer.transcripts("Book a table for Friday. Over.");
    TestServer.turns("over");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    talk();
    until(() -> !lastSaid().isEmpty(), "the message sent");
    assertTrue(lastSaid(), lastSaid().contains("Book a table for Friday."));
    String log = HandsFreeService.log(context);
    assertTrue(log, log.contains("live transcription failed ("));
    assertTrue(log, log.contains("→ Live transcription failed ("));
    assertEquals(1, count(TestServer.requests(), "transcribe"));
  }

  @Test
  public void withoutAKeyLiveTranscriptionIsOffAndSaysWhy() throws Exception {
    prefs.edit().putBoolean(HandsFree.LIVE, true).putInt(HandsFreePanel.X, 40).putInt(HandsFreePanel.Y, 1500).commit();
    device.executeShellCommand("appops set app.driftdictation SYSTEM_ALERT_WINDOW allow");
    TestServer.transcripts("Book a table. Over.");
    context.startActivity(
        new Intent(context, MainActivity.class).putExtra("open", "handsfree").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    assertNotNull(device.wait(Until.findObject(By.text("Start hands-free")), 8000));
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    String off = "Live transcription is off: no AssemblyAI key (Settings → Hands-free)";
    // On the screen, in its own line and as the latest reason; on the call bar, short.
    assertNotNull("the screen's line", device.wait(Until.findObject(By.text(off)), 8000));
    assertNotNull("the reason", device.findObject(By.textContains("  " + off)));
    assertNotNull("the call bar", device.wait(Until.findObject(By.text("Live off · no AssemblyAI key")), 5000));
    assertNotNull("in full for TalkBack", device.findObject(By.desc(off)));
    shot("hf-live-off");
    // The call works as before: written down from the audio.
    talk();
    until(() -> !lastSaid().isEmpty(), "the message sent");
    assertTrue(HandsFreeService.log(context).contains("live transcription on, but no AssemblyAI key: written down from audio"));
    assertTrue(HandsFreeService.log(context).contains("→ " + off));
    assertEquals(0, TestServer.liveLog().length());
    // Still on the screen after the message went.
    assertNotNull(device.wait(Until.findObject(By.text(off)), 5000));
  }

  /** How long after the floor was taken the reply's first sound came out (from the log). */
  private static long firstSoundMs(String log) {
    Matcher m = Pattern.compile("audio started \\([0-9.]+ s\\) after (\\d+) ms").matcher(log);
    assertTrue(log, m.find());
    return Long.parseLong(m.group(1));
  }

  @Test
  public void withTheCallAudioKeptOpenAReplyStartsSooner() throws Exception {
    prefs.edit().putBoolean(HandsFree.OPEN_AUDIO, false).commit();
    String closed = callWithOneReply("The table is booked for Friday at eight.", 15_000, "reply played to the end");
    TestServer.reset();
    prefs.edit().putBoolean(HandsFree.OPEN_AUDIO, true).commit();
    String open = callWithOneReply("The table is booked for Friday at eight.", 15_000, "reply played to the end");
    assertTrue(open, open.contains("audio: kept open for the call"));
    assertFalse(closed, closed.contains("audio: kept open for the call"));
    for (String log : List.of(open, closed)) {
      assertTrue(log, log.contains("reply played to the end"));
      assertFalse(log, log.contains("Android's voice reads it") || log.contains("trying again"));
    }
    long before = firstSoundMs(closed), after = firstSoundMs(open);
    android.util.Log.i("HandsFreeTimings", "first sound: " + before + " ms with a track per reply, " + after + " ms with the call audio open");
    for (String line : open.split("\n"))
      if (line.contains("voice") || line.contains("audio") || line.contains("timing") || line.contains("reading")) android.util.Log.i("HandsFreeTimings", "open: " + line);
    assertTrue(before + " → " + after, after < before);
  }

  @Test
  public void aVoiceThatFailsSaysWhyAndTheReplyIsStillRead() throws Exception {
    for (int i = 0; i < 3; i++) TestServer.script("speech", new JSONObject().put("status", 503).put("message", "No provider available"));
    String log = callWithOneReply("The table is booked for Friday at eight.", 20_000, "reply played to the end");
    assertTrue(log, log.contains("HTTP 503: No provider available"));
    assertTrue(log, log.contains("→ Voice failed (Kokoro: HTTP 503: No provider available): Android's voice reads the reply"));
    assertTrue(log, log.contains("reply played to the end"));
  }

  @Test
  public void theDictationPanelsCallButtonSwitchesToHandsFreeKeepingWhatWasSaid() throws Exception {
    TestServer.transcripts("I was dictating about the trip");
    device.executeShellCommand("appops set app.driftdictation SYSTEM_ALERT_WINDOW allow");
    // The dictation panel somewhere else than the call panel's own place.
    prefs.edit()
        .putString("bubbleMode", "recording")
        .putInt("bubbleX", 140)
        .putInt("bubbleY", 900)
        .putInt(HandsFreePanel.X, 16)
        .putInt(HandsFreePanel.Y, 300)
        .commit();
    DictationService.send(context, DictationService.RECORD);
    long deadline = SystemClock.elapsedRealtime() + 10_000;
    while (!"recording".equals(prefs.getString("state", "")) && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100);
    Thread.sleep(1200);
    UiObject2 call = device.wait(Until.findObject(By.desc("Hands-free call with Ada")), 8000);
    assertNotNull("the 📞 on the dictation panel", call);
    int[] dictationPanel = DictationService.panelPosition();
    call.click();
    until(() -> HandsFreeService.session() != null, "hands-free started from the dictation");
    until(() -> "I was dictating about the trip".equals(HandsFreeService.session().pending()), "the dictation became the first turn");
    // The dictation itself left no note and no saved audio.
    assertFalse(DictationService.audio(context).exists());
    // The call floats: its panel shows the state and End.
    assertNotNull(device.wait(Until.findObject(By.text("Not sent yet")), 5000));
    assertNotNull(device.wait(Until.findObject(By.desc("End hands-free")), 5000));
    // Exactly where the dictation panel was, and its own place stays as it was.
    assertArrayEquals(dictationPanel, HandsFreeService.panelPosition());
    assertEquals(300, prefs.getInt(HandsFreePanel.Y, 0));
  }

  /**
   * With two assistants, each is one round button with its initial (no 📞 of its own): holding
   * Work's while recording starts a call with Work, keeping what was said, its W on the call bar.
   */
  @Test
  public void holdingAnAssistantsButtonWhileRecordingCallsIt() throws Exception {
    connectWork();
    TestServer.transcripts("I was dictating about the deploy");
    device.executeShellCommand("appops set app.driftdictation SYSTEM_ALERT_WINDOW allow");
    prefs.edit().putString("bubbleMode", "recording").commit();
    DictationService.send(context, DictationService.RECORD);
    long deadline = SystemClock.elapsedRealtime() + 10_000;
    while (!"recording".equals(prefs.getString("state", "")) && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100);
    Thread.sleep(1200);
    UiObject2 workButton = device.wait(Until.findObject(By.desc("Send to Work")), 8000);
    assertNotNull("Work's button on the dictation panel", workButton);
    assertEquals("W", workButton.getText());
    assertEquals("A", device.findObject(By.desc("Send to Ada")).getText());
    // One row, as with one assistant: no 📞 buttons.
    assertNull(device.findObject(By.text("📞")));
    assertEquals(workButton.getVisibleBounds().centerY(), device.findObject(By.desc("Stop recording")).getVisibleBounds().centerY());
    workButton.longClick();
    until(() -> HandsFreeService.session() != null, "the call started by holding Work");
    assertEquals(1, HandsFreeService.callWith());
    until(() -> "I was dictating about the deploy".equals(HandsFreeService.session().pending()), "the dictation became the first turn");
    // Nothing went to Work as a note: the tap wasn't taken.
    assertEquals(List.of(), said(work));
    assertNotNull("the call bar's W", device.wait(Until.findObject(By.text("W")), 5000));
    HandsFreeService.send(context, HandsFreeService.END);
    until(() -> HandsFreeService.instance == null, "ended");
  }

  @Test
  public void startedFromHomeTheCallPanelIsWhereItWasLastDragged() throws Exception {
    device.executeShellCommand("appops set app.driftdictation SYSTEM_ALERT_WINDOW allow");
    prefs.edit().putInt(HandsFreePanel.X, 60).putInt(HandsFreePanel.Y, 500).commit();
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.panelPosition() != null, "the call panel");
    assertArrayEquals(new int[] {60, 500}, HandsFreeService.panelPosition());
  }

  @Test
  public void aCallIsOneEntryInAllNotesWithItsMessagesAndCost() throws Exception {
    long now = System.currentTimeMillis();
    try (HistoryStore h = new HistoryStore(context)) {
      for (HistoryEntry old : h.all()) h.delete(old.id()); // Only this call on the list.
      String[] said = {"First message of the call.", "Second message of the call."};
      for (int i = 0; i < 2; i++) {
        HistoryEntry e = HistoryEntry.create(java.util.UUID.randomUUID().toString(), "m", 3);
        e.json
            .put("created", now - 60_000 + i * 20_000)
            .put("text", said[i])
            .put("status", "complete")
            .put("requests", 1)
            .put("handsFree", true)
            .put("route", "chief")
            .put("call", "call-test")
            .put("knownCost", "0.0011");
        h.save(e);
      }
    }
    prefs.edit().putLong("historyRevision", System.nanoTime()).commit();
    context.startActivity(
        new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    UiObject2 all = device.wait(Until.findObject(By.text("All notes")), 8000);
    assertNotNull(all);
    all.click();
    UiObject2 call = device.wait(Until.findObject(By.text("▸ 📞 Call with Ada · 2 messages")), 8000);
    assertNotNull("the call as one entry", call);
    // Its cost: both messages (transcription and voice).
    assertNotNull(device.wait(Until.findObject(By.textContains("$0.0022")), 3000));
    assertNull(device.findObject(By.text("Second message of the call.")));
    call.click();
    assertNotNull("opened, its messages follow", device.wait(Until.findObject(By.text("Second message of the call.")), 3000));
    assertNotNull(device.findObject(By.text("▾ 📞 Call with Ada · 2 messages")));
  }

  @Test
  public void theCallPanelIsCompactAndFitsTheScreenInEveryState() throws Exception {
    device.executeShellCommand("appops set app.driftdictation SYSTEM_ALERT_WINDOW allow");
    // Dragged to the right edge last time: it must still show every button.
    prefs.edit().putInt(HandsFreePanel.X, 5000).putInt(HandsFreePanel.Y, 600).commit();
    TestServer.transcripts("Book the hotel. Over.");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.panelPosition() != null, "the call panel");
    assertNotNull(device.wait(Until.findObject(By.text("Listening")), 5000));
    until(HandsFreeService::panelFits, "every button on screen while listening");
    shot("call-bar-listening");
    talk();
    until(() -> HandsFreeService.session().sent() == 1, "the message sent");
    // Sent, then waiting for the reply: a short label on the bar, the full words for TalkBack;
    // send and hang-up as icons.
    assertNotNull(device.wait(Until.findObject(By.text("Working…")), 8000));
    assertNotNull(device.findObject(By.desc("Waiting for the reply · you can talk")));
    assertNotNull(device.findObject(By.desc("Send now"))); // The paper plane.
    assertNotNull(device.findObject(By.desc("End hands-free")));
    until(HandsFreeService::panelFits, "every button on screen while the assistant works");
    shot("call-bar-working");
  }

  /**
   * With -e shots true only: the hands-free screen listening, with a reason, and with a reply
   * waiting while you talk; and the call bar (for the release QA).
   */
  @Test
  public void screenshotsOfTheLiveStateAndItsReasons() throws Exception {
    Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("shots")));
    device.executeShellCommand("appops set app.driftdictation SYSTEM_ALERT_WINDOW allow");
    prefs.edit().putInt(HandsFreePanel.X, 40).putInt(HandsFreePanel.Y, 1500).commit();
    TestServer.transcripts("Book a table for Friday. Over.", "Also check the train");
    TestServer.turns("over", "unfinished");
    context.startActivity(
        new Intent(context, MainActivity.class).putExtra("open", "handsfree").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    UiObject2 start = device.wait(Until.findObject(By.text("Start hands-free")), 8000);
    assertNotNull(start);
    start.click();
    UiObject2 deny = device.wait(Until.findObject(By.textStartsWith("Don")), 3000);
    if (deny != null) deny.click();
    until(() -> HandsFreeService.session() != null, "hands-free started");
    HandsFreeSession s = HandsFreeService.session();
    for (int i = 0; i < 50; i++) s.frame(HandsFreeTestFrames.frame(50));
    assertNotNull(device.wait(Until.findObject(By.textContains("Listening")), 5000));
    shot("hf-1-listening");
    // Send with nothing said: ignored, and the screen says why.
    device.wait(Until.findObject(By.text("Send now")), 5000).click();
    assertNotNull(device.wait(Until.findObject(By.textContains("Send ignored: nothing heard yet")), 5000));
    shot("hf-2-reason");
    // A message, then a reply arriving while you talk: it waits.
    talk();
    until(() -> s.sent() == 1, "the message sent");
    String request = lastRequest();
    Thread.sleep(3500); // Past Sent ✓.
    for (int i = 0; i < 60; i++) s.frame(HandsFreeTestFrames.frame(6000));
    say(request, "The table is booked for Friday at eight.");
    until(() -> s.held() == 1, "the reply waiting");
    // A pause long enough to end the part, shorter than the reply's 1.5 s: it still waits.
    for (int i = 0; i < 55; i++) s.frame(HandsFreeTestFrames.frame(50));
    until(() -> s.pending().equals("Also check the train"), "your words");
    assertNotNull(device.wait(Until.findObject(By.textContains("Reply waiting")), 5000));
    shot("hf-3-reply-waiting");
    // The call bar over another app.
    device.pressHome();
    Thread.sleep(800);
    assertNotNull(device.wait(Until.findObject(By.desc("End hands-free")), 5000));
    shot("hf-4-call-bar");
  }

  /** With -e shots true: a screenshot on the device, in the app's files/panel. */
  void shot(String name) throws Exception {
    if (!"true".equals(InstrumentationRegistry.getArguments().getString("shots"))) return;
    Thread.sleep(700);
    java.io.File dir = new java.io.File(context.getExternalFilesDir(null), "panel");
    dir.mkdirs();
    device.takeScreenshot(new java.io.File(dir, name + ".png"));
    // Also where it outlives the test's uninstall: adb pull /data/local/tmp/drift-shots.
    device.executeShellCommand("mkdir -p /data/local/tmp/drift-shots");
    device.executeShellCommand("screencap -p /data/local/tmp/drift-shots/" + name + ".png");
  }

  @Test
  public void talkingOverAReplyStopsItAndYourMessageSaysWhatYouHeard() throws Exception {
    // The message; your words over the reply (not done yet); then "over" after them.
    TestServer.transcripts("Book a table for Friday. Over.", "Hold on, book the train instead", "Over.");
    TestServer.turns("over", "unfinished", "over");
    HandsFreeService.send(context, HandsFreeService.START);
    until(() -> HandsFreeService.session() != null, "hands-free started");
    talk();
    until(() -> HandsFreeService.session().sent() == 1, "the message sent");
    String request = lastRequest();
    say(request, "The flight leaves at nine in the morning from gate twelve, and the train costs about forty euros.");
    HandsFreeSession s = HandsFreeService.session();
    until(s::audioPlaying, "the reply playing");
    // With the call audio open it starts at once: the reply's sound (CUE_MS) has to be over first.
    Thread.sleep(HandsFreeSession.CUE_MS + 100);
    // What's left of its echo, then you over it: the reply stops, and what you said is your turn.
    for (int i = 0; i < 50; i++) s.frame(HandsFreeTestFrames.frame(300));
    assertTrue("its echo doesn't stop it", s.audioPlaying());
    for (int i = 0; i < 20; i++) s.frame(HandsFreeTestFrames.frame(8000));
    assertEquals("stopped at once", HandsFreeSession.State.LISTENING, s.state());
    for (int i = 0; i < 75; i++) s.frame(HandsFreeTestFrames.frame(50));
    until(() -> s.pending().equals("Hold on, book the train instead"), "your interruption, your turn");
    assertTrue(HandsFreeService.log(context).contains("barge-in: speech 300 ms → stopped"));
    // The rest of the reply is dropped: your next message says how far you heard it.
    talk();
    long deadline = SystemClock.elapsedRealtime() + 20_000;
    while (SystemClock.elapsedRealtime() < deadline && HandsFreeService.session().sent() < 2) Thread.sleep(100);
    assertEquals(HandsFreeService.log(context), 2, HandsFreeService.session().sent());
    String tell = lastSaid();
    assertTrue(tell, tell.contains("Hold on, book the train instead"));
    assertEquals("how far it was heard", 1, said(link).get(1).getJSONArray("missed").length());
    Thread.sleep(3000);
    assertEquals("never played again", 1, count(HandsFreeService.log(context), "floor: the assistant, reading " + request));
  }

  /** What was sent to the voice model, oldest first. */
  List<String> spoken() throws Exception {
    List<String> out = new java.util.ArrayList<>();
    JSONArray all = TestServer.requests();
    for (int i = 0; i < all.length(); i++)
      if (all.getJSONObject(i).getString("kind").equals("speech")) out.add(all.getJSONObject(i).getJSONObject("body").getString("input"));
    return out;
  }

}
