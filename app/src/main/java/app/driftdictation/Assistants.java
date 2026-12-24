package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;

/**
 * The assistants: up to two, each behind its own link (Link). The second's settings and vault
 * entries carry the prefix "a2.". Each has the name it gives itself, or one the user picks, and a
 * colour, so the panel, calls and notes say where something goes. Nothing is routed by what was
 * said: the user picks the assistant on the panel, with the volume key that started the dictation
 * (down for the first, up for the second), or by the call they start.
 */
final class Assistants {
  private Assistants() {}

  static final int COUNT = 2;

  /** Settings, per assistant (key): its name. */
  static final String NAME = "assistantName";

  /** Settings: the other volume key (the one not set for the first) starts a dictation for the second. */
  static final String OTHER_KEY = "assistant2Key";

  /** The name of a setting or vault entry for an assistant: the first's as it always was. */
  static String key(int assistant, String name) {
    return assistant == 0 ? name : "a" + (assistant + 1) + "." + name;
  }

  /** Each assistant's colour on the app's light screens, and on the dark floating panels. */
  static final int[] COLOR = {0xff0b7a5e, 0xff5b47c7}, BRIGHT = {0xff28b89a, 0xff9d8cf5};

  static int color(int assistant) {
    return COLOR[clamp(assistant)];
  }

  static int bright(int assistant) {
    return BRIGHT[clamp(assistant)];
  }

  static int clamp(int assistant) {
    return Math.max(0, Math.min(COUNT - 1, assistant));
  }

  static String defaultName(int assistant) {
    return assistant == 0 ? tr("your assistant") : tr("your second assistant");
  }

  static String name(SharedPreferences prefs, int assistant) {
    String n = prefs.getString(key(assistant, NAME), "").trim();
    if (n.isEmpty()) n = prefs.getString(key(assistant, Link.NAME), "").trim();
    return n.isEmpty() ? defaultName(assistant) : n;
  }

  static String name(Context context, int assistant) {
    return name(context.getSharedPreferences("settings", Context.MODE_PRIVATE), assistant);
  }

  /** Every assistant's name, in order. */
  static String[] names(Context context) {
    String[] out = new String[COUNT];
    for (int a = 0; a < COUNT; a++) out[a] = name(context, a);
    return out;
  }

  static void setName(Context context, int assistant, String name) {
    context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(key(assistant, NAME), name.trim()).apply();
  }

  /**
   * Each assistant's mark on the panel's button: the first letter of its name (P, W), or the first two
   * when both start alike (Pe, Pr), or its number when even those match, so the two never look
   * the same.
   */
  static String[] initials(String[] names) {
    String[] one = new String[names.length], two = new String[names.length];
    for (int i = 0; i < names.length; i++) {
      String n = names[i] == null ? "" : names[i].trim();
      java.text.BreakIterator letters = java.text.BreakIterator.getCharacterInstance();
      letters.setText(n);
      int a = letters.first(), b = letters.next(), c = b == java.text.BreakIterator.DONE ? b : letters.next();
      one[i] = b == java.text.BreakIterator.DONE ? "" : n.substring(a, b).toUpperCase(java.util.Locale.ROOT);
      two[i] = c == java.text.BreakIterator.DONE ? one[i] : one[i] + n.substring(b, c).toLowerCase(java.util.Locale.ROOT);
    }
    return distinct(one) ? one : distinct(two) ? two : numbers(names.length);
  }

  private static boolean distinct(String[] marks) {
    java.util.Set<String> seen = new java.util.HashSet<>();
    for (String m : marks) if (m == null || m.isEmpty() || !seen.add(m)) return false;
    return true;
  }

  private static String[] numbers(int n) {
    String[] out = new String[n];
    for (int i = 0; i < n; i++) out[i] = String.valueOf(i + 1);
    return out;
  }

  /** The assistants with a link, in order. */
  static List<Integer> ready(Context context) {
    List<Integer> out = new ArrayList<>();
    for (int a = 0; a < COUNT; a++) if (Link.ready(context, a)) out.add(a);
    return out;
  }

  /** Settings from before 4.0.0, per assistant: the chat it was. All that is left of it: you had one. */
  private static final String BEFORE_LINKS = "chiefId";

  /** You had this assistant before the app went over to links, and it has none yet. */
  static boolean needsLink(SharedPreferences prefs, int assistant) {
    return !prefs.getString(key(assistant, BEFORE_LINKS), "").isEmpty() && prefs.getString(key(assistant, Link.HOST), "").isEmpty();
  }

  static boolean needsLink(Context context, int assistant) {
    return needsLink(context.getSharedPreferences("settings", Context.MODE_PRIVATE), assistant);
  }

  /** It has a link now, or you go on without it. */
  static void linkSettled(Context context, int assistant) {
    context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().remove(key(assistant, BEFORE_LINKS)).apply();
  }

  /** The assistants whose buttons are there: also those that need a new link, so pressing one says so. */
  static List<Integer> offered(Context context) {
    List<Integer> out = new ArrayList<>();
    for (int a = 0; a < COUNT; a++) if (Link.ready(context, a) || needsLink(context, a)) out.add(a);
    return out;
  }

  /** More than one assistant is set up: the panel, calls and notes name them. */
  static boolean several(Context context) {
    return ready(context).size() > 1;
  }

  /** The assistant a note went to (or goes to): its "assistant" field, the first for older notes. */
  static int of(org.json.JSONObject note) {
    return clamp(note.optInt("assistant", 0));
  }
}
