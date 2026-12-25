package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

/**
 * Add something to the recording going on (or the next one): paste what you copied, or attach a
 * file. A sheet over the app you are in, so Android lets the app read the clipboard; recording
 * goes on behind it. The clipboard is read only when you tap Paste: Android announces every read.
 */
public final class AttachActivity extends Activity {
  private static final int PICK = 1;
  /** It is on the screen: the window over other apps makes room. */
  static volatile boolean open;

  private Ui ui;
  private Attachments attachments;
  private LinearLayout list;
  private TextView wrong;
  private Button files, paste;

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    Ui.theme(this);
    I18n.init(this);
    ui = new Ui(this);
    attachments = new Attachments(this);
    LinearLayout root = ui.vertical();
    root.setPadding(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(18));
    root.setBackground(ui.shape(Ui.BG, 0, 24));
    LinearLayout head = ui.horizontal();
    head.setGravity(Gravity.CENTER_VERTICAL);
    head.addView(ui.title(tr("Attach something"), 19), new LinearLayout.LayoutParams(0, -2, 1));
    ImageView close = new ImageView(this);
    close.setImageResource(R.drawable.i_close);
    close.setColorFilter(Ui.MUTED);
    close.setPadding(ui.dp(12), ui.dp(12), ui.dp(4), ui.dp(12));
    close.setContentDescription(tr("Close"));
    close.setOnClickListener(v -> finish());
    head.addView(close, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
    root.addView(head);
    list = ui.add(root, ui.vertical(), 4);
    wrong = ui.add(root, ui.text("", 14, Ui.WARN), 8);
    files = ui.add(root, ui.button(tr("Pictures or files"), Ui.Kind.PRIMARY, v -> pick()), 12);
    files.setMinHeight(ui.dp(54));
    paste = ui.add(root, ui.button(tr("Paste what you copied"), Ui.Kind.OUTLINE, v -> paste()), 10);
    paste.setMinHeight(ui.dp(54));
    ui.add(root, ui.text(tr("It goes along with the next thing you send."), 13, Ui.MUTED), 12);
    ScrollView scroll = new ScrollView(this);
    scroll.addView(root);
    setContentView(scroll);
    getWindow().setLayout(getResources().getDisplayMetrics().widthPixels - ui.dp(16), ViewGroup.LayoutParams.WRAP_CONTENT);
    getWindow().setGravity(Gravity.BOTTOM);
    render("");
  }

  @Override
  protected void onStart() {
    super.onStart();
    open = true;
    ChatHub.get(this).changed();
  }

  @Override
  protected void onStop() {
    super.onStop();
    open = false;
    ChatHub.get(this).changed();
  }

  private String clipboardText() {
    ClipData data = getSystemService(ClipboardManager.class).getPrimaryClip();
    if (data == null || data.getItemCount() == 0) return "";
    CharSequence t = data.getItemAt(0).coerceToText(this);
    return t == null ? "" : t.toString().trim();
  }

  private void paste() {
    try {
      attachments.addText(clipboardText());
      added();
    } catch (Exception ex) {
      render(DictationService.friendly(ex));
    }
  }

  /** It's in: back to where you were, where the paperclip shows how many there are. */
  private void added() {
    Toast.makeText(this, tr("Added"), Toast.LENGTH_SHORT).show();
    ChatHub.get(this).changed();
    finish();
  }

  private void pick() {
    Intent intent =
        new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"image/*", "application/pdf", "text/*"});
    try {
      // The floating panels go while the picker is open: some pickers take no taps under them.
      ChatService.picking(true);
      startActivityForResult(intent, PICK);
    } catch (Exception ex) {
      ChatService.picking(false);
      Toast.makeText(this, tr("No app to pick files with."), Toast.LENGTH_LONG).show();
    }
  }

  @Override
  protected void onResume() {
    super.onResume();
    if (ChatService.picking) ChatService.picking(false); // Back from the picker.
  }

  @Override
  protected void onDestroy() {
    if (ChatService.picking) ChatService.picking(false);
    super.onDestroy();
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request != PICK || result != RESULT_OK || data == null) return;
    List<Uri> picked = new ArrayList<>();
    ClipData several = data.getClipData();
    for (int i = 0; several != null && i < several.getItemCount(); i++) if (several.getItemAt(i).getUri() != null) picked.add(several.getItemAt(i).getUri());
    if (picked.isEmpty() && data.getData() != null) picked.add(data.getData());
    if (picked.isEmpty()) return;
    files.setEnabled(false);
    paste.setEnabled(false);
    files.setText(tr("One moment…"));
    new Thread(
            () -> {
              // Each by itself: one that can't be read is named, and doesn't take the others with it.
              StringBuilder failed = new StringBuilder();
              for (Uri u : picked)
                try {
                  attachments.addFile(u);
                } catch (Exception ex) {
                  failed.append(failed.length() == 0 ? "" : "\n").append(attachments.displayName(u)).append(": ").append(DictationService.friendly(ex));
                }
              runOnUiThread(
                  () -> {
                    if (failed.length() == 0) {
                      added();
                      return;
                    }
                    files.setEnabled(true);
                    paste.setEnabled(true);
                    files.setText(tr("Pictures or files"));
                    render(failed.toString());
                  });
            },
            "attach")
        .start();
  }

  /** What is attached so far; why something isn't. */
  private void render(String why) {
    wrong.setText(why);
    wrong.setVisibility(why.isEmpty() ? View.GONE : View.VISIBLE);
    list.removeAllViews();
    List<Attachments.Item> items = attachments.pending();
    for (Attachments.Item item : items) {
      LinearLayout row = ui.horizontal();
      row.setGravity(Gravity.CENTER_VERTICAL);
      ImageView sign = new ImageView(this);
      android.graphics.Bitmap small = item.kind().equals("image") ? attachments.small(item, ui.dp(44)) : null;
      if (small != null) {
        sign.setImageBitmap(small);
        sign.setScaleType(ImageView.ScaleType.CENTER_CROP);
      } else {
        sign.setImageResource(R.drawable.i_clip);
        sign.setColorFilter(Ui.MUTED);
        sign.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
      }
      sign.setBackground(ui.shape(Ui.PANEL, 0, 10));
      sign.setClipToOutline(true);
      LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44));
      at.rightMargin = ui.dp(12);
      row.addView(sign, at);
      TextView name = ui.text(item.name(), 15, Ui.INK);
      name.setMaxLines(2);
      name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
      row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
      ImageView remove = new ImageView(this);
      remove.setImageResource(R.drawable.i_close);
      remove.setColorFilter(Ui.MUTED);
      remove.setPadding(ui.dp(12), ui.dp(12), ui.dp(4), ui.dp(12));
      remove.setContentDescription(tr("Remove %1$s", item.name()));
      remove.setOnClickListener(
          v -> {
            try {
              attachments.remove(item);
              render("");
            } catch (Exception ex) {
              render(DictationService.friendly(ex));
            }
          });
      row.addView(remove, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
      ui.add(list, row, 8);
    }
    ChatHub.get(this).changed();
  }
}
