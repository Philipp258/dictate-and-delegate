package app.driftdictation;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Writes down speech while it is said, without a live connection: the sound is cut at pauses, and each
 * piece goes out as an ordinary request to a model for finished recordings. To SpeechLine it is a
 * socket like any other, so breaks, kept sound and the services that take over work as they do for the
 * live ones; LiveSpeech.InPieces reads what it says.
 *
 * <p>A piece alone is written down badly, as the model doesn't know what it is about. So each request
 * has all the sound since the last fixed point (the window), and its text replaces the one before. The
 * window is fixed, and becomes a line, when it would get longer than WINDOW, after a long pause, or when
 * somebody asks for the words (finish).
 *
 * <p>The sound comes in frames of 100 ms, each with one more byte: 1 when somebody may speak in it (VoiceNet.perhaps).
 */
final class Pieces implements SpeechLine.Socket {
  /** cost: null when it wasn't said. */
  record Answer(String text, BigDecimal cost) {}

  interface Ask {
    /** Writes a stretch of sound down; control stops it. */
    Answer write(byte[] pcm, OpenRouter.Control control) throws Exception;
  }

  interface Check {
    /** Is the service there, and does it take the key? Throws like a refused request. */
    void there() throws Exception;
  }

  /** Everything here counts in frames of 100 ms, as SpeechLine sends them. */
  static final int FRAME_MS = SpeechLine.CHUNK_MS, FRAME = SpeechLine.CHUNK;
  /** A window of sound is at most this long. */
  private static final int WINDOW = 250;
  /** So long without a voice is a pause; a piece begins a little before its first frame with one, for a soft beginning. */
  private static final int PAUSE = 7, BEFORE = 4;
  /** Without a pause (someone talks on, or a television does) it is cut after LONGEST, at the quietest frame of the last LOOK. */
  private static final int LONGEST = 120, LOOK = 40;
  /** After so long without a voice what comes next is a new thought: the window is fixed. */
  private static final int SILENCE = 80;
  /** Asked to hurry (somebody waits for the words), it cuts after so much sound without waiting for a pause, at the quietest frame of the last LOOK_SOON; for at most HURRY_FOR. */
  private static final int HURRY = 15, LOOK_SOON = 8, HURRY_FOR = 100;
  /** How long a request may take, the first try and the second. */
  static final long[] PATIENCE_MS = {8000, 15_000};
  /** OpenRouter has the credit set aside for another request (the second listen for the send word, a voice): asked again after these. Together shorter than LATE_MS. */
  static final long[] HELD_MS = {500, 1000, 2000};
  /** Without an answer for so long the connection counts as broken for whoever looks, while the request goes on: as with a live one (SpeechLine.DEAD_MS). */
  private static final long LATE_MS = 5000;

  private enum Kind {
    CUT,
    FIX,
    FINISH,
    END,
    QUIET
  }

  /** What is to be done. CUT: the piece from..to, its last words end at said; QUIET: nothing was said up to `to`; FINISH: asked when there was sound up to `to`. */
  private record Step(Kind kind, int from, int to, int said) {}

  private final Ask ask;
  private final WebSocket.Listener listener;
  private final long[] patience;
  private final long late;

  // Guarded by this.
  /** The sound from frame `base` on, and how many frames came. */
  private final List<byte[]> sound = new ArrayList<>();
  private int base, frames;
  /** How loud the last ones were. */
  private final ArrayDeque<Double> levels = new ArrayDeque<>();
  /** The piece going on begins here (-1: none), the last frame with a voice, and what is cut already ends here. */
  private int begin = -1, last = -1, free;
  private boolean fixed = true;
  /** Somebody waits for the words: since when, and until when that counts. */
  private int hurryAt, hurryTo;
  private final ArrayDeque<Step> todo = new ArrayDeque<>();
  private boolean working;
  /** The window begins here, -1: none. */
  private int start = -1;

  // The worker's own.
  /** How far the window's text goes, and the text. */
  private int to;
  private String text = "";

  private volatile long pinged;
  private volatile boolean over;
  private volatile OpenRouter.Control control;

