package dev.local.sharebridge;

import android.app.Activity;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/** Settings, opened from the ⋮ menu. Pixel-style list. */
public class SettingsActivity extends Activity {
    private M3 m;
    private LinearLayout col;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        m = new M3(this);
        LinearLayout root = m.window(true);
        m.topBar(root, getString(R.string.settings), true, 0, null);
        col = m.scrollBody(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }

    private void render() {
        col.removeAllViews();

        m.listItem(col, 0, getString(R.string.device_name), Prefs.deviceName(this), null, v -> editName());
        m.listItem(col, 0, getString(R.string.who_can_share), Prefs.modeSummary(this), null,
                v -> startActivity(new Intent(this, VisibilityActivity.class)));

        m.sectionHeader(col, getString(R.string.section_receive));
        Switch auto = m.switchView(Prefs.autoAccept(this));
        auto.setOnCheckedChangeListener((b, on) -> Prefs.setAutoAccept(this, on));
        m.listItem(col, 0, getString(R.string.auto_accept), getString(R.string.auto_accept_desc), auto, v -> auto.toggle());
        m.listItem(col, 0, getString(R.string.save_location), ReceiveService.SAVE_DIR, null, null);

        m.sectionHeader(col, getString(R.string.section_sound));
        Switch snd = m.switchView(Prefs.sounds(this));
        snd.setOnCheckedChangeListener((b, on) -> {
            Prefs.setSounds(this, on);
            if (on) Sounds.received(this);
        });
        m.listItem(col, 0, getString(R.string.transfer_sound), getString(R.string.transfer_sound_desc), snd, v -> snd.toggle());

        m.sectionHeader(col, getString(R.string.section_quick_settings));
        m.listItem(col, 0, getString(R.string.add_tile), getString(R.string.add_tile_desc), null, v -> addTile());

        m.sectionHeader(col, getString(R.string.section_background));
        PowerManager pm = getSystemService(PowerManager.class);
        boolean ignoring = pm.isIgnoringBatteryOptimizations(getPackageName());
        m.listItem(col, 0, getString(R.string.battery_opt), getString(ignoring ? R.string.battery_opt_on : R.string.battery_opt_off), null, v -> {
            if (ignoring) return;
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        });
        m.listItem(col, 0, getString(R.string.app_info), getString(R.string.app_info_desc), null, v -> startActivity(
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));

        m.sectionHeader(col, getString(R.string.section_about));
        m.paragraph(col, getString(R.string.about_text));
    }

    private void editName() {
        MainActivity.Sheet s = new MainActivity.Sheet(this, m, getString(R.string.device_name));
        m.paragraph(s.body, getString(R.string.device_name_desc));
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setText(Prefs.deviceName(this));
        input.setSelectAllOnFocus(true);
        input.setTextColor(m.onSurface);
        input.setBackground(m.rounded(m.surfaceHigh, 16));
        input.setPadding(m.dp(16), m.dp(14), m.dp(16), m.dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(m.dp(20), m.dp(8), m.dp(20), 0);
        s.body.addView(input, lp);
        s.buttons(getString(R.string.cancel), s::dismiss, getString(R.string.save), () -> {
            String name = input.getText().toString().trim();
            s.dismiss();
            if (name.isEmpty()) return;
            Prefs.setDeviceName(this, name);
            Visibility.apply(this);
            render();
        });
        s.show();
        input.requestFocus();
    }

    private void addTile() {
        StatusBarManager sbm = getSystemService(StatusBarManager.class);
        try {
            sbm.requestAddTileService(new ComponentName(this, ShareTileService.class), "PleShere",
                    Icon.createWithResource(this, R.drawable.ic_stat), getMainExecutor(), result -> {
                        String msg = result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ? getString(R.string.tile_added)
                                : result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ? getString(R.string.tile_already)
                                : getString(R.string.tile_manual);
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                    });
        } catch (Exception e) {
            Toast.makeText(this, R.string.tile_manual, Toast.LENGTH_LONG).show();
        }
    }
}
