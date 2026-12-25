package app.driftdictation;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** How a conversation is laid out: bubbles, and pairs of original and translation. */
public class TalkPiecesTest {
  private static Talk talk(boolean aloud) {
    return new Talk(new Talk.Config(false, "de", "es", Talk.Role.NONE, aloud, 2000), new TalkTest.Recorder());
  }

  private static List<String> show(List<TalkPieces.Block> blocks) {
    List<String> out = new ArrayList<>();
    for (TalkPieces.Block b : blocks) {
      StringBuilder s = new StringBuilder(b.item != null ? b.item.kind.name() : b.key + " " + b.who);
      for (TalkPieces.Row r : b.rows) for (TalkPieces.Pair p : r.pairs()) s.append(r.reaction() ? " (" : " [").append(p.text()).append("|").append(p.tr()).append(r.reaction() ? ")" : "]");
      out.add(s.toString());
    }
    return out;
  }

  @Test
  public void aLongPieceIsCutWhereSpeechPausesAndTheTranslationWithIt() {
    String text = "Siga esta calle hasta el puente, después gire a la izquierda y ya verá la estación a la derecha.";
    String tr = "Gehen Sie diese Straße bis zur Brücke, biegen Sie dann links ab und Sie sehen den Bahnhof rechts.";
    List<String[]> p = TalkPieces.split(text, tr, 40, 40, false);
    assertEquals(3, p.size());
    assertEquals("Siga esta calle hasta el puente,", p.get(0)[0]);
    assertEquals("Gehen Sie diese Straße bis zur Brücke,", p.get(0)[1]);
    StringBuilder o = new StringBuilder(), t = new StringBuilder();
    for (String[] x : p) {
      assertTrue(x[0], x[0].length() <= 40);
      o.append(o.length() == 0 ? "" : " ").append(x[0]);
      t.append(t.length() == 0 ? "" : " ").append(x[1]);
    }
    assertEquals("nothing is left out", text, o.toString());
    assertEquals(tr, t.toString());
  }

  @Test
  public void andBelongsToAnd() {
    List<String[]> p = TalkPieces.split("Sí, claro. Siga esta calle hasta el puente y después gire a la izquierda.", "Ja, natürlich. Gehen Sie diese Straße bis zur Brücke und biegen Sie dann links ab.", 46, 60, false);
    assertEquals("Sí, claro. Siga esta calle hasta el puente", p.get(0)[0]);
    assertEquals("Ja, natürlich. Gehen Sie diese Straße bis zur Brücke", p.get(0)[1]);
  }

  @Test
  public void withoutSpacesItWraps() {
    assertEquals(1, TalkPieces.split("我想去车站但是我不知道怎么走请你告诉我好吗", "Ich", 10, 10, false).size());
    assertEquals(1, TalkPieces.split("Donaudampfschifffahrtsgesellschaftskapitän", null, 16, 16, false).size());
  }

  @Test
  public void whileSomeoneSpeaksTheTranslationFillsUpFromTheTop() {
    List<String[]> p = TalkPieces.split("Siga esta calle hasta el puente y después gire a la izquierda en la plaza", "Gehen Sie diese Straße", 30, 30, true);
    assertTrue(p.size() > 2);
    assertEquals("Gehen Sie diese Straße", p.get(0)[1]);
    assertNull(p.get(p.size() - 1)[1]);
  }

  @Test
  public void bubblesReactionsAndTheWordsBeingSpoken() {
    Talk t = talk(false);
    t.greeting(0, "Hallo", "Hola");
    t.line(1, "Zuerst gehen wir zum Hafen.", "de", "1", "Primero vamos al puerto.", null, 0, 1);
    t.line(2, "Sí.", "es", "2", "Ja.", null, 0, 1);
    t.partial(3, "Und danach in", "de", "1", "Y después a");
    List<TalkPieces.Block> b = TalkPieces.blocks(t.snapshot(), 60, 60);
    assertEquals(List.of("GREETING", "b1 ME [Zuerst gehen wir zum Hafen.|Primero vamos al puerto.] (Sí.|Ja.) [Und danach in|Y después a]"), show(b));
    assertTrue(b.get(1).live);
    t.partial(4, "¿Y el museo está", "es", "2", "");
    b = TalkPieces.blocks(t.snapshot(), 60, 60);
    assertEquals("someone else's words are a bubble of their own", "b2 THEM [¿Y el museo está|null]", show(b).get(2));
    t.line(5, "¿Y el museo está abierto?", "es", "2", "Und ist das Museum offen?", null, 1, 2);
    assertEquals("which keeps its key", "b2", TalkPieces.blocks(t.snapshot(), 60, 60).get(2).key);
  }

  @Test
  public void shortPiecesAreJoined() {
    Talk t = talk(false);
    t.line(1, "Danke.", "de", "1", "Gracias.", null, 0, 1);
    t.line(2, "Bis morgen dann, gegen acht.", "de", "1", "Hasta mañana, sobre las ocho.", null, 0, 1);
    assertEquals(List.of("b1 ME [Danke. Bis morgen dann, gegen acht.|Gracias. Hasta mañana, sobre las ocho.]"), show(TalkPieces.blocks(t.snapshot(), 60, 60)));
  }

  @Test
  public void aLineThatCouldNotBeTranslatedKeepsItsRow() {
    Talk t = talk(false);
    t.line(1, "Danke für alles heute.", "de", "1", null, null, 0, 1);
    t.notTranslated(2, t.items().get(0).id, false);
    TalkPieces.Block b = TalkPieces.blocks(t.snapshot(), 60, 60).get(0);
    assertEquals(t.items().get(0).id, b.rows.get(0).failed());
    assertEquals("Danke für alles heute.", b.text());
  }
}
