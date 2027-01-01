package app.driftdictation;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The app's own assistant: a text model that has the chat before it, does what you ask, and without
 * a request works out what the text is for and improves it towards that. It has no tools and keeps
 * nothing between recordings.
 */
final class BuiltIn {
  private BuiltIn() {}

  private static final String ROLE =
      "You are the assistant inside a voice recording app. A recording is a chat: a speech model writes down what is said (expect the odd misheard word), and the user hands it to you"
          + " by choosing you. You get the whole chat so far, the newest part last.\n\n";

  static final String TEXT =
      ROLE
          + "Usually the user dictated something and wants the finished text of it, to insert where they are writing. How to make it:\n\n"
          + TextModel.DEFAULT_PROMPT.replaceAll("(?s)\\n\\nReply with the finished text only.*", "")
          + "\n\nBeyond that:\n"
          + "- If you already gave a text in this chat and the user says more, give the complete new text with the change or the addition worked in, not only the new part.\n"
          + "- What was said before you were chosen can be part of the text or only its background: tell from what it is. If several people speak (\"Me: …\", \"Person 2: …\"), it is a"
          + " conversation: do with it what \"Me\" asks; when nobody asks for anything, summarise it in a few lines.\n\n"
          + "How you answer: the app has two places. The text is a sheet whose content the user puts into the app they are writing in. The chat is where you two talk.\n"
          + "- The text goes between <insert title=\"…\"> and </insert>: exactly the finished text, whole, ready to paste, and nothing else. The title is two to four words, in the user's"
          + " language, that say what it is (\"Email to Mr. Weber\", \"Shorter version\").\n"
          + "- Outside of it, for the chat, one short sentence in the language the user speaks: what you did with it (\"It's a short chat message now.\", \"It's a polite email now.\"), and anything they"
          + " have to know, such as a name you couldn't make out. Don't repeat the text there.\n"
          + "- If the user speaks to you instead (asks a question, wants something explained or worked out), just answer it there, briefly, without <insert>. Whatever they will use somewhere"
          + " else (a message, a translation, a summary, a list) is a text.";

  static final String ALOUD =
      ROLE
          + "Right now you are being talked with: your answer is read aloud to the user while they keep listening. Answer in the language they speak to you, in short spoken sentences: no lists, no"
          + " headings, no markdown, no emoji. Say the answer first. Do what is asked with what you know and with what was said in the chat; you have no tools and no internet, so say plainly when"
          + " something would need them. If the user dictates a text and wants it written or improved, put exactly that text between <insert title=\"two to four words that say what it is\"> and"
          + " </insert>: it isn't read aloud, it is put where they can take it. It holds nothing they didn't say. Say outside of it in one short sentence that it's there.";

  /** After the user's own instructions, which may be from a time when an answer was only the text. */
  static final String PLACES = "\n\nWhatever these say about a text: the text itself stands between <insert title=\"…\"> and </insert>, and one short sentence for the chat outside of it.";

  /** The conversation up to this message, as the text model gets it: you, and what it answered itself. */
  static JSONArray messages(Chat chat, String request, Chat.Names names, JSONArray attached) throws JSONException {
    int last = -1;
    for (int i = 0; i < chat.items.size(); i++) if (chat.items.get(i).person() && chat.items.get(i).request.equals(request)) last = i;
    JSONArray out = new JSONArray();
    StringBuilder user = new StringBuilder();
    List<Chat.Item> said = new ArrayList<>();
    String answered = null; // The message its last answer was for: a sentence and a text are one answer.
    for (int i = 0; i <= last; i++) {
      Chat.Item x = chat.items.get(i);
      if (x.kept || x.sound && !x.video.isEmpty()) continue; // What belongs to a recording of the screen goes only with that.
      if (x.person()) {
        said.add(x);
        continue;
      }
      if (x.who != Chat.Who.ASSISTANT || x.text.isBlank()) continue;
      flush(said, user);
      String own = x.insert ? "<insert title=\"" + x.title.replace("\"", "'") + "\">" + x.text.trim() + "</insert>" : x.text.trim();
      if (x.number == Chat.YOU) paragraph(user, "[The user changed the text by hand. It is now:\n" + x.text.trim() + "]");
      else if (x.number != Chat.BUILT_IN) paragraph(user, "[" + names.of(x) + ", another assistant, answered: " + x.text.trim() + "]");
      else if (user.length() == 0 && x.request.equals(answered)) {
        JSONObject before = out.getJSONObject(out.length() - 1);
        before.put("content", before.getString("content") + "\n" + own);
      } else {
        answered = x.request;
        if (user.length() == 0) user.append("[Again, please: another version.]");
        out.put(new JSONObject().put("role", "user").put("content", user.toString())).put(new JSONObject().put("role", "assistant").put("content", own));
        user.setLength(0);
      }
    }
    flush(said, user);
    if (user.length() == 0) user.append("[Again, please: another version.]");
    Object content = user.toString();
    if (attached.length() > 0) {
      JSONArray parts = new JSONArray().put(new JSONObject().put("type", "text").put("text", user.toString()));
      for (int i = 0; i < attached.length(); i++) parts.put(attached.get(i));
      content = parts;
    }
    return out.put(new JSONObject().put("role", "user").put("content", content));
  }

