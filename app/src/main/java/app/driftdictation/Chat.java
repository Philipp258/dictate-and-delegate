package app.driftdictation;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A recording is a chat: bubbles in the order they were said, yours, other people's and an assistant's.
 * This is the chat as it is kept and shown; ChatSession fills it while it's recorded, ChatHub
 * afterwards. No Android in here. Not thread-safe: whoever shares it hands out copies.
 */
final class Chat {
  /** Who a bubble is from. */
  enum Who {
    ME,
    /** Another person: number says which. */
    OTHER,
    ASSISTANT,
    /** Sound that isn't written down (from, to). */
    GAP
  }

  /** The assistants: none, the app's own, and the connected ones (Assistants). */
  static final int NOBODY = -2, BUILT_IN = -1;
  /** Not an assistant: a text you changed by hand. */
  static final int YOU = -3;

  /** How far a bubble handed to an assistant is. */
  enum Sent {
    /** Not handed over. */
    NO,
    SENDING,
    THERE,
    /** It didn't get there, or no answer comes: why says it. */
    FAILED,
    /** Answered. */
    ANSWERED
  }

  static final class Item implements Cloneable {
    int id;
    Who who = Who.ME;
    /** OTHER: 2, 3 …; ASSISTANT: which. */
    int number;
    String text = "", lang = "";
    /** Its translation: "" none; trWaits while it's on its way; trFailed says why there is none. */
    String tr = "", trLang = "", trFailed = "";
    boolean trWaits;
    long at;
    /** Where it is in the recording's sound, ms; -1 unknown. part: which one, once you went on after a stop. */
    long from = -1, to = -1;
    int part;
    /** It is being written down once more: what comes back takes its place. */
    boolean job;
    /** It was dictated for nobody and given to an assistant after Stop, in this message ("" it wasn't): what was given together is one text of yours. */
    String dictated = "";
    /** Not said: it hands over the recording's sound, or a recording of the screen (video) without a word. */
    boolean sound;
    /** Said while the screen was recorded: which recording of it (ScreenVideo). */
    String video = "";
    /** It goes only with that, by its Send: until then, and when it was deleted, no other message takes it along. */
    boolean kept;
    /** So long is the recording of the screen that went with its message, ms; on one bubble of it. */
    long videoMs;

    /** The message it was handed over in ("" none), and to whom. */
    String request = "";
    int handedTo = NOBODY;
    Sent sent = Sent.NO;
    String why = "";

    // An assistant's
    /** It's a text to insert, not talk: it stands in the text's own place. title: what it is, "" unknown. */
    boolean insert;
    String title = "";
    /** More of it is coming. */
    boolean open;
    /** Reading it aloud was wanted: "" isn't known yet or not wanted, else HEARD, PART or MISSED. */
    String heard = "";
    /** The other side's numbers of it, for telling what was heard. */
    long lastNumber;
    /** You haven't seen it yet. */
    boolean fresh;

    Item copy() {
      try {
        return (Item) clone();
      } catch (CloneNotSupportedException ex) {
        throw new IllegalStateException(ex);
      }
    }

    boolean person() {
      return who == Who.ME || who == Who.OTHER;
    }

    private JSONObject json() throws JSONException {
      JSONObject o = new JSONObject().put("who", who.name()).put("at", at);
      if (number != 0) o.put("number", number);
      put(o, "text", text);
      put(o, "lang", lang);
      put(o, "tr", tr);
      put(o, "trLang", trLang);
      put(o, "trFailed", trFailed);
      put(o, "request", request);
      put(o, "why", why);
      put(o, "heard", heard);
      put(o, "title", title);
      if (from >= 0) o.put("from", from);
      if (to >= 0) o.put("to", to);
      if (part > 0) o.put("part", part);
      if (job) o.put("job", true);
      if (sound) o.put("sound", true);
      put(o, "video", video);
      if (kept) o.put("kept", true);
      if (videoMs > 0) o.put("videoMs", videoMs);
      put(o, "dictated", dictated);
      if (trWaits) o.put("trWaits", true);
      if (handedTo != NOBODY) o.put("handedTo", handedTo);
      if (sent != Sent.NO) o.put("sent", sent.name());
      if (insert) o.put("insert", true);
      if (open) o.put("open", true);
      if (fresh) o.put("fresh", true);
      if (lastNumber > 0) o.put("n", lastNumber);
      return o;
    }

    private static void put(JSONObject o, String key, String value) throws JSONException {
      if (!value.isEmpty()) o.put(key, value);
    }

