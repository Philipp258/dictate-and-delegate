package app.driftdictation;

import static org.junit.Assert.*;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONArray;
import org.junit.Test;

/** What is kept of a recording of the screen, and what goes with it. */
public class ScreenVideoTest {
  private static Chat.Item said(String text, long from, String video) {
    Chat.Item i = new Chat.Item();
    i.text = text;
    i.from = from;
    i.to = from + 1000;
    i.video = video;
    return i;
  }

  @Test
  public void picturesThatAreThereAsAWholeAreFoundAfterTheAppWasKilled() throws Exception {
    File f = File.createTempFile("list", "");
    try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
      out.write(ScreenVideo.entry(5_000_000, 100, 1));
      out.write(ScreenVideo.entry(5_100_000, 50, 0));
      out.write(ScreenVideo.entry(5_200_000, 70, 0));
      out.write(new byte[] {1, 2, 3}); // Killed while it was written.
    }
    List<ScreenVideo.Frame> all = ScreenVideo.frames(f, 210); // And the third one's end is missing.
    assertEquals(List.of(new ScreenVideo.Frame(5_000_000, 0, 100, 1), new ScreenVideo.Frame(5_100_000, 100, 50, 0)), all);
    Files.delete(f.toPath());
    assertEquals(List.of(), ScreenVideo.frames(f, 0));
  }

  @Test
  public void wordsGoWithWhenTheyWereSaidInIt() throws Exception {
    JSONArray w = ScreenVideo.words(List.of(said("Before.", 2000, ""), said("Here, this order.", 23_000, "a"), said("Just begun", 9_900, "a"), said("Another.", 40_000, "b")), "a", 10_000, 72_000);
    assertEquals("[{\"at\":13000,\"text\":\"Here, this order.\"},{\"at\":0,\"text\":\"Just begun\"}]", w.toString().replaceAll("\\{\"text\":(\"[^\"]*\"),\"at\":(\\d+)\\}", "{\"at\":$2,\"text\":$1}"));
  }

  @Test
  public void aSyllableAtItsEdgeIsntPartOfIt() {
    assertFalse(ChatSession.within(0, 10_200, 10_000, Long.MAX_VALUE));
    assertTrue(ChatSession.within(0, 11_000, 10_000, Long.MAX_VALUE));
    assertTrue(ChatSession.within(10_050, 10_200, 10_000, 20_000));
    assertFalse(ChatSession.within(20_000, 21_000, 10_000, 20_000));
    assertFalse("its first picture isn't there yet", ChatSession.within(0, 1000, Long.MAX_VALUE, Long.MAX_VALUE));
  }

  @Test
  public void theVideoHasThePhonesOwnSizeAndStaysBelowTheLargest() {
    assertArrayEquals(new int[] {1080, 2424}, ScreenRecorder.size(1080, 2424));
    assertArrayEquals(new int[] {1080, 2404}, ScreenRecorder.size(1344, 2992));
    assertArrayEquals(new int[] {2424, 1080}, ScreenRecorder.size(2424, 1080));
    assertEquals(ScreenRecorder.BITS, ScreenRecorder.bits(1_000_000, 10_000));
    // Everything moves all the time: it still gets to ten minutes.
    long bytes = 0;
    for (long ms = 0; ms < ScreenVideo.MAX_MS; ms += 5_000) bytes += ScreenRecorder.bits(bytes, ms) / 8 * 5L;
    assertTrue("" + bytes, bytes < ScreenVideo.MAX_BYTES - 1_000_000);
  }

  @Test
  public void whatBelongsToItIsNotInWhatTheBuiltInAssistantIsTold() throws Exception {
    Chat c = new Chat();
    for (String text : new String[] {"Before.", "Kept back.", "Now this."}) {
      Chat.Item i = new Chat.Item();
      i.text = text;
      i.kept = text.startsWith("Kept");
      if (i.kept) i.video = "v";
      if (text.startsWith("Now")) i.request = "r-1";
      c.add(i);
    }
    String told = BuiltIn.messages(c, "r-1", n -> "", new org.json.JSONArray()).toString();
    assertTrue(told, told.contains("Before.") && told.contains("Now this.") && !told.contains("Kept back."));
  }
}
