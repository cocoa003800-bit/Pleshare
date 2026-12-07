package dev.local.sharebridge;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;

/**
 * Quick Settings tile. Tap: turn receiving on (last used mode) / off.
 * Long-press: the system opens {@link VisibilityActivity} (QS_TILE_PREFERENCES).
 */
public class ShareTileService extends TileService {
    @Override
    public void onStartListening() {
        update();
    }

    @Override
    public void onClick() {
        int mode = Prefs.mode(this);
        if (mode == Prefs.MODE_OFF) {
            int next = Prefs.lastOnMode(this);
            Prefs.setMode(this, next, next == Prefs.MODE_EVERYONE && Prefs.timerOn(this) ? Prefs.timerMinutes(this) : 0);
        } else {
            Prefs.setMode(this, Prefs.MODE_OFF, 0);
        }
        if (!Visibility.apply(this)) {
            // Starting the foreground service from the tile was refused: open the app, which starts it.
            Log.w(ReceiveService.TAG, "tile start refused, opening the app");
            Intent i = new Intent(this, VisibilityActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE));
        }
        update();
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        int mode = Prefs.mode(this);
        t.setIcon(Icon.createWithResource(this, R.drawable.ic_stat));
        t.setLabel("PleShere");
        t.setState(mode == Prefs.MODE_OFF ? Tile.STATE_INACTIVE : Tile.STATE_ACTIVE);
        t.setSubtitle(Prefs.modeSummary(this));
        t.setStateDescription(Prefs.modeSummary(this));
        t.updateTile();
    }
}
