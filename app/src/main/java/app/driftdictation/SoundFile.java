package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;

/**
 * A recording's sound as a file (FLAC: nothing is lost, about half the size), for another app or an
 * assistant. As a provider it hands the file to the app you chose, and to no other.
 */
public final class SoundFile extends ContentProvider {
  static final String TYPE = "audio/flac";
  /** What an assistant's service takes. */
  static final long MOST = 90_000_000;

  private static final class Cancelled extends RuntimeException {}

  private static File folder(Context c) {
    return new File(c.getCacheDir(), "shared");
  }

  static boolean kept(Context c, String id) {
    try {
      return new AudioArchive(c).get(id) != null;
    } catch (Exception ex) {
      return false;
    }
  }

  /** "31:02" */
  static String length(Context c, String id) {
    try {
      File pcm = new AudioArchive(c).get(id);
      return ChatRow.clock(pcm == null ? 0 : pcm.length() * 1000 / AudioFiles.BYTES_PER_SECOND);
    } catch (Exception ex) {
      return "?";
    }
  }

  /** Makes the file; not on the main thread. percent: how far it is. */
  static File make(Context c, String id, IntConsumer percent) throws IOException {
    File pcm = new AudioArchive(c).get(id);
    if (pcm == null) throw new IOException(tr("The sound of this recording isn't kept any more."));
    HistoryEntry e = DictationService.load(c, id);
    File dir = new File(folder(c), java.util.UUID.randomUUID().toString());
    File[] old = folder(c).listFiles();
    // The app it went to may read it for a while.
    if (old != null) for (File d : old) if (d.lastModified() < System.currentTimeMillis() - 24 * 3600_000L) clear(d);
    if (!dir.mkdirs()) throw new IOException(tr("Dictate & Delegate couldn't read or write its files. Check available storage, then retry."));
    File out = new File(dir, "recording-" + new SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.ROOT).format(new Date(e == null ? pcm.lastModified() : NoteFlow.recordedAt(e.json))) + ".flac");
    long samples = Math.max(1, pcm.length() / 2);
    int[] last = {-1};
    try (OutputStream to = new BufferedOutputStream(new FileOutputStream(out), 1 << 16)) {
      Flac.encode(pcm, to, n -> {
        int p = (int) (n * 100L / samples);
        if (p != last[0]) percent.accept(last[0] = p);
      });
    } catch (IOException | RuntimeException ex) {
      clear(dir);
      throw ex;
    }
    return out;
  }

  private static void clear(File dir) {
    File[] files = dir.listFiles();
    if (files != null) for (File f : files) f.delete();
    //noinspection ResultOfMethodCallIgnored
    dir.delete();
  }

  /** Where to: an assistant, or another app. done: something was sent to an assistant. */
  static void choose(Activity a, String id, Runnable done) {
    if (!kept(a, id)) {
      wrong(a, tr("The sound of this recording isn't kept any more."));
      return;
    }
    List<Integer> to = new ArrayList<>();
    List<String> names = new ArrayList<>();
    for (int i : Assistants.ready(a))
      if (Link.accepts(a, i, "files")) {
        to.add(i);
        names.add(Assistants.name(a, i));
      }
    if (to.isEmpty()) {
      toApp(a, id);
      return;
    }
    names.add(tr("Another app…"));
    new AlertDialog.Builder(a)
        .setTitle(tr("Share the sound") + " · " + length(a, id))
        .setItems(names.toArray(new String[0]), (d, w) -> {
          if (w >= to.size()) toApp(a, id);
          else {
            ChatHub.get(a).giveSound(id, to.get(w));
            done.run();
          }
        })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private static void toApp(Activity a, String id) {
    boolean[] off = {false};
    AlertDialog busy = new AlertDialog.Builder(a).setMessage(tr("Getting the sound ready…")).setNegativeButton(tr("Cancel"), (d, w) -> off[0] = true).setOnCancelListener(d -> off[0] = true).show();
    Context app = a.getApplicationContext();
    new Thread(
            () -> {
              try {
                File f = make(app, id, p -> {
                  if (off[0]) throw new Cancelled();
                  a.runOnUiThread(() -> busy.setMessage(tr("Getting the sound ready…") + " " + p + " %"));
                });
                a.runOnUiThread(() -> {
                  if (off[0] || a.isDestroyed()) return;
                  busy.dismiss();
                  Uri u = new Uri.Builder().scheme("content").authority(app.getPackageName() + ".sound").appendPath(f.getParentFile().getName()).appendPath(f.getName()).build();
                  Intent send = new Intent(Intent.ACTION_SEND).setType(TYPE).putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                  send.setClipData(ClipData.newRawUri(f.getName(), u));
                  try {
                    a.startActivity(Intent.createChooser(send, null));
                  } catch (RuntimeException ex) {
                    wrong(a, DictationService.friendly(ex));
                  }
                });
              } catch (Cancelled no) {
                /* As wished. */
              } catch (Exception ex) {
                a.runOnUiThread(() -> {
                  if (a.isDestroyed()) return;
                  busy.dismiss();
                  wrong(a, DictationService.friendly(ex));
                });
              }
            },
            "sound-file")
        .start();
  }

  private static void wrong(Activity a, String why) {
    new AlertDialog.Builder(a).setTitle(tr("The sound couldn't be shared")).setMessage(why).setPositiveButton(tr("OK"), null).show();
  }

  // ------------------------------------------------------------------ the provider

  private File file(Uri u) throws FileNotFoundException {
    List<String> p = u.getPathSegments();
    if (p.size() != 2 || !p.get(0).matches("[a-f0-9-]{36}") || !p.get(1).matches("recording-[0-9-]+\\.flac")) throw new FileNotFoundException();
    File f = new File(new File(folder(getContext()), p.get(0)), p.get(1));
    if (!f.isFile()) throw new FileNotFoundException();
    return f;
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
    if (!"r".equals(mode)) throw new FileNotFoundException("read only");
    return ParcelFileDescriptor.open(file(u), ParcelFileDescriptor.MODE_READ_ONLY);
  }

  @Override
  public Cursor query(Uri u, String[] columns, String where, String[] args, String order) {
    String[] of = columns == null ? new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : columns;
    MatrixCursor c = new MatrixCursor(of, 1);
    try {
      File f = file(u);
      Object[] row = new Object[of.length];
      for (int i = 0; i < of.length; i++) row[i] = of[i].equals(OpenableColumns.DISPLAY_NAME) ? f.getName() : of[i].equals(OpenableColumns.SIZE) ? (Object) f.length() : null;
      c.addRow(row);
    } catch (FileNotFoundException gone) {
      /* No row. */
    }
    return c;
  }

  @Override
  public String getType(Uri u) {
    return TYPE;
  }

  @Override
  public Uri insert(Uri u, ContentValues v) {
    throw new UnsupportedOperationException();
  }

  @Override
  public int delete(Uri u, String where, String[] args) {
    throw new UnsupportedOperationException();
  }

  @Override
  public int update(Uri u, ContentValues v, String where, String[] args) {
    throw new UnsupportedOperationException();
  }
}
