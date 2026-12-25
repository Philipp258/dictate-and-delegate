package app.driftdictation;

import static org.junit.Assert.*;

import java.util.List;
import org.junit.Test;

/** An answer's signs become what they mean; what is no sign stays. */
public class MarkdownTest {
  private static String runs(String text) {
    StringBuilder b = new StringBuilder();
    for (Markdown.Run r : Markdown.runs(text)) b.append('[').append(r.bold() ? "b" : "").append(r.italic() ? "i" : "").append(r.code() ? "c" : "").append(r.gone() ? "s" : "").append(r.link().isEmpty() ? "" : "<" + r.link() + ">").append(':').append(r.text()).append(']');
    return b.toString();
  }

  @Test
  public void stylesInALine() {
    assertEquals("[:The ][b:Thursday][: and ][i:maybe][: ][c:a_b * c][:.]", runs("The **Thursday** and *maybe* `a_b * c`."));
    assertEquals("[b:all ][bi:of][b: it]", runs("**all *of* it**"));
    assertEquals("[:see ][<https://example.org/a_b>:the page][: or ][<https://example.org/x>:https://example.org/x][:.]", runs("see [the page](https://example.org/a_b) or https://example.org/x."));
    assertEquals("[s:gone]", runs("~~gone~~"));
  }

  @Test
  public void whatIsNoSignStays() {
    for (String s : List.of("2 * 3 * 4 = 24", "snake_case_name", "a ** b", "**open", "5 < 6 and #1", "costs 3* or 4*")) assertEquals("[:" + s + "]", runs(s));
    assertEquals("[:*not*]", runs("\\*not\\*"));
    assertEquals("only pages open", "[:run]", runs("[run](javascript:x)"));
  }

  @Test
  public void linesAndLists() {
    List<Markdown.Line> l = Markdown.lines("## Plan\n- one\n  - two\n3. three\n> said\n---\n| a | b |\n|---|---|\n| 1 | 2 |\n```\n# code\n```\nend");
    assertEquals(
        List.of("HEADING Plan", "ITEM• one", "ITEM• two", "ITEM3. three", "QUOTE said", "RULE ", "ROW a  ·  b", "ROW 1  ·  2", "CODE # code", "TEXT end"), l.stream().map(x -> x.kind() + x.mark() + " " + x.text()).toList());
    assertEquals(1, l.get(2).depth());
  }

  @Test
  public void readAloudWithoutSigns() {
    assertEquals("Plan\none and two\n3. see the page", Markdown.plain("## Plan\n- **one** and `two`\n3. see [the page](https://example.org)"));
  }

  @Test
  public void thePiecesOfAnAnswerFindTheirLines() {
    assertEquals("One. Two.", Markdown.join("One.", "Two."));
    assertEquals("One:\n- a", Markdown.join("One:", "- a"));
    assertEquals("- a\n- b", Markdown.join("- a", "- b"));
    assertEquals("**Title**\nText", Markdown.join("**Title**", "Text"));
    assertEquals("One.\n\nTwo.", Markdown.join("One.\n\n", "Two."));
  }
}
