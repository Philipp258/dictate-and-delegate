package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

final class ChiefSkills {
  private ChiefSkills() {}

  static final String ROUTER = "dictate-and-delegate", TALKER = "dictate-and-delegate-talker";

  /** The second skill's name before the rename (3.1.0): the install removes it. */
  static final String OLD_ROUTER = "talk-router";
  static final String[] NAMES = {ROUTER, TALKER};

  static final String INSTALL_TITLE = "Dictate & Delegate: install skills";

  /** The line a chief gets when it's created or adopted, and an older chief once. */
  static final String START = "Messages from Dictate & Delegate, my voice app, come to this chat. Use the dictate-and-delegate skill for them.";

  /** The line a talker gets once, when it's set and whenever its skill changed. */
  static final String TALKER_START =
      "You're the talker in my hands-free calls from Dictate & Delegate: you do the talking while my chief of staff"
          + " does the work. Use the " + TALKER + " skill for every call.";

  /** Prefs: which talker was told, with which version of its skill: "<thread id>:<hash>". */
  static final String TALKER_TOLD = "talkerToldSkill";

  /** Prefs: the user's name (shared); per assistant, the hashes installed last time and the app version that checked. */
  static final String USER_NAME = "bbUserName", INSTALLED = "skillsInstalled", CHECKED_VERSION = "skillsCheckedVersion";

  /** Prefs: the chief was told to use the skills (new chiefs at once, older ones after install). */
  static final String CHIEF_TOLD = "chiefToldSkills2"; // 2: after the rename, chiefs hear the new names once.

  // ------------------------------------------------------------------ filling (unit-tested)

  /**
   * A template with its placeholders filled and its marker appended. Without a name, "{{NAME}}"
   * reads "the user"; without a link base, the notification has no Click header.
   */
  static String fill(String skill, String template, String name, String server, String topic, String linkBase) {
    String n = name == null ? "" : name.trim();
    String t = template;
    if (n.isEmpty()) t = t.replace("{{NAME}}'s", "the user's").replace("{{NAME}}", "the user");
    else {
      // In the front matter the name sits in a double-quoted YAML string: escape \ and ".
      int end = t.startsWith("---\n") ? t.indexOf("\n---", 4) : -1;
      String front = end < 0 ? "" : t.substring(0, end), body = end < 0 ? t : t.substring(end);
      t = front.replace("{{NAME}}", n.replace("\\", "\\\\").replace("\"", "\\\"")) + body.replace("{{NAME}}", n);
    }
    if (linkBase.isEmpty()) t = t.replace(" -H \"Click: {{LINK_BASE}}/threads/$BB_THREAD_ID\"", "");
    t = t.replace("{{LINK_BASE}}", linkBase).replace("{{NTFY_SERVER}}", server).replace("{{TOPIC}}", topic);
    if (!t.endsWith("\n")) t += "\n";
    return t + "\n<!-- " + skill + "-skill: " + hash(t) + " -->\n";
  }

