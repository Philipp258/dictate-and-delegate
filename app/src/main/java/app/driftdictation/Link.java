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
 * over it (LinkClient, its state in a file), and where what comes over it goes: what is to be said
 * into the call going on, text to insert onto the note that asked for it, and what becomes of a
 * message onto its note. The app knows nothing of what is behind it but the name it gives itself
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

  /** The call going on over this link: its session and ID. */
  private volatile HandsFreeSession call;
  private volatile String callId = "";

  /** The panel that waits for the answer to a request. */
  record Wanting(int assistant, String request, java.util.function.Consumer<String> text, java.util.function.Consumer<String> failed, java.util.function.Consumer<String> away) {}

  private static volatile Wanting wanting;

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
        throw new IOException(tr("The link couldn't be read from this phone's storage: %1$s. Paste it again in Settings → Assistant.", String.valueOf(ex.getMessage())));
      }
      if (address == null) throw new IOException(tr("The link couldn't be read from this phone's storage: %1$s. Paste it again in Settings → Assistant.", "–"));
      return LINKS[assistant] = new Link(app, assistant, address);
    }
  }

  /** The same; throws in plain words when none is set up. */
  static Link need(Context c, int assistant) throws IOException {
    Link l = of(c, assistant);
    if (l == null) throw new IOException(Assistants.needsLink(c, assistant) ? tr("Your assistant needs a new link: paste it in Settings → Assistant.") : tr("%1$s isn't set up: Settings → Assistant.", Assistants.name(c, assistant)));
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
    if (HandsFreeService.callWith() == assistant) throw new IOException(tr("A call with %1$s is on. End it first.", Assistants.name(c, assistant)));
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
    synchronized (LINKS) {
      letGo(c, assistant);
      vault.put(Assistants.key(assistant, ADDRESS), a.base() + "/#" + key[0]);
      SharedPreferences.Editor e = settings(c).edit().putString(Assistants.key(assistant, HOST), a.host()).putString(Assistants.key(assistant, SINCE), LinkClient.newId());
      e.putString(Assistants.key(assistant, NAME), name[0]).putString(Assistants.key(assistant, OPEN), name[1]).putString(Assistants.key(assistant, ACCEPTS), name[2]);
      if (!e.commit()) throw new IOException(tr("Could not save your changes"));
    }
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
    if (HandsFreeService.callWith() == assistant) throw new IOException(tr("A call with %1$s is on. End it first.", Assistants.name(c, assistant)));
    synchronized (LINKS) {
      letGo(c, assistant);
      new Vault(c).remove(Assistants.key(assistant, ADDRESS));
      SharedPreferences.Editor e = settings(c).edit();
      for (String k : new String[] {HOST, NAME, OPEN, ACCEPTS, SINCE, MEETING_OVER}) e.remove(Assistants.key(assistant, k));
      e.commit();
    }
    Outbox.forget(c, assistant);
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
      if (!l.client.giveUp(tr("its link was changed before it went"), tr("its link was changed before the answer came"))) throw new IOException(tr("What hasn't been sent yet couldn't be kept as notes. Check available storage, then retry."));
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
      if (l.client.awaits() || l.client.pending() || meetingOver(c, l.assistant, LOOK_MS)) l.client.hold("look", 60_000);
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

  /** A call begins: what comes for it goes to its session. */
  void call(HandsFreeSession session, String id) throws IOException {
    call = session;
    callId = id;
    try {
      client.callStarted(id, System.currentTimeMillis());
    } catch (IOException ex) {
      call = null;
      throw ex;
    }
  }

  /** It ended at that time: told once, with what you didn't hear. Waits at most ms; what isn't there then goes by itself. */
  void callEnded(HandsFreeSession session, String id, long at, List<LinkClient.Missed> missed, long ms) throws Exception {
    try {
      String frame = client.callEnded(id, at, missed);
      if (!frame.isEmpty()) client.await(frame, Math.min(ms, 5_000), ms);
    } finally {
      if (call == session) {
        call = null;
        client.release(LinkClient.CALL);
      }
      if (client.pending()) Outbox.soon(context, 5_000);
    }
  }

  /** It isn't tried by itself any more, only with your next message. */
  boolean givenUp() {
    LinkClient.Block b = client.block();
    return b != LinkClient.Block.NONE && b != LinkClient.Block.KEY;
  }

  /** Why the call's connection is gone, "" while it's there or only just went. */
  String trouble() {
    return client.gone() ? switch (client.block()) {
      case NONE -> words(client.why());
      default -> why(client, host(context, assistant));
    } : "";
  }

  // ------------------------------------------------------------------ a meeting

  /** When a meeting with this assistant was last over (wall clock). */
  private static final String MEETING_OVER = "meetingOver";

  /** Its last page, or that it isn't finished, may still come: looked for every 15 minutes this long, and for a day whenever the app is opened. */
  private static final long VISIT_MS = 2 * 60 * 60_000L, LOOK_MS = 24 * 60 * 60_000L;

  private static boolean meetingOver(Context c, int assistant, long within) {
    long ago = System.currentTimeMillis() - settings(c).getLong(Assistants.key(assistant, MEETING_OVER), 0);
    return ready(c, assistant) && ago >= 0 && ago < within;
  }

  static boolean visits(Context c) {
    for (int a = 0; a < Assistants.COUNT; a++) if (meetingOver(c, a, VISIT_MS)) return true;
    return false;
  }

  /** In the background after a meeting: connected for a moment, so what waits there comes. Takes up to 25 s. */
  static void visit(Context c) {
    for (int a = 0; a < Assistants.COUNT; a++) {
      Link l = meetingOver(c, a, VISIT_MS) ? quietly(c, a) : null;
      if (l == null || l.client.connected()) continue;
      l.client.hold("visit", 30_000);
      try {
        for (int i = 0; i < 100 && !l.client.connected(); i++) Thread.sleep(200);
        if (l.client.connected()) Thread.sleep(3_000);
        for (int i = 0; i < 100 && Transcripts.get(c).fetching(); i++) Thread.sleep(200);
      } catch (InterruptedException ex) {
        return;
      } finally {
        l.client.release("visit");
      }
    }
  }

  /** Something of a meeting: kept here until it's there. The connection stays for the page that follows it. */
  void meeting(JSONObject frame) throws IOException {
    client.meeting(frame);
    client.hold("meeting", Meeting.AFTER_MS);
    if (!frame.optString("state").equals("ended")) return;
    settings(context).edit().putLong(Assistants.key(assistant, MEETING_OVER), System.currentTimeMillis()).apply();
    Outbox.soon(context, 5_000);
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

  /** Uploads them, named into the list; returns those that aren't taken there. A network that fails throws. */
  private List<String> upload(String message, List<Attachments.Binary> files, JSONArray named) throws Exception {
    List<String> failed = new ArrayList<>();
    if (files.isEmpty()) return failed;
    if (!accepts(context, assistant, "files")) {
      for (Attachments.Binary f : files) failed.add(tr("%1$s (files aren't taken there)", f.name()));
      return failed;
    }
    int i = 0;
    for (Attachments.Binary f : files) {
      // The same file of the same message has the same ID: sent again it's no second one.
      String id = "f" + java.util.UUID.nameUUIDFromBytes((message + "/" + i++ + "/" + f.name()).getBytes(StandardCharsets.UTF_8));
      try {
        client.upload(id, f.data(), f.mimeType());
      } catch (LinkClient.FileRefused no) {
        if (no.status != 413 && no.status != 415 && no.status != 422) throw new IOException(tr("%1$s wasn't taken: HTTP %2$d", f.name(), no.status));
        failed.add(f.name() + " (HTTP " + no.status + ")");
        continue;
      }
      named.put(new JSONObject().put("file", id).put("name", f.fileName()).put("type", f.mimeType()));
    }
    return failed;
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
    HandsFreeSession s = call;
    if (s != null) s.reaching(false);
    if (Outbox.waiting(context) || Outbox.failuresWaiting(context) > 0) Outbox.worked(context, assistant);
  }

  @Override
  public void connection(boolean up, String why) {
    if (up) Transcripts.get(context).online();
    HandsFreeSession s = call;
    if (s == null) return;
    s.reaching(false);
    s.connectionGone(up ? "" : trouble(), !givenUp());
  }

  @Override
  public void say(long n, String to, String ofCall, String text, long at, boolean late) {
    if (!to.isEmpty()) Telemetry.answered(to, at);
    HandsFreeSession s = call;
    if (s != null && !ofCall.isEmpty() && ofCall.equals(callId)) s.reply(to, text, at, n, to.isEmpty(), late);
  }

  @Override
  public boolean insert(long n, String to, String title, String text, long at) {
    if (!to.isEmpty()) Telemetry.answered(to, at);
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
    HandsFreeSession s = call;
    if (s != null) s.inserted(to);
    Wanting w = wanting;
    if (w != null && w.assistant() == assistant && w.request().equals(to)) w.text().accept(text);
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
    HandsFreeSession s = call;
    if (s != null) s.done(to);
  }

  /** Messages of a call whose note is still to be written (from their first try on): what is to be noted on it meanwhile. */
  private final java.util.Map<String, List<Runnable>> comes = new java.util.HashMap<>();

  /** A message of a call is on its way; its note is written once it's known how it stands (noted). */
  void comes(String request) {
    synchronized (comes) {
      comes.putIfAbsent(request, new ArrayList<>());
    }
  }

  /** Its note is written, or none is: what came in meanwhile goes onto it now. */
  void noted(String request) {
    List<Runnable> then;
    synchronized (comes) {
      then = comes.remove(request);
    }
    if (then != null) for (Runnable r : then) r.run();
  }

  /** Runs it now, or once the message's note is there. */
  private void onNote(String request, Runnable r) {
    synchronized (comes) {
      List<Runnable> then = comes.get(request);
      if (then != null) {
        then.add(r);
        return;
      }
    }
    r.run();
  }

  @Override
  public void meeting(String id, String cause) {
    String why = cause == null || !cause.isEmpty() ? cause : tr("it couldn't be sent for %1$d days", (int) (LinkClient.GONE_FOR_GOOD_MS / 86_400_000));
    // Told only now that it's over (there was no connection): what comes last is looked for from now on.
    String over = Assistants.key(assistant, MEETING_OVER);
    if (why == null && settings(context).getLong(over, 0) > 0) settings(context).edit().putLong(over, System.currentTimeMillis()).apply();
    Transcripts.get(context).came(feed -> {
      if (why == null) feed.arrived(id);
      else feed.lost(id, why);
    });
  }

  @Override
  public void page(String meeting, String file, String open) {
    Transcripts.get(context).page(meeting, file, open);
  }

  @Override
  public void failed(String to, String why, boolean again) {
    if (!Meeting.transcriptOf(to).isEmpty()) {
      meeting(to, why);
      return;
    }
    onNote(to, () -> noteFailed(to, why));
    Telemetry.problem("chief:" + to, "message", "not answered");
    HandsFreeSession s = call;
    if (s != null) s.failed(to, why);
    Wanting w = wanting;
    if (w != null && w.assistant() == assistant && w.request().equals(to)) w.failed().accept(why);
  }

  private void noteFailed(String to, String why) {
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
    if (!Meeting.transcriptOf(to).isEmpty()) {
      if (what.equals("delivered")) Transcripts.get(context).came(feed -> feed.goesOn(to));
      return;
    }
    settings(context).edit().putLong("historyRevision", System.nanoTime()).apply(); // Its note says that it waits.
    String away = what.equals("waiting") ? (why.isEmpty() ? tr("no answer") : why) : "";
    HandsFreeSession s = call;
    if (s != null && s.ours(to)) s.assistantAway(away);
    Wanting w = wanting;
    if (w != null && w.assistant() == assistant && w.request().equals(to)) w.away().accept(away);
  }

  @Override
  public void arrived(JSONObject said, long made) {
    String id = said.optString("id");
    onNote(id, () -> noteArrived(said, made));
    Outbox.resolved(context, "call:" + id);
    HandsFreeSession s = call;
    if (s != null) s.arrived(id);
  }

  private void noteArrived(JSONObject said, long made) {
    String id = said.optString("id");
    try {
      long now = System.currentTimeMillis();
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
    long now = System.currentTimeMillis();
    synchronized (comes) {
      if (comes.containsKey(id)) return false; // Its note is just being written: asked again in a moment.
    }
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
    HandsFreeSession s = call;
    if (s != null) s.stays(id, reason);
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

  // ------------------------------------------------------------------ the panel and the notes

  /** The panel waits for the answer to this request (null: no more). */
  static void wanting(Wanting w) {
    wanting = w;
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
