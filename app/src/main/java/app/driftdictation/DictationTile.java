package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.PendingIntent;
import android.content.*;
import android.service.quicksettings.*;

/** The tile opens a brief visible bridge for Android's microphone while-in-use permission. */
public final class DictationTile extends TileService {
  static void refresh(Context context) {
    requestListeningState(context, new ComponentName(context, DictationTile.class));
  }

  /** Dictate & Delegate only suggests adding the tile until it is there. */
  @Override
  public void onTileAdded() {
    getSharedPreferences("settings", 0).edit().putBoolean("tileAdded", true).apply();
  }

  @Override
  public void onTileRemoved() {
    getSharedPreferences("settings", 0).edit().putBoolean("tileAdded", false).apply();
  }

  @Override
  public void onStartListening() {
    update();
  }

  private void update() {
    I18n.init(this);
    Tile tile = getQsTile();
    if (tile == null) return;
    boolean recording = ChatHub.get(this).now != null;
    tile.setLabel(tr("Dictate & Delegate"));
    tile.setSubtitle(recording ? tr("Tap to stop") : tr("Tap to record"));
    tile.setState(recording ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
    tile.setContentDescription(recording ? tr("Stop recording") : tr("Start recording"));
    tile.updateTile();
  }

  @Override
  public void onClick() {
    super.onClick();
    I18n.init(this);
    Runnable open =
        () ->
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    31,
                    new Intent(this, RecordActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    if (isLocked()) unlockAndRun(open);
    else open.run();
  }
}
