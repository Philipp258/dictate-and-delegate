package app.driftdictation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A translated conversation: turns, who is speaking, what is read aloud, the helper's notes. What
 * comes in is what the live service heard (LiveSpeech) and whether the microphone hears a voice;
 * what goes out are requests (Out). docs/translator-behaviour.md says how it behaves, and
 * numbers there are named here. No Android, no network and no clock of its own: every call brings
 * the time, so tests run without waiting. Not thread-safe; TalkSession holds its lock.
 */
final class Talk {
  enum Who {
    ME,
    THEM,
    /** Listening: whoever speaks. */
    SOURCE
  }

  enum Role {
    NONE,
    HELPER,
    TEACHER
  }

  /** Why something wasn't read aloud, or not to its end. */
  enum Cut {
    NONE,
    /** Someone started speaking while it was read. */
    SPEECH,
    /** The other person had begun before it was its time. */
    OTHER,
    PAUSED,
    MUTED,
    CONNECTION
  }

  static final String MICROPHONE = "microphone", ENDED = "ended";

  enum Kind {
    LINE,
    NOTE,
    GAP,
    GREETING
  }

  /** mine, theirs: language codes; theirs is ignored when listening. */
  record Config(boolean listen, String mine, String theirs, Role role, boolean aloud, long silenceMs) {
    boolean transcribeOnly() {
      return !listen && mine.equals(theirs);
    }
  }

  /** One thing on screen. Only Talk changes it; others get copies. */
  static final class Item implements Cloneable {
    int id;
    Kind kind = Kind.LINE;
    long at;
    // A line
    Who who = Who.SOURCE;
    /** It isn't known yet whose voice this is; who is a guess from the language. */
    boolean unsure;
    boolean reaction;
    int turn, bubble;
    String voice = "", lang = "", text = "";
    /** Its translation: null while it's on its way, "" when it needs none. */
    String tr;
    String trLang = "";
    boolean failed;
    Cut cut = Cut.NONE;
    /** It was cut off and is read again with what the same person adds. */
    boolean again;
    boolean read;
    // A note or the greeting: the same in both languages; forWhom: mine, theirs or both.
    String mine = "", theirs = "", forWhom = "both";
    /** A note about words someone said, and what's better ("todo la sopa", "toda la sopa"); mine and theirs then say why, or nothing. */
    String said = "", better = "", betterLang = "";
    // A gap
    long from, to, lostMs;
    String why = "";

    Item copy() {
      try {
        return (Item) clone();
      } catch (CloneNotSupportedException ex) {
        throw new IllegalStateException(ex);
      }
    }

    JSONObject json() throws JSONException {
      JSONObject o = new JSONObject().put("kind", kind.name()).put("at", at);
      switch (kind) {
        case LINE -> {
          o.put("who", who.name()).put("bubble", bubble).put("lang", lang).put("text", text);
          if (tr != null) o.put("tr", tr);
          if (!trLang.isEmpty()) o.put("trLang", trLang);
          if (unsure) o.put("unsure", true);
          if (reaction) o.put("reaction", true);
          if (failed || tr == null) o.put("failed", true);
        }
        case GAP -> {
          o.put("from", from).put("to", to).put("lostMs", lostMs);
          if (!why.isEmpty()) o.put("why", why);
        }
        default -> {
          o.put("mine", mine).put("theirs", theirs);
          if (!said.isEmpty()) o.put("said", said);
          if (!better.isEmpty()) o.put("better", better).put("betterLang", betterLang);
        }
      }
      return o;
    }

    static Item from(JSONObject o, int id) {
      Item i = new Item();
      i.id = id;
      i.at = o.optLong("at");
      try {
        i.kind = Kind.valueOf(o.optString("kind"));
        if (i.kind == Kind.LINE) i.who = Who.valueOf(o.optString("who"));
      } catch (IllegalArgumentException newer) {
        i.kind = Kind.LINE;
      }
      i.bubble = i.turn = o.optInt("bubble");
      i.lang = o.optString("lang");
      i.text = o.optString("text");
      i.tr = o.has("tr") ? o.optString("tr") : null;
      i.trLang = o.optString("trLang");
      i.unsure = o.optBoolean("unsure");
      i.reaction = o.optBoolean("reaction");
      i.failed = o.optBoolean("failed");
      i.mine = o.optString("mine");
      i.theirs = o.optString("theirs");
      i.said = o.optString("said");
      i.better = o.optString("better");
      i.betterLang = o.optString("betterLang");
      i.from = o.optLong("from");
      i.to = o.optLong("to");
      i.lostMs = o.optLong("lostMs");
      i.why = o.optString("why");
      return i;
    }
  }

