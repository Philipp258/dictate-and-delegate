package app.driftdictation;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A recording of the screen as it is kept: a folder of its own, from its first picture until it was
 * deleted or has arrived. While it's made its pictures are only put behind each other, with a list of
 * where each begins: an MP4 can't be read before it is finished, and this can, also when the app was
 * killed in the middle. The MP4 is made from them when it's needed. It belongs to a chat; it goes to
 * nobody by itself.
 */
final class ScreenVideo {
  enum State {
    RECORDING,
    /** For your Delete or Send; also when its message didn't get there (request). */
    WAITS,
    /** It belongs to a message. */
    SENT
  }

  /** The other side takes files up to 90 MB; no longer than this. */
  static final long MAX_BYTES = 85_000_000, MAX_MS = 10 * 60_000;
  static final String TYPE = "video/mp4";
  private static final long DAY_MS = 86_400_000;

  final String id;
  private final File dir;
  private final JSONObject about;

  private ScreenVideo(File dir, JSONObject about) {
    this.dir = dir;
    this.about = about;
    id = dir.getName();
  }

  // ------------------------------------------------------------------ all of them

  private static String loaded = "";
  private static final Map<String, ScreenVideo> ALL = new TreeMap<>();

  private static File root(Context c) {
    return new File(c.getNoBackupFilesDir(), "screen");
  }

  /** Read from the disk once. */
  private static synchronized Map<String, ScreenVideo> all(Context c) {
    File root = root(c);
    if (loaded.equals(root.getPath())) return ALL;
    loaded = root.getPath();
    ALL.clear();
    File[] dirs = root.listFiles(File::isDirectory);
    if (dirs != null)
      for (File d : dirs)
        try {
          ALL.put(d.getName(), new ScreenVideo(d, new JSONObject(new String(Files.readAllBytes(new File(d, "about.json").toPath()), StandardCharsets.UTF_8))));
        } catch (Exception ex) {
          NetLog.event("screen recording: one can't be read: " + ex, "", "", "", "");
        }
    return ALL;
  }

