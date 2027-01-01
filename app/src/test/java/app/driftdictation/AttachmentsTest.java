package app.driftdictation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AttachmentsTest {
  @Rule public TemporaryFolder dir = new TemporaryFolder();

  private File wait(String name) throws Exception {
    File f = new File(dir.getRoot(), "pending");
    f.mkdirs();
    Files.write(new File(f, name).toPath(), name.getBytes());
    Attachments.write(f, new ArrayList<>(List.of(new Attachments.Item("file", name, name, name.length()))));
    return f;
  }

  @Test
  public void whatIsAttachedLaterComesBesideWhatWasThere() throws Exception {
    File note = new File(dir.getRoot(), "note");
    Attachments.claim(wait("a.txt"), note);
    Attachments.claim(wait("b.txt"), note);
    assertEquals(List.of("a.txt", "b.txt"), Attachments.read(note).stream().map(Attachments.Item::name).toList());
    for (Attachments.Item i : Attachments.read(note)) assertEquals(i.name(), new String(Files.readAllBytes(new File(note, i.file()).toPath())));
    assertFalse(new File(dir.getRoot(), "pending").exists());
    Attachments.claim(new File(dir.getRoot(), "pending"), note);
    assertEquals("Nothing waits: nothing changes", 2, Attachments.read(note).size());
  }

  @Test(timeout = 20_000)
  public void aMessageWaitsForTheScreenshotThatBelongsToItButNotForever() throws Exception {
    Attachments.Taking one = Attachments.taking("");
    Attachments.claimTaking("q-1");
    Thread t = new Thread(() -> Attachments.await("q-1", 15_000));
    t.start();
    t.join(200);
    assertEquals("it waits", true, t.isAlive());
    Attachments.await("q-2", 15_000); // Not for another message's.
    Attachments.end(one);
    t.join(5_000);
    assertFalse(t.isAlive());

    Attachments.Taking slow = Attachments.taking("");
    Attachments.claimTaking("q-3");
    Attachments.await("q-3", 50);
    Attachments.await("q-3", 15_000); // It waits for the next message now.
    Attachments.end(slow);
  }

  @Test
  public void whatDidntGetThroughIsRemembered() throws Exception {
    Attachments.Item i = new Attachments.Item("image", "Screenshot", "1.jpg", 3, true, "chat", "message");
    assertEquals(i, Attachments.Item.of(i.json()));
    assertFalse(Attachments.Item.of(new Attachments.Item("image", "a", "b", 1).json()).lost());
  }
}