  /** Something to read aloud. */
  static final class Reading {
    final String text, lang;
    final List<Integer> lines;
    long from, to = -1;

    Reading(String text, String lang, List<Integer> lines) {
      this.text = text;
      this.lang = lang;
      this.lines = lines;
    }
  }

  /** The words being spoken now. */
  record Live(String text, String tr, String lang, Who who, boolean unsure, boolean reaction, String voice) {}

  /** What the screen shows: copies. speaking: a voice is heard, no words yet. open: the turn still going on (0: none). */
  record Snapshot(Config config, List<Item> items, Live live, boolean speaking, int open, boolean liveJoins, boolean reading) {}

  /** For the helper or teacher, put together when it's really asked. fresh: what was said since the last one. */
  record Question(int after, String recent, String all, String fresh) {}

  interface Out {
    /** Something on screen changed; words: a line, a note or a translation did (worth saving). */
    void changed(boolean words);

    /** Translate a line the service left without a translation. */
    void translate(int id, String text, String from, String to, List<String> before);

    /** Time to ask whether the helper or teacher has something to add: question(), then note(). */
    void ask();

    void read(Reading r);

    void stopReading();

    /** Have the service finish the words it has heard. */
    void finish();

    void log(String line);
  }

  // Numbers of translator-behaviour.md.
  static final int VOICE_WORDS = 8;
  static final double VOICE_SHARE = 0.85;
  static final long FINISH_WAIT_MS = 2000, STUCK_MS = 3000, PAUSE_MS = 1000, SPEAKING_MS = 4000, NOTE_WAIT_MS = 8000;
  static final long ECHO_TAIL_MS = 1500;
  static final int ASK_GROW = 2000, ASK_KEEP = 500;
  /** A bubble this long isn't added to any more by a later turn: the same person begins a new one. */
  static final int BUBBLE_CHARS = 400;

  private static final class Turn {
    int id;
    String voice = "", lang = "";
    Who who;
    final List<Item> lines = new ArrayList<>();
    long lastWords;
  }

  private static final class Voice {
    final Map<String, Integer> words = new HashMap<>();
    Who who;
  }

  private final Config config;
  private final Out out;
  private final List<Item> items = new ArrayList<>();
  private int ids, turns;
  private Turn turn;
  private final Map<Integer, String> ended = new HashMap<>();
  private final Map<String, Voice> voices = new HashMap<>();

  // The words being spoken
  private String pText = "", pTr = "", pLang = "", pVoice = "";
  private boolean pReaction, pEcho;
  private long pAt, pHeard;

  // The sound: ms of it so far, and when a voice was last in it
  private long heard, lastVoice, quietBefore;
  private int voiceRun;
  private long speakingAt;
  private boolean online = true, paused, muted, over;

  private String closing;
  private long closingAt, finishAt = -10_000;

  // Reading aloud
  private final ArrayDeque<Reading> queue = new ArrayDeque<>(), spoken = new ArrayDeque<>();
  private Reading now;
  private long readUntil = -10_000;

  // Notes
  private int wordsSaid, wordsAsked;
  private boolean pauseAsked = true;
  private final List<Item> held = new ArrayList<>();
  private long heldAt;
  private int askedLine, askedBefore;
  private boolean askOpen;
  private final Map<Integer, List<Item>> waiting = new HashMap<>();

  Talk(Config config, Out out) {
    this.config = config;
    this.out = out;
  }

  Config config() {
    return config;
  }

  Snapshot snapshot() {
    List<Item> copy = new ArrayList<>(items.size());
    for (Item i : items) copy.add(i.copy());
    boolean shown = !pText.isEmpty() && !pEcho;
    Live live = shown ? new Live(pText, pTr, pLang, who(pLang, pVoice), !sure(pLang, pVoice), pReaction, pVoice) : null;
    boolean joins = false;
    if (live != null && !config.listen())
      joins = turn != null ? pReaction || same(turn, pVoice, pLang) : goesOn(last(), live.who(), pLang, pVoice);
    return new Snapshot(config, copy, live, speakingAt > 0 && !shown, turn == null ? 0 : turn.id, joins, now != null);
  }

  List<Item> items() {
    return items;
  }

  // ------------------------------------------------------------------ words

  /** Lowercase words without punctuation. */
  static List<String> words(String text) {
    List<String> out = new ArrayList<>();
    for (String w : (text == null ? "" : text).toLowerCase(Locale.ROOT).replace('’', '\'').split("[^\\p{L}\\p{M}\\p{N}'-]+")) if (!w.isEmpty() && !w.equals("-") && !w.equals("'")) out.add(w);
    return out;
  }

