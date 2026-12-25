package app.driftdictation;

import static app.driftdictation.I18n.tr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One conversation from Start to its end: the sound goes to the live service (SpeechLine), what it
 * hears to Talk, and Talk's requests to the text models and the voice. Everything happens on one
 * thread of its own, so Talk needs no lock. No Android in here: Parts brings what differs.
 */
final class TalkSession {
  enum State {
    CONNECTING,
    LISTENING,
    /** The connection is away; it's tried again, and what's said meanwhile is kept. */
    RETRYING,
    PAUSED,
    /** The service said no; the conversation is paused until the user does something. */
    REFUSED,
    /** The microphone is off, the last words are still written down. */
    ENDING,
    ENDED
  }

  interface Parts {
    /** The live service; soniox() of the same choice says how its lines are treated. */
    SpeechLine.Service service();

    LiveTranscript.Opener opener();

    /** null: nothing here can translate text or write notes (only a Soniox key). */
    TalkText.Models models();

    /** Reads aloud; done is called once, also when it failed or was stopped. Not on the caller's thread. */
    void read(Talk.Reading r, Runnable done);

    void stopReading();

    /** Something to show changed. words: worth saving. */
    void changed(boolean words);

    /** It's over: everything is in talk(). */
    void ended();

    void log(String line);
  }

  /** What the screen shows. problem: what's wrong and what to do ("" nothing), code: which one; notice: worth knowing, nothing to do. */
  record View(State state, Talk.Snapshot talk, String problem, String code, String notice, long startedAt, long talkedMs, boolean aloudMuted) {}

  private static final long QUICK_BREAK_MS = 3000;

