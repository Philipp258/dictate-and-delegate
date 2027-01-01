package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Every recording as a chat, for the whole app: the one going on (ChatSession) and the kept ones.
 * The window, the app's screens, the service with the microphone and the links to the assistants
 * all work through it. A chat is kept in its note ("chat" beside the text), its sound in a file of
 * its own while it's recorded and as long as something of it isn't written down. Changes to chats
 * happen on one thread (line); what takes long runs beside it.
 */
final class ChatHub {
  private static ChatHub instance;

  static synchronized ChatHub get(Context context) {
    if (instance == null) instance = new ChatHub(context.getApplicationContext());
    return instance;
  }

  private volatile long networkAt = System.nanoTime();
  /** The same on the clock; 0: it hasn't changed since the app's start. */
  private volatile long networkSince;

  static void networkChanged() {
    ChatHub h;
    synchronized (ChatHub.class) {
      h = instance;
    }
    if (h == null) return;
    Recording r = h.now;
    if (r != null) r.session.networkChanged();
    h.networkAt = System.nanoTime();
    h.networkSince = System.currentTimeMillis();
    h.later(3000, h::fillAll);
  }

  // Settings
  /** Your language, for translations. */
  static final String MINE = "talkMine";

  static String mine(SharedPreferences p) {
    String phone = java.util.Locale.getDefault().getLanguage();
    return p.getString(MINE, Languages.known(phone) ? phone : "en");
  }

