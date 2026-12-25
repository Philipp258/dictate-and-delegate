package app.driftdictation;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * A conversation as a saved transcript: whole (talk, for showing it as it was), and as plain turns,
 * so the list, the search and other versions of the app can read it. No Android in here.
 */
final class TalkKeep {
  private TalkKeep() {}

  static final String ME = "me", THEM = "them";

  static void put(LiveTranscript.Transcript t, Talk.Config c, List<Talk.Item> items) {
    List<LiveTranscript.Turn> turns = new ArrayList<>();
    for (Talk.Item i : items)
      switch (i.kind) {
        case LINE -> turns.add(new LiveTranscript.Turn(who(i), i.tr == null || i.tr.isEmpty() ? i.text : i.text + "\n" + i.tr, i.at));
        case GAP -> {
          if (i.lostMs > 0) turns.add(new LiveTranscript.Turn(LiveTranscript.GAP, LiveTranscript.gapText(i.from, i.to), i.at));
        }
        default -> {}
      }
    t.replace(turns, Talk.json(c, items));
  }

  private static String who(Talk.Item i) {
    return switch (i.who) {
      case ME -> ME;
      case THEM -> THEM;
      default -> "";
    };
  }

  /** Did anyone say anything? One without a word isn't kept. */
  static boolean any(List<Talk.Item> items) {
    for (Talk.Item i : items) if (i.kind == Talk.Kind.LINE) return true;
    return false;
  }

  /** "German ↔ Spanish", "into German", "German": with the languages' own names. */
  static String languages(Talk.Config c) {
    String mine = Languages.of(c.mine()).name();
    return c.listen() ? "→ " + mine : c.transcribeOnly() ? mine : mine + " ↔ " + Languages.of(c.theirs()).name();
  }

  /** English, as the transcripts' Markdown is. */
  static String markdown(LiveTranscript.Transcript t) {
    JSONObject talk = t.talk;
    Talk.Config c = Talk.config(talk);
    StringBuilder b = new StringBuilder("# ").append(c.listen() ? "Subtitles" : "Conversation").append(", ").append(LiveTranscript.markdownDate(t.startedAt)).append(", ")
        .append(LiveTranscript.clockTime(t.startedAt)).append("–").append(LiveTranscript.clockTime(t.endedAt)).append("\n\n").append(languages(c)).append("\n\n");
    Talk.Item last = null;
    for (Talk.Item i : Talk.items(talk)) {
      switch (i.kind) {
        case LINE -> {
          if (!c.listen() && (last == null || last.kind != Talk.Kind.LINE || last.who != i.who))
            b.append("**").append(i.who == Talk.Who.ME ? "Me" : "Other person").append("** (").append(LiveTranscript.clockTime(i.at)).append(")\n\n");
          b.append(i.text).append("\n\n");
          if (i.tr != null && !i.tr.isEmpty()) b.append("> ").append(i.tr.replace("\n", "\n> ")).append("\n\n");
        }
        case NOTE -> b.append("_Note: ").append(i.better.isEmpty() ? "" : i.said + " → " + i.better + (i.mine.isEmpty() ? "" : ": ")).append(i.mine).append(i.theirs.isEmpty() || i.theirs.equals(i.mine) ? "" : " / " + i.theirs).append("_\n\n");
        case GAP -> b.append(i.why.equals(Talk.MICROPHONE) ? "_[Microphone away " : "_[No connection ").append(LiveTranscript.clockTime(i.from)).append("–").append(LiveTranscript.clockTime(i.to))
            .append(i.lostMs > 0 ? ": " + Math.round(i.lostMs / 1000.0) + " s are missing" : ": nothing missed").append("]_\n\n");
        default -> {}
      }
      last = i;
    }
    return b.toString().stripTrailing() + "\n";
  }
}
