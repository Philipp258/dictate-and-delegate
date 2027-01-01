package app.driftdictation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * A recording while it goes on, as a chat: what the live service hears becomes bubbles, what you
 * switch on (translation, an assistant, reading aloud, sending by itself) works on them. The rules:
 * only you end your turn or the recording; reading aloud never interrupts anyone, a voice pauses it
 * and two words of anyone stop it; what wasn't heard is told to the assistant and never played later; sound that got
 * to no live service is marked and written down afterwards. No Android, no network and no clock in
 * here (Parts). Everything runs on one thread (Parts.run); view() is safe from anywhere.
 */
final class ChatSession implements SpeechLine.Events {
  /** What the live service is asked for: a translation into a language ("" none), and of that into another ("" none); voices: other people are to be expected (the phone's sound). */
  record Want(String into, String theirs, boolean voices) {
    Want(String into, String theirs) {
      this(into, theirs, false);
    }
  }

  /** Something handed to an assistant. auto: it went by itself, by the clock. missed: what of its answers wasn't heard. */
  record Turn(String request, int assistant, String text, boolean several, boolean auto, boolean aloud, long at, List<Missed> missed, String video) {}

  /** from: whose answer; upTo: the words that were heard, "" none. */
  record Missed(int from, long number, String upTo) {}

  /** A part of an answer to read aloud. */
  record Piece(int item, String request, int from, long number, String text, long since) {}

  interface Parts {
    long now();

    /** On the session's one thread, in order. */
    void run(Runnable r);

    void later(long ms, Runnable r);

    /** The chosen live service can't tell voices apart, so another one writes when other voices are expected (Want.voices). */
    boolean voicesElsewhere();

    Hearing hearing(SpeechLine.Events events, java.util.function.Supplier<Want> want);

    /** Writes a stretch of the sound down with the accurate model, at most maxMs; null when that isn't possible (now). */
    void writeDown(long from, long to, long maxMs, Consumer<String> then);

    /** then: the translation, or null and why. */
    void translate(String text, String from, String to, List<String> before, BiConsumer<String, String> then);

    /** Writes the end of the sound down with an ear for the send word. then: the text, or null and why; held instead: OpenRouter has the credit set aside for another request, so it can be asked again in a moment. */
    void listen(long from, long to, BiConsumer<String, String> then, Consumer<String> held);

    /** Was the send word after this meant to send? then: the verdict, or null and why there is none. */
    void judge(String before, String word, BiConsumer<Jev.Verdict, String> then);

    void hand(Turn t);

    /** You sent it, and there are no words. */
    default void noWords() {}

    /** These come next: their sound can be fetched while another one is read. */
    default void soon(List<Piece> next) {}

    /** ended: how many of its characters were heard, -1 all of them. */
    void speak(Piece p, Consumer<Integer> ended);

    void stopSpeaking();

    /** Silent, but it can go on from there. False: this voice can't, and reads on. */
    boolean pauseSpeaking();

    void resumeSpeaking();

    /** What is read is quieter, or as loud as usual again. */
    void softer(boolean on);

    /** Its answer was read aloud to the end. */
    void heard(int from, long number);

    /** A sound says it, as you may not be looking. */
    void tone(Tone which);

    /** content: the chat itself changed, it's to be saved. */
    void changed(boolean content);

    /** It's over: everything that could be written down live is. */
    void over();

    void log(String line);
  }

  enum Phase {
    RECORDING,
    ENDING,
    OVER
  }

  /** Words still being recognised. on: the bubble they go on in, 0 for one of their own. */
  record Live(Chat.Who who, int number, String text, String lang, String tr, int on) {}

  /** What the window shows; its chat is a copy. into: your language while it's translated, theirs: the other one, "" until it was heard. */
  record View(
      Phase phase,
      SpeechLine.State line,
      String code,
      String detail,
      Chat chat,
      Live live,
      int assistant,
      boolean aloud,
      int every,
      String into,
      String theirs,
      boolean speaking,
      boolean sending,
      String notice) {
    /** The same, showing this instead. */
    View with(Chat c, Live l) {
      return new View(phase, line, code, detail, c, l, assistant, aloud, every, into, theirs, speaking, sending, notice);
    }
  }

  // Lowered by tests.
  static long SEND_QUIET_MS = 1500, REPEATED_QUIET_MS = 700, FINISH_MS = 1500, QUIET_MS = 1100, NOISE_MS = 3000, WAIT_FOR_QUIET_MS = 30_000, END_MS = 6000;
  /** So much voice over what is read makes it quieter, and so much pauses it. */
  static final long SOFTER_MS = 200, PAUSE_MS = 500;
  /** After so long without one a voice counts anew: between syllables and words there is none. */
  private static final long GAP_MS = 300;
  /** Without a voice for so long it is as loud as usual again. */
  private static final long LOUD_AGAIN_MS = 700;
  /** A sound that brings no words holds it no longer than this, while there's a connection. Words can take 12 s to come when the live service is slow. */
  static final long PAUSED_MS = 20_000;
  /** The microphone may hear a tone: for so long nothing counts as somebody speaking. */
  static final long TONE_MS = 300;
  /** In a call a sound says that what you say isn't being written down, once it has been so for this long: shorter breaks are caught up before you notice. */
  static final long BROKEN_MS = 3000;
  /** It is written down again once words come, or the connection has held for this long: longer than a dead one takes to be noticed (SpeechLine.DEAD_MS). */
  static final long WORKS_MS = 6000;
  /** The second listen for the send word: this much sound up to the last voice, and this much after it. */
  static final long LISTEN_MS = 5000, LISTEN_AFTER_MS = 500, WORDS_AFTER_MS = 3000;
  /** OpenRouter refuses it while the credit is set aside for a request that runs or has just ended (the live text's own, when that is written at pauses): asked again after these. */
  static final long[] HELD_AGAIN_MS = {700, 1500, 2500};
  /** So long the words said before a recording of the screen may take to come. */
  private static final long BEFORE_SCREEN_MS = 4000;
  /** When a recording of the screen began while words said before it were still on their way, 0: none are. */
  private long beforeScreen;
  /** The words for a voice are there by then, also when it goes on without a pause (Pieces: cut after 12 s). */
  static final long TALKED_ON_MS = 20_000;
  /** Voices in the room or a noise put it off no longer than this after your last word. */
  static final long NOISE_HOLDS_MS = 5000;
  /** For so long after a break the words may still be from before it. */
  static final long HEARD_AGAIN_MS = 15_000;
  /** A bubble goes on while the same person speaks: until this pause, or this many characters. */
  static final long SAME_BUBBLE_MS = 8000;
  static final int BUBBLE_CHARS = 600, TRANSLATED_CHARS = 160;

  private final Parts parts;
  private final String mine, id;
  /** Which recording of the chat this is: 0, and one more each time you went on. */
  private final int part;
  private final List<String> sendWords;
  private final Hearing hearing;
  private final Chat chat;
  /** Messages sent with the send word that haven't reached the assistant's side yet, as far as is known. */
  private final java.util.Set<String> byWord = new java.util.HashSet<>();
  private volatile long toneUntil;
  /** Since when what you say isn't being written down, and since when there is a connection: 0 not so. */
  private long brokenSince, openSince;
  /** A sound has said that it's broken; and it's being looked at whether it still is. */
  private boolean brokenSaid, watching;

  private Phase phase = Phase.RECORDING;
  private String code = "", detail = "", notice = "";
  private Live live;
  /** The same words, as they stand on the screen (calmed). */
  private Live calm;
  /** Whom the service takes for the speaker now, when the screen still says another; and since how many words. */
  private Live mind;
  private int mindAt;
  private volatile Want want;
  private int assistant = Chat.NOBODY;
  private boolean aloud;
  private int every;
  private String theirs = "";
  /** The last other language heard and how often in a row, before it counts. */
  private String heardLang = "";
  private int heardTimes;
  private long lastWordAt, lastLineAt, lastHandAt;
  /** Since when there has been sound without a pause, and when the last of it was: words, or only noise. */
  private volatile long soundSince, lastVoiceAt;
  /** The last sound while something was read: only words count then. */
  private volatile long soundOver;

