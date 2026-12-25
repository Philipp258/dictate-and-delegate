package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.View;

/**
 * For a moment something of the app is visible: only then Android lets a recording start from the
 * tile, a volume key or the window. Nothing to see; it stops a recording that is going on.
 */
public final class RecordActivity extends Activity {
  /** Extra: the assistant it's for (Chat.NOBODY none), by the volume key that started it. */
  static final String ASSISTANT = "assistant";

  /** Extra: the chat it goes on in. */
  static final String GO_ON = "goOn";

  private boolean sent;

  static void start(Context c, int assistant, String goOn) {
    c.startActivity(new Intent(c, RecordActivity.class).putExtra(ASSISTANT, assistant).putExtra(GO_ON, goOn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
  }

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    I18n.init(this);
    setContentView(new View(this));
    getWindow().setLayout(1, 1);
  }

  @Override
  public void onWindowFocusChanged(boolean focused) {
    super.onWindowFocusChanged(focused);
    if (!focused || sent) return;
    sent = true;
    ChatHub hub = ChatHub.get(this);
    ChatHub.Recording r = hub.now;
    if (r != null && !r.stopped) {
      hub.stop("");
      finishAndRemoveTask();
    } else if (r != null) hub.next(this::begin); // The last one is still writing down its end: this is the next one.
    else begin();
  }

  private void begin() {
    ChatHub hub = ChatHub.get(this);
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      openApp(null, null);
      return;
    }
    // Without a key or an account there is no point in recording: say so before you start speaking.
    if (!hub.blocked().isEmpty()) {
      openApp(Cloud.on() ? "cloud" : "key", hub.blocked());
      return;
    }
    // Without the permission to show over other apps the recording is shown in the app.
    boolean over = android.provider.Settings.canDrawOverlays(this);
    try {
      ChatService.start(this, getIntent().getIntExtra(ASSISTANT, Chat.NOBODY), getIntent().getStringExtra(GO_ON));
    } catch (RuntimeException ex) {
      openApp(null, tr("Android didn't let the recording start: %1$s", String.valueOf(ex.getMessage())));
      return;
    }
    if (!over) startActivity(ChatActivity.open(this, "").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    finishAndRemoveTask();
  }

  /** Opens the app, on a given page with a message when there is one (the key is missing). */
  private void openApp(String page, String message) {
    Intent intent = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    MainActivity.handoffMessage = message;
    if (page != null) intent.putExtra("open", page);
    startActivity(intent);
    finishAndRemoveTask();
  }
}
