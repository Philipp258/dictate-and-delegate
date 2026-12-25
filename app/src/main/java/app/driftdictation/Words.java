package app.driftdictation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Counting and comparing spoken words. */
final class Words {
  private Words() {}

  /** Lowercase words without punctuation. */
  static List<String> of(String text) {
    List<String> out = new ArrayList<>();
    for (String w : (text == null ? "" : text).toLowerCase(Locale.ROOT).replace('’', '\'').split("[^\\p{L}\\p{M}\\p{N}'-]+")) if (!w.isEmpty() && !w.equals("-") && !w.equals("'")) out.add(w);
    return out;
  }

  /** Is this the beginning of what was there, with nothing changed but its end taken away? */
  static boolean begins(String was, String now) {
    List<String> a = of(was), b = of(now);
    if (b.isEmpty() || b.size() > a.size()) return false;
    int last = b.size() - 1;
    // Its last word may be half there again.
    return a.subList(0, last).equals(b.subList(0, last)) && (a.get(last).equals(b.get(last)) ? b.size() < a.size() : a.get(last).startsWith(b.get(last)));
  }

  /** Words longer than one letter. In scripts without spaces, two characters count as a word. */
  static int real(String text) {
    int n = 0;
    for (String w : of(text)) {
      if (w.codePoints().anyMatch(c -> Character.isIdeographic(c) || c >= 0x3040 && c <= 0x30ff)) n += (w.length() + 1) / 2;
      else if (w.length() > 1) n++;
    }
    return n;
  }

  private static final Set<String> REACTIONS =
      new HashSet<>(
          Arrays.asList(
              ("sí si ah aha ajá aja ahá mhm mmhm mmhmm mhmm mm mmm hm hmm hmmm uh uhm um umm huh uh-huh mm-hmm mhm-hmm okay ok oke okey okei "
                      + "vale claro ya yeah yes yep yup ja jaja jo joa genau achso ach so oh oh-oh eh ehm äh ähm öhm ahja ahh ohh oui ouais "
                      + "d'accord daccord evet tamam hı hıhı right sure exacto exactamente bueno vale-vale cierto verdad stimmt klar gut "
                      + "sì certo esatto sim pois tak tak dobrze да ага угу так")
                  .split("\\s+")));

  /** "Sí", "Mhm", "Okay, genau": what a listener says while someone else talks. */
  static boolean isReaction(String text) {
    List<String> w = of(text);
    return !w.isEmpty() && w.size() <= 3 && REACTIONS.containsAll(w);
  }

  /** What the microphone heard is what the phone is just reading aloud: most of its words are in it. */
  static boolean echo(String heard, String read) {
    List<String> h = of(heard);
    if (h.isEmpty() || read.isEmpty()) return false;
    Set<String> there = new HashSet<>(of(read));
    return h.stream().filter(there::contains).count() >= 0.7 * h.size();
  }

  /** "14:05". */
  static String clockTime(long ms) {
    java.time.LocalTime d = java.time.LocalTime.ofInstant(java.time.Instant.ofEpochMilli(ms), java.time.ZoneId.systemDefault());
    return String.format(java.util.Locale.ROOT, "%02d:%02d", d.getHour(), d.getMinute());
  }
}
