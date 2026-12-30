package app.driftdictation;

import static app.driftdictation.I18n.tr;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The app's settings as a file, the same one on Android and the Mac (its api.js): { app, format,
 * from, version, exported, prefs }. Settings only: no keys, links, notes or recordings. A setting
 * has the same name and values on both; one only the other app has is passed over.
 *
 * <p>Each is written with the value in effect, also when it was never changed: otherwise a default
 * here would leave the other device's own value standing.
 */
final class SettingsFile {
  private SettingsFile() {}

  static final String APP = "dictate-and-delegate", NAME = "Dictate & Delegate settings.json", TEMPLATES = "templates", WORDS = "profileWords";
  static final int FORMAT = 1, MAX = 2_000_000;

  /** A setting: what it is when never changed, and what it takes (throws for anything else). */
  private record Def(Object fallback, UnaryOperator<Object> check) {}

  private static final Map<String, Def> SETTINGS = new LinkedHashMap<>();

  static {
    List<String> models = new ArrayList<>(Profile.OFFERED), others = new ArrayList<>(Profile.OFFERED), claude = new ArrayList<>(), voices = new ArrayList<>();
    others.addAll(List.of("", "none"));
    for (Anthropic.Claude c : Anthropic.MODELS) claude.add(c.id());
    for (Voice.Choice c : Voice.CHOICES) voices.add(c.id());
    put("model", Profile.DEFAULT_MODEL, oneOf(models));
    put("fallbackModel", "", oneOf(others));
    put(TextModel.PREF_CLAUDE, Anthropic.MODELS.get(0).id(), oneOf(claude));
    put(TextModel.PREF_MODEL, TextModel.MODEL, text(1, 300));
    put(TextModel.PREF_NAME, TextModel.NAME, text(1, 300));
    put("processingPrompt", "", text(0, 100_000));
    put("profileTopics", "[]", v -> list(v).toString());
    put(WORDS, "[]", v -> list(v).toString());
    put("profileAbout", "", text(0, 100_000));
    put(TEMPLATES, "[]", v -> json(templates(v)));
    put(SendWord.VOICE, Voice.DEFAULT.id(), oneOf(voices));
    put(SendWord.SEND_WORDS, SendWord.DEFAULT_SEND, text(0, 400));
    put(SendWord.VOICE_WAIT_MS, SendWord.DEFAULT_VOICE_WAIT_MS, whole(0, 600_000));
    put("retainAudio", true, SettingsFile::bool);
    put(ChatHub.MINE, "", v -> Languages.known(String.valueOf(v)) || "".equals(v) ? v : bool(v));
    put(TalkAccess.SERVICE, TalkAccess.AUTO, oneOf(services()));
    put(TalkAccess.BACKUP, TalkAccess.AUTO, SettingsFile::order);
    put(TalkAccess.VOICES, false, SettingsFile::bool);
    put(TalkAccessibility.KEY_CHOOSES, false, SettingsFile::bool);
    put(Telemetry.ON, true, SettingsFile::bool);
    // Only on Android.
    put(TalkAccessibility.VOLUME_KEY, TalkAccessibility.OFF, oneOf(List.of(TalkAccessibility.OFF, TalkAccessibility.DOWN, TalkAccessibility.UP)));
    put(TalkAccessibility.HOLD_MS, TalkAccessibility.DEFAULT_HOLD_MS, whole(200, 2000));
    put(CallAudio.BLUETOOTH, CallAudio.BOTH, oneOf(List.of(CallAudio.BOTH, CallAudio.SOUND, CallAudio.NONE)));
  }

  /** Which live services take over, in their order (TalkAccess.BACKUP). */
  private static Object order(Object v) {
    if (!(v instanceof String s)) throw wrong();
    if (!s.isEmpty()) for (String t : s.split(",", -1)) if (!TalkAccess.SERVICES.containsKey(t.startsWith("-") ? t.substring(1) : t)) throw wrong();
    return s;
  }

  /** The live services, and none chosen. */
  private static List<String> services() {
    List<String> all = new ArrayList<>(List.of(TalkAccess.AUTO));
    all.addAll(TalkAccess.SERVICES.keySet());
    return all;
  }

  private static void put(String name, Object fallback, UnaryOperator<Object> check) {
    SETTINGS.put(name, new Def(fallback, check));
  }

  // ------------------------------------------------------------------ what a setting takes

  private static IllegalArgumentException wrong() {
    return new IllegalArgumentException();
  }

  private static Object bool(Object v) {
    if (v instanceof Boolean) return v;
    throw wrong();
  }

  private static UnaryOperator<Object> oneOf(List<String> values) {
    return v -> {
      if (v instanceof String && values.contains(v)) return v;
      throw wrong();
    };
  }

  private static UnaryOperator<Object> text(int min, int max) {
    return v -> {
      if (v instanceof String s && s.length() >= min && s.length() <= max) return s;
      throw wrong();
    };
  }

  private static double number(Object v, double min, double max) {
    if (v instanceof Number n && n.doubleValue() >= min && n.doubleValue() <= max) return n.doubleValue();
    throw wrong();
  }

