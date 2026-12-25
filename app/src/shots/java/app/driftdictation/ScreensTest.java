package app.driftdictation;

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
    for (String p : new String[] {"assistants", "builtin", "connect", "settings", "access", "cloud", "service", "models", "voices", "send", "words", "start", "sound", "templates", "usage", "activity"}) {
      a.show(p);
      shoot(a.getWindow().getDecorView(), "11-" + p);
    }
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
}