  /** A voice going on: its last sound, how much of it there was, and whether it began while something was read and wasn't acted on yet (on). Set on the microphone's thread. */
  private static final class Run {
    volatile long at;
    long ms;
    boolean on;
  }

  /** Any voice, and one close by. */
  private final Run voiceRun = new Run(), nearRun = new Run();

  /** Counts what is said, so a check knows whether it's still about the end. */
  private int version;
  private int turns;
  private boolean sendAsked, sendAuto, sendWord;
  private String insteadOfIt = "";
  /** How much sound there was when something was last handed over. */
  private long handedMs;
  private String handedText = "";
  /** When the connection last came back. */
  private long backAt;
  /** Whether the live service says when its words were said. */
  private boolean timed = true;
  private long sendAskedAt;
  /** What was said up to here belongs to it, ms. */
  private long sendUpTo;
  private String newest = "";
  private final Map<String, Integer> people = new HashMap<>();
  private String myVoice = "";
  private int others = 1;
  private volatile boolean phoneOn;
  private final java.util.BitSet phoneSound = new java.util.BitSet();
  private volatile long heardMs;

  private final java.util.ArrayDeque<Piece> toSpeak = new java.util.ArrayDeque<>();
  private volatile Piece speaking;
  /** What is read, or was last, stopped because you went on talking. */
  private boolean talkedOver;
  /** What is read waits: somebody seems to speak, and words may come of it. pausedItem: an answer is paused only once, so noise can't chop it up. */
  private boolean paused;
  private long pausedAt;
  private int pausedItem;
  /** What is read is quieter: a voice has begun over it. */
  private volatile boolean soft;
  private String justRead = "";
  private long readUntil;
  /** When a part was last read to its end: only from then on the next one waits. */
  private long readAt;
  private final List<Missed> missed = new ArrayList<>();
  /** The parts of answers that are in: each assistant counts its own. */
  private final Set<String> numbers = new HashSet<>();
  private boolean ticking, ended;
  private volatile View view;

  /** A recording of the screen while this goes on: where it began and ended (MAX: it goes on) in the sound, ms. */
  private static final class Screen {
    final String id;
    final long from;
    long to = Long.MAX_VALUE;

    Screen(String id, long from) {
      this.id = id;
      this.from = from;
    }
  }

  private final List<Screen> screens = new ArrayList<>();
  /** Its Send was tapped: it goes with what is handed over next. */
  private record Sending(String id, long ms, String label) {}

  private volatile Sending sending;

  /** mine: your language's code. chat: what was said before in it, when you go on. */
  ChatSession(String id, int part, String mine, List<String> sendWords, boolean translate, Chat chat, Parts parts) {
    this.id = id;
    this.part = part;
    this.mine = mine;
    this.sendWords = sendWords;
    this.chat = chat;
    this.parts = parts;
    want = new Want(translate ? mine : "", "");
    for (Chat.Item i : chat.items) if (i.who == Chat.Who.OTHER) others = Math.max(others, i.number);
    for (Chat.Item i : chat.items) if (!i.request.isEmpty()) turns++;
    lastHandAt = lastVoiceAt = parts.now();
    view = make();
    hearing = parts.hearing(this, () -> new Want(want.into(), want.theirs(), phoneOn));
  }

  View view() {
    return view;
  }

  void start() {
    hearing.start();
  }

  private void changed(boolean content) {
    view = make();
    parts.changed(content);
  }

  private View make() {
    return new View(phase, hearing == null ? SpeechLine.State.CONNECTING : hearing.state(), code, detail, chat.copy(), live == null ? null : calm, assistant, aloud, every, want.into(), otherSoFar(), speaking != null, sendAsked, notice);
  }

  // ------------------------------------------------------------------ what you do

  /** From the microphone's thread. voice: someone speaks; near: and loud enough to be close by; perhaps: someone may (VoiceNet); phone: the phone itself is playing. */
  void audio(byte[] pcm, int length, boolean voice, boolean near, boolean perhaps, boolean phone) {
    hearing.audio(pcm, length, perhaps);
    long ms = length / LiveSpeech.BYTES_PER_MS, at = heardMs += ms;
    if (phone)
      synchronized (phoneSound) {
        phoneSound.set((int) (at / 100));
      }
    long now = parts.now();
    if (soft && !paused && now - nearRun.at >= LOUD_AGAIN_MS) parts.run(() -> softer(false));
    if (!voice || now < toneUntil) return;
    long over = count(voiceRun, now, ms), close = near ? count(nearRun, now, ms) : 0;
    if (speaking != null) {
      soundOver = now;
      if (over >= PAUSE_MS) {
        voiceRun.on = false;
        parts.run(hearing::hurry);
      }
      if (close >= PAUSE_MS) {
        nearRun.on = false;
        parts.run(this::pause);
      } else if (close >= SOFTER_MS && !soft) parts.run(() -> softer(true));
      return;
    }
    if (now - lastVoiceAt > 700) soundSince = now;
    lastVoiceAt = now;
  }

  /** ms of voice in this run, which a gap ends; 0 when it began before something was read, or was acted on already. */
  private long count(Run run, long now, long ms) {
    if (now - run.at > GAP_MS) {
      run.ms = 0;
      run.on = speaking != null;
    }
    run.at = now;
    run.ms += ms;
    return run.on ? run.ms : 0;
  }

  /** The phone's sound is heard too, from now on, or no more. */
  void phone(boolean on) {
    parts.run(
        () -> {
          if (phoneOn == on) return;
          phoneOn = on;
          if (phase == Phase.RECORDING && want.into().isEmpty() && parts.voicesElsewhere()) hearing.renew();
        });
  }

  void translate(boolean on) {
    parts.run(
        () -> {
          if (phase != Phase.RECORDING || on != want.into().isEmpty()) return;
          want = new Want(on ? mine : "", on ? theirs : "");
          hearing.renew();
          changed(false);
        });
  }

  /** NOBODY lets it go. */
  void choose(int which) {
    parts.run(
        () -> {
          if (phase != Phase.RECORDING || assistant == which) return;
          assistant = which;
          notice = "";
          if (which == Chat.NOBODY) {
            sendAsked = false;
            sending = null;
            every = 0;
            quiet("");
          }
          lastHandAt = parts.now();
          changed(true);
          check();
        });
  }

  void aloud(boolean on) {
    parts.run(
        () -> {
          aloud = on;
          if (!on) quiet("");
          changed(true);
        });
  }

  /** Sends by itself every so many seconds; 0: only on Send. */
  void every(int seconds) {
    parts.run(
        () -> {
          every = seconds;
          lastHandAt = parts.now();
          changed(true);
          tick();
        });
  }

  void send() {
    parts.run(() -> ask(false, false, ""));
  }

  // While the screen is recorded, what you say is kept back with it: nothing but its own Send takes it along.

  /** The screen is recorded from here on (ms of the sound). */
  void screen(String id, long from) {
    parts.run(
        () -> {
          screens.add(new Screen(id, from));
          if (phase == Phase.RECORDING && (live != null || lastVoiceAt > lastLineAt)) beforeScreen = parts.now();
          if (hearing.state() == SpeechLine.State.OPEN) hearing.finish(); // What was said before is a line of its own.
          changed(false);
        });
  }

  /** It's over, here. */
  void screenOver(String id, long to) {
    parts.run(
        () -> {
          for (Screen s : screens) {
            if (!s.id.equals(id) || s.to != Long.MAX_VALUE) continue;
            s.to = to;
            if (phase == Phase.RECORDING && hearing.state() == SpeechLine.State.OPEN) hearing.finish();
          }
          changed(false);
        });
  }