  final Context app;
  final SharedPreferences prefs;
  private final Handler main = new Handler(Looper.getMainLooper());
  private volatile Thread lineThread;
  private final ScheduledExecutorService line =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "chat");
            lineThread = t;
            return t;
          });
  /** Messages go out one after the other, in the order they were handed over. */
  private final ExecutorService sends = Executors.newSingleThreadExecutor(r -> new Thread(r, "chat-send"));
  private final ExecutorService work = Executors.newCachedThreadPool(r -> new Thread(r, "chat-work"));
  private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
  private final AtomicBoolean pushQueued = new AtomicBoolean();

  /** null: nothing is recorded. */
  volatile Recording now;
  /** The chat in the window: the one going on, or the one just stopped. "" none. */
  volatile String shown = "";
  /** What is being done for a chat: its ID, once per job. */
  private final List<String> busy = new CopyOnWriteArrayList<>();
  /** Stretches being written down: chat ID and item. */
  private final Set<String> filling = new HashSet<>();
  /** Ended, and not in their notes yet (a full disk): kept here, their sound in its file, and tried again. */
  private final java.util.Map<String, End> unsaved = new java.util.concurrent.ConcurrentHashMap<>();
  /** Whose chat couldn't take over what was written down, or that it wasn't: why. */
  private final java.util.Map<String, String> unwritten = new java.util.concurrent.ConcurrentHashMap<>();
  /** Of these the outcome waits to be saved: which look at it counts, the last one's. */
  private final java.util.Map<String, Object> outcomes = new java.util.concurrent.ConcurrentHashMap<>();
  /** What couldn't be saved is tried again after this. Lowered by tests. */
  private static volatile long SAVE_AGAIN_MS = 20_000;
  /** Those with a try to come, and those that were told of after the app's start. On the chats' thread. */
  private final Set<String> waitsToSave = new HashSet<>(), told = new HashSet<>();
  /** Chats looked at right now (a screen, the window): no notification for what comes in them. */
  final Set<String> seenNow = java.util.Collections.synchronizedSet(new HashSet<>());

  private ChatHub(Context app) {
    this.app = app;
    prefs = TalkAccess.prefs(app);
  }

  // ------------------------------------------------------------------ telling

  void listen(Runnable r) {
    listeners.add(r);
  }

  void unlisten(Runnable r) {
    listeners.remove(r);
  }

  /** At most every 60 ms, on the main thread. */
  void changed() {
    if (!pushQueued.compareAndSet(false, true)) return;
    main.postDelayed(
        () -> {
          pushQueued.set(false);
          ChatService.update();
          for (Runnable r : listeners) r.run();
        },
        60);
  }

  void log(String l) {
    NetLog.event(l, "", "", "", "");
  }

  private void later(long ms, Runnable r) {
    line.schedule(() -> guarded(r), ms, TimeUnit.MILLISECONDS);
  }

  /** On the chats' thread, at once when this is it. */
  private void run(Runnable r) {
    if (Thread.currentThread() == lineThread) r.run();
    else line.execute(() -> guarded(r));
  }

  private void guarded(Runnable r) {
    try {
      r.run();
    } catch (RuntimeException ex) {
      android.util.Log.e("Chat", "chat", ex);
      log("chat: an error in the app: " + ex);
      Outbox.failure(app, "chat:" + ex.getClass().getSimpleName(), "chat", "The chat", String.valueOf(ex));
    }
  }

  // ------------------------------------------------------------------ what is shown

  /**
   * A chat as a screen shows it. view: only while it's recorded. writing: its final text is on its
   * way; waits: what for. problem: what's wrong, "" nothing. writer: the live service that writes; instead: why it isn't the chosen one, "" when it is. again: tapping the problem tries again.
   */
  record Shown(String id, Chat chat, ChatSession.View view, boolean writing, String waits, String problem, boolean again, long recordedMs, HistoryEntry entry, String writer, String instead) {
    Shown(String id, Chat chat, ChatSession.View view, boolean writing, String waits, String problem, boolean again, long recordedMs, HistoryEntry entry) {
      this(id, chat, view, writing, waits, problem, again, recordedMs, entry, "", "");
    }

    boolean live() {
      return view != null;
    }

    /** The same recording, showing this instead of its chat. */
    Shown with(Chat c, ChatSession.Live l) {
      return new Shown(id, c, view == null ? null : view.with(c, l), writing, waits, problem, again, recordedMs, entry, writer, instead);
    }
  }

  /** null when there is none (deleted). */
  Shown of(String id) {
    Recording r = now;
    if (r != null && r.id.equals(id) && r.session != null) {
      ChatSession.View v = r.session.view();
      return new Shown(id, v.chat(), v, false, "", r.problem(v), v.line() == SpeechLine.State.REFUSED, r.before + r.ms(), null, TalkAccess.name(app, r.who.writes()), r.instead(v));
    }
    HistoryEntry e = DictationService.load(app, id);
    if (e == null) return null;
    End end = unsaved.get(id);
    if (end != null) {
      Chat c = end.r.session.view().chat().copy();
      int to = end.give != Chat.NOBODY ? end.give : end.to;
      if (to != Chat.NOBODY) for (Chat.Item i : c.unsent(end.video)) hand(i, next(id, end.r.session.view().chat()), to); // It goes once it's saved.
      return new Shown(id, c, null, false, "", stillKept(end.r.saveError), false, end.r.before + end.r.ms(), e);
    }
    String not = unwritten.get(id);
    if (not != null) return new Shown(id, chat(e), null, false, "", stillKept(not), false, Math.round(e.duration() * 1000), e);
    Chat c = chat(e);
    boolean writing = DictationService.transcribing(id) || e.json.optString("status").equals("pending");
    String why = e.json.optString("transcribeFailed"), problem = "";
    if (!writing && e.json.optString("status").equals("needs attention")) problem = (why.isEmpty() ? tr("Not written down yet.") : why) + (NoteFlow.againAt(e.json) < 0 ? "" : " " + tr("It's tried again by itself."));
    else if (e.json.optString("status").equals("recording")) problem = stillKept(tr("What was recorded when the app was closed isn't saved yet."));
    else if (e.json.optString("status").equals("no speech")) problem = e.json.optString("silent", "");
    else if (e.json.has("finalFailed")) problem = tr("This is the live text; writing it down more accurately failed: %1$s", e.json.optString("finalFailed"));
    boolean again = e.json.optString("status").equals("needs attention") && DictationService.recording(app, id).exists() || e.json.has("finalFailed");
    return new Shown(id, c, null, writing, writing ? waits(id) : "", problem, again && !writing, Math.round(e.duration() * 1000), e);
  }

  private static String stillKept(String why) {
    return tr("Not saved yet. Its sound is kept, and saving is tried again. (%1$s)", why.replaceFirst("\\.$", ""));
  }

  /** Why something couldn't be saved, in words. */
  private static String unsavedWhy(Exception ex) {
    String m = String.valueOf(ex.getMessage());
    boolean full = ex instanceof android.database.sqlite.SQLiteFullException || m.contains("ENOSPC") || m.contains("disk is full");
    return tr("What is said couldn't be saved on this phone: %1$s", full ? tr("the storage is nearly full") : m);
  }

  private final java.util.Map<String, String> waiting = new java.util.concurrent.ConcurrentHashMap<>();

  private String waits(String id) {
    return waiting.getOrDefault(id, "");
  }

  static Chat kept(HistoryEntry e) {
    JSONObject kept = e.json.optJSONObject("chat");
    return kept == null ? null : Chat.from(kept);
  }

  /** Before 5.0 a redo was a version of its own: the one you kept. */
  private HistoryEntry shownVersion(HistoryEntry own) {
    try (HistoryStore h = new HistoryStore(app)) {
      List<NoteList.Note> all = NoteList.group(h.versions(own.recordingId()));
      return all.isEmpty() ? own : all.get(0).shown();
    } catch (Exception ex) {
      return own;
    }
  }

  /** What an older note, call or text becomes as a chat; a recording's own. */
  Chat chat(HistoryEntry own) {
    Chat kept = kept(own);
    if (kept != null) return kept;
    HistoryEntry e = shownVersion(own);
    Chat c = new Chat();
    String said = e.json.optString("original", e.text());
    boolean received = e.json.has("received");
    if (!said.isBlank()) {
      Chat.Item i = new Chat.Item();
      i.who = received ? Chat.Who.ASSISTANT : Chat.Who.ME;
      i.number = received ? Assistants.of(e.json) : 0;
      i.insert = received;
      i.text = said;
      i.at = e.created();
      if (NoteFlow.meantForAssistant(e.json) || NoteFlow.sent(e.json)) {
        i.handedTo = NoteFlow.assistant(e.json);
        i.request = "note";
        i.sent = NoteFlow.sent(e.json) ? Chat.Sent.THERE : e.json.has("chiefFailed") ? Chat.Sent.FAILED : Chat.Sent.SENDING;
        i.why = e.json.optString("chiefFailed");
      }
      c.add(i);
    }
    String made = e.json.optString("processed");
    if (!made.isBlank() && !made.equals(said)) c.add(old(Chat.BUILT_IN, made, e.created(), true));
    String reply = e.json.optString("chiefReply");
    if (!reply.isBlank()) {
      Chat.Item i = old(Assistants.of(e.json), reply, e.json.optLong("chiefReplyAt"), true);
      i.title = e.json.optString("chiefReplyTitle");
      c.add(i);
    }
    JSONArray replies = e.json.optJSONArray("replies");
    for (int i = 0; replies != null && i < replies.length(); i++) {
      JSONObject r = replies.optJSONObject(i);
      String text = r == null ? replies.optString(i) : r.optString("text");
      if (!text.isBlank()) c.add(old(Assistants.of(e.json), text, r == null ? e.created() : r.optLong("at", e.created()), false));
    }
    return c;
  }

  private static Chat.Item old(int from, String text, long at, boolean insert) {
    Chat.Item i = new Chat.Item();
    i.who = Chat.Who.ASSISTANT;
    i.number = from;
    i.text = text;
    i.at = at;
    i.insert = insert;
    return i;
  }

  /** "Me", "Person 2", "Ada". */
  String name(Chat.Item i) {
    return switch (i.who) {
      case ME -> tr("Me");
      case OTHER -> tr("Person %1$d", i.number);
      case ASSISTANT -> name(i.number);
      case GAP -> "";
    };
  }

  /** What a recording is called: by what it is, "Chat with Ada", "Dictation", "Conversation". */
  String kind(Shown s) {
    ChatSession.View v = s.view();
    int with = v != null && v.assistant() != Chat.NOBODY ? v.assistant() : ChatRow.with(s.chat());
    if (with != Chat.NOBODY) return tr("Chat with %1$s", with == Chat.BUILT_IN ? tr("the assistant") : name(with));
    return kind(v != null && !v.into().isEmpty() && s.chat().kind() == Chat.Kind.DICTATION ? Chat.Kind.CONVERSATION : s.chat().kind());
  }

  static String kind(Chat.Kind k) {
    return switch (k) {
      case DICTATION -> tr("Dictation");
      case CHAT -> tr("Chat");
      case CONVERSATION -> tr("Conversation");
    };
  }

  /** The one being recorded, "" none. */
  String kindNow() {
    Recording r = now;
    Shown s = r == null ? null : of(r.id);
    return s == null ? "" : kind(s);
  }

  String name(int assistant) {
    return assistant == Chat.YOU ? tr("Changed by you") : assistant == Chat.BUILT_IN ? tr("Built-in assistant") : Assistants.name(app, assistant);
  }

  // ------------------------------------------------------------------ recording

  /** Why nothing can be recorded now, "" when it can. */
  String blocked() {
    return TalkAccess.missing(app);
  }

  static File folder(Context c) {
    return new File(c.getNoBackupFilesDir(), "chat");
  }

  /** The recordings being made or not written down to the end yet. */
  static List<File> files(Context c) {
    File[] all = folder(c).listFiles();
    return all == null ? List.of() : new ArrayList<>(List.of(all));
  }

  private File file(String id, int part) {
    return new File(folder(app), id + "." + part + ".pcm");
  }

  /**
   * It begins; the service opens the microphone for it. assistant: who it's for (Chat.NOBODY).
   * goOn: the chat it goes on in, "" a new one. Throws in words for you.
   */
  synchronized Recording start(int assistant, String goOn) throws Exception {
    if (now != null) return now;
    String missing = blocked();
    if (!missing.isEmpty()) throw new IOException(missing);
    folder(app).mkdirs();
    boolean more = goOn != null && !goOn.isEmpty();
    HistoryEntry e = more ? DictationService.load(app, goOn) : null;
    if (more && e == null) throw new IOException(tr("This was deleted."));
    if (more && DictationService.transcribing(goOn)) throw new IOException(tr("It's still being written down."));
    if (more && (unsaved.containsKey(goOn) || e.json.optString("status").equals("recording"))) { // A new part would take the place of the one that isn't saved.
      run(() -> saveAgain(goOn));
      throw new IOException(tr("Its last part isn't saved yet. Is the phone's storage full?"));
    }
    if (e == null) e = HistoryEntry.create(java.util.UUID.randomUUID().toString(), new Profile(prefs).fixedModel(), 0);
    if (!more || !e.json.has("parts")) e.counted(); // New, or from before 5.0: its cost is all there. Going on in one of 5.0 to 5.4, a part of it stays unknown.
    Chat chat = chat(e);
    int part = more ? Math.max(1, e.json.optInt("parts", 1)) : 0;
    e.json.put("status", "recording").put("chat", chat.json()).put("parts", part + 1);
    e.json.remove("finalFailed");
    e.json.remove("transcribeFailed");
    Recording r = new Recording(e.id(), part, Math.round(e.duration() * 1000), chat);
    DictationService.save(app, e);
    new Attachments(app).keepApart(r.id);
    now = r;
    shown = r.id;
    if (assistant != Chat.NOBODY) r.session.choose(assistant);
    r.session.start();
    Link.warm(app);
    log("chat: recording started, " + TalkAccess.title(TalkAccess.which(app, false)) + (Cloud.on() ? " through the cloud" : " with own key") + (more ? ", going on" : ""));
    changed();
    return r;
  }

  /** You stopped, or it can't go on (why): what was said is kept either way. */
  void stop(String why) {
    Recording r = now;
    if (r == null || r.stopped) return;
    if (!why.isEmpty()) r.cut = why;
    r.stopped = true;
    r.session.stop();
  }

  /** On the main thread: the recording that was stopped comes to its end at once, then this runs. */
  void next(Runnable then) {
    Recording r = now;
    if (r != null) r.session.hurry();
    long until = System.nanoTime() + 5_000_000_000L;
    main.post(
        new Runnable() {
          public void run() {
            if (now == r && r != null && System.nanoTime() < until) main.postDelayed(this, 30);
            else then.run();
          }
        });
  }

  /** The window was closed: a recording that goes on ends and is kept, and goes to nobody. After Stop it goes where it was meant to. */
  void close(String id) {
    Recording r = now;
    if (r != null && r.id.equals(id)) {
      if (!r.stopped) r.closed = true;
      r.stopped = true;
      r.session.stop();
    }
    if (shown.equals(id)) shown = "";
    if (r == null || r.screen == null) leftScreen(id);
    changed();
  }

  /** The microphone couldn't be opened: as if it hadn't begun. */
  void never(Recording r) {
    r.over = true;
    r.session.drop();
    now = null;
    if (shown.equals(r.id)) shown = "";
    try {
      r.out.close();
      if (r.part == 0) delete(r.id);
      else {
        java.nio.file.Files.deleteIfExists(r.pcm.toPath());
        note(r.id, e -> e.json.put("status", "complete").put("parts", r.part));
        shown = r.id;
      }
    } catch (Exception ex) {
      log("chat: " + ex.getMessage());
    }
    Link.cool(app);
    changed();
  }

  /** Something still runs that must not be cut off when nothing is on screen. */
  boolean working() {
    return now != null || !busy.isEmpty();
  }

  private static VoiceNet.Weights weights;

  /** Read once. */
  private synchronized VoiceNet.Weights weights() throws IOException {
    if (weights == null)
      try (InputStream in = app.getAssets().open("voice-net.bin")) {
        weights = new VoiceNet.Weights(in);
      }
    return weights;
  }

  /** The recording going on: the session's connection to everything around it. */
  final class Recording implements ChatSession.Parts {
    /** The second listen for the send word took 0.5 s, rarely 1 s: longer isn't worth waiting for. */
    private static final long LISTEN_MAX_MS = 3000;
    /** The model that writes speech down in pieces. */
    private static final String PIECES_MODEL = "microsoft/mai-transcribe-2.5";

    final String id;
    final int part;
    /** Recorded before in this chat, ms. */
    final long before;
    final long startedAt = System.currentTimeMillis();
    final ChatSession session;
    private final File pcm;
    private final FileOutputStream out;
    private volatile long bytes;
    /** A voice counts as close by only so long after the sound was loud: what the microphone still gets of an answer read aloud is a voice too, but a soft one. */
    private static final long LOUD_MS = 300;
    /** How loud it is, when it was last as loud as a voice close by (ms), and whether somebody speaks. */
    private final Vad vad = new Vad();
    private long loudAt = -LOUD_MS;
    private final VoiceNet net;
    /** What's wrong with the sound, with the phone's sound, with reading aloud, with saving, with the assistant's connection: "" nothing. */
    volatile String warning = "", phoneNote = "", voiceNote = "", saveError = "", away = "";
    /** Why it ended without your Stop, "" when it didn't. */
    volatile String cut = "";
    /** The window was closed: it goes to nobody. */
    volatile boolean closed;
    /** It is ending: by Stop, by closing the window, or because it couldn't go on. */
    volatile boolean stopped;
    volatile boolean phoneSound;
    /** The screen is being recorded: into this; null not. */
    volatile ScreenVideo screen;
    /** So long it has been, ms. */
    volatile Supplier<Long> screenMs = () -> 0L;
    volatile String input = "";
    private volatile Speaker speaker;
    private AudioTrack tone;
    private final AtomicBoolean saveQueued = new AtomicBoolean();
    private volatile boolean over;
    /** Not in the note yet: by the part of the cost it belongs to ("" writing down), and by live service. */
    private final java.util.Map<String, BigDecimal> costs = new java.util.HashMap<>(), live = new java.util.HashMap<>();
    private int unpriced;
    /** The call with an assistant that goes with reading aloud: its number (NOBODY none) and ID. On the sending thread. */
    private int callWith = Chat.NOBODY, calls;
    /** Which live service writes, set as the session begins. */
    private volatile Takeover who;
    private String call = "";

    Recording(String id, int part, long before, Chat chat) throws IOException {
      this.id = id;
      this.part = part;
      this.before = before;
      pcm = file(id, part);
      net = new VoiceNet(weights());
      out = new FileOutputStream(pcm);
      session = new ChatSession(id, part, mine(prefs), SendWord.words(prefs, SendWord.SEND_WORDS, SendWord.DEFAULT_SEND), false, chat, this);
    }

    long ms() {
      return bytes / LiveSpeech.BYTES_PER_MS;
    }

    float level() {
      return vad.level;
    }

    /** From the microphone's thread. The file and the session get the same sound, so times fit both. */
    void audio(byte[] b, int length, boolean phone) {
      if (over) return;
      try {
        out.write(b, 0, length);
        if ((bytes / 640) % 250 == 0 && pcm.getParentFile().getUsableSpace() < 16L * 1024 * 1024) throw new IOException(tr("the storage is nearly full"));
      } catch (IOException ex) {
        if (saveError.isEmpty()) {
          saveError = tr("The sound can't be kept: %1$s", String.valueOf(ex.getMessage()));
          log("chat: " + saveError);
          String why = saveError; // A save that worked meanwhile empties it, and stop("") would mean that you stopped.
          main.post(() -> stop(why));
        }
        return;
      }
      bytes += length;
      long ms = bytes / LiveSpeech.BYTES_PER_MS;
      vad.add(b, length, loud -> {
        if (loud) loudAt = ms;
      });
      boolean voice = net.add(b, length);
      session.audio(b, length, voice, voice && ms - loudAt < LOUD_MS, net.perhaps(), phone);
    }

    private String problem(ChatSession.View v) {
      String l = "";
      // While it is tried again it is connecting, with the reason of the break still there.
      if (v.line() == SpeechLine.State.RETRYING || v.line() == SpeechLine.State.CONNECTING && !v.code().isEmpty()) l = tr("No connection: it goes on recording, and is written down once it's back.");
      if (v.code().equals(SpeechLine.HELD)) l = tr("No live text: OpenRouter needs about $1 of credit that isn't in use. It goes on recording and keeps trying; what's missing is written down after Stop.");
      if (v.line() == SpeechLine.State.REFUSED) {
        List<Takeover.Refusal> no = who.refusals();
        String why = no.size() > 1 ? no.stream().map(r -> TalkAccess.title(r.service()) + ": " + words(r.code(), r.detail())).collect(java.util.stream.Collectors.joining(" ")) : words(v.code(), v.detail());
        boolean sameKey = no.stream().anyMatch(r -> TalkAccess.SERVICES.get(r.service()).key().equals(OpenRouter.KEY) && List.of("key_refused", "key_limit", "no_key").contains(r.code())); // It would refuse that, too.
        // The small window has one line: what happened stands first in it.
        l = v.code().startsWith("vercel_") ? why + " " + tr("It goes on recording.") : tr("Not written down live: %1$s It goes on recording.", why);
        // Another service writes it down then: said before it does.
        if (OpenRouter.ready(app) && !sameKey) l += " " + tr("After Stop, %1$s writes down what is missing (through OpenRouter).", new Profile(prefs).fixedModel().replaceFirst("^.*/", ""));
      }
      for (String w : new String[] {saveError, warning, l, phoneNote, v.assistant() >= 0 ? away : "", voiceNote, v.notice()}) if (!w.isEmpty()) return w;
      return "";
    }

    /** Which other service writes, and why, while one does; not a problem, so what is one stands before it. */
    private String instead(ChatSession.View v) {
      Takeover.StandIn s = v.line() == SpeechLine.State.OPEN ? who.standIn() : null;
      return s == null ? "" : tr("%1$s writes this down instead of %2$s: %3$s", TalkAccess.title(s.now()), TalkAccess.title(s.chosen()), why(s.code(), s.detail()));
    }

    // ---------------- the session's parts

    public long now() {
      return System.currentTimeMillis();
    }

    public void run(Runnable r) {
      ChatHub.this.run(r);
    }

    public void later(long ms, Runnable r) {
      ChatHub.this.later(ms, r);
    }

    public Hearing hearing(SpeechLine.Events events, Supplier<ChatSession.Want> want) {
      Function<String, LiveSpeech> speech =
          service -> {
            ChatSession.Want w = want.get();
            if (service.equals(TalkAccess.MAI)) return new LiveSpeech.Mai();
            if (service.equals(TalkAccess.PIECES)) return new LiveSpeech.InPieces();
            if (service.equals(TalkAccess.INWORLD)) return new LiveSpeech.Inworld(mine(prefs), SendWord.words(prefs, SendWord.SEND_WORDS, SendWord.DEFAULT_SEND));
            if (service.equals(TalkAccess.SCRIBE)) return new LiveSpeech.Scribe(w.into().isEmpty() ? mine(prefs) : "");
            return new LiveSpeech.Soniox(w.into().isEmpty() ? null : w.into(), w.theirs().isEmpty() ? null : w.theirs(), 1500);
          };
      who = TalkAccess.takeover(app, () -> !want.get().into().isEmpty() || want.get().voices() && voicesElsewhere());
      return new SpeechLine(TalkAccess.service(app, "chat", who, speech, this::live), events, (u, h, l, ms) -> u.isEmpty() ? pieces(l, ms) : WebSocket.open("live text", u, h, l, ms));
    }

    public boolean voicesElsewhere() {
      return TalkAccess.leavesVoices(app);
    }

    /** What stands for the connection when speech is written down in pieces. */
    private Pieces pieces(WebSocket.Listener listener, int ms) throws IOException {
      OpenRouter openRouter = new OpenRouter(app, "chat");
      List<String> words = new Profile(prefs).hintWords();
      return Pieces.open(
          (pcm, control) -> {
            OpenRouter.Result r = openRouter.transcribe(AudioFiles.wav(pcm), PIECES_MODEL, words, control);
            return new Pieces.Answer(r.text(), r.cost());
          },
          () -> openRouter.there(ms),
          listener);
    }

    public void writeDown(long from, long to, long maxMs, Consumer<String> then) {
      if (!OpenRouter.ready(app)) {
        then.accept(null);
        return;
      }
      Profile profile = new Profile(prefs);
      accurate(
          from,
          to,
          maxMs,
          profile.fixedModel(),
          profile.hintWords(),
          (text, why) -> {
            if (text == null) log("chat: a part wasn't written down by the accurate model; it is after Stop: " + why);
            then.accept(text);
          },
          null);
    }

    public void listen(long from, long to, BiConsumer<String, String> then, Consumer<String> held) {
      if (!OpenRouter.ready(app)) then.accept("", null); // Without a key a misheard send word does nothing; one in the live text says why (judge).
      else accurate(from, to, LISTEN_MAX_MS, SendWord.LISTENS, sendWords(), then, held);
    }

    /** What the accurate model writes for a stretch of the sound. then: the text, or null and why, after maxMs at the latest. held (null: then is told that, too): told instead when OpenRouter has the credit set aside (OpenRouter.held). */
    private void accurate(long from, long to, long maxMs, String model, List<String> hints, BiConsumer<String, String> then, Consumer<String> held) {
      OpenRouter.Control control = new OpenRouter.Control(maxMs);
      AtomicBoolean told = new AtomicBoolean();
      line.schedule(
          () -> {
            if (!told.compareAndSet(false, true)) return;
            control.cancel();
            then.accept(null, "it took longer than " + maxMs + " ms");
          },
          maxMs,
          TimeUnit.MILLISECONDS);
      work.execute(
          () -> {
            String text = null, why = null;
            boolean aside = false;
            try {
              text = transcribe(pcm, from, to, control, c -> charge("", c), model, hints, "");
            } catch (Exception ex) {
              why = DictationService.friendly(ex);
              aside = held != null && OpenRouter.held(ex);
            }
            if (!told.compareAndSet(false, true)) return;
            if (aside) held.accept(why);
            else then.accept(text, why);
          });
    }

    private List<String> sendWords() {
      return SendWord.words(prefs, SendWord.SEND_WORDS, SendWord.DEFAULT_SEND);
    }

    public void translate(String text, String from, String to, List<String> context, BiConsumer<String, String> then) {
      TalkText.Models models = TalkAccess.models(app, c -> charge("translateCost", c));
      if (models == null) {
        then.accept(null, tr("no key for translating"));
        return;
      }
      work.execute(
          () -> {
            try {
              then.accept(new TalkText(models).translate(text, from, to, context), null);
            } catch (Exception ex) {
              then.accept(null, DictationService.friendly(ex));
            }
          });
    }

    public void judge(String before, String word, BiConsumer<Jev.Verdict, String> then) {
      work.execute(
          () -> {
            try {
              Jev.Verdict v = Jev.meant(app, before, word);
              charge("jevCost", v.cost());
              then.accept(v, null);
            } catch (Exception ex) {
              then.accept(null, DictationService.friendly(ex));
            }
          });
    }

    public void hand(ChatSession.Turn t) {
      new Attachments(app).claimPending(t.request());
      claim(t.video(), t.request());
      ChatHub.this.hand(this, id, t.request(), t.assistant(), t.text(), t.auto() ? session.view().every() : 0, t.at(), t.missed(), t.aloud());
    }

    public void noWords() {
      if (screen != null || ScreenVideo.waiting(app, id) != null) {
        tell(id, tr("What you said belongs to the screen recording: it goes when you send that."), false);
        return;
      }
      if (!new Attachments(app).pending().isEmpty()) tell(id, tr("No words yet: what you attached goes along with them"), false);
    }

    public void speak(ChatSession.Piece p, Consumer<Integer> ended) {
      speaker().read(p.text(), ended);
    }

    public void soon(List<ChatSession.Piece> next) {
      List<String> texts = new ArrayList<>();
      for (ChatSession.Piece p : next) texts.add(p.text());
      speaker().soon(texts);
    }

    /** Ready from when reading aloud is switched on, so the first answer doesn't wait for it. */
    synchronized Speaker speaker() {
      if (speaker == null) speaker = new Speaker(app, ChatHub.this::log, this::voice, new Speaker.Paid() {
        public void read(Voice.Choice by, int characters, String generation) {
          ChatHub.this.read(id, by, characters, generation);
        }

        public void givenUp(Voice.Choice by, String generation) {
          ChatHub.this.givenUp(id, by, generation);
        }
      });
      return speaker;
    }

    private void voice(String trouble) {
      voiceNote =
          switch (trouble) {
            case "device" -> tr("The chosen voice doesn't answer: the phone's own voice reads.");
            case "none" -> tr("Reading aloud doesn't work right now: the voice doesn't answer, and this phone has no own voice.");
            default -> "";
          };
      ChatHub.this.changed();
    }

    public void stopSpeaking() {
      Speaker s = speaker;
      if (s != null) s.stop();
    }

    public boolean pauseSpeaking() {
      return speaker().pause();
    }

    public void resumeSpeaking() {
      speaker().resume();
    }

    public void softer(boolean on) {
      speaker().softer(on);
    }

    public void tone(Tone which) {
      try {
        if (tone != null) tone.release();
        tone = which.play(app.getSystemService(AudioManager.class).getMode() == AudioManager.MODE_IN_COMMUNICATION);
      } catch (RuntimeException ex) { // The recording goes on without it.
        log("chat: a tone couldn't be played: " + ex);
      }
    }

    public void heard(int a, long number) {
      sends.execute(
          () -> {
            Link l = a < 0 ? null : Link.quietly(app, a);
            if (l != null) l.client.heard(number);
          });
    }

    public void changed(boolean content) {
      if (content) save();
      ChatHub.this.changed();
    }

    public void log(String l) {
      ChatHub.this.log(l);
    }

    public void over() {
      ended(this);
    }

    // ---------------- keeping it

    private void charge(String part, BigDecimal c) {
      synchronized (costs) {
        if (c == null) unpriced++;
        else costs.merge(part, c, BigDecimal::add);
      }
      late();
    }

    /** What the live text costs. */
    private void live(String service, BigDecimal c) {
      synchronized (costs) {
        live.merge(service, c, BigDecimal::add);
      }
      save(); // Also while nobody speaks: little is missing if the app is killed.
      late();
    }

    /** It ended meanwhile: nothing else writes this down any more. */
    private void late() {
      if (!over) return;
      work.execute(() -> {
        Costs[] taken = {null};
        try {
          DictationService.update(app, id, e -> {
            taken[0] = take();
            taken[0].into(e);
          });
        } catch (Exception ex) {
          if (taken[0] != null) back(taken[0]);
          ChatHub.this.log("chat: a cost couldn't be written down: " + ex.getMessage());
        }
      });
    }

    /** What it cost since the last time, on its way into the note. */
    private record Costs(java.util.Map<String, BigDecimal> parts, java.util.Map<String, BigDecimal> live, int unpriced) {
      void into(HistoryEntry e) throws Exception {
        for (java.util.Map.Entry<String, BigDecimal> c : parts.entrySet()) {
          e.charge(c.getValue());
          if (!c.getKey().isEmpty()) e.addCost(c.getKey(), c.getValue());
        }
        for (java.util.Map.Entry<String, BigDecimal> c : live.entrySet()) e.addLive(c.getKey(), c.getValue());
        for (int i = 0; i < unpriced; i++) e.charge(null);
      }
    }

    private Costs take() {
      synchronized (costs) {
        Costs t = new Costs(new java.util.HashMap<>(costs), new java.util.HashMap<>(live), unpriced);
        costs.clear();
        live.clear();
        unpriced = 0;
        return t;
      }
    }

    /** The note couldn't be saved: they go with the next try. */
    private void back(Costs t) {
      synchronized (costs) {
        t.parts().forEach((k, c) -> costs.merge(k, c, BigDecimal::add));
        t.live().forEach((k, c) -> live.merge(k, c, BigDecimal::add));
        unpriced += t.unpriced();
      }
    }

    /** At most every two seconds. */
    private void save() {
      if (over || !saveQueued.compareAndSet(false, true)) return;
      ChatHub.this.later(
          2000,
          () -> {
            saveQueued.set(false);
            if (!over) write("recording", e -> {});
          });
    }

    /** The chat and what is known about the recording, into its note. */
    boolean write(String status, DictationService.Change more) {
      Chat chat = session.view().chat();
      Costs[] taken = {null};
      try {
        DictationService.update(
            app,
            id,
            e -> {
              put(e, chat);
              e.json.put("status", status).put("duration", (before + ms()) / 1000.0);
              if (part == 0) e.json.put("created", startedAt);
              if (!input.isEmpty()) e.json.put("input", input);
              taken[0] = take();
              taken[0].into(e);
              more.apply(e);
            });
        if (!over) saveError = "";
        return true;
      } catch (Exception ex) {
        if (taken[0] != null) back(taken[0]);
        saveError = unsavedWhy(ex);
        ChatHub.this.log("chat: " + saveError + " (" + ex.getMessage() + ")");
        return false;
      }
    }

    // ---------------- the call that goes with reading aloud (on the sending thread)

    /** With reading aloud on, the assistant knows it's in a call: it answers short, and may say something by itself. */
    void call(int with) {
      if (with == callWith) return;
      endCall();
      if (with < 0) return;
      try {
        String c = id.substring(0, 30) + "-c" + part + "-" + ++calls;
        Link.need(app, with).call(c);
        call = c;
        callWith = with;
      } catch (Exception ex) {
        ChatHub.this.log("chat: the call couldn't be told: " + ex.getMessage());
      }
    }

    void endCall() {
      if (callWith < 0) return;
      Link l = Link.quietly(app, callWith);
      List<LinkClient.Missed> missed = new ArrayList<>();
      for (ChatSession.Missed m : new ArrayList<>(session.missed())) if (m.from() == callWith) missed.add(new LinkClient.Missed(m.number(), m.upTo()));
      if (l != null) l.callEnded(call, System.currentTimeMillis(), missed);
      callWith = Chat.NOBODY;
      call = "";
    }

    synchronized void closeSpeaker() {
      Speaker s = speaker;
      speaker = null;
      if (s != null) s.close();
    }
  }

  /** What a refusal of the live service means, in words that say what to do. */
  static String words(String code, String detail) {
    return switch (code) {
      case "offline", "" -> tr("no internet, or the service can't be reached");
      case "key_refused" -> tr("The service didn't accept your key. Check it in Settings → Models and keys.");
      case "service_no_credit" -> tr("Your account at the service has no credit left. Add some there, then resume.");
      case "key_limit" -> tr("Your OpenRouter key has reached its spending limit. Raise it on openrouter.ai.");
      case SpeechLine.HELD -> tr("OpenRouter needs about $1 of credit that isn't in use for live text.");
      case LiveSpeech.Mai.NO_CREDIT -> tr("Your credit at Vercel is used up, so MAI doesn't write any more.");
      case LiveSpeech.Mai.BUDGET -> tr("Your Vercel key has reached the spending limit set for it at Vercel.");
      case LiveSpeech.Mai.UNVERIFIED -> tr("Vercel wants a payment method on your account before MAI writes.");
      case "certificate" -> tr("The connection isn't safe: the server's certificate is wrong. Are you in a network with a login page?");
      case "provider_down" -> tr("the service has a problem right now");
      case "provider_refused" -> tr("The service refused the conversation: %1$s", detail);
      default -> Cloud.words(code, detail);
    };
  }

  /** Like words(), for the message that another service has taken over: it already names the service, and there is nothing to resume. */
  private static String why(String code, String detail) {
    return switch (code) {
      case "key_refused" -> tr("your key isn't accepted there");
      case "service_no_credit" -> tr("your credit there is used up");
      default -> words(code, detail);
    };
  }

  // ---------------- what you switch while it goes on

  void aloud(boolean on) {
    Recording r = now;
    if (r == null) return;
    r.session.aloud(on);
    run(
        () -> {
          if (on && !r.over) r.speaker();
          else r.closeSpeaker();
          follow(r);
        });
  }

  void every(int seconds) {
    Recording r = now;
    if (r != null) r.session.every(seconds);
  }

  void choose(int assistant) {
    Recording r = now;
    if (r == null) return;
    r.session.choose(assistant);
    r.away = "";
    if (assistant == Chat.NOBODY) r.session.aloud(false);
    run(() -> follow(r));
  }

  /** The service and the call follow who is chosen and whether it's read aloud. */
  void follow(Recording r) {
    if (now != r) return;
    ChatSession.View v = r.session.view();
    int with = v.aloud() && v.assistant() >= 0 ? v.assistant() : Chat.NOBODY;
    sends.execute(() -> r.call(with));
    ChatService.microphone();
  }

  /** The assistant whose link is in use, NOBODY none. */
  int callWith() {
    Recording r = now;
    return r == null ? Chat.NOBODY : r.session.view().assistant();
  }

  // ------------------------------------------------------------------ after Stop

  /** On the chats' thread: everything the live service could write down is in. */
  private void ended(Recording r) {
    ChatService.closeMicrophone();
    r.closeSpeaker();
    if (r.tone != null) r.tone.release();
    ChatSession.View v = r.session.view();
    Chat chat = v.chat();
    r.over = true;
    try {
      r.out.getFD().sync();
      r.out.close();
    } catch (IOException ex) {
      log("chat: the sound's file: " + ex.getMessage());
    }
    sends.execute(r::endCall);
    int to = r.cut.isEmpty() && !r.closed ? v.assistant() : Chat.NOBODY; // Cut off without your Stop: it may be half a sentence.
    // What the live service wrote is the text. The recording is written down only where it heard nothing: all of it, or the gaps (tail).
    boolean screen = ScreenVideo.waiting(app, r.id) != null || !r.session.sendingScreen().isEmpty() || r.screen != null;
    boolean whole = !chat.anyWords() && r.part == 0 && !screen; // With a recording of the screen it's written down in pieces: what was said during it, and the rest.
    String cut = r.cut;
    log("chat: recording ended, " + r.ms() / 1000 + " s" + (cut.isEmpty() ? "" : ", cut off: " + cut) + (whole ? "" : ", kept as it was written down live"));
    End end = new End(r, to, whole);
    if (to != Chat.NOBODY) end.video = r.session.sendingScreen(); // You tapped its Send, and then Stop.
    cancel(r.id); // That there was no sound is over.
    boolean saved = keep(end);
    if (!saved) unsaved.put(r.id, end);
    now = null;
    if (!saved) {
      problem(r.id, tr("Not saved"), stillKept(r.saveError));
      later(r.id);
    } else if (!cut.isEmpty()) problem(r.id, tr("The recording ended by itself"), tr("%1$s What was said until then is kept.", cut));
    Link.cool(app);
    if (saved) goOn(end);
    changed();
  }

  /** A recording that ended. to: who it's for; whole: nothing was written down live. */
  private static final class End {
    final Recording r;
    final int to;
    final boolean whole;
    final long at = System.currentTimeMillis();
    /** What you attached belongs to it now, and not what you attach later. */
    boolean claimed;
    /** The assistant you tapped meanwhile, and when. */
    volatile int give = Chat.NOBODY;
    long giveAt;
    /** The recording of the screen that goes along; "" none. */
    volatile String video = "";

    End(Recording r, int to, boolean whole) {
      this.r = r;
      this.to = to;
      this.whole = whole;
    }
  }

  /** Its chat into the note, its sound to where it belongs. False: nothing is lost, and it can be tried again. */
  private boolean keep(End end) {
    Recording r = end.r;
    if (!finish(end)) return false;
    if (!end.whole) {
      keepSound(r.id, r.part, r.pcm);
      return true;
    }
    try {
      toWriteDown(r.id, r.pcm);
      return true;
    } catch (IOException ex) {
      r.saveError = tr("The sound can't be kept: %1$s", String.valueOf(ex.getMessage()));
      log("chat: the sound couldn't be moved: " + ex.getMessage());
      return false;
    }
  }

  private void toWriteDown(String id, File pcm) throws IOException {
    File to = DictationService.recording(app, id);
    if (!pcm.exists() && to.exists()) return; // Done already.
    DictationService.recordings(app).mkdirs();
    java.nio.file.Files.move(pcm.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
  }

  /** It's saved: what is missing is written down, and it goes to whom it's for. */
  private void goOn(End end) {
    String id = end.r.id;
    if (end.whole) {
      hold(id);
      try {
        DictationService.write(app, id);
      } catch (RuntimeException ex) {
        written(id, tr("Android didn't let it be written down now: %1$s", String.valueOf(ex.getMessage())));
      }
      release(id);
    } else tail(id, end.r.part, end.r.ms());
    translateRest(id);
  }

  /** On the chats' thread: a recording whose end isn't saved yet, once more, and again until it is. */
  private void saveAgain(String id) {
    Recording r = now;
    if (r != null && r.id.equals(id)) return;
    End end = unsaved.get(id);
    if (end == null) {
      boolean any = false;
      for (File f : files(app))
        if (f.getName().startsWith(id + ".")) {
          any = true;
          recoverFile(f);
        }
      HistoryEntry e = any ? null : DictationService.load(app, id);
      if (e != null && e.json.optString("status").equals("recording")) note(id, x -> x.json.put("status", "complete")); // Its sound is gone.
      else if (any) {
        e = DictationService.load(app, id);
        if (e != null && e.json.optString("status").equals("pending") && DictationService.recording(app, id).exists() && !DictationService.transcribing(id)) {
          cancel(id);
          finalAgain(id);
        }
        else fill(id);
      }
      return;
    }
    if (gone(id)) {
      unsaved.remove(id);
      return;
    }
    if (!keep(end)) {
      changed();
      later(id);
      return;
    }
    unsaved.remove(id);
    log("chat: a recording that couldn't be saved is saved now");
    cancel(id);
    if (!end.r.cut.isEmpty()) problem(id, tr("The recording ended by itself"), tr("%1$s What was said until then is kept.", end.r.cut));
    goOn(end);
    if (end.give != Chat.NOBODY) give(id, end.give, end.giveAt, end.video);
    changed();
  }

  /** Saving is tried again in a while: one try waits for each recording. */
  private void later(String id) {
    if (waitsToSave.add(id))
      later(SAVE_AGAIN_MS, () -> {
        waitsToSave.remove(id);
        saveAgain(id);
      });
  }

  /** Its note was deleted; false also when that can't be told, because the notes can't be read. */
  private boolean gone(String id) {
    synchronized (DictationService.NOTES) {
      try (HistoryStore h = new HistoryStore(app)) {
        return h.get(id) == null;
      } catch (Exception ex) {
        log("chat: a note can't be read, its sound stays: " + ex.getMessage());
        return false;
      }
    }
  }

  /** The chat goes into its note, with what is still to be done for it. */
  private boolean finish(End end) {
    Recording r = end.r;
    int to = end.to;
    Chat chat = r.session.view().chat().copy(); // Another try begins with it as it was.
    return r.write(
        end.whole ? "pending" : "complete",
        e -> {
          if (end.whole) for (Chat.Item i : chat.items) if (i.part == r.part && i.request.isEmpty() && (i.who == Chat.Who.GAP || i.person())) i.job = true;
          boolean any = false;
          ScreenVideo video = to == Chat.NOBODY || end.video.isEmpty() ? null : ScreenVideo.get(app, end.video);
          if (video != null) {
            chat.video(video.id, video.ms(), chat.unsent(video.id), screenLabel(video), end.at);
          }
          for (Chat.Item i : chat.items) any |= i.job || i.request.isEmpty() && !i.kept && (i.person() && !i.text.isBlank() || i.who == Chat.Who.GAP && i.part == r.part);
          String request = to != Chat.NOBODY && any ? next(e.id(), chat) : "";
          if (any && !end.claimed) new Attachments(app).claimPending(request.isEmpty() ? r.id : request); // Nothing said: what you attached waits for what you say next.
          else if (!any && new Attachments(app).waits(r.id)) tell(r.id, tr("Nothing was said, so the screenshot went to nobody. Say more, and it goes along."));
          end.claimed = true;
          if (!request.isEmpty()) {
            List<JSONObject> asks = asks(e.json);
            asks.add(new JSONObject().put("to", to).put("request", request).put("at", end.at));
            asks(e.json, asks);
            for (Chat.Item i : chat.items) if (i.request.isEmpty() && !i.kept && (i.person() || i.job || i.who == Chat.Who.GAP && i.part == r.part)) hand(i, request, to);
            if (video != null) claim(video.id, request);
          }
          put(e, chat);
          e.json.put("endedAt", end.at);
          if (!r.cut.isEmpty()) {
            e.json.put("interrupted", true);
            NoteFlow.event(e.json, end.at, "ended without Stop: " + r.cut);
          }
        });
  }

  private static void hand(Chat.Item i, String request, int to) {
    i.request = request;
    i.handedTo = to;
    i.sent = Chat.Sent.SENDING;
    i.why = "";
  }

  /** The next message's ID in this chat. */
  private static String next(String id, Chat chat) {
    int n = 0;
    for (Chat.Item i : chat.items)
      if (i.request.startsWith(id + "-"))
        try {
          n = Math.max(n, Integer.parseInt(i.request.substring(id.length() + 1)));
        } catch (NumberFormatException other) {
          /* Not one of ours. */
        }
    return id + "-" + (n + 1);
  }

  /** The chat into its note, with its words where everything else looks for them. */
  private void put(HistoryEntry e, Chat chat) throws Exception {
    String said = Chat.said(chat.items, this::name, false);
    e.json.put("chat", chat.json());
    boolean job = false, person = false;
    for (Chat.Item i : chat.items) {
      job |= i.job;
      person |= i.person();
    }
    if ((job || !person) && !e.text().isBlank()) return; // Just written down, and not in the chat yet (written).
    if (!said.isEmpty() || !e.json.optString("status").equals("pending")) e.json.put("text", e.json.optString("status").equals("pending") ? "" : said);
    e.json.put("original", said);
  }

  /** For playing and for a redo, as long as recordings are kept. */
  private void keepSound(String id, int part, File pcm) {
    try {
      AudioArchive a = new AudioArchive(app);
      if (part == 0 ? a.retain(id, pcm) : a.append(id, pcm)) return;
      log("chat: no room to keep the sound");
      note(id, e -> e.json.put("soundLeft", true));
    } catch (IOException ex) {
      note(id, e -> e.json.put("soundLeft", true));
      log("chat: the sound isn't kept for playing: " + ex.getMessage());
    }
  }

  /** What the live service didn't get is written down from the recording; then it's handed over. */
  private void tail(String id, int part, long length) {
    hold(id);
    HistoryEntry e = DictationService.load(app, id);
    Chat chat = e == null ? new Chat() : chat(e);
    long from = -1, to = -1;
    for (Chat.Item i : chat.items)
      if (i.job && i.part == part) {
        if (from < 0) from = Math.max(0, i.from - 300);
        to = i.to;
      }
    long a = from, b = Math.min(length, to + 500);
    File pcm = file(id, part);
    work.execute(
        () -> {
          String text = null;
          if (a >= 0 && b > a && OpenRouter.ready(app))
            try {
              text = transcribe(pcm, a, b, new OpenRouter.Control(30_000), c -> cost(id, c), "");
            } catch (Exception ex) {
              log("chat: its end wasn't written down once more, the live text stays: " + ex.getMessage());
            }
          String better = text;
          run(
              () -> {
                change(id, c -> replaceJobs(c, better));
                fill(id);
                ask(id);
                release(id);
              });
        });
  }

  /** text null or empty: the live text stays. */
  private static void replaceJobs(Chat c, String text) {
    Chat.Item first = null;
    boolean use = text != null && !text.isBlank();
    for (Chat.Item i : new ArrayList<>(c.items)) {
      if (!i.job) continue;
      i.job = false;
      if (!use) continue;
      if (first == null) {
        first = i;
        first.who = Chat.Who.ME;
        first.text = text.trim();
      } else {
        first.to = i.to;
        c.items.remove(i);
      }
    }
    if (use && first == null && !c.anyWords()) {
      Chat.Item i = new Chat.Item();
      i.text = text.trim();
      i.at = System.currentTimeMillis();
      c.add(i);
    }
  }

  /** DictationService: another try, why the last one failed. */
  void writing(String id, String why) {
    waiting.put(id, why == null ? "" : why);
    changed();
  }

  /**
   * DictationService: a recording is written down (failed null), or not. Returns whether somebody
   * hears of it here; false for what is no chat of the window.
   */
  boolean written(String id, String failed) {
    return written(id, failed, false);
  }

  private boolean written(String id, String failed, boolean again) {
    waiting.remove(id);
    outcomes.remove(id);
    HistoryEntry e = DictationService.load(app, id);
    if (again && (e == null || DictationService.transcribing(id) || failed == null && e.json.optString("status").equals("pending"))) { // Deleted, or being written down anew.
      unwritten.remove(id);
      return false;
    }
    if (e == null || e.json.optJSONObject("chat") == null) {
      changed();
      return shown.equals(id);
    }
    Chat before = chat(e);
    boolean gap = false;
    for (Chat.Item i : before.items) gap |= i.who == Chat.Who.GAP;
    boolean live = before.anyWords() && !gap;
    String text = failed == null ? e.text() : null;
    long now = System.currentTimeMillis();
    try {
      DictationService.update(
          app,
          id,
          x -> {
            Chat c = chat(x);
            if (failed == null) {
              replaceJobs(c, text);
              if (text.isBlank()) for (Chat.Item i : new ArrayList<>(c.items)) if (i.who == Chat.Who.GAP) c.items.remove(i);
              x.json.remove("finalFailed");
              if (text.isBlank() && live) x.json.put("status", "complete"); // The live service heard words: they stay.
              put(x, c);
            } else if (live) {
              // Everything was written down live already: that's the text, and it goes on with it.
              replaceJobs(c, null);
              x.json.put("status", "complete").put("finalFailed", failed);
              x.json.remove("transcribeFailed");
              put(x, c);
              x.json.put("raw", x.text());
              NoteFlow.event(x.json, now, "the live text stays");
              File sound = DictationService.recording(app, id);
              if (sound.exists()) {
                keepSound(id, 0, sound);
                java.nio.file.Files.deleteIfExists(sound.toPath());
              }
            } else if (x.json.optString("status").equals("pending")) { // Its job couldn't save that.
              x.json.put("status", "needs attention");
              NoteFlow.speechFailed(x.json, failed, now);
            }
          });
    } catch (Exception ex) {
      log("chat: what was written down couldn't be saved: " + ex.getMessage());
      if (!again) {
        Outbox.failure(app, "chat-save", "chat", "Saving a chat", String.valueOf(ex.getMessage()));
        problem(id, tr("Not saved"), stillKept(unsavedWhy(ex)));
      }
      unwritten.put(id, unsavedWhy(ex));
      changed();
      Object token = new Object(); // A later try's outcome takes this one's place.
      outcomes.put(id, token);
      later(SAVE_AGAIN_MS, () -> {
        if (outcomes.get(id) == token) written(id, failed, true);
      });
      return true;
    }
    unwritten.remove(id);
    if (again) {
      cancel(id);
      if (failed != null && !live) finalAgain(id); // The storage was in its way.
    }
    if (failed == null || live) run(() -> ask(id));
    changed();
    return shown.equals(id) || live;
  }

  /** The messages of a chat that go by themselves once all their words are there, each with to, request and at. Up to 5.13.0 there was only one, chatAsk. */
  static List<JSONObject> asks(JSONObject note) {
    List<JSONObject> out = new ArrayList<>();
    JSONArray all = note.optJSONArray("chatAsks");
    for (int i = 0; all != null && i < all.length(); i++) if (all.optJSONObject(i) != null) out.add(all.optJSONObject(i));
    if (note.optJSONObject("chatAsk") != null) out.add(0, note.optJSONObject("chatAsk"));
    return out;
  }

  private static void asks(JSONObject note, List<JSONObject> asks) throws JSONException {
    note.remove("chatAsk");
    if (asks.isEmpty()) note.remove("chatAsks");
    else note.put("chatAsks", new JSONArray(asks));
  }

  /** What the chat was meant for when it was stopped, and what you sent meanwhile: now it can go. */
  private void ask(String id) {
    HistoryEntry e = DictationService.load(app, id);
    if (e != null) for (JSONObject ask : asks(e.json)) ask(id, e, ask);
  }

  private final Set<String> askLater = new HashSet<>();

  private void ask(String id, HistoryEntry e, JSONObject ask) {
    int to = ask.optInt("to", Chat.NOBODY);
    String request = ask.optString("request");
    boolean late = System.currentTimeMillis() - ask.optLong("at") > NoteFlow.AUTO_MS;
    // A part of it is still being written down: it goes when that's there too (fill).
    if (!late)
      for (Chat.Item i : chat(e).items)
        if (i.who == Chat.Who.GAP && i.request.equals(request) && file(id, i.part).exists()) {
          // The next try can be hours away: when it has waited long enough, that is said then.
          if (askLater.add(request))
            later(Math.max(0, ask.optLong("at") + NoteFlow.AUTO_MS - System.currentTimeMillis()) + 1000, () -> {
              askLater.remove(request);
              ask(id);
            });
          return;
        }
    Chat[] now = {null};
    change(
        id,
        x -> {
          List<JSONObject> asks = asks(x.json);
          asks.removeIf(a -> a.optString("request").equals(request));
          asks(x.json, asks);
        },
        c -> {
          if (late) ChatSession.mark(c, request, Chat.Sent.FAILED, tr("It wasn't written down until now, so it didn't go by itself."));
          now[0] = c.copy();
        });
    // You record on in this chat: change() left its note alone, and it would go once more after Stop.
    if (now[0] != null && ChatHub.this.now != null && ChatHub.this.now.id.equals(id))
      note(id, x -> {
        List<JSONObject> asks = asks(x.json);
        asks.removeIf(a -> a.optString("request").equals(request));
        asks(x.json, asks);
      });
    if (late) video(request, Chat.Sent.FAILED);
    if (late || now[0] == null) return;
    List<Chat.Item> of = new ArrayList<>();
    for (Chat.Item i : now[0].items) if (i.person() && i.request.equals(request)) of.add(i);
    String text = Chat.words(of);
    if (text.isBlank() && ScreenVideo.sent(app, request) == null) { // It was written down, and there is nothing: what was to go along with it waits again.
      Attachments.Back back = new Attachments(app).back(id, request);
      if (back.picture()) tell(id, back.waits() ? tr("Nothing was said, so the screenshot went to nobody. Say more, and it goes along.") : tr("The screenshot stays with the recording it was taken in."));
      return;
    }
    hand(null, id, request, to, text, 0, of.isEmpty() ? System.currentTimeMillis() : of.get(0).at, List.of(), false);
  }

  // ------------------------------------------------------------------ handing over

  /** Said to an assistant. r: the recording it's from, null after Stop. every: sent by itself every so many seconds. */
  private void hand(Recording r, String id, String request, int to, String text, int every, long at, List<ChatSession.Missed> missed, boolean aloud) {
    hold(id);
    if (to == Chat.BUILT_IN) {
      work.execute(
          () -> {
            try {
              Attachments.await(request, Attachments.TAKING_MS);
              Shown s = of(id);
              BuiltIn.Answer a = BuiltIn.ask(app, s.chat(), request, aloud, this::name);
              record(id, a);
              if (a.parts().isEmpty()) throw new IOException(tr("The text model returned nothing. Try again."));
              run(() -> {
                for (BuiltIn.Part p : a.parts()) answer(id, request, Chat.BUILT_IN, 0, p.text(), p.insert(), p.title(), false);
              });
            } catch (Exception ex) {
              String why = DictationService.withDetail(DictationService.friendly(ex), ex);
              log("chat: the built-in assistant failed: " + why);
              run(() -> sent(id, request, Chat.Sent.FAILED, why));
            } finally {
              release(id);
            }
          });
      return;
    }
    ScreenVideo video = ScreenVideo.sent(app, request);
    if (video != null) {
      screen(r, id, request, to, text, at, missed, video);
      return;
    }
    sends.execute(
        () -> {
          try {
            JSONArray parts = new JSONArray();
            if (every > 0) context(parts, "Sent by itself, as every " + (every % 60 != 0 ? every + " seconds" : every == 60 ? "minute" : every / 60 + " minutes") + ": the user asked for that while they talk. It isn't necessarily addressed to you; answer when there is something to say.");
            String earlier = earlier(id, request, to);
            if (!earlier.isEmpty()) context(parts, "What was said in this recording before, not sent to you until now:\n\n" + earlier);
            boolean inCall = r != null && r.callWith == to;
            List<LinkClient.Missed> m = new ArrayList<>();
            if (inCall) for (ChatSession.Missed x : missed) m.add(new LinkClient.Missed(x.number(), x.upTo()));
            Attachments.await(request, Attachments.TAKING_MS);
            Attachments attachments = new Attachments(app);
            Link link = Link.need(app, to);
            link.turn(request, inCall ? r.call : "", text, at, m, parts, attachments.pasted(request), attachments.binaries(request), (names, refused) -> lost(id, request, names, refused), () -> run(() -> sent(id, request, Chat.Sent.SENDING, tr("The screenshot is still on its way."))));
          } catch (LinkClient.Later later) {
            // It's kept, and goes by itself once there's a connection.
            run(() -> sent(id, request, Chat.Sent.SENDING, Link.words(String.valueOf(later.getMessage()))));
          } catch (Exception ex) {
            String why = DictationService.withDetail(DictationService.friendly(ex), ex);
            run(() -> sent(id, request, Chat.Sent.FAILED, why));
            log("chat: not sent: " + why);
          } finally {
            release(id);
          }
        });
  }

  // ------------------------------------------------------------------ the recording of the screen

  static String screenLabel(ScreenVideo v) {
    return tr("Screen recording · %1$s", ChatRow.clock(v.ms()));
  }

  /** It belongs to this message from now on. */
  private void claim(String video, String request) {
    ScreenVideo v = video.isEmpty() ? null : ScreenVideo.get(app, video);
    if (v == null) return;
    try {
      v.send(request);
    } catch (IOException ex) {
      log("chat: a screen recording's message couldn't be noted: " + ex.getMessage()); // It's known until the app is closed.
    }
  }

  /** The screen is recorded, from so far in the sound on. */
  void screenBegan(Recording r, ScreenVideo v, long sound) {
    try {
      v.began(sound);
    } catch (IOException ex) {
      log("chat: the beginning of a screen recording couldn't be noted: " + ex.getMessage());
    }
    r.session.screen(v.id, sound);
    changed();
  }

  /** It ended, and it's on the disk. why: "" by you. */
  void screenOver(Recording r, ScreenVideo v, String why) {
    r.session.screenOver(v.id, v.sound() == Long.MAX_VALUE ? r.ms() : v.sound() + v.ms());
    log("chat: the screen was recorded, " + v.ms() / 1000 + " s" + (why.isEmpty() ? "" : ": " + why));
    if (v.ms() == 0) {
      v.delete();
      r.session.noScreen(v.id);
      if (!why.isEmpty()) noScreen(r.id, why);
    } else if (!shown.equals(v.chat()) && !ChatActivity.front(v.chat())) screenWaits(v);
    changed();
  }

  void noScreen(String id, String why) {
    log("chat: no screen recording: " + why);
    tell(id, tr("No screen recording"), tr("The screen is not recorded: %1$s", ChatView.sentence(why)), true);
  }

  /** One waits for Delete or Send where you don't see it. */
  private void screenWaits(ScreenVideo v) {
    problem(v.chat(), screenLabel(v), (v.why().isEmpty() ? "" : v.why() + " ") + tr("It's kept and wasn't sent. Open it to delete or send it."));
  }

  /** The window goes away: what waits in it isn't lost sight of. */
  void leftScreen(String id) {
    ScreenVideo v = ScreenVideo.waiting(app, id);
    if (v != null) screenWaits(v);
  }

  /** Whom a recording of the screen can go to: of those that take one the one in the chat, or all of them when that one doesn't. */
  List<Integer> screenTo(Shown s) {
    int with = s.live() ? s.view().assistant() : ChatRow.with(s.chat());
    List<Integer> all = new ArrayList<>();
    for (int a : Assistants.offered(app)) if (Link.ready(app, a) && Link.accepts(app, a, "recording")) all.add(a);
    return all.contains(with) ? List.of(with) : all;
  }

  /** The button is there when it could go to the one you talk with; without one, when there is any. */
  boolean screenOffered(Shown s) {
    int with = s.live() ? s.view().assistant() : Chat.NOBODY;
    List<Integer> to = screenTo(s);
    return !to.isEmpty() && (with == Chat.NOBODY || to.contains(with) && to.size() == 1);
  }

  /** Delete: the video is gone; your words stay in the chat, and no message takes them along by itself. */
  void deleteScreen(String id) {
    ScreenVideo v = ScreenVideo.waiting(app, id);
    Recording r = now;
    if (v == null || r != null && r.session.sendingScreen().equals(v.id)) return;
    boolean words = false;
    Shown s = of(id);
    if (s != null) for (Chat.Item i : s.chat().items) words |= i.person() && !i.sound && (i.video.equals(v.id) || !v.request().isEmpty() && i.request.equals(v.request()));
    // Its message didn't get there: what you said in it stays as never sent.
    String failed = v.request();
    if (!failed.isEmpty())
      change(id, c -> {
        c.items.removeIf(i -> i.request.equals(failed) && i.sound && i.video.equals(v.id));
        for (Chat.Item i : c.items)
          if (i.person() && i.request.equals(failed)) {
            i.request = "";
            i.handedTo = Chat.NOBODY;
            i.sent = Chat.Sent.NO;
            i.why = "";
            i.video = v.id;
            i.videoMs = 0;
            i.kept = true;
          }
      });
    v.delete();
    cancel(id);
    log("chat: a screen recording was deleted");
    tell(id, "", words ? tr("Screen recording deleted. What you said during it stays here, unsent.") : tr("Screen recording deleted."), false);
    changed();
  }

  /** Its Send. */
  void sendScreen(String id, int to) {
    ScreenVideo v = ScreenVideo.waiting(app, id);
    if (v == null) return;
    cancel(id);
    Shown s = of(id);
    if (!v.request().isEmpty() && s != null && s.chat().items.stream().anyMatch(i -> i.request.equals(v.request()))) {
      sendAgain(id, v.request(), to);
      return;
    }
    Recording r = now;
    if (r == null || !r.id.equals(id) || r.stopped) {
      give(id, to, 0, v.id);
      return;
    }
    if (r.session.view().assistant() != to) choose(to);
    r.session.sendScreen(v.id, v.ms(), screenLabel(v));
  }

  /** So long a try at the video's upload is made again by itself. */
  private static final long SCREEN_MS = NoteFlow.AUTO_MS;
  private static final int SCREEN_TRIES = 6;

  /**
   * A message with a recording of the screen: beside the others, as it takes a while. It goes as a whole
   * or not at all: when the video doesn't get through, the message waits for your tap with both.
   */
  private void screen(Recording r, String id, String request, int to, String text, long at, List<ChatSession.Missed> missed, ScreenVideo video) {
    sends.execute( // The call is known on this thread.
        () -> {
          boolean inCall = r != null && r.callWith == to;
          String call = inCall ? r.call : "";
          List<LinkClient.Missed> m = new ArrayList<>();
          if (inCall) for (ChatSession.Missed x : missed) m.add(new LinkClient.Missed(x.number(), x.upTo()));
          work.execute(
              () -> {
                try {
                  if (!Link.accepts(app, to, "recording")) throw new IOException(tr("%1$s doesn't take screen recordings.", name(to)));
                  List<Chat.Item> of = new ArrayList<>();
                  Shown s = of(id);
                  if (s != null) for (Chat.Item i : s.chat().items) if (i.request.equals(request)) of.add(i);
                  String earlier = earlier(id, request, to);
                  Attachments.await(request, Attachments.TAKING_MS);
                  Attachments attachments = new Attachments(app);
                  Attachments.Binary file = new Attachments.Binary("recording", video.name(), ScreenVideo.TYPE, null, video.video(), video.described(of), done -> run(() -> sent(id, request, Chat.Sent.SENDING, tr("%1$d %% of the screen recording is there", done))));
                  Link link = Link.need(app, to);
                  List<Attachments.Binary> files = new ArrayList<>(attachments.binaries(request));
                  files.add(file);
                  long until = System.currentTimeMillis() + SCREEN_MS;
                  for (int tries = 1; ; tries++)
                    try {
                      JSONArray parts = new JSONArray();
                      if (!earlier.isEmpty()) context(parts, "What was said in this recording before, not sent to you until now:\n\n" + earlier);
                      link.turn(request, call, text, at, m, parts, attachments.pasted(request), files, (names, refused) -> lost(id, request, names, refused), () -> {});
                      break;
                    } catch (Link.NotUploaded ex) {
                      if (ex.forGood || tries >= SCREEN_TRIES || System.currentTimeMillis() > until) throw new IOException(ex.forGood ? tr("The screen recording wasn't taken there (%1$s). It's kept here.", String.valueOf(ex.getMessage())) : tr("The screen recording didn't get through: %1$s It's kept here.", ChatView.sentence(DictationService.friendly(ex))), ex);
                      if (ScreenVideo.sent(app, request) == null) throw new IOException(tr("The screen recording was deleted."));
                      log("chat: a screen recording's upload broke off, again: " + ex.getMessage());
                      run(() -> sent(id, request, Chat.Sent.SENDING, tr("The connection broke off: the screen recording is sent again")));
                      Thread.sleep(Math.min(30_000, 1_000L << tries));
                      if (!link.connection(until - System.currentTimeMillis())) tries = SCREEN_TRIES; // One last try says why not.
                    }
                } catch (LinkClient.Later later) {
                  run(() -> sent(id, request, Chat.Sent.SENDING, Link.words(String.valueOf(later.getMessage()))));
                } catch (Exception ex) {
                  String why = DictationService.withDetail(DictationService.friendly(ex), ex);
                  run(() -> sent(id, request, Chat.Sent.FAILED, why));
                  log("chat: a screen recording didn't go: " + why);
                } finally {
                  release(id);
                }
              });
        });
  }

  /** What to say in the small window about a chat, once. */
  record Told(String text, boolean bad) {}

  private final java.util.Map<String, Told> tell = new java.util.concurrent.ConcurrentHashMap<>();

  Told told(String id) {
    return tell.remove(id);
  }

  /** Pictures that didn't get through: the words go without them, and you are told. */
  private void lost(String id, String request, List<String> names, boolean refused) {
    boolean again = new Attachments(app).lost(id, request, names, !refused);
    String which = String.join(", ", names);
    String text = again ? tr("%1$s didn't get through. Your words go without it; it goes along with what you say next here.", which) : refused ? tr("%1$s wasn't taken there. Your words go without it.", which) : tr("%1$s didn't get through. Your words go without it.", which);
    log("chat: " + names.size() + " picture(s) didn't get through");
    tell(id, text);
  }

  /** Something about what is attached in this chat: where you see it, else as a notification. */
  private void tell(String id, String text) {
    tell(id, text, true);
  }

  private void tell(String id, String text, boolean bad) {
    tell(id, tr("Picture not sent"), text, bad);
  }

  /** title: of the notification when nobody looks; "" then it isn't told. */
  private void tell(String id, String title, String text, boolean bad) {
    if (ChatActivity.front(id)) main.post(() -> android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show());
    else if (seenNow.contains(id)) {
      tell.put(id, new Told(text, bad));
      changed();
    } else if (!title.isEmpty()) problem(id, title, text);
  }

  private static void context(JSONArray parts, String text) throws Exception {
    parts.put(new JSONObject().put("kind", "context").put("from", "Dictate & Delegate").put("text", text));
  }

  /** What was handed to others before an assistant's first message in this chat, "" when it isn't its first or there is nothing. */
  private String earlier(String id, String request, int to) {
    Shown s = of(id);
    if (s == null) return "";
    List<Chat.Item> before = new ArrayList<>();
    for (Chat.Item i : s.chat().items) {
      if (i.person() && i.request.equals(request)) break;
      if (i.who == Chat.Who.ASSISTANT && i.number == to || i.person() && i.handedTo == to) return "";
      if (i.who != Chat.Who.GAP && !i.kept && !(i.sound && !i.video.isEmpty())) before.add(i); // What belongs to a recording of the screen goes only with that.
    }
    StringBuilder b = new StringBuilder();
    for (Chat.Item i : before) if (!i.text.isBlank()) b.append(b.length() == 0 ? "" : "\n\n").append(i.who == Chat.Who.ASSISTANT ? name(i) : Chat.english(i)).append(": ").append(i.text.trim());
    return b.toString();
  }

  /** What an answer of the built-in one cost, on the chat's note. */
  private void record(String id, BuiltIn.Answer a) {
    TextModel.Refined r = a.by();
    note(
        id,
        e -> {
          e.beginRequest();
          e.json.put("unconfirmed", Math.max(0, e.json.optInt("unconfirmed") - 1)).put("requests", e.json.optInt("requests") + 1);
          if (r.anthropic()) e.addCost("anthropicCost", r.cost());
          else {
            e.charge(r.cost());
            e.addCost("textCost", r.cost());
            e.json.put("textModel", r.model());
          }
          if (a.jev() != null) {
            e.charge(a.jev());
            e.addCost("jevCost", a.jev());
          }
          e.step("refine", r.model(), 0, r.cost(), null);
          if (!a.template().isEmpty()) NoteFlow.event(e.json, System.currentTimeMillis(), "template: " + a.template());
          if (r.fallback() != null) NoteFlow.event(e.json, System.currentTimeMillis(), "Anthropic failed (" + r.fallback() + "); OpenRouter answered");
        });
  }

  /** One after another, so a long answer in many pieces doesn't ask for all of them at once. */
  private final ExecutorService prices = Executors.newSingleThreadExecutor(r -> new Thread(r, "voice-cost"));

  /** Something was read aloud: counted at list price at once, and as what OpenRouter charged once it says so. */
  private void read(String id, Voice.Choice by, int characters, String generation) {
    if (by.model().isEmpty()) return; // The phone's own voice is free.
    BigDecimal about = by.perCharacter().multiply(BigDecimal.valueOf(characters));
    work.execute(() -> {
      boolean noted = note(id, e -> e.chargeVoice(by.model(), about));
      prices.execute(() -> {
        Voice.Generation g = Voice.generation(app, generation);
        if (!noted && !note(id, e -> e.chargeVoice(by.model(), about))) return;
        if (g != null && g.cost() != null) note(id, e -> e.voiceIs(about, g.cost()));
      });
    });
  }

  /** Whether a request given up is billed only OpenRouter knows; when it doesn't say, the sum is marked as incomplete. */
  private void givenUp(String id, Voice.Choice by, String generation) {
    if (by.model().isEmpty()) return;
    work.execute(() -> {
      if (!note(id, e -> e.charge(null)) || generation.isEmpty()) return;
      prices.execute(() -> {
        Voice.Generation g = Voice.generation(app, generation);
        if (g == null || g.cost() == null) return;
        note(id, e -> {
          e.json.put("unpriced", Math.max(0, e.json.optInt("unpriced") - 1));
          if (g.cost().signum() == 0) return;
          e.charge(g.cost());
          e.addCost("voiceCost", g.cost());
          e.json.put("voiceModel", by.model());
        });
      });
    });
  }

  private void cost(String id, BigDecimal c) {
    note(id, e -> e.charge(c));
  }

  private boolean note(String id, DictationService.Change what) {
    try {
      DictationService.update(app, id, what);
      return true;
    } catch (Exception ex) {
      log("chat: its note couldn't be changed: " + ex.getMessage());
      return false;
    }
  }

  /**
   * After Stop you tap an assistant: what wasn't handed over yet goes to it; when all of it was,
   * the whole of what was said, once more.
   */
  void give(String id, int to) {
    give(id, to, 0, "");
  }

  /** tapped: when, if that was before it was saved (0: now). It goes by itself only while that is recent (ask). */
  private void give(String id, int to, long tapped, String video) {
    run(
        () -> {
          Recording r = now;
          if (r != null && r.id.equals(id)) return; // Then choose() is meant.
          if (unsaved.containsKey(id)) saveAgain(id);
          End end = unsaved.get(id);
          if (end != null) {
            if (!video.isEmpty()) end.video = video;
            end.give = to;
            end.giveAt = System.currentTimeMillis();
            changed();
            return;
          }
          HistoryEntry e = DictationService.load(app, id);
          if (e == null) return;
          // Its final text, or a part of it, is a moment away: it goes when that's there (ask).
          boolean waits = tapped > 0 || e.json.optString("status").equals("pending");
          for (Chat.Item i : chat(e).items) waits |= i.job || i.who == Chat.Who.GAP && (filling(id, i) || i.why.isEmpty() && file(id, i.part).exists());
          ScreenVideo screen = video.isEmpty() ? null : ScreenVideo.get(app, video);
          if (!video.isEmpty() && (screen == null || screen.state() != ScreenVideo.State.WAITS)) return; // Tapped twice.
          // Messages that still wait for their words. You send a recording of the screen: they stay as they are, and it goes beside
          // them with what nobody has yet. You tap an assistant: that one gets them, but for recordings, which were sent as such.
          Set<String> stay = new HashSet<>(), taken = new java.util.LinkedHashSet<>();
          for (JSONObject a : asks(e.json)) (screen != null || ScreenVideo.sent(app, a.optString("request")) != null ? stay : taken).add(a.optString("request"));
          if (screen != null && !stay.isEmpty()) {
            waits = false;
            for (Chat.Item i : chat(e).items) waits |= i.who == Chat.Who.GAP && i.request.isEmpty() && (!i.kept || i.video.equals(video)) && file(id, i.part).exists();
          }
          // Between two tries to write it down, too: it waited for that before.
          for (Chat.Item i : chat(e).items) waits |= i.who == Chat.Who.GAP && taken.contains(i.request) && file(id, i.part).exists();
          if (screen != null) for (Chat.Item i : chat(e).items) waits |= i.who == Chat.Who.GAP && i.request.isEmpty() && (!i.kept || i.video.equals(video)) && file(id, i.part).exists();
          boolean later = waits;
          String[] request = {""}, text = {""};
          long[] at = {0};
          change(
              id,
              x -> {
                if (request[0].isEmpty()) return;
                List<JSONObject> asks = asks(x.json);
                asks.removeIf(a -> taken.contains(a.optString("request"))); // Another one was tapped before it went: only that one gets it.
                if (later) asks.add(new JSONObject().put("to", to).put("request", request[0]).put("at", tapped > 0 ? tapped : System.currentTimeMillis()));
                asks(x.json, asks);
              },
              c -> {
                if (screen == null) for (Chat.Item i : c.items) if (i.kept && ScreenVideo.get(app, i.video) == null) i.kept = false; // That was deleted: you give these words away yourself now.
                List<Chat.Item> of = c.unsent(video);
                if (screen != null) c.video(video, screen.ms(), of, screenLabel(screen), System.currentTimeMillis());
                else if (!of.isEmpty() && !taken.isEmpty()) { // What you said meanwhile, and with it what was still waiting.
                  of.clear();
                  for (Chat.Item i : c.items) if (i.person() && !i.kept && !i.text.isBlank() && (i.request.isEmpty() && i.sent == Chat.Sent.NO || taken.contains(i.request))) of.add(i);
                } else if (of.isEmpty()) for (Chat.Item i : c.items) if (i.person() && !i.sound && !i.kept && !i.text.isBlank() && !stay.contains(i.request)) of.add(i);
                // Nothing of it is written down yet: its stretches go to that one once they are.
                boolean some = !of.isEmpty();
                if (later) for (Chat.Item i : c.items) some |= (i.job || i.who == Chat.Who.GAP) && !i.kept && (i.request.isEmpty() || taken.contains(i.request));
                if (!some) return;
                request[0] = next(id, c);
                for (Chat.Item i : of) {
                  if (i.request.isEmpty() && i.dictated.isEmpty()) i.dictated = request[0];
                  hand(i, request[0], to);
                }
                // A stretch that isn't written down yet belongs to that text, also when it can't go along.
                for (Chat.Item i : c.items) if (i.who == Chat.Who.GAP && i.request.isEmpty() && i.dictated.isEmpty() && !i.kept) i.dictated = request[0];
                if (later) for (Chat.Item i : c.items) if ((i.job || i.who == Chat.Who.GAP) && !i.kept && (i.request.isEmpty() || taken.contains(i.request))) hand(i, request[0], to);
                text[0] = Chat.words(of);
                at[0] = of.isEmpty() ? System.currentTimeMillis() : of.get(0).at;
              });
          if (request[0].isEmpty()) return;
          claim(video, request[0]);
          try {
            Attachments a = new Attachments(app);
            if (taken.isEmpty() && (screen == null || stay.isEmpty())) a.share(id, request[0]);
            for (String t : taken) a.share(t, request[0]);
            a.claimPending(request[0]);
          } catch (IOException ex) {
            run(() -> sent(id, request[0], Chat.Sent.FAILED, DictationService.friendly(ex)));
            return;
          }
          if (!later) hand(null, id, request[0], to, text[0], 0, at[0], List.of(), false);
          else {
            fill(id); // When it wasn't begun yet.
            if (tapped > 0 && !DictationService.transcribing(id) && !e.json.optString("status").equals("pending")) ask(id);
          }
        });
  }

  /** The recording's sound goes to an assistant, as a message of its own in its chat. */
  void giveSound(String id, int to) {
    run(
        () -> {
          HistoryEntry e = DictationService.load(app, id);
          Recording r = now;
          if (e == null || r != null && r.id.equals(id)) return;
          String[] request = {""};
          String text = tr("The sound of this recording (%1$s)", SoundFile.length(app, id));
          change(
              id,
              c -> {
                Chat.Item i = new Chat.Item();
                i.text = text;
                i.sound = true;
                i.at = System.currentTimeMillis();
                c.add(i);
                hand(i, request[0] = next(id, c), to);
              });
          if (!request[0].isEmpty()) sound(id, request[0], to, text);
        });
  }

  /** Beside other messages: half an hour takes a while to go. */
  private void sound(String id, String request, int to, String text) {
    hold(id);
    work.execute(
        () -> {
          File made = null;
          try {
            if (!Link.accepts(app, to, "files")) throw new IOException(tr("%1$s doesn't take files.", name(to)));
            made = SoundFile.make(app, id, p -> {});
            if (made.length() > SoundFile.MOST) throw new IOException(tr("The sound is too large to send: %1$d MB, at most %2$d MB.", made.length() / 1_000_000, SoundFile.MOST / 1_000_000));
            String earlier = earlier(id, request, to);
            JSONArray parts = new JSONArray();
            if (!earlier.isEmpty()) context(parts, "What was said in this recording:\n\n" + earlier);
            Link.need(app, to).turn(request, "", text, System.currentTimeMillis(), List.of(), parts, List.of(), List.of(new Attachments.Binary("file", made.getName(), SoundFile.TYPE, null, made)));
          } catch (LinkClient.Later later) {
            run(() -> sent(id, request, Chat.Sent.SENDING, Link.words(String.valueOf(later.getMessage()))));
          } catch (Exception ex) {
            String why = DictationService.withDetail(DictationService.friendly(ex), ex);
            run(() -> sent(id, request, Chat.Sent.FAILED, why));
            log("chat: the sound didn't go: " + why);
          } finally {
            if (made != null)
              //noinspection ResultOfMethodCallIgnored
              made.delete();
            release(id);
          }
        });
  }

  /** A message that didn't get there, or got no answer: once more, as a new one. */
  void sendAgain(String id, String request) {
    sendAgain(id, request, Chat.NOBODY);
  }

  /** other: to this one instead; NOBODY: to the same. */
  private void sendAgain(String id, String request, int other) {
    run(
        () -> {
          Shown s = of(id);
          if (s == null) return;
          List<Chat.Item> of = new ArrayList<>();
          for (Chat.Item i : s.chat().items) if (i.person() && i.request.equals(request)) of.add(i);
          if (of.isEmpty() || of.get(0).sent != Chat.Sent.FAILED) return;
          int to = other == Chat.NOBODY ? of.get(0).handedTo : other;
          String again = next(id, s.chat()), text = Chat.words(of);
          ScreenVideo video = ScreenVideo.sent(app, request);
          boolean had = of.stream().anyMatch(i -> i.videoMs > 0);
          if (had && video == null && text.isBlank()) {
            sent(id, request, Chat.Sent.FAILED, tr("The screen recording is no longer there."));
            return;
          }
          if (had && video == null) tell(id, tr("The screen recording is no longer there. Your words go without it."));
          if (video != null) claim(video.id, again);
          change(id, c -> {
            for (Chat.Item i : c.items) if (i.person() && i.request.equals(request)) hand(i, again, to);
          });
          if (of.get(0).sound && !had) {
            sound(id, again, to, text);
            return;
          }
          try {
            new Attachments(app).share(request, again);
          } catch (IOException ex) {
            log("chat: what was attached couldn't be read: " + ex.getMessage());
          }
          Recording r = now;
          boolean aloud = r != null && r.id.equals(id) && r.session.view().aloud();
          hand(aloud ? r : null, id, again, to, text, 0, of.get(0).at, List.of(), aloud);
        });
  }

  // ------------------------------------------------------------------ what comes back

  /** The chat a message is from: everything before its number. "" when it's no chat's. */
  static String chatOf(String request) {
    int dash = request.lastIndexOf('-');
    return dash == 36 && request.substring(37).matches("\\d+") ? request.substring(0, 36) : "";
  }

  boolean knows(String request) {
    String id = chatOf(request);
    if (id.isEmpty()) return false;
    HistoryEntry e = DictationService.load(app, id);
    return e != null && e.json.has("chat");
  }

  /** From a link: a part of an answer (request "": news in the call), or a text to insert. Returns whether it's kept. */
  boolean came(int from, long number, String request, String ofCall, String text, boolean insert, String title, boolean more) {
    Recording r = now;
    if (request.isEmpty()) {
      if (r == null || !ofCall.equals(r.call) || r.call.isEmpty()) return false;
      run(() -> answer(r.id, "", from, number, text, insert, title, false));
      return true;
    }
    if (!knows(request)) return false;
    String id = chatOf(request);
    if (Thread.currentThread() == lineThread) return answer(id, request, from, number, text, insert, title, more);
    // Waited for: only what is kept is taken from the link.
    try {
      return line.submit(() -> answer(id, request, from, number, text, insert, title, more)).get(20, TimeUnit.SECONDS);
    } catch (Exception ex) {
      log("chat: an answer couldn't be kept: " + ex);
      return false;
    }
  }

  private boolean answer(String id, String request, int from, long number, String text, boolean insert, String title, boolean more) {
    Recording r = now;
    if (r != null && r.id.equals(id) && !r.over) {
      r.session.answer(request, from, number, text, insert, title, more);
      return true;
    }
    if (insert && number > 0 && unsaved.containsKey(id)) {
      saveAgain(id);
      if (unsaved.containsKey(id)) return false; // The link keeps a text to insert and brings it again; of talk it doesn't ask whether it was kept.
    }
    boolean ok =
        change(
            id,
            c -> {
              for (Chat.Item i : c.items) if (number > 0 && i.who == Chat.Who.ASSISTANT && i.lastNumber == number && i.number == from) return; // Again.
              ChatSession.put(c, request, from, number, text, insert, title, more, System.currentTimeMillis());
            });
    return ok;
  }

  /** How far a message is. */
  void sent(String id, String request, Chat.Sent state, String why) {
    run(
        () -> {
          video(request, state);
          Recording r = now;
          if (r != null && r.id.equals(id) && !r.over) r.session.sent(request, state, why);
          else change(id, c -> ChatSession.mark(c, request, state, why));
          if (state == Chat.Sent.FAILED && !seenNow.contains(id)) problem(id, tr("Not sent or not answered"), why);
        });
  }

  /** The recording of the screen that goes along with it: for your Delete or Send again when it failed. */
  private void video(String request, Chat.Sent state) {
    ScreenVideo v = state == Chat.Sent.SENDING ? null : ScreenVideo.sent(app, request);
    if (v == null) return;
    try {
      if (state == Chat.Sent.FAILED) v.back(true);
      else if (v.state() == ScreenVideo.State.SENT) v.there(state == Chat.Sent.ANSWERED);
    } catch (IOException ex) {
      log("chat: how it stands with a screen recording couldn't be noted: " + ex.getMessage());
    }
  }

  /** The window goes away by itself, and a message in it didn't get there: that isn't lost sight of. */
  void leftFailed(String id) {
    HistoryEntry e = DictationService.load(app, id);
    if (e == null) return;
    for (Chat.Item i : chat(e).items)
      if (i.person() && i.sent == Chat.Sent.FAILED) {
        problem(id, tr("Not sent or not answered"), i.why);
        return;
      }
  }

  /** The assistant's connection, for the chat going on: trouble "" while it's there. */
  void connection(int assistant, String trouble) {
    Recording r = now;
    if (r == null || r.session.view().assistant() != assistant || r.away.equals(trouble)) return;
    r.away = trouble.isEmpty() ? "" : tr("No connection to %1$s: %2$s", Assistants.name(app, assistant), trouble);
    changed();
  }

  /** You took an assistant's text (inserted or copied it): it's told. */
  void took(Chat.Item i) {
    if (i == null || i.who != Chat.Who.ASSISTANT || i.number < 0 || i.lastNumber <= 0) return;
    sends.execute(
        () -> {
          Link l = Link.quietly(app, i.number);
          if (l != null) l.client.heard(i.lastNumber);
        });
  }

  /** You saw what assistants put there: the texts, the chat. */
  void seen(String id, boolean texts, boolean talk) {
    Recording r = now;
    if (r != null && r.id.equals(id)) {
      r.session.seen(texts, talk);
      return;
    }
    run(
        () -> {
          Shown s = of(id);
          boolean any = false;
          if (s != null) for (Chat.Item i : s.chat().items) any |= i.fresh && (i.insert ? texts : talk);
          if (any) change(id, c -> c.items.forEach(i -> i.fresh &= !(i.insert ? texts : talk)));
          cancel(id);
        });
  }

  void translateAgain(String id, int item) {
    run(
        () -> {
          Shown s = of(id);
          Chat.Item i = s == null ? null : s.chat().get(item);
          if (i != null) translate(id, i);
        });
  }

  /** Translations that were still on their way when the recording (or the app) ended. */
  private void translateRest(String id) {
    HistoryEntry e = DictationService.load(app, id);
    if (e != null) for (Chat.Item i : chat(e).items) if (i.trWaits) translate(id, i);
  }

  private void translate(String id, Chat.Item i) {
    TalkText.Models models = TalkAccess.models(app, c -> note(id, e -> {
      e.charge(c);
      e.addCost("translateCost", c);
    }));
    change(id, c -> {
      Chat.Item x = same(c, i);
      if (x == null) return;
      x.trFailed = models == null ? tr("no key for translating") : "";
      x.trWaits = models != null;
    });
    if (models == null) return;
    hold(id);
    work.execute(
        () -> {
          String tr = "", why = "";
          try {
            tr = new TalkText(models).translate(i.text, i.lang, i.trLang, List.of());
          } catch (Exception ex) {
            why = DictationService.friendly(ex);
          }
          String got = Words.of(tr).equals(Words.of(i.text)) ? "" : tr, failed = why;
          run(() -> {
            change(id, c -> {
              Chat.Item x = same(c, i);
              if (x == null) return;
              x.trWaits = false;
              if (failed.isEmpty()) x.tr = got;
              x.trFailed = failed;
            });
            release(id);
          });
        });
  }

  /** The same bubble in another copy of the chat, whose IDs may differ. */
  private static Chat.Item same(Chat c, Chat.Item i) {
    for (Chat.Item x : c.items) if (x.who == i.who && x.at == i.at && x.from == i.from && x.part == i.part && x.text.equals(i.text)) return x;
    return null;
  }

  /** You changed a bubble's words. */
  /** Puts a text into the text's own place: from a bubble, or changed by you. What was there stays as another version. */
  void text(String id, int from, String title, String text, int over) {
    run(() -> edited(id, change(id, c -> c.text(from, title, text, over, System.currentTimeMillis()))));
  }

  void edit(String id, int item, String text) {
    run(() -> edited(id, change(id, c -> {
      Chat.Item i = c.get(item);
      if (i != null) i.text = text;
    })));
  }

  private void edited(String id, boolean saved) {
    if (!saved) problem(id, tr("Not saved"), tr("Your change couldn't be saved. Is the phone's storage full?"));
  }

  /** The microphone gives nothing, and that lasts: said aside from the window too. */
  void deaf(Recording r) {
    problem(r.id, tr("No sound from the microphone"), r.warning);
  }

  void hears(Recording r) {
    cancel(r.id);
  }

  // ------------------------------------------------------------------ changing a kept chat

  private boolean change(String id, Consumer<Chat> what) {
    return change(id, e -> {}, what);
  }

  /** On the chats' thread; the one going on is changed in its session. */
  private boolean change(String id, DictationService.Change note, Consumer<Chat> what) {
    Recording r = now;
    if (r != null && r.id.equals(id) && !r.over) {
      r.session.change(what);
      return true;
    }
    if (unsaved.containsKey(id)) {
      saveAgain(id);
      End end = unsaved.get(id);
      if (end != null) { // It's in what will be saved.
        end.r.session.change(what);
        changed();
        return true;
      }
    }
    try {
      DictationService.update(
          app,
          id,
          e -> {
            Chat c = chat(e);
            what.accept(c);
            put(e, c);
            note.apply(e);
          });
      changed();
      return true;
    } catch (Exception ex) {
      log("chat: a change couldn't be saved: " + ex.getMessage());
      return false;
    }
  }

  private void hold(String id) {
    busy.add(id);
    changed();
  }

  private void release(String id) {
    busy.remove(id);
    changed();
  }

  // ------------------------------------------------------------------ stretches that aren't written down

  /** A stretch of a recording's sound, by the accurate model. "" when it's only silence. */
  private String transcribe(File pcm, long from, long to, OpenRouter.Control control, Consumer<BigDecimal> cost, String soniox) throws Exception {
    Profile profile = new Profile(prefs);
    return transcribe(pcm, from, to, control, cost, profile.fixedModel(), profile.hintWords(), soniox);
  }

  /** soniox: the recording on which it's noted when the user's own key for Soniox does what OpenRouter can't (SonioxFile); "": it doesn't. */
  private String transcribe(File pcm, long from, long to, OpenRouter.Control control, Consumer<BigDecimal> cost, String model, List<String> hints, String soniox)
      throws Exception {
    File part = File.createTempFile("part", ".pcm", app.getCacheDir());
    try {
      try (RandomAccessFile in = new RandomAccessFile(pcm, "r"); FileOutputStream out = new FileOutputStream(part)) {
        long at = from * LiveSpeech.BYTES_PER_MS, end = Math.min(in.length() & ~1L, to * LiveSpeech.BYTES_PER_MS);
        in.seek(at);
        byte[] b = new byte[64 * 1024];
        while (at < end) {
          int n = in.read(b, 0, (int) Math.min(b.length, end - at));
          if (n <= 0) break;
          out.write(b, 0, n);
          at += n;
        }
      }
      if (part.length() < AudioFiles.BYTES_PER_SECOND / 5 || AudioFiles.silent(part)) return "";
      OpenRouter openRouter = new OpenRouter(app);
      StringBuilder text = new StringBuilder();
      for (long at = 0; at < (part.length() & ~1L); ) {
        AudioFiles.Chunk chunk = AudioFiles.readChunk(part, at);
        OpenRouter.Result r;
        long began = System.currentTimeMillis();
        try {
          r = openRouter.transcribe(chunk.wav(), model, hints, control);
        } catch (Exception ex) {
          if (soniox.isEmpty() || ex instanceof OpenRouter.Cancelled || control.cancelled() || !SonioxFile.ready(app)) throw ex;
          log("chat: OpenRouter couldn't write a part down, now with Soniox: " + ex.getMessage());
          String why = DictationService.withDetail(DictationService.friendly(ex), ex);
          long then = System.currentTimeMillis();
          try {
            r = SonioxFile.transcribe(app, chunk.wav(), hints, control);
          } catch (Exception no) {
            if (no instanceof OpenRouter.Cancelled) throw no;
            throw new IOException(SonioxFile.both(why, no), ex);
          }
          // It says which service had the sound, and what that cost.
          BigDecimal paid = r.cost();
          note(soniox, e -> {
            NoteFlow.log(e.json, began, "speech", model + " · a stretch", then - began, why);
            NoteFlow.log(e.json, then, "speech", SonioxFile.MODEL + " · a stretch", System.currentTimeMillis() - then, null);
            e.json.put("fallbackUsed", SonioxFile.MODEL);
            e.addCost("sonioxCost", paid);
          });
        }
        cost.accept(r.cost());
        if (!r.text().isBlank()) text.append(text.length() == 0 ? "" : " ").append(r.text().trim());
        at = chunk.nextOffset();
      }
      return text.toString();
    } finally {
      //noinspection ResultOfMethodCallIgnored
      part.delete();
    }
  }

  /** Writes down what no live service heard; what fails stays marked, with a retry. */
  void fill(String id) {
    run(
        () -> {
          Recording r = now;
          if (r != null && r.id.equals(id) || DictationService.transcribing(id)) return;
          HistoryEntry e = DictationService.load(app, id);
          if (e == null || e.json.optString("status").equals("pending") || e.json.optString("status").equals("recording")) return;
          Chat chat = chat(e);
          boolean any = false;
          for (Chat.Item g : chat.items) {
            if (g.who != Chat.Who.GAP) continue;
            any = true;
            File pcm = file(id, g.part);
            if (!pcm.exists()) continue;
            String key = key(id, g);
            synchronized (filling) {
              if (!filling.add(key)) continue;
            }
            hold(id);
            long from = g.from, to = g.to, began = System.nanoTime();
            int part = g.part;
            work.execute(
                () -> {
                  String text = null, why = "";
                  try {
                    text = transcribe(pcm, from, to, new OpenRouter.Control(60_000), c -> cost(id, c), id);
                  } catch (Exception ex) {
                    why = DictationService.withDetail(DictationService.friendly(ex), ex);
                  }
                  String got = text, failed = why;
                  run(
                      () -> {
                        change(id, c -> {
                          for (Chat.Item i : new ArrayList<>(c.items)) {
                            if (i.who != Chat.Who.GAP || i.part != part || i.from != from || i.to != to) continue;
                            if (got == null) {
                              i.why = failed;
                              if (!i.request.isEmpty() && i.sent == Chat.Sent.SENDING) ChatSession.mark(c, i.request, Chat.Sent.SENDING, failed); // It waits for this.
                            }
                            else if (got.isBlank()) c.items.remove(i);
                            else {
                              i.who = Chat.Who.ME;
                              i.text = got;
                              i.why = "";
                            }
                          }
                        });
                        synchronized (filling) {
                          filling.remove(key);
                        }
                        release(id);
                        settleSound(id);
                        ask(id);
                        // The network changed while this was still trying over the old one.
                        if (got == null && networkAt - began > 0) fill(id);
                        else if (got == null) fillLater(id);
                        else fillTries.remove(id);
                      });
                });
          }
          if (!any) settleSound(id);
        });
  }

  /** How often stretches of a recording failed since the app's start, and those that are looked at again. On the chats' thread. */
  private final java.util.Map<String, Integer> fillTries = new java.util.HashMap<>();
  private final Set<String> fillWaits = new HashSet<>();

  /** What failed is tried again by itself, later each time, also when the network stays the same. */
  private void fillLater(String id) {
    if (!fillWaits.add(id)) return;
    later(NoteFlow.againMs(fillTries.merge(id, 1, Integer::sum)), () -> {
      fillWaits.remove(id);
      fill(id);
    });
  }

  private static String key(String id, Chat.Item g) {
    return id + "/" + g.part + "/" + g.from + "-" + g.to;
  }

  boolean filling(String id, Chat.Item g) {
    synchronized (filling) {
      return filling.contains(key(id, g));
    }
  }

  /** The recording's own file goes once everything in it is written down. */
  private void settleSound(String id) {
    HistoryEntry e = DictationService.load(app, id);
    if (e == null && !gone(id) || e != null && (e.json.optString("status").equals("recording") || e.json.optString("status").equals("pending"))) return; // The sound is all there is of it.
    Chat c = e == null ? new Chat() : chat(e);
    Recording r = now;
    for (File f : files(app)) {
      if (!f.getName().startsWith(id + ".") || r != null && r.pcm.equals(f)) continue;
      boolean needed = false;
      for (Chat.Item i : c.items) needed |= (i.who == Chat.Who.GAP || i.job) && f.getName().equals(id + "." + i.part + ".pcm");
      //noinspection ResultOfMethodCallIgnored
      if (!needed) f.delete();
    }
  }

  /** When a recording that couldn't be written down is looked at again. On the chats' thread. */
  private java.util.concurrent.ScheduledFuture<?> again;

  /** The last try by itself of each recording since the app's start, and how many it had: also when its note can't be saved (a full disk). */
  private record Tried(long at, int tries) {}

  private final java.util.Map<String, Tried> tried = new java.util.HashMap<>();

  /**
   * Recordings that couldn't be written down are tried again by themselves, one after the other, the
   * newest first: when it's time (NoteFlow.againAt), which is looked at from the app's start on, and
   * at once when the network changed since the last try. Only written down: what is old goes to no assistant by itself.
   * Not while something is being recorded, and not without a network. notBefore: ms from now.
   */
  void writeAgain(long notBefore) {
    run(
        () -> {
          if (again != null) again.cancel(false);
          again = null;
          if (notBefore > 0) {
            lookAgain(notBefore);
            return;
          }
          if (!DictationService.JOBS.isEmpty()) return; // Its end comes here.
          long at = System.currentTimeMillis(), next = Long.MAX_VALUE;
          for (String id : DictationService.unfinished(app)) {
            HistoryEntry e = DictationService.load(app, id);
            long due = e == null ? -1 : NoteFlow.againAt(e.json);
            if (due < 0) continue;
            long last = e.json.optLong("speechLastTry");
            Tried t = tried.get(id);
            if (t != null && t.at > last) due = (last = t.at) + NoteFlow.againMs(t.tries); // How it went couldn't be saved.
            networkSince = Math.min(networkSince, at); // Once for each change, also with the clock set back since.
            // The network is another one, or the clock was set back. Not what the app was stopped in: it may be why.
            if (last > at || last < networkSince && !e.json.optBoolean("speechCut")) due = at;
            long wait = due - at;
            if (wait > 0) {
              next = Math.min(next, wait);
              continue;
            }
            if (now != null) {
              next = Math.min(next, 60_000);
              break;
            }
            if (NetState.describe(app).equals("offline") || !OpenRouter.ready(app)) return; // The network's return comes here, and the next start.
            tried.put(id, new Tried(at, Math.max(t == null ? 0 : t.tries, e.json.optInt("speechTries")) + 1));
            try {
              DictationService.write(app, id, true);
            } catch (RuntimeException ex) {
              if (t == null) tried.remove(id); // That was no try.
              else tried.put(id, t);
              log("chat: a recording isn't tried again now: " + ex.getMessage()); // Android lets no service start from the background.
              lookAgain(15 * 60_000);
            }
            return;
          }
          if (next < Long.MAX_VALUE) lookAgain(next);
        });
  }

  /** The app is opened: what Android didn't let begin in the background goes on now. */
  void opened() {
    writeAgain(0);
  }

  private void lookAgain(long ms) {
    again = line.schedule(() -> guarded(() -> writeAgain(0)), ms, TimeUnit.MILLISECONDS);
  }

  private void fillAll() {
    writeAgain(0);
    Set<String> ids = new HashSet<>();
    for (File f : files(app)) ids.add(f.getName().substring(0, Math.max(0, f.getName().indexOf('.'))));
    for (String id : ids) fill(id);
  }

  /** The more accurate pass once more: its sound is in the archive. */
  void finalAgain(String id) {
    finalAgain(id, "");
  }

  /** One recording of yours, and nothing of it went anywhere: it can be written down as a whole again. */
  boolean redoable(String id) {
    HistoryEntry e = DictationService.load(app, id);
    if (e == null || now != null && now.id.equals(id) || e.json.optInt("parts", 1) > 1) return false;
    for (Chat.Item i : chat(e).items) if (!i.video.isEmpty() || !i.sound && (i.who != Chat.Who.ME || !i.request.isEmpty() || !i.tr.isEmpty())) return false;
    return true;
  }

  /** The same with another model. */
  void redo(String id, String model) {
    finalAgain(id, model);
  }

  private void finalAgain(String id, String model) {
    run(
        () -> {
          try {
            HistoryEntry e = DictationService.load(app, id);
            if (e == null) return;
            if (DictationService.recording(app, id).exists()) {
              if (e.json.optString("status").equals("no speech")) // Its sound had no room among the kept ones.
                DictationService.update(app, id, x -> {
                  x.json.put("status", "pending").put("offset", 0);
                  if (!model.isEmpty()) x.json.put("model", model);
                });
              DictationService.write(app, id);
              return;
            }
            File kept = new AudioArchive(app).get(id);
            if (kept == null) throw new IOException(tr("Audio has expired or was deleted. Text is still saved."));
            DictationService.recordings(app).mkdirs();
            java.nio.file.Files.copy(kept.toPath(), DictationService.recording(app, id).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            change(
                id,
                x -> {
                  x.json.put("status", "pending").put("text", "").put("offset", 0);
                  if (!model.isEmpty()) x.json.put("model", model);
                  x.json.remove("finalFailed");
                },
                c -> {
                  for (Chat.Item i : c.items) if (i.who == Chat.Who.ME && !i.sound) i.job = true;
                });
            DictationService.write(app, id);
          } catch (Exception ex) {
            note(id, x -> x.json.put("finalFailed", DictationService.friendly(ex)));
            changed();
          }
        });
  }

  // ------------------------------------------------------------------ the app's start

  /** A recording the app was closed in is there with what was said; nothing of it goes anywhere by itself. */
  void recover() {
    run(
        () -> {
          List<ScreenVideo> cut = ScreenVideo.settle(app); // First: what was said during them stays with them.
          for (File f : files(app)) recoverFile(f);
          for (ScreenVideo v : cut) screenWaits(v);
          keepSilent();
          writeOn();
          settleMessages();
          fillAll();
          ScreenVideo.strays(app, v -> {
            Shown s = of(v.chat());
            if (s != null) for (Chat.Item i : s.chat().items) if (i.person() && i.request.equals(v.request())) return i.sent;
            return null;
          });
        });
  }

  /** Recordings without words whose sound had no room among the kept ones. */
  private void keepSilent() {
    for (String id : DictationService.unfinished(app)) {
      HistoryEntry e = DictationService.load(app, id);
      if (e == null || !e.json.optString("status").equals("no speech")) continue;
      File sound = DictationService.recording(app, id);
      try {
        if (new AudioArchive(app).retain(e.recordingId(), sound)) java.nio.file.Files.deleteIfExists(sound.toPath());
      } catch (IOException ex) {
        log("chat: a sound isn't among the kept ones yet: " + ex.getMessage());
      }
    }
  }

  /** On the chats' thread. f: the sound of a recording that may never have come to its end. */
  private void recoverFile(File f) {
    java.util.regex.Matcher name = java.util.regex.Pattern.compile("(.+)\\.(\\d+)\\.pcm").matcher(f.getName());
    if (!name.matches()) return;
    String id = name.group(1);
    Recording r = now;
    if (r != null && r.id.equals(id) || unsaved.containsKey(id) || !f.exists()) return;
    HistoryEntry e = DictationService.load(app, id);
    if (e == null) {
      if (gone(id))
        //noinspection ResultOfMethodCallIgnored
        f.delete(); // Its chat was deleted.
      return;
    }
    int part = Math.max(0, e.json.optInt("parts", 1) - 1);
    if (Integer.parseInt(name.group(2)) != part) return; // Of an earlier part: a stretch of it still waits.
    String status = e.json.optString("status");
    if (status.equals("pending") && part == 0 && !DictationService.transcribing(id) && !DictationService.recording(app, id).exists())
      try {
        toWriteDown(id, f); // The app was closed just before.
      } catch (IOException ex) {
        log("chat: the sound couldn't be moved: " + ex.getMessage());
        if (told.add(id)) problem(id, tr("Not saved"), stillKept(tr("The sound can't be kept: %1$s", String.valueOf(ex.getMessage()))));
        later(id);
      }
    if (!status.equals("recording")) return;
    long length = f.length() / LiveSpeech.BYTES_PER_MS, closed = f.lastModified();
    boolean saved =
        change(
            id,
            x -> {
              x.json.put("status", "complete").put("interrupted", true).put("endedAt", closed).put("duration", Math.max(x.duration(), length / 1000.0));
              NoteFlow.event(x.json, System.currentTimeMillis(), "the app was closed while it was recorded");
            },
            c -> {
              long heard = 0;
              for (Chat.Item i : c.items) {
                if (i.part == part) heard = Math.max(heard, i.to);
                i.open = false;
              }
              if (length - heard < 400) return;
              java.util.TreeSet<Long> cuts = ScreenVideo.cuts(app, id, part, heard, length);
              for (long from : cuts) {
                Long to = cuts.higher(from);
                if (to == null) break;
                Chat.Item g = new Chat.Item();
                g.who = Chat.Who.GAP;
                g.at = closed;
                g.part = part;
                g.from = from;
                g.to = to;
                g.video = ScreenVideo.during(app, id, part, from, to);
                g.kept = !g.video.isEmpty();
                c.add(g);
              }
            });
    if (!saved) {
      if (told.add(id)) problem(id, tr("Not saved"), stillKept(tr("What was recorded when the app was closed isn't saved yet.")));
      later(id);
      return;
    }
    keepSound(id, part, f); // Only now: a later part is put behind the others, and that once.
    problem(id, tr("A recording ended by itself"), tr("Android closed the app around %1$s. What was said until then is kept.", Words.clockTime(closed)));
  }

  /** Recordings the app was closed in while their final text was being made: it goes on, or says that it waits for you. */
  private void writeOn() {
    for (String id : DictationService.markOrphans(app)) {
      HistoryEntry e = DictationService.load(app, id);
      if (e == null) continue;
      try {
        if (e.json.optBoolean("interrupted") || System.currentTimeMillis() - NoteFlow.recordedAt(e.json) > NoteFlow.AUTO_MS) throw new IllegalStateException("too old to go on by itself");
        DictationService.write(app, id);
      } catch (RuntimeException ex) {
        log("chat: a recording whose writing down was cut off waits: " + ex.getMessage());
        problem(id, tr("Not written down yet."), tr("The app was closed before it was done."));
      }
    }
    changed();
  }

  /** What says it's on its way though nothing sends it any more (the app was closed): it's in your hands. */
  private void settleMessages() {
    for (HistoryEntry e : Outbox.recent(app)) {
      if (!e.json.has("chat")) continue;
      if (now == null || !now.id.equals(e.id())) translateRest(e.id());
      String status = e.json.optString("status");
      if (status.equals("recording")) {
        saveAgain(e.id());
        continue;
      }
      // Written down, and the app was closed before its chat had it.
      boolean job = false;
      Chat of = chat(e);
      for (Chat.Item i : of.items) job |= i.job;
      if (status.equals("complete") && e.json.has("raw") && !e.text().isBlank() && (job || !of.anyWords()) || status.equals("no speech") && job) {
        written(e.id(), null);
      } else if (!status.equals("pending") && !status.equals("needs attention")) ask(e.id());
      // Those that wait for their words go, or say that they didn't. The others beside them: nobody is at them any more.
      Set<String> waiting = new HashSet<>();
      for (JSONObject a : asks(e.json)) waiting.add(a.optString("request"));
      Set<String> lost = new HashSet<>();
      for (Chat.Item i : chat(e).items) {
        if (!i.person() || i.sent != Chat.Sent.SENDING || waiting.contains(i.request)) continue;
        Link l = i.handedTo >= 0 ? Link.quietly(app, i.handedTo) : null;
        if (l == null || !l.client.has(i.request)) lost.add(i.request);
      }
      for (String request : lost) sent(e.id(), request, Chat.Sent.FAILED, tr("The app was closed before it was done."));
    }
  }

  // ------------------------------------------------------------------ deleting

  void delete(String id) throws Exception {
    Recording r = now;
    if (r != null && r.id.equals(id)) throw new IOException(tr("It's being recorded. Stop it first."));
    if (DictationService.transcribing(id)) DictationService.discard(app, id);
    synchronized (DictationService.NOTES) {
      try (HistoryStore h = new HistoryStore(app)) {
        h.delete(id);
      }
    }
    new AudioArchive(app).delete(id);
    //noinspection ResultOfMethodCallIgnored
    DictationService.recording(app, id).delete();
    new Attachments(app).deleteNote(id);
    ScreenVideo.deleteChat(app, id);
    for (File f : files(app)) if (f.getName().startsWith(id + ".")) java.nio.file.Files.deleteIfExists(f.toPath());
    unsaved.remove(id);
    unwritten.remove(id);
    cancel(id);
    Problems.clear(app, id);
    if (shown.equals(id)) shown = "";
    changed();
  }

  static void deleteAll(Context c) {
    for (File f : files(c))
      //noinspection ResultOfMethodCallIgnored
      f.delete();
    ScreenVideo.deleteAll(c);
    get(c).unsaved.clear();
    get(c).shown = "";
  }

  // ------------------------------------------------------------------ notifications


  private static int number(String id) {
    return 0x20000000 + (id.hashCode() & 0xfffffff);
  }

  private void cancel(String id) {
    try {
      app.getSystemService(NotificationManager.class).cancel(number(id));
    } catch (RuntimeException ignored) {
      /* Nothing to take back. */
    }
  }

  /** What went wrong, for whoever isn't looking at it. An answer isn't told (docs/PRINCIPLES.md, 16): it's in the chat. */
  private void problem(String id, String title, String text) {
    try {
      NotificationManager m = app.getSystemService(NotificationManager.class);
      Problems.channel(app);
      Intent open = ChatActivity.open(app, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      m.notify(
          number(id),
          new android.app.Notification.Builder(app, Problems.CHANNEL)
              .setSmallIcon(R.drawable.ic_mic)
              .setContentTitle(title)
              .setContentText(text)
              .setStyle(new android.app.Notification.BigTextStyle().bigText(text.length() > 400 ? text.substring(0, 400) + "…" : text))
              .setContentIntent(PendingIntent.getActivity(app, number(id), open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
              .setAutoCancel(true)
              .build());
    } catch (RuntimeException ex) {
      log("chat: Android didn't show a notification: " + ex.getMessage());
    }
  }
}