  /** The first 12 hex digits of the SHA-256 of a filled file (without its marker). */
  static String hash(String filled) {
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(filled.getBytes(StandardCharsets.UTF_8));
      StringBuilder s = new StringBuilder();
      for (int i = 0; i < 6; i++) s.append(String.format("%02x", d[i]));
      return s.toString();
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  private static final Pattern MARKER = Pattern.compile("<!-- ([a-z-]+)-skill: ([0-9a-f]+) -->");

  private static final Pattern REVISION = Pattern.compile("<!-- dd-skills: (\\d+) -->");

  /**
   * Which revision of the app's skill texts a file is (counted up with every change of a template);
   * 0 for one from before 3.9.0. An app with older texts leaves newer ones alone: the phone and the
   * Mac aren't updated at the same moment, and each put its own back.
   */
  static int revision(String content) {
    Matcher m = REVISION.matcher(content);
    return m.find() ? Integer.parseInt(m.group(1)) : 0;
  }

  /** The hash in a filled file's marker; "" without one. */
  static String marker(String content) {
    Matcher m = MARKER.matcher(content);
    return m.find() ? m.group(2) : "";
  }

  /**
   * The skills bb should have: name → filled file. The talker's only with a talker set (and on):
   * a user without one doesn't wait for it, and setting one installs it.
   */
  static Map<String, String> filled(Context context, int assistant) throws Exception {
    BbBridge bb = new BbBridge(context, assistant);
    SharedPreferences prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    Map<String, String> files = new LinkedHashMap<>();
    for (String name : NAMES)
      if (!name.equals(TALKER) || !bb.talkerId().isEmpty())
        files.put(
          name,
            fill(name, template(context, name), prefs.getString(USER_NAME, ""), bb.ntfyServer(), bb.ntfyTopic(), bb.linkBase()));
    return files;
  }

  static String template(Context context, String name) throws IOException {
    try (InputStream in = context.getAssets().open("skills/" + name + "/SKILL.md")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** "dictate-and-delegate:<hash>,dictate-and-delegate-talker:<hash>": what's installed when all is current. */
  static String summary(Map<String, String> files) {
    StringBuilder s = new StringBuilder();
    for (Map.Entry<String, String> e : files.entrySet())
      s.append(s.length() == 0 ? "" : ",").append(e.getKey()).append(':').append(marker(e.getValue()));
    return s.toString();
  }

  // ------------------------------------------------------------------ bb snippets

  /** The IDs of the installed user skills of the app: {name: id}, without the missing ones. */
  static String listSnippet() {
    return "const l = await bb.json([\"skill\",\"list\"]);\n"
        + "const out = {};\n"
        + "for (const name of [\"" + ROUTER + "\",\"" + TALKER + "\",\"" + OLD_ROUTER + "\"]) {\n"
        + "  const s = (l.skills || []).find(x => x.name === name && x.scope === \"bb-user\");\n"
        + "  if (s) out[name] = s.id;\n"
        + "}\n"
        + "return out;";
  }

  static String contentSnippet(String id) {
    return "const f = await bb.json([\"skill\",\"show\"," + BbBridge.js(id) + "]);\nreturn {content: f.content || \"\"};";
  }

  /** What bb has: per skill its marker ("" missing, "old" unmarked) and revision, and which were changed after the app wrote them. */
  record Installed(JSONObject skills, JSONObject revisions, List<String> changed) {}

  static Installed installed(BbBridge bb) throws Exception {
    JSONObject ids = readTwice(bb, listSnippet()), contents = new JSONObject();
    for (var i = ids.keys(); i.hasNext(); ) {
      String name = i.next();
      contents.put(name, readTwice(bb, contentSnippet(ids.getString(name))).optString("content"));
    }
    return installed(contents);
  }

  /** One short read of bb, tried once more when it fails: a single hiccup shouldn't fail the whole check. */
  private static JSONObject readTwice(BbBridge bb, String snippet) throws Exception {
    try {
      return bb.read(snippet);
    } catch (IOException e) {
      return bb.read(snippet);
    }
  }

  static Installed installed(JSONObject contents) throws org.json.JSONException {
    JSONObject skills = new JSONObject(), revisions = new JSONObject();
    List<String> changed = new ArrayList<>();
    for (String name : new String[] {ROUTER, TALKER, OLD_ROUTER}) {
      if (!contents.has(name)) {
        skills.put(name, "");
        continue;
      }
      String content = contents.getString(name), marker = marker(content);
      skills.put(name, marker.isEmpty() ? "old" : marker);
      revisions.put(name, revision(content));
      if (!name.equals(OLD_ROUTER) && !untouched(content)) changed.add(name);
    }
    return new Installed(skills, revisions, changed);
  }

  /** Still what an app wrote: the marker line comes last and holds the hash of the text before it. */
  static boolean untouched(String content) {
    String text = content.replace("\r\n", "\n");
    Matcher m = MARKER.matcher(text);
    if (!m.find() || !text.substring(m.end()).isBlank()) return false;
    String before = text.substring(0, m.start());
    return before.endsWith("\n") && hash(before.substring(0, before.length() - 1)).equals(m.group(2)) || hash(before).equals(m.group(2));
  }

  /**
   * The install thread's brief, for a capable colleague: what the skills are for, where bb reads
   * them, what done looks like, and the files; it may fix what obviously wouldn't load. The app
   * never needs the files byte for byte: it only reads each file's marker line (installed,
   * marker), so a file the thread fixed still counts as current, and after the thread is done the
   * app checks bb itself (both skills listed, talk-router gone) before it says "Installed".
   */
  static String installPrompt(Map<String, String> files) {
    List<String> names = new ArrayList<>();
    for (String n : files.keySet()) names.add("`" + n + "`");
    String listed =
        names.size() > 1
            ? String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1)
            : String.join("", names);
    StringBuilder s =
        new StringBuilder(
            "Please install or update "
                + (files.size() == 1 ? "a bb user skill" : "bb user skills")
                + " from Dictate & Delegate, the voice app on the user's phone: "
                + listed
                + ". "
                + about(files.keySet())
                + " Install exactly what's below; other skills of the app that bb has already aren't part of this and stay as they are.\n\n"
                + "bb loads user skills only from its data folder on the bb server (`<data folder>/skills/<name>/SKILL.md`), which isn't always `~/.bb/skills`: a copy anywhere else isn't loaded. For a skill bb already lists as a user skill (`bb skill list --json`), replace it through bb: save the file to a temporary path, then run `bb skill update <id> --file <path> --revision <revision>` with the revision from `bb skill show <id> --json`. For one bb doesn't list yet, create `<folder>/<name>/SKILL.md`, where `<folder>` is the folder holding the other user skills (from their `filePath`), or `$BB_DATA_DIR/skills` if there are none. Each file ends with a line like `<!-- dictate-and-delegate-skill: 3f2a9c1b04de -->`: the app reads that line to tell whether the installed skill is current, so keep it as it is. If something in a file wouldn't load (bb skips a skill whose front matter isn't valid YAML, for example), fix it the way the author obviously meant, and keep the meaning.\n\n"
                + "`dictate-and-delegate` used to be called `"
                + OLD_ROUTER
                + "`; if bb lists it, remove it (`bb skill delete <id>`).\n\n"
                + "You're done when `bb skill list` shows each skill below as a user skill, `bb skill show` of each ends with the marker line of its file below, and there's no `"
                + OLD_ROUTER
                + "`. Then reply with one short line saying so; if you couldn't, say what you found and where. This is housekeeping, so no notification.\n");
    for (Map.Entry<String, String> e : files.entrySet())
      s.append("\n===== ")
          .append(e.getKey())
          .append("/SKILL.md (begins on the next line) =====\n")
          .append(e.getValue())
          .append("===== end of ")
          .append(e.getKey())
          .append(" =====\n");
    return s.toString();
  }

  /** What each skill is for, only the ones in this brief: one named without its text was reported as missing. */
  private static String about(java.util.Set<String> names) {
    List<String> out = new ArrayList<>();
    if (names.contains(ROUTER)) out.add("`dictate-and-delegate` explains the messages the app sends and how to notify the user or send text back through ntfy.");
    if (names.contains(TALKER)) out.add("`dictate-and-delegate-talker` is for the talker, the thread that does the talking in the user's hands-free calls.");
    return String.join(" ", out);
  }

  static final String INSTALL_MODEL = "claude-opus-5-6";

  static String spawnSnippet(String prompt) {
    return spawnSnippet(prompt, "");
  }

  static String spawnSnippet(String prompt, String chief) {
    String base = "[\"thread\",\"spawn\",\"--project\"," + BbBridge.js(BbBridge.PROJECT) + ",\"--title\"," + BbBridge.js(INSTALL_TITLE) + ",\"--prompt-file\",\"-\"]";
    String more =
        (chief.isEmpty() ? "" : "\"--parent-thread\"," + BbBridge.js(chief) + ",")
            + "\"--model\"," + BbBridge.js(INSTALL_MODEL) + ",\"--reasoning-level\",\"medium\",\"--service-tier\",\"default\"";
    return "const base = " + base + ", prompt = " + BbBridge.js(prompt) + ";\n"
        + "let r = await bb.cli([...base, " + more + ", \"--json\"], {stdin: prompt}), plain = \"\";\n"
        + "if (r.exitCode !== 0) {\n"
        + "  plain = String((r.json && r.json.error && r.json.error.message) || r.stderr || r.stdout || \"\").slice(0, 200);\n"
        // Only when bb said no to how it was asked: after a stall or a break the first may be running.
        + "  if (!/HTTP 4\\d\\d|unknown option|invalid/i.test(plain)) throw new Error(plain || \"bb couldn't start the install chat\");\n"
        + "  r = {json: await bb.json(base, {stdin: prompt})};\n"
        + "}\n"
        + "return {id: r.json.id, status: r.json.status, plain};";
  }

  static String archiveSnippet(String id) {
    return "await bb.json([\"thread\",\"archive\"," + BbBridge.js(id) + "]);\nreturn {archived: true};";
  }

  /** Which skills differ from what bb has (missing, unmarked or another hash), and the old one if it's still there. */
  static List<String> outdated(Map<String, String> files, JSONObject installed) {
    List<String> out = new ArrayList<>();
    for (Map.Entry<String, String> e : files.entrySet())
      if (!marker(e.getValue()).equals(installed.optString(e.getKey()))) out.add(e.getKey());
    if (!installed.optString(OLD_ROUTER).isEmpty()) out.add(OLD_ROUTER);
    return out;
  }

  // ------------------------------------------------------------------ keeping bb current

  /** Where the install stands, for setup and Settings → bb. */
  enum State {
    IDLE,
    CHECKING,
    INSTALLING,
    INSTALLED,
    FAILED
  }

  /** Each assistant's bb is kept current on its own: where its install stands, and why it failed. */
  private static final State[] states = {State.IDLE, State.IDLE};

  private static final String[] problems = {"", ""};

  /** What the last check found worth knowing although it worked ("" nothing). */
  private static final String[] notes = {"", ""};

  static String note(int assistant) {
    return notes[assistant];
  }
  private static final boolean[] running = new boolean[Assistants.COUNT];

  static State state(int assistant) {
    return states[assistant];
  }

  static String problem(int assistant) {
    return problems[assistant];
  }

  /** For the tests: back to the start. */
  static void reset() {
    for (int a = 0; a < Assistants.COUNT; a++) {
      states[a] = State.IDLE;
      problems[a] = "";
    }
  }

  /** An assistant's own name for one of these settings (Assistants.key). */
  private static String k(int assistant, String name) {
    return Assistants.key(assistant, name);
  }

  /** How long the app waits for the install thread, polling every few seconds. */
  static long installWaitMs = 4 * 60_000, pollMs = 3000;

  /** Once the chief's skills are in, how long the talker's may still take. */
  static long talkerGraceMs = 20_000;

  /** Why the talker's skill isn't in bb, and why the talker couldn't be told; "" when all is well. */
  static volatile String talkerSkillProblem = "", talkerTellProblem = "";

  /** What the talker setting says is wrong, "" when nothing is. */
  static String talkerProblem() {
    return !talkerSkillProblem.isEmpty() ? talkerSkillProblem : talkerTellProblem;
  }

  /** Brings every connected assistant's bb up to date (see below). */
  static void sync(Context context, boolean force) {
    for (int a = 0; a < Assistants.COUNT; a++) sync(context, a, force);
  }

  /**
   * Brings an assistant's bb skills up to date in the background, filled with its own topic, server
   * and link. Without force it only asks bb when something changed since the last install: the
   * filled files (template, name, topic, server, link) or the app version.
   */
  static synchronized void sync(Context context, int assistant, boolean force) {
    Context app = context.getApplicationContext();
    // Answers from the chat need no skills: nothing is installed or changed in bb then.
    if (running[assistant] || !new BbBridge(app, assistant).connected() || new BbBridge(app, assistant).fromChat()) return;
    SharedPreferences prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE);
    Map<String, String> files;
    try {
      files = filled(app, assistant);
    } catch (Exception ex) {
      return;
    }
    boolean same =
        summary(files).equals(prefs.getString(k(assistant, INSTALLED), ""))
            && prefs.getInt(k(assistant, CHECKED_VERSION), 0) == BuildConfig.VERSION_CODE;
    if (same && !force) {
      states[assistant] = State.INSTALLED;
      if (!talkerTold(app, assistant, files)) new Thread(() -> safelyTellTalker(app, assistant), "talker-skill").start();
      return;
    }
    running[assistant] = true;
    new Thread(
            () -> {
              try {
                List<String> missing = ensure(app, assistant, files);
                // The talker's skill if bb didn't take it: tried again at the next sync, and said
                // on its own, never as the chief's skills failing.
                Map<String, String> got = new LinkedHashMap<>(files);
                for (String name : missing) got.remove(name);
                prefs.edit().putString(k(assistant, INSTALLED), summary(got)).putInt(k(assistant, CHECKED_VERSION), BuildConfig.VERSION_CODE).apply();
                // The talker is the first assistant's (Settings → Hands-free): only its sync says how it is.
                if (assistant == 0) talkerSkillProblem = missing.contains(TALKER) ? tr("bb didn't install the talker's skill. It's tried again next time.") : "";
                states[assistant] = State.INSTALLED;
                problems[assistant] = "";
                if (assistant == 0) Telemetry.settled("skills", "skills");
                tellOlderChief(app, assistant);
              } catch (Exception ex) {
                problems[assistant] = DictationService.friendly(ex);
                states[assistant] = State.FAILED;
                if (assistant == 0) Telemetry.problem("skills", "skills", Telemetry.error(ex));
              } finally {
                running[assistant] = false;
              }
              safelyTellTalker(app, assistant); // Its own try: a talker that can't be told is said apart.
            },
            "chief-skills")
        .start();
  }

  /**
   * Checks bb and, if needed, installs through a thread and waits for it. Blocks. Only the chief's
   * skills must be there for it to succeed; returns the optional ones (the talker's) still missing.
   */
  static List<String> ensure(Context app, int assistant, Map<String, String> files) throws Exception {
    BbBridge bb = new BbBridge(app, assistant);
    states[assistant] = State.CHECKING;
    Installed has = installed(bb);
    // Newer texts from the user's other device stay, and so does one somebody changed in bb: it's theirs now.
    List<String> newer = newer(files, has.revisions), changed = new ArrayList<>(has.changed);
    Map<String, String> wanted = files;
    changed.removeIf(n -> !wanted.containsKey(n) || newer.contains(n) || marker(wanted.get(n)).equals(has.skills.optString(n)));
    notes[assistant] =
        (newer.isEmpty() ? "" : tr("bb has newer texts from another device (%1$s); they stay. Update this app to match.", String.join(", ", newer)))
            + (changed.isEmpty() ? "" : (newer.isEmpty() ? "" : "\n") + tr("Changed in bb, so the app leaves them as they are: %1$s. To get the app's own text back, delete the skill in bb and check again.", String.join(", ", changed)));
    if (!newer.isEmpty() || !changed.isEmpty()) {
      files = new LinkedHashMap<>(files);
      for (String n : newer) files.remove(n);
      for (String n : changed) files.remove(n);
    }
    List<String> outdated = outdated(files, has.skills);
    // Nothing of this app's to install (bb's are all newer): the newer app takes the old one away.
    if (outdated.isEmpty() || files.isEmpty()) return List.of();
    states[assistant] = State.INSTALLING;
    JSONObject started = bb.run(spawnSnippet(installPrompt(files), bb.chiefId()));
    String id = started.optString("id"), plain = started.optString("plain");
    if (!plain.isEmpty()) notes[assistant] = tr("The install chat runs on bb's default settings, not below the chief: %1$s", plain);
    if (id.isEmpty()) throw new IOException(tr("bb didn't say which thread it created."));
    boolean failed = false;
    try {
      long until = SystemClock.elapsedRealtime() + installWaitMs, talkerSince = 0;
      while (true) {
        Thread.sleep(pollMs);
        JSONObject skills = installed(bb).skills;
        List<String> left = outdated(files, skills);
        if (left.isEmpty()) return List.of();
        if (!left.contains(ROUTER) && !left.contains(OLD_ROUTER)) {
          // The chief's are in: the talker's gets a little longer (written last), then it's said apart.
          if (talkerSince == 0) talkerSince = SystemClock.elapsedRealtime();
          if (SystemClock.elapsedRealtime() - talkerSince > talkerGraceMs) return left;
        }
        if (SystemClock.elapsedRealtime() > until) {
          // What bb has, and the thread kept (not archived) with what it did: never just "try again".
          failed = true;
          throw new IOException(tr("bb didn't install the chief's skills in time (%1$s). The install thread \"%2$s\" (%3$s) is kept in bb so you can see what it did. Try again.", whatBbHas(left, skills), INSTALL_TITLE, id));
        }
      }
    } finally {
      try {
        if (!failed) bb.run(archiveSnippet(id));
      } catch (Exception ignored) {
        /* The thread stays; it did its job or failed. */
      }
    }
  }

  /** The skills bb has in a higher revision than this app's. */
  static List<String> newer(Map<String, String> files, JSONObject revisions) {
    List<String> out = new ArrayList<>();
    for (Map.Entry<String, String> e : files.entrySet())
      if (revisions != null && revisions.optInt(e.getKey()) > revision(e.getValue())) out.add(e.getKey());
    return out;
  }

  /** For a failed install: per skill still not current, what bb has. */
  static String whatBbHas(List<String> left, JSONObject skills) {
    List<String> out = new ArrayList<>();
    for (String n : left) {
      String h = skills == null || !skills.has(n) ? "" : skills.optString(n);
      out.add(n + ": " + (h.isEmpty() ? "not in bb" : h.equals("old") ? "bb has a version without the marker" : "bb has another version (" + h + ")"));
    }
    return String.join("; ", out);
  }

  /** What TALKER_TOLD holds once this talker was told about this version of its skill; "" without a talker. */
  static String talkerToldValue(String talker, Map<String, String> files) {
    return talker.isEmpty() ? "" : talker + ":" + marker(files.get(TALKER));
  }

  static boolean talkerTold(Context app, int assistant, Map<String, String> files) {
    String value = talkerToldValue(new BbBridge(app, assistant).talkerId(), files);
    return value.isEmpty() || value.equals(app.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(k(assistant, TALKER_TOLD), ""));
  }

  /**
   * The talker (set and on) gets TALKER_START once: when it's set or changed, and whenever its
   * skill changed. Only once bb has the current skills, so it finds the one it's told to use.
   */
  static synchronized void tellTalker(Context app, int assistant) throws Exception {
    SharedPreferences prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE);
    Map<String, String> files = filled(app, assistant);
    if (talkerTold(app, assistant, files) || !summary(files).equals(prefs.getString(k(assistant, INSTALLED), ""))) return;
    BbBridge bb = new BbBridge(app, assistant);
    String talker = bb.talkerId();
    bb.send(talker, TALKER_START);
    prefs.edit().putString(k(assistant, TALKER_TOLD), talkerToldValue(talker, files)).apply();
  }

  /** The same, for a background thread: a failure is said apart, and tried again at the next call or sync. */
  static void safelyTellTalker(Context app, int assistant) {
    if (assistant != 0) return; // Only the first assistant has a talker.
    try {
      tellTalker(app, assistant);
      talkerTellProblem = "";
    } catch (Exception ex) {
      talkerTellProblem = tr("Couldn't tell the talker to use its skill: %1$s", DictationService.friendly(ex));
      android.util.Log.w("TalkRouter", "talker not told: " + ex);
    }
  }

  /** A chief from before the skills gets the one line once, now that they're there. */
  static void tellOlderChief(Context app, int assistant) throws Exception {
    BbBridge bb = new BbBridge(app, assistant);
    SharedPreferences prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE);
    if (bb.chiefId().isEmpty() || prefs.getBoolean(k(assistant, CHIEF_TOLD), false)) return;
    bb.send(bb.chiefId(), START);
    prefs.edit().putBoolean(k(assistant, CHIEF_TOLD), true).apply();
  }
}