  static synchronized ScreenVideo create(Context c, String chat, int part, long now) throws IOException {
    letGo(c);
    String id = java.util.UUID.randomUUID().toString();
    File dir = new File(root(c), id);
    if (!dir.mkdirs()) throw new IOException(I18n.tr("the storage is nearly full"));
    try {
      JSONObject about = new JSONObject().put("chat", chat).put("part", part).put("at", now).put("state", State.RECORDING.name());
      about.put("name", "Screen recording " + new java.text.SimpleDateFormat("HH-mm-ss", java.util.Locale.ROOT).format(new java.util.Date(now)) + ".mp4");
      ScreenVideo v = new ScreenVideo(dir, about);
      v.write();
      all(c).put(id, v);
      return v;
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  static synchronized ScreenVideo get(Context c, String id) {
    return all(c).get(id);
  }

  private static synchronized List<ScreenVideo> of(Context c, String chat) {
    List<ScreenVideo> out = new ArrayList<>();
    for (ScreenVideo v : all(c).values()) if (v.chat().equals(chat)) out.add(v);
    out.sort(Comparator.comparingLong(ScreenVideo::at));
    return out;
  }

  /** The one in this chat that waits for Delete or Send, null none. */
  static ScreenVideo waiting(Context c, String chat) {
    for (ScreenVideo v : of(c, chat)) if (v.state() == State.WAITS) return v;
    return null;
  }

  /** The one that goes along with this message, null none (any more). */
  static synchronized ScreenVideo sent(Context c, String request) {
    if (!request.isEmpty()) for (ScreenVideo v : all(c).values()) if (v.request().equals(request)) return v;
    return null;
  }

  /** The app's start: those whose message failed, or isn't there, wait again. message: how it stands, null there is none. */
  static void strays(Context c, java.util.function.Function<ScreenVideo, Chat.Sent> message) {
    List<ScreenVideo> all;
    synchronized (ScreenVideo.class) {
      all = new ArrayList<>(all(c).values());
    }
    for (ScreenVideo v : all) {
      if (v.state() != State.SENT || v.there()) continue;
      Chat.Sent how = message.apply(v);
      try {
        if (how == null || how == Chat.Sent.FAILED) v.back(how != null);
      } catch (IOException ex) {
        NetLog.event("screen recording: it couldn't be settled: " + ex.getMessage(), "", "", "", "");
      }
    }
  }

  /** While which recording of the screen (its ID) this stretch of the chat's sound was said, "" none. */
  static String during(Context c, String chat, int part, long from, long to) {
    for (ScreenVideo v : of(c, chat)) if (v.part() == part && v.state() != State.SENT && ChatSession.within(from, to, v.sound(), v.soundEnd())) return v.id;
    return "";
  }

  /** from and to, and where a recording of the screen begins or ends between them. */
  static java.util.TreeSet<Long> cuts(Context c, String chat, int part, long from, long to) {
    java.util.TreeSet<Long> out = new java.util.TreeSet<>(List.of(from, to));
    for (ScreenVideo v : of(c, chat)) if (v.part() == part && v.state() != State.SENT) for (long cut : new long[] {v.sound(), v.soundEnd()}) if (cut > from && cut < to) out.add(cut);
    return out;
  }

  /** The app's start: what it was closed in is kept as far as it went. Returns the chats that have one that was cut off. */
  static synchronized List<ScreenVideo> settle(Context c) {
    List<ScreenVideo> cut = new ArrayList<>();
    for (ScreenVideo v : new ArrayList<>(all(c).values())) {
      if (v.state() != State.RECORDING) continue;
      try {
        v.over(I18n.tr("Android closed the app."), -1);
        if (v.ms() > 0) cut.add(v);
        else v.delete();
      } catch (IOException ex) {
        NetLog.event("screen recording: it couldn't be settled: " + ex.getMessage(), "", "", "", "");
      }
    }
    letGo(c);
    return cut;
  }

  /** What got there is kept for another try: a day once it's answered, a week without. What waits for you stays. */
  private static synchronized void letGo(Context c) {
    for (ScreenVideo v : new ArrayList<>(all(c).values())) if (v.there() && System.currentTimeMillis() > v.number("until", 0)) v.delete();
  }

  static synchronized void deleteChat(Context c, String chat) {
    for (ScreenVideo v : of(c, chat)) v.delete();
  }

  static synchronized void deleteAll(Context c) {
    for (ScreenVideo v : new ArrayList<>(all(c).values())) v.delete();
  }

  // ------------------------------------------------------------------ one of them

  private static synchronized String read(JSONObject o, String key) {
    return o.optString(key);
  }

  String chat() {
    return read(about, "chat");
  }

  String name() {
    return read(about, "name");
  }

  /** Why it ended, "" when you ended it. */
  String why() {
    return read(about, "why");
  }

  /** The message it goes along with, or went and didn't get there; "" none. */
  String request() {
    return read(about, "request");
  }

  State state() {
    return Chat.value(State.class, read(about, "state"), State.WAITS);
  }

  private long number(String key, long other) {
    synchronized (ScreenVideo.class) {
      return about.optLong(key, other);
    }
  }

  long at() {
    return number("at", 0);
  }

  int part() {
    return (int) number("part", 0);
  }

  long ms() {
    return number("ms", 0);
  }

  /** Where it begins in the sound of its part of the chat, ms. */
  long sound() {
    return number("sound", Long.MAX_VALUE);
  }

  private long soundEnd() {
    return number("soundEnd", Long.MAX_VALUE);
  }

  private interface Change {
    void on(JSONObject o) throws JSONException;
  }

  private void change(Change c) throws IOException {
    synchronized (ScreenVideo.class) {
      try {
        c.on(about);
      } catch (JSONException impossible) {
        throw new IllegalStateException(impossible);
      }
      write();
    }
  }

  private void write() throws IOException {
    File to = new File(dir, "about.json"), next = new File(dir, "about.new");
    try (FileOutputStream out = new FileOutputStream(next)) {
      out.write(about.toString().getBytes(StandardCharsets.UTF_8));
      out.getFD().sync();
    }
    Files.move(next.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  /** Its first picture is there. sound: how much sound of its part there was then. */
  void began(long sound) throws IOException {
    change(o -> o.put("sound", sound));
  }

  /** What the encoder makes, for the MP4. */
  void format(MediaFormat f) throws IOException {
    change(
        o -> {
          o.put("mime", f.getString(MediaFormat.KEY_MIME)).put("width", f.getInteger(MediaFormat.KEY_WIDTH)).put("height", f.getInteger(MediaFormat.KEY_HEIGHT));
          for (String k : new String[] {"csd-0", "csd-1", "csd-2"}) {
            ByteBuffer b = f.getByteBuffer(k);
            if (b == null) continue;
            byte[] bytes = new byte[b.remaining()];
            b.duplicate().get(bytes);
            o.put(k, java.util.Base64.getEncoder().encodeToString(bytes));
          }
        });
  }

  /** It ended (why: "" by you), ms after its first picture; -1: nobody knows, its last picture says. */
  void over(String why, long ms) throws IOException {
    List<Frame> all = frames();
    long last = all.isEmpty() ? 0 : (all.get(all.size() - 1).us - all.get(0).us) / 1000;
    long length = all.isEmpty() ? 0 : Math.max(1, Math.max(last, ms));
    change(o -> {
      o.put("state", State.WAITS.name()).put("ms", length).put("why", why);
      if (!o.has("soundEnd") && o.has("sound")) o.put("soundEnd", o.getLong("sound") + length);
    });
  }

  /** It belongs to this message from now on; also when that is sent once more as another one. */
  void send(String request) throws IOException {
    change(o -> {
      o.put("state", State.SENT.name()).put("request", request);
      o.remove("until");
    });
  }

  /** Its message got there. */
  void there(boolean answered) throws IOException {
    long until = System.currentTimeMillis() + (answered ? DAY_MS : 7 * DAY_MS);
    change(o -> o.put("until", until));
  }

  private boolean there() {
    return state() == State.SENT && number("until", 0) > 0;
  }

  /** Its message didn't get there, or (of: false) there is none: it waits for you again. */
  void back(boolean of) throws IOException {
    change(o -> {
      o.put("state", State.WAITS.name());
      o.remove("until");
      if (!of) o.remove("request");
    });
  }

  void delete() {
    synchronized (ScreenVideo.class) {
      ALL.remove(id);
      File[] files = dir.listFiles();
      if (files != null)
        for (File f : files)
          //noinspection ResultOfMethodCallIgnored
          f.delete();
      if (!dir.delete()) NetLog.event("screen recording: its folder couldn't be deleted", "", "", "", "");
    }
  }

  // ------------------------------------------------------------------ its pictures

  /** One picture: when (µs), where in the file, how long, and its flags (MediaCodec). */
  record Frame(long us, long at, int size, int flags) {}

  File pictures() {
    return new File(dir, "pictures");
  }

  File list() {
    return new File(dir, "list");
  }

  /** In the list each picture has its time, its size and its flags; it's written behind the picture itself. */
  static byte[] entry(long us, int size, int flags) {
    return ByteBuffer.allocate(16).putLong(us).putInt(size).putInt(flags).array();
  }

  /** Those that are there as a whole. */
  private List<Frame> frames() throws IOException {
    return frames(list(), pictures().length());
  }

  static List<Frame> frames(File list, long length) throws IOException {
    List<Frame> out = new ArrayList<>();
    if (!list.exists()) return out;
    long at = 0;
    try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new FileInputStream(list)))) {
      for (long n = list.length() / 16; n > 0; n--) {
        long us = in.readLong();
        int size = in.readInt(), flags = in.readInt();
        if (at + size > length) break;
        out.add(new Frame(us, at, size, flags));
        at += size;
      }
    }
    return out;
  }

  /** The finished video; made now if it isn't there yet. Not on the main thread. */
  File video() throws IOException {
    synchronized (this) {
      File made = new File(dir, "video.mp4");
      if (made.exists()) return made;
      List<Frame> all = frames();
      if (all.isEmpty()) throw new IOException(I18n.tr("there is no picture in it"));
      File next = new File(dir, "video.new");
      mux(all, next);
      Files.move(next.toPath(), made.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      Files.deleteIfExists(pictures().toPath());
      Files.deleteIfExists(list().toPath());
      return made;
    }
  }

  private void mux(List<Frame> all, File to) throws IOException {
    MediaFormat f;
    synchronized (ScreenVideo.class) {
      f = MediaFormat.createVideoFormat(about.optString("mime"), about.optInt("width"), about.optInt("height"));
      for (String k : new String[] {"csd-0", "csd-1", "csd-2"}) if (about.has(k)) f.setByteBuffer(k, ByteBuffer.wrap(java.util.Base64.getDecoder().decode(about.optString(k))));
    }
    MediaMuxer m = null;
    try (RandomAccessFile in = new RandomAccessFile(pictures(), "r")) {
      m = new MediaMuxer(to.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
      int track = m.addTrack(f);
      m.start();
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      byte[] b = new byte[0];
      long first = all.get(0).us;
      for (Frame x : all) {
        if (b.length < x.size) b = new byte[x.size];
        in.seek(x.at);
        in.readFully(b, 0, x.size);
        info.set(0, x.size, x.us - first, x.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME);
        m.writeSampleData(track, ByteBuffer.wrap(b, 0, x.size), info);
      }
      // How long its last picture stood.
      info.set(0, 0, Math.max(ms() * 1000, all.get(all.size() - 1).us - first + 1000), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
      m.writeSampleData(track, ByteBuffer.allocate(0), info);
      m.stop();
    } catch (RuntimeException ex) {
      throw new IOException(I18n.tr("the video couldn't be put together: %1$s", String.valueOf(ex.getMessage())), ex);
    } finally {
      if (m != null)
        try {
          m.release();
        } catch (RuntimeException ignored) {
          /* What went wrong is thrown already. */
        }
    }
  }

  // ------------------------------------------------------------------ with the message

  /** What goes into the message beside the file: how long it is, and what was said when in it. */
  JSONObject described(List<Chat.Item> message) {
    try {
      return new JSONObject().put("ms", ms()).put("words", words(message, id, sound(), ms()));
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  static JSONArray words(List<Chat.Item> message, String video, long sound, long ms) throws JSONException {
    JSONArray out = new JSONArray();
    for (Chat.Item i : message)
      if (i.person() && !i.sound && i.video.equals(video) && !i.text.isBlank())
        out.put(new JSONObject().put("at", Math.max(0, Math.min(ms, (i.from < 0 ? i.to : i.from) - sound))).put("text", i.text.trim()));
    return out;
  }
}