    private static Item from(JSONObject o, int id) {
      Item i = new Item();
      i.id = id;
      i.who = value(Who.class, o.optString("who"), Who.OTHER);
      i.at = o.optLong("at");
      i.number = o.optInt("number");
      i.text = o.optString("text");
      i.lang = o.optString("lang");
      i.tr = o.optString("tr");
      i.trLang = o.optString("trLang");
      i.trFailed = o.optString("trFailed");
      i.request = o.optString("request");
      i.why = o.optString("why");
      i.heard = o.optString("heard");
      i.title = o.optString("title");
      i.from = o.optLong("from", -1);
      i.to = o.optLong("to", -1);
      i.part = o.optInt("part");
      i.job = o.optBoolean("job");
      i.sound = o.optBoolean("sound");
      i.video = o.optString("video");
      i.kept = o.optBoolean("kept");
      i.videoMs = o.optLong("videoMs");
      i.dictated = o.optString("dictated");
      i.trWaits = o.optBoolean("trWaits");
      i.handedTo = o.optInt("handedTo", NOBODY);
      i.sent = value(Sent.class, o.optString("sent"), Sent.NO);
      i.insert = o.optBoolean("insert");
      i.open = o.optBoolean("open");
      i.fresh = o.optBoolean("fresh");
      i.lastNumber = o.optLong("n");
      return i;
    }
  }

  static final String HEARD = "heard", PART = "part", MISSED = "missed";

  static <T extends Enum<T>> T value(Class<T> of, String name, T other) {
    try {
      return name == null || name.isEmpty() ? other : Enum.valueOf(of, name);
    } catch (IllegalArgumentException newer) {
      return other;
    }
  }

  final List<Item> items = new ArrayList<>();
  private int ids;

  Item add(Item i) {
    i.id = ++ids;
    items.add(i);
    return i;
  }

  /** Behind the item with this ID; at the end when it's gone. */
  Item addAfter(int id, Item i) {
    i.id = ++ids;
    int at = index(id);
    items.add(at < 0 ? items.size() : at + 1, i);
    return i;
  }

  int index(int id) {
    for (int i = 0; i < items.size(); i++) if (items.get(i).id == id) return i;
    return -1;
  }

  Item get(int id) {
    int i = index(id);
    return i < 0 ? null : items.get(i);
  }

  Item last() {
    return items.isEmpty() ? null : items.get(items.size() - 1);
  }

  Chat copy() {
    Chat c = new Chat();
    c.ids = ids;
    for (Item i : items) c.items.add(i.copy());
    return c;
  }

  // ------------------------------------------------------------------ kept

  JSONObject json() {
    try {
      JSONArray a = new JSONArray();
      for (Item i : items) a.put(i.json());
      return new JSONObject().put("v", 1).put("items", a);
    } catch (JSONException ex) {
      throw new IllegalStateException(ex);
    }
  }

  static Chat from(JSONObject o) {
    Chat c = new Chat();
    JSONArray a = o == null ? null : o.optJSONArray("items");
    for (int i = 0; a != null && i < a.length(); i++) {
      JSONObject x = a.optJSONObject(i);
      if (x != null) c.items.add(Item.from(x, ++c.ids));
    }
    return c;
  }

  // ------------------------------------------------------------------ what's in it

  /** The words of a text, for counting. */
  static int count(String text) {
    String t = text.trim();
    return t.isEmpty() ? 0 : t.split("\\s+").length;
  }

  /**
   * Did several people speak? A voice service now and then takes a word or two of one person for
   * somebody else's: that alone doesn't make it a conversation.
   */
  boolean several() {
    int me = 0, others = 0;
    for (Item i : items) {
      if (i.who == Who.ME) me += count(i.text);
      else if (i.who == Who.OTHER) others += count(i.text);
    }
    return others > 0 && (me == 0 || others >= Math.max(6, 0.15 * (me + others)));
  }

  boolean translated() {
    for (Item i : items) if (!i.tr.isEmpty() || i.trWaits || !i.trFailed.isEmpty()) return true;
    return false;
  }

  boolean anyWords() {
    for (Item i : items) if (i.person() && !i.text.isBlank()) return true;
    return false;
  }

  /** What was said, one bubble after the other; with several people, who said it (names) before each. */
  static String said(List<Item> of, Names names, boolean translations) {
    int me = 0, others = 0;
    for (Item i : of) {
      if (i.who == Who.ME) me += count(i.text);
      if (i.who == Who.OTHER) others += count(i.text);
    }
    boolean several = me > 0 && others > 0 || numbers(of) > 1;
    StringBuilder b = new StringBuilder();
    for (Item i : of) {
      if (!i.person() || i.text.isBlank()) continue;
      if (b.length() > 0) b.append(several || translations && !i.tr.isEmpty() ? "\n\n" : " ");
      if (several) b.append(names.of(i)).append(": ");
      b.append(i.text.trim());
      if (translations && !i.tr.isEmpty()) b.append("\n[").append(i.tr.trim()).append("]");
    }
    return b.toString();
  }