  private static UnaryOperator<Object> whole(int min, int max) {
    return v -> (int) Math.round(number(v, min, max));
  }

  private static JSONArray array(Object v) {
    try {
      return new JSONArray((String) v);
    } catch (JSONException | ClassCastException | NullPointerException ex) {
      throw wrong();
    }
  }

  /** A list of texts, kept as JSON text. */
  private static JSONArray list(Object v) {
    JSONArray a = array(v), out = new JSONArray();
    for (int i = 0; i < a.length(); i++)
      if (a.opt(i) instanceof String s) {
        if (!s.isBlank()) out.put(s.trim());
      } else throw wrong();
    return out;
  }

  /** The templates in a list; an entry that isn't one is left out (leftOut: one was). */
  private static List<Templates.Template> templates(Object v, boolean[] leftOut) {
    JSONArray a = array(v);
    List<Templates.Template> out = new ArrayList<>();
    for (int i = 0; i < a.length(); i++) {
      JSONObject t = a.optJSONObject(i);
      if (t != null && t.opt("id") instanceof String id && !id.isEmpty() && t.opt("name") instanceof String name && t.opt("text") instanceof String text)
        out.add(new Templates.Template(id, name.trim(), text.trim().length() > Templates.MAX_TEXT ? text.trim().substring(0, Templates.MAX_TEXT) : text.trim()));
      else leftOut[0] = true;
    }
    return out;
  }

  static List<Templates.Template> templates(Object v) {
    return templates(v, new boolean[1]);
  }

