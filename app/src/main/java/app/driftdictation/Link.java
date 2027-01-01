package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * An assistant's link on this phone: the one link the user pasted (in the Vault), the connection
 * over it (LinkClient, its state in a file), and where what comes over it goes: into the chat that
 * asked (ChatHub), or, for notes from before there were chats, onto the note. The app knows nothing of what is behind it but the name it gives itself
 * and the page it offers to open.
 */
final class Link implements LinkClient.Listener {
  /** The Vault's entry with the link, and the settings beside it, per assistant (Assistants.key). */
  static final String ADDRESS = "linkAddress", HOST = "linkHost", NAME = "linkName", OPEN = "linkOpen", ACCEPTS = "linkAccepts", SINCE = "linkSince";

  /** A message of a dictation is waited for this long: without a connection, and in all. */
  static final long GONE_MS = 8_000, WAIT_MS = 60_000;

  private static final Link[] LINKS = new Link[Assistants.COUNT];

  final Context context;
  final int assistant;
  final LinkClient client;

  private Link(Context context, int assistant, LinkClient.Address address) throws IOException {
    this.context = context;
    this.assistant = assistant;
    client = client(address, disk(state(context, assistant)), this);
    if (client.broken == null) return;
    // Its state couldn't be read, so it begins anew: what had waited in it may be lost, and you hear of it.
    File bad = state(context, assistant);
    try {
      Files.move(bad.toPath(), new File(bad.getPath() + ".unreadable").toPath(), StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException ex) {
      NetLog.event("link: unreadable state not kept", "", ex.getClass().getSimpleName(), "", "");
    }
    new Thread(
            () -> {
              Problems.linkStateLost(context, assistant);
              Outbox.failure(context, "link-state:" + assistant, "call", "The link's stored state", client.broken);
            },
            "link-state")
        .start();
  }

  private static LinkClient client(LinkClient.Address address, LinkClient.Disk disk, LinkClient.Listener listener) throws IOException {
    return new LinkClient(address, "android", BuildConfig.VERSION_NAME, android.os.Build.MODEL, disk, listener, android.os.SystemClock::elapsedRealtime);
  }

  private static SharedPreferences settings(Context c) {
    return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }

  // ------------------------------------------------------------------ setting it up

  /** Is a link set up for this assistant? */
  static boolean ready(Context c, int assistant) {
    return !host(c, assistant).isEmpty();
  }

  /** The host behind the link, "" without one. */
  static String host(Context c, int assistant) {
    return settings(c).getString(Assistants.key(assistant, HOST), "");
  }

  /** Which link it is, "" without one: a new one from the same place is another (its side doesn't know what the old one began). */
  static String identity(Context c, int assistant) {
    String since = settings(c).getString(Assistants.key(assistant, SINCE), "");
    return host(c, assistant) + (since.isEmpty() || host(c, assistant).isEmpty() ? "" : "#" + since);
  }

  /** The page where the conversation can be read, "" without one. */
  static String open(Context c, int assistant) {
    String open = settings(c).getString(Assistants.key(assistant, OPEN), "");
    return open.startsWith("https://") ? open : "";
  }

  static boolean accepts(Context c, int assistant, String what) {
    return (" " + settings(c).getString(Assistants.key(assistant, ACCEPTS), "") + " ").contains(" " + what + " ");
  }

  /** Opens a page in the browser, always in the same tab of it. */
  static android.content.Intent view(String page) {
    return new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(page))
        .putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, "app.driftdictation.assistant")
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
  }

  /** The assistant's link; null when none is set up. Throws when it's there but can't be used. */
  static Link of(Context c, int assistant) throws IOException {
    synchronized (LINKS) {
      if (LINKS[assistant] != null) return LINKS[assistant];
      if (!ready(c, assistant)) return null;
      Context app = c.getApplicationContext();
      LinkClient.Address address;
      try {
        address = LinkClient.Address.parse(new Vault(app).get(Assistants.key(assistant, ADDRESS)));
      } catch (Exception ex) {
        throw new IOException(tr("The link couldn't be read from this phone's storage: %1$s. Paste it again under Assistants.", String.valueOf(ex.getMessage())));
      }
      if (address == null) throw new IOException(tr("The link couldn't be read from this phone's storage: %1$s. Paste it again under Assistants.", "–"));
      return LINKS[assistant] = new Link(app, assistant, address);
    }
  }

  /** The address behind it. */
  String at() {
    return client.at();
  }

  /** The same; throws in plain words when none is set up. */
  static Link need(Context c, int assistant) throws IOException {
    Link l = of(c, assistant);
    if (l == null) throw new IOException(Assistants.needsLink(c, assistant) ? tr("Your assistant needs a new link: paste it under Assistants.") : tr("%1$s isn't set up: see Assistants.", Assistants.name(c, assistant)));
    return l;
  }

  /** The same for what can do without: null when there is none or it can't be used (logged). */
  static Link quietly(Context c, int assistant) {
    try {
      return of(c, assistant);
    } catch (IOException ex) {
      NetLog.event("link: can't be used", "", String.valueOf(ex.getMessage()), "", "");
      return null;
    }
  }

  /**
   * Tries a link and, when it works, uses it from now on; returns the name behind it. Throws in plain
   * words what doesn't work; then everything stays as it was. Network: not on the main thread.
   */
  static String connect(Context c, int assistant, String pasted) throws Exception {
    LinkClient.Address a = LinkClient.Address.parse(pasted);
    if (a == null) throw new IOException(tr("That isn't a complete link: it starts with https:// and has a # and a key at the end."));
    if (!a.safe()) throw new IOException(tr("Only https:// works, except for an address on this device."));
    Vault vault = new Vault(c);
    String link = a.base() + "/#" + a.key();
    for (int other = 0; other < Assistants.COUNT; other++)
      if (other != assistant && ready(c, other) && link.equals(vault.get(Assistants.key(other, ADDRESS)))) throw new IOException(tr("%1$s uses this link already. Ask for one of its own.", Assistants.name(c, other)));
    if (ready(c, assistant) && link.equals(vault.get(Assistants.key(assistant, ADDRESS)))) return test(c, assistant);
    if (ChatHub.get(c).callWith() == assistant) throw new IOException(tr("%1$s is in the chat going on. Stop it first.", Assistants.name(c, assistant)));
    String[] name = {null, "", ""}, key = {a.key()};
    LinkClient trial =
        client(
            a,
            new LinkClient.Disk() {
              public String load() {
                return "";
              }

              public void save(String state, boolean hard) {}
            },
            new Silent() {
              @Override
              public boolean key(String k) {
                key[0] = k;
                return true;
              }

              @Override
              public void welcome(String n, String open, List<String> accepts) {
                name[1] = open;
                name[2] = String.join(" ", accepts);
                name[0] = n;
              }
            });
    try {
      trial.hold("test", 60_000);
      check(trial, a.host(), true);
    } finally {
      trial.stop();
    }
    Link old = quietly(c, assistant);
    synchronized (LINKS) {
      letGo(c, assistant);
      vault.put(Assistants.key(assistant, ADDRESS), a.base() + "/#" + key[0]);
      SharedPreferences.Editor e = settings(c).edit().putString(Assistants.key(assistant, HOST), a.host()).putString(Assistants.key(assistant, SINCE), LinkClient.newId());
      e.putString(Assistants.key(assistant, NAME), name[0]).putString(Assistants.key(assistant, OPEN), name[1]).putString(Assistants.key(assistant, ACCEPTS), name[2]);
      if (!e.commit()) throw new IOException(tr("Could not save your changes"));
    }
    // Only now: when the new link couldn't be stored, what waits stays. Until here it doesn't go either (Everything.AT).
    if (old != null && !old.at().equals(a.base())) Everything.forget(c, assistant);
    Assistants.linkSettled(c, assistant);
    // An invitation is worthless once the key that came for it was used: that's now.
    if (!key[0].equals(a.key())) need(c, assistant).client.hold("new key", 20_000);
    Telemetry.connected(c);
    Outbox.worked(c, assistant);
    return Assistants.name(c, assistant);
  }

  /** Tries the link that is set up; returns the name behind it. Network: not on the main thread. */
  static String test(Context c, int assistant) throws Exception {
    Link l = need(c, assistant);
    l.client.hold("test", 60_000);
    try {
      check(l.client, host(c, assistant), false);
    } finally {
      l.client.release("test");
    }
    return Assistants.name(c, assistant);
  }

  /** Waits until it's connected; throws why it isn't. */
  private static void check(LinkClient client, String host, boolean pasted) throws IOException, InterruptedException {
    long until = android.os.SystemClock.elapsedRealtime() + 20_000;
    while (!client.connected()) {
      boolean over = android.os.SystemClock.elapsedRealtime() > until;
      if (over || client.block() != LinkClient.Block.NONE || client.gone()) {
        if (pasted && client.block() == LinkClient.Block.KEY) throw new IOException(tr("%1$s doesn't accept this link. A link works only once, and only for a day: ask for a new one.", host));
        throw new IOException(why(client, host));
      }
      Thread.sleep(50);
    }
  }

  /** Why there is no connection, in plain words. */
  private static String why(LinkClient client, String host) {
    return switch (client.block()) {
      case KEY -> tr("%1$s doesn't accept this link. It may have been taken back: ask for a new one.", host);
      case VERSION -> tr("%1$s needs another version of the app: %2$s", host, client.why());
      case REPLACED -> tr("Another device or app uses this link now.");
      case NOT_IT -> tr("%1$s can't be reached: %2$s", host, tr("something else answers there (%1$s)", client.why()));
      default -> tr("%1$s can't be reached: %2$s", host, words(client.why()));
    };
  }

  /** The client's own reasons, in the user's language; others as they are. */
  static String words(String why) {
    return switch (why) {
      case "", "no answer" -> tr("no answer");
      case "address not found" -> tr("its address wasn't found");
      case "connection refused" -> tr("nothing answers at its address");
      case "no secure connection" -> tr("no secure connection");
      case "the connection was lost" -> tr("the connection was lost");
      case "another device uses this link now" -> tr("another device uses this link now");
      case "HTTP 401" -> tr("the link isn't accepted any more, a new one is needed");
      case "the network changed" -> tr("the network changed");
      case "a text couldn't be stored on this device" -> tr("a text couldn't be stored on this phone");
      default -> why.matches("HTTP \\d+") ? tr("something else answers there (%1$s)", why) : why;
    };
  }

  /** The link is used no more: what hasn't arrived becomes notes first. Throws when that isn't possible. */
  static void forget(Context c, int assistant) throws IOException {
    if (ChatHub.get(c).callWith() == assistant) throw new IOException(tr("%1$s is in the chat going on. Stop it first.", Assistants.name(c, assistant)));
    synchronized (LINKS) {
      letGo(c, assistant);
      new Vault(c).remove(Assistants.key(assistant, ADDRESS));
      SharedPreferences.Editor e = settings(c).edit();
      for (String k : new String[] {HOST, NAME, OPEN, ACCEPTS, SINCE, "meetingOver"}) e.remove(Assistants.key(assistant, k));
      e.commit();
    }
    Outbox.forget(c, assistant);
    Everything.forget(c, assistant);
  }

  /** Everything on this phone is deleted: the link too, with what it hadn't sent. */
  static void drop(Context c, int assistant) {
    synchronized (LINKS) {
      if (LINKS[assistant] != null) LINKS[assistant].client.stop();
      LINKS[assistant] = null;
      //noinspection ResultOfMethodCallIgnored
      state(c, assistant).delete();
      new Vault(c).remove(Assistants.key(assistant, ADDRESS));
    }
  }

  /** Its message went out, but whether it arrived isn't known: it may be there already. */
  static boolean mayBeThere(Context c, int assistant, String request) {
    Link l = request.isEmpty() ? null : quietly(c, assistant);
    return l != null && l.client.mayBeThere(request);
  }

  /** You let a note go: its message isn't sent any more. In the background: the caller may hold the notes. */
  static void take(Context c, int assistant, String request) {
    if (request.isEmpty()) return;
    Context app = c.getApplicationContext();
    new Thread(
            () -> {
              Link l = quietly(app, assistant);
              if (l != null) l.client.take(request);
            },
            "link-take")
        .start();
  }

  /** Under LINKS' lock. */
  private static void letGo(Context c, int assistant) throws IOException {
    Link l = quietly(c, assistant);
    if (l != null) {
      if (!l.client.giveUp(tr("its link was changed before it went"), tr("its link was changed before the answer came"))) throw new IOException(tr("What hasn't been sent yet couldn't be kept as recordings. Check available storage, then retry."));
      l.client.stop();
    }
    LINKS[assistant] = null;
    Files.deleteIfExists(state(c, assistant).toPath());
  }

  private static File state(Context c, int assistant) {
    return new File(c.getNoBackupFilesDir(), "link-" + assistant + ".json");
  }

  private static LinkClient.Disk disk(File file) {
    return new LinkClient.Disk() {
      public String load() throws IOException {
        if (!file.exists()) return "";
        String state = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        return state.isEmpty() ? "empty" : state; // There but empty is no first start: it was lost (LinkClient.broken).
      }

      public void save(String state, boolean hard) throws IOException {
        File temp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
          out.write(state.getBytes(StandardCharsets.UTF_8));
          if (hard) out.getFD().sync();
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      }
    };
  }

  // ------------------------------------------------------------------ who needs the connection

  /** A recording starts: connected by the time it's over. Never waits. */
  static void warm(Context c) {
    each(c, l -> l.client.hold("recording", 0));
  }

  /** It ended: held on while it's written down. */
  static void cool(Context c) {
    each(c, l -> l.client.hold("recording", 2 * 60_000));
  }

  /** The app or the panel is opened: a look, if an answer is still missing. */
  static void look(Context c) {
    settle(c);
    each(c, l -> {
      if (l.client.awaits() || l.client.pending()) l.client.hold("look", 60_000);
    });
  }

  /** At the app's start: a call it was stopped in is over, and what it left goes. */
  static void started(Context c) {
    each(c, l -> l.client.callLost());
    settle(c);
  }

  /** One after the other, in order: a hold must not come after its own release. */
  private static final java.util.concurrent.ExecutorService EACH =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "link-each");
            t.setDaemon(true);
            return t;
          });

  /**
   * A call's note says that its message goes by itself, but no link has it any more (the app was
   * stopped in between, its state is gone, or its note couldn't be changed): it's in your hands.
   */
  static void settle(Context c) {
    Context app = c.getApplicationContext();
    EACH.execute(
        () -> {
          long now = System.currentTimeMillis();
          for (HistoryEntry e : Outbox.recent(app)) {
            if (!e.json.has("chiefWaits")) continue;
            int a = NoteFlow.assistant(e.json);
            String request = e.json.optString("chiefRequest"), why = tr("it isn't known whether it arrived");
            Link l = quietly(app, a);
            if (l != null && l.client.has(request)) continue;
            try {
              boolean[] mine = {false};
              DictationService.update(
                  app,
                  e.id(),
                  x -> {
                    if (!x.json.has("chiefWaits")) return;
                    mine[0] = true;
                    NoteFlow.notSent(x.json, a, why, now);
                    NoteFlow.event(x.json, now, "not sent: no link has it any more");
                  });
              if (mine[0]) Problems.notSent(app, e, why);
            } catch (Exception ex) {
              NetLog.event("link: a note not settled", "", ex.getClass().getSimpleName(), "", request);
            }
          }
        });
  }

  private static void each(Context c, java.util.function.Consumer<Link> what) {
    Context app = c.getApplicationContext();
    EACH.execute(
        () -> {
          for (int a = 0; a < Assistants.COUNT; a++) {
            Link l = quietly(app, a);
            if (l != null) what.accept(l);
          }
        });
  }

  /** The phone's network is another one now. */
  static void networkChanged() {
    List<Link> all = new ArrayList<>();
    synchronized (LINKS) {
      for (Link l : LINKS) if (l != null) all.add(l);
    }
    for (Link l : all) l.client.networkChanged();
  }

  /** Why the answer to a sent message waits (the assistant can't be reached, or pauses at a usage limit); "" when it doesn't. */
  static String waits(Context c, int assistant, String request) {
    Link l = request.isEmpty() ? null : quietly(c, assistant);
    String why = l == null ? null : l.client.waits(request);
    return why == null ? "" : why.isEmpty() ? tr("no answer") : why;
  }

  /** Something kept by a link hasn't arrived yet. Outbox's job looks after it. */
  static boolean pending(Context c) {
    for (int a = 0; a < Assistants.COUNT; a++) {
      Link l = quietly(c, a);
      if (l != null && l.client.pending()) return true;
    }
    return false;
  }

  /** How long the newest of it has waited, ms. */
  static long waiting(Context c) {
    long shortest = Long.MAX_VALUE;
    for (int a = 0; a < Assistants.COUNT; a++) {
      Link l = quietly(c, a);
      if (l != null && l.client.pending()) shortest = Math.min(shortest, l.client.waiting());
    }
    return shortest == Long.MAX_VALUE ? 0 : shortest;
  }

  /** The line in Settings: "Connected to …" only while it is; else what is wrong, or just where it leads. */
  static String line(Context c, int assistant) {
    Link l = quietly(c, assistant);
    if (l != null && l.client.connected()) return tr("Connected to %1$s", Assistants.name(c, assistant));
    if (l != null && l.client.gone()) return l.trouble();
    return Assistants.name(c, assistant) + " · " + host(c, assistant);
  }

  static void flush(Context c) {
    for (int a = 0; a < Assistants.COUNT; a++) {
      Link l = quietly(c, a);
      try {
        if (l != null && l.client.pending()) l.client.flush(20_000);
      } catch (InterruptedException ex) {
        return;
      }
    }
  }

  // ------------------------------------------------------------------ the call

  /** Reading aloud is on: the assistant is told it's in a call. */
  void call(String id) throws IOException {
    client.callStarted(id, System.currentTimeMillis());
  }

  /** It's over: told once, with what you didn't hear. It goes by itself. */
  void callEnded(String id, long at, List<LinkClient.Missed> missed) {
    client.callEnded(id, at, missed);
    client.hold("call over", 20_000);
    client.release(LinkClient.CALL);
    if (client.pending()) Outbox.soon(context, 5_000);
  }

  /** Why the call's connection is gone, "" while it's there or only just went. */
  String trouble() {
    return client.gone() ? switch (client.block()) {
      case NONE -> words(client.why());
      default -> why(client, host(context, assistant));
    } : "";
  }

  // ------------------------------------------------------------------ what goes

  /** What became of the files of a message: how many went, and the names of those that weren't taken. */
  record Sent(int files, List<String> failed) {}

  /**
   * Sends a note's message with what belongs to it, and waits until it's there. The same request ID
   * again is the same message. Throws LinkClient.Later or another IOException when it isn't there.
   */
  Sent send(String request, String ofCall, String text, long at, List<String> pasted, List<Attachments.Binary> files) throws Exception {
    client.hold("send", WAIT_MS * 3);
    try {
      JSONArray parts = new JSONArray(), named = new JSONArray();
      for (String p : pasted) parts.put(new JSONObject().put("kind", "pasted").put("text", p));
      List<String> failed = upload(request, files, named);
      for (String f : failed) parts.put(new JSONObject().put("kind", "context").put("from", "Dictate & Delegate").put("text", "Attached, but it couldn't be passed on: " + f));
      client.said(request, ofCall.isEmpty() ? "dictation" : "call", ofCall, text, at, List.of(), parts, named, false);
      try {
        client.await(request, GONE_MS, WAIT_MS);
      } catch (LinkClient.Refused no) {
        client.back(request);
        throw no;
      }
      return new Sent(named.length(), failed);
    } finally {
      client.release("send");
    }
  }

  /**
   * A message of a chat with what belongs to it. It's kept until it's there and goes again by itself;
   * waits a while for that. Throws Later when it isn't there yet, and why when it isn't taken.
   */
  void turn(String request, String ofCall, String text, long at, List<LinkClient.Missed> missed, JSONArray parts, List<String> pasted, List<Attachments.Binary> files) throws Exception {
    turn(request, ofCall, text, at, missed, parts, pasted, files, (names, refused) -> {}, () -> {});
  }

  /** lost: the names of pictures that didn't get through, and whether they were refused there; told before the words go without them. slow: once, when the words wait for a picture for more than a moment. */
  void turn(String request, String ofCall, String text, long at, List<LinkClient.Missed> missed, JSONArray parts, List<String> pasted, List<Attachments.Binary> files, java.util.function.BiConsumer<List<String>, Boolean> lost, Runnable slow) throws Exception {
    client.hold("send", WAIT_MS * 3);
    try {
      JSONArray named = new JSONArray();
      for (String p : pasted) parts.put(new JSONObject().put("kind", "pasted").put("text", p));
      List<String> missing = new ArrayList<>(), refused = new ArrayList<>();
      for (String f : upload(request, files, named, missing, refused, slow)) parts.put(new JSONObject().put("kind", "context").put("from", "Dictate & Delegate").put("text", "Attached, but it couldn't be passed on: " + f));
      if (!missing.isEmpty()) lost.accept(missing, false);
      if (!refused.isEmpty()) lost.accept(refused, true);
      client.hold("send", WAIT_MS * 3); // A large file took a while.
      client.said(request, ofCall.isEmpty() ? "dictation" : "call", ofCall, text, at, missed, parts, named, true);
      try {
        client.await(request, GONE_MS, WAIT_MS);
      } catch (LinkClient.Refused no) {
        client.back(request);
        throw no;
      }
      client.hold("answer", ANSWER_MS);
    } finally {
      client.release("send");
      settings(context).edit().putLong(Assistants.key(assistant, ASKED), System.currentTimeMillis()).apply();
      Outbox.soon(context, client.pending() ? 60_000 : VISIT_EVERY_MS);
    }
  }

  /** Setting: when it was last asked something. */
  private static final String ASKED = "linkAsked";
  /** An answer that takes long is looked for this often, for this long; later it comes when you open the app. */
  static final long VISIT_EVERY_MS = 15 * 60_000, VISIT_MS = 6 * 3600_000;

  private static boolean awaited(Context c, int assistant, Link l) {
    long ago = System.currentTimeMillis() - settings(c).getLong(Assistants.key(assistant, ASKED), 0);
    return l != null && l.client.awaits() && ago >= 0 && ago < VISIT_MS;
  }

  static boolean visits(Context c) {
    for (int a = 0; a < Assistants.COUNT; a++) if (awaited(c, a, quietly(c, a))) return true;
    return false;
  }

  /** In the background: connected for a moment, so an answer that waits there comes. Takes up to 25 s. */
  static void visit(Context c) {
    for (int a = 0; a < Assistants.COUNT; a++) {
      Link l = quietly(c, a);
      if (!awaited(c, a, l) || l.client.connected()) continue;
      l.client.hold("visit", 30_000);
      try {
        for (int i = 0; i < 100 && !l.client.connected(); i++) Thread.sleep(200);
        if (l.client.connected()) Thread.sleep(3_000);
      } catch (InterruptedException ex) {
        return;
      } finally {
        l.client.release("visit");
      }
    }
  }

  /** After a message the connection stays this long for its answer. */
  private static final long ANSWER_MS = 10 * 60_000;

  /** A failure report, or the app's logs, for whoever looks after it. */
  Sent report(String id, String text, List<Attachments.Binary> files) throws Exception {
    client.hold("send", WAIT_MS * 3);
    try {
      JSONArray named = new JSONArray();
      List<String> failed = upload(id, files, named);
      client.report(id, text, named);
      client.await(id, GONE_MS, WAIT_MS);
      return new Sent(named.length(), failed);
    } finally {
      client.release("send");
    }
  }

  void data(JSONObject envelope) throws Exception {
    String id = LinkClient.newId();
    client.data(id, envelope);
    client.await(id, GONE_MS, WAIT_MS);
  }

  static volatile long PICTURE_MS = 45_000;
  private static final int PICTURE_TRIES = 3;
  private static final long SLOW_MS = 3_000;

  private List<String> upload(String message, List<Attachments.Binary> files, JSONArray named) throws Exception {
    return upload(message, files, named, new ArrayList<>(), new ArrayList<>(), () -> {});
  }

  /**
   * Uploads them, named into the list; returns those that don't go, with why. A network that fails throws,
   * except for a picture: it holds back no words. While there is no connection the words can't go either,
   * so it is waited for; with one, a picture is tried PICTURE_TRIES times. After PICTURE_MS at the latest it is left
   * out, and the ones behind it aren't tried. lost, refused: the names of the pictures that don't go.
   */
  private List<String> upload(String message, List<Attachments.Binary> files, JSONArray named, List<String> lost, List<String> refused, Runnable slow) throws Exception {
    List<String> failed = new ArrayList<>();
    if (files.isEmpty()) return failed;
    if (!accepts(context, assistant, "files")) {
      for (Attachments.Binary f : files) {
        failed.add(tr("%1$s (files aren't taken there)", f.name()));
        if (f.image()) refused.add(f.name());
      }
      return failed;
    }
    int i = 0;
    boolean down = false;
    long until = System.nanoTime() + PICTURE_MS * 1_000_000;
    boolean[] said = {false};
    Runnable once = () -> {
      if (!said[0]) slow.run();
      said[0] = true;
    };
    for (Attachments.Binary f : files) {
      // The same file of the same message has the same ID: sent again it's no second one.
      String id = "f" + java.util.UUID.nameUUIDFromBytes((message + "/" + i++ + "/" + f.name()).getBytes(StandardCharsets.UTF_8));
      try {
        for (int tries = 1; ; tries++)
          try {
            if (down && f.image()) throw new IOException("not tried");
            if (f.image()) picture(id, f, until, once);
            else if (f.screen()) screen(id, f);
            else
              try (java.io.InputStream in = f.open()) {
                client.upload(id, in, f.size(), f.mimeType());
              }
            break;
          } catch (IOException ex) {
            if (!f.image() || down || forGood(ex)) throw ex;
            if (!client.connected()) tries = 0;
            if (tries >= PICTURE_TRIES || System.nanoTime() > until) throw ex;
            once.run();
            client.hold("send", WAIT_MS * 3);
            Thread.sleep(1_000);
            while (!client.connected() && System.nanoTime() < until) Thread.sleep(200);
          }
      } catch (IOException ex) {
        if (f.image()) {
          (forGood(ex) ? refused : lost).add(f.name());
          failed.add(f.name() + (ex instanceof LinkClient.FileRefused no ? " (HTTP " + no.status + ")" : " (the upload failed)"));
          down |= !forGood(ex);
          continue;
        }
        if (!(ex instanceof LinkClient.FileRefused no)) throw ex;
        if (no.status != 413 && no.status != 415 && no.status != 422) throw new IOException(tr("%1$s wasn't taken: HTTP %2$d", f.name(), no.status));
        failed.add(f.name() + " (HTTP " + no.status + ")");
        continue;
      }
      JSONObject o = new JSONObject().put("file", id).put("name", f.fileName()).put("type", f.mimeType());
      if (f.screen()) o.put("recording", f.recording());
      named.put(o);
    }
    return failed;
  }

  /** A recording of the screen didn't get there: its message doesn't go without it. */
  static final class NotUploaded extends IOException {
    final boolean forGood;

    NotUploaded(IOException why) {
      super(why.getMessage(), why);
      forGood = Link.forGood(why);
    }
  }

  /** It tells every few seconds how far it is. */
  private void screen(String id, Attachments.Binary f) throws IOException {
    long size = f.size();
    long[] went = {0, System.nanoTime()};
    try (java.io.InputStream in = new java.io.FilterInputStream(f.open()) {
      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        int n = super.read(b, off, len);
        if (n > 0) went[0] += n;
        long now = System.nanoTime();
        if (now - went[1] > 2_000_000_000L) {
          went[1] = now;
          f.progress().accept((int) Math.min(99, went[0] * 100 / Math.max(1, size)));
          client.hold("send", WAIT_MS * 3);
        }
        return n;
      }
    }) {
      client.upload(id, in, size, f.mimeType());
    } catch (IOException ex) {
      throw new NotUploaded(ex);
    }
  }

  /** Waits for the connection to be there, at most ms. */
  boolean connection(long ms) throws InterruptedException {
    long until = System.nanoTime() + ms * 1_000_000;
    Thread.sleep(1_000);
    while (!client.connected() && System.nanoTime() < until) {
      client.hold("send", WAIT_MS * 3);
      Thread.sleep(500);
    }
    return client.connected();
  }

  /** The other side doesn't take this picture. Any other status (a proxy before it, a service that restarts, too much at once) passes. */
  private static boolean forGood(IOException ex) {
    return ex instanceof LinkClient.FileRefused no && List.of(400, 403, 405, 413, 415, 422).contains(no.status);
  }

  /** One try, given up when the time is over, also while it stands still. */
  private void picture(String id, Attachments.Binary f, long until, Runnable slow) throws IOException, InterruptedException {
    java.util.concurrent.FutureTask<Void> t = new java.util.concurrent.FutureTask<>(() -> {
      try (java.io.InputStream in = f.open()) {
        client.upload(id, in, f.size(), f.mimeType());
      }
      return null;
    });
    Thread by = new Thread(t, "link-picture");
    by.setDaemon(true);
    by.start();
    try {
      try {
        t.get(Math.min(SLOW_MS * 1_000_000, Math.max(0, until - System.nanoTime())), java.util.concurrent.TimeUnit.NANOSECONDS);
      } catch (java.util.concurrent.TimeoutException ex) {
        slow.run();
        t.get(Math.max(0, until - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS);
      }
    } catch (java.util.concurrent.TimeoutException ex) {
      throw new IOException("it took too long");
    } catch (java.util.concurrent.ExecutionException ex) {
      throw ex.getCause() instanceof IOException io ? io : new IOException(ex.getCause());
    }
  }

  // ------------------------------------------------------------------ what comes

  @Override
  public boolean key(String key) {
    synchronized (LINKS) {
      if (LINKS[assistant] != this) return false; // Replaced or forgotten meanwhile.
      try {
        Vault vault = new Vault(context);
        LinkClient.Address a = LinkClient.Address.parse(vault.get(Assistants.key(assistant, ADDRESS)));
        if (a == null) return false;
        vault.put(Assistants.key(assistant, ADDRESS), a.base() + "/#" + key);
        return true;
      } catch (Exception ex) {
        return false; // Logged by the connection.
      }
    }
  }

  @Override
  public void welcome(String name, String open, List<String> accepts) {
    settings(context).edit()
        .putString(Assistants.key(assistant, NAME), name)
        .putString(Assistants.key(assistant, OPEN), open)
        .putString(Assistants.key(assistant, ACCEPTS), String.join(" ", accepts))
        .apply();
    if (Outbox.waiting(context) || Outbox.failuresWaiting(context) > 0) Outbox.worked(context, assistant);
  }

  private ChatHub chats() {
    return ChatHub.get(context);
  }

  @Override
  public void connection(boolean up, String why) {
    chats().connection(assistant, up ? "" : trouble());
  }

  @Override
  public void say(long n, String to, String ofCall, String text, long at, boolean late) {
    if (!to.isEmpty()) Telemetry.answered(to, at);
    if (!chats().came(assistant, n, to, ofCall, text, false, "", true)) NetLog.event("link: an answer to nothing that is there", "", "", "", to);
  }

  @Override
  public boolean insert(long n, String to, String title, String text, long at) {
    if (!to.isEmpty()) Telemetry.answered(to, at);
    if (chats().knows(to)) return chats().came(assistant, n, to, "", text, true, title, false);
    try {
      boolean[] onNote = {false};
      if (!to.isEmpty())
        DictationService.changeByRequest(
            context,
            to,
            e -> {
              // The newest is on the message's note; another one before it becomes a note of its own.
              long earlier = e.json.optLong("chiefReplyN", n);
              if (e.json.has("chiefReply") && earlier > n) return;
              if (e.json.has("chiefReply") && earlier < n)
                DictationService.save(context, received(earlier, e.json.optString("chiefReplyTitle"), e.json.optString("chiefReply"), e.json.optLong("chiefReplyAt")));
              e.json.put("chiefReply", text).put("chiefReplyAt", at).put("chiefReplyN", n).put("chiefReplyTitle", title);
              onNote[0] = true;
            });
      if (!onNote[0]) DictationService.save(context, received(n, title, text, at));
    } catch (Exception ex) {
      NetLog.event("link: a text not stored", "", ex.getClass().getSimpleName(), "", "");
      Problems.textNotStored(context, assistant, DictationService.friendly(ex));
      return false;
    }
    return true;
  }

  /** A text that came as a note of its own; the same one again is the same note. */
  private HistoryEntry received(long n, String title, String text, long at) throws Exception {
    String id = java.util.UUID.nameUUIDFromBytes((host(context, assistant) + "/" + at + "/" + n).getBytes(StandardCharsets.UTF_8)).toString();
    HistoryEntry e = HistoryEntry.create(id, "", 0);
    e.json.put("created", at > 0 ? at : System.currentTimeMillis()).put("status", "complete").put("text", text).put("raw", text).put("original", text)
        .put("received", title.isEmpty() ? tr("Text from %1$s", Assistants.name(context, assistant)) : title).put("assistant", assistant).put("chiefReplyN", n);
    return e;
  }

  @Override
  public void done(String to) {
    if (chats().knows(to)) chats().sent(ChatHub.chatOf(to), to, Chat.Sent.ANSWERED, "");
  }

  /** Frames of a meeting that an older version of the app left: nothing waits for them any more. */
  @Override
  public void meeting(String id, String cause) {}

  @Override
  public void page(String meeting, String file, String open) {}

  @Override
  public void failed(String to, String why, boolean again) {
    Telemetry.problem("chief:" + to, "message", "not answered");
    if (chats().knows(to)) {
      chats().sent(ChatHub.chatOf(to), to, Chat.Sent.FAILED, why);
      return;
    }
    try {
      DictationService.changeByRequest(
          context,
          to,
          e -> {
            long now = System.currentTimeMillis();
            NoteFlow.unanswered(e.json, assistant, why, now);
            NoteFlow.event(e.json, now, "no answer comes: " + why);
            Problems.unanswered(context, e, why);
          });
    } catch (Exception ex) {
      NetLog.event("link: a failure not noted", "", ex.getClass().getSimpleName(), "", to);
    }
  }

  @Override
  public void state(String to, String what, String why) {
    String away = what.equals("waiting") && why.isEmpty() ? tr("no answer") : why; // With what is there: what went wrong with its screen recording.
    if (chats().knows(to)) chats().sent(ChatHub.chatOf(to), to, Chat.Sent.THERE, away);
    else settings(context).edit().putLong("historyRevision", System.nanoTime()).apply(); // Its note says that it waits.
  }

  @Override
  public void arrived(JSONObject said, long made) {
    String id = said.optString("id");
    long now = System.currentTimeMillis();
    if (chats().knows(id)) {
      Telemetry.message(assistant, ChatHub.chatOf(id), id, now - made, now - made, 1, !said.optString("call").isEmpty(), null);
      chats().sent(ChatHub.chatOf(id), id, Chat.Sent.THERE, "");
      return;
    }
    Outbox.resolved(context, "call:" + id);
    try {
      if (!DictationService.changeByRequest(context, id, e -> NoteFlow.sendDone(e.json, now))) {
        HistoryEntry e = note(said, made);
        NoteFlow.sendDone(e.json, now);
        DictationService.save(context, e);
      }
    } catch (Exception ex) {
      NetLog.event("link: a sent message not noted", "", ex.getClass().getSimpleName(), "", id);
    }
  }

  @Override
  public boolean stays(JSONObject said, long made, String why) {
    String id = said.optString("id"), reason = why.isEmpty() ? tr("it couldn't be sent for %1$d minutes", (int) (LinkClient.FRESH_MS / 60_000)) : why;
    if (chats().knows(id)) {
      chats().sent(ChatHub.chatOf(id), id, Chat.Sent.FAILED, reason);
      return true;
    }
    long now = System.currentTimeMillis();
    try {
      HistoryEntry[] kept = {null};
      DictationService.Change change =
          e -> {
            NoteFlow.notSent(e.json, assistant, reason, now);
            NoteFlow.event(e.json, now, "not sent: " + reason);
            kept[0] = e;
          };
      if (!DictationService.changeByRequest(context, id, change)) {
        HistoryEntry e = note(said, made);
        change.apply(e);
        DictationService.save(context, e);
      }
      Problems.notSent(context, kept[0], reason);
    } catch (Exception ex) {
      NetLog.event("link: an unsent message couldn't become a note", "", ex.getClass().getSimpleName(), "", id);
      return false;
    }
    return true;
  }

  /** A note for a message of a call that has none (the app was stopped before it was written). */
  private HistoryEntry note(JSONObject said, long made) throws Exception {
    return callNote(said.optString("text"), said.optString("id"), said.optString("call"), assistant, "", 0, made);
  }

  static HistoryEntry callNote(String text, String request, String call, int assistant, String model, double seconds, long made) throws Exception {
    HistoryEntry e = HistoryEntry.create(java.util.UUID.randomUUID().toString(), model, seconds);
    e.json.put("created", made).put("text", text).put("raw", text).put("original", text).put("status", "complete").put("requests", 1).put("handsFree", true)
        .put("call", call).put("route", "chief").put("assistant", assistant).put("chiefRequest", request);
    return e;
  }

  /** You took a text (inserted, copied or opened it): told once. Not on the main thread's time. */
  static void took(Context c, HistoryEntry e) {
    long n = e.json.optLong("chiefReplyN");
    if (n <= 0 || e.json.optBoolean("chiefReplyTaken")) return;
    int a = Assistants.of(e.json);
    String id = e.id();
    Context app = c.getApplicationContext();
    new Thread(
            () -> {
              Link l = quietly(app, a);
              if (l == null) return;
              try {
                boolean[] first = {false};
                DictationService.update(
                    app,
                    id,
                    x -> {
                      first[0] = !x.json.optBoolean("chiefReplyTaken") && x.json.optLong("chiefReplyN") == n;
                      x.json.put("chiefReplyTaken", true);
                    });
                if (first[0]) l.client.heard(n);
              } catch (Exception ignored) {
                /* Deleted meanwhile. */
              }
            },
            "link-took")
        .start();
  }

  /** What only a trial needs of a listener. */
  private abstract static class Silent implements LinkClient.Listener {
    public void connection(boolean up, String why) {}

    public void say(long n, String to, String call, String text, long at, boolean late) {}

    public boolean insert(long n, String to, String title, String text, long at) {
      return true;
    }

    public void done(String to) {}

    public void failed(String to, String why, boolean again) {}

    public void state(String to, String what, String why) {}

    public void arrived(JSONObject said, long made) {}

    public boolean stays(JSONObject said, long made, String why) {
      return true;
    }

    public void meeting(String id, String why) {}

    public void page(String meeting, String file, String open) {}
  }
}