  /** Words longer than one letter. In scripts without spaces, two characters count as a word. */
  static int realWords(String text) {
    int n = 0;
    for (String w : words(text)) {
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
    List<String> w = words(text);
    return !w.isEmpty() && w.size() <= 3 && REACTIONS.containsAll(w);
  }

  // ------------------------------------------------------------------ who is speaking

  private boolean pair(String lang) {
    return lang.equals(config.mine()) || lang.equals(config.theirs());
  }

  /** Is it known who this is, not guessed? */
  private boolean sure(String lang, String voice) {
    if (config.listen()) return true;
    if (voice.isEmpty()) return !config.transcribeOnly() && pair(lang);
    Voice v = voices.get(voice);
    return v != null && v.who != null;
  }

  private Who who(String lang, String voice) {
    if (config.listen()) return Who.SOURCE;
    Voice v = voices.get(voice);
    if (v != null && v.who != null) return v.who;
    if (config.transcribeOnly()) return voice.isEmpty() || voice.endsWith("1") ? Who.ME : Who.THEM;
    if (lang.equals(config.mine())) return Who.ME;
    if (lang.equals(config.theirs())) return Who.THEM;
    if (turn != null && (voice.isEmpty() || voice.equals(turn.voice))) return turn.who;
    // A third language without a voice to tell: more likely whoever was just speaking.
    Item l = last();
    return voice.isEmpty() && l != null ? l.who : Who.THEM;
  }

  /** Rule 7: a voice belongs to a person once it has clearly spoken one of the two languages. */
  private void learn(String voice, String lang, String text) {
    if (voice.isEmpty() || config.listen() || config.transcribeOnly() || !pair(lang)) return;
    Voice v = voices.computeIfAbsent(voice, k -> new Voice());
    int n = realWords(text);
    if (v.who != null || n < 3) return;
    v.words.merge(lang, n, Integer::sum);
    int all = 0;
    String best = lang;
    for (Map.Entry<String, Integer> e : v.words.entrySet()) {
      all += e.getValue();
      if (e.getValue() > v.words.get(best)) best = e.getKey();
    }
    if (v.words.get(best) < VOICE_WORDS || v.words.get(best) < VOICE_SHARE * all) return;
    Who who = best.equals(config.mine()) ? Who.ME : Who.THEM;
    for (Map.Entry<String, Voice> e : voices.entrySet()) if (e.getValue().who == who && generation(e.getKey()).equals(generation(voice))) return;
    v.who = who;
    out.log("voice " + voice + " is " + who);
    for (Item i : items)
      if (i.kind == Kind.LINE && i.voice.equals(voice)) {
        i.who = who;
        i.unsure = false;
      }
    if (turn != null && turn.voice.equals(voice)) turn.who = who;
  }

  /** The connection a voice's number is from ("2.1" → "2"): numbers start again with each. */
  private static String generation(String voice) {
    int dot = voice.indexOf('.');
    return dot < 0 ? "" : voice.substring(0, dot);
  }

  private boolean comparable(String a, String b) {
    return !a.isEmpty() && !b.isEmpty() && generation(a).equals(generation(b));
  }

  private boolean same(Turn t, String voice, String lang) {
    if (comparable(t.voice, voice)) return t.voice.equals(voice) || person(t.voice) != null && person(t.voice) == person(voice);
    return lang.isEmpty() || t.lang.isEmpty() || t.lang.equals(lang) || !pair(lang);
  }

  private Who person(String voice) {
    Voice v = voices.get(voice);
    return v == null ? null : v.who;
  }

  // ------------------------------------------------------------------ what the service heard

  void partial(long at, String text, String lang, String voice, String tr) {
    text = text.trim();
    lang = lang == null ? "" : lang;
    voice = voice == null ? "" : voice;
    tr = tr == null ? "" : tr;
    if (text.equals(pText) && tr.equals(pTr) && lang.equals(pLang) && voice.equals(pVoice)) return;
    if (text.isEmpty()) {
      clearPartial();
      noteTime(at);
      out.changed(false);
      return;
    }
    if (pText.isEmpty()) pHeard = heard;
    if (!text.equals(pText)) {
      pAt = at;
      pauseAsked = false;
    }
    pText = text;
    pTr = tr;
    pLang = lang;
    pVoice = voice;
    pEcho = echo(text, -1, -1);
    speakingAt = 0;
    pReaction = turn != null && comparable(turn.voice, voice) && !turn.voice.equals(voice) && (isReaction(text) || realWords(text) < 2);
    if (turn != null && voice.isEmpty() && isReaction(text) && !same(turn, voice, lang)) pReaction = true;
    if (!pEcho && !pReaction && !isReaction(text) && realWords(text) >= 2) {
      if (now != null || !queue.isEmpty()) interrupt(Cut.SPEECH);
      Item last = last();
      // The same person going on: no "stopped", it's read again with the rest.
      if (turn == null && goesOn(last, who(lang, voice), lang, voice)) readAgain(last);
      waiting.clear();
    }
    out.changed(false);
  }

  private void clearPartial() {
    pText = pTr = pLang = pVoice = "";
    pReaction = pEcho = false;
  }

  /** Asked to finish, there was nothing. */
  void nothing(long at) {
    clearPartial();
    if (closing != null) {
      String why = closing;
      closing = null;
      close(at, why);
    } else if (turn == null) restoreCuts();
    noteTime(at);
    out.changed(false);
  }

  /** A finished line. start, end: ms of the sound given to frame() (-1 unknown). */
  void line(long at, String text, String lang, String voice, String tr, String trLang, long start, long end) {
    text = text.trim();
    lang = lang == null ? "" : lang;
    voice = voice == null ? "" : voice;
    if (text.isEmpty()) {
      nothing(at);
      return;
    }
    if (echo(text, start, end)) {
      out.log("own voice, not shown (" + words(text).size() + " words)");
      clearPartial();
      restoreCuts();
      out.changed(false);
      return;
    }
    learn(voice, lang, text);
    Who who = who(lang, voice);
    boolean reaction = false;
    if (turn != null) {
      boolean other = comparable(turn.voice, voice) && !turn.voice.equals(voice) && (person(voice) == null || person(voice) != person(turn.voice));
      if (other) {
        reaction = isReaction(text);
        // One stray word of a voice nobody knows yet: telling voices apart wavers.
        if (!reaction && (realWords(text) >= 2 || person(voice) != null)) close(at, OTHER_SPEAKER);
      } else if (!(comparable(turn.voice, voice) && person(voice) != null) && pair(lang) && pair(turn.lang) && !lang.equals(turn.lang)) {
        // A word both languages have ("Okay") isn't a change of speaker.
        if (isReaction(text)) reaction = true;
        else close(at, OTHER_LANGUAGE);
      }
    }
    Item last = last();
    Item i = new Item();
    i.id = ++ids;
    i.at = at;
    i.text = text;
    i.lang = lang;
    i.voice = voice;
    i.who = who;
    i.unsure = !sure(lang, voice);
    i.reaction = reaction;
    if (config.listen()) i.turn = i.bubble = ++turns;
    else {
      if (turn == null) {
        turn = new Turn();
        turn.id = ++turns;
        turn.voice = voice;
        turn.lang = lang;
        turn.who = who;
        if (goesOn(last, who, lang, voice)) {
          readAgain(last);
          i.bubble = long_(last.bubble) ? turn.id : last.bubble;
        } else {
          restoreCuts();
          i.bubble = turn.id;
        }
      } else i.bubble = turn.lines.get(turn.lines.size() - 1).bubble;
      i.turn = turn.id;
      if (turn.lang.isEmpty()) turn.lang = lang;
      turn.lines.add(i);
      turn.lastWords = at;
    }
    String to = target(lang, who);
    if (to == null) i.tr = "";
    else if (tr != null && !tr.isBlank()) {
      i.tr = tr.trim();
      i.trLang = trLang == null || trLang.isEmpty() ? to : trLang;
    } else i.trLang = to;
    items.add(i);
    clearPartial();
    speakingAt = 0;
    wordsSaid += words(text).size();
    pauseAsked = false;
    showHeld();
    if (i.tr == null) out.translate(i.id, text, lang, to, before(i));
    if (closing != null) {
      String why = closing;
      closing = null;
      close(at, why);
    }
    out.changed(true);
  }

  /** The language a line is translated into, null when it needs no translation. */
  private String target(String lang, Who who) {
    if (config.listen()) return lang.equals(config.mine()) ? null : config.mine();
    if (config.transcribeOnly()) return null;
    if (lang.equals(config.mine())) return config.theirs();
    if (lang.equals(config.theirs())) return config.mine();
    return who == Who.ME ? config.theirs() : config.mine();
  }

  /** The three lines before it, for the translator. */
  private List<String> before(Item line) {
    List<String> out = new ArrayList<>();
    for (int k = items.size() - 1; k >= 0 && out.size() < 3; k--) {
      Item i = items.get(k);
      if (i.kind == Kind.LINE && i.id < line.id) out.add(0, i.text);
    }
    return out;
  }

  private boolean long_(int bubble) {
    int n = 0;
    for (Item i : items) if (i.kind == Kind.LINE && i.bubble == bubble) n += i.text.length();
    return n > BUBBLE_CHARS;
  }

  /** Rule 11: the service adds to the translation of a line that's finished. */
  void moreTranslation(long at, String text, String voice) {
    for (int k = items.size() - 1; k >= 0 && k >= items.size() - 6; k--) {
      Item i = items.get(k);
      if (i.kind != Kind.LINE || voice != null && !voice.isEmpty() && !voice.equals(i.voice) || "".equals(i.tr)) continue;
      // Once it was read, a late rest is only shown.
      i.tr = ((i.tr == null ? "" : i.tr) + text).trim();
      i.failed = false;
      speakTurn(at, i.turn);
      out.changed(true);
      return;
    }
  }

  void translated(long at, int id, String text) {
    Item i = item(id);
    if (i == null || i.tr != null && !i.failed) return; // The service's own came meanwhile.
    i.tr = text.trim();
    i.failed = false;
    speakTurn(at, i.turn);
    out.changed(true);
  }

  /** missing: nothing can translate it here (no key for a text model); then a filler is shown as it is. */
  void notTranslated(long at, int id, boolean missing) {
    Item i = item(id);
    if (i == null || i.tr != null) return;
    if (missing && realWords(i.text) < 3) i.tr = "";
    else i.failed = true;
    speakTurn(at, i.turn);
    out.changed(true);
  }

  /** Try again, tapped on a line that couldn't be translated. */
  void retry(int id) {
    Item i = item(id);
    if (i == null || !i.failed) return;
    i.failed = false;
    out.translate(i.id, i.text, i.lang, i.trLang, before(i));
    out.changed(false);
  }

  private Item item(int id) {
    for (int k = items.size() - 1; k >= 0; k--) if (items.get(k).id == id) return items.get(k);
    return null;
  }

  private Item last() {
    return items.isEmpty() ? null : items.get(items.size() - 1);
  }

  // ------------------------------------------------------------------ turns

  static final String SILENCE = "silence", OTHER_SPEAKER = "other speaker", OTHER_LANGUAGE = "other language", NO_WORDS = "no new words", END = "end";

  private static boolean otherSide(String why) {
    return OTHER_SPEAKER.equals(why) || OTHER_LANGUAGE.equals(why);
  }

  /** Rule 5: is this the person whose finished turn is the last thing on screen? */
  private boolean goesOn(Item last, Who who, String lang, String voice) {
    if (last == null || last.kind != Kind.LINE || !ended.containsKey(last.turn) || otherSide(ended.get(last.turn))) return false;
    if (comparable(last.voice, voice)) return last.voice.equals(voice);
    return last.who == who && !lang.isEmpty() && last.lang.equals(lang);
  }

  private void close(long at, String why) {
    if (turn == null) return;
    Turn t = turn;
    turn = null;
    ended.put(t.id, why);
    if (config.aloud() && !muted && otherSide(why)) {
      for (Item i : items) if (i.again) {
        i.again = false;
        i.cut = Cut.SPEECH;
      }
      for (Item i : t.lines) if (!i.read && !"".equals(i.tr)) {
        i.read = true;
        i.cut = Cut.OTHER;
      }
    }
    if (!END.equals(why)) ask(false);
    speakTurn(at, t.id);
    out.changed(true);
  }

  /** Every 20 ms of sound: whether a voice is in it. */
  void frame(long at, boolean voice) {
    heard += 20;
    if (!voice) {
      voiceRun = 0;
      return;
    }
    if (voiceRun++ == 0) quietBefore = heard - lastVoice;
    lastVoice = heard;
    if (voiceRun == 6 && quietBefore > 500 && !config.listen() && pText.isEmpty() && now == null && heard - readUntil > ECHO_TAIL_MS) {
      speakingAt = at;
      out.changed(false);
    }
  }

  /** About every 100 ms. */
  void tick(long at) {
    if (paused || over) return;
    if (speakingAt > 0 && at - speakingAt > SPEAKING_MS) {
      speakingAt = 0;
      out.changed(false);
    }
    if (!held.isEmpty() && at - heldAt > NOTE_WAIT_MS) {
      showHeld();
      out.changed(true);
    }
    if (config.listen()) return;
    if (!pauseAsked && !pText.isEmpty() && !pEcho && at - pAt >= PAUSE_MS) {
      pauseAsked = true;
      if (!config.aloud() || muted) ask(true);
    }
    if (!online) return; // Words may still be on their way: the turn waits for the connection.
    if ((turn != null || !pText.isEmpty()) && heard - lastVoice >= config.silenceMs()) {
      if (pText.isEmpty()) close(at, SILENCE);
      else if (closing == null && at - finishAt > 3000) {
        finishAt = closingAt = at;
        closing = SILENCE;
        out.finish();
      }
    }
    if (closing != null && at - closingAt > FINISH_WAIT_MS) {
      out.log("asked to finish, no line came");
      String why = closing;
      closing = null;
      clearPartial();
      close(at, why);
      out.changed(false);
    }
    if (turn != null && pText.isEmpty() && at - Math.max(turn.lastWords, pAt) > config.silenceMs() + STUCK_MS) close(at, NO_WORDS);
  }

  // ------------------------------------------------------------------ reading aloud

  private void speakTurn(long at, int id) {
    if (!config.aloud() || id == 0 || !ended.containsKey(id) || END.equals(ended.get(id))) return;
    List<Item> lines = new ArrayList<>();
    for (Item i : items) if (i.kind == Kind.LINE && i.turn == id) lines.add(i);
    for (Item i : lines) if (i.tr == null && !i.failed) return; // Not all translated yet.
    List<Item> todo = new ArrayList<>();
    if (!otherSide(ended.get(id)))
      for (Item i : items) if (i.again && i.turn != id) {
        i.again = false;
        todo.add(i);
      }
    for (Item i : lines) {
      boolean aside = i.reaction && i != lines.get(lines.size() - 1);
      if (!i.read && !aside && i.tr != null && !i.tr.isEmpty()) todo.add(i);
      i.read = true;
    }
    // One reading per language: a turn can mix both.
    for (int k = 0; k < todo.size(); ) {
      String lang = todo.get(k).trLang;
      StringBuilder text = new StringBuilder();
      List<Integer> which = new ArrayList<>();
      for (; k < todo.size() && todo.get(k).trLang.equals(lang); k++) {
        text.append(text.length() == 0 ? "" : " ").append(todo.get(k).tr);
        which.add(todo.get(k).id);
      }
      speak(new Reading(text.toString(), lang, which));
    }
    List<Item> notes = waiting.remove(id);
    if (notes != null) for (Item n : notes) speakNote(n);
  }

  private void speakNote(Item n) {
    if (!n.better.isEmpty()) { // Only the words themselves: the rest is for reading.
      speak(new Reading(n.better, n.betterLang.isEmpty() ? config.theirs() : n.betterLang, List.of(n.id)));
      return;
    }
    if (!n.forWhom.equals("theirs") && !n.mine.isEmpty()) speak(new Reading(n.mine, config.mine(), List.of(n.id)));
    if (!n.forWhom.equals("mine") && !n.theirs.isEmpty()) speak(new Reading(n.theirs, config.theirs(), List.of(n.id)));
  }

  private void speak(Reading r) {
    if (muted || paused) {
      mark(r, muted ? Cut.MUTED : Cut.PAUSED);
      return;
    }
    queue.add(r);
    if (now == null) next();
  }

  private void next() {
    now = queue.poll();
    if (now == null) return;
    now.from = heard;
    spoken.addLast(now);
    while (spoken.size() > 20) spoken.removeFirst();
    out.read(now);
  }

  /** The reading ended, to its end or because the voice failed. */
  void readingDone(long at, Reading r) {
    if (now != r) return;
    r.to = readUntil = heard;
    now = null;
    next();
    out.changed(false);
  }

  private void interrupt(Cut why) {
    if (now == null && queue.isEmpty()) return;
    if (now != null) {
      mark(now, why);
      now.to = readUntil = heard;
      now = null;
      out.stopReading();
    }
    for (Reading r : queue) mark(r, why);
    queue.clear();
    out.changed(false);
  }

  private void mark(Reading r, Cut why) {
    for (int id : r.lines) {
      Item i = item(id);
      if (i != null) i.cut = why;
    }
  }

  /** The person whose reading was cut off goes on: read again together with what comes. */
  private void readAgain(Item last) {
    for (Item i : items) if (i.kind == Kind.LINE && i.cut == Cut.SPEECH && (i.turn == last.turn || i.bubble == last.bubble)) {
      i.cut = Cut.NONE;
      i.again = true;
    }
  }

  private void restoreCuts() {
    for (Item i : items) if (i.again) {
      i.again = false;
      i.cut = Cut.SPEECH;
    }
  }

  /**
   * Is it the app's own voice? Most of its words were in something read aloud, and it was heard
   * while that was read: someone who repeats it afterwards is heard.
   */
  private boolean echo(String text, long start, long end) {
    if (spoken.isEmpty()) return false;
    List<String> w = words(text);
    if (w.isEmpty()) return false;
    if (start < 0) {
      start = pText.isEmpty() ? heard : pHeard;
      end = Math.max(1, start);
      start = Math.max(0, start - 1000); // Words show up about a second after they were said.
    }
    for (Reading r : spoken) {
      long from = r.from - 500, to = (r.to < 0 ? heard : r.to) + ECHO_TAIL_MS;
      long both = Math.min(end, to) - Math.max(start, from);
      if (both <= 0 || both * 2 < end - start) continue;
      Set<String> said = new HashSet<>(words(r.text));
      int hit = 0;
      for (String x : w) if (said.contains(x)) hit++;
      if (hit >= 0.6 * w.size()) return true;
    }
    return false;
  }

  void muted(boolean on) {
    muted = on;
    if (on) interrupt(Cut.MUTED);
    out.changed(false);
  }

  boolean muted() {
    return muted;
  }

  // ------------------------------------------------------------------ helper and teacher

  private void ask(boolean pause) {
    if (config.role() == Role.NONE || config.listen()) return;
    int said = wordsSaid + (pause ? words(pText).size() : 0);
    // Something new: at a turn's end anything, in a pause at least a few words.
    if (said - wordsAsked < (pause ? 3 : 1)) return;
    wordsAsked = said;
    askOpen = pause;
    out.ask();
  }

  /** Who says it and in which language: without that a model corrects people in their own language. */
  private String speaker(Item i) {
    String of = i.who == Who.ME ? "Person A" : i.who == Who.THEM ? "Person B" : "Someone";
    return "[" + of + ", in " + Languages.english(i.lang) + "] ";
  }

  /**
   * The conversation as it is now, with the notes there are, also those still held back: asked
   * with an older one, the same thing would be said twice. What's new since the last question
   * stands apart.
   */
  Question question() {
    List<String> lines = new ArrayList<>();
    List<Integer> sizes = new ArrayList<>();
    StringBuilder fresh = new StringBuilder(), said = new StringBuilder();
    int all = 0, after = 0;
    List<Item> every = new ArrayList<>(items);
    every.addAll(held);
    for (Item i : every) {
      if (i.kind != Kind.LINE && i.kind != Kind.NOTE) continue;
      boolean note = i.kind == Kind.NOTE;
      String text = note ? (i.better.isEmpty() ? i.mine : (i.said + " → " + i.better + " " + i.mine).trim()) : i.text;
      if (!note) after = i.id;
      if (!note && i.id > askedLine) {
        fresh.append(speaker(i)).append(text).append('\n');
        said.append(text).append('\n');
        continue;
      }
      lines.add((note ? "[Assistant] " : speaker(i)) + text);
      sizes.add(words(text).size());
      all += sizes.get(sizes.size() - 1);
    }
    if (askOpen && !pText.isEmpty()) {
      fresh.append("[still speaking] ").append(pText).append('\n');
      said.append(pText);
    }
    int from = 0;
    if (all > ASK_GROW) {
      int kept = 0;
      from = lines.size();
      while (from > 0 && kept < ASK_KEEP) kept += sizes.get(--from);
    }
    askedBefore = askedLine;
    askedLine = after;
    String now = "\n\nNEW:\n" + fresh.toString().trim();
    return new Question(after, "EARLIER:\n" + String.join("\n", lines.subList(from, lines.size())) + now, "EARLIER:\n" + String.join("\n", lines) + now, said.toString());
  }

  /** That question got no answer: its lines are new again in the next one. */
  void askAgain() {
    askedLine = askedBefore;
  }

  /** The helper wrote something, after this line. */
  void note(long at, int after, String mine, String theirs, String forWhom) {
    note(at, after, mine, theirs, forWhom, "", "", "");
  }

  private static String bare(String s) {
    return " " + String.join(" ", words(s)) + " ";
  }

  /** The same thing was said before: the same better words, or, without any, about the same words. */
  private boolean known(String said, String better) {
    String b = bare(better), a = bare(said);
    List<Item> every = new ArrayList<>(items);
    every.addAll(held);
    for (Item i : every) {
      if (i.kind != Kind.NOTE) continue;
      if (!better.isEmpty() && !i.better.isEmpty() && (bare(i.better).contains(b) || b.contains(bare(i.better)))) return true;
      if (!said.isEmpty() && !i.said.isEmpty() && bare(i.said).equals(a)) return true;
    }
    return false;
  }

  /** said, better: the words it's about and the better ones, "" without. */
  void note(long at, int after, String mine, String theirs, String forWhom, String said, String better, String betterLang) {
    if (mine.isBlank() && better.isBlank() || over) return;
    if (known(said, better)) {
      out.log("a note about the same thing again, not shown");
      return;
    }
    Item n = new Item();
    n.said = said.trim();
    n.better = better.trim();
    n.betterLang = betterLang;
    n.kind = Kind.NOTE;
    n.id = ++ids;
    n.at = at;
    n.mine = mine.trim();
    n.theirs = theirs.trim();
    n.forWhom = forWhom;
    boolean talking = !pText.isEmpty() && !pEcho;
    int newest = 0;
    for (Item i : items) if (i.kind == Kind.LINE) newest = i.id;
    if (talking) {
      if (held.isEmpty()) heldAt = at;
      held.add(n);
    } else items.add(n);
    if (config.aloud() && !talking && newest <= after) {
      Item line = item(after);
      if (line != null && !line.read && !"".equals(line.tr)) waiting.computeIfAbsent(line.turn, k -> new ArrayList<>()).add(n);
      else speakNote(n);
    }
    out.changed(true);
  }

  private void showHeld() {
    items.addAll(held);
    held.clear();
  }

  private void noteTime(long at) {
    if (!held.isEmpty()) {
      showHeld();
      out.changed(true);
    }
  }

  // ------------------------------------------------------------------ pause, breaks, the end

  void greeting(long at, String mine, String theirs) {
    Item g = new Item();
    g.kind = Kind.GREETING;
    g.id = ++ids;
    g.at = at;
    g.mine = mine;
    g.theirs = theirs;
    items.add(g);
  }

  void paused(long at, boolean on) {
    if (paused == on) return;
    if (on) {
      interrupt(Cut.PAUSED);
      paused = true;
      speakingAt = 0;
      closing = null;
      close(at, SILENCE);
    } else {
      paused = false;
      lastVoice = heard;
    }
    out.changed(false);
  }

  /** After a pause: the last words are in. What never became a line is kept as it stands. */
  void settle(long at) {
    keepWords(at);
    showHeld();
    close(at, SILENCE);
    out.changed(true);
  }

  /** Lines whose translation failed, to try again. */
  List<Integer> failed() {
    List<Integer> ids = new ArrayList<>();
    for (Item i : items) if (i.kind == Kind.LINE && i.failed) ids.add(i.id);
    return ids;
  }

  /** The connection to the service went or came back. Turns wait meanwhile. */
  void online(long at, boolean on) {
    if (!on) closing = null;
    if (on && !online) {
      lastVoice = Math.max(lastVoice, heard - 200);
      if (turn != null) turn.lastWords = at;
    }
    online = on;
    out.changed(false);
  }

  /** The connection was away; lostMs of what was said then couldn't be kept. */
  void gap(long from, long to, long lostMs) {
    gap(from, to, lostMs, "");
  }

  /** why: "" the connection, MICROPHONE, or ENDED: over before the connection was back. */
  void gap(long from, long to, long lostMs, String why) {
    Item g = new Item();
    g.kind = Kind.GAP;
    g.id = ++ids;
    g.at = g.from = from;
    g.to = to;
    g.lostMs = lostMs;
    g.why = why;
    items.add(g);
    out.changed(true);
  }

  /** The unfinished words can't be heard again: they're kept as they stand. */
  void keepWords(long at) {
    if (!pText.isEmpty() && !pEcho) line(at, pText, pLang, pVoice, pTr.isEmpty() ? null : pTr, null, -1, -1);
  }

  /** It's over: what was still being said is kept as it stands. */
  void end(long at) {
    if (over) return;
    interrupt(Cut.PAUSED);
    keepWords(at);
    showHeld();
    close(at, END);
    over = true;
    out.changed(true);
  }

  // ------------------------------------------------------------------ keeping it

  static JSONObject json(Config c, List<Item> items) {
    try {
      JSONArray a = new JSONArray();
      for (Item i : items) a.put(i.json());
      return new JSONObject().put("listen", c.listen()).put("mine", c.mine()).put("theirs", c.theirs() == null ? "" : c.theirs()).put("role", c.role().name()).put("items", a);
    } catch (JSONException ex) {
      throw new IllegalStateException(ex);
    }
  }

  static List<Item> items(JSONObject o) {
    List<Item> out = new ArrayList<>();
    JSONArray a = o.optJSONArray("items");
    for (int k = 0; a != null && k < a.length(); k++) if (a.optJSONObject(k) != null) out.add(Item.from(a.optJSONObject(k), k + 1));
    return out;
  }

  static Config config(JSONObject o) {
    Role r;
    try {
      r = Role.valueOf(o.optString("role", "NONE"));
    } catch (IllegalArgumentException newer) {
      r = Role.NONE;
    }
    return new Config(o.optBoolean("listen"), o.optString("mine"), o.optString("theirs"), r, false, 2000);
  }
}