  private static String json(List<Templates.Template> list) {
    JSONArray a = new JSONArray();
    try {
      for (Templates.Template t : list) a.put(new JSONObject().put("id", t.id()).put("name", t.name()).put("text", t.text()));
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
    return a.toString();
  }

  // ------------------------------------------------------------------ the file

  /** all: the settings as stored, templates among them. */
  static String write(Map<String, ?> all, String version, long now) throws JSONException {
    JSONObject prefs = new JSONObject();
    for (Map.Entry<String, Def> x : SETTINGS.entrySet()) {
      Object v = value(all, x.getKey());
      prefs.put(x.getKey(), v instanceof Float ? new BigDecimal(v.toString()).doubleValue() : v);
    }
    return new JSONObject().put("app", APP).put("format", FORMAT).put("from", "android").put("version", version).put("exported", java.time.Instant.ofEpochMilli(now).toString()).put("prefs", prefs).toString(2) + "\n";
  }

  /** The value in effect: what is stored, or what counts without it. */
  private static Object value(Map<String, ?> all, String name) {
    Def d = SETTINGS.get(name);
    try {
      return all.get(name) == null ? d.fallback() : d.check().apply(all.get(name));
    } catch (IllegalArgumentException old) {
      return d.fallback();
    }
  }

  /** Settings only the Mac's app has, or files of earlier versions did: passed over. */
  private static final java.util.Set<String> NOT_HERE = java.util.Set.of("hotkey", "callHotkey", "insertMethod", "autoInsert", "windowLog", "macVoice", "onboarded", "micDevice",
          // Of hands-free calls and the bubble, until 4.2.
          "hfSounds", "hfGate", "hfOpenAudio", "hfEndOfTurnPauseMs", "hfLive", "hfLiveModel", "hfEndWords", "hfTakeMs", "bubbleOpacity", "bubbleMode");

  /**
   * What a file holds for this app; the settings whose value it can't use, or not all of it; names
   * no app of today knows; and whether it had keys (files of the Mac before the shared format).
   */
  record Read(Map<String, Object> values, List<String> skipped, List<String> unknown, boolean keys) {}

  /** Throws, in plain words, when it isn't one of our files. */
  static Read read(String text) throws IOException {
    JSONObject root;
    try {
      root = new JSONObject(text.length() > MAX ? "" : text.startsWith("\ufeff") ? text.substring(1) : text);
      if (!APP.equals(root.opt("app"))) throw new JSONException("another file");
    } catch (JSONException ex) {
      throw new IOException(tr("This file isn't a Dictate & Delegate settings file."));
    }
    Object format = root.has("format") ? root.opt("format") : FORMAT;
    JSONObject prefs = root.optJSONObject("prefs");
    if (!(format instanceof Number n) || n.doubleValue() < 1 || n.doubleValue() != Math.rint(n.doubleValue())) throw new IOException(tr("The settings file is damaged."));
    if (n.doubleValue() > FORMAT) throw new IOException(tr("This file is from a newer version of the app. Update this one first."));
    if (prefs == null) throw new IOException(tr("The settings file is damaged."));
    Map<String, Object> values = new LinkedHashMap<>();
    List<String> skipped = new ArrayList<>(), unknown = new ArrayList<>();
    for (Map.Entry<String, Def> x : SETTINGS.entrySet()) {
      if (!prefs.has(x.getKey())) continue;
      try {
        values.put(x.getKey(), x.getValue().check().apply(prefs.opt(x.getKey())));
        boolean[] leftOut = {false};
        if (x.getKey().equals(TEMPLATES)) templates(prefs.opt(TEMPLATES), leftOut);
        if (leftOut[0]) skipped.add(TEMPLATES);
      } catch (IllegalArgumentException ex) {
        skipped.add(x.getKey());
      }
    }
    for (java.util.Iterator<String> i = prefs.keys(); i.hasNext(); ) {
      String name = i.next();
      if (!SETTINGS.containsKey(name) && !NOT_HERE.contains(name)) unknown.add(name);
    }
    JSONObject keys = root.optJSONObject("keys");
    return new Read(values, skipped, unknown, keys != null && keys.length() > 0);
  }

  /**
   * The values to store: those of the file, but the templates and words added to the ones there are,
   * and a text you wrote here isn't replaced by none. The same file again changes nothing.
   */
  static Map<String, Object> merged(Map<String, ?> all, Map<String, Object> values) {
    Map<String, Object> out = new LinkedHashMap<>(values);
    for (String text : new String[] {"processingPrompt", "profileAbout"}) if (values.get(text) instanceof String s && s.isBlank()) out.remove(text);
    if (values.containsKey(TEMPLATES)) {
      out.put(TEMPLATES, json(added(templates(value(all, TEMPLATES)), templates(values.get(TEMPLATES)))));
    }
    if (values.containsKey(WORDS)) {
      Map<String, String> words = new LinkedHashMap<>();
      for (Object v : new Object[] {value(all, WORDS), values.get(WORDS)}) {
        JSONArray a = list(v);
        for (int i = 0; i < a.length(); i++) words.putIfAbsent(a.optString(i).toLowerCase(Locale.ROOT), a.optString(i));
      }
      out.put(WORDS, new JSONArray(words.values()).toString());
    }
    return out;
  }

  /**
   * The templates here with the file's (the Mac does the same, step by step): one with the same ID is
   * replaced where it stands, a new one goes to the end, unless the same name and text are here
   * already. A name that is taken gets a number: asked for by name, only the first would be found.
   */
  private static List<Templates.Template> added(List<Templates.Template> mine, List<Templates.Template> file) {
    Map<String, Templates.Template> theirs = new LinkedHashMap<>(), out = new LinkedHashMap<>();
    for (Templates.Template t : file) theirs.putIfAbsent(t.id(), t);
    java.util.Set<String> names = new java.util.HashSet<>(), same = new java.util.HashSet<>();
    for (Templates.Template t : mine) {
      out.put(t.id(), t);
      if (theirs.containsKey(t.id())) continue; // Its name is free again.
      names.add(t.name().toLowerCase(Locale.ROOT));
      same.add(t.name().toLowerCase(Locale.ROOT) + "\n" + t.text());
    }
    for (Templates.Template t : theirs.values()) {
      if (!out.containsKey(t.id()) && same.contains(t.name().toLowerCase(Locale.ROOT) + "\n" + t.text())) continue;
      String name = t.name();
      for (int n = 2; !t.name().isEmpty() && names.contains(name.toLowerCase(Locale.ROOT)); n++) name = t.name() + " (" + n + ")";
      names.add(name.toLowerCase(Locale.ROOT));
      out.put(t.id(), new Templates.Template(t.id(), name, t.text()));
    }
    return new ArrayList<>(out.values());
  }

  // ------------------------------------------------------------------ this phone's settings

  private static Map<String, Object> stored(android.content.Context c) throws Exception {
    Map<String, Object> all = new java.util.HashMap<>(c.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getAll());
    all.put(TEMPLATES, new Vault(c).get(TEMPLATES).isEmpty() ? "[]" : new Vault(c).get(TEMPLATES));
    return all;
  }

  static String export(android.content.Context c) throws Exception {
    return write(stored(c), BuildConfig.VERSION_NAME, System.currentTimeMillis());
  }

  /** Not on the main thread. Throws when they couldn't be stored. */
  static void apply(android.content.Context c, Read file) throws Exception {
    Map<String, Object> values = merged(stored(c), file.values());
    if (values.containsKey(TEMPLATES)) new Vault(c).put(TEMPLATES, (String) values.get(TEMPLATES));
    android.content.SharedPreferences.Editor e = c.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit();
    for (Map.Entry<String, Object> x : values.entrySet()) {
      Object v = x.getValue();
      if (x.getKey().equals(TEMPLATES)) continue;
      if (v instanceof Boolean b) e.putBoolean(x.getKey(), b);
      else if (v instanceof Integer i) e.putInt(x.getKey(), i);
      else if (v instanceof Float f) e.putFloat(x.getKey(), f);
      else e.putString(x.getKey(), (String) v);
    }
    if (!file.unknown().isEmpty()) NetLog.event("settings file", "", "not known here: " + String.join(", ", file.unknown().subList(0, Math.min(50, file.unknown().size()))), "", "");
    if (!e.commit()) throw new IOException(tr("Could not save your changes"));
    if (values.get(Telemetry.ON) instanceof Boolean on) Telemetry.turn(c, on);
    if (Boolean.FALSE.equals(values.get("retainAudio"))) new AudioArchive(c).prune();
  }
}
