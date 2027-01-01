package app.driftdictation;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.os.Looper;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.locks.LockSupport;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAudioRecord;

/**
 * Nothing that was said is lost (docs/PRINCIPLES.md, 15), and only you end a recording (14): the
 * app's own code from the microphone to the database, with made-up services that don't answer, a
 * full disk, a microphone that fails, and the app killed. docs/DEVELOPMENT.md says how to run it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = UpgradeTest.Phone.class)
public class LostTest {
  static final String FROM_SOUND = "written down from the sound";

  Context app;
  SharedPreferences prefs;
  ChatHub hub;
  ChatService service;
  DictationService writer;
  SpeechLineTest.Server live;
  ServerSocket models;
  /** How long the sound was that the model got, and what the assistant was asked. */
  final List<Integer> sounds = new CopyOnWriteArrayList<>();
  final List<String> asked = new CopyOnWriteArrayList<>();
  volatile boolean modelsAway;
  volatile String says = FROM_SOUND;
  volatile long slow;
  volatile boolean holdSound; // The model that writes down takes until this is over.
  /** Android's error instead of sound, 0 none. */
  volatile int micError;
  volatile boolean quiet;
  /** Samples read so far: Robolectric makes a new source for every read. */
  volatile int read;
  private static final java.nio.ByteBuffer VOICE = java.nio.ByteBuffer.wrap(MadeVoice.voice(4)).order(java.nio.ByteOrder.LITTLE_ENDIAN);

  @Before
  public void start() throws Exception {
    Assume.assumeTrue(BuildConfig.SONIOX_URL.startsWith("ws://127.0.0.1") && BuildConfig.OPENROUTER_URL.startsWith("http://127.0.0.1"));
    app = RuntimeEnvironment.getApplication();
    prefs = app.getSharedPreferences("settings", 0);
    prefs.edit().putBoolean("onboarded", true).putBoolean("askedNotifications", true).putString("talkMine", "en").putString("talkService", TalkAccess.SONIOX).putString("fallbackModel", "none").commit();
    new Vault(app).put(OpenRouter.KEY, "sk-or-v1-made-up");
    new Vault(app).put(TalkAccess.SONIOX_KEY, "made-up");
    Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS);
    org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true);
    live = new SpeechLineTest.Server(URI.create(BuildConfig.SONIOX_URL).getPort());
    models = new ServerSocket(URI.create(BuildConfig.OPENROUTER_URL).getPort());
    ServerSocket at = models;
    Thread t = new Thread(() -> {
      while (!at.isClosed())
        try {
          Socket c = at.accept();
          new Thread(() -> answer(c)).start();
        } catch (IOException closed) {
          /* The test is over. */
        }
    });
    t.setDaemon(true);
    t.start();
    ShadowAudioRecord.setSourceProvider(r -> new ShadowAudioRecord.AudioRecordSource() {
      long due = System.nanoTime();

      public int readInShortArray(short[] b, int from, int size, boolean blocking) {
        due += size * 1_000_000_000L / 16000;
        if (due > System.nanoTime()) LockSupport.parkNanos(due - System.nanoTime());
        if (micError != 0) return micError;
        for (int i = 0; i < size; i++, read++) b[from + i] = (short) (quiet ? read / 40 % 2 == 0 ? 20 : -20 : VOICE.getShort(2 * (read % (VOICE.capacity() / 2))));
        return size;
      }
    });
    set("SAVE_AGAIN_MS", 1000L);
    restart();
  }

  /** OpenRouter: one request per connection. */
  private void answer(Socket c) {
    try (c) {
      InputStream in = c.getInputStream();
      StringBuilder head = new StringBuilder();
      while (head.indexOf("\r\n\r\n") < 0) {
        int b = in.read();
        if (b < 0) return;
        head.append((char) b);
      }
      String h = head.toString();
      java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
      if (h.toLowerCase(java.util.Locale.ROOT).contains("transfer-encoding: chunked"))
        while (true) {
          StringBuilder n = new StringBuilder();
          while (n.indexOf("\r\n") < 0) n.append((char) in.read());
          int size = Integer.parseInt(n.toString().trim(), 16);
          body.write(in.readNBytes(size));
          in.readNBytes(2);
          if (size == 0) break;
        }
      else {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)content-length: (\\d+)").matcher(h);
        if (m.find()) body.write(in.readNBytes(Integer.parseInt(m.group(1))));
      }
      String out = "{}";
      if (h.contains("/audio/transcriptions")) {
        for (int i = 0; holdSound && i < 200; i++) LockSupport.parkNanos(100_000_000);
        if (!modelsAway) sounds.add(body.size());
        out = "{\"text\":\"" + says + "\",\"usage\":{\"cost\":0.001}}";
      } else if (h.contains("/chat/completions")) {
        asked.add(body.toString(StandardCharsets.UTF_8));
        LockSupport.parkNanos(slow * 1_000_000);
        out = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"Done.\"}}],\"usage\":{\"cost\":0.001}}";
      }
      byte[] b = out.getBytes(StandardCharsets.UTF_8);
      c.getOutputStream().write(("HTTP/1.1 " + (modelsAway ? "400 No" : "200 OK") + "\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      c.getOutputStream().write(b);
      c.getOutputStream().flush();
    } catch (IOException gone) {
      /* The app gave up. */
    }
  }

  private final long steady = SpeechLine.STEADY_MS;

  @After
  public void end() throws Exception {
    SpeechLine.STEADY_MS = steady;
    if (live == null) return;
    full(null);
    kill();
    live.close();
    if (models != null) models.close();
  }

  /** Lowered where this version has it. */
  static void set(String name, long ms) throws Exception {
    try {
      Field f = ChatHub.class.getDeclaredField(name);
      f.setAccessible(true);
      f.set(null, ms);
    } catch (NoSuchFieldException before) {
      /* The version before doesn't try again. */
    }
  }

  /** Android kills the app: nothing of it runs any more, what is on the disk stays. */
  void kill() throws Exception {
    for (String name : new String[] {"line", "sends", "work"}) {
      Field f = ChatHub.class.getDeclaredField(name);
      f.setAccessible(true);
      ((ExecutorService) f.get(hub)).shutdownNow();
    }
    ChatHub.Recording r = hub.now;
    if (r != null) {
      Field h = ChatSession.class.getDeclaredField("hearing");
      h.setAccessible(true);
      ((Hearing) h.get(r.session)).close();
    }
    hub.now = null;
    Field s = ChatService.class.getDeclaredField("instance");
    s.setAccessible(true);
    s.set(null, null);
    if (service != null) {
      java.lang.reflect.Method close = ChatService.class.getDeclaredMethod("closeAudio");
      close.setAccessible(true);
      close.invoke(service);
    }
    service = null;
    if (writer != null) writer.onDestroy();
    writer = null;
    DictationService.JOBS.clear();
  }

  void restart() throws Exception {
    Field f = ChatHub.class.getDeclaredField("instance");
    f.setAccessible(true);
    f.set(null, null);
    hub = ChatHub.get(app);
  }

  /** The disk is full for these notes (SQL about NEW), null: there's room again. */
  void full(String when) {
    try (SQLiteDatabase db = SQLiteDatabase.openDatabase(app.getDatabasePath("history.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
      db.execSQL("DROP TRIGGER IF EXISTS disk");
      if (when != null) db.execSQL("CREATE TRIGGER disk BEFORE INSERT ON history WHEN " + when + " BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END");
    }
  }

  void sql(String s, Object... args) {
    try (SQLiteDatabase db = SQLiteDatabase.openDatabase(app.getDatabasePath("history.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
      db.execSQL(s, args);
    }
  }

  void pump(long ms) {
    long end = System.nanoTime() + ms * 1_000_000, last = System.nanoTime();
    do {
      LockSupport.parkNanos(8_000_000);
      long now = System.nanoTime();
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofNanos(now - last));
      last = now;
      Intent i;
      while ((i = Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService()) != null) {
        String c = i.getComponent() == null ? "" : i.getComponent().getClassName();
        if (c.endsWith(".DictationService")) {
          if (writer == null) writer = Robolectric.buildService(DictationService.class, i).create().get();
          writer.onStartCommand(i, 0, 1);
        }
      }
    } while (System.nanoTime() < end);
  }

  interface Is {
    boolean so() throws Exception;
  }

  void until(String what, long ms, Is is) throws Exception {
    long end = System.nanoTime() + ms * 1_000_000;
    while (!is.so()) {
      if (System.nanoTime() > end) fail(what + "; the chat: " + (hub.shown.isEmpty() ? "none shown" : told(hub.shown)));
      pump(30);
    }
  }

  String text(String id) {
    ChatHub.Shown s = hub.of(id);
    return s == null ? "" : Chat.said(s.chat().items, hub::name, false);
  }

  String told(String id) {
    ChatHub.Shown s = hub.of(id);
    if (s == null) return "gone";
    StringBuilder b = new StringBuilder(s.problem() + " ");
    for (Chat.Item i : s.chat().items) b.append(i.who).append(' ').append(i.part).append(' ').append(i.from).append('-').append(i.to).append(" \"").append(i.text).append("\" ").append(i.why).append("; ");
    HistoryEntry e = DictationService.load(app, id);
    return b + (e == null ? "" : e.json.optString("status")) + " files " + files(id);
  }

  List<String> files(String id) {
    return ChatHub.files(app).stream().map(File::getName).filter(n -> n.startsWith(id)).sorted().toList();
  }

  String status(String id) {
    HistoryEntry e = DictationService.load(app, id);
    return e == null ? "" : e.json.optString("status");
  }

  static String token(String text, boolean fin, long start, long end) {
    return "{\"text\":\"" + text + "\",\"speaker\":\"1\",\"language\":\"en\",\"is_final\":" + fin + ",\"start_ms\":" + start + ",\"end_ms\":" + end + "}";
  }

  /** Starts recording; returns its ID. */
  String begin(int assistant, String goOn) throws Exception {
    Intent i = new Intent(app, ChatService.class).setAction(ChatService.START).putExtra("assistant", assistant).putExtra("goOn", goOn);
    if (service == null) service = Robolectric.buildService(ChatService.class, i).create().get();
    int before = live.connections.size();
    service.onStartCommand(i, 0, 1);
    until("it records", 3000, () -> hub.now != null && hub.now.ms() > 300);
    live.connection(before + 1);
    pump(300);
    return hub.now.id;
  }

  SpeechLineTest.Got ear() {
    return live.connections.get(live.connections.size() - 1);
  }

  /** A finished sentence, and words that aren't finished. */
  void say(String sentence, String more) throws Exception {
    pump(900);
    ear().say("{\"tokens\":[" + token(sentence, true, 100, 600) + ",{\"text\":\"<end>\",\"is_final\":true}]}");
    if (!more.isEmpty()) ear().say("{\"tokens\":[" + token(more, false, 700, 900) + "]}");
    until("heard", 3000, () -> hub.now.session.view().chat().anyWords() && (more.isEmpty() || hub.now.session.view().live() != null));
    pump(900);
  }

  void over() throws Exception {
    until("the recording is over", 9000, () -> hub.now == null);
  }

  // ------------------------------------------------------------------ the last words

  @Test
  public void theServiceDoesntAnswerAfterStop() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this is the important part");
    hub.stop("");
    over();
    until("the last words, from the sound", 6000, () -> text(id).matches("(?s)This is finished\\..*" + FROM_SOUND + ".*"));
    assertEquals("written down once", 1, sounds.size());
    until("its sound is kept, and the recording's own file goes", 3000, () -> new AudioArchive(app).get(id) != null && files(id).isEmpty());
  }

  @Test
  public void theConnectionBreaksRightAfterStop() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this is the important part");
    int before = ear().texts.size();
    hub.stop("");
    until("asked for its last words", 3000, () -> ear().texts.size() > before);
    ear().socket.close();
    over();
    until("the last words, from the sound", 6000, () -> text(id).contains(FROM_SOUND));
  }

  @Test
  public void nothingIsWrittenDownTwiceWhenTheServiceAnswers() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this");
    int before = ear().texts.size();
    hub.stop("");
    until("asked for its last words", 3000, () -> ear().texts.size() > before);
    ear().say("{\"tokens\":[" + token("and this too.", true, 700, 1400) + "]}");
    ear().say("{\"tokens\":[],\"finished\":true}");
    over();
    pump(500);
    assertEquals("This is finished. and this too.", text(id));
    assertEquals(0, sounds.size());
  }

  /** ✕ while it records: kept for nobody, with its last words. */
  @Test
  public void theWindowIsClosed() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this is the important part");
    hub.close(id);
    over();
    until("the last words, from the sound", 6000, () -> text(id).contains(FROM_SOUND));
  }

  @Test
  public void theAssistantGetsTheLastWordsToo() throws Exception {
    String id = begin(Chat.BUILT_IN, "");
    say("This is finished.", "and this is the important part");
    hub.stop("");
    over();
    until("asked", 9000, () -> !asked.isEmpty());
    pump(300);
    assertEquals(1, asked.size());
    assertTrue(asked.get(0), asked.get(0).contains("This is finished.") && asked.get(0).contains(FROM_SOUND));
  }

  /** No model either: the stretch stays marked, its sound stays, and it's written down once that works. */
  @Test
  public void theModelIsAwayToo() throws Exception {
    modelsAway = true;
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this is the important part");
    hub.stop("");
    over();
    pump(1500);
    assertEquals(List.of(id + ".0.pcm"), files(id));
    modelsAway = false;
    ChatHub.networkChanged();
    until("written down now", 9000, () -> text(id).contains(FROM_SOUND));
  }

  /** A recording that couldn't be written down, days ago, as it lies there. */
  String left(long ago) throws Exception {
    String id = java.util.UUID.randomUUID().toString();
    long at = System.currentTimeMillis() - ago;
    HistoryEntry e = HistoryEntry.create(id, Profile.DEFAULT_MODEL, 2);
    e.json.put("status", "needs attention").put("created", at).put("chat", new Chat().json());
    NoteFlow.wantSent(e.json, 0, at);
    NoteFlow.speechFailed(e.json, "No connection.", at);
    try (HistoryStore h = new HistoryStore(app)) {
      h.save(e);
    }
    byte[] pcm = new byte[64_000];
    for (int i = 0; i < pcm.length; i += 2) pcm[i + 1] = (byte) (i / 80 % 2 == 0 ? 16 : -16);
    DictationService.recordings(app).mkdirs();
    Files.write(DictationService.recording(app, id).toPath(), pcm);
    return id;
  }

  /** It's written down once that works, without a tap, and goes to nobody by itself. */
  @Test
  public void whatFailedLongAgoIsWrittenDownByItself() throws Exception {
    String first = left(36L * 86_400_000), second = left(5L * 86_400_000);
    ChatHub.networkChanged();
    until("both are written down", 15000, () -> status(first).equals("complete") && status(second).equals("complete"));
    HistoryEntry e = DictationService.load(app, first);
    assertEquals(FROM_SOUND, e.text());
    assertTrue(e.json.toString(), e.json.toString().contains("tried again by itself"));
    assertFalse(e.json.toString(), e.json.toString().contains("the app was stopped"));
    assertEquals(NoteFlow.Delivery.NEEDS_OK, NoteFlow.delivery(e.json, System.currentTimeMillis()));
    assertEquals(List.of(), DictationService.unfinished(app));
  }

  /** The app was stopped in the middle of such a try: it's tried again by itself all the same, once it's time. */
  @Test
  public void aTryThatWasCutOffGoesOnLater() throws Exception {
    String id = left(5L * 86_400_000);
    DictationService.update(app, id, e -> {
      NoteFlow.speechBegins(e.json);
      e.json.put("status", "pending");
    });
    assertEquals(List.of(id), DictationService.markOrphans(app));
    HistoryEntry cut = DictationService.load(app, id);
    assertEquals("No connection.", cut.json.optString("transcribeFailed"));
    ChatHub.networkChanged();
    pump(4000);
    assertEquals("not before its time", "needs attention", status(id));
    DictationService.update(app, id, e -> e.json.put("speechLastTry", 1));
    ChatHub.networkChanged();
    until("written down", 9000, () -> status(id).equals("complete"));
  }

  /** It still doesn't work: the sound stays, and it waits longer. */
  @Test
  public void itStillFailsAndTheSoundStays() throws Exception {
    modelsAway = true;
    String id = left(5L * 86_400_000);
    ChatHub.networkChanged();
    until("tried", 15000, () -> DictationService.load(app, id).json.optInt("speechTries") == 2 && !DictationService.transcribing(id));
    HistoryEntry e = DictationService.load(app, id);
    assertEquals("needs attention", e.json.optString("status"));
    assertTrue(e.json.optString("transcribeFailed"), e.json.optString("transcribeFailed").contains("Soniox"));
    assertTrue(DictationService.recording(app, id).exists());
    assertTrue(NoteFlow.againAt(e.json) > System.currentTimeMillis() + 60_000);
  }

  // ------------------------------------------------------------------ it can't be saved

  @Test
  public void theDiskIsFullAsItEnds() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("Kept on a full disk.", "");
    pump(2300);
    full("1");
    say("Said after the last save.", "");
    hub.stop("");
    over();
    ChatHub.networkChanged(); // Looks after every recording's sound.
    pump(3800);
    assertEquals("its sound stays", List.of(id + ".0.pcm"), files(id));
    assertTrue("what was said is on the screen: " + told(id), text(id).contains("Said after the last save."));
    assertFalse("it says so", hub.of(id).problem().isEmpty());
    full(null);
    until("saved", 5000, () -> status(id).equals("complete"));
    until("all of it", 5000, () -> text(id).contains("Kept on a full disk.") && text(id).contains("Said after the last save."));
    until("its sound is kept", 5000, () -> new AudioArchive(app).get(id) != null);
    assertEquals("", hub.of(id).problem());
  }

  @Test
  public void theDiskIsFullAndTheAssistantGetsItLater() throws Exception {
    String id = begin(Chat.BUILT_IN, "");
    say("For the assistant.", "");
    pump(2300);
    full("1");
    hub.stop("");
    over();
    pump(500);
    full(null);
    until("asked once it's saved", 8000, () -> !asked.isEmpty());
    pump(500);
    assertEquals(1, asked.size());
    assertTrue(asked.get(0).contains("For the assistant."));
  }

  @Test
  public void theDiskIsFullAndTheAppIsKilled() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("Kept on a full disk.", "");
    pump(2300);
    full("1");
    say("Said after the last save.", "");
    hub.stop("");
    over();
    kill();
    restart();
    hub.recover(); // Still full.
    pump(4000);
    assertEquals("its sound stays", List.of(id + ".0.pcm"), files(id));
    full(null);
    until("the rest is written down from the sound", 9000, () -> text(id).contains("Kept on a full disk.") && text(id).contains(FROM_SOUND));
    until("complete", 3000, () -> status(id).equals("complete"));
  }

  /** Nothing was written down live, and the note can't be saved at the end: the model gets it later. */
  @Test
  public void theDiskIsFullAndNothingWasHeardLive() throws Exception {
    String id = begin(Chat.NOBODY, "");
    pump(2500);
    full("1");
    hub.stop("");
    over();
    ChatHub.networkChanged();
    pump(3800);
    assertEquals("its sound stays", List.of(id + ".0.pcm"), files(id));
    full(null);
    until("written down", 9000, () -> text(id).contains(FROM_SOUND));
  }

  /** The model's text is in the note, but the chat couldn't take it over. */
  @Test
  public void theTextIsThereAndTheChatCantBeSaved() throws Exception {
    String id = begin(Chat.NOBODY, "");
    pump(1500);
    full("NEW.payload LIKE '%\"status\":\"complete\"%' AND NEW.payload LIKE '%\"who\":\"ME\"%'");
    hub.stop("");
    over();
    until("the model wrote it", 9000, () -> status(id).equals("complete"));
    pump(300);
    hub.edit(id, 99, ""); // Anything that saves the chat meanwhile.
    pump(200);
    kill();
    full(null);
    restart();
    hub.recover();
    until("its text is in the chat", 5000, () -> text(id).contains(FROM_SOUND));
  }

  @Test
  public void itsNoteCantBeRead() throws Exception {
    modelsAway = true;
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this is the important part");
    hub.stop("");
    over();
    pump(1000);
    sql("UPDATE history SET payload='{broken' WHERE id=?", id);
    ChatHub.networkChanged();
    pump(3800);
    assertEquals("its sound stays", List.of(id + ".0.pcm"), files(id));
    kill();
    restart();
    hub.recover();
    pump(1000);
    assertEquals("also at the next start", List.of(id + ".0.pcm"), files(id));
  }

  // ------------------------------------------------------------------ the app is killed

  @Test
  public void killedWhileItRecords() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this is the important part");
    pump(1500);
    kill();
    restart();
    hub.recover();
    until("the rest from the sound", 6000, () -> text(id).matches("(?s)This is finished\\..*" + FROM_SOUND + ".*"));
    until("complete", 3000, () -> status(id).equals("complete") && files(id).isEmpty());
  }

  /** Gone on in a recording of which a stretch still waits: both have their sound. */
  @Test
  public void killedAfterGoingOnWithAStretchStillWaiting() throws Exception {
    modelsAway = true;
    String id = begin(Chat.NOBODY, "");
    say("The first part.", "with an end that waits");
    hub.stop("");
    over();
    pump(1000);
    assertEquals(List.of(id + ".0.pcm"), files(id));
    begin(Chat.NOBODY, id);
    // Longer than the first. By the sound, not the clock: on a slow server the made-up microphone falls behind.
    until("enough sound", 20000, () -> hub.now.ms() > 4500);
    long heard = new File(ChatHub.folder(app), id + ".1.pcm").length() / LiveSpeech.BYTES_PER_MS;
    assertTrue("it is on the disk: " + heard, heard > 4000);
    kill();
    restart();
    hub.recover();
    pump(1500);
    assertEquals(List.of(id + ".0.pcm", id + ".1.pcm"), files(id));
    long[] longest = {0};
    for (Chat.Item i : hub.of(id).chat().items) if (i.who == Chat.Who.GAP && i.part == 1) longest[0] = Math.max(longest[0], i.to - i.from);
    assertTrue("all of the second part waits: " + told(id), longest[0] >= heard);
    modelsAway = false;
    ChatHub.networkChanged();
    until("both written down", 9000, () -> text(id).split(FROM_SOUND, -1).length == 3 && files(id).isEmpty());
  }

  /** Between saving the note and moving its sound to where it's written down from. */
  @Test
  public void killedAsTheSoundIsMoved() throws Exception {
    modelsAway = true;
    String id = begin(Chat.NOBODY, "");
    pump(1500);
    hub.stop("");
    over();
    pump(500);
    kill();
    File waits = DictationService.recording(app, id);
    assertTrue(waits.exists());
    Files.move(waits.toPath(), new File(ChatHub.folder(app), id + ".0.pcm").toPath());
    DictationService.update(app, id, e -> e.json.put("status", "pending"));
    modelsAway = false;
    restart();
    hub.recover();
    until("written down", 9000, () -> text(id).contains(FROM_SOUND));
  }

  // ------------------------------------------------------------------ the microphone

  /** Another app has it, or Android's sound broke: it goes on, says that nothing is heard, and tries until it's back. */
  @Test
  public void theMicrophoneFails() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("Before it failed.", "");
    micError = -6;
    pump(4000);
    assertNotNull("only you end a recording", hub.now);
    assertFalse("stopped", hub.now.stopped);
    assertFalse("it says that nothing is heard", hub.of(id).problem().isEmpty());
    long before = hub.now.ms();
    micError = 0;
    until("sound again", 20000, () -> hub.now.ms() > before + 500); // Tried every 2 s; a busy server took more than 5.
    until("nothing is wrong any more", 3000, () -> hub.of(id).problem().isEmpty());
    micError = -6;
    pump(1500);
    hub.stop("");
    over();
    until("kept", 5000, () -> status(id).equals("complete") && text(id).startsWith("Before it failed."));
  }

  // ------------------------------------------------------------------ found by a reviewer

  List<String> notes() {
    List<String> l = new java.util.ArrayList<>();
    for (android.service.notification.StatusBarNotification n : app.getSystemService(android.app.NotificationManager.class).getActiveNotifications()) l.add(n.getNotification().extras.getCharSequence("android.title") + ": " + n.getNotification().extras.getCharSequence("android.text"));
    return l;
  }

  @Test
  public void givenToAnAssistantWhileItIsntSaved() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("Kept on a full disk.", "");
    pump(2300);
    full("1");
    hub.stop("");
    over();
    pump(300);
    hub.give(id, Chat.BUILT_IN);
    pump(1500);
    full(null);
    until("saved", 5000, () -> status(id).equals("complete"));
    pump(3000);
    assertEquals("the tap reached the assistant", 1, asked.size());
  }

  @Test
  public void theDiskIsFullWhileItIsWrittenDown() throws Exception {
    String id = begin(Chat.NOBODY, "");
    pump(1500);
    hub.stop("");
    long end = System.nanoTime() + 9_000_000_000L;
    while (!status(id).equals("pending") && System.nanoTime() < end) Thread.sleep(5); // Its writing down starts on the main thread, after this.
    assertEquals("pending", status(id));
    full("1");
    pump(3000);
    full(null);
    pump(8000);
    assertTrue("written down, or it says that it isn't", text(id).contains(FROM_SOUND) || !hub.of(id).writing());
  }

  @Test
  public void endedByItselfAndNotSaved() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("Kept on a full disk.", "");
    pump(2300);
    full("1");
    hub.stop("The storage is full.");
    over();
    pump(300);
    full(null);
    until("saved", 5000, () -> status(id).equals("complete"));
    pump(500);
    assertTrue(notes().toString(), notes().toString().contains("ended by itself"));
  }

  @Test
  public void noSpeechAndNoRoomForTheSound() throws Exception {
    says = "";
    String id = begin(Chat.NOBODY, "");
    pump(1500);
    File block = new File(new File(app.getNoBackupFilesDir(), "recordings"), "x.tmp");
    new File(block, "in").mkdirs(); // Copying into the archive fails.
    hub.stop("");
    over();
    until("no speech", 9000, () -> status(id).equals("no speech"));
    pump(500);
    assertTrue("its sound is somewhere: " + told(id), DictationService.recording(app, id).exists() || !files(id).isEmpty() || new File(new File(app.getNoBackupFilesDir(), "recordings"), id + ".pcm").exists());
  }

  @Test
  public void goingOnWaitsForTheSoundThatCouldntBeMoved() throws Exception {
    String id = begin(Chat.NOBODY, "");
    pump(1500);
    File dir = DictationService.recordings(app);
    File[] in = dir.listFiles();
    if (in != null) for (File f : in) f.delete();
    dir.delete();
    assertTrue(dir.createNewFile());
    hub.stop("");
    over();
    pump(200);
    assertThrows("a new part would take its place", IOException.class, () -> hub.start(Chat.NOBODY, id));
    assertNull(hub.now);
    dir.delete();
    until("the first part", 9000, () -> text(id).contains(FROM_SOUND) && status(id).equals("complete"));
    begin(Chat.NOBODY, id);
    say("The second part.", "");
    hub.stop("");
    over();
    until("both", 5000, () -> text(id).matches("(?s).*" + FROM_SOUND + ".*The second part\\..*"));
  }

  @Test
  public void twoBreaksInASentence() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this is the important part");
    pump(5000);
    int n = live.connections.size();
    ear().socket.close();
    live.connection(n + 1);
    pump(400);
    ear().socket.close();
    live.connection(n + 2);
    pump(1000);
    long all = hub.now.ms();
    ear().say("{\"tokens\":[" + token("The end.", true, 2500, 3000) + ",{\"text\":\"<end>\",\"is_final\":true}],\"final_audio_proc_ms\":3000}");
    pump(300);
    int before = ear().texts.size();
    hub.stop("");
    until("asked", 3000, () -> ear().texts.size() > before);
    ear().say("{\"tokens\":[],\"finished\":true}");
    over();
    pump(2500);
    assertTrue("the last connection hears all of it again, or the model writes it: " + ear().pieces.size() + " of " + all / 100 + ", " + told(id), sounds.size() > 0 || ear().pieces.size() * 100 >= all - 1200);
  }

  @Test
  public void anAnswerWhileItIsntSaved() throws Exception {
    slow = 4000;
    String id = begin(Chat.BUILT_IN, "");
    say("For the assistant.", "");
    pump(2300);
    hub.now.session.send();
    until("asked", 5000, () -> !asked.isEmpty());
    pump(200);
    full("1");
    hub.stop("");
    over();
    pump(4500);
    full(null);
    until("saved", 6000, () -> status(id).equals("complete"));
    pump(1000);
    StringBuilder b = new StringBuilder();
    for (Chat.Item i : hub.of(id).chat().items) b.append(i.who + " '" + i.text + "' " + i.sent + "; ");
    assertTrue(b.toString(), b.toString().contains("Done."));
  }

  @Test
  public void editedWhileItIsntSaved() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("Kept on a full disk.", "");
    pump(2300);
    full("1");
    hub.stop("");
    over();
    hub.edit(id, hub.of(id).chat().items.get(0).id, "Corrected by hand.");
    pump(300);
    full(null);
    until("saved", 5000, () -> status(id).equals("complete"));
    pump(500);
    assertTrue(told(id), text(id).contains("Corrected"));
  }

  @Test
  public void theMicrophoneIsAwayAndThatIsTold() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("Before it failed.", "");
    micError = -6;
    pump(4000);
    assertTrue(notes().toString(), notes().toString().matches("(?s).*(icrophone|recorded|ended by itself).*"));
  }

  @Test
  public void givenLongBeforeItWasSaved() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("Kept on a full disk.", "");
    pump(2300);
    full("1");
    hub.stop("");
    over();
    hub.give(id, Chat.BUILT_IN);
    pump(300);
    Field f = ChatHub.class.getDeclaredField("unsaved");
    f.setAccessible(true);
    Object end = ((Map<?, ?>) f.get(hub)).get(id);
    for (Field g : end.getClass().getDeclaredFields()) { // As if all of it had been an hour ago.
      g.setAccessible(true);
      if (g.getType() == long.class && !java.lang.reflect.Modifier.isStatic(g.getModifiers())) g.setLong(end, g.getLong(end) - 3_600_000);
    }
    full(null);
    until("saved", 5000, () -> status(id).equals("complete"));
    pump(3000);
    assertEquals("nothing old goes by itself", 0, asked.size());
  }

  @Test
  public void givenBeforeItWasSavedWithItsLastWords() throws Exception {
    String id = begin(Chat.NOBODY, "");
    say("This is finished.", "and this is the important part");
    pump(2300);
    full("1");
    hub.stop("");
    over();
    hub.give(id, Chat.BUILT_IN);
    pump(300);
    full(null);
    until("asked", 9000, () -> !asked.isEmpty());
    pump(2500);
    assertEquals(1, asked.size());
    assertTrue(asked.get(0), asked.get(0).contains("This is finished.") && asked.get(0).contains(FROM_SOUND));
    assertEquals(2, text(id).split(FROM_SOUND, -1).length);
  }

  @Test
  public void anAnswerOfALinkedAssistantWhileItIsntSaved() throws Exception {
    String id = begin(Chat.BUILT_IN, "");
    say("For the assistant.", "");
    pump(2300);
    hub.now.session.send();
    until("asked", 5000, () -> !asked.isEmpty());
    pump(300);
    full("1");
    hub.stop("");
    over();
    boolean kept = hub.came(0, 7, id + "-1", "", "The answer from the link.", false, "", true); // As Link.say does, which can't refuse it.
    full(null);
    until("saved", 5000, () -> status(id).equals("complete"));
    pump(500);
    StringBuilder b = new StringBuilder();
    for (Chat.Item i : hub.of(id).chat().items) b.append(i.who + " '" + i.text + "' " + i.sent + "; ");
    assertTrue("kept " + kept + ": " + b, b.toString().contains("The answer from the link."));
  }

  // ------------------------------------------------------------------ written down in pieces

  /** Starts recording with MAI at pauses, into silence. */
  String inPieces() throws Exception {
    prefs.edit().putString("talkService", TalkAccess.PIECES).commit();
    quiet = true;
    Intent i = new Intent(app, ChatService.class).setAction(ChatService.START).putExtra("assistant", Chat.NOBODY).putExtra("goOn", "");
    service = Robolectric.buildService(ChatService.class, i).create().get();
    service.onStartCommand(i, 0, 1);
    until("it writes", 5000, () -> hub.now != null && hub.now.session.view().line() == SpeechLine.State.OPEN);
    pump(1000);
    return hub.now.id;
  }

  void speak(long ms) {
    quiet = false;
    pump(ms);
    quiet = true;
  }

  @Test
  public void inPiecesTheWordsComeAtThePauseAndTheLastOnesAfterStop() throws Exception {
    says = "In pieces.";
    String id = inPieces();
    speak(1500);
    until("the words, while it goes on", 3000, () -> hub.now.session.view().live() != null);
    assertEquals("In pieces.", hub.now.session.view().live().text());
    assertEquals("no live service was asked", 0, live.connections.size());
    says = "In pieces, and the rest.";
    speak(1200);
    hub.stop("");
    over();
    assertTrue(told(id), text(id).contains("In pieces, and the rest."));
    assertEquals(told(id), 1, hub.of(id).chat().items.size());
    assertTrue(DictationService.load(app, id).liveCost(TalkAccess.PIECES).signum() > 0);
  }

  @Test
  public void inPiecesRefusedAnotherServiceTakesOverWithTheSoundSoFar() throws Exception {
    modelsAway = true;
    inPieces();
    speak(1500);
    live.connection(1);
    until("the sound so far", 3000, () -> ear().pieces.size() >= 15);
    until("it says who writes", 3000, () -> hub.of(hub.now.id).instead().contains("Soniox"));
    hub.stop("");
    over();
  }

  @Test
  public void withThePhonesSoundAServiceThatTellsVoicesWritesInsteadOfPieces() throws Exception {
    inPieces();
    assertEquals(0, live.connections.size());
    hub.now.session.phone(true);
    live.connection(1);
    pump(200);
    assertEquals("as it was set: nothing is wrong", "", hub.of(hub.now.id).instead());
    hub.now.session.phone(false);
    pump(500);
    speak(1500);
    until("in pieces again", 3000, () -> hub.now.session.view().live() != null && hub.now.session.view().live().text().equals(says));
    hub.stop("");
    over();
  }

  // ------------------------------------------------------------------ the recording of the screen

  FakeLink link;

  /** Ada, who takes recordings of the screen. */
  void ada() throws Exception {
    link = new FakeLink();
    link.accepts.put("recording");
    Throwable[] no = {null};
    Thread t = new Thread(() -> {
      try {
        Link.connect(app, 0, link.link());
      } catch (Throwable ex) {
        no[0] = ex;
      }
    });
    t.start();
    until("connected", 15000, () -> !t.isAlive());
    if (no[0] != null) throw new AssertionError(no[0]);
  }

  void noAda() throws Exception {
    if (hub.now != null) { // A check before this failed: that one is to be seen.
      hub.stop("");
      over();
    }
    Link.forget(app, 0);
    link.close();
  }

  /** What the encoder would write, by hand: a picture every half second. */
  ScreenVideo screen() throws Exception {
    ChatHub.Recording r = hub.now;
    ScreenVideo v = ScreenVideo.create(app, r.id, r.part, System.currentTimeMillis());
    android.media.MediaFormat f = android.media.MediaFormat.createVideoFormat("video/avc", 1080, 2424);
    f.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(new byte[] {0, 0, 0, 1, 103}));
    f.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(new byte[] {0, 0, 0, 1, 104}));
    v.format(f);
    picture(v, 0);
    r.screen = v;
    hub.screenBegan(r, v, r.ms());
    return v;
  }

  void picture(ScreenVideo v, long ms) throws IOException {
    Files.write(v.pictures().toPath(), new byte[1000], java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    Files.write(v.list().toPath(), ScreenVideo.entry(5_000_000 + ms * 1000, 1000, ms == 0 ? 1 : 0), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
  }

  void screenStops(ScreenVideo v) throws Exception {
    ChatHub.Recording r = hub.now;
    v.over("", r.ms() - v.sound());
    hub.screenOver(r, v, "");
    r.screen = null;
    pump(300);
  }

  /** A finished sentence that was said just now, by the sound, and words that aren't finished. */
  void now(String sentence, String more) throws Exception {
    pump(1000);
    long ms = hub.now.ms();
    ear().say("{\"tokens\":[" + token(sentence, true, ms - 700, ms - 200) + ",{\"text\":\"<end>\",\"is_final\":true}]}");
    if (!more.isEmpty()) ear().say("{\"tokens\":[" + token(more, false, ms - 150, ms) + "]}");
    until("heard: " + sentence, 5000, () -> text(hub.now.id).contains(sentence));
    pump(600);
  }

  /** The messages that came with a recording of the screen; the others. */
  List<JSONObject> came(boolean screen) {
    return link.taken("said").stream().filter(f -> f.toString().contains("\"recording\":") == screen).toList();
  }

  String sent(String id) {
    StringBuilder b = new StringBuilder();
    for (Chat.Item i : hub.of(id).chat().items) if (i.person()) b.append("'" + i.text + "' " + i.sent + (i.kept ? " kept" : "") + "; ");
    return b.toString();
  }

  @Test
  public void aScreenRecordingGoesOnlyWithItsOwnSend() throws Exception {
    ada();
    try {
      String id = begin(0, "");
      now("Before the screen.", "");
      ScreenVideo v = screen();
      pump(1200);
      now("Here, this order.", "");
      screenStops(v);
      hub.now.session.send();
      until("what was said before goes", 8000, () -> link.taken("said").size() == 1);
      assertEquals("Before the screen.", link.taken("said").get(0).getString("text"));
      hub.now.session.send();
      pump(1500);
      assertEquals("nothing else does", 1, link.taken("said").size());
      assertEquals(0, link.uploads);
      assertSame(v, ScreenVideo.waiting(app, id));
      hub.sendScreen(id, 0);
      until("with its video", 15000, () -> link.taken("said").size() == 2);
      JSONObject said = link.taken("said").get(1), file = said.getJSONArray("files").getJSONObject(0), rec = file.getJSONObject("recording");
      assertEquals("Here, this order.", said.getString("text"));
      assertEquals("video/mp4", file.getString("type"));
      assertTrue(file.getString("name"), file.getString("name").matches("Screen recording \\d\\d-\\d\\d-\\d\\d\\.mp4"));
      assertTrue(link.files.containsKey(file.getString("file")));
      assertEquals(v.ms(), rec.getLong("ms"));
      assertEquals(1, rec.getJSONArray("words").length());
      assertEquals("Here, this order.", rec.getJSONArray("words").getJSONObject(0).getString("text"));
      long at = rec.getJSONArray("words").getJSONObject(0).getLong("at");
      assertTrue("at " + at, at >= 0 && at <= v.ms());
      assertNull(ScreenVideo.waiting(app, id));
      assertNotNull("the call goes on", hub.now);
      link.state(said.getString("id"), "delivered", "nobody could look at the screen recording");
      until("what became of it there is in the chat", 5000, () -> hub.of(id).chat().items.stream().anyMatch(i -> i.videoMs > 0 && i.why.startsWith("nobody could look")));
      hub.stop("");
      over();
    } finally {
      noAda();
    }
  }

  @Test
  public void aScreenRecordingWaitsAfterStopAlsoWithoutAWord() throws Exception {
    ada();
    try {
      String id = begin(0, "");
      ScreenVideo v = screen();
      pump(1000);
      screenStops(v);
      hub.stop("");
      over();
      pump(3000);
      assertEquals(0, came(true).size()); // What was heard before and after it goes with Stop, as always.
      assertEquals(0, link.uploads);
      assertSame(v, ScreenVideo.waiting(app, id));
      hub.sendScreen(id, 0);
      hub.sendScreen(id, 0); // Tapped twice.
      until("it goes", 15000, () -> came(true).size() == 1);
      pump(1000);
      assertEquals(1, came(true).size());
      JSONObject rec = came(true).get(0).getJSONArray("files").getJSONObject(0).getJSONObject("recording");
      assertTrue(rec.toString(), rec.getJSONArray("words").length() <= 1);
    } finally {
      noAda();
    }
  }

  /** Stop's message still waits for its last words when the recording of the screen is sent: both get there. */
  @Test
  public void aScreenRecordingSentWhileTheLastWordsAreWrittenDownLeavesTheirMessage() throws Exception {
    ada();
    holdSound = true;
    try {
      String id = begin(0, "");
      ScreenVideo v = screen();
      pump(1200);
      now("Here, this order.", "");
      screenStops(v);
      pump(1500);
      now("This is after it.", "and this is the important part");
      hub.stop("");
      over();
      pump(300);
      assertTrue(sent(id), DictationService.load(app, id).json.has("chatAsks"));
      assertEquals(0, link.taken("said").size());
      hub.sendScreen(id, 0);
      until("the recording goes", 15000, () -> came(true).size() == 1);
      assertEquals(0, came(false).size());
      holdSound = false;
      until("and the message that waited", 15000, () -> came(false).size() == 1);
      assertEquals("Here, this order.", came(true).get(0).getString("text"));
      String text = came(false).get(0).getString("text");
      assertTrue(text, text.contains("This is after it.") && text.contains(FROM_SOUND));
    } finally {
      holdSound = false;
      noAda();
    }
  }

  /** The same, and you delete the recording and tap the assistant: one message with all of it. */
  @Test
  public void aScreenRecordingDeletedWhileTheLastWordsAreWrittenDownLeavesNothingBehind() throws Exception {
    ada();
    holdSound = true;
    try {
      String id = begin(0, "");
      ScreenVideo v = screen();
      pump(1200);
      now("Here, this order.", "");
      screenStops(v);
      pump(1500);
      now("This is after it.", "and this is the important part");
      hub.stop("");
      over();
      pump(300);
      assertTrue(sent(id), DictationService.load(app, id).json.has("chatAsks"));
      hub.deleteScreen(id);
      pump(300);
      hub.give(id, 0);
      pump(300);
      holdSound = false;
      until("all of it", 15000, () -> came(false).size() == 1);
      String text = came(false).get(0).getString("text");
      assertTrue(text, text.contains("Here, this order.") && text.contains("This is after it.") && text.contains(FROM_SOUND));
      pump(1000);
      assertEquals(1, came(false).size());
      assertFalse(DictationService.load(app, id).json.has("chatAsks"));
    } finally {
      holdSound = false;
      noAda();
    }
  }

  @Test
  public void killedWhileTheScreenIsRecorded() throws Exception {
    ada();
    try {
      String id = begin(0, "");
      now("Before the screen.", "");
      ScreenVideo v = screen();
      pump(600);
      now("Here, this order.", "and that one");
      picture(v, 1500);
      pump(2600); // It's saved every two seconds.
      kill();
      Field f = ScreenVideo.class.getDeclaredField("loaded");
      f.setAccessible(true);
      f.set(null, "");
      restart();
      hub.recover();
      until("written down", 9000, () -> status(id).equals("complete") && text(id).contains(FROM_SOUND));
      ScreenVideo there = ScreenVideo.waiting(app, id);
      assertNotNull(there);
      assertEquals(1500, there.ms());
      assertFalse(there.why().isEmpty());
      pump(1000);
      assertEquals("nothing goes by itself", 0, link.taken("said").size());
      assertTrue(sent(id), sent(id).contains("'Here, this order.' NO kept"));
      hub.deleteScreen(id);
      pump(300);
      assertNull(ScreenVideo.waiting(app, id));
      assertEquals(0, new File(app.getNoBackupFilesDir(), "screen").list().length);
      assertTrue("your words stay", text(id).contains("Here, this order."));
      assertTrue(sent(id), sent(id).contains("'Here, this order.' NO kept"));
    } finally {
      noAda();
    }
  }

  @Test
  public void aScreenRecordingThatIsntTakenWaitsAgain() throws Exception {
    ada();
    try {
      String id = begin(0, "");
      ScreenVideo v = screen();
      pump(600);
      now("Here, this order.", "");
      screenStops(v);
      link.uploadStatus = 413;
      hub.sendScreen(id, 0);
      until("it says so", 15000, () -> sent(id).contains("FAILED"));
      assertSame("it's back", v, ScreenVideo.waiting(app, id));
      assertEquals("not without its video", 0, link.taken("said").size());
      assertEquals(1, link.uploads);
      link.uploadStatus = 503; // That passes: it's tried again by itself.
      hub.sendScreen(id, 0);
      until("again", 20000, () -> link.uploads >= 3);
      link.uploadStatus = 0;
      until("it goes", 30000, () -> link.taken("said").size() == 1);
      assertEquals("Here, this order.", link.taken("said").get(0).getString("text"));
      assertNull(ScreenVideo.waiting(app, id));
      hub.stop("");
      over();
    } finally {
      noAda();
    }
  }

  @Test
  public void aScreenRecordingThatFailedIsDeleted() throws Exception {
    ada();
    try {
      String id = begin(0, "");
      ScreenVideo v = screen();
      pump(600);
      now("Here, this order.", "");
      screenStops(v);
      hub.stop("");
      over();
      until("saved", 8000, () -> status(id).equals("complete"));
      link.uploadStatus = 413;
      hub.sendScreen(id, 0);
      until("it says so", 15000, () -> sent(id).contains("FAILED"));
      hub.deleteScreen(id);
      pump(500);
      assertNull(ScreenVideo.get(app, v.id));
      assertTrue(sent(id), sent(id).contains("'Here, this order.' NO kept") && !sent(id).contains("FAILED"));
      assertEquals(0, came(true).size());
      assertTrue("nor with the others", came(false).stream().noneMatch(f -> f.toString().contains("Here, this order.")));
    } finally {
      noAda();
    }
  }

  // ------------------------------------------------------------------ the bar without the text

  ChatPanel panel() throws Exception {
    Field f = ChatService.class.getDeclaredField("panel");
    f.setAccessible(true);
    return (ChatPanel) f.get(service);
  }

  @Test
  public void theBarStaysForTheNextTalkAndADictationHasItsText() throws Exception {
    SpeechLine.STEADY_MS = Long.MAX_VALUE / 1_000_000; // One that held for long is tried again at once, and nothing is said.
    String id = begin(Chat.BUILT_IN, "");
    assertFalse("the text, until you hide it", panel().bar());
    panel().bar(true);
    until("the bar", 3000, () -> panel().bar());
    say("This is finished.", "and this");
    assertEquals("your words while you talk", "This is finished. and this", panel().state(hub.of(id)).text());
    ear().socket.close();
    until("it says that the connection is gone", 5000, () -> panel().state(hub.of(id)).text().startsWith("No connection"));
    assertNotNull("the bar ends nothing", hub.now);
    hub.stop("");
    over();
    pump(300);
    assertTrue("no text after Stop either", panel().bar());
    begin(Chat.BUILT_IN, "");
    until("the next talk begins as the bar", 3000, () -> panel().bar());
    hub.stop("");
    over();
    begin(Chat.NOBODY, "");
    assertFalse("a dictation needs its text", panel().bar());
    hub.stop("");
    over();
    pump(300);
    assertFalse("and after Stop to insert it", panel().bar());
    begin(Chat.NOBODY, "");
    panel().choose(Chat.BUILT_IN);
    pump(300);
    assertFalse("chosen while its text is in view: that stays", panel().bar());
    hub.stop("");
    over();
  }
}