  /** It came to nothing: what was said meanwhile is as everything else. */
  void noScreen(String id) {
    parts.run(
        () -> {
          screens.removeIf(s -> s.id.equals(id));
          for (Chat.Item i : chat.items)
            if (i.video.equals(id)) {
              i.video = "";
              i.kept = false;
            }
          changed(true);
          check();
        });
  }

  /** Its Send: it goes with what was said during it and everything else that is unsent. label: for the chat, when nothing was said. */
  void sendScreen(String id, long ms, String label) {
    parts.run(
        () -> {
          if (assistant == Chat.NOBODY || phase != Phase.RECORDING) return;
          sending = new Sending(id, ms, label);
          ask(false, false, "");
        });
  }

  /** The recording of the screen that is on its way into a message, "" none. */
  String sendingScreen() {
    Sending s = sending;
    return s == null ? "" : s.id();
  }

  private boolean screenNow() {
    return !screens.isEmpty() && screens.get(screens.size() - 1).to == Long.MAX_VALUE;
  }

  /** What was said last belongs to a recording of the screen, also once that is over: its "over" doesn't send what was said before it. */
  private boolean ofScreen() {
    if (live != null) {
      // Live words come up to about 3 s after the voice. Whose they are is settled with the finished line.
      long end = hearing.length() - (parts.now() - lastWordAt);
      return screenNow() || !during(Math.max(0, end - 3000), end).isEmpty();
    }
    Chat.Item last = null;
    for (Chat.Item i : chat.items) if (i.person() && !i.sound) last = i;
    return last == null ? screenNow() : last.kept && last.request.isEmpty();
  }

  /** Whether this stretch was said during that one: not for a syllable at its edge. */
  static boolean within(long from, long to, long begin, long end) {
    long both = Math.min(to, end) - Math.max(from, begin);
    return both > 0 && (both > 300 || both * 2 > to - from);
  }

  private String during(long from, long to) {
    for (Screen s : screens) if (within(from, to, s.from, s.to)) return s.id;
    return "";
  }

  /** Where a line began when the service doesn't say: after the one before it, and not longer ago than its words take. */
  private long began(String text, long to) {
    long last = 0;
    for (Chat.Item i : chat.items) if (i.part == part) last = Math.max(last, Math.min(i.to, to));
    return Math.max(last, to - 500 - 450L * Math.max(1, Chat.count(text)));
  }

  void stop() {
    parts.run(
        () -> {
          if (phase != Phase.RECORDING) return;
          phase = Phase.ENDING;
          quiet(Chat.MISSED);
          SpeechLine.State s = hearing.state();
          changed(false);
          if (s == SpeechLine.State.OPEN || s == SpeechLine.State.CONNECTING || s == SpeechLine.State.CLOSED) {
            hearing.drain();
            parts.later(END_MS, () -> finish(false));
          } else finish(false);
        });
  }

  /** After stop(): it doesn't wait for the last words any longer; they're written down from the recording. */
  void hurry() {
    parts.run(() -> finish(false));
  }

  /** As if it had never begun. */
  void drop() {
    parts.run(
        () -> {
          ended = true;
          phase = Phase.OVER;
          hearing.close();
        });
  }

  void networkChanged() {
    hearing.networkChanged();
  }

  /** The live service refused; once more. */
  void again() {
    hearing.resume();
  }

  /** You have seen what's in it. */
  void seen(boolean texts, boolean talk) {
    parts.run(
        () -> {
          boolean any = false;
          for (Chat.Item i : chat.items) {
            if (!i.fresh || !(i.insert ? texts : talk)) continue;
            any = true;
            i.fresh = false;
          }
          if (any) changed(false);
        });
  }

  /** On its thread: the chat is changed from outside (sent again, edited). */
  void change(Consumer<Chat> c) {
    c.accept(chat);
    changed(true);
  }

  // ------------------------------------------------------------------ what the live service says

  @Override
  public void partial(String text, String lang, String voice, String tr) {
    parts.run(() -> heardPartial(text, lang, voice, tr == null ? "" : tr));
  }

  private void heardPartial(String text, String lang, String voice, String tr) {
    if (phase == Phase.OVER) return;
    if (text.isEmpty()) {
      if (live == null) return;
      live = null;
      changed(false);
      tryHand();
      return;
    }
    works();
    if (reading(saidAgo()) && Words.echo(text, justRead, true)) {
      hearing.apart(); // What you say next doesn't come together with it.
      return;
    }
    int person = who(voice, lang, hearing.length() - 1000, hearing.length(), false), number = person == 1 ? 0 : person;
    Chat.Who who = person == 1 ? Chat.Who.ME : Chat.Who.OTHER;
    boolean same = live != null && live.who() == who && live.number() == number;
    // Services take back their last words and bring them again a moment later: on screen they stay meanwhile.
    if (same && tr.isEmpty() && live.tr().isEmpty() && Words.begins(live.text(), text)) text = live.text();
    Chat.Item on = same ? live.on() == 0 ? null : chat.get(live.on()) : goesOn(who, number, parts.now() - lastWordAt);
    if (on != null && (on != chat.last() || !open(on, who, number) || !want.into().isEmpty() && (on.trWaits || !on.trFailed.isEmpty() || !on.lang.equals(lang)))) on = null;
    boolean more = live == null || !live.text().equals(text);
    Live was = live == null ? null : calm;
    live = new Live(who, number, text, lang, tr, on == null ? 0 : on.id);
    calm = calmed(was);
    if (more) said(text);
    changed(false);
  }

  /** The other language, for the screen: also once a few words of it stand there, before their line is finished. */
  private String otherSoFar() {
    if (want.into().isEmpty()) return "";
    if (!theirs.isEmpty() || live == null) return theirs;
    return !calm.lang().isEmpty() && !calm.lang().equals(want.into()) && Words.real(calm.text()) >= 3 ? calm.lang() : "";
  }

  /**
   * The words still being recognised, as somebody reads them along with their translation; only for the
   * screen. was: how they stood there. Taken back, they stay until others come. While they only go on
   * they keep their speaker and language, until the service has held on to another for three words.
   */
  private Live calmed(Live was) {
    Live l = live, m = mind;
    mind = null;
    if (was == null || want.into().isEmpty()) return l;
    boolean back = Words.begins(was.text(), l.text());
    if (!back && !Words.goesOn(was.text(), l.text())) return l;
    String text = back ? was.text() : l.text();
    if (sameSpeaker(was, l)) return new Live(l.who(), l.number(), text, l.lang(), !was.tr().isEmpty() && (l.tr().isEmpty() || Words.begins(was.tr(), l.tr())) ? was.tr() : l.tr(), l.on());
    if (Words.real(was.text()) < 3) return l;
    int n = Words.real(l.text());
    if (m == null || !sameSpeaker(m, l)) mindAt = n;
    else if (n - mindAt >= 3) return l;
    mind = l;
    Chat.Item last = chat.last();
    return new Live(was.who(), was.number(), text, was.lang(), Words.goesOn(was.tr(), l.tr()) ? l.tr() : was.tr(), last != null && last.id == was.on() ? was.on() : 0);
  }

  private static boolean sameSpeaker(Live a, Live b) {
    return a.who() == b.who() && a.number() == b.number() && a.lang().equals(b.lang());
  }

  /** The last bubble, when it's this speaker's and nobody has it yet. */
  private boolean open(Chat.Item last, Chat.Who who, int number) {
    return last != null && last.who == who && last.part == part && last.number == number && last.request.isEmpty() && last.sent == Chat.Sent.NO && last.at > 0 && lastLineAt > 0;
  }

