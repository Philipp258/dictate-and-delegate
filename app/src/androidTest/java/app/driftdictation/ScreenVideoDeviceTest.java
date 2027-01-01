package app.driftdictation;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.Intent;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The screen recorded for real: by the buttons in the window over Android's own settings, with Android's
 * encoder, and sent to a made-up assistant. The videos stay in the app's external files, to be looked at.
 * For a build whose speech services are at addresses that answer nothing. Slow on a simulated phone.
 */
@RunWith(AndroidJUnit4.class)
public class ScreenVideoDeviceTest {
  private static final long LONG = 240_000;
  private final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
  private final UiDevice phone = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());

  private static void say(String what) {
    Log.e("ScreenVideoTest", what); // Errors are all a light phone keeps.
  }

  private static void shell(String command) throws Exception {
    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().getUiAutomation().executeShellCommand(command))) {
      in.readAllBytes();
    }
  }

  private static void until(String what, BooleanSupplier is) throws Exception {
    long end = System.currentTimeMillis() + LONG;
    while (!is.getAsBoolean()) {
      if (System.currentTimeMillis() > end) fail("never: " + what);
      Thread.sleep(200);
    }
    say(what);
  }

  private void tap(BySelector what) throws Exception {
    UiObject2 o = phone.wait(Until.findObject(what), LONG);
    assertNotNull("not on the screen: " + what, o);
    o.click();
    say("tapped " + what);
  }

  /** How long it is, in µs, and how many pictures it has. */
  private static long[] look(File video) throws Exception {
    MediaExtractor x = new MediaExtractor();
    x.setDataSource(video.getPath());
    assertEquals("no sound in it", 1, x.getTrackCount());
    MediaFormat f = x.getTrackFormat(0);
    x.selectTrack(0);
    long n = 0;
    for (; x.getSampleTime() >= 0; n++) x.advance();
    x.release();
    say(video.getName() + ": " + f.getInteger(MediaFormat.KEY_WIDTH) + "x" + f.getInteger(MediaFormat.KEY_HEIGHT) + ", " + f.getLong(MediaFormat.KEY_DURATION) / 1000 + " ms, " + n + " pictures, " + video.length() + " bytes");
    return new long[] {f.getLong(MediaFormat.KEY_DURATION), n};
  }

  @Test
  public void recordedKeptAndSent() throws Exception {
    assertTrue(BuildConfig.SONIOX_URL.startsWith("ws://127.0.0.1") && BuildConfig.OPENROUTER_URL.startsWith("http://127.0.0.1"));
    String me = app.getPackageName();
    for (String p : new String[] {"RECORD_AUDIO", "POST_NOTIFICATIONS"}) shell("pm grant " + me + " android.permission." + p);
    for (String op : new String[] {"SYSTEM_ALERT_WINDOW", "PROJECT_MEDIA"}) shell("appops set " + me + " " + op + " allow");
    app.getSharedPreferences("settings", 0).edit().putBoolean("onboarded", true).putBoolean("askedNotifications", true).putString("talkMine", "en").putString("talkService", TalkAccess.SONIOX).putString("fallbackModel", "none").commit();
    new Vault(app).put(OpenRouter.KEY, "sk-or-v1-made-up");
    new Vault(app).put(TalkAccess.SONIOX_KEY, "made-up");
    ScreenRecorder.FIRST_MS = LONG;
    File out = app.getExternalFilesDir("screen");
    try (FakeLink link = new FakeLink()) {
      link.accepts.put("recording");
      assertEquals("Ada", Link.connect(app, 0, link.link()));
      app.startActivity(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      assertTrue(phone.wait(Until.hasObject(By.pkg(me)), LONG));
      app.startForegroundService(new Intent(app, ChatService.class).setAction(ChatService.START).putExtra("assistant", 0).putExtra("goOn", ""));
      ChatHub hub = ChatHub.get(app);
      until("it records", () -> hub.now != null && hub.now.ms() > 0);
      String id = hub.now.id;
      app.startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      tap(By.desc(I18n.tr("Record the screen")));
      until("the screen too", () -> hub.now.screen != null && hub.now.screen.sound() != Long.MAX_VALUE);
      ScreenVideo v = hub.now.screen;
      int w = phone.getDisplayWidth(), h = phone.getDisplayHeight();
      long end = System.currentTimeMillis() + 60_000;
      for (int n = 0; System.currentTimeMillis() < end; n++) {
        shell("input swipe " + w / 2 + " " + h * (n % 4 < 2 ? 8 : 5) / 10 + " " + w / 2 + " " + h * (n % 4 < 2 ? 5 : 8) / 10 + " 600");
        Thread.sleep(4_000);
      }
      // As it is now, the app could be closed.
      File dir = v.list().getParentFile(), cut = new File(dir.getParentFile(), "10000000-0000-4000-8000-000000000001");
      assertTrue(cut.mkdir());
      for (String f : new String[] {"about.json", "list", "pictures"}) Files.copy(new File(dir, f).toPath(), new File(cut, f).toPath());
      tap(By.desc(I18n.tr("The screen is being recorded. Stop that")));
      until("it waits", () -> ScreenVideo.waiting(app, id) == v);
      assertEquals("", v.why());
      assertTrue("the call goes on", hub.now != null && !hub.now.stopped);
      assertEquals(0, link.uploads);
      tap(By.text(I18n.tr("Send")));
      until("it's sent", () -> !link.taken("said").isEmpty());
      JSONObject file = link.taken("said").get(0).getJSONArray("files").getJSONObject(0);
      say(file.toString());
      assertEquals(v.ms(), file.getJSONObject("recording").getLong("ms"));
      File sent = new File(out, "sent.mp4"), kept = new File(out, "cut-off.mp4");
      Files.write(sent.toPath(), link.files.get(file.getString("file")));
      long[] is = look(sent);
      assertEquals("as long as it was recorded", v.ms() / 1000.0, is[0] / 1e6, 1.5);
      hub.stop("");
      until("stopped", () -> hub.now == null);

      java.lang.reflect.Field loaded = ScreenVideo.class.getDeclaredField("loaded");
      loaded.setAccessible(true);
      loaded.set(null, ""); // As after a start.
      ScreenVideo.settle(app);
      ScreenVideo half = ScreenVideo.get(app, cut.getName());
      assertEquals(ScreenVideo.State.WAITS, half.state());
      assertFalse(half.why().isEmpty());
      Files.copy(half.video().toPath(), kept.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      assertTrue(look(kept)[1] > 1);
    } finally {
      ScreenVideo.deleteAll(app);
      Link.forget(app, 0);
    }
  }
}
