package app.driftdictation;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * The app's own code against a real cloud, with an account and a recording named outside the
 * repository. It uses credits, so it only runs when DD_REAL_ACCOUNT ({host, name, password}) and
 * DD_REAL_SOUND (16 kHz mono 16-bit, two languages) are set. DD_REAL_LANGS: "de,es" (yours, theirs).
 * DD_REAL_ROLE: NONE, HELPER, TEACHER. With DD_REAL_PICTURES set, the screen is drawn every second
 * while it runs: real-soniox-001.png and so on, in shots.dir.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 35, qualifiers = "w412dp-h892dp-night-420dpi")
public class RealCloudTest {
  private Context app;
  private SharedPreferences prefs;
  private byte[] sound;
  private final String[] langs = env("DD_REAL_LANGS", "de,es").split(",");

  private static String env(String name, String otherwise) {
    String v = System.getenv(name);
    return v == null ? otherwise : v;
  }

  @Before
  public void start() throws Exception {
    String account = System.getenv("DD_REAL_ACCOUNT"), file = System.getenv("DD_REAL_SOUND");
    org.junit.Assume.assumeTrue(account != null && file != null);
    app = RuntimeEnvironment.getApplication();
    JSONObject a = new JSONObject(new String(Files.readAllBytes(Path.of(account)), "UTF-8"));
    sound = Files.readAllBytes(Path.of(file));
    java.lang.reflect.Field hub = TalkHub.class.getDeclaredField("instance");
    hub.setAccessible(true);
    hub.set(null, null);
    prefs = app.getSharedPreferences("settings", 0);
    prefs.edit().clear().putString("cloudHost", a.getString("host")).putString("accessMode", "cloud").putString("talkMine", langs[0]).putString("talkTheirs", langs[1]).commit();
    JSONObject in = Cloud.call("POST", a.getString("host"), "/v1/login", new JSONObject().put("name", a.getString("name")).put("password", a.getString("password")).put("device", "test"), null);
    java.lang.reflect.Field token = Cloud.class.getDeclaredField("token");
    token.setAccessible(true);
    token.set(null, in.getString("token"));
  }

  @org.junit.After
  public void out() {
    if (app != null) say("signed out: '" + Cloud.signOut() + "'");
  }

  private static void say(String s) {
    System.out.println("REAL " + s);
  }

  private long left() throws Exception {
    return Cloud.account().getJSONObject("credits").getLong("left");
  }

  @Test
  public void account() throws Exception {
    say("account " + Cloud.account());
    say("usage days " + Cloud.usage(7).getJSONArray("days").length() + ", devices " + Cloud.devices().getJSONArray("devices").length());
    long before = left();
    OpenRouter.Result r = new OpenRouter(app, "dictate").transcribe(AudioFiles.wav(Arrays.copyOf(sound, 32_000 * 6)), Profile.DEFAULT_MODEL, List.of("Bahnhof"));
    say("dictated: " + r.text() + " cost " + r.cost());
    assertTrue(r.text(), r.text().contains("Bahnhof"));
    say("models " + TextModel.catalog(OpenRouter.models()).size());
    say("decision " + Jev.ask(app, "Nimm meine Wohnungsbewerbung und passe sie an", List.of("Wohnungsbewerbung", "Rechnung")));
    TextModel.Refined f = refine();
    say("refined: " + f);
    Voice.Prepared p = new Voice(app).prepare(TalkReader.choice(app), "Buenos días.", 15_000);
    say("voice ready " + p.ready() + " " + p.fallback());
    assertTrue(p.fallback(), p.ready());
    say("credits " + before + " -> " + left());
  }

  private TextModel.Refined refine() throws Exception {
    return TextModel.process(app, "Äh, schreib Anna, dass ich, äh, morgen erst um zehn komme.", new org.json.JSONArray(), TextModel.DEFAULT_PROMPT, "", "");
  }

  @Test
  public void soniox() throws Exception {
    talk("soniox");
  }

  @Test
  public void scribe() throws Exception {
    talk("scribe");
  }

  private void until(String what, int ms, BooleanSupplier done) throws Exception {
    long end = System.currentTimeMillis() + ms;
    while (!done.getAsBoolean()) {
      if (System.currentTimeMillis() > end) throw new AssertionError("not in time: " + what);
      Thread.sleep(20);
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20));
    }
  }

  private void talk(String service) throws Exception {
    prefs.edit().putString("talkService", service).commit();
    long before = left();
    TalkHub hub = TalkHub.get(app);
    TalkSession s = hub.start(new Talk.Config(false, langs[0], langs[1], Talk.Role.valueOf(env("DD_REAL_ROLE", "HELPER")), false, 2000));
    android.app.Activity screen = System.getenv("DD_REAL_PICTURES") == null ? null : org.robolectric.Robolectric.buildActivity(TalkActivity.class, new android.content.Intent().putExtra("listen", false)).setup().get();
    until("listening", 15_000, () -> s.view().state() == TalkSession.State.LISTENING);
    byte[] piece = new byte[640];
    long t0 = System.nanoTime();
    for (int i = 0; i + 640 <= sound.length; i += 640) { // As fast as someone talks.
      System.arraycopy(sound, i, piece, 0, 640);
      s.audio(piece, 640);
      if (screen != null && i / 640 % 50 == 49) ScreensTest.shoot(screen.getWindow().getDecorView(), String.format(java.util.Locale.ROOT, "real-%s-%03d", service, i / 32_000 + 1));
      long ahead = t0 + (i / 640 + 1) * 20_000_000L - System.nanoTime();
      if (ahead > 0) Thread.sleep(ahead / 1_000_000, (int) (ahead % 1_000_000));
    }
    long end = System.currentTimeMillis();
    s.end();
    until("ended", 20_000, () -> hub.session == null);
    say(service + " ended after " + (System.currentTimeMillis() - end) + " ms; problem '" + s.view().problem() + "' notice '" + s.view().notice() + "'");
    int lines = 0, open = 0;
    for (Talk.Item i : s.items()) {
      if (i.kind == Talk.Kind.LINE) {
        lines++;
        if (i.failed || i.tr == null) open++;
      }
      say(service + " " + i.kind + " " + i.who + " " + i.lang + " | " + i.text + " | " + i.tr + (i.kind == Talk.Kind.NOTE ? i.mine + " / " + i.theirs : ""));
    }
    say(service + " credits " + before + " -> " + left());
    assertTrue("lines", lines > 0);
    assertEquals("without a translation", 0, open);
    LiveTranscript.Transcript kept = hub.load(hub.ended);
    assertTrue("kept on the phone", kept.turns().size() > 0);
  }
}
