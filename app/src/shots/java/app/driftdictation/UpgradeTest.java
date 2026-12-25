package app.driftdictation;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * An update, on the computer: this class runs in the version before (it uses nothing newer) and
 * in this one, on the same data folder. upgrade.phase "write": the version before makes data with
 * its own code. "open": any version opens what is there. Each leaves in upgrade.dir what is stored,
 * what every page says and what its requests look like, to be compared (docs/DEVELOPMENT.md).
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 35, qualifiers = "w412dp-h892dp-night-420dpi", application = UpgradeTest.Phone.class)
public class UpgradeTest {
  static final File DIR = new File(System.getProperty("upgrade.dir", "build/upgrade"));
  static final String PHASE = System.getProperty("upgrade.phase", ""), OUT = System.getProperty("upgrade.out", "out");

  /** The phone: its data folder is filled before the app starts, as after an update. */
  public static final class Phone extends android.app.Application {
    @Override
    public void onCreate() {
      super.onCreate();
      try {
        java.security.Security.insertProviderAt(new Keystore(), 1);
        File data = new File(DIR, "data");
        if (data.exists()) copy(data.toPath(), getDataDir().toPath());
        App app = new App();
        java.lang.reflect.Method m = android.content.ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
        m.setAccessible(true);
        m.invoke(app, this);
        app.onCreate();
      } catch (Exception ex) {
        throw new IllegalStateException(ex);
      }
    }
  }

  /** Android's Keystore for the test: one key, the same in every run, that leaves only as an object. */
  public static final class Keystore extends java.security.Provider {
    static final javax.crypto.SecretKey KEY = new javax.crypto.spec.SecretKeySpec("a key for a test".getBytes(StandardCharsets.US_ASCII), "AES");

    public Keystore() {
      super("AndroidKeyStore", 1.0, "");
      put("KeyStore.AndroidKeyStore", Store.class.getName());
      put("KeyGenerator.AES", Generator.class.getName());
    }

    public static final class Generator extends javax.crypto.KeyGeneratorSpi {
      protected void engineInit(java.security.SecureRandom r) {}

      protected void engineInit(java.security.spec.AlgorithmParameterSpec s, java.security.SecureRandom r) {}

      protected void engineInit(int size, java.security.SecureRandom r) {}

      protected javax.crypto.SecretKey engineGenerateKey() {
        return KEY;
      }
    }

    public static final class Store extends java.security.KeyStoreSpi {
      public java.security.Key engineGetKey(String a, char[] p) {
        return KEY;
      }

      public boolean engineContainsAlias(String a) {
        return true;
      }

      public void engineLoad(InputStream in, char[] p) {}

      public java.security.cert.Certificate[] engineGetCertificateChain(String a) {
        return null;
      }

      public java.security.cert.Certificate engineGetCertificate(String a) {
        return null;
      }

      public java.util.Date engineGetCreationDate(String a) {
        return null;
      }

      public void engineSetKeyEntry(String a, java.security.Key k, char[] p, java.security.cert.Certificate[] c) {}

      public void engineSetKeyEntry(String a, byte[] k, java.security.cert.Certificate[] c) {}

      public void engineSetCertificateEntry(String a, java.security.cert.Certificate c) {}

      public void engineDeleteEntry(String a) {}

      public java.util.Enumeration<String> engineAliases() {
        return java.util.Collections.emptyEnumeration();
      }

      public int engineSize() {
        return 1;
      }

      public boolean engineIsKeyEntry(String a) {
        return true;
      }

      public boolean engineIsCertificateEntry(String a) {
        return false;
      }

      public String engineGetCertificateAlias(java.security.cert.Certificate c) {
        return null;
      }

      public void engineStore(OutputStream out, char[] p) {}
    }
  }

