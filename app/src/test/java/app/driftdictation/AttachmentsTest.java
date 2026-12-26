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
}
