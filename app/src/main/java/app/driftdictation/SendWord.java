package app.driftdictation;

import android.content.SharedPreferences;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The send word: said at the end, it sends what you said so far, once Jev agrees it was meant to
 * (ChatSession). Here are the settings and the matching: whole words, also as speech models mishear them.
 */
final class SendWord {
  private SendWord() {}

  /** Settings: the words, the voice that reads aloud, and how long a voice model may take. */
  static final String SEND_WORDS = "hfSendWords", VOICE = "hfVoice", VOICE_WAIT_MS = "hfVoiceWaitMs";

  /**
   * One English word by default; the setting may hold several, comma-separated. "over" is also
   * ordinary speech ("until the concert is over"), so it only sends once Jev says you're done.
   */
  static final String DEFAULT_SEND = "over";

  static List<String> words(SharedPreferences prefs, String key, String fallback) {
    return list(prefs.getString(key, fallback));
  }

  /**
   * A voice model slower than this to send a reply's audio is given up for Android's voice:
   * Kokoro sometimes took 13 s. ElevenLabs answers in about half a second.
   */
  /** With a second request after 1 s (Voice), Android's voice is a rare last resort. */
  static final int DEFAULT_VOICE_WAIT_MS = 3000;

  static int voiceWaitMs(SharedPreferences prefs) {
    return Math.max(500, Math.min(60_000, prefs.getInt(VOICE_WAIT_MS, DEFAULT_VOICE_WAIT_MS)));
  }

  /** "over, send ,  senden" → [over, send, senden]: comma- or line-separated, blanks dropped. */
  static List<String> list(String setting) {
    List<String> out = new ArrayList<>();
    for (String w : (setting == null ? "" : setting).split("[,\\n]"))
      if (!normalize(w).isEmpty()) out.add(w.trim());
    return out;
  }

  // ------------------------------------------------------------------ keywords (unit-tested)

  /** Lower case, accents and punctuation gone, single spaces: "Das war's!" → "das wars". */
  static String normalize(String s) {
    String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
    n = n.toLowerCase(Locale.ROOT).replaceAll("['’`]", "").replaceAll("[^\\p{L}\\p{N}]+", " ");
    return n.trim();
  }

  /**
   * If the text ends with one of the words (a phrase of one or more words, as a whole word, case,
   * punctuation and accents ignored), the text without it; otherwise null. "Book the table. Over."
   * with [over] → "Book the table."
   */
  static String endsWith(String text, List<String> words) {
    String t = text == null ? "" : text;
    String norm = normalize(t);
    for (String w : words) {
      String nw = normalize(w);
      if (nw.isEmpty()) continue;
      if (norm.equals(nw) || norm.endsWith(" " + nw)) return cut(t, nw.split(" ").length);
    }
    return null;
  }

  /**
   * How many times in a row the text ends with one of the words: "…the two buses. Over. Over." with
   * [over] → 2, "…is over." → 1, none → 0. (The text sent keeps all but the last: "the period is
   * over. Over." keeps its sentence.)
   */
  static int endings(String text, List<String> words) {
    int n = 0;
    for (String t = endsWith(text, words); t != null; t = t.isEmpty() ? null : endsWith(t, words)) n++;
    return n;
  }

  /**
   * How the speech models wrote "over" when it was said to send ("…ship it on Monday, or.", "…still
   * there, Ova?"). A word at the very end that is one of these is a send-word candidate: Jev
   * decides whether it was meant to send.
   */
  static final java.util.Map<String, List<String>> HEARD_AS = java.util.Map.of("over", List.of("or", "ova", "ober", "offer"));

  /** The send words and how each may come out of the speech model. */
  static List<String> sendCandidates(List<String> words) {
    List<String> out = new java.util.ArrayList<>();
    for (String w : words) {
      out.add(w);
      out.addAll(HEARD_AS.getOrDefault(normalize(w), List.of()));
    }
    return out;
  }

  /**
   * Nothing but send words ("Over, over, over", also with a mishearing among them: "Over, or"):
   * never a message of its own. Mishearings alone ("offer or") are words of yours.
   */
  static boolean onlySendWords(String text, List<String> words) {
    java.util.Set<String> all = new java.util.HashSet<>(), exact = new java.util.HashSet<>();
    for (String w : sendCandidates(words)) all.add(normalize(w));
    for (String w : words) exact.add(normalize(w));
    String n = normalize(text);
    if (n.isEmpty()) return true;
    boolean said = false;
    for (String w : n.split(" ")) {
      if (!all.contains(w)) return false;
      said |= exact.contains(w);
    }
    return said;
  }

  /** The text without its last n words, and without the punctuation left before them. */
  private static String cut(String text, int n) {
    String t = text.replaceAll("[^\\p{L}\\p{N}]+$", "");
    for (int i = 0; i < n; i++) {
      t = t.replaceAll("[\\p{L}\\p{N}'’`]+$", "");
      if (i < n - 1) t = t.replaceAll("[^\\p{L}\\p{N}]+$", "");
    }
    return t.replaceAll("[\\s,;:–—-]+$", "").trim();
  }
}