  /** The bubble that words after such a pause go on in, null for a new one. */
  private Chat.Item goesOn(Chat.Who who, int number, long pause) {
    Chat.Item last = chat.last();
    return open(last, who, number) && pause < SAME_BUBBLE_MS && last.text.length() < (!want.into().isEmpty() || !last.tr.isEmpty() ? TRANSLATED_CHARS : BUBBLE_CHARS) ? last : null;
  }

  /** Words came: a check of the end starts anew, and who speaks has the floor. */
  private void said(String text) {
    lastWordAt = parts.now();
    if (!ofScreen()) version++; // Said during a recording of the screen: what you sent with the send word before it still goes.
    if ((speaking != null || paused) && Words.real(text) >= 2 && !Words.isReaction(text)) quiet(Chat.PART);
    check();
  }

  @Override
  public void line(LiveSpeech.Line l) {
    parts.run(() -> heardLine(l));
  }

  private void heardLine(LiveSpeech.Line l) {
    if (phase == Phase.OVER || l.text().isBlank()) return;
    works();
    timed = l.endMs() >= 0;
    Live was = live;
    live = null;
    if (reading(saidAgo()) && Words.echo(l.text(), justRead, false)) {
      parts.log("chat: what the phone read aloud was heard again and left out");
      changed(false);
      return;
    }
    long to = l.endMs() >= 0 ? l.endMs() : hearing.length(), from = l.startMs() >= 0 ? l.startMs() : -1;
    // Without times: it came about a second after its last word (as in SpeechLine). What is behind it may not be written down yet.
    long surely = l.endMs() >= 0 ? to : Math.max(0, to - 1000);
    int person = who(l.voice(), l.lang(), from, to, true);
    Chat.Who who = person == 1 ? Chat.Who.ME : Chat.Who.OTHER;
    String text = l.text().trim(), tr = l.tr() == null ? "" : l.tr().trim();
    Chat.Item last = chat.last();
    long now = parts.now();
    int number = person == 1 ? 0 : person;
    boolean translating = !want.into().isEmpty();
    // Where its words were shown while they came, there the line stays.
    boolean seen = was != null && was.who() == who && was.number() == number;
    // A service that doesn't tell when its words were said: the first line after a recording of the screen began is what was still on its way then.
    boolean before = l.endMs() < 0 && beforeScreen > 0 && now - beforeScreen < BEFORE_SCREEN_MS;
    beforeScreen = 0;
    String video = screens.isEmpty() || before ? "" : during(from >= 0 ? from : began(text, to), to);
    boolean goesOn =
        video.isEmpty() && (last == null || last.video.isEmpty()) // Each line on its own: when it was said goes along with it.
            && (seen ? open(last, who, number) && last.id == was.on() : goesOn(who, number, last == null || last.to < 0 || l.startMs() < 0 ? now - lastWordAt : from - last.to) != null)
            && (!translating && last.tr.isEmpty() || last.lang.equals(l.lang()) && last.tr.isEmpty() == tr.isEmpty() && !last.trWaits && last.trFailed.isEmpty());
    Chat.Item item;
    if (goesOn) {
      item = last;
      item.text = item.text + " " + text;
      if (!tr.isEmpty()) item.tr = item.tr + " " + tr;
      item.to = Math.max(item.to, surely);
    } else {
      item = new Chat.Item();
      item.who = who;
      item.number = number;
      item.text = text;
      item.lang = l.lang();
      item.tr = tr;
      item.at = now;
      item.from = from < 0 && !video.isEmpty() ? began(text, to) : from;
      item.part = part;
      item.to = surely;
      item.video = video;
      item.kept = !video.isEmpty();
      chat.add(item);
    }
    lastLineAt = now;
    if (translating) translated(item, l.lang(), text);
    said(l.text());
    changed(true);
    tryHand();
  }

  @Override
  public void moreTranslation(String text, String voice) {
    parts.run(
        () -> {
          for (int i = chat.items.size() - 1; i >= 0; i--) {
            Chat.Item x = chat.items.get(i);
            if (!x.person()) continue;
            if (!x.trWaits) {
              x.tr = (x.tr + text).trim();
              x.trLang = into(x.lang);
              changed(true);
            }
            return;
          }
        });
  }

  @Override
  public void nothing() {
    parts.run(
        () -> {
          live = null;
          changed(false);
          tryHand();
        });
  }

  @Override
  public void state(SpeechLine.State s, String c, String d) {
    parts.run(
        () -> {
          code = s == SpeechLine.State.RETRYING || s == SpeechLine.State.REFUSED ? c : "";
          detail = code.isEmpty() ? "" : d;
          if (s != SpeechLine.State.OPEN) live = null;
          else if (sendAsked) {
            sendAskedAt = parts.now();
            lastWords((hearing.length() - hearing.written()) / 2);
          }
          openSince = s == SpeechLine.State.OPEN ? parts.now() : 0;
          if (openSince == 0 && brokenSince == 0) brokenSince = parts.now();
          watch();
          if (s == SpeechLine.State.REFUSED && phase == Phase.ENDING) finish(false);
          changed(false);
        });
  }

  /** The words don't come, though the connection isn't given up yet: as if it were broken, but what there is of them stays. */
  @Override
  public void late(String c, String d) {
    parts.run(
        () -> {
          code = c;
          detail = d;
          openSince = 0;
          if (brokenSince == 0) brokenSince = parts.now();
          watch();
          changed(false);
        });
  }

  private void watch() {
    if (watching || brokenSince == 0) return;
    watching = true;
    parts.later(
        500,
        () -> {
          watching = false;
          if (phase != Phase.RECORDING || brokenSince == 0) return;
          long now = parts.now();
          if (openSince > 0 && now - openSince >= WORKS_MS) works();
          else if (openSince == 0 && !brokenSaid && now - brokenSince >= BROKEN_MS && call()) {
            brokenSaid = true;
            tone(Tone.LOST);
          }
          watch();
        });
  }

  /** The connection does what it's there for. */
  private void works() {
    if (openSince == 0) return; // These words came before the break.
    brokenSince = 0;
    if (brokenSaid && call()) tone(Tone.BACK);
    brokenSaid = false;
  }

  /** You talk with an assistant that is heard, so you may not be looking. */
  private boolean call() {
    return phase == Phase.RECORDING && aloud && assistant != Chat.NOBODY;
  }

  @Override
  public void back(boolean again) {
    parts.run(
        () -> {
          backAt = parts.now();
          live = null;
          changed(false);
        });
  }

  /** No connection got this sound: it's marked, and written down in one go as soon as that works. */
  @Override
  public void lost(long from, long to) {
    parts.run(
        () -> {
          parts.log("chat: " + (to - from) / 1000 + " s of sound had no live service; written down from the recording");
          for (Chat.Item g : gaps(from, to)) {
            int gap = g.id;
            parts.writeDown(g.from, g.to, 120_000, text -> parts.run(() -> filled(gap, text)));
          }
          changed(true);
        });
  }

  /** Marks a stretch that isn't written down; what was said while the screen was recorded as one of its own. */
  private List<Chat.Item> gaps(long from, long to) {
    List<Chat.Item> out = new ArrayList<>();
    java.util.TreeSet<Long> cuts = new java.util.TreeSet<>(List.of(from, to));
    for (Screen s : screens) for (long cut : new long[] {s.from, s.to}) if (cut > from && cut < to) cuts.add(cut);
    for (long begin : cuts) {
      Long end = cuts.higher(begin);
      if (end == null) break;
      Chat.Item g = new Chat.Item();
      g.who = Chat.Who.GAP;
      g.at = parts.now();
      g.part = part;
      g.from = begin;
      g.to = end;
      g.video = during(begin, end);
      g.kept = !g.video.isEmpty();
      out.add(chat.add(g));
    }
    return out;
  }

