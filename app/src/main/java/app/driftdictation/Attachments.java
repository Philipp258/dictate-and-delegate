package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.database.Cursor;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What the user adds to a dictation while recording, with the 📎 on the floating button or in
 * Dictate & Delegate: pasted text or files (images, PDFs, text). They wait in "pending" for the dictation
 * being recorded (or the next one), then move to that note's folder, so a redo or "process again"
 * has them too, and are kept as long as its audio. The request check sees a short summary; the
 * text model gets the content; a dictation that asks for nothing ignores them.
 */
final class Attachments {
  /** One attachment: "text", "image", "pdf" or "file" (read as text); path inside the folder. */
  record Item(String kind, String name, String file, long size, boolean lost, String chat, String from) {
    Item(String kind, String name, String file, long size) {
      this(kind, name, file, size, false, "", "");
    }

    Item lost(boolean now) {
      return new Item(kind, name, file, size, now, chat, from);
    }

    /**
     * lost: the message went, this didn't get through with it. While it waits: chat, the recording it was
     * taken in ("" when it's for whatever comes next); from, the message it didn't get through with.
     */
    JSONObject json() throws Exception {
      JSONObject o = new JSONObject().put("kind", kind).put("name", name).put("file", file).put("size", size);
      if (lost) o.put("lost", true);
      if (!chat.isEmpty()) o.put("chat", chat);
      if (!from.isEmpty()) o.put("from", from);
      return o;
    }

    static Item of(JSONObject o) {
      return new Item(o.optString("kind"), o.optString("name"), o.optString("file"), o.optLong("size"), o.optBoolean("lost"), o.optString("chat"), o.optString("from"));
    }
  }

  static final long MAX_FILE = 10_000_000, MAX_TEXT = 60_000;
  static final int MAX_ITEMS = 12;

  private final Context context;

  Attachments(Context context) {
    this.context = context;
  }

  private File root() {
    return new File(context.getNoBackupFilesDir(), "attachments");
  }

  private File folder(String note) {
    return new File(root(), note);
  }

  /** The attachments waiting for the current or next dictation. */
  List<Item> pending() {
    return read(folder("pending"));
  }

  List<Item> of(String note) {
    return read(folder(note));
  }

  void addText(String text) throws Exception {
    String clean = text.trim();
    if (clean.isEmpty()) throw new IOException(tr("Nothing to paste: copy some text first."));
    if (clean.length() > MAX_TEXT) clean = clean.substring(0, (int) MAX_TEXT);
    String first = clean.replace('\n', ' ');
    add(
        "text",
        first.length() > 40 ? first.substring(0, 40) + "…" : first,
        clean.getBytes(StandardCharsets.UTF_8),
        ".txt");
  }

  /** Copies a file the user picked; images are scaled down to keep notes small and cheap. */
  void addFile(Uri uri) throws Exception {
    String type = String.valueOf(context.getContentResolver().getType(uri));
    String name = displayName(uri);
    byte[] data;
    try (InputStream in = context.getContentResolver().openInputStream(uri)) {
      if (in == null) throw new IOException(tr("Could not read this file."));
      data = readAll(in);
    }
    if (type.startsWith("image/")) add("image", name, shrink(data), ".jpg");
    else if (type.equals("application/pdf") || name.toLowerCase().endsWith(".pdf"))
      add("pdf", name, data, ".pdf");
    else add("file", name, data, ".txt");
  }

  // ------------------------------------------------------------------ screenshots

  /** A screenshot being taken: it belongs to what is said when it was asked for, also when that goes before it is there. */
  static final class Taking {
    private final String chat;
    private String note = PENDING;
    private boolean over;

    private Taking(String chat) {
      this.chat = chat;
    }
  }

  /** What became of one: it waits for the next message, went along with the one sent meanwhile, came too late for it, or stays with its recording, as another one is going on. */
  enum Taken { WAITS, ALONG, LATE, APART }

  private static final String PENDING = "pending";
  private static final List<Taking> TAKING = new ArrayList<>();
  /** The recording that began last: what belongs to another one doesn't wait for what is said in it. */
  private static String current = "";
  /** A message waits this long for a screenshot that is being taken; it goes without one that takes longer. */
  static final long TAKING_MS = 4_000;

  /** chat: the recording it is taken in. */
  static Taking taking(String chat) {
    Taking t = new Taking(chat);
    synchronized (Attachments.class) {
      TAKING.add(t);
    }
    return t;
  }

