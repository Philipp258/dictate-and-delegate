package app.driftdictation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import java.io.File;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Which message a screenshot goes along with, on the phone's own files. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = UpgradeTest.Phone.class)
public class AttachmentsWaitTest {
  private final Context app = RuntimeEnvironment.getApplication();
  private final Attachments a = new Attachments(app);

  private static List<String> names(List<Attachments.Item> l) {
    return l.stream().map(Attachments.Item::name).toList();
  }

  private Attachments.Taken shot(Attachments.Taking t, String name) throws Exception {
    Attachments.Taken what = a.taken(t, name, Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));
    Attachments.end(t);
    return what;
  }

  @Test
  public void aPictureGoesOnlyWithItsOwnRecording() throws Exception {
    a.deleteAll();
    a.keepApart("one");
    shot(Attachments.taking("one"), "Sent");
    a.claimPending("one-1");
    Attachments.Taking late = Attachments.taking("one");
    // It doesn't get through while the recording goes on: it waits for what is said next there.
    assertTrue(a.lost("one", "one-1", List.of("Sent"), true));
    assertEquals(List.of("Sent"), names(a.pending()));
    a.share("one-1", "one-2"); // Sent again: it needn't wait any more.
    assertEquals(List.of(), names(a.pending()));
    assertFalse(a.of("one-2").get(0).lost());

    a.keepApart("two");
    assertFalse("not for what is said here", a.lost("one", "one-1", List.of("Sent"), true));
    assertEquals(Attachments.Taken.APART, shot(late, "Late"));
    assertEquals(List.of(), names(a.pending()));
    assertEquals(List.of("Sent", "Late"), names(a.of("one")));

    // Stopped without words, then an older chat is given to an assistant.
    assertEquals(Attachments.Taken.WAITS, shot(Attachments.taking("two"), "Mine"));
    a.addText("whatever comes next");
    a.claimPending("old-3");
    assertEquals(List.of("whatever comes next"), names(a.of("old-3")));
    assertEquals(List.of("Mine"), names(a.pending()));
    a.claimPending("two-1");
    assertEquals(1, a.binaries("two-1").size());

    // Written down after Stop, and there were no words.
    assertEquals(new Attachments.Back(true, true), a.back("two", "two-1"));
    assertEquals(List.of("Mine"), names(a.pending()));
    a.claimPending("two-1");
    a.keepApart("three");
    assertEquals(new Attachments.Back(true, false), a.back("two", "two-1"));
    assertEquals(List.of(), names(a.pending()));
    assertEquals(List.of("Mine"), names(a.of("two")));
    assertEquals(new Attachments.Back(false, true), a.back("three", "three-1"));
  }

  @Test
  public void aLeftoverWithoutItsFileStopsNothing() throws Exception {
    a.deleteAll();
    a.keepApart("one");
    shot(Attachments.taking("one"), "Gone");
    assertTrue(new File(app.getNoBackupFilesDir(), "attachments/pending/" + a.pending().get(0).file()).delete());
    a.keepApart("two");
    assertEquals(List.of(), names(a.pending()));
  }
}