  private void filled(int gap, String text) {
    Chat.Item g = chat.get(gap);
    if (g == null || text == null || phase == Phase.OVER) return; // Left for the end of the recording.
    if (text.isBlank()) chat.items.remove(g);
    else {
      g.who = Chat.Who.ME;
      g.text = text.trim();
    }
    changed(true);
  }

  @Override
  public void credits(long left, boolean low) {
    Cloud.heard(left, low);
  }

  @Override
  public void drained(boolean complete) {
    parts.run(() -> finish(complete));
  }

  @Override
  public void log(String line) {
    parts.log(line);
  }

  private void finish(boolean complete) {
    if (phase != Phase.ENDING || ended) return;
    ended = true;
    long heardTo = hearing.heardTo();
    // The service says what these words cover: they stay, and only the rest is a gap.
    if (!complete && live != null && heardTo >= 0) asHeard(heardTo);
    long written = Math.max(hearing.written(), heardTo), end = hearing.length();
    hearing.close();
    // Unfinished words and sound nobody heard: the recording holds them, they're written down from it.
    if (!complete && (end - written > 400 || live != null && end > written)) gaps(written, end);
    live = null;
    phase = Phase.OVER;
    changed(true);
    parts.over();
  }

  // ------------------------------------------------------------------ who speaks

  /** 1: you; else the number of another person. keep: it's certain enough to be remembered. */
  private int who(String voice, String lang, long from, long to, boolean keep) {
    if (phoneOn && phonePlays(from, to)) return other("phone:" + voice, keep);
    if (!want.into().isEmpty() && !lang.isEmpty()) {
      // In two languages the language says more than the voice does.
      if (lang.equals(mine)) {
        if (keep && !voice.isEmpty()) myVoice = voice;
        return 1;
      }
      if (voice.isEmpty() || voice.equals(myVoice)) return Math.max(2, others);
      return other(voice, keep);
    }
    if (voice.isEmpty() || voice.equals(myVoice)) return 1;
    // A new connection counts its voices anew: the first one is taken for you again.
    String connection = voice.substring(0, Math.max(0, voice.indexOf('.')));
    if (myVoice.isEmpty() || !myVoice.startsWith(connection + ".")) {
      if (keep) myVoice = voice;
      return 1;
    }
    return other(voice, keep);
  }

  private int other(String voice, boolean keep) {
    Integer n = people.get(voice);
    if (n != null) return n;
    // On a new connection the same voice number is taken for the same person: as good as can be told.
    String bare = voice.substring(voice.indexOf('.') + 1);
    for (Map.Entry<String, Integer> e : people.entrySet()) if (e.getKey().substring(e.getKey().indexOf('.') + 1).equals(bare) && e.getKey().startsWith("phone:") == voice.startsWith("phone:")) n = e.getValue();
    if (n == null) n = others + 1;
    if (keep) {
      people.put(voice, n);
      others = Math.max(others, n);
    }
    return n;
  }

  /** The phone itself made sound for most of this stretch. */
  private boolean phonePlays(long from, long to) {
    if (from < 0) from = Math.max(0, to - 1500);
    int a = (int) (from / 100), b = (int) Math.max(a + 1, to / 100), n = 0;
    synchronized (phoneSound) {
      for (int i = a; i < b; i++) if (phoneSound.get(i)) n++;
    }
    return n * 2 >= b - a;
  }

  // ------------------------------------------------------------------ translating

  private String into(String lang) {
    return lang.equals(mine) ? theirs : mine;
  }

  /** The line's translation, when the live service brought none; and which language the other person speaks. */
  private void translated(Chat.Item item, String lang, String text) {
    if (!lang.isEmpty() && !lang.equals(mine) && !lang.equals(theirs) && Words.real(text) >= 2) {
      heardTimes = lang.equals(heardLang) ? heardTimes + 1 : 1;
      heardLang = lang;
      if (theirs.isEmpty() || heardTimes >= 2) {
        parts.log("chat: the other language is " + lang);
        theirs = lang;
      }
    } else if (lang.equals(theirs)) heardTimes = 0;
    // Both ways as soon as both languages are there: until then nobody could say what yours goes into.
    if (!theirs.isEmpty() && !want.theirs().equals(theirs) && spoke(mine)) {
      want = new Want(mine, theirs);
      hearing.renew();
    }
    item.trLang = into(item.lang.isEmpty() ? lang : item.lang);
    if (item.tr.isEmpty() && !item.trLang.isEmpty() && !item.trLang.equals(item.lang)) byModel(item);
    // What you said before the other language was known.
    if (!theirs.isEmpty())
      for (Chat.Item i : chat.items)
        if (i != item && i.person() && i.part == part && i.tr.isEmpty() && !i.trWaits && i.trFailed.isEmpty() && i.lang.equals(mine) && i.sent == Chat.Sent.NO) {
          i.trLang = theirs;
          byModel(i);
        }
  }

  private boolean spoke(String lang) {
    for (Chat.Item i : chat.items) if (i.person() && i.lang.equals(lang)) return true;
    return false;
  }

  void translateAgain(int item) {
    parts.run(
        () -> {
          Chat.Item i = chat.get(item);
          if (i == null || i.trFailed.isEmpty()) return;
          i.trFailed = "";
          byModel(i);
          changed(false);
        });
  }

  private void byModel(Chat.Item item) {
    item.trWaits = true;
    int which = item.id;
    String text = item.text;
    List<String> before = new ArrayList<>();
    for (int i = Math.max(0, chat.index(which) - 3); i < chat.index(which); i++) if (chat.items.get(i).person()) before.add(chat.items.get(i).text);
    parts.translate(
        text,
        item.lang,
        item.trLang,
        before,
        (tr, why) ->
            parts.run(
                () -> {
                  Chat.Item i = chat.get(which);
                  if (i == null) return;
                  i.trWaits = false;
                  if (tr == null) i.trFailed = why == null || why.isEmpty() ? "?" : why;
                  // Said again unchanged: it was in that language already.
                  else if (!Words.of(tr).equals(Words.of(text))) i.tr = tr;
                  if (i.text.length() > text.length() && tr != null) byModel(i); // More was said meanwhile.
                  changed(true);
                }));
  }

  // ------------------------------------------------------------------ handing over

  private String unsentText() {
    StringBuilder b = new StringBuilder();
    for (Chat.Item i : chat.unsent()) b.append(b.length() == 0 ? "" : " ").append(i.text);
    if (live != null) b.append(b.length() == 0 ? "" : " ").append(live.text());
    return b.toString();
  }

  /** Did what was said just now end with the send word? Asked once it's quiet; it only ever sends. */
  private void check() {
    if (assistant == Chat.NOBODY || phase != Phase.RECORDING || sendWords.isEmpty() || ofScreen()) return;
    String text = unsentText();
    if (text.isBlank()) return;
    int asked = version;
    String before = SendWord.endsWith(text, sendWords);
    boolean repeated = SendWord.endings(text, sendWords) >= 2;
    onceQuiet(
        asked,
        repeated ? REPEATED_QUIET_MS : SEND_QUIET_MS,
        () -> {
          if (heardTwice(text)) cantSend("the last message was heard again after a break and is not sent twice");
          else if (repeated) ask(false, true, "");
          else if (before != null) meant(asked, before, text, "");
          else listenAgain(asked, text);
        },
        before != null);
  }

  /** Once no words have come for so long. A service that says how far it has heard counts from the last word itself, and while its connection is broken nobody knows. waits: somebody is waiting for the result, so the service is asked to hurry. */
  private void onceQuiet(int asked, long ms, Runnable then, boolean waits) {
    long quiet = hearing.quietBehind();
    parts.later(
        quiet < 0 ? ms : Math.max(50, ms - quiet),
        () -> {
          if (!stillTheEnd(asked)) return;
          long now = hearing.quietBehind();
          if (screenNow() || ofScreen() || (now < 0 ? quiet < 0 : now >= ms)) { // Recording the screen ends what was said before it, whatever is said then.
            then.run();
            return;
          }
          if (waits && now >= 0 && now <= quiet) hearing.hurry(); // There was a sound: whether it was words shows soon.
          onceQuiet(asked, ms, then, waits);
        });
  }

