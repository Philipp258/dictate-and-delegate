package app.driftdictation;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.URLSpan;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** An assistant's answer as it's meant: bold, headings, lists, code and links instead of their signs. What isn't known stays as it was written. */
final class Markdown {
  private Markdown() {}

  enum Kind {
    TEXT,
    HEADING,
    ITEM,
    QUOTE,
    CODE,
    ROW,
    RULE
  }

  /** A line. mark: a list item's "•" or "3."; depth: how far in it is. */
  record Line(Kind kind, String mark, int depth, String text) {}

  /** A stretch of a line: its style's signs taken away. link "" none. */
  record Run(String text, boolean bold, boolean italic, boolean code, boolean gone, String link) {}

  private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.*?)\\s*#*$"), ITEM = Pattern.compile("^(\\s*)(?:([-*+•])|(\\d{1,3})[.)])\\s+(.*)$"), QUOTE = Pattern.compile("^\\s{0,3}>\\s?(.*)$"),
      RULE = Pattern.compile("^\\s{0,3}([-*_])(?:\\s*\\1){2,}\\s*$"), FENCE = Pattern.compile("^\\s*(```|~~~).*$"), ROW = Pattern.compile("^\\s*\\|.*\\|\\s*$"), BETWEEN = Pattern.compile("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$");
  private static final Pattern INLINE =
      Pattern.compile(
          "`([^`\\n]+)`|!?\\[([^\\]\\n]*)\\]\\((\\S+?)(?:\\s+\"[^\"]*\")?\\)|<(https?://[^>\\s]+)>|(https?://[^\\s<>]*[^\\s<>.,;:!?)\\]'\"*_])"
              + "|(?<!\\\\)\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*|(?<![\\w_])__(?=\\S)(.+?)(?<=\\S)__(?![\\w_])|~~(?=\\S)(.+?)(?<=\\S)~~|(?<![*\\w\\\\])\\*(?=[^\\s*])(.+?)(?<=[^\\s*])\\*(?![*\\w])|(?<![\\w_\\\\])_(?=[^\\s_])(.+?)(?<=[^\\s_])_(?![\\w_])");

  static List<Line> lines(String text) {
    List<Line> out = new ArrayList<>();
    boolean code = false;
    for (String l : text.strip().split("\\r?\\n", -1)) {
      if (FENCE.matcher(l).matches()) {
        code = !code;
        continue;
      }
      Matcher m;
      if (code) out.add(new Line(Kind.CODE, "", 0, l));
      else if (RULE.matcher(l).matches()) out.add(new Line(Kind.RULE, "", 0, ""));
      else if ((m = HEADING.matcher(l)).matches()) out.add(new Line(Kind.HEADING, "", 0, m.group(1)));
      else if ((m = ITEM.matcher(l)).matches()) out.add(new Line(Kind.ITEM, m.group(3) == null ? "•" : m.group(3) + ".", Math.min(4, m.group(1).replace("\t", "  ").length() / 2), m.group(4)));
      else if ((m = QUOTE.matcher(l)).matches()) out.add(new Line(Kind.QUOTE, "", 0, m.group(1)));
      else if (ROW.matcher(l).matches()) {
        if (BETWEEN.matcher(l).matches()) continue;
        String row = l.strip();
        out.add(new Line(Kind.ROW, "", 0, row.substring(1, row.length() - 1).strip().replaceAll("\\s*(?<!\\\\)\\|\\s*", "  ·  ")));
      } else out.add(new Line(Kind.TEXT, "", 0, l));
    }
    return out;
  }

  static List<Run> runs(String text) {
    List<Run> out = new ArrayList<>();
    runs(text, false, false, false, "", out);
    return out;
  }

  private static void runs(String text, boolean bold, boolean italic, boolean gone, String link, List<Run> out) {
    Matcher m = INLINE.matcher(text);
    int at = 0;
    while (m.find()) {
      if (m.start() > at) out.add(new Run(bare(text.substring(at, m.start())), bold, italic, false, gone, link));
      at = m.end();
      if (m.group(1) != null) out.add(new Run(m.group(1), bold, italic, true, gone, link));
      else if (m.group(3) != null) runs(m.group(2).isEmpty() ? m.group(3) : m.group(2), bold, italic, gone, web(m.group(3)) ? m.group(3) : "", out);
      else if (m.group(4) != null || m.group(5) != null) {
        String url = m.group(4) != null ? m.group(4) : m.group(5);
        out.add(new Run(url, bold, italic, false, gone, link.isEmpty() ? url : link));
      } else if (m.group(6) != null || m.group(7) != null) runs(m.group(6) != null ? m.group(6) : m.group(7), true, italic, gone, link, out);
      else if (m.group(8) != null) runs(m.group(8), bold, italic, true, link, out);
      else runs(m.group(9) != null ? m.group(9) : m.group(10), bold, true, gone, link, out);
    }
    if (at < text.length()) out.add(new Run(bare(text.substring(at)), bold, italic, false, gone, link));
  }

  /** Only pages are opened from an answer. */
  private static boolean web(String url) {
    return url.regionMatches(true, 0, "https://", 0, 8) || url.regionMatches(true, 0, "http://", 0, 7);
  }

  private static String bare(String s) {
    return s.replaceAll("\\\\([\\\\`*_{}\\[\\]()#+.!|>~-])", "$1");
  }

  /** Without any signs, as it's read aloud. */
  static String plain(String text) {
    StringBuilder b = new StringBuilder();
    for (Line l : lines(text)) {
      if (l.kind() == Kind.RULE) continue;
      if (b.length() > 0) b.append('\n');
      if (l.kind() == Kind.ITEM && !l.mark().equals("•")) b.append(l.mark()).append(' ');
      if (l.kind() == Kind.CODE) b.append(l.text());
      else for (Run r : runs(l.text())) b.append(r.text());
    }
    return b.toString().strip();
  }

  private static final Pattern BLOCK = Pattern.compile("^(#{1,6}\\s|[-*+•]\\s|\\d{1,3}[.)]\\s|>\\s|\\||```|~~~)"), TITLE = Pattern.compile("(?:^|\\n)(#{1,6}\\s[^\\n]*|\\*\\*[^\\n*]+\\*\\*)$");

  /** An answer comes in pieces, cut at sentences: the next one goes on in the line, unless it begins a line of its own. */
  static String join(String a, String b) {
    if (a.isBlank() || b.isBlank()) return a + b;
    if (a.endsWith("\n") || b.startsWith("\n")) return a + b;
    if (BLOCK.matcher(b).find() || TITLE.matcher(a.stripTrailing()).find()) return a.stripTrailing() + "\n" + b;
    return a.stripTrailing() + " " + b.stripLeading();
  }

  /** With its styles. px: a character's height; muted, soft: for quotes, and behind code. */
  static CharSequence shown(String text, float px, int muted, int soft) {
    SpannableStringBuilder b = new SpannableStringBuilder();
    boolean empty = false;
    for (Line l : lines(text)) {
      if (l.kind() == Kind.TEXT && l.text().isBlank()) {
        empty = b.length() > 0;
        continue;
      }
      if (b.length() > 0) b.append('\n');
      if (empty) {
        // Half a line between paragraphs.
        int gap = b.length();
        b.append('\n');
        b.setSpan(new RelativeSizeSpan(0.45f), gap, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        empty = false;
      }
      int start = b.length();
      if (l.kind() == Kind.ITEM) b.append(l.mark()).append("\u00a0");
      if (l.kind() == Kind.CODE) b.append(l.text().isEmpty() ? " " : l.text());
      else if (l.kind() == Kind.RULE) b.append("———");
      else
        for (Run r : runs(l.text())) {
          int from = b.length();
          b.append(r.text());
          if (r.bold() || r.italic()) span(b, new StyleSpan(r.bold() ? r.italic() ? Typeface.BOLD_ITALIC : Typeface.BOLD : Typeface.ITALIC), from);
          if (r.code()) code(b, from, soft);
          if (r.gone()) span(b, new StrikethroughSpan(), from);
          if (!r.link().isEmpty()) span(b, new URLSpan(r.link()), from);
        }
      switch (l.kind()) {
        case HEADING -> {
          span(b, new StyleSpan(Typeface.BOLD), start);
          span(b, new RelativeSizeSpan(1.08f), start);
        }
        case ITEM -> span(b, new LeadingMarginSpan.Standard(Math.round(px * 1.1f * l.depth()), Math.round(px * (1.1f * l.depth() + (l.mark().equals("•") ? 0.75f : 1.2f)))), start);
        case QUOTE -> {
          span(b, new ForegroundColorSpan(muted), start);
          span(b, new LeadingMarginSpan.Standard(Math.round(px * 0.8f)), start);
        }
        case CODE -> code(b, start, soft);
        case RULE -> span(b, new ForegroundColorSpan(muted), start);
        default -> {}
      }
    }
    return b;
  }

  private static void code(SpannableStringBuilder b, int from, int soft) {
    span(b, new TypefaceSpan("monospace"), from);
    span(b, new RelativeSizeSpan(0.92f), from);
    span(b, new BackgroundColorSpan(soft), from);
  }

  private static void span(SpannableStringBuilder b, Object what, int from) {
    if (b.length() > from) b.setSpan(what, from, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
  }
}
