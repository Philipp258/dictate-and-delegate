package app.driftdictation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ComponentName;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.TextView;
import java.time.Duration;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

/** The camera button: the app's own pages can be taken, and a missing permission is one tap away. */
@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = 35, application = UpgradeTest.Phone.class, qualifiers = "w412dp-h892dp-notnight-420dpi")
public class ScreenshotTest {
  private final Application app = RuntimeEnvironment.getApplication();

  private static boolean hidden(MainActivity a) {
    return (a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0;
  }

  @Test
  public void itsOwnPagesAreSeenOnlyForThePicture() {
    assertNull("the app isn't on the screen", MainActivity.uncover());
    ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
    MainActivity a = c.get();
    a.show("activity");
    assertTrue(hidden(a));
    Runnable cover = MainActivity.uncover();
    assertNotNull(cover);
    assertFalse(hidden(a));
    a.show("note"); // Another page comes up meanwhile.
    assertFalse(hidden(a));
    cover.run();
    assertTrue(hidden(a));
    for (String keys : new String[] {"key", "anthropic", "soniox", "vercel", "cloud", "connect", "key1", "soniox1", "cloud1", "connect1"}) {
      a.show("activity");
      Runnable again = MainActivity.uncover();
      a.show(keys); // Also when it comes up just then.
      assertTrue(keys, hidden(a));
      assertTrue(keys, MainActivity.keys());
      again.run();
      assertTrue(keys, hidden(a));
      assertNull(keys, MainActivity.uncover());
      assertTrue(keys, hidden(a));
    }
    android.app.AlertDialog d = CloudPages.unseen(new android.app.AlertDialog.Builder(a).setMessage("a link"));
    assertTrue("a dialog with a link", (d.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
    d.dismiss();
    a.show("setup");
    assertFalse(MainActivity.keys());
    assertNull("nothing is hidden there", MainActivity.uncover());
    a.show("activity");
    c.pause().stop();
    assertNull("another app is on the screen", MainActivity.uncover());
    assertTrue(hidden(a));
  }

  private static TextView find(View v, String start) {
    if (v.getVisibility() != View.VISIBLE) return null;
    if (v instanceof TextView t && t.getText().toString().startsWith(start)) return t;
    if (v instanceof ViewGroup g)
      for (int i = 0; i < g.getChildCount(); i++) {
        TextView t = find(g.getChildAt(i), start);
        if (t != null) return t;
      }
    return null;
  }

  private static Object of(ChatPanel p, String field) throws Exception {
    java.lang.reflect.Field f = ChatPanel.class.getDeclaredField(field);
    f.setAccessible(true);
    return f.get(p);
  }

  private void saysAndLeads(ChatPanel p, String text) throws Exception {
    assertEquals(text, of(p, "message"));
    ((Runnable) of(p, "messageTap")).run();
    assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, Shadows.shadowOf(app).getNextStartedActivity().getAction());
  }

  @Test
  public void aMissingPermissionIsOneTapAway() throws Exception {
    TalkAccessibility.instance = null;
    ChatPanel p = new ChatPanel(app, ChatHub.get(app));
    p.screenshot();
    saysAndLeads(p, "No screenshot: the Accessibility permission is off. Tap to switch it on.");
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(9));
    assertEquals("", of(p, "message"));

    // Switched on, but its service doesn't come: first it is waited for.
    Settings.Secure.putString(app.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, new ComponentName(app, TalkAccessibility.class).flattenToString());
    Settings.Secure.putInt(app.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
    assertTrue(TalkAccessibility.enabled(app));
    p.screenshot();
    p.screenshot();
    assertEquals("One moment…", of(p, "message"));
    assertEquals("once, and from the tap on", 1, taking());
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));
    assertEquals("One moment…", of(p, "message"));
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2500));
    saysAndLeads(p, "No screenshot: switch the Accessibility permission off and on. Tap to open it.");
    assertEquals("nobody waits for it", 0, taking());
  }

  private static int taking() throws Exception {
    java.lang.reflect.Field f = Attachments.class.getDeclaredField("TAKING");
    f.setAccessible(true);
    return ((java.util.Collection<?>) f.get(null)).size();
  }

  /** Every word of it can be read, in the window and in the bar, with large letters and in the longest language. */
  @Test
  public void theReasonIsReadInWhole() throws Exception {
    java.util.List<String> cut = new java.util.ArrayList<>();
    for (String lang : new String[] {"en", "de", "fr", "es", "it", "pt", "nl", "pl"}) {
      RuntimeEnvironment.setQualifiers("+" + lang);
      RuntimeEnvironment.setFontScale(1.3f);
      I18n.init(app);
      assertEquals(lang, lang.equals("en"), I18n.tr("No screenshot: the Accessibility permission is off. Tap to switch it on.").startsWith("No screenshot"));
      android.app.Activity stage = Robolectric.buildActivity(android.app.Activity.class).setup().get();
      int n = 0;
      for (String text :
          new String[] {
            "No screenshot: the app on the screen blocks them. Only that app can change it.",
            "No screenshot: switch the Accessibility permission off and on. Tap to open it.",
            "No screenshot: the Accessibility permission is off. Tap to switch it on.",
            "No screenshot: a key or password can be on this page."
          }) {
        n++;
        for (boolean bar : new boolean[] {false, true}) {
          ChatPanel p = new ChatPanel(app, ChatHub.get(app));
          java.lang.reflect.Method say = ChatPanel.class.getDeclaredMethod("say", String.class, boolean.class);
          say.setAccessible(true);
          say.invoke(p, I18n.tr(text), true);
          Chat c = new Chat();
          ChatHub.Shown s = new ChatHub.Shown("x", c, new ChatSession.View(ChatSession.Phase.RECORDING, SpeechLine.State.OPEN, "", "", c, null, 0, true, 180, "", "", false, false, ""), false, "", "", false, 84_000, null);
          View w = p.look(s, false, bar);
          android.widget.FrameLayout under = new android.widget.FrameLayout(stage);
          under.addView(w, new android.widget.FrameLayout.LayoutParams(Math.round(348 * 2.625f), Math.round((bar ? 52 : 158) * 2.625f)));
          stage.setContentView(under);
          Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700));
          ScreensTest.shoot(w, "32-" + lang + n + (bar ? "-bar" : ""));
          TextView t = find(w, I18n.tr(text).substring(0, 12));
          assertNotNull(text, t);
          android.text.Layout l = t.getLayout();
          if (l.getEllipsisCount(l.getLineCount() - 1) > 0 || l.getHeight() > t.getHeight() + 2) cut.add(lang + n + bar + ": " + t.getText());
        }
      }
    }
    assertEquals(java.util.List.of(), cut);
  }
}