  /** Nothing was said since, and it can still be sent. */
  private boolean stillTheEnd(int asked) {
    return asked == version && assistant != Chat.NOBODY && phase == Phase.RECORDING && !sendAsked;
  }

  /** After a break in the connection its sound is sent again: the last message can come once more, "over" and all. */
  private boolean heardTwice(String text) {
    boolean old = live != null ? hearing.written() < handedMs : chat.unsent().stream().allMatch(i -> i.to <= handedMs);
    if (!timed && backAt > lastHandAt && parts.now() - backAt < HEARD_AGAIN_MS) old = true; // Not every service tells the time of its words.
    String said = text;
    for (String t = text; t != null; t = t.isEmpty() ? null : SendWord.endsWith(t, SendWord.sendCandidates(sendWords))) said = t;
    return old && Words.echo(said, handedText, false);
  }

  /**
   * The live text ends with another word, but it often writes "or", "hold on" or a name for "over",
   * and the text alone can't tell: the accurate model listens to the last seconds once more.
   */
  private void listenAgain(int asked, String text) {
    if (screenNow() || ofScreen()) { // Up to where the recording of the screen began: what came then belongs to that.
      long began = screens.isEmpty() ? 0 : screens.get(screens.size() - 1).from;
      if (began > handedMs) listenTo(asked, text, Math.max(handedMs, began - LISTEN_MS), began, parts.now(), lastSpoke(), 0);
      return;
    }
    long now = parts.now(), quiet = now - Math.max(lastVoiceAt, soundOver);
    // The live text comes later than the voice: "over" may be on its way. A noise doesn't hold it for long.
    if (quiet < SEND_QUIET_MS && now - lastWordAt < NOISE_HOLDS_MS) {
      parts.later(
          SEND_QUIET_MS - quiet,
          () -> {
            if (stillTheEnd(asked)) listenAgain(asked, text);
          });
      return;
    }
    // In a noise, or with a voice too quiet to be noticed, only the words say when it was.
    boolean voiceUnknown = quiet < SEND_QUIET_MS || now - quiet <= lastHandAt;
    long length = hearing.length(), voiceEnd = length - (voiceUnknown ? now - lastWordAt : quiet);
    // Words come within about 3 s: when they are later than that, there was a voice nobody noticed.
    long to = Math.min(length, Math.max(voiceEnd, length - (now - lastWordAt) - WORDS_AFTER_MS) + LISTEN_AFTER_MS);
    if (!during(Math.max(0, voiceEnd - 1000), voiceEnd).isEmpty()) return; // That voice belongs to a recording of the screen; its words are on their way.
    // Never from before the last message: its "over" is there.
    listenTo(asked, text, Math.max(handedMs, voiceEnd - LISTEN_MS), to, now, lastSpoke(), 0);
  }

  /**
   * from..to: the stretch, the same at each try; now, voice: when the first try was, and the last voice then. held: how
   * often it was refused so far. When somebody has spoken since, it isn't asked again and a late answer doesn't count: the
   * words for that voice may still be on their way (written at pauses, they come only after one), and what is sent now
   * would end in the middle of them.
   */
  private void listenTo(int asked, String text, long from, long to, long now, long voice, int held) {
    parts.listen(
        from,
        to,
        (heard, why) ->
            parts.run(
                () -> {
                  if (!stillTheEnd(asked)) return;
                  if (heard == null) {
                    cantSend(why);
                    return;
                  }
                  if (!notice.isEmpty()) {
                    notice = ""; // It works again.
                    changed(false);
                  }
                  if (SendWord.endsWith(heard, sendWords) == null) return;
                  if (held > 0 && lastSpoke() != voice) {
                    talkedOn(text, "somebody spoke before it could be checked");
                    return;
                  }
                  if ((speaking != null || now - readUntil < LISTEN_MS) && Words.echo(heard, justRead, false)) {
                    parts.log("chat: the send word at the end was read aloud by the phone");
                    return;
                  }
                  parts.log("chat: the live text ends with another word, but the sound with the send word");
                  int extra = SendWord.extraWords(text, heard, sendWords);
                  meant(asked, SendWord.cut(text, extra), heard, SendWord.lastWords(text, extra));
                }),
        why ->
            parts.run(
                () -> {
                  if (!stillTheEnd(asked)) return;
                  if (held >= HELD_AGAIN_MS.length) {
                    cantSend(why);
                    return;
                  }
                  parts.log("chat: the send word can't be listened for yet, again in " + HELD_AGAIN_MS[held] + " ms: " + why);
                  parts.later(
                      HELD_AGAIN_MS[held],
                      () -> {
                        if (!stillTheEnd(asked)) return;
                        if (lastSpoke() != voice) talkedOn(text, why);
                        else listenTo(asked, text, from, to, now, voice, held + 1);
                      });
                }));
  }

  /** When somebody spoke last, also over an answer that is read aloud (soundOver). */
  private long lastSpoke() {
    return Math.max(lastVoiceAt, soundOver);
  }

  /**
   * More words are checked anew. When none come it was only a sound, and the send word has done nothing: that is said, also
   * when the same words were written once more meanwhile (a finished line) and the check of those no longer had it in its sound.
   */
  private void talkedOn(String text, String why) {
    long handed = lastHandAt;
    parts.log("chat: somebody spoke since: the send word before that sends nothing");
    parts.later(
        TALKED_ON_MS,
        () -> {
          String now = screenNow() || ofScreen() ? Chat.words(chat.unsent()) : unsentText(); // What is said in a recording of the screen isn't more of it.
          if (assistant == Chat.NOBODY || phase != Phase.RECORDING || sendAsked || handed != lastHandAt || now.isBlank()) return;
          if (Words.of(now).size() <= Words.of(text).size()) cantSend(why);
        });
  }

  /**
   * The send word came last: to send, or as a word of the sentence ("until the show is over")?
   * ending: the text that ends with it; insteadOfIt: what the live text wrote for it, "" nothing else.
   */
  private void meant(int asked, String before, String ending, String insteadOfIt) {
    if (before.isBlank()) {
      ask(false, true, insteadOfIt);
      return;
    }
    String word = sendWords.stream().filter(x -> SendWord.endsWith(ending, List.of(x)) != null).findFirst().orElseThrow();
    parts.judge(
        before,
        word,
        (v, why) ->
            parts.run(
                () -> {
                  if (!stillTheEnd(asked)) return;
                  if (v == null) {
                    cantSend(why);
                    return;
                  }
                  parts.log("chat: send word? " + Math.round(v.send() * 100) + " %");
                  if (v.send() >= Jev.SEND_AT) ask(false, true, insteadOfIt);
                }));
  }

  /** The send word didn't send, or nobody can tell whether it was said: why. */
  private void cantSend(String why) {
    notice = "send word: " + why;
    parts.log("chat: nothing is sent by the send word: " + why);
    changed(false);
  }

  /**
   * The words still being recognised are finished first; without a connection it goes once it's back.
   * word: the send word did it; insteadOfIt: what the live text wrote for it, "" nothing else.
   */
  private void ask(boolean auto, boolean word, String insteadOfIt) {
    if (assistant == Chat.NOBODY || phase != Phase.RECORDING) return;
    notice = "";
    sendAsked = true;
    sendAuto = auto;
    sendWord = word;
    this.insteadOfIt = insteadOfIt;
    sendAskedAt = parts.now();
    sendUpTo = hearing.length();
    if (hearing.state() == SpeechLine.State.OPEN) {
      if (live == null && hearing.length() - hearing.written() < 700) {
        tryHand();
        return;
      }
      lastWords(0);
    } else tryHand();
    changed(false);
  }

