package app.driftdictation;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

/** Android's question whether the phone's own sound may be recorded; it asks each time. */
public final class PhoneSoundActivity extends Activity {
  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    if (state != null) return;
    try {
      startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()), 1);
    } catch (RuntimeException ex) {
      ChatHub hub = ChatHub.get(this);
      if (hub.now != null) hub.now.phoneNote = I18n.tr("The phone's sound can't be used (%1$s). The microphone goes on.", String.valueOf(ex.getMessage()));
      hub.changed();
      finishAndRemoveTask();
    }
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    ChatService.allowed(this, result, result == RESULT_OK ? data : null);
    finishAndRemoveTask();
  }
}
