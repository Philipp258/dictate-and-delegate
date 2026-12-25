package app.driftdictation;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Reads an assistant's answers aloud, one piece at a time. A voice that doesn't answer is said, and
 * the phone's own voice reads instead, where it has one.
 */
final class Speaker {
  /** Until a voice is chosen: the calls' own speaks English only. */
  private static final String MANY_LANGUAGES = "fish-drama";

  private static final class Job {
    final Consumer<Integer> ended;
    private boolean over;

    Job(Consumer<Integer> ended) {
      this.ended = ended;
    }

    /** Once, whoever ends it first. heard: characters, -1 all. */
    void end(int heard) {
      synchronized (this) {
        if (over) return;
        over = true;
      }
      ended.accept(heard);
    }

    synchronized boolean over() {
      return over;
    }
  }

  private final Context context;
  private final Voice voice;
  private final Consumer<String> log;
  /** What's wrong with reading aloud, as a code: "" fine, "device" (the phone's voice reads), "none" (nothing can). */
  private final Consumer<String> trouble;
  private final ExecutorService fetching = Executors.newSingleThreadExecutor(r -> new Thread(r, "chat-voice"));
  private volatile Job now;

  Speaker(Context context, Consumer<String> log, Consumer<String> trouble) {
    this.context = context;
    this.log = log;
    this.trouble = trouble;
    voice = new Voice(context);
    voice.androidStatus = s -> log.accept("voice: the phone's own: " + s);
    voice.warm();
  }

  /** The chosen voice; until then one that speaks your language. */
  static Voice.Choice choice(SharedPreferences prefs) {
    return Voice.choice(prefs.getString(SendWord.VOICE, ChatHub.mine(prefs).equals("en") ? Voice.DEFAULT.id() : MANY_LANGUAGES));
  }

  void read(String text, Consumer<Integer> ended) {
    Job job = new Job(ended);
    now = job;
    try {
      fetching.execute(() -> fetch(job, text));
    } catch (java.util.concurrent.RejectedExecutionException over) {
      job.end(0);
    }
  }

  private void fetch(Job job, String text) {
    if (job.over()) return;
    SharedPreferences prefs = TalkAccess.prefs(context);
    Voice.Prepared p = voice.prepare(choice(prefs), text, voice.androidUnavailable ? 30_000 : SendWord.voiceWaitMs(prefs));
    boolean model = p.ready();
    if (!model) log.accept("voice: failed: " + p.fallback());
    if (job.over()) {
      Voice.drop(p);
      return;
    }
    voice.play(
        p,
        text,
        new Voice.Playback() {
          public void started(long ms) {
            trouble.accept(model || choice(prefs) == Voice.ANDROID ? "" : "device");
          }

          public void ended(boolean played) {
            if (!played && !job.over()) trouble.accept("none");
            job.end(played ? -1 : voice.heardChars());
          }
        });
  }

  void stop() {
    Job job = now;
    now = null;
    if (job == null) return;
    int heard = voice.playing() ? voice.heardChars() : 0;
    job.end(heard);
    voice.stop();
  }

  void close() {
    stop();
    fetching.shutdownNow();
    voice.shutdown();
  }
}