  /** Asks for the words still being recognised. A service that takes its time for them always answers; another one is waited for only so long. */
  private void lastWords(long more) {
    long asked = sendAskedAt;
    hearing.finish();
    if (!slow())
      parts.later(
          FINISH_MS + more,
          () -> {
            if (asked == sendAskedAt) tryHand();
          });
  }

  /** The service takes its time for the words, and says how far they go. */
  private boolean slow() {
    return hearing.wordsTakeMs() > 0;
  }

  /** The service takes its time for the words, and hasn't said yet what was heard then. False without a connection: nothing can come. */
  private boolean awaited(long at) {
    long to = slow() ? hearing.heardTo() : -1;
    return to >= 0 && hearing.length() - (parts.now() - at) > to;
  }

  /** How long ago the words that come now were said: a service that takes its time tells. */
  private long saidAgo() {
    return slow() ? hearing.length() - hearing.heardTo() + hearing.quietBehind() : 0;
  }

  /** What is being recognised counts as finished, the way it was heard. */
  private void asHeard(long to) {
    Live l = live;
    heardLine(new LiveSpeech.Line(l.text(), l.lang(), "", l.tr().isEmpty() ? null : l.tr(), -1, to));
  }

  private void tryHand() {
    if (!sendAsked || phase != Phase.RECORDING) return;
    if (hearing.state() != SpeechLine.State.OPEN && hearing.length() - hearing.written() > 700) return; // Once it's back.
    if (slow()) {
      if (hearing.written() < sendUpTo - 700) return; // They are on their way. What is being recognised behind them was said later.
    } else if (live != null) {
      if (parts.now() - sendAskedAt < FINISH_MS) return;
      asHeard(hearing.length()); // It didn't finish them: they go as they were heard.
      if (!sendAsked) return;
    }
    sendAsked = false;
    handOver(sendAuto);
  }

  private void handOver(boolean auto) {
    lastHandAt = parts.now();
    handedMs = slow() ? Math.max(sendUpTo, hearing.written()) : hearing.length();
    version++; // A check under way was about this.
    Sending screen = sending;
    sending = null;
    List<Chat.Item> of = chat.unsent(screen == null ? "" : screen.id());
    boolean word = sendWord && !auto && screen == null;
    if (word && !of.isEmpty()) {
      Chat.Item end = of.get(of.size() - 1);
      end.text = withoutWord(end.text);
      if (end.text.isBlank() || SendWord.onlySendWords(end.text, sendWords)) {
        chat.items.remove(end);
        of.remove(end);
      }
    }
    if (screen != null) {
      screens.removeIf(s -> s.id.equals(screen.id())); // What still comes of it goes with the next message.
      chat.video(screen.id(), screen.ms(), of, screen.label(), parts.now());
    }
    if (of.isEmpty()) {
      if (!auto) parts.noWords();
      changed(true);
      return;
    }
    StringBuilder all = new StringBuilder();
    for (Chat.Item i : of) all.append(i.text).append(' ');
    handedText = all.toString();
    String request = id + "-" + (++turns);
    int to = assistant;
    for (Chat.Item i : of) {
      i.request = request;
      i.handedTo = to;
      i.sent = Chat.Sent.SENDING;
    }
    newest = request;
    if (word) byWord.add(request);
    changed(true);
    List<Integer> ids = new ArrayList<>();
    for (Chat.Item i : of) ids.add(i.id);
    hand(request, to, ids, auto, screen == null ? "" : screen.id());
    if (to == Chat.BUILT_IN) there(request); // It's in the app itself: handed over is there.
  }

  /**
   * The send word isn't part of the message, nor is what the live text wrote for it: insteadOfIt.
   * Anything else at the end was said after it.
   */
  private String withoutWord(String text) {
    String without = SendWord.endsWith(text, sendWords);
    // Said twice, both go; "it's over. Over." keeps its sentence.
    if (without != null) return SendWord.onlySendWords(without, sendWords) ? "" : without;
    String rest = SendWord.endsWith(text, List.of(insteadOfIt));
    return rest != null ? rest : text.trim();
  }

  private void hand(String request, int to, List<Integer> ids, boolean auto, String video) {
    List<Chat.Item> of = new ArrayList<>();
    for (int i : ids) if (chat.get(i) != null) of.add(chat.get(i));
    boolean several = false;
    for (Chat.Item i : of) several |= i.who == Chat.Who.OTHER;
    String text = Chat.words(of);
    List<Missed> told = new ArrayList<>(missed);
    told.removeIf(m -> m.from() != to);
    missed.removeAll(told);
    changed(true);
    parts.hand(new Turn(request, to, text, several, auto, aloud, of.isEmpty() ? parts.now() : of.get(0).at, told, video));
  }

  // ------------------------------------------------------------------ what comes back

  /** On its thread. A part of an answer (request "" news nobody asked for). insert: a text to insert. */
  void answer(String request, int from, long number, String text, boolean insert, boolean more) {
    answer(request, from, number, text, insert, "", more);
  }

  void answer(String request, int from, long number, String text, boolean insert, String title, boolean more) {
    if (number > 0 && !numbers.add(from + ":" + number)) return;
    there(request);
    Chat.Item i = put(chat, request, from, number, text, insert, title, more, parts.now());
    if (aloud && !insert && phase == Phase.RECORDING && !text.isBlank()) {
      toSpeak.add(new Piece(i.id, request, from, number, text, parts.now()));
      soon();
      tick();
    }
    changed(true);
  }

  /** Puts it behind what it answers, so what you're saying meanwhile stays the newest. */
  static Chat.Item put(Chat chat, String request, int from, long number, String text, boolean insert, String title, boolean more, long now) {
    int after = -1;
    Chat.Item same = null;
    if (!request.isEmpty())
      for (Chat.Item i : chat.items)
        if (i.request.equals(request)) {
          after = i.id;
          if (i.who == Chat.Who.ASSISTANT) same = i;
          else {
            i.sent = Chat.Sent.ANSWERED;
            i.why = "";
          }
        }
    if (same != null && same.open && !same.insert && !insert) {
      same.text = Markdown.join(same.text, text);
      same.open = more;
      same.fresh = true;
      same.lastNumber = Math.max(same.lastNumber, number);
      return same;
    }
    // What you said may have been answered before, by it or another one: the newest answer is the last.
    for (int n = chat.index(after) + 1; after >= 0 && n < chat.items.size() && earlier(chat, chat.items.get(n), request); n++) after = chat.items.get(n).id;
    Chat.Item i = new Chat.Item();
    i.who = Chat.Who.ASSISTANT;
    i.number = from;
    i.request = request;
    i.text = insert ? text.trim() : text.stripTrailing();
    i.insert = insert;
    i.title = title == null ? "" : title.trim();
    i.open = more && !insert;
    i.fresh = true;
    i.at = now;
    i.lastNumber = number;
    return after < 0 ? chat.add(i) : chat.addAfter(after, i);
  }

  /** An answer to what has been handed over anew since. */
  private static boolean earlier(Chat chat, Chat.Item a, String request) {
    if (a.who != Chat.Who.ASSISTANT || a.request.equals(request)) return false;
    if (a.request.isEmpty()) return a.lastNumber == 0; // Of a version before 5.0; news has a number.
    for (Chat.Item i : chat.items) if (i.person() && i.request.equals(a.request)) return false;
    return true;
  }

  /** On its thread. How far a message is; why: what it waits for, or why it failed. */
  void sent(String request, Chat.Sent state, String why) {
    if (state == Chat.Sent.THERE && why.isEmpty()) there(request);
    if (mark(chat, request, state, why)) changed(true);
  }