  Pieces(Ask ask, WebSocket.Listener listener, long[] patience, long late) {
    this.ask = ask;
    this.listener = listener;
    this.patience = patience;
    this.late = late;
    daemon(this::work, "speech-pieces").start();
  }

  /** Like WebSocket.open: returns once the service is there. */
  static Pieces open(Ask ask, Check check, WebSocket.Listener listener) throws IOException {
    try {
      check.there();
    } catch (Exception ex) {
      Problem p = problem(ex);
      if (p.code.equals("offline")) throw ex instanceof IOException io ? io : new IOException(ex);
      throw new SpeechLine.Refusal(p.code, String.valueOf(ex.getMessage()), ex);
    }
    return new Pieces(ask, listener, PATIENCE_MS, LATE_MS);
  }

  private static Thread daemon(Runnable r, String name) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    return t;
  }

  // ------------------------------------------------------------------ as a socket

  @Override
  public synchronized void send(byte[] pcm, int off, int n) throws IOException {
    if (over) throw new IOException("closed");
    hear(Arrays.copyOfRange(pcm, off, off + FRAME), pcm[off + FRAME] != 0);
  }

  /** "hurry", "fix", "finish" or "end" (LiveSpeech.InPieces). */
  @Override
  public synchronized void send(String what) throws IOException {
    if (over) throw new IOException("closed");
    switch (what) {
      case "hurry" -> {
        if (hurryTo <= frames) hurryAt = frames;
        hurryTo = frames + HURRY_FOR;
      }
      case "fix" -> add(new Step(Kind.FIX, 0, 0, 0));
      case "finish" -> {
        rest();
        add(new Step(Kind.FINISH, 0, frames, 0));
      }
      case "end" -> {
        rest();
        add(new Step(Kind.END, 0, 0, 0));
      }
      default -> throw new IllegalArgumentException(what);
    }
  }

  @Override
  public boolean open() {
    return !over;
  }

  @Override
  public void close() {
    synchronized (this) {
      over = true;
      notifyAll();
    }
    OpenRouter.Control c = control;
    if (c != null) c.kill();
  }

  /** It is here, whatever the network does: a request that fails says so itself. */
  @Override
  public long lastFrameAt() {
    return System.currentTimeMillis();
  }

  @Override
  public void ping(long number) {
    pinged = number;
  }

  @Override
  public long ponged() {
    return pinged;
  }

  // ------------------------------------------------------------------ cutting

  private void hear(byte[] pcm, boolean voice) {
    int i = frames++;
    sound.add(pcm);
    levels.addLast(level(pcm));
    if (levels.size() > LOOK) levels.removeFirst();
    if (voice) {
      last = i;
      if (begin < 0) begin = Math.max(free, i - BEFORE);
    }
    if (begin >= 0) {
      if (i - last >= PAUSE) {
        if (last >= begin) cut(begin, i + 1, false);
        else begin = -1; // Cut without a pause, and then nothing more was said.
      } else if (i + 1 - begin >= LONGEST) cut(begin, quietest(LOOK) + 1, true);
      else if (i < hurryTo && i + 1 - begin >= HURRY && !working) cut(begin, quietest(LOOK_SOON) + 1, true);
    } else {
      if (!fixed && i + 1 - free >= SILENCE) {
        fixed = true;
        add(new Step(Kind.FIX, 0, 0, 0));
      }
      if (i % 2 == 0) add(new Step(Kind.QUIET, 0, i + 1, 0));
    }
    forget();
  }

  /** Sound that no window can begin with any more. */
  private void forget() {
    if (start >= 0 || working || todo.stream().anyMatch(s -> s.kind == Kind.CUT)) return;
    drop(begin < 0 ? frames - BEFORE : begin);
  }

  private void drop(int from) {
    if (from <= base) return;
    sound.subList(0, from - base).clear();
    base = from;
  }

  /** goesOn: the speech does, right behind it. */
  private void cut(int from, int to, boolean goesOn) {
    add(new Step(Kind.CUT, from, to, goesOn ? to : last + 1));
    free = to;
    begin = goesOn ? to : -1;
    fixed = false;
  }

  /** What was said so far is a piece, without waiting for the pause behind it. */
  private void rest() {
    if (begin >= 0 && begin < frames) cut(begin, frames, false);
    begin = -1;
    fixed = true; // Whoever asks fixes the window.
  }

  private int quietest(int look) {
    int i = frames - levels.size(), at = i;
    double least = Double.MAX_VALUE;
    for (double l : levels) {
      if (i >= frames - look && l <= least) {
        least = l;
        at = i;
      }
      i++;
    }
    return at;
  }

  /** Nothing is left to do (for tests). */
  synchronized boolean idle() {
    return !working;
  }

  private void add(Step s) {
    if (s.kind == Kind.QUIET && !todo.isEmpty() && todo.peekLast().kind == Kind.QUIET) todo.removeLast();
    todo.addLast(s);
    working = true;
    notifyAll();
  }

  // ------------------------------------------------------------------ writing down

  /** One request at a time: what was cut meanwhile goes together in the next one. */
  private void work() {
    try {
      while (true) {
        Step s;
        synchronized (this) {
          while (todo.isEmpty() && !over) {
            working = false;
            wait();
          }
          if (over) return;
          s = todo.removeFirst();
        }
        next(s);
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    } catch (Exception ex) {
      if (over) return;
      fix(); // What is written down stays; the rest is heard again.
      Problem p = problem(ex);
      // Told before it closes: else whoever sends finds it closed first, without the reason.
      if (p.code.equals("offline")) listener.ended(1006, String.valueOf(ex.getMessage()));
      else say("error", "code", p.code, "message", String.valueOf(ex.getMessage()), "again", !p.last);
      over = true;
    }
  }

  private void next(Step s) throws Exception {
    switch (s.kind) {
      case CUT -> write(s);
      case QUIET -> say("quiet", "to", s.to * FRAME_MS, "done", start < 0 ? Math.max(0, s.to - BEFORE) * FRAME_MS : -1);
      case FIX -> fix();
      case FINISH -> {
        fix();
        say("nothing", "to", s.to * FRAME_MS);
      }
      case END -> {
        fix();
        say("finished");
      }
    }
  }

  private void write(Step s) throws Exception {
    int end = s.to, said = s.said;
    if (start >= 0 && end - start > WINDOW) fix();
    byte[] pcm;
    synchronized (this) {
      if (start < 0) {
        start = s.from;
        drop(start);
      }
      for (Step t; (t = todo.peekFirst()) != null && (t.kind == Kind.QUIET || t.kind == Kind.CUT && t.to - start <= WINDOW); todo.removeFirst())
        if (t.kind == Kind.CUT) {
          end = t.to;
          said = t.said;
        }
      pcm = new byte[(end - start) * FRAME];
      for (int i = start; i < end; i++) System.arraycopy(sound.get(i - base), 0, pcm, (i - start) * FRAME, FRAME);
    }
    Answer a = twice(pcm);
    if (over) return;
    String cost = a.cost == null ? "0" : a.cost.toPlainString(), words = a.text == null ? "" : a.text.trim();
    if (words.isEmpty() && !text.isEmpty()) {
      // It had words for the first part of this sound already: they stay, and the rest is asked for alone.
      int heard = to;
      say("cost", "cost", cost);
      fix();
      write(new Step(Kind.CUT, heard, end, said));
      return;
    }
    to = end;
    text = words;
    synchronized (this) {
      if (end > hurryAt) hurryTo = 0;
    }
    say("text", "text", text, "to", end * FRAME_MS, "said", said * FRAME_MS, "cost", cost);
  }

  /** A request that breaks is made again at once: on a phone network that happens, and the next one usually gets through. */
  private Answer twice(byte[] pcm) throws Exception {
    long begun = System.nanoTime();
    try {
      for (int i = 0; ; i++)
        try {
          return once(pcm, patience[0], begun);
        } catch (Exception ex) {
          if (over || i >= HELD_MS.length || !OpenRouter.held(ex)) throw ex;
          pause(HELD_MS[i]);
          if ((System.nanoTime() - begun) / 1_000_000 >= late) isLate("no answer for " + late / 1000 + " s"); // once() says it only when that is still ahead.
        }
    } catch (InterruptedException ex) {
      throw ex;
    } catch (Exception ex) {
      if (over || problem(ex).last) throw ex;
      isLate(String.valueOf(ex.getMessage()));
      return once(pcm, patience[1], begun);
    }
  }

  /** Waits, or until it is closed. */
  private synchronized void pause(long ms) throws InterruptedException {
    long end = System.nanoTime() + ms * 1_000_000;
    for (long left = ms; !over && left > 0; left = (end - System.nanoTime()) / 1_000_000) wait(left);
  }

  /** begun: when the first try did. */
  private Answer once(byte[] pcm, long ms, long begun) throws Exception {
    OpenRouter.Control c = new OpenRouter.Control(0);
    c.busyTries = 0; // Tried again here: only here is it known whether the words are still waited for.
    control = c;
    if (over) throw new IOException("closed");
    CompletableFuture<Answer> answer = new CompletableFuture<>();
    daemon(
            () -> {
              try {
                answer.complete(ask.write(pcm, c));
              } catch (Exception ex) {
                answer.completeExceptionally(ex);
              }
            },
            "speech-piece")
        .start();
    long soon = late - (System.nanoTime() - begun) / 1_000_000;
    try {
      if (soon > 0 && soon < ms)
        try {
          return answer.get(soon, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
          isLate("no answer for " + late / 1000 + " s");
          ms -= soon;
        }
      return answer.get(ms, TimeUnit.MILLISECONDS);
    } catch (TimeoutException ex) {
      c.kill();
      throw new NoAnswer(ex);
    } catch (ExecutionException ex) {
      throw ex.getCause() instanceof Exception e ? e : ex;
    }
  }

  /** The window's text won't change any more. */
  private void fix() {
    int from;
    synchronized (this) {
      if (start < 0) return;
      from = start;
      start = -1;
    }
    String all = text;
    text = "";
    if (to <= from) return; // Nothing came back for it yet.
    if (all.isEmpty()) say("quiet", "to", to * FRAME_MS, "done", to * FRAME_MS);
    else say("line", "text", all, "from", from * FRAME_MS, "to", to * FRAME_MS);
  }

  /** The words take longer than they should; they may still come. */
  private void isLate(String message) {
    if (!over) say("late", "message", message);
  }

  private void say(String type, Object... values) {
    try {
      JSONObject m = new JSONObject().put("type", type);
      for (int i = 0; i < values.length; i += 2) m.put((String) values[i], values[i + 1]);
      listener.message(m.toString());
    } catch (JSONException ex) {
      throw new IllegalStateException(ex);
    }
  }

  // ------------------------------------------------------------------

  /** How loud a frame is, in dB below full. */
  private static double level(byte[] pcm) {
    double s = 0;
    for (int i = 0; i + 1 < pcm.length; i += 2) {
      double v = (short) ((pcm[i] & 0xff) | pcm[i + 1] << 8) / 32768.0;
      s += v * v;
    }
    return 10 * Math.log10(s / (pcm.length / 2) + 1e-9);
  }

  private static final class NoAnswer extends IOException {
    NoAnswer(Throwable cause) {
      super("no answer", cause);
    }
  }

  /** last: the same request won't do better. */
  private record Problem(String code, boolean last) {}

  /** What a failed request means to SpeechLine. */
  private static Problem problem(Exception ex) {
    if (ex instanceof OpenRouter.KeyLimit) return new Problem("key_limit", true);
    if (ex instanceof OpenRouter.KeyRefused) return new Problem("key_refused", true);
    if (ex instanceof OpenRouter.Busy || ex instanceof NoAnswer) return new Problem("provider_down", false);
    if (!(ex instanceof OpenRouter.Answered a)) return new Problem("offline", false);
    if (a.status == 402) return new Problem("service_no_credit", true);
    if (a.status == 403) return new Problem("key_refused", true);
    return a.status >= 400 && a.status < 500 && a.status != 408 ? new Problem("provider_refused", true) : new Problem("provider_down", false);
  }
}
