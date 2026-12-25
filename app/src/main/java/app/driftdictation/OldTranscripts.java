package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Before 5.0 live transcripts, conversations and subtitles were files of their own. At the app's
 * start each becomes a recording like any other; its file goes once that is saved. The page an
 * assistant kept for a meeting stays, and opens from the recording's menu.
 */
final class OldTranscripts {
  private OldTranscripts() {}

  private static File folder(Context c) {
    return new File(c.getFilesDir(), "transcripts");
  }

  private static File pages(Context c) {
    return new File(c.getFilesDir(), "meeting-pages");
  }

  /** The page kept with a recording, null when there is none. */
  static File page(Context c, HistoryEntry e) {
    String of = e == null ? "" : e.json.optString("page");
    File f = new File(pages(c), of + ".html");
    return of.matches("[\\w-]+") && f.exists() ? f : null;
  }

  /** Not on the main thread. */
  static void bring(Context c) {
    File[] files = folder(c).listFiles((d, n) -> n.endsWith(".json"));
    for (File f : files == null ? new File[0] : files) {
      String old = f.getName().substring(0, f.getName().length() - 5);
      try {
        HistoryEntry e = entry(new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)), old);
        if (e != null) DictationService.save(c, e);
        Files.deleteIfExists(f.toPath());
      } catch (Exception ex) { // It stays, and is tried again at the next start.
        NetLog.event("an old transcript couldn't be taken over: " + ex.getClass().getSimpleName(), "", "", "", "");
        Problems.oldTranscript(c, tr("The transcript %1$s can't be read: %2$s", old, String.valueOf(ex.getMessage())));
      }
    }
  }

  /** null: nobody said anything in it. */
  static HistoryEntry entry(JSONObject o, String old) throws Exception {
    long started = o.optLong("startedAt"), ended = o.optLong("endedAt", started);
    Chat chat = new Chat();
    JSONObject talk = o.optJSONObject("talk");
    if (talk != null) {
      JSONArray items = talk.optJSONArray("items");
      for (int n = 0; items != null && n < items.length(); n++) {
        JSONObject x = items.optJSONObject(n);
        if (x == null || !x.optString("kind").equals("LINE") || x.optString("text").isBlank()) continue;
        Chat.Item i = new Chat.Item();
        i.who = x.optString("who").equals("ME") ? Chat.Who.ME : Chat.Who.OTHER;
        i.number = i.who == Chat.Who.ME ? 0 : 2;
        i.at = x.optLong("at");
        i.lang = x.optString("lang");
        i.text = x.optString("text");
        i.tr = x.optString("tr");
        i.trLang = x.optString("trLang");
        chat.add(i);
      }
    } else {
      JSONArray turns = o.optJSONArray("turns");
      for (int n = 0; turns != null && n < turns.length(); n++) {
        JSONObject x = turns.optJSONObject(n);
        if (x == null || x.optString("text").isBlank()) continue;
        String speaker = x.optString("speaker");
        Chat.Item i = new Chat.Item();
        i.who = Chat.Who.OTHER;
        i.number = speaker.matches("[A-Z]") ? speaker.charAt(0) - 'A' + 1 : 1;
        i.at = x.optLong("at");
        i.text = speaker.startsWith("~") ? "[" + x.optString("text") + "]" : x.optString("text");
        chat.add(i);
      }
    }
    if (chat.items.isEmpty()) return null;
    // The same ID each time: taken over twice, it's still one recording.
    HistoryEntry e = HistoryEntry.create(UUID.nameUUIDFromBytes(("transcript " + old).getBytes(StandardCharsets.UTF_8)).toString(), "", o.optLong("recordedMs") / 1000.0);
    String said = Chat.said(chat.items, Chat::english, true);
    e.json.put("created", started).put("endedAt", ended).put("status", "complete").put("chat", chat.json()).put("parts", 1).put("text", said).put("original", said).put("page", old);
    return e;
  }

  static void deleteAll(Context c) {
    for (File dir : new File[] {folder(c), pages(c)}) {
      File[] files = dir.listFiles();
      if (files != null)
        for (File f : files)
          //noinspection ResultOfMethodCallIgnored
          f.delete();
    }
    for (String log : new String[] {"transcript.log", "handsfree.log"})
      //noinspection ResultOfMethodCallIgnored
      new File(c.getFilesDir(), log).delete();
    c.getSharedPreferences("transcripts", Context.MODE_PRIVATE).edit().clear().apply();
  }

  static String read(File page) throws IOException {
    return new String(Files.readAllBytes(page.toPath()), StandardCharsets.UTF_8);
  }

  /** What can look a name up or open a connection without being loaded, or hide such a thing in a page of its own. */
  private static final Pattern REACHES = Pattern.compile("(?i)<(link|iframe|frame)(?=[\\s/>])");

  /**
   * The page with what keeps it to itself, besides the view's own settings (no scripts, no network): it
   * loads nothing and connects to nothing. That comes before anything of the page, whose own doctype is
   * then passed over.
   */
  static String alone(String html) {
    return "<!DOCTYPE html>"
        + "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; media-src data:; form-action 'none'; base-uri 'none'\">"
        + "<meta http-equiv=\"x-dns-prefetch-control\" content=\"off\">"
        + REACHES.matcher(html).replaceAll("<x-$1");
  }
}
