package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import java.time.Duration;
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
* The app's screens as pictures, drawn by Android's own code on the computer. Not a phone: no
 * microphone, no other apps, emoji from another font. One picture per screen, in shots.dir.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 35, qualifiers = "w412dp-h892dp-notnight-420dpi")
public class ScreensTest {
  private static final File DIR = new File(System.getProperty("shots.dir", "build/shots"));
  private Context app;
  private SharedPreferences prefs;

  @Before
  public void start() throws Exception {
    //noinspection ResultOfMethodCallIgnored
    DIR.mkdirs();
    app = RuntimeEnvironment.getApplication();
    { // Each picture from the start.
      java.lang.reflect.Field f = ChatHub.class.getDeclaredField("instance");
      f.setAccessible(true);
      f.set(null, null);
    }
    prefs = app.getSharedPreferences("settings", 0);
    prefs.edit().clear().commit();
    Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS);
    prefs.edit().putString("cloudHost", "127.0.0.1:1").putString("talkMine", "de").putString(TalkAccess.SERVICE, TalkAccess.SONIOX).putBoolean("onboarded", true).putBoolean("askedNotifications", true).commit();
  }

  private static void idle(int ms) {
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
  }

  static void shoot(View v, String name) throws Exception {
    idle(600);
    Bitmap b = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
    v.draw(new Canvas(b));
    Bitmap small = Bitmap.createScaledBitmap(b, v.getWidth() / 2, v.getHeight() / 2, true);
    //noinspection ResultOfMethodCallIgnored
    DIR.mkdirs();
    try (FileOutputStream out = new FileOutputStream(new File(DIR, name + ".png"))) {
      small.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
  }

  private MainActivity main() {
    MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
    idle(300);
    return a;
  }

  private void cloud() throws Exception {
    prefs.edit().putString("accessMode", "cloud").putString("cloudName", "ana").commit();
    java.lang.reflect.Field f = Cloud.class.getDeclaredField("token");
    f.setAccessible(true);
    f.set(null, "test");
    Cloud.left = 820;
    Cloud.hoursLeft = 4.1;
  }

  @Test
  public void setup() throws Exception {
    prefs.edit().putBoolean("onboarded", false).commit();
    MainActivity a = main();
    shoot(a.getWindow().getDecorView(), "01-welcome");
    for (String p : new String[] {"access1", "cloud1", "key1", "soniox1", "allow1", "try1", "over1", "connect1"}) {
      a.show(p);
      shoot(a.getWindow().getDecorView(), "02-" + p);
    }
  }

  @Test
  public void pages() throws Exception {
    cloud();
    saved();
    MainActivity a = main();
    for (int i = 0; i < 20; i++) {
      Thread.sleep(20);
      idle(50);
    }
    shoot(a.getWindow().getDecorView(), "10-home");
    for (String p : new String[] {"assistants", "builtin", "connect", "settings", "general", "speech", "helpers", "access", "mode", "cloud", "service", "models", "voices", "send", "words", "start", "sound", "setup", "data", "debug", "templates", "usage", "activity"}) {
      a.show(p);
      shoot(a.getWindow().getDecorView(), "11-" + p);
    }
  }

  /** The long pages from top to bottom: with the cloud, then with keys of one's own and an assistant. */
  @Test
  public void settings() throws Exception {
    cloud();
    MainActivity a = main();
    whole(a, "settings", "12-cloud-settings");
    whole(a, "access", "12-cloud-access");
    prefs.edit().putString("accessMode", "keys").putString(Link.HOST, "example.org").putString(Link.NAME, "Robin").commit();
    whole(a, "settings", "12-keys-settings");
    whole(a, "access", "12-keys-access");
    prefs.edit().putString(Assistants.key(1, Link.HOST), "two.example.org").putString(Assistants.key(1, Link.NAME), "Kim").commit();
    whole(a, "settings", "12-two-assistants-settings");
    whole(a, "debug", "12-two-assistants-debug");
    whole(a, "helpers", "12-two-assistants-helpers");
    prefs.edit().putString(TalkAccessibility.VOLUME_KEY, TalkAccessibility.DOWN).commit();
    whole(a, "start", "12-two-assistants-start");
  }

  @Test
  @Config(sdk = 35, qualifiers = "de-w412dp-h892dp-notnight-420dpi")
  public void settingsGerman() throws Exception {
    prefs.edit().putString("accessMode", "keys").putString(Link.HOST, "example.org").putString(Link.NAME, "Robin").commit();
    MainActivity a = main();
    whole(a, "settings", "12-de-settings");
    whole(a, "access", "12-de-access");
    prefs.edit().putString(TalkAccess.SERVICE, TalkAccess.MAI).commit();
    whole(a, "access", "12-de-mai-access");
    whole(a, "vercel", "12-de-vercel");
    whole(a, "service", "12-de-service");
    // With keys: the ones that take over, in an order of one's own, one of them off.
    java.security.Security.insertProviderAt(new UpgradeTest.Keystore(), 1);
    new Vault(app).put(OpenRouter.KEY, "sk-or-v1-made-up");
    new Vault(app).put(TalkAccess.SONIOX_KEY, "made-up");
    prefs.edit().putString(TalkAccess.SERVICE, TalkAccess.SONIOX).putString(TalkAccess.BACKUP, "scribe,-inworld").commit();
    whole(a, "order", "12-de-order");
    whole(a, "access", "12-de-access-saved");
    for (String p : new String[] {"general", "speech", "sound", "voices", "send", "words", "start", "setup", "data", "debug", "netlog"}) {
      a.show(p);
      shoot(a.getWindow().getDecorView(), "12-de-" + p);
    }
  }

  private static HistoryEntry paid(String id, int daysAgo, double seconds, String reported) throws Exception {
    HistoryEntry e = HistoryEntry.create("10000000-0000-4000-8000-0000000001" + id, "openai/gpt-transcribe", seconds);
    e.json.put("created", System.currentTimeMillis() - daysAgo * 86_400_000L - 600_000).put("text", "The tap in the bathroom drips.").put("status", "complete").put("requests", 1);
    if (reported != null) e.charge(new java.math.BigDecimal(reported));
    return e;
  }

  /** In a month without a recording the way to the costs stays; and nothing is called up to date that wasn't asked for. */
  @Test
  public void aNewMonth() throws Exception {
    prefs.edit().putString("accessMode", "keys").commit();
    try (HistoryStore h = new HistoryStore(app)) {
      h.save(paid("50", 40, 60, "0.5"));
    }
    MainActivity a = main();
    String so = tr("%1$s so far", MainActivity.monthName(0));
    for (int i = 0; i < 50 && !says(a.getWindow().getDecorView(), so); i++) {
      Thread.sleep(60);
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200));
    }
    org.junit.Assert.assertTrue(says(a.getWindow().getDecorView(), so));
    String current = tr("%1$s · up to date", BuildConfig.VERSION_NAME);
    prefs.edit().remove("updateChecked").remove("updateRelease").commit(); // The app asks by itself as it starts.
    a.show("general");
    org.junit.Assert.assertFalse(says(a.getWindow().getDecorView(), current));
    prefs.edit().putLong("updateChecked", System.currentTimeMillis()).commit();
    a.show("general");
    org.junit.Assert.assertTrue(says(a.getWindow().getDecorView(), current));
  }

  private static boolean says(android.view.View v, String text) {
    if (v.getVisibility() != android.view.View.VISIBLE) return false;
    if (v instanceof android.widget.TextView t) return t.getText().toString().equals(text);
    if (v instanceof android.view.ViewGroup g) for (int i = 0; i < g.getChildCount(); i++) if (says(g.getChildAt(i), text)) return true;
    return false;
  }

  /** What the month cost: with keys of one's own and credit at Vercel, with a service that doesn't answer, in the cloud. */
  @Test
  @Config(qualifiers = "w412dp-h892dp-notnight-420dpi")
  public void month() throws Exception {
    aMonth();
    MainActivity a = main();
    settle();
    shoot(a.getWindow().getDecorView(), "15-month");
    prefs.edit().putString("vercelCreditLeft", "3.46").putLong("vercelCreditAt", System.currentTimeMillis()).commit();
    a.show("home");
    settle();
    shoot(a.getWindow().getDecorView(), "15-month-credit");
    a.show("usage");
    settle();
    shoot(a.getWindow().getDecorView(), "15-month-usage");
    Robolectric.buildActivity(MainActivity.class, new android.content.Intent(app, MainActivity.class).putExtra("open", "details").putExtra("note", "10000000-0000-4000-8000-000000000150")).setup();
    a.openFromIntent(new android.content.Intent(app, MainActivity.class).putExtra("open", "details").putExtra("note", "10000000-0000-4000-8000-000000000150"));
    settle();
    shoot(a.getWindow().getDecorView(), "15-month-details");
    cloud();
    java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
    org.json.JSONArray used = new org.json.JSONArray();
    for (int i = 0; i < 9; i++) used.put(new org.json.JSONObject().put("day", today.minusDays(i).toString()).put("credits", 12 + 7 * (i % 4)));
    prefs.edit().putString("cloudUsed", used.toString()).putString("cloudUsedBy", "ana").putLong("cloudUsedAt", System.currentTimeMillis() - 7_200_000L).commit();
    a.show("home");
    settle();
    shoot(a.getWindow().getDecorView(), "15-month-cloud");
  }

  @Test
  @Config(qualifiers = "de-w360dp-h740dp-notnight-420dpi")
  public void monthGerman() throws Exception {
    prefs.edit().putString("accessMode", "keys").putString("vercelCreditLeft", "3.46").putLong("vercelCreditAt", System.currentTimeMillis()).commit();
    try (HistoryStore h = new HistoryStore(app)) {
      HistoryEntry e = paid("50", 0, 11240, "12.48");
      e.addLive(TalkAccess.MAI, new java.math.BigDecimal("0.186"));
      e.addLive(TalkAccess.SCRIBE, new java.math.BigDecimal("0.02"));
      h.save(e);
    }
    prefs.edit().putString("vercelCreditFailed", "Vercel hat nicht geantwortet").commit();
    MainActivity a = main();
    settle();
    shoot(a.getWindow().getDecorView(), "15-month-de");
    a.show("usage");
    settle();
    shoot(a.getWindow().getDecorView(), "15-month-de-usage");
  }

  @Test
  @Config(qualifiers = "w412dp-h892dp-notnight-420dpi")
  public void monthWithKey() throws Exception {
    java.security.Security.insertProviderAt(new UpgradeTest.Keystore(), 1);
    new Vault(app).put(OpenRouter.KEY, "sk-or-v1-made-up");
    aMonth();
    prefs.edit().putString("vercelCreditLeft", "3.46").putLong("vercelCreditAt", System.currentTimeMillis()).commit();
    MainActivity a = main();
    settle();
    shoot(a.getWindow().getDecorView(), "15-month-key");
  }

  private void aMonth() throws Exception {
    prefs.edit().putString("accessMode", "keys").putString(TalkAccess.SERVICE, TalkAccess.SCRIBE).commit();
    try (HistoryStore h = new HistoryStore(app)) {
      double[] days = {0.05, 0.12, 0.31, 0.02, 0, 0.09, 0.22, 0.17, 0.04, 0, 0.26, 0.08, 0.13, 0.4};
      for (int i = 0; i < days.length; i++) h.save(paid((10 + i) + "", i, 700 + 40 * i, "" + days[i]));
      Chat c = new Chat();
      add(c, Chat.Who.ME, 0, "How long do I boil eggs so the yolk stays soft?", "", 0);
      HistoryEntry e = paid("50", 0, 1240, "0.0021");
      e.json.put("chat", c.json()).put("parts", 1).put("liveCounted", true);
      e.addLive(TalkAccess.MAI, new java.math.BigDecimal("0.186"));
      e.addLive(TalkAccess.SCRIBE, new java.math.BigDecimal("0.0113"));
      e.addCost("translateCost", new java.math.BigDecimal("0.0007"));
      e.addCost("jevCost", new java.math.BigDecimal("0.0002"));
      e.chargeVoice("fish-audio/drama-3", new java.math.BigDecimal("0.0042"));
      h.save(e);
      HistoryEntry before = paid("51", 1, 95, null);
      before.json.put("requests", 0).put("chat", c.json()).put("parts", 1);
      h.save(before);
      HistoryEntry partly = paid("52", 1, 312, "0.0087");
      partly.json.put("chat", c.json()).put("parts", 1);
      h.save(partly);
      HistoryEntry mai = paid("53", 0, 95, null);
      mai.json.put("requests", 0).put("chat", c.json()).put("parts", 1).put("liveCounted", true);
      mai.addLive(TalkAccess.MAI, new java.math.BigDecimal("0.0143"));
      h.save(mai);
      HistoryEntry gap = paid("55", 0, 1312, "0.0087");
      Chat g = new Chat();
      add(g, Chat.Who.ME, 0, "The first part of it.", "", 0);
      add(g, Chat.Who.GAP, 0, "", "", 0);
      gap.json.put("chat", g.json()).put("parts", 1).put("liveCounted", true);
      gap.addLive(TalkAccess.MAI, new java.math.BigDecimal("0.0143"));
      h.save(gap);
      HistoryEntry cloud = paid("54", 0, 61, null);
      cloud.json.put("requests", 0).put("chat", c.json()).put("parts", 1).put("liveCounted", true).put("cloudCounted", true).put("knownCost", "0.0012").put("cloudCost", "0.0012").put("cloudLive", "0.0109");
      h.save(cloud);
    }
  }

  private static void settle() throws Exception {
    for (int i = 0; i < 25; i++) {
      Thread.sleep(20);
      idle(50);
    }
  }

  private static void whole(MainActivity a, String page, String name) throws Exception {
    a.show(page);
    idle(300);
    View v = a.getWindow().getDecorView();
    int w = v.getWidth(), h = v.getHeight();
    for (int i = 0; i < 2; i++) {
      v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(5200, View.MeasureSpec.EXACTLY));
      v.layout(0, 0, w, 5200);
    }
    shoot(v, name);
    v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
    v.layout(0, 0, w, h);
  }

  private String saved() throws Exception {
    String first = "";
    try (HistoryStore h = new HistoryStore(app)) {
      for (int i = 0; i < 3; i++) {
        HistoryEntry e = HistoryEntry.create("10000000-0000-4000-8000-00000000001" + i, "openai/gpt-transcribe", 40 + 100 * i);
        Chat c = new Chat();
        add(c, Chat.Who.ME, 0, i == 0 ? "The tap in the bathroom drips. Make that a polite email." : "¿A qué hora sale el tren?", i == 1 ? "Wann fährt der Zug?" : "", i);
        if (i == 0) {
          Chat.Item x = add(c, Chat.Who.ASSISTANT, Chat.BUILT_IN, "Dear Mr. Weber,\n\nthe tap in the bathroom has been dripping since Monday. Could someone take a look at it?", "", i);
          x.insert = true;
        } else add(c, Chat.Who.OTHER, 2, "Um zehn, von Gleis drei.", "", i);
        if (i == 2) c.items.get(0).who = Chat.Who.OTHER;
        e.json.put("created", System.currentTimeMillis() - i * 50_000_000L).put("chat", c.json()).put("text", c.text(Chat::english)).put("status", "complete");
        h.save(e);
        if (i == 0) first = e.id();
      }
    }
    return first;
  }

  private static Chat.Item add(Chat c, Chat.Who who, int number, String text, String tr, int i) {
    Chat.Item x = new Chat.Item();
    x.who = who;
    x.number = number;
    x.text = text;
    x.tr = tr;
    x.at = System.currentTimeMillis() - i * 50_000_000L;
    return c.add(x);
  }

  @Test
  public void chat() throws Exception {
    cloud();
    String id = saved();
    for (String x : new String[] {id, "10000000-0000-4000-8000-000000000011"}) {
      ChatActivity a = Robolectric.buildActivity(ChatActivity.class, ChatActivity.open(app, x)).setup().get();
      for (int i = 0; i < 10; i++) {
        Thread.sleep(30);
        idle(100);
      }
      shoot(a.getWindow().getDecorView(), "20-chat-" + x.charAt(x.length() - 1));
    }
  }

  // ------------------------------------------------------------------ the text's place and the chat

  private static final String TAP = "The tap in the kitchen, no, uh, the one in the bathroom has been dripping since Monday. Make that a polite email to Mr. Weber.",
      MAIL = "Dear Mr. Weber,\n\nthe tap in the bathroom has been dripping since Monday. Could you please send someone to repair it?\n\nKind regards", LATE = "I'll be ten minutes late, sorry. Please order a coffee for me, and maybe one of those little almond things.";

  private static Chat.Item said(Chat c, String text, int to, String request) {
    Chat.Item i = add(c, Chat.Who.ME, 0, text, "", 0);
    i.handedTo = to;
    i.request = request;
    i.sent = to == Chat.NOBODY ? Chat.Sent.NO : Chat.Sent.ANSWERED;
    return i;
  }

  private static Chat.Item made(Chat c, int from, String request, String title, String text) {
    Chat.Item i = add(c, Chat.Who.ASSISTANT, from, text, "", 0);
    i.request = request;
    i.insert = !title.isEmpty();
    i.title = title;
    return i;
  }

  private static ChatHub.Shown over(Chat c) throws Exception {
    return new ChatHub.Shown("x", c, null, false, "", "", false, 14_000, HistoryEntry.create("10000000-0000-4000-8000-000000000019", "m", 14));
  }

  private static ChatHub.Shown live(Chat c, String words, int on, int with) {
    ChatSession.Live l = words.isEmpty() ? null : new ChatSession.Live(Chat.Who.ME, 0, words, "en", "", on);
    return new ChatHub.Shown("x", c, new ChatSession.View(ChatSession.Phase.RECORDING, SpeechLine.State.OPEN, "", "", c, l, with, false, 0, "", "", false, false, ""), false, "", "", false, 14_000, null);
  }

  private Activity stage;

  private void window(ChatPanel p, ChatHub.Shown s, boolean whole, String name) throws Exception {
    for (int n = 0; n < 2; n++) {
      View v = p.look(s, whole, false);
      if (n == 0) {
        android.widget.FrameLayout under = new android.widget.FrameLayout(stage);
        if (v.getParent() instanceof android.view.ViewGroup old) old.removeView(v);
        under.addView(v, new android.widget.FrameLayout.LayoutParams(Math.round(400 * 2.625f), Math.round((whole ? 380 : 158) * 2.625f)));
        stage.setContentView(under);
      }
      idle(700);
      if (n == 1) shoot(v, name);
    }
  }

  private static final String[][] TALK = {
    {"en", "Good evening, and thank you for coming all the way out here on such short notice, I know it is late.", "Guten Abend, und danke, dass Sie so kurzfristig den ganzen Weg hierher gekommen sind, ich weiß, es ist spät."},
    {"de", "Kein Problem, der Zug war pünktlich, und vom Bahnhof sind es ja nur zehn Minuten zu Fuß.", "No problem, the train was on time, and it is only ten minutes on foot from the station."},
    {"en", "Then let us begin with the garden. The old wall along the river has to be taken down before the spring.", "Dann fangen wir mit dem Garten an. Die alte Mauer am Fluss muss vor dem Frühling abgerissen werden."},
    {"de", "Die Mauer steht unter Denkmalschutz, soweit ich weiß. Haben Sie schon mit der Stadt gesprochen?", "The wall is a listed structure, as far as I know. Have you already spoken to the city?"},
    {"en", "Not yet.", "Noch nicht."}};

  private static ChatHub.Shown translated(Chat c, ChatSession.Live l, String theirs, int with) {
    return new ChatHub.Shown("x", c.copy(), new ChatSession.View(ChatSession.Phase.RECORDING, SpeechLine.State.OPEN, "", "", c.copy(), l, with, with != Chat.NOBODY, with != Chat.NOBODY ? 180 : 0, "en", theirs, false, false, ""), false, "", "", false, 14_000, null, "Soniox · your key", "");
  }

  private static void find(View v, String id, java.util.Map<String, float[]> out, int[] bounds) {
    if (v instanceof android.view.ViewGroup g) for (int i = 0; i < g.getChildCount(); i++) find(g.getChildAt(i), id + "." + i, out, bounds);
    if (!(v instanceof android.widget.TextView t) || t.getLayout() == null || !t.isShown()) return;
    int[] at = new int[2];
    t.getLocationInWindow(at);
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\S+").matcher(t.getText());
    while (m.find()) {
      int line = t.getLayout().getLineForOffset(m.start());
      float x = at[0] + t.getLayout().getPrimaryHorizontal(m.start()), y = at[1] + t.getLayout().getLineTop(line);
      if (y >= bounds[0] && y < bounds[1]) out.put(id + m.start() + m.group(), new float[] {x, y});
    }
  }

  /** A conversation in two languages word by word: words that stand there move only when the view goes on, never in between. */
  @Test
  public void steady() throws Exception {
    cloud();
    stage = Robolectric.buildActivity(Activity.class).setup().get();
    android.graphics.Canvas screen = new android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1080, 1200, android.graphics.Bitmap.Config.ARGB_8888));
    for (boolean whole : new boolean[] {false, true}) {
      ChatPanel p = new ChatPanel(app, ChatHub.get(app));
      Chat c = new Chat();
      window(p, translated(c, null, "", Chat.NOBODY), whole, "60-steady-" + whole + "-on");
      add(c, Chat.Who.ME, 0, "Hello, can you hear me?", "", 0).lang = "en";
      window(p, translated(c, null, "", Chat.NOBODY), whole, "60-steady-" + whole + "-one");
      ChatView chat = chat(p);
      java.util.Map<String, float[]> was = new java.util.HashMap<>();
      int moves = 0, shot = 0;
      for (String[] t : TALK) {
        boolean me = t[0].equals("en");
        String[] a = t[1].split(" "), b = t[2].split(" ");
        for (int i = 1; i <= Math.max(a.length, b.length + 3) + 1; i++) {
          boolean end = i > Math.max(a.length, b.length + 3);
          String text = String.join(" ", java.util.Arrays.copyOf(a, Math.min(i, a.length))), tr = String.join(" ", java.util.Arrays.copyOf(b, Math.max(0, Math.min(i - 3, b.length))));
          if (end) add(c, me ? Chat.Who.ME : Chat.Who.OTHER, me ? 0 : 2, t[1], t[2], 0).lang = t[0];
          ChatHub.Shown s = translated(c, end ? null : new ChatSession.Live(me ? Chat.Who.ME : Chat.Who.OTHER, me ? 0 : 2, text, t[0], tr, 0), "de", Chat.NOBODY);
          p.look(s, whole, false);
          for (int n = 0; n < 5; n++) { // Gentle scrolling goes on only as it's drawn.
            idle(90);
            stage.getWindow().getDecorView().draw(screen);
          }
          int[] at = new int[2];
          chat.getLocationInWindow(at);
          java.util.Map<String, float[]> now = new java.util.HashMap<>();
          find(chat, "", now, new int[] {at[1], at[1] + chat.getHeight()});
          boolean moved = false;
          for (String k : now.keySet()) moved |= was.containsKey(k) && (Math.abs(was.get(k)[0] - now.get(k)[0]) > 2 || Math.abs(was.get(k)[1] - now.get(k)[1]) > 2);
          if (moved) moves++;
          String newest = tr.replaceFirst(".* ", ""); // Folded it moves on with the first translated word.
          boolean seen = false;
          for (String k : now.keySet()) seen |= k.endsWith(newest);
          if (!tr.isEmpty() && !seen) shoot(stage.getWindow().getDecorView(), "60-steady-unseen");
          org.junit.Assert.assertTrue("can't be seen: " + newest + " " + now.keySet() + ", " + (whole ? "open" : "folded"), tr.isEmpty() || seen);
          was = now;
          if (i == 12) shoot(stage.getWindow().getDecorView(), "60-steady-" + whole + "-" + shot++);
        }
      }
      System.out.println("STEADY " + (whole ? "open" : "folded") + ": moved " + moves + " times");
      window(p, translated(c, null, "de", 0), whole, "60-steady-" + whole + "-assistant");
      org.junit.Assert.assertTrue("moved " + moves, moves <= (whole ? 6 : 16));
    }
  }

  private static ChatView chat(ChatPanel p) throws Exception {
    java.lang.reflect.Field f = ChatPlaces.class.getDeclaredField("chat");
    f.setAccessible(true);
    return (ChatView) f.get(places(p));
  }

  private static ChatPlaces places(ChatPanel p) throws Exception {
    java.lang.reflect.Field f = ChatPanel.class.getDeclaredField("places");
    f.setAccessible(true);
    return (ChatPlaces) f.get(p);
  }

  @Test
  public void places() throws Exception {
    cloud();
    stage = Robolectric.buildActivity(Activity.class).setup().get();
    String[] cases = {"live", "said", "mail", "saidOfMail", "chatOfMail", "ask", "ready", "waits", "talk", "shorter", "whole", "wholeTalk", "wholeSaid", "given", "failed", "onlyTalk", "wholeOnlyTalk", "letGo", "second", "wholeLong", "liveTalk", "failedAtStop", "failedAgent"};
    for (String x : cases) {
      ChatPanel p = new ChatPanel(app, ChatHub.get(app));
      Chat c = new Chat();
      switch (x) {
        case "live" -> window(p, live(c, LATE.substring(0, 88), 0, Chat.NOBODY), false, "30-live");
        case "said", "wholeSaid" -> {
          said(c, LATE, Chat.NOBODY, "");
          window(p, over(c), x.equals("wholeSaid"), "30-" + x);
        }
        case "ask" -> {
          said(c, "Write Tom that Saturday works for me, and", Chat.BUILT_IN, "").sent = Chat.Sent.NO;
          c.items.get(0).handedTo = Chat.NOBODY;
          window(p, live(c, "ask him what I should bring.", 1, Chat.BUILT_IN), false, "30-ask");
        }
        case "ready" -> {
          said(c, "Write Tom that Saturday works for me, and ask him what I should bring.", Chat.BUILT_IN, "a");
          made(c, Chat.BUILT_IN, "a", "", "Here's the message. Shall I also write one to Anna?");
          made(c, Chat.BUILT_IN, "a", "Message to Tom", "Hi Tom, Saturday works for me! What should I bring?").fresh = true;
          window(p, live(c, "", 0, Chat.BUILT_IN), false, "30-ready");
        }
        case "waits" -> {
          said(c, TAP, Chat.BUILT_IN, "a").sent = Chat.Sent.THERE;
          window(p, over(c), false, "30-waits");
        }
        case "talk" -> {
          said(c, "How long do I boil eggs so the yolk stays soft?", Chat.BUILT_IN, "a");
          made(c, Chat.BUILT_IN, "a", "", "About six minutes from the moment the water boils, seven for large eggs.");
          window(p, over(c), false, "30-talk");
        }
        case "given", "failed" -> { // The text on the sheet, handed to the built-in one after Stop.
          Chat.Item i = said(c, TAP, Chat.NOBODY, "");
          p.look(over(c), false, false);
          i.handedTo = Chat.BUILT_IN;
          i.request = "a";
          i.dictated = "a";
          i.sent = x.equals("given") ? Chat.Sent.THERE : Chat.Sent.FAILED;
          i.why = x.equals("given") ? "" : "no internet";
          window(p, over(c), false, "30-" + x);
        }
        case "failedAtStop", "failedAgent" -> { // Asked while recording, and it didn't work.
          Chat.Item i = said(c, TAP, x.equals("failedAtStop") ? Chat.BUILT_IN : 0, "a");
          i.sent = Chat.Sent.FAILED;
          i.why = "You don't have enough credits left for this.";
          window(p, over(c), false, "30-" + x);
        }
        case "onlyTalk", "wholeOnlyTalk", "wholeLong", "liveTalk" -> {
          said(c, "How long do I boil eggs", 0, "a");
          said(c, "so the yolk stays soft?", 0, "a");
          made(c, 0, "a", "", "About six minutes from the moment the water boils, seven for large eggs.");
          if (x.equals("wholeLong")) {
            said(c, "And if they come straight out of the fridge? I have the large ones and the pan is rather small, so the water cools down a lot when I put them in.", 0, "b");
            made(c, 0, "b", "", "Then one minute more.\n\n- Put them in with a spoon, so they don't crack.\n- Start counting when it boils again.");
          }
          if (x.equals("liveTalk")) window(p, live(c, "And if they come straight out of", 0, 0), true, "30-" + x);
          else window(p, over(c), x.startsWith("whole"), "30-" + x);
        }
        case "second" -> { // A second text given to the built-in one: that is the text, not the first one's.
          said(c, TAP, Chat.BUILT_IN, "a").dictated = "a";
          made(c, Chat.BUILT_IN, "a", "Email to Mr. Weber", MAIL);
          Chat.Item i = said(c, LATE, Chat.BUILT_IN, "b");
          i.dictated = "b";
          i.sent = Chat.Sent.THERE;
          window(p, over(c), false, "30-second");
        }
        case "letGo" -> { // Asked, let go, then dictated.
          said(c, "How long do I boil eggs?", 0, "a");
          made(c, 0, "a", "", "Six minutes.");
          said(c, LATE, Chat.NOBODY, "");
          window(p, over(c), true, "30-letGo");
        }
        default -> {
          said(c, TAP, Chat.BUILT_IN, "a");
          made(c, Chat.BUILT_IN, "a", "", "It's a polite email now.");
          made(c, Chat.BUILT_IN, "a", "Email to Mr. Weber", MAIL);
          if (x.equals("shorter") || x.equals("wholeTalk")) {
            said(c, "Please make it shorter.", Chat.BUILT_IN, "b");
            made(c, Chat.BUILT_IN, "b", "", "I shortened it.");
            made(c, Chat.BUILT_IN, "b", "Shorter email", "Dear Mr. Weber,\n\nthe bathroom tap has been dripping since Monday. Could someone repair it?");
          }
          boolean whole = x.startsWith("whole");
          p.look(over(c), whole, false);
          if (x.equals("saidOfMail")) places(p).version(-1);
          if (x.equals("chatOfMail")) places(p).toChat();
          window(p, over(c), whole, "30-" + x);
        }
      }
    }
  }

  /** The bar without any text, in each of its states. */
  @Test
  public void bar() throws Exception {
    cloud();
    RuntimeEnvironment.setFontScale(1.3f); // Nothing may be cut off.
    stage = Robolectric.buildActivity(Activity.class).setup().get();
    for (String x : new String[] {"listening", "talking", "sending", "answering", "aloud", "answered", "ready", "lost", "stopped", "failed", "unwritten"}) {
      Chat c = new Chat();
      Chat.Item asked = said(c, "How long do I boil eggs so the yolk stays soft?", 0, "a");
      boolean answer = !x.equals("answering") && !x.equals("failed");
      if (!answer) asked.sent = x.equals("failed") ? Chat.Sent.FAILED : Chat.Sent.THERE;
      if (x.equals("failed")) asked.why = "no internet";
      if (answer) {
        Chat.Item i = made(c, 0, "a", "", "About six minutes from the moment the water boils, seven for large eggs.");
        i.fresh = true;
        i.heard = x.equals("answered") ? "" : Chat.HEARD;
      }
      if (x.equals("ready")) made(c, 0, "a", "Recipe", "Six minutes.").fresh = true;
      ChatSession.Live words = x.equals("talking") || x.equals("sending") ? new ChatSession.Live(Chat.Who.ME, 0, "And if they come straight out of the fridge, do they need longer", "en", "", 0) : null;
      ChatSession.View v = new ChatSession.View(ChatSession.Phase.RECORDING, SpeechLine.State.OPEN, "", "", c, words, 0, true, x.equals("answering") ? 180 : 0, "", "", x.equals("aloud"), x.equals("sending"), "");
      if (x.equals("unwritten")) {
        Chat.Item gap = new Chat.Item();
        gap.who = Chat.Who.GAP;
        gap.to = 4000;
        gap.why = "no internet";
        c.add(gap);
      }
      ChatHub.Shown s = x.equals("stopped") || x.equals("unwritten") ? over(c) : new ChatHub.Shown("x", c, v, false, "", x.equals("lost") ? "No connection: it goes on recording, and is written down once it's back." : "", false, 84_000, null);
      View w = new ChatPanel(app, ChatHub.get(app)).look(s, false, true);
      android.widget.FrameLayout under = new android.widget.FrameLayout(stage);
      under.addView(w, new android.widget.FrameLayout.LayoutParams(Math.round(350 * 2.625f), Math.round(52 * 2.625f)));
      stage.setContentView(under);
      idle(700);
      shoot(w, "31-" + x);
    }
    // The window it comes from, on a narrow phone with everything switched on.
    Chat c = new Chat();
    said(c, "How long do I boil eggs so the yolk stays soft?", 0, "a").sent = Chat.Sent.THERE;
    ChatSession.View v = new ChatSession.View(ChatSession.Phase.RECORDING, SpeechLine.State.OPEN, "", "", c, null, 0, true, 180, "", "", false, false, "");
    View w = new ChatPanel(app, ChatHub.get(app)).look(new ChatHub.Shown("x", c, v, false, "", "", false, 84_000, null), false, false);
    android.widget.FrameLayout under = new android.widget.FrameLayout(stage);
    under.addView(w, new android.widget.FrameLayout.LayoutParams(Math.round(348 * 2.625f), Math.round(158 * 2.625f)));
    stage.setContentView(under);
    idle(700);
    shoot(w, "31-narrow");
    // Two screenshots wait: the number on the camera, in the window and in the bar.
    for (int i = 0; i < 2; i++) new Attachments(app).add("image", "Screenshot " + i, new byte[] {1}, ".jpg");
    for (boolean asBar : new boolean[] {false, true}) {
      w = new ChatPanel(app, ChatHub.get(app)).look(new ChatHub.Shown("x", c, v, false, "", "", false, 84_000, null), false, asBar);
      under = new android.widget.FrameLayout(stage);
      under.addView(w, new android.widget.FrameLayout.LayoutParams(Math.round(348 * 2.625f), Math.round((asBar ? 52 : 158) * 2.625f)));
      stage.setContentView(under);
      idle(700);
      shoot(w, asBar ? "31-camera-bar" : "31-camera");
    }
    new Attachments(app).clearPending();
  }

  /** The button, the screen being recorded, and the recording that waits for Delete or Send. */
  @Test
  @Config(qualifiers = "w412dp-h892dp-night-420dpi")
  public void screenRecording() throws Exception {
    screenRecording("32-");
  }

  @Test
  @Config(qualifiers = "de-w412dp-h892dp-night-420dpi")
  public void screenRecordingGerman() throws Exception {
    RuntimeEnvironment.setFontScale(1.3f); // Nothing may be cut off.
    screenRecording("32-de-");
  }

  private void screenRecording(String name) throws Exception {
    cloud();
    prefs.edit().putString(Link.HOST, "example.org").putString(Link.NAME, "Robin").putString(Link.ACCEPTS, "files recording").putString(Assistants.key(1, Link.HOST), "two.example.org").putString(Assistants.key(1, Link.NAME), "Kim").putString(Assistants.key(1, Link.ACCEPTS), "files recording").commit();
    stage = Robolectric.buildActivity(Activity.class).setup().get();
    java.lang.reflect.Field un = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
    un.setAccessible(true);
    for (String x : new String[] {"button", "going", "waits", "cut", "choose", "none", "stopped"}) {
      ScreenVideo.deleteAll(app);
      ChatHub hub = ChatHub.get(app);
      Chat c = new Chat();
      said(c, "How long do I boil eggs so the yolk stays soft?", 0, "a");
      made(c, 0, "a", "", "About six minutes from the moment the water boils, seven for large eggs.").heard = Chat.HEARD;
      ScreenVideo v = null;
      if (!x.equals("button")) {
        v = ScreenVideo.create(app, "x", 0, System.currentTimeMillis());
        v.began(0);
        Chat.Item i = said(c, "Here, this order: the price in the second line is the old one.", Chat.NOBODY, "");
        i.video = v.id;
        i.kept = true;
      }
      if (x.equals("going")) {
        ChatHub.Recording r = (ChatHub.Recording) un.getType().getMethod("allocateInstance", Class.class).invoke(un.get(null), ChatHub.Recording.class);
        for (java.lang.reflect.Field f : ChatHub.Recording.class.getDeclaredFields())
          if (f.getType() == String.class && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
            f.setAccessible(true);
            f.set(r, "");
          }
        r.screen = v;
        r.screenMs = () -> 72_000L;
        hub.now = r;
      } else if (v != null) {
        java.nio.file.Files.write(v.pictures().toPath(), new byte[2]);
        java.nio.file.Files.write(v.list().toPath(), ScreenVideo.entry(0, 2, 1));
        v.over(x.equals("cut") ? tr("Android stopped the sharing (the screen locked, or it was stopped from the status bar).") : "", 72_000);
      }
      if (x.equals("none")) prefs.edit().putString(Link.ACCEPTS, "files").putString(Assistants.key(1, Link.ACCEPTS), "files").commit();
      else prefs.edit().putString(Link.ACCEPTS, "files recording").putString(Assistants.key(1, Link.ACCEPTS), "files recording").commit();
      for (int wide : new int[] {400, 348})
        for (boolean bar : new boolean[] {false, true}) {
          ChatHub.Shown s = x.equals("stopped") ? new ChatHub.Shown("x", c, null, false, "", "", false, 84_000, over(c).entry()) : live(c, "", 0, x.equals("choose") ? Chat.NOBODY : 0);
          ChatPanel p = new ChatPanel(app, hub);
          View w = p.look(s, false, bar);
          android.widget.FrameLayout under = new android.widget.FrameLayout(stage);
          under.addView(w, new android.widget.FrameLayout.LayoutParams(Math.round(wide * 2.625f), Math.round((bar ? 52 : 158) * 2.625f) + p.line()));
          stage.setContentView(under);
          idle(700);
          if (x.equals("choose")) {
            tap(w, tr("Send"));
            p.look(s, false, bar);
            idle(700);
          }
          shoot(w, name + x + (bar ? "-bar" : "") + (wide == 348 ? "-narrow" : ""));
        }
      hub.now = null;
    }
    // Full screen, after Stop, and where it stands in the history.
    String id = "10000000-0000-4000-8000-000000000041";
    ScreenVideo.deleteAll(app);
    ScreenVideo v = ScreenVideo.create(app, id, 0, System.currentTimeMillis());
    v.began(0);
    java.nio.file.Files.write(v.pictures().toPath(), new byte[2]);
    java.nio.file.Files.write(v.list().toPath(), ScreenVideo.entry(0, 2, 1));
    v.over("", 72_000);
    Chat c = new Chat();
    said(c, "How long do I boil eggs so the yolk stays soft?", 0, "a");
    made(c, 0, "a", "", "About six minutes from the moment the water boils, seven for large eggs.").heard = Chat.HEARD;
    Chat.Item i = said(c, "Here, this order: the price in the second line is the old one.", Chat.NOBODY, "");
    i.video = v.id;
    i.kept = true;
    HistoryEntry e = HistoryEntry.create(id, "m", 84);
    e.json.put("created", System.currentTimeMillis()).put("chat", c.json()).put("text", c.text(Chat::english)).put("status", "complete");
    try (HistoryStore h = new HistoryStore(app)) {
      h.save(e);
    }
    ChatActivity a = Robolectric.buildActivity(ChatActivity.class, ChatActivity.open(app, id)).setup().get();
    MainActivity m = main();
    for (int n = 0; n < 10; n++) {
      Thread.sleep(30);
      idle(100);
    }
    shoot(a.getWindow().getDecorView(), name + "whole");
    shoot(m.getWindow().getDecorView(), name + "home");
    ScreenVideo.deleteAll(app);
  }

  private static boolean tap(View v, String text) {
    if (v instanceof android.widget.TextView t && t.getText().toString().equals(text) && t.hasOnClickListeners()) return t.performClick();
    if (v instanceof android.view.ViewGroup g) for (int i = 0; i < g.getChildCount(); i++) if (tap(g.getChildAt(i), text)) return true;
    return false;
  }

  @Test
  @Config(qualifiers = "w412dp-h892dp-night-420dpi")
  public void whole() throws Exception {
    cloud();
    for (String x : new String[] {"mail", "mailChat", "said", "talk"}) {
      Chat c = new Chat();
      if (x.equals("said")) said(c, LATE, Chat.NOBODY, "");
      else said(c, x.startsWith("mail") ? TAP : "How long do I boil eggs so the yolk stays soft?", Chat.BUILT_IN, "a");
      if (x.equals("talk")) made(c, Chat.BUILT_IN, "a", "", "About six minutes from the moment the water boils, seven for large eggs.");
      if (x.startsWith("mail")) {
        made(c, Chat.BUILT_IN, "a", "", "It's a polite email now.");
        made(c, Chat.BUILT_IN, "a", "Email to Mr. Weber", MAIL);
      }
      String id = "10000000-0000-4000-8000-00000000003" + x.length();
      if (x.equals("talk")) id = id.replace("3" + x.length(), "39");
      HistoryEntry e = HistoryEntry.create(id, "m", 40);
      e.json.put("created", System.currentTimeMillis()).put("chat", c.json()).put("text", c.text(Chat::english)).put("status", "complete");
      try (HistoryStore h = new HistoryStore(app)) {
        h.save(e);
      }
      ChatActivity a = Robolectric.buildActivity(ChatActivity.class, ChatActivity.open(app, id)).setup().get();
      for (int i = 0; i < 10; i++) {
        Thread.sleep(30);
        idle(100);
      }
      if (x.equals("mailChat")) {
        java.lang.reflect.Field f = ChatActivity.class.getDeclaredField("places");
        f.setAccessible(true);
        ((ChatPlaces) f.get(a)).toChat();
        for (int i = 0; i < 10; i++) {
          Thread.sleep(30);
          idle(100);
        }
      }
      shoot(a.getWindow().getDecorView(), "31-" + x);
    }
  }
}