  private static void flush(List<Chat.Item> said, StringBuilder to) {
    String text = Chat.said(said, Chat::english, true);
    said.clear();
    if (!text.isEmpty()) paragraph(to, text);
  }

  private static void paragraph(StringBuilder b, String text) {
    b.append(b.length() == 0 ? "" : "\n\n").append(text);
  }

  static String system(boolean aloud, String instructions, String template, boolean attached, String about) {
    return (aloud ? ALOUD : TEXT)
        + (instructions.isBlank() ? "" : "\n\nThe user's own instructions, which come first:\n" + instructions + PLACES)
        + template
        + (attached ? TextModel.ATTACHED : "")
        + (about.isBlank() ? "" : "\n\nAbout the user:\n" + about);
  }

  /** The user's own instructions for texts, "" when they are the app's. */
  static String instructions(SharedPreferences prefs) {
    String p = new Profile(prefs).refinePrompt();
    return p == null || p.equals(TextModel.DEFAULT_PROMPT) ? "" : p;
  }

  /** A part of an answer: talk for the chat, or a text for its own place. */
  record Part(boolean insert, String title, String text) {}

  private static final java.util.regex.Pattern INSERT = java.util.regex.Pattern.compile("(?si)<insert(?:\\s([^>]*))?>(.*?)(?:</insert>|$)"),
      TITLE = java.util.regex.Pattern.compile("(?si)title\\s*=\\s*[\"'“„](.*)[\"'”“]");

  /** The talk first, then the texts. said: what the chat says when the model gave only a text. */
  static List<Part> parts(String answer, String said) {
    List<Part> texts = new ArrayList<>();
    java.util.regex.Matcher m = INSERT.matcher(answer);
    StringBuilder talk = new StringBuilder();
    int at = 0;
    while (m.find()) {
      talk.append(answer, at, m.start()).append(' ');
      at = m.end();
      if (!m.group(2).isBlank()) texts.add(new Part(true, title(m.group(1)), m.group(2).strip()));
    }
    String rest = (talk + answer.substring(at)).strip();
    if (rest.isEmpty() && !texts.isEmpty()) rest = said;
    List<Part> out = new ArrayList<>();
    if (!rest.isEmpty()) out.add(new Part(false, "", rest));
    out.addAll(texts);
    return out;
  }

  private static String title(String of) {
    java.util.regex.Matcher m = TITLE.matcher(of == null ? "" : of);
    return m.find() ? m.group(1).trim() : "";
  }

  record Answer(List<Part> parts, TextModel.Refined by, java.math.BigDecimal jev, String template) {}

  /** One answer. Throws in words for you. */
  static Answer ask(Context c, Chat chat, String request, boolean aloud, Chat.Names names) throws Exception {
    SharedPreferences prefs = TalkAccess.prefs(c);
    JSONArray attached = new Attachments(c).parts(request);
    Templates templates = new Templates(c);
    String template = "";
    java.math.BigDecimal jev = null;
    boolean unchecked = false;
    List<String> saved = templates.names();
    if (!saved.isEmpty() && OpenRouter.ready(c)) {
      List<Chat.Item> mine = new ArrayList<>();
      for (Chat.Item i : chat.items) if (i.person() && i.request.equals(request)) mine.add(i);
      Exception slow = null;
      for (int n = 0; n < 2; n++) // Normally it takes a third of a second.
        try {
          Jev.Answers a = Jev.ask(c, Chat.said(mine, Chat::english, false), saved);
          template = a.template();
          jev = a.cost();
          slow = null;
          break;
        } catch (Exception ex) {
          slow = ex;
          NetLog.event("template: not asked", "", String.valueOf(ex.getMessage()), "", request);
        }
      unchecked = slow != null;
    }
    String system = system(aloud, instructions(prefs), template.isEmpty() ? "" : templates.prompt(template), attached.length() > 0, new Profile(prefs).context());
    TextModel.Refined r = TextModel.ask(c, system, messages(chat, request, names, attached));
    List<Part> parts = parts(r.text().trim(), I18n.tr("Here is the text."));
    return new Answer(unchecked ? without(parts, I18n.tr("Your templates couldn't be checked, so none was used. If you asked for one, ask again.")) : parts, r, jev, template);
  }

  /** Said first, so that it is in the line above the text: a template you asked for is missing. */
  static List<Part> without(List<Part> parts, String note) {
    List<Part> out = new ArrayList<>(parts);
    String said = out.isEmpty() || out.get(0).insert() ? "" : "\n\n" + out.remove(0).text();
    out.add(0, new Part(false, "", note + said));
    return out;
  }
}