  Taken taken(Taking t, String name, Bitmap picture) throws Exception {
    byte[] data = jpeg(picture);
    synchronized (Attachments.class) {
      if (t.note.equals(PENDING) && apart(t.chat)) {
        put(t.chat, "image", name, data, ".jpg", "", "");
        return Taken.APART;
      }
      put(t.note, "image", name, data, ".jpg", t.chat, "");
      return !t.note.equals(PENDING) ? Taken.ALONG : t.over ? Taken.LATE : Taken.WAITS;
    }
  }

  /** Nothing was said with them: whether pictures taken in this recording still wait. */
  boolean waits(String chat) {
    return pending().stream().anyMatch(i -> i.chat().equals(chat));
  }

  private static boolean apart(String chat) {
    return !chat.isEmpty() && !current.isEmpty() && !chat.equals(current);
  }

  /** Whether what was taken in this recording may go along with this message (or note). */
  private static boolean belongs(String chat, String note) {
    return chat.isEmpty() || note.equals(chat) || note.startsWith(chat + "-");
  }

  /** What belonged to this message waits again, as there were no words to go with: whether a picture is among it, and whether it waits (else it is with its recording). */
  record Back(boolean picture, boolean waits) {}

  Back back(String chat, String note) {
    synchronized (Attachments.class) {
      String to = apart(chat) ? chat : PENDING;
      for (Taking t : TAKING) if (t.note.equals(note)) t.note = PENDING;
      boolean picture = false;
      try {
        for (Item i : read(folder(note))) {
          picture |= i.kind().equals("image");
          String suffix = i.file().replaceFirst("^[^.]*", "");
          put(to, i.kind(), i.name(), Files.readAllBytes(new File(folder(note), i.file()).toPath()), suffix, chat, "");
        }
        delete(folder(note));
        return new Back(picture, to.equals(PENDING));
      } catch (Exception ex) {
        ChatHub.get(context).log("attachments: they stay with the message that had no words: " + ex);
        return new Back(picture, false);
      }
    }
  }