  private static int numbers(List<Item> of) {
    java.util.Set<Integer> n = new java.util.HashSet<>();
    for (Item i : of) if (i.who == Who.OTHER) n.add(i.number);
    return n.size();
  }

  /** For an assistant, whatever language you use: "Me", "Person 2". */
  static String english(Item i) {
    return i.who == Who.ME ? "Me" : i.who == Who.OTHER ? "Person " + i.number : "Assistant";
  }

  /** What a bubble's speaker is called where there are only letters. */
  interface Names {
    String of(Item i);
  }

  /** The whole chat as text, for copying and sharing. */
  String text(Names names) {
    boolean labels = several();
    for (Item i : items) labels |= i.who == Who.ASSISTANT;
    StringBuilder b = new StringBuilder();
    for (Item i : items) {
      if (i.who == Who.GAP || i.text.isBlank()) continue;
      if (b.length() > 0) b.append("\n\n");
      if (labels) b.append(names.of(i)).append(i.title.isEmpty() ? ": " : " (" + i.title + "): ");
      b.append(i.text.trim());
      if (!i.tr.isEmpty()) b.append("\n[").append(i.tr.trim()).append("]");
    }
    return b.toString();
  }

  // The text's own place: what Insert and Copy take. Its first version is what was said, the others are
  // what an assistant, or you, put there. Nothing in it replaces what was said.

  /** The texts that were put there, oldest first. */
  List<Item> texts() {
    List<Item> out = new ArrayList<>();
    for (Item i : items) if (i.who == Who.ASSISTANT && i.insert && !i.text.isBlank()) out.add(i);
    return out;
  }

  /** Said to nobody: a text of yours, not a message to an assistant. Those have their place in the chat. */
  private boolean own(Item i) {
    return i.person() && !i.sound && alone(i) && !i.text.isBlank();
  }

  /** Not handed over, and no part of a text the built-in assistant has. */
  private boolean alone(Item i) {
    return i.handedTo == NOBODY && (i.dictated.isEmpty() || !given());
  }

  /** Something in it was said to nobody. */
  boolean own() {
    for (Item i : items) if (own(i)) return true;
    return false;
  }

  /** The built-in assistant was to make a text and couldn't: what you said is still the text. */
  boolean notMade() {
    Item i = awaited();
    return i != null && i.handedTo == BUILT_IN && i.sent == Sent.FAILED;
  }

  /** A text of yours that the built-in assistant got after Stop: it can still be taken as you said it. */
  boolean given() {
    for (Item i : items) if (!i.dictated.isEmpty() && i.handedTo == BUILT_IN && !i.text.isBlank()) return true;
    return false;
  }

  /** You asked an assistant, and dictated since: nothing it was asked comes after that. */
  boolean ownLast() {
    for (int n = items.size() - 1; n >= 0; n--) {
      Item i = items.get(n);
      if (i.who != Who.GAP && i.number != YOU) return own(i);
    }
    return false;
  }

  /** What the text's first version is made of: what was said to nobody; else what you gave to an assistant last; else what it couldn't make a text of; else everything. */
  private List<Item> forText() {
    boolean own = own();
    String given = "", failed = notMade() ? awaited().request : "";
    for (Item i : items) if (!i.dictated.isEmpty()) given = i.dictated;
    if (!failed.isEmpty() && awaited().dictated.isEmpty() && texts().isEmpty()) given = ""; // Said to it since.
    List<Item> out = new ArrayList<>();
    if (!own && given.isEmpty() && failed.isEmpty()) {
      for (Item i : items) if (!i.sound) out.add(i); // The line that hands over the sound was never said.
      return out;
    }
    for (Item i : items) if (own ? own(i) || i.who == Who.GAP && alone(i) : given.isEmpty() ? i.request.equals(failed) : i.dictated.equals(given)) out.add(i);
    return out;
  }

  /** What was said, as the text: with who said it only when several people really spoke. */
  String mine(Names names) {
    List<Item> items = forText();
    if (several()) return said(items, names, false);
    StringBuilder b = new StringBuilder();
    for (Item i : items) if (i.person() && !i.sound && !i.text.isBlank()) b.append(b.length() == 0 ? "" : " ").append(i.text.trim());
    return b.toString();
  }