  static void copy(Path from, Path to) throws Exception {
    try (var all = Files.walk(from)) {
      for (Path p : (Iterable<Path>) all::iterator) {
        Path t = to.resolve(from.relativize(p).toString());
        if (Files.isDirectory(p)) Files.createDirectories(t);
        else if (Files.isRegularFile(p)) Files.copy(p, t, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  static void delete(Path what) throws Exception {
    if (!Files.exists(what)) return;
    try (var all = Files.walk(what)) {
      for (Path p : (Iterable<Path>) all.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(p);
    }
  }

  Context app;
  SharedPreferences prefs;

  @Before
  public void start() {
    app = RuntimeEnvironment.getApplication();
    prefs = app.getSharedPreferences("settings", 0);
    Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS);
  }

  /** The data as it lies on the phone now, for the next version to open. */
  void keep() throws Exception {
    Path to = new File(DIR, "data").toPath();
    delete(to);
    copy(app.getDataDir().toPath(), to);
  }

  static void idle(int ms) {
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
  }

  // ------------------------------------------------------------------ the version before makes data

  @Test
  public void write() throws Exception {
    Assume.assumeTrue(PHASE.equals("write"));
    Vault vault = new Vault(app);
    vault.put(OpenRouter.KEY, "sk-or-v1-made-up");
    if (Boolean.getBoolean("upgrade.more")) {
      vault.put(Anthropic.KEY, "sk-ant-made-up");
      vault.put(StreamingSpeech.ASSEMBLYAI_KEY, "assembly-made-up");
      vault.put(StreamingSpeech.ELEVENLABS_KEY, "eleven-made-up");
    }
    vault.put(Assistants.key(0, Link.ADDRESS), "http://127.0.0.1:9/#made-up-key");
    vault.put(Assistants.key(1, Link.ADDRESS), "http://127.0.0.1:9/second/#another-key");
    prefs.edit()
        .putBoolean("onboarded", true)
        .putBoolean("askedNotifications", true)
        .putBoolean("tileAdded", true)
        .putString("model", "openai/gpt-transcribe")
        .putString("fallbackModel", "none")
        .putString(TextModel.PREF_MODEL, "google/gemini-3.8-flash")
        .putString(TextModel.PREF_NAME, "Gemini 3.8 Flash")
        .putString("processingPrompt", "Write it short.")
        .putString(HandsFree.SEND_WORDS, "over, send it")
        .putInt(HandsFree.PAUSE_MS, 1700)
        .putFloat(HandsFree.GATE, 0.02f)
        .putString(TalkAccessibility.VOLUME_KEY, TalkAccessibility.DOWN)
        .putInt(TalkAccessibility.HOLD_MS, 700)
        .putString("bubbleMode", "recording")
        .putInt("bubbleOpacity", 80)
        .putString(Assistants.key(0, Link.NAME), "Ada")
        .putString(Assistants.key(1, Link.NAME), "Bo")
        .commit();
    Assistants.setName(app, 1, "Kitchen");
    Profile p = new Profile(prefs);
    for (String w : new String[] {"Alfama", "Cacilhas", "Zoë"}) p.addWord(w);
    p.setAbout("I live by the river and write short emails.");
    p.setTopics(List.of("Writing"));
    Templates t = new Templates(app);
    t.save("", "Landlord email", "Dear …,\n\nkind regards");
    t.save("", "Müsli „Rezept“", "Hafer, Nüsse, 'Milch' & <Honig>");
    long at = 1_790_000_000_000L;
    try (HistoryStore h = new HistoryStore(app)) {
      for (int i = 0; i < 40; i++) {
        HistoryEntry e = HistoryEntry.create("00000000-0000-4000-8000-0000000000" + (10 + i), i % 3 == 0 ? "openai/gpt-transcribe" : "microsoft/mai-transcribe-2.5", 12 + i);
        String said = "Note " + i + ": the ferry goes at ten, " + (i % 2 == 0 ? "the tap drips 💧" : "„genau“, sagte sie");
        e.json.put("created", at + i * 3_600_000L).put("text", said).put("raw", said).put("status", i == 7 ? "failed" : "complete").put("requests", 1).put("knownCost", "0.0012").put("assistant", i % 2);
        e.step("speech", e.model(), 1700, new BigDecimal("0.0011"), null);
        if (i % 5 == 0) {
          e.json.put("processed", "Refined " + i).put("text", "Refined " + i).put("original", said).put("version", "processed").put("textModel", TextModel.MODEL).put("textCost", "0.0001");
          e.step("refine", TextModel.MODEL, 2100, new BigDecimal("0.0001"), null);
        }
        h.save(e);
      }
    }
    File sound = new File(app.getCacheDir(), "sample.pcm");
    Files.write(sound.toPath(), new byte[AudioFiles.BYTES_PER_SECOND]);
    new AudioArchive(app).retain("00000000-0000-4000-8000-000000000045", sound);
    new Attachments(app).addText("An offer to reply to");
    LiveTranscript.Store store = new LiveTranscript.Store(new File(app.getFilesDir(), "transcripts"));
    for (int i = 0; i < 3; i++) {
      LiveTranscript.Transcript x = new LiveTranscript.Transcript("transcript-" + i, at + i * 86_400_000L);
      x.add(new LiveTranscript.Turn("A", "Shall we meet at the river?", at + 1000));
      x.add(new LiveTranscript.Turn("B", "Yes, at ten — „pünktlich“.", at + 2000));
      x.endedAt = at + i * 86_400_000L + 600_000;
      x.recordedMs = 590_000;
      store.save(x);
    }
    prefs.edit().putLong("historyRevision", 1).commit();
    look();
  }

  @Test
  public void open() throws Exception {
    Assume.assumeTrue(PHASE.equals("open"));
    look();
  }

  // ------------------------------------------------------------------ what is there

  private void look() throws Exception {
    File out = new File(DIR, OUT);
    delete(out.toPath());
    Files.createDirectories(out.toPath());
    if (!PHASE.equals("write")) Files.write(new File(out, "stored-at-start.txt").toPath(), stored().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    Files.write(new File(out, "pages.txt").toPath(), pages().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    Files.write(new File(out, "requests.txt").toPath(), requests().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    Files.write(new File(out, "stored.txt").toPath(), stored().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    keep();
  }

  static String hash(byte[] b) throws Exception {
    return b.length + " bytes " + java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)).substring(0, 16);
  }

  /** Settings, secrets, notes and files; a secret by its value, whatever its encryption looks like. */
  String stored() throws Exception {
    StringBuilder s = new StringBuilder();
    File[] files = new File(app.getDataDir(), "shared_prefs").listFiles();
    java.util.TreeSet<String> names = new java.util.TreeSet<>();
    if (files != null) for (File f : files) if (f.getName().endsWith(".xml")) names.add(f.getName().replace(".xml", ""));
    for (String n : names)
      for (Map.Entry<String, ?> e : new TreeMap<>(app.getSharedPreferences(n, 0).getAll()).entrySet())
        s.append(n).append(" / ").append(e.getKey()).append(" = ").append(n.equals("vault") ? new Vault(app).get(e.getKey()) : e.getValue()).append(e.getValue() == null ? "" : " (" + e.getValue().getClass().getSimpleName() + ")").append('\n');
    try (HistoryStore h = new HistoryStore(app)) {
      for (HistoryEntry e : h.all()) s.append("note ").append(sorted(e.json)).append('\n');
    }
    try (var all = Files.walk(app.getDataDir().toPath())) {
      for (Path p : (Iterable<Path>) all.filter(Files::isRegularFile).sorted()::iterator) {
        String n = app.getDataDir().toPath().relativize(p).toString();
        if (n.startsWith("shared_prefs") || n.startsWith("databases") || n.startsWith("cache")) continue;
        s.append("file ").append(n).append(' ').append(n.endsWith(".log") || n.endsWith("telemetry.jsonl") ? "(a log)" : hash(Files.readAllBytes(p))).append('\n');
      }
    }
    return s.toString();
  }

  private static String sorted(JSONObject o) throws Exception {
    TreeMap<String, String> m = new TreeMap<>();
    for (java.util.Iterator<String> k = o.keys(); k.hasNext(); ) {
      String n = k.next();
      m.put(n, String.valueOf(o.get(n)));
    }
    return m.toString();
  }

  static void texts(View v, StringBuilder s) {
    if (v.getVisibility() != View.VISIBLE) return;
    if (v instanceof TextView t && t.length() > 0) s.append("  ").append(t.getText().toString().replace("\n", "\n    ")).append(t.isEnabled() ? "" : " (off)").append('\n');
    if (v instanceof android.widget.CompoundButton c) s.append("  switch ").append(c.isChecked()).append('\n');
    if (v instanceof ViewGroup g) for (int i = 0; i < g.getChildCount(); i++) texts(g.getChildAt(i), s);
  }

  /** What each page says; a page that fails says so. */
  private String pages() throws Exception {
    StringBuilder s = new StringBuilder();
    MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
    idle(300);
    java.lang.reflect.Field page = MainActivity.class.getDeclaredField("page");
    page.setAccessible(true);
    s.append("The app opens on: ").append(page.get(a)).append('\n');
    java.lang.reflect.Method show = MainActivity.class.getDeclaredMethod("show", String.class), note = MainActivity.class.getDeclaredMethod("openNote", String.class);
    show.setAccessible(true);
    note.setAccessible(true);
    for (String p : new String[] {"home", "settings", "notes", "key", "anthropic", "about", "words", "models", "refine", "refineModel", "decisions", "templates", "activity", "usage", "start", "handsfree", "hfsettings", "voices", "live", "connect", "setup"}) {
      show.invoke(a, p);
      for (int i = 0; i < 10; i++) {
        Thread.sleep(30);
        idle(100);
      }
      View all = a.getWindow().getDecorView();
      s.append("\n== ").append(p).append('\n');
      texts(all, s);
      if (List.of("home", "settings", "handsfree").contains(p)) shoot(all, p);
    }
    for (String id : new String[] {"00000000-0000-4000-8000-000000000045", "00000000-0000-4000-8000-000000000017"}) {
      note.invoke(a, id);
      Thread.sleep(200);
      idle(500);
      s.append("\n== note ").append(id).append('\n');
      texts(a.getWindow().getDecorView(), s);
    }
    for (LiveTranscript.Summary x : Transcripts.get(app).store.list(new java.util.ArrayList<>())) {
      s.append("\n== transcript ").append(x.id()).append(" (").append(x.words()).append(" words)\n");
      s.append(LiveTranscript.toMarkdown(Transcripts.get(app).store.load(x.id()))).append('\n');
    }
    TranscriptActivity l = Robolectric.buildActivity(TranscriptActivity.class).setup().get();
    idle(300);
    s.append("\n== live transcript\n");
    texts(l.getWindow().getDecorView(), s);
    java.lang.reflect.Field listing = TranscriptActivity.class.getDeclaredField("listing");
    listing.setAccessible(true);
    listing.set(l, true);
    java.lang.reflect.Method render = TranscriptActivity.class.getDeclaredMethod("render");
    render.setAccessible(true);
    render.invoke(l);
    for (int i = 0; i < 10; i++) {
      Thread.sleep(30);
      idle(200);
    }
    s.append("\n== the list of transcripts\n");
    texts(l.getWindow().getDecorView(), s);
    shoot(l.getWindow().getDecorView(), "list");
    return s.toString();
  }

  static void shoot(View v, String name) throws Exception {
    idle(300);
    android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(v.getWidth(), v.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
    v.draw(new android.graphics.Canvas(b));
    android.graphics.Bitmap small = android.graphics.Bitmap.createScaledBitmap(b, v.getWidth() / 2, v.getHeight() / 2, true);
    try (OutputStream out = Files.newOutputStream(new File(DIR, OUT + "/" + name + ".png").toPath())) {
      small.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
    }
  }

  // ------------------------------------------------------------------ what goes out

  /** Dictation, a decision, Refine: each request word for word, as a service would get it (openrouterUrl of this build). */
  private String requests() throws Exception {
    StringBuilder s = new StringBuilder();
    java.net.URI at = java.net.URI.create(BuildConfig.OPENROUTER_URL);
    if (!"127.0.0.1".equals(at.getHost())) return "not asked: this build goes to the real service\n";
    try (ServerSocket server = new ServerSocket(at.getPort(), 10, InetAddress.getByName("127.0.0.1"))) {
      Thread t = new Thread(() -> serve(server, s));
      t.setDaemon(true);
      t.start();
      Profile p = new Profile(prefs);
      OpenRouter r = new OpenRouter(app);
      byte[] wav = new byte[3244];
      say(s, "dictation", () -> r.transcribe(wav, p.fixedModel(), p.hintWords()));
      say(s, "decision", () -> r.decide(new JSONObject().put("model", Jev.MODEL).put("input", "x"), 3000));
      say(s, "refine", () -> TextModel.process(app, "the tap drips", new JSONArray(), p.refinePrompt(), "", p.context()));
      s.append("speech model ").append(p.fixedModel()).append(", backup ").append(p.fallbackModel(p.fixedModel())).append(", Refine ").append(TextModel.modelName(app)).append('\n');
    }
    return s.toString();
  }

  interface Ask {
    Object run() throws Exception;
  }

  private static void say(StringBuilder s, String what, Ask ask) {
    synchronized (s) {
      s.append("\n== ").append(what).append('\n');
    }
    String got;
    try {
      got = String.valueOf(ask.run());
    } catch (Exception ex) {
      got = "failed: " + ex;
    }
    synchronized (s) {
      s.append("answer: ").append(got).append('\n');
    }
  }

  private static void serve(ServerSocket server, StringBuilder s) {
    while (!server.isClosed())
      try (Socket c = server.accept()) {
        InputStream in = c.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        for (int b; (b = in.read()) >= 0; ) {
          head.write(b);
          if (head.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) break;
        }
        List<String> lines = new ArrayList<>(List.of(head.toString(StandardCharsets.ISO_8859_1).trim().split("\r\n")));
        int length = 0;
        for (String l : lines) if (l.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(l.substring(15).trim());
        byte[] body = in.readNBytes(length);
        lines.subList(1, lines.size()).sort(null);
        synchronized (s) {
          s.append(String.join("\n", lines)).append('\n').append(body.length > 6000 ? hash(body) : new String(body, StandardCharsets.UTF_8)).append('\n');
        }
        byte[] answer = new JSONObject().put("text", "written down").put("choices", new JSONArray().put(new JSONObject().put("message", new JSONObject().put("content", "refined")))).put("answers", new JSONObject()).put("usage", new JSONObject().put("cost", 0.001)).toString().getBytes(StandardCharsets.UTF_8);
        c.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + answer.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        c.getOutputStream().write(answer);
        c.getOutputStream().flush();
      } catch (Exception over) {
        if (!server.isClosed()) over.printStackTrace();
      }
  }
}