  /** It's on the assistant's side. No sound once you've gone on talking: it can take minutes without a connection. */
  private void there(String request) {
    if (!byWord.remove(request) || phase != Phase.RECORDING || live != null || !chat.unsent().isEmpty()) return;
    tone(Tone.SENT);
  }

  private void tone(Tone which) {
    toneUntil = parts.now() + TONE_MS;
    parts.tone(which);
  }

  static boolean mark(Chat chat, String request, Chat.Sent state, String why) {
    boolean any = false;
    for (Chat.Item i : chat.items) {
      if (!i.request.equals(request)) continue;
      any = true;
      if (i.who == Chat.Who.ASSISTANT) {
        if (state == Chat.Sent.ANSWERED || state == Chat.Sent.FAILED) i.open = false;
        continue;
      }
      // "There" can come after its first answer.
      if (i.sent == Chat.Sent.ANSWERED && state != Chat.Sent.FAILED) continue;
      i.sent = state;
      i.why = why;
    }
    return any;
  }

  // ------------------------------------------------------------------ reading aloud

  /** Something is being read, or was a moment ago: the microphone may hear it. ago: or was so many ms ago. */
  private boolean reading(long ago) {
    return speaking != null || parts.now() - ago < readUntil;
  }

  private void tick() {
    if (ticking) return;
    ticking = true;
    parts.later(200, this::ticked);
  }

  private void ticked() {
    ticking = false;
    if (phase != Phase.RECORDING) return;
    if (paused && noWords()) goOn();
    speakNext();
    if (every > 0 && assistant != Chat.NOBODY && !sendAsked && parts.now() - lastHandAt >= every * 1000L) {
      // In the middle of a sentence it waits a little for its end.
      if (chat.unsent().isEmpty() && live == null || screenNow()) lastHandAt = parts.now();
      else if (live == null || parts.now() - lastHandAt >= every * 1000L + Math.min(10_000, every * 500L)) ask(true, false, "");
    }
    if (every > 0 || !toSpeak.isEmpty() || speaking != null || paused) tick();
  }

  /** Only into silence, only for your newest message, never later. */
  private void speakNext() {
    if (paused) return;
    long now = parts.now();
    while (speaking == null && !toSpeak.isEmpty()) {
      Piece p = toSpeak.peek();
      // With the clock on, a new part goes out while the answer to the last one is still on its way: that one is read all the same.
      boolean older = every == 0 && !p.request().isEmpty() && !p.request().equals(newest);
      boolean saidMore = every == 0 && wordsSince() >= 2;
      if (older || saidMore || now - Math.max(p.since(), readAt) > WAIT_FOR_QUIET_MS) {
        toSpeak.poll();
        unheard(p, "", older || saidMore);
        changed(true);
        continue;
      }
      // A sound holds it until it's clear whether words come of it (they show a while later); noise doesn't.
      // Without a connection no words can come, so any sound may be somebody speaking.
      boolean sound = now - lastVoiceAt < QUIET_MS && (lastVoiceAt - soundSince < NOISE_MS || hearing.state() != SpeechLine.State.OPEN);
      if (sound) hearing.hurry();
      // Its words are still being fetched.
      if (live != null && slow() && hearing.quietBehind() >= QUIET_MS) hearing.apart(); // Nothing was said for long enough, but the service keeps its line open for longer: closed, it doesn't hold the answer.
      if (live != null || sound || awaited(soundSince) || now < toneUntil || now - lastWordAt < QUIET_MS) return;
      toSpeak.poll();
      speaking = p;
      talkedOver = false;
      justRead = (justRead.length() > 600 ? justRead.substring(justRead.length() - 600) : justRead) + " " + p.text();
      changed(false);
      parts.speak(p, chars -> parts.run(() -> spoke(p, chars)));
      soon();
    }
  }

  /** Somebody begins to speak over it, or it was only a moment. An answer that has paused once doesn't get quieter any more: a television would keep it quiet to its end. */
  private void softer(boolean on) {
    if (soft == on || on && (speaking == null || paused || speaking.item() == pausedItem)) return;
    soft = on;
    if (on) parts.log("chat: a voice over the answer: quieter");
    parts.softer(on);
  }

  /** Somebody seems to speak over it: words show it for sure, but seconds later. */
  private void pause() {
    if (speaking == null) return;
    hearing.hurry();
    if (speaking.item() == pausedItem) return;
    pausedItem = speaking.item();
    paused = parts.pauseSpeaking();
    pausedAt = parts.now();
    parts.log("chat: a voice over the answer: " + (paused ? "it pauses" : "the system's own voice can't pause and reads on"));
  }

  /** Nothing came of the sound that paused it. Without a connection no words can come, so then only quiet says so. */
  private boolean noWords() {
    long now = parts.now();
    if (awaited(soundOver) && now - pausedAt < PAUSED_MS) return false;
    return now - Math.max(lastVoiceAt, soundOver) >= NOISE_MS || now - pausedAt >= PAUSED_MS && hearing.state() == SpeechLine.State.OPEN;
  }

  private void goOn() {
    paused = false;
    softer(false);
    parts.log("chat: no words came: the answer goes on");
    parts.resumeSpeaking();
  }

  private void soon() {
    if (speaking != null && !toSpeak.isEmpty()) parts.soon(new ArrayList<>(toSpeak).subList(0, Math.min(2, toSpeak.size())));
  }

  /** Your words since you last handed something over. */
  private int wordsSince() {
    int n = 0;
    for (Chat.Item i : chat.items) if (i.who == Chat.Who.ME && i.sent == Chat.Sent.NO && i.request.isEmpty() && (!i.kept || i.at >= lastHandAt)) n += Words.real(i.text); // Kept back or not: you have said more.
    if (live != null && live.who() == Chat.Who.ME) n += Words.real(live.text());
    return n;
  }

  private void spoke(Piece p, int chars) {
    if (speaking != p) return;
    speaking = null;
    softer(false);
    readAt = parts.now();
    readUntil = readAt + 1500;
    // A sound still going on as one part ends doesn't hold the next.
    if (parts.now() - soundOver < 700) {
      soundSince = parts.now() - nearRun.at < 700 ? parts.now() - NOISE_MS : 0; // A soft one is most likely what was read itself: its words needn't be awaited.
      lastVoiceAt = parts.now();
    }
    Chat.Item i = chat.get(p.item());
    if (chars < 0 || chars >= p.text().length()) {
      if (i != null && i.heard.isEmpty()) i.heard = Chat.HEARD;
      if (p.number() > 0) parts.heard(p.from(), p.number());
    } else unheard(p, p.text().substring(0, Math.max(0, chars)), talkedOver);
    changed(true);
    speakNext();
    tick();
  }

  /** talkedOver: because you went on talking; else it is still offered to read. */
  private void unheard(Piece p, String upTo, boolean talkedOver) {
    Chat.Item i = chat.get(p.item());
    if (i != null) {
      i.heard = upTo.isBlank() && !Chat.HEARD.equals(i.heard) && !Chat.PART.equals(i.heard) ? Chat.MISSED : Chat.PART;
      if (talkedOver && p.number() > 0) i.fresh = false; // The assistant is told it wasn't heard and says it again if it still matters. The built-in one (number 0) isn't told: its answers stay offered.
    }
    if (p.number() > 0) missed.add(new Missed(p.from(), p.number(), upTo));
  }

  /** Stops reading. why "": you switched it off, so nothing counts as missed. */
  private void quiet(String why) {
    talkedOver = why.equals(Chat.PART);
    if (!why.isEmpty()) for (Piece p : toSpeak) unheard(p, "", talkedOver);
    toSpeak.clear();
    if (speaking != null) parts.stopSpeaking(); // It tells how far it got (spoke).
    if (paused) parts.resumeSpeaking(); // Silent now, but the next answer is to be heard.
    paused = false;
  }

  /** What wasn't heard by the end. After over(). */
  List<Missed> missed() {
    return missed;
  }
}
