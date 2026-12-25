package app.driftdictation;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.After;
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
 * The beta's screens as pictures, drawn by Android's own code on the computer. Not a phone: no
 * microphone, no other apps, emoji from another font. One picture per screen, in shots.dir.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 35, qualifiers = "w412dp-h892dp-night-420dpi")
public class ScreensTest {
  private static final File DIR = new File(System.getProperty("shots.dir", "build/shots"));
  private Context app;
  private SharedPreferences prefs;
  private SpeechLineTest.Server server;

  @Before
  public void start() throws Exception {
    //noinspection ResultOfMethodCallIgnored
    DIR.mkdirs();
    app = RuntimeEnvironment.getApplication();
    for (Class<?> c : new Class<?>[] {TalkHub.class, Transcripts.class}) { // Each picture from the start.
      java.lang.reflect.Field f = c.getDeclaredField("instance");
      f.setAccessible(true);
      f.set(null, null);
    }
    prefs = app.getSharedPreferences("settings", 0);
    prefs.edit().clear().commit();
    Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS);
    prefs.edit().putString("cloudHost", "127.0.0.1:1").putString("talkMine", "de").putString("talkTheirs", "es").putString("talkInto", "de").putBoolean("onboarded", true).putBoolean("askedNotifications", true).commit();
  }

  @After
  public void stop() throws Exception {
    if (server != null) server.close();
  }

  private static void idle(int ms) {
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
  }

  private static void until(String what, BooleanSupplier done) throws Exception {
    long end = System.currentTimeMillis() + 10_000;
    while (!done.getAsBoolean()) {
      if (System.currentTimeMillis() > end) throw new AssertionError("not in time: " + what);
      Thread.sleep(20);
      idle(50);
    }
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

  private static View find(View v, String text) {
    if (v instanceof TextView t && t.getText().toString().contains(text)) return t;
    if (v instanceof ViewGroup g)
      for (int i = 0; i < g.getChildCount(); i++) {
        View f = find(g.getChildAt(i), text);
        if (f != null) return f;
      }
    return null;
  }

  private static void tap(Activity a, String text) {
    View v = find(a.getWindow().getDecorView(), text);
    if (v == null) throw new AssertionError("not on screen: " + text);
    while (!v.hasOnClickListeners() && v.getParent() instanceof View p) v = p;
    v.performClick();
    idle(300);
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
    tap(a, "Get started");
    shoot(a.getWindow().getDecorView(), "02-access");
    tap(a, "With an invite.");
    shoot(a.getWindow().getDecorView(), "03-join");
    a.show("access1");
    idle(100);
    tap(a, "With your accounts");
    shoot(a.getWindow().getDecorView(), "04-key");
    a.show("soniox1");
    shoot(a.getWindow().getDecorView(), "05-soniox");
    a.show("allow1");
    shoot(a.getWindow().getDecorView(), "06-allow");
  }

  @Test
  public void joined() throws Exception {
    prefs.edit().putBoolean("onboarded", false).commit();
    cloud();
    MainActivity a = main();
    a.show("cloud1");
    shoot(a.getWindow().getDecorView(), "07-you-are-in");
  }

  @Test
  public void home() throws Exception {
    cloud();
    MainActivity a = main();
    shoot(a.getWindow().getDecorView(), "10-home");
    a.show("cloud");
    shoot(a.getWindow().getDecorView(), "11-cloud");
    a.show("settings");
    shoot(a.getWindow().getDecorView(), "12-settings");
    a.show("access");
    shoot(a.getWindow().getDecorView(), "13-access");
  }

  @Test
  public void choices() throws Exception {
    cloud();
    TalkActivity a = Robolectric.buildActivity(TalkActivity.class, new Intent().putExtra("listen", false)).setup().get();
    shoot(a.getWindow().getDecorView(), "20-conversation");
    tap(a, "More options");
    shoot(a.getWindow().getDecorView(), "21-more");
    TalkActivity b = Robolectric.buildActivity(TalkActivity.class, new Intent().putExtra("listen", true)).setup().get();
    shoot(b.getWindow().getDecorView(), "22-subtitles");
  }

  /** Real answers of the live service (made-up speech), sent by a stand-in for it. */
  private TalkActivity talk(boolean listen, int messages) throws Exception {
    server = new SpeechLineTest.Server();
    cloud();
    prefs.edit().putString("cloudHost", "127.0.0.1:" + server.port()).putBoolean("talkAloud", !listen).commit();
    TalkHub hub = TalkHub.get(app);
    if (hub.session != null) {
      hub.session.endNow();
      until("the last one over", () -> hub.session == null);
    }
    TalkActivity a = Robolectric.buildActivity(TalkActivity.class, new Intent().putExtra("listen", listen)).setup().get();
    hub.start(TalkHub.config(app, listen));
    until("connected", () -> server.connections.stream().anyMatch(c -> !c.texts.isEmpty())); // The voice warms up over the same server.
    SpeechLineTest.Got g = server.connections.stream().filter(c -> !c.texts.isEmpty()).findFirst().get();
    until("listening", () -> hub.session.view().state() == TalkSession.State.LISTENING);
    List<String> all = messages();
    for (String m : all.subList(0, Math.min(messages, all.size()))) {
      g.say(m);
      Thread.sleep(4);
      idle(30);
    }
    until("words", () -> !hub.session.view().talk().items().isEmpty());
    Thread.sleep(200);
    idle(500);
    return a;
  }

  private static List<String> messages() throws Exception {
    List<String> out = new java.util.ArrayList<>();
    org.json.JSONArray a = LiveSpeechTest.answers("soniox");
    for (int i = 0; i < a.length(); i++) out.add(a.getJSONArray(i).getJSONObject(1).toString());
    return out;
  }

  @Test
  public void conversation() throws Exception {
    TalkActivity a = talk(false, 100_000);
    shoot(a.getWindow().getDecorView(), "30-talk");
    TalkHub hub = TalkHub.get(app);
    TalkSession.View v = hub.session.view();
    TalkOverlay o = new TalkOverlay(Robolectric.setupService(TalkService.class), hub);
    View box = o.look(v);
    int w = Math.round(396 * 2.625f), h = Math.round(230 * 2.625f);
    android.app.Activity screen = Robolectric.buildActivity(android.app.Activity.class).setup().get();
    screen.setContentView(box, new android.view.ViewGroup.LayoutParams(w, h));
    for (int i = 0; i < 3; i++) {
      idle(300);
      o.look(v);
    }
    idle(500);
    shoot(box, "31-floating");
    server.close();
    for (SpeechLineTest.Got g : server.connections) g.socket.close();
    until("broken", () -> hub.session.view().state() == TalkSession.State.RETRYING);
    shoot(a.getWindow().getDecorView(), "32-no-connection");
    hub.session.pause();
    until("paused", () -> hub.session.view().state() == TalkSession.State.PAUSED);
    shoot(a.getWindow().getDecorView(), "33-paused");
    hub.session.endNow();
    until("ended", () -> hub.session == null);
    shoot(a.getWindow().getDecorView(), "34-over");
    TranscriptActivity l = Robolectric.buildActivity(TranscriptActivity.class, new Intent().putExtra("list", true)).setup().get();
    until("listed", () -> find(l.getWindow().getDecorView(), "Español") != null);
    shoot(l.getWindow().getDecorView(), "35-list");
  }

  /** A correction and a helper's note, put in by hand: the recorded answers hold none. */
  @Test
  public void notes() throws Exception {
    TalkActivity a = talk(false, 100_000);
    TalkSession s = TalkHub.get(app).session;
    java.lang.reflect.Field f = TalkSession.class.getDeclaredField("talk");
    f.setAccessible(true);
    int last = s.view().talk().items().size() - 1;
    synchronized (s) {
      Talk t = (Talk) f.get(s);
      t.note(0, last, "Müde sein ist ein Zustand", "Es un estado", "both", "soy muy cansado", "estoy muy cansado", "es");
      t.note(0, last, "", "", "both", "Muskelkater", "agujetas", "es");
      t.note(0, last, "Der Zug braucht etwa zwei Stunden.", "El tren tarda unas dos horas.", "both");
    }
    idle(1500);
    shoot(a.getWindow().getDecorView(), "37-notes");
    TalkHub.get(app).session.endNow();
  }

  @Test
  public void middle() throws Exception {
    TalkActivity a = talk(false, 60);
    shoot(a.getWindow().getDecorView(), "36-first-words");
    TalkHub.get(app).session.endNow();
  }

  @Test
  public void subtitles() throws Exception {
    TalkActivity a = talk(true, 100_000);
    shoot(a.getWindow().getDecorView(), "40-subtitles");
    TalkHub.get(app).session.endNow();
  }

  @Test
  @Config(qualifiers = "w412dp-h892dp-notnight-420dpi")
  public void light() throws Exception {
    TalkActivity a = talk(false, 100_000);
    shoot(a.getWindow().getDecorView(), "50-light-talk");
    TalkHub.get(app).session.endNow();
    shoot(main().getWindow().getDecorView(), "51-light-home");
  }
}
