package app.driftdictation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * How a conversation is laid out: which lines make one bubble, and how a bubble is cut into short
 * pairs of original and translation that sit under each other (translator-behaviour.md, "On
 * screen"). No Android in here; how many characters fit in a line is told.
 */
final class TalkPieces {
  private TalkPieces() {}

  /** One pair: tr null: still on its way; "": it needs none. */
  record Pair(String text, String tr, String lang, String trLang, boolean live) {}

  /** What a bubble shows, in order: its pairs, small reactions, and lines that couldn't be translated (failed: their id). */
  record Row(List<Pair> pairs, Talk.Who who, boolean reaction, int failed) {}

  /** A bubble, or a note, gap or greeting (item). */
  static final class Block {
    /** Stays the same while it grows, for the view. */
    final String key;
    final Talk.Item item;
    Talk.Who who;
    boolean unsure, live, reading;
    Talk.Cut cut = Talk.Cut.NONE;
    final List<Talk.Item> lines = new ArrayList<>();
    final List<Row> rows = new ArrayList<>();

    private Block(String key, Talk.Item item) {
      this.key = key;
      this.item = item;
    }

    /** Everything it says, for copying. */
    String text() {
      StringBuilder b = new StringBuilder();
      for (Talk.Item i : lines) {
        if (b.length() > 0) b.append('\n');
        b.append(i.text);
        if (i.tr != null && !i.tr.isEmpty()) b.append('\n').append(i.tr);
      }
      return b.toString();
    }
  }

  /** o, t: characters that fit in a line of the original, and of the translation. */
  static List<Block> blocks(Talk.Snapshot s, int o, int t) {
    List<Block> out = new ArrayList<>();
    Block b = null;
    for (Talk.Item i : s.items()) {
      if (i.kind != Talk.Kind.LINE) {
        out.add(new Block("i" + i.id, i));
        b = null;
        continue;
      }
      if (b == null || b.lines.get(0).bubble != i.bubble) {
        b = new Block("b" + i.bubble, null);
        out.add(b);
      }
      b.lines.add(i);
    }
    Talk.Live l = s.live();
    if (l != null) {
      Talk.Item x = new Talk.Item();
      x.id = -1;
      x.text = l.text();
      x.lang = l.lang();
      x.who = l.who();
      x.unsure = l.unsure();
      x.voice = l.voice();
      x.reaction = l.reaction();
      x.tr = l.tr().isEmpty() ? null : l.tr();
      Block last = out.isEmpty() ? null : out.get(out.size() - 1);
      if (s.liveJoins() && last != null && last.item == null) b = last;
      else out.add(b = new Block("b" + (s.open() != 0 && s.liveJoins() ? s.open() : next(s)), null));
      b.lines.add(x);
      b.live = true;
    }
    for (Block k : out) if (k.item == null) fill(k, o, t);
    return out;
  }

  /** The number the bubble of the words being spoken will have: Talk counts turns up. */
  private static int next(Talk.Snapshot s) {
    int n = 0;
    for (Talk.Item i : s.items()) n = Math.max(n, i.turn);
    return n + 1;
  }

  private static void fill(Block b, int o, int t) {
    Talk.Item first = b.lines.get(0);
    for (Talk.Item i : b.lines) {
      if (!i.reaction) {
        first = i;
        break;
      }
    }
    b.who = first.who;
    b.unsure = first.unsure;
    for (Talk.Item i : b.lines) if (i.cut != Talk.Cut.NONE) b.cut = i.cut;
    for (Talk.Item i : join(b.lines, Math.min(o, t))) {
      List<Pair> pairs = new ArrayList<>();
      if (i.reaction) pairs.add(new Pair(i.text, i.tr == null ? "" : i.tr, i.lang, i.trLang, i.id < 0));
      else for (String[] p : split(i.text, i.failed ? "" : i.tr, o, t, i.id < 0)) pairs.add(new Pair(p[0], p[1], i.lang, i.trLang, i.id < 0));
      b.rows.add(new Row(pairs, i.who, i.reaction, i.failed ? i.id : 0));
    }
  }

  /** Lines of the same person and language joined while one of them is short and both fit in a line. */
  static List<Talk.Item> join(List<Talk.Item> lines, int max) {
    List<Talk.Item> out = new ArrayList<>();
    for (Talk.Item i : lines) {
      int k = out.size() - 1;
      if (!i.reaction) while (k >= 0 && out.get(k).reaction) k--;
      Talk.Item p = k < 0 ? null : out.get(k);
      boolean fits =
          p != null && !p.reaction && !i.reaction && !p.failed && !i.failed && i.id >= 0 && p.voice.equals(i.voice) && p.lang.equals(i.lang)
              && (Talk.realWords(p.text) <= 2 || Talk.realWords(i.text) <= 2) && p.text.length() + i.text.length() < max;
      if (!fits) {
        out.add(i);
        continue;
      }
      Talk.Item both = p.copy();
      both.text = p.text + " " + i.text;
      both.tr = p.tr == null || i.tr == null ? null : (p.tr + " " + i.tr).trim();
      if (both.trLang.isEmpty()) both.trLang = i.trLang;
      out.set(k, both);
    }
    return out;
  }

  // ------------------------------------------------------------------ cutting

  private static final Set<String> JOINERS =
      new HashSet<>(Arrays.asList("y e o u que porque pero cuando donde como si and or but because when where that which und oder aber weil wenn dass als et ou mais parce quand qui ve ama çünkü".split(" ")));

  /** Where a line may end: 3 sentence end, 2 comma, 1.5 before "and", 1 any space. */
  private record Mark(int at, double strength) {}

  private static List<Mark> marks(String text) {
    List<Mark> out = new ArrayList<>();
    for (int i = 0; i + 1 < text.length(); i++) {
      char c = text.charAt(i);
      if ("。！？".indexOf(c) >= 0) out.add(new Mark(i + 1, 3));
      else if ("，、；".indexOf(c) >= 0) out.add(new Mark(i + 1, 2));
      if (text.charAt(i + 1) != ' ') continue;
      int to = i + 2;
      while (to < text.length() && " .,;:!?".indexOf(text.charAt(to)) < 0) to++;
      String next = text.substring(Math.min(i + 2, text.length()), to).toLowerCase(java.util.Locale.ROOT);
      out.add(new Mark(i + 1, ".!?…".indexOf(c) >= 0 ? 3 : ",;:—–".indexOf(c) >= 0 ? 2 : JOINERS.contains(next) ? 1.5 : 1));
    }
    return out;
  }

  private static double bonus(Mark m) {
    return m.strength == 3 ? 0.45 : m.strength == 2 ? 0.3 : m.strength == 1.5 ? 0.15 : 0;
  }

  /** As many lines as it needs, about equally long, cut where speech pauses. */
  private static List<Mark> cuts(String text, int max) {
    List<Mark> marks = marks(text), out = new ArrayList<>();
    int start = 0;
    while (text.length() - start > max) {
      int rest = text.length() - start, n = (rest + max - 1) / max;
      double target = start + rest / (double) n;
      Mark best = null;
      for (int strict = 1; strict >= 0 && best == null; strict--)
        for (Mark m : marks) {
          if (m.at <= start + 6 || m.at - start > max || strict == 1 && text.length() - m.at > max * (n - 1)) continue;
          if (best == null || Math.abs(m.at - target) / max - bonus(m) < Math.abs(best.at - target) / max - bonus(best)) best = m;
        }
      if (best == null) break; // Nowhere to cut (no spaces): it wraps.
      out.add(best);
      start = best.at;
    }
    return out;
  }

  /** The matching places in the translation; -1: there is no good one. */
  private static int[] matching(String tr, int length, List<Mark> cuts) {
    List<Mark> marks = marks(tr);
    int[] out = new int[cuts.size()];
    int last = 0;
    for (int k = 0; k < cuts.size(); k++) {
      Mark c = cuts.get(k);
      double want = c.at / (double) length * tr.length();
      int left = cuts.size() - k - 1;
      Mark best = null;
      double score = 0;
      for (Mark m : marks) {
        if (m.at <= last + 2 || tr.length() - m.at <= 2 * left + 2 || Math.abs(m.at - want) >= tr.length() * 0.3) continue;
        double s = Math.abs(m.at - want) / tr.length() - (Math.floor(m.strength) == Math.floor(c.strength) ? 0.12 : 0) - (m.strength > 1 ? 0.03 : 0) - (m.strength == 1.5 && c.strength == 1.5 ? 0.1 : 0); // "y" belongs to "und".
        if (best == null || s < score) {
          best = m;
          score = s;
        }
      }
      out[k] = best == null ? -1 : best.at;
      if (best != null) last = best.at;
    }
    return out;
  }

  private static List<String> parts(String text, List<Integer> at) {
    List<String> out = new ArrayList<>();
    int a = 0;
    for (int p : at) {
      out.add(text.substring(a, p).trim());
      a = p;
    }
    out.add(text.substring(a).trim());
    return out;
  }

  private static List<Integer> places(List<Mark> marks) {
    List<Integer> out = new ArrayList<>();
    for (Mark m : marks) out.add(m.at);
    return out;
  }

  /** [original, translation] pairs: each original fits in a line, its translation cut at the matching place. */
  static List<String[]> split(String text, String tr, int o, int t, boolean live) {
    text = text.trim();
    double ratio = tr == null || tr.isEmpty() ? 1 : Math.max(1, tr.length() / (double) Math.max(1, text.length()));
    int max = Math.max(16, Math.min(o, (int) (t / ratio)));
    List<Mark> cuts = cuts(text, max);
    List<String[]> out = new ArrayList<>();
    if (cuts.isEmpty()) {
      out.add(new String[] {text, tr});
      return out;
    }
    if (tr == null || tr.isEmpty()) {
      for (String p : parts(text, places(cuts))) out.add(new String[] {p, tr});
      return out;
    }
    if (live) { // The translation comes behind the words: filled in from the top.
      List<String> os = parts(text, places(cuts)), ts = parts(tr, places(cuts(tr, t)));
      while (ts.size() > os.size()) {
        String x = ts.remove(ts.size() - 1);
        ts.set(ts.size() - 1, ts.get(ts.size() - 1) + " " + x);
      }
      for (int i = 0; i < os.size(); i++) out.add(new String[] {os.get(i), i < ts.size() ? ts.get(i) : null});
      return out;
    }
    int[] there = matching(tr, text.length(), cuts);
    List<Integer> a = new ArrayList<>(), b = new ArrayList<>();
    for (int i = 0; i < there.length; i++)
      if (there[i] >= 0) { // Without a matching place the two parts stay together.
        a.add(cuts.get(i).at);
        b.add(there[i]);
      }
    List<String> os = parts(text, a), ts = parts(tr, b);
    for (int i = 0; i < os.size(); i++) out.add(new String[] {os.get(i), ts.get(i)});
    // A translation much shorter than its original isn't chopped into single words under parts it doesn't belong to.
    for (int i = out.size() - 1; i > 0; i--) {
      String[] x = out.get(i - 1), y = out.get(i);
      if (Talk.realWords(y[1]) < 2 && Talk.realWords(y[0]) >= 3 || Talk.realWords(x[1]) < 2 && Talk.realWords(x[0]) >= 3) {
        out.set(i - 1, new String[] {x[0] + " " + y[0], (x[1] + " " + y[1]).trim()});
        out.remove(i);
      }
    }
    return out;
  }
}