  /** What was said as one running text, with the stretches that aren't written down in their places: for showing it. */
  Chat sheet(Names names) {
    Chat c = new Chat();
    if (several()) {
      Item all = new Item();
      all.text = mine(names);
      c.add(all);
      return c;
    }
    Item on = null;
    for (Item i : forText()) {
      if (i.who == Who.GAP) {
        c.add(i.copy());
        on = null;
      } else if (i.person() && !i.sound && !i.text.isBlank()) {
        if (on == null) c.add(on = new Item());
        on.text += (on.text.isEmpty() ? "" : " ") + i.text.trim();
      }
    }
    return c;
  }

  /** Somebody else is in it: an assistant, other people, another language. Without that a recording is only a text. */
  boolean talk() {
    for (Item i : items) if (i.handedTo != NOBODY || i.who == Who.ASSISTANT && i.number != YOU) return true;
    return several() || translated();
  }

  /**
   * The message this bubble ends, whole, for copying: what you handed to an assistant at once, or what
   * it answered to that. "" when it isn't the last of one, or nobody was asked.
   */
  String message(Item of, Names names) {
    if (of.insert || of.text.isBlank() || of.who == Who.GAP || of.person() && of.handedTo == NOBODY) return "";
    if (of.request.isEmpty()) return of.text.trim();
    List<Item> all = new ArrayList<>();
    for (Item i : items) if (i.request.equals(of.request) && i.person() == of.person() && i.number == (of.person() ? i.number : of.number) && i.who != Who.GAP && !i.insert && !i.text.isBlank()) all.add(i);
    if (all.isEmpty() || all.get(all.size() - 1).id != of.id) return "";
    if (of.person()) {
      Chat c = new Chat();
      for (Item i : all) c.items.add(i.copy());
      if (!c.several()) for (Item i : c.items) i.who = Who.ME; // A stray word taken for somebody else's.
      return said(c.items, names, true);
    }
    StringBuilder b = new StringBuilder();
    for (Item i : all) b.append(b.length() == 0 ? "" : "\n\n").append(i.text.trim());
    return b.toString();
  }

  /** What it is to you: you alone dictating, a chat with an assistant, or people talking. */
  enum Kind {
    DICTATION,
    CHAT,
    CONVERSATION
  }

  Kind kind() {
    for (Item i : items) if (i.handedTo != NOBODY || i.who == Who.ASSISTANT && i.number != YOU) return Kind.CHAT;
    return several() || translated() ? Kind.CONVERSATION : Kind.DICTATION;
  }

  /** Puts a text there. over: the version it was made from; one that was yours already goes on in it. */
  Item text(int from, String title, String text, int over, long now) {
    Item old = from == YOU ? get(over) : null;
    if (old != null && old.number == YOU) {
      old.text = text;
      return old;
    }
    Item i = new Item();
    i.who = Who.ASSISTANT;
    i.number = from;
    i.insert = true;
    i.title = title;
    i.text = text;
    i.at = now;
    return add(i);
  }

  /**
   * The message you handed over last, as one bubble, while it has no answer (yet, or because it
   * failed); null when it has one.
   */
  Item awaited() {
    Item last = null;
    for (Item i : items) if (i.person() && !i.request.isEmpty()) last = i;
    if (last == null || last.sent == Sent.ANSWERED || last.sent == Sent.NO) return null;
    List<Item> of = new ArrayList<>();
    for (Item i : items) if (i.request.equals(last.request)) of.add(i);
    Item all = last.copy();
    all.text = said(of, Chat::english, false);
    return all;
  }

  /** Everything said that wasn't handed to anyone yet and goes with the next message. */
  List<Item> unsent() {
    return unsent("");
  }

  /** The same with what was said during this recording of the screen ("" none). */
  List<Item> unsent(String video) {
    List<Item> out = new ArrayList<>();
    for (Item i : items) if (i.person() && i.sent == Sent.NO && i.request.isEmpty() && !i.text.isBlank() && (!i.kept || !video.isEmpty() && i.video.equals(video))) out.add(i);
    return out;
  }

  /** The words of a message: a bubble that only stands for a file has none. */
  static String words(List<Item> of) {
    List<Item> said = new ArrayList<>();
    for (Item i : of) if (!i.sound || i.video.isEmpty()) said.add(i);
    return said(said, Chat::english, true);
  }

  /** The recording of the screen goes with this message: its bubbles, or one of its own when nothing was said. label: what stands in that. */
  void video(String video, long ms, List<Item> of, String label, long now) {
    for (Item i : items) if (i.video.equals(video)) i.kept = false; // A stretch that isn't written down yet, too.
    if (of.isEmpty()) {
      Item i = new Item();
      i.text = label;
      i.sound = true;
      i.video = video;
      i.at = now;
      of.add(add(i));
    }
    of.get(of.size() - 1).videoMs = ms;
  }
}