  private final Talk.Config config;
  private final boolean soniox;
  private final Parts parts;
  private final Talk talk;
  private final TalkText text;
  private final SpeechLine line;
  private final Vad vad = new Vad();
  private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "talk"));
  private final ExecutorService asking = Executors.newFixedThreadPool(4, r -> daemon(r, "talk-text"));

  private State state = State.CONNECTING;
  private String problem = "", code = "";
  /** By what it's about, the most important first; each goes when its own reason is gone. */
  private final String[] notices = {"", "", ""};
  private static final int CREDITS = 0, TRANSLATING = 1, NOTES = 2;
  private final long startedAt;
  private long talkedMs, brokenSince;
  private volatile boolean hearing = true;
  private volatile Talk.Snapshot shown;

  /** Scribe: finished lines whose pieces are still being cut and translated, in order. */
  private static final class Waiting {
    final String text, lang;
    Future<?> job;
    List<TalkText.Piece> pieces;
    boolean done;

    Waiting(String text, String lang) {
      this.text = text;
      this.lang = lang;
    }
  }

  private final ArrayDeque<Waiting> waiting = new ArrayDeque<>();
  private String partial = "";
  private boolean asked;
  private boolean askNext;
  /** Questions in a row that got no answer; one alone isn't worth a word, the next one makes up for it. */
  private int askMisses;

  private static Thread daemon(Runnable r, String name) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    return t;
  }

  TalkSession(Talk.Config config, boolean soniox, Parts parts) {
    this.config = config;
    this.soniox = soniox;
    this.parts = parts;
    startedAt = System.currentTimeMillis();
    text = parts.models() == null ? null : new TalkText(parts.models());
    talk = new Talk(config, out);
    if (!config.transcribeOnly() && !config.listen()) talk.greeting(startedAt, Languages.greeting(config.mine()), Languages.greeting(config.theirs()));
    shown = talk.snapshot();
    line = new SpeechLine(parts.service(), events, parts.opener());
  }

  void start() {
    loop.scheduleWithFixedDelay(guarded(() -> talk.tick(now())), 100, 100, TimeUnit.MILLISECONDS);
    line.start();
  }

  private static long now() {
    return System.currentTimeMillis();
  }

  private Runnable guarded(Runnable r) {
    return () -> {
      try {
        r.run();
      } catch (Throwable ex) {
        // Said where problems are looked for; one bad message doesn't end the conversation.
        java.io.StringWriter w = new java.io.StringWriter();
        ex.printStackTrace(new java.io.PrintWriter(w));
        parts.log("translator: internal error: " + w.toString().lines().limit(6).reduce((a, b) -> a + " <" + b.trim()).orElse(""));
      }
    };
  }

  private void post(Runnable r) {
    try {
      loop.execute(guarded(r));
    } catch (RejectedExecutionException over) {
      /* It has ended. */
    }
  }

  private void changed(boolean words) {
    shown = talk.snapshot();
    parts.changed(words);
  }

  View view() {
    synchronized (this) {
      return new View(state, shown, problem, code, !notices[CREDITS].isEmpty() ? notices[CREDITS] : !notices[TRANSLATING].isEmpty() ? notices[TRANSLATING] : notices[NOTES], startedAt, talkedMs, talk.muted());
    }
  }

  Talk.Config config() {
    return config;
  }

  /** How loud it is now, 0 to 1. */
  float level() {
    return hearing ? vad.level : 0;
  }

  /** What was said so far, for saving: on any thread. */
  List<Talk.Item> items() {
    return shown.items();
  }

  // ------------------------------------------------------------------ what the user does

  /** Sound from the microphone: 16 kHz mono 16-bit. */
  void audio(byte[] pcm, int length) {
    if (!hearing) return;
    line.audio(pcm, length);
    vad.add(
        pcm,
        length,
        voice ->
            post(
                () -> {
                  talkedMs += 20;
                  talk.frame(now(), voice);
                }));
  }

  void pause() {
    if (!hearing) return;
    hearing = false;
    post(
        () -> {
          if (state == State.ENDING || state == State.ENDED) return;
          talk.paused(now(), true);
          set(State.PAUSED, "", "");
          line.drain();
        });
  }

  void resume() {
    post(
        () -> {
          if (state != State.PAUSED && state != State.REFUSED) return;
          brokenSince = 0;
          talk.paused(now(), false);
          talk.online(now(), true);
          set(State.CONNECTING, "", "");
          line.resume();
          hearing = true;
          for (int id : talk.failed()) talk.retry(id);
        });
  }

  void mute(boolean on) {
    post(() -> talk.muted(on));
  }

  void retry(int id) {
    post(() -> talk.retry(id));
  }

  /** The microphone failed: paused, saying why. */
  void microphone(String why) {
    pause();
    post(() -> set(State.REFUSED, "microphone", why));
  }

  /** The microphone was away for a moment: nobody heard what was said then. */
  void missed(long from) {
    post(() -> talk.gap(from, now(), Math.max(1000, now() - from), Talk.MICROPHONE));
  }

  void networkChanged() {
    line.networkChanged();
  }

  /** Over: the last words are waited for, also when the connection has to come back first. */
  void end() {
    hearing = false;
    post(
        () -> {
          if (state == State.ENDED || state == State.ENDING) return;
          // Paused without a connection, what was said before still waits for it.
          SpeechLine.State at = line.state();
          boolean closed = state == State.REFUSED || state == State.PAUSED && (at == SpeechLine.State.CLOSED || at == SpeechLine.State.REFUSED);
          boolean away = state == State.RETRYING || at == SpeechLine.State.RETRYING;
          parts.stopReading();
          set(State.ENDING, away ? code : "", away ? problem : "");
          if (closed) finish();
          else line.drain();
        });
  }

  /** Without waiting for words still on their way. */
  void endNow() {
    hearing = false;
    post(this::finish);
  }

  private void finish() {
    if (state == State.ENDED) return;
    long lost = line.unsent();
    settleWaiting();
    talk.end(now());
    if (lost >= 1000) talk.gap(brokenSince > 0 ? brokenSince : now() - lost, now(), lost, Talk.ENDED);
    shown = talk.snapshot();
    set(State.ENDED, "", "");
    line.close();
    parts.ended();
    loop.shutdown();
    // Translations still on their way have no place to go any more; a moment is given in settleWaiting.
    asking.shutdownNow();
  }

  /** Lines that wait for their pieces go in as they are; their translation gets a last moment. */
  private void settleWaiting() {
    long until = now() + 4000;
    for (Waiting w : waiting)
      try {
        if (w.job != null) w.job.get(Math.max(1, until - now()), TimeUnit.MILLISECONDS);
      } catch (Exception late) {
        /* It goes in without one. */
      }
    while (!waiting.isEmpty()) put(waiting.poll());
    partial = "";
  }

  private void set(State s, String c, String why) {
    synchronized (this) {
      state = s;
      code = c;
      problem = why;
    }
    parts.changed(false);
  }

  private void notice(int about, String what) {
    synchronized (this) {
      if (notices[about].equals(what)) return;
      notices[about] = what;
    }
    parts.changed(false);
  }

  // ------------------------------------------------------------------ what the live service says

  private final SpeechLine.Events events =
      new SpeechLine.Events() {
        public void partial(String t, String lang, String voice, String tr) {
          post(
              () -> {
                // One letter says neither the language nor the word: it would show up with the wrong person for a moment.
                if (partial.isEmpty() && !t.isEmpty() && t.codePoints().filter(Character::isLetter).count() == 1 && Character.UnicodeScript.of(t.codePoints().filter(Character::isLetter).findFirst().getAsInt()) == Character.UnicodeScript.LATIN) return;
                partial = t;
                showPartial(lang, voice, tr);
              });
        }

        public void line(LiveSpeech.Line l) {
          post(() -> heard(l));
        }

        public void moreTranslation(String t, String voice) {
          post(() -> talk.moreTranslation(now(), t, voice));
        }

        public void nothing() {
          post(
              () -> {
                if (waiting.isEmpty()) talk.nothing(now());
              });
        }

        public void state(SpeechLine.State s, String c, String detail) {
          post(() -> connection(s, c, detail));
        }

        public void back(long lostMs, boolean again) {
          post(
              () -> {
                if (!again) talk.keepWords(now());
                else if (!partial.isEmpty()) {
                  partial = "";
                  showPartial("", "", "");
                }
                long since = brokenSince;
                brokenSince = 0;
                if (since > 0 && (lostMs > 0 || now() - since >= QUICK_BREAK_MS)) talk.gap(since, now(), lostMs);
                for (int id : talk.failed()) talk.retry(id);
              });
        }

        public void credits(long left, boolean low) {
          Cloud.heard(left, low);
          post(
              () -> {
                notice(CREDITS, low ? tr("Your credits are nearly used up (%1$d left).", left) : "");
              });
        }

        public void drained(boolean complete) {
          post(
              () -> {
                if (state == State.ENDING) {
                  finish();
                  return;
                }
                settleWaiting();
                talk.settle(now());
              });
        }

        public void log(String l) {
          parts.log(l);
        }
      };

  private void connection(SpeechLine.State s, String c, String detail) {
    switch (s) {
      case OPEN -> {
        talk.online(now(), true);
        if (state == State.CONNECTING || state == State.RETRYING) set(State.LISTENING, "", "");
        else if (state == State.ENDING) set(State.ENDING, "", "");
      }
      case RETRYING -> {
        if (brokenSince == 0) brokenSince = now();
        talk.online(now(), false);
        String why = tr("No connection (%1$s). What you say is kept for up to 90 seconds and written down once it's back.", words(c, detail));
        if (state == State.ENDING) set(State.ENDING, c, why);
        else if (state != State.PAUSED && state != State.REFUSED) set(State.RETRYING, c, why);
      }
      case REFUSED -> {
        parts.log("translator: refused: " + c + " " + detail);
        if (state == State.ENDING) return; // drained() follows.
        boolean paused = state == State.PAUSED;
        hearing = false;
        talk.online(now(), true);
        if (!paused) talk.paused(now(), true);
        talk.settle(now());
        set(State.REFUSED, c, words(c, detail));
      }
      default -> {}
    }
  }

  /** What a code means, in words that say what to do. */
  static String words(String code, String detail) {
    return switch (code) {
      case "offline", "" -> tr("no internet, or the service can't be reached");
      case "key_refused" -> tr("The service didn't accept your key. Check it in Settings → Cloud or own keys.");
      case "service_no_credit" -> tr("Your account at the service has no credit left. Add some there, then resume.");
      case "certificate" -> tr("The connection isn't safe: the server's certificate is wrong. Are you in a network with a login page?");
      case "provider_down" -> tr("the service has a problem right now");
      case "provider_refused" -> tr("The service refused the conversation: %1$s", detail);
      default -> Cloud.words(code, detail);
    };
  }

  private void showPartial(String lang, String voice, String tr) {
    StringBuilder all = new StringBuilder();
    for (Waiting w : waiting) all.append(w.text).append(' ');
    talk.partial(now(), all.append(partial).toString().trim(), lang, voice, tr);
  }

  private void heard(LiveSpeech.Line l) {
    partial = "";
    boolean cut = !soniox && text != null && !config.listen() && !config.transcribeOnly();
    if (!cut) {
      talk.line(now(), l.text(), l.lang(), l.voice(), l.tr(), null, l.startMs(), l.endMs());
      return;
    }
    Waiting w = new Waiting(l.text(), l.lang());
    List<String> before = new ArrayList<>();
    for (Talk.Item i : talk.items()) if (i.kind == Talk.Kind.LINE) before.add(i.text);
    for (Waiting x : waiting) before.add(x.text);
    List<String> last = new ArrayList<>(before.subList(Math.max(0, before.size() - 3), before.size()));
    waiting.add(w);
    showPartial(l.lang(), "", "");
    w.job =
        asking.submit(
            () -> {
              try {
                TalkText.Translated t = text.pieces(w.text, w.lang, config.mine(), config.theirs(), last);
                w.pieces = t.pieces();
                by(t.by());
              } catch (Exception ex) {
                parts.log("translator: a line couldn't be translated: " + ex.getMessage());
              }
              post(
                  () -> {
                    w.done = true;
                    boolean any = false;
                    while (!waiting.isEmpty() && waiting.peek().done) {
                      put(waiting.poll());
                      any = true;
                    }
                    if (any && (!waiting.isEmpty() || !partial.isEmpty())) showPartial("", "", "");
                  });
            });
  }

  private void put(Waiting w) {
    if (w.pieces == null) talk.line(now(), w.text, w.lang, "", null, null, -1, -1); // Talk asks for the translation once more, and says so if it fails.
    else for (TalkText.Piece p : w.pieces) talk.line(now(), p.text(), p.lang(), "", p.tr(), null, -1, -1);
  }

  /** The second translator had to step in: said, not silent. */
  private void by(String why) {
    if (!why.isEmpty()) parts.log("translator: the fast text model failed (" + why + "), the second one translated");
    post(() -> notice(TRANSLATING, why.isEmpty() ? "" : tr("The fast translator isn't answering; another one does it, a little slower.")));
  }

  // ------------------------------------------------------------------ what the conversation asks for

  private final Talk.Out out =
      new Talk.Out() {
        public void changed(boolean words) {
          TalkSession.this.changed(words);
        }

        public void translate(int id, String said, String from, String to, List<String> before) {
          if (text == null) {
            post(() -> talk.notTranslated(now(), id, true));
            return;
          }
          submit(
              () -> {
                try {
                  TalkText.Translated t = text.translate(said, from, to, before);
                  by(t.by());
                  post(() -> talk.translated(now(), id, t.pieces().get(0).tr()));
                } catch (Exception ex) {
                  parts.log("translator: a line couldn't be translated: " + ex.getMessage());
                  post(() -> talk.notTranslated(now(), id, false));
                }
              });
        }

        public void ask() {
          if (text == null) return;
          if (asked) askNext = true;
          else askNow();
        }

        public void read(Talk.Reading r) {
          parts.read(r, () -> post(() -> talk.readingDone(now(), r)));
        }

        public void stopReading() {
          parts.stopReading();
        }

        public void finish() {
          line.finish();
        }

        public void log(String l) {
          parts.log("translator: " + l);
        }
      };

  private void submit(Runnable r) {
    try {
      asking.execute(r);
    } catch (RejectedExecutionException over) {
      /* It has ended. */
    }
  }

  private void askNow() {
    asked = true;
    Talk.Question q = talk.question();
    if (q.fresh().isBlank()) {
      asked = false;
      return;
    }
    submit(
        () -> {
          boolean answered = false;
          try {
            if (text.decide(config.role(), q.recent(), config.mine(), config.theirs())) {
              TalkText.Note n = text.note(config.role(), q.all(), q.fresh(), config.mine(), config.theirs());
              if (n != null) post(() -> talk.note(now(), q.after(), n.mine(), n.theirs(), n.forWhom(), n.said(), n.better(), n.betterLang()));
            }
            answered = true;
          } catch (Exception ex) {
            parts.log("translator: the helper failed: " + ex.getMessage());
          }
          boolean ok = answered;
          post(
              () -> {
                asked = false;
                if (ok) {
                  askMisses = 0;
                  notice(NOTES, "");
                } else {
                  talk.askAgain();
                  if (++askMisses == 1) askNext = true; // Once more at once.
                  else notice(NOTES, config.role() == Talk.Role.TEACHER ? tr("The teacher can't answer right now; translating goes on.") : tr("The helper can't answer right now; translating goes on."));
                }
                if (!askNext) return;
                askNext = false;
                askNow();
              });
        });
  }
}