  /** A recording begins: what was taken in another one stays with that, and goes to nobody by surprise. */
  void keepApart(String chat) {
    synchronized (Attachments.class) {
      current = chat;
      try {
        List<Item> stay = new ArrayList<>(), go = new ArrayList<>();
        for (Item i : read(folder(PENDING))) (i.chat().isEmpty() || i.chat().equals(chat) ? stay : go).add(i);
        if (go.isEmpty()) return;
        for (Item i : go) {
          File to = folder(i.chat()), file = new File(folder(PENDING), i.file());
          List<Item> there = read(to);
          if (!file.exists() || there.stream().anyMatch(x -> x.file().equals(i.file()))) continue; // Broken off in the middle of this before.
          to.mkdirs();
          Files.copy(file.toPath(), new File(to, i.file()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
          there.add(new Item(i.kind(), i.name(), i.file(), i.size()));
          write(to, there);
        }
        write(folder(PENDING), stay);
        for (Item i : go) new File(folder(PENDING), i.file()).delete();
      } catch (Exception ex) { // They go to nobody else meanwhile (belongs).
        ChatHub.get(context).log("attachments: from another recording, still waiting: " + ex);
      }
    }
  }

  /** Taken or not: nobody waits for it any more. */
  static void end(Taking t) {
    synchronized (Attachments.class) {
      TAKING.remove(t);
      Attachments.class.notifyAll();
    }
  }

  /** What is being taken now belongs to this message. */
  static void claimTaking(String note) {
    synchronized (Attachments.class) {
      for (Taking t : TAKING) if (t.note.equals(PENDING) && belongs(t.chat, note)) t.note = note;
    }
  }

  /** Before a message goes: until the screenshots that belong to it are there. */
  static void await(String note, long ms) {
    long end = System.nanoTime() + ms * 1_000_000;
    synchronized (Attachments.class) {
      while (TAKING.stream().anyMatch(t -> t.note.equals(note))) {
        long left = (end - System.nanoTime()) / 1_000_000;
        if (left <= 0) {
          for (Taking t : TAKING)
            if (t.note.equals(note)) {
              t.note = PENDING;
              t.over = true;
            }
          return;
        }
        try {
          Attachments.class.wait(left);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  /**
   * These pictures of a message didn't get through: its chat says so. again: they go along with what is
   * said next in this chat. Returns whether they do.
   */
  boolean lost(String chat, String note, List<String> names, boolean again) {
    synchronized (Attachments.class) {
      try {
        List<Item> all = read(folder(note)), marked = new ArrayList<>();
        boolean kept = true, wait = !apart(chat); // Another recording is going on: then it stays with its own, for when that is given to an assistant.
        for (Item i : all) {
          boolean gone = i.kind().equals("image") && names.contains(i.name());
          marked.add(gone ? i.lost(true) : i);
          if (gone && again)
            try {
              put(wait ? PENDING : chat, i.kind(), i.name(), Files.readAllBytes(new File(folder(note), i.file()).toPath()), ".jpg", wait ? chat : "", wait ? note : "");
            } catch (Exception ex) {
              kept = false;
            }
        }
        write(folder(note), marked);
        return again && wait && kept;
      } catch (Exception ex) {
        return false;
      }
    }
  }

  void remove(Item item) throws Exception {
    synchronized (Attachments.class) {
      File f = folder("pending");
      List<Item> list = read(f);
      list.removeIf(i -> i.file().equals(item.file()));
      new File(f, item.file()).delete();
      write(f, list);
    }
  }

  void clearPending() {
    delete(folder("pending"));
  }

  /** The finished dictation keeps what was attached while it was recorded, beside what it had already; a picture from another recording isn't for it. */
  void claimPending(String note) {
    synchronized (Attachments.class) {
      claimTaking(note);
      root().mkdirs();
      try {
        List<Item> all = pending(), others = new ArrayList<>(), mine = new ArrayList<>();
        for (Item i : all) (belongs(i.chat(), note) ? mine : others).add(i);
        if (others.isEmpty()) claim(folder(PENDING), folder(note));
        else if (!mine.isEmpty()) {
          File to = folder(note);
          List<Item> there = read(to);
          to.mkdirs();
          for (Item i : mine) Files.copy(new File(folder(PENDING), i.file()).toPath(), new File(to, i.file()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
          there.addAll(mine);
          write(to, there);
          write(folder(PENDING), others);
          for (Item i : mine) new File(folder(PENDING), i.file()).delete();
        }
      } catch (Exception ex) {
        ChatHub.get(context).log("attachments: they stay for the next message: " + ex);
      }
    }
  }

  static void claim(File from, File to) throws Exception {
    List<Item> more = read(from), all = read(to);
    if (more.isEmpty()) return;
    if (all.isEmpty()) {
      delete(to);
      if (!from.renameTo(to)) throw new IOException("not moved");
      return;
    }
    for (Item i : more) Files.copy(new File(from, i.file()).toPath(), new File(to, i.file()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    all.addAll(more);
    write(to, all);
    delete(from);
  }

  /** What was attached to a recording goes along with a message of it, too. */
  void share(String note, String with) throws IOException {
    synchronized (Attachments.class) {
      for (Taking t : TAKING) if (t.note.equals(note)) t.note = with;
      copy(note, with);
      try { // Sent again with the message they belong to: they needn't wait for another one, and aren't lost any more.
        List<Item> wait = read(folder(PENDING)), all = read(folder(with));
        if (wait.removeIf(i -> !note.isEmpty() && i.from().equals(note))) write(folder(PENDING), wait);
        if (all.stream().anyMatch(Item::lost)) write(folder(with), all.stream().map(i -> i.lost(false)).toList());
      } catch (Exception ex) {
        throw new IOException(ex);
      }
    }
  }

  private void copy(String note, String with) throws IOException {
    File from = folder(note), to = folder(with);
    File[] files = from.listFiles();
    List<Item> more = read(from), all = read(to);
    if (files == null || more.isEmpty()) return;
    if (all.isEmpty()) delete(to);
    to.mkdirs();
    for (File f : files) java.nio.file.Files.copy(f.toPath(), new File(to, f.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    all.removeIf(i -> more.stream().anyMatch(m -> m.file().equals(i.file())));
    if (all.isEmpty()) return;
    all.addAll(more); // Two messages that waited go as one: with what belongs to either.
    try {
      write(to, all);
    } catch (Exception ex) {
      throw new IOException(ex);
    }
  }

  void deleteNote(String note) {
    File[] all = root().listFiles();
    if (all != null) for (File f : all) if (f.getName().equals(note) || f.getName().startsWith(note + "-")) delete(f); // Its messages' too.
  }

  void deleteAll() {
    delete(root());
  }

  /** Same time limit as saved audio: a week, then only the note's text stays (not for a note still queued). */
  void prune() {
    File[] notes = root().listFiles();
    long weekAgo = System.currentTimeMillis() - 7L * 86_400_000L;
    java.util.Set<String> queued = null;
    for (int i = 0; notes != null && i < notes.length; i++)
      if (!notes[i].getName().equals("pending") && notes[i].lastModified() < weekAgo) {
        if (queued == null) queued = Outbox.queuedRecordings(context);
        if (!queued.contains(notes[i].getName())) delete(notes[i]);
      }
  }

  /** "Attached: pasted text (1,234 characters): "…"; image photo.jpg; PDF offer.pdf" */
  String summary(String note) {
    List<Item> items = of(note);
    if (items.isEmpty()) return "";
    StringBuilder s = new StringBuilder("The user attached:");
    for (Item i : items) {
      s.append("\n- ");
      switch (i.kind()) {
        case "text" -> {
          String text = readText(note, i);
          s.append("pasted text (").append(text.length()).append(" characters): \"")
              .append(text.length() > 300 ? text.substring(0, 300) + "…" : text).append("\"");
        }
        case "image" -> s.append("an image (").append(i.name()).append(")");
        case "pdf" -> s.append("a PDF (").append(i.name()).append(")");
        default -> s.append("a file (").append(i.name()).append(")");
      }
    }
    return s.toString();
  }

  /** The pasted texts, for the assistant. */
  List<String> pasted(String note) {
    List<String> out = new ArrayList<>();
    for (Item i : of(note)) if (i.kind().equals("text")) out.add(readText(note, i));
    return out;
  }

  /** A file as bytes, for the assistant. */
  record Binary(String kind, String name, String mimeType, byte[] data, File file, JSONObject recording, java.util.function.IntConsumer progress) {
    Binary(String kind, String name, String mimeType, byte[] data) {
      this(kind, name, mimeType, data, null);
    }

    Binary(String kind, String name, String mimeType, byte[] data, File file) {
      this(kind, name, mimeType, data, file, null, null);
    }

    /** recording: a recording of the screen, and what goes into the message about it; progress: hears how much of it went, %. */
    boolean screen() {
      return recording != null;
    }

    /** Its bytes: from memory, or a large one from its file. */
    InputStream open() throws IOException {
      return file != null ? new java.io.FileInputStream(file) : new java.io.ByteArrayInputStream(data);
    }

    long size() {
      return file != null ? file.length() : data.length;
    }

    boolean image() {
      return kind.equals("image");
    }

    /** The name with the extension its bytes have (images are stored as JPEG). */
    String fileName() {
      String ext = image() ? ".jpg" : ".pdf";
      if (screen()) return name;
      String base = name.replaceAll("[^A-Za-z0-9._-]", "_");
      if (kind.equals("file")) return base; // Named right already.
      return base.toLowerCase().endsWith(ext) ? base : base.replaceFirst("\\.[A-Za-z0-9]+$", "") + ext;
    }
  }

  /** Images, then the other files: what goes to the assistant as files. */
  List<Binary> binaries(String note) throws IOException {
    List<Binary> images = new ArrayList<>(), others = new ArrayList<>();
    for (Item i : of(note)) {
      if (i.kind().equals("text")) continue;
      byte[] data = Files.readAllBytes(new File(folder(note), i.file()).toPath());
      if (i.kind().equals("image")) images.add(new Binary("image", i.name(), "image/jpeg", data));
      else if (i.kind().equals("pdf")) others.add(new Binary("pdf", i.name(), "application/pdf", data));
      else others.add(new Binary("file", i.name(), "text/plain", data));
    }
    images.addAll(others);
    return images;
  }

  /** Message parts for the model: text inline, images and PDFs as base64. */
  JSONArray parts(String note) throws Exception {
    JSONArray parts = new JSONArray();
    for (Item i : of(note)) {
      File f = new File(folder(note), i.file());
      switch (i.kind()) {
        case "image" ->
            parts.put(
                new JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        new JSONObject()
                            .put(
                                "url",
                                "data:image/jpeg;base64,"
                                    + Base64.getEncoder().encodeToString(Files.readAllBytes(f.toPath())))));
        case "pdf" ->
            parts.put(
                new JSONObject()
                    .put("type", "file")
                    .put(
                        "file",
                        new JSONObject()
                            .put("filename", i.name())
                            .put(
                                "file_data",
                                "data:application/pdf;base64,"
                                    + Base64.getEncoder().encodeToString(Files.readAllBytes(f.toPath())))));
        default ->
            parts.put(
                new JSONObject()
                    .put("type", "text")
                    .put(
                        "text",
                        "<attachment name=\""
                            + i.name().replace("\"", "'")
                            + "\">\n"
                            + readText(note, i)
                            + "\n</attachment>"));
      }
    }
    return parts;
  }

  private String readText(String note, Item i) {
    try {
      String text = new String(Files.readAllBytes(new File(folder(note), i.file()).toPath()), StandardCharsets.UTF_8);
      return text.length() > MAX_TEXT ? text.substring(0, (int) MAX_TEXT) : text;
    } catch (IOException ex) {
      return "";
    }
  }

  /** Also used by the device tests to attach bytes directly. */
  void add(String kind, String name, byte[] data, String suffix) throws Exception {
    if (data.length > MAX_FILE) throw new IOException(tr("This file is too large (at most 10 MB)."));
    synchronized (Attachments.class) { // Not while a message takes along what waits.
      put(PENDING, kind, name, data, suffix, "", "");
    }
  }

  private void put(String note, String kind, String name, byte[] data, String suffix, String chat, String from) throws Exception {
    File f = folder(note);
    List<Item> list = read(f);
    if (list.size() >= MAX_ITEMS) throw new IOException(tr("At most %1$d attachments at once.", MAX_ITEMS));
    f.mkdirs();
    String file = System.currentTimeMillis() + "-" + list.size() + suffix;
    try (FileOutputStream out = new FileOutputStream(new File(f, file))) {
      out.write(data);
    }
    String called = name.isBlank() ? kind : name;
    for (int n = 2; kind.equals("image") && named(list, called); n++) called = name + " " + n; // What didn't get through is told by name.
    list.add(new Item(kind, called, file, data.length, false, chat, from));
    write(f, list);
  }

  private static boolean named(List<Item> list, String name) {
    return list.stream().anyMatch(i -> i.name().equals(name));
  }

  private static byte[] shrink(byte[] data) throws IOException {
    BitmapFactory.Options bounds = new BitmapFactory.Options();
    bounds.inJustDecodeBounds = true;
    BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
    // At most 1600 wide and 8000 tall: a long screenshot of a whole listing stays readable.
    int scale = 1;
    while (bounds.outWidth / scale > 3200 || bounds.outHeight / scale > 16000) scale *= 2;
    BitmapFactory.Options options = new BitmapFactory.Options();
    options.inSampleSize = scale;
    Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
    if (bitmap == null) throw new IOException(tr("Could not read this image."));
    return jpeg(bitmap);
  }

  private static byte[] jpeg(Bitmap bitmap) {
    float f = Math.min(1f, Math.min(1600f / bitmap.getWidth(), 8000f / bitmap.getHeight()));
    if (f < 1f)
      bitmap =
          Bitmap.createScaledBitmap(
              bitmap, Math.round(bitmap.getWidth() * f), Math.round(bitmap.getHeight() * f), true);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out);
    return out.toByteArray();
  }

  /** A picture that waits, small, for the list; null when it can't be read. */
  Bitmap small(Item item, int px) {
    String path = new File(folder("pending"), item.file()).getPath();
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(path, o);
    o.inJustDecodeBounds = false;
    o.inSampleSize = Math.max(1, Integer.highestOneBit(Math.max(1, Math.min(o.outWidth, o.outHeight) / px)));
    return BitmapFactory.decodeFile(path, o);
  }

  String displayName(Uri uri) {
    try (Cursor c = context.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst()) return c.getString(0);
    } catch (Exception ignored) {
      /* Fall back to the last part of the address. */
    }
    String last = uri.getLastPathSegment();
    return last == null ? "file" : last;
  }

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[16384];
    for (int n; (n = in.read(buffer)) > 0; ) {
      out.write(buffer, 0, n);
      if (out.size() > MAX_FILE) throw new IOException(tr("This file is too large (at most 10 MB)."));
    }
    return out.toByteArray();
  }

  static List<Item> read(File folder) {
    List<Item> out = new ArrayList<>();
    try {
      JSONArray a = new JSONArray(new String(Files.readAllBytes(new File(folder, "items.json").toPath()), StandardCharsets.UTF_8));
      for (int i = 0; i < a.length(); i++) out.add(Item.of(a.getJSONObject(i)));
    } catch (Exception ignored) {
      /* No attachments. */
    }
    return out;
  }

  static void write(File folder, List<Item> list) throws Exception {
    JSONArray a = new JSONArray();
    for (Item i : list) a.put(i.json());
    folder.mkdirs();
    Files.write(new File(folder, "items.json").toPath(), a.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static void delete(File f) {
    File[] children = f.listFiles();
    for (int i = 0; children != null && i < children.length; i++) delete(children[i]);
    f.delete();
  }
}
