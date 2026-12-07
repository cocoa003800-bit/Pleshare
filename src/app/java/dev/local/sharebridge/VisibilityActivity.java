package dev.local.sharebridge;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.util.List;
import java.util.Set;

/**
 * "나에게 공유할 수 있는 대상" — opened by long-pressing the Quick Settings tile, from the home pill and
 * from settings. Changes apply immediately.
 */
public class VisibilityActivity extends Activity {
    private static final int[] TIMER_CHOICES = {10, 30, 60};
    private static final int REQ_CONTACTS = 3;

    private M3 m;
    private LinearLayout col;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            render();
            handler.postDelayed(this, 30_000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        m = new M3(this);
        LinearLayout root = m.window(true);
        m.topBar(root, getString(R.string.who_can_share), true, 0, null);
        col = m.scrollBody(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
    }

    private void select(int mode) {
        if (mode == Prefs.MODE_CONTACTS
                && checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.READ_CONTACTS}, REQ_CONTACTS);
        }
        Prefs.setMode(this, mode, mode == Prefs.MODE_EVERYONE && Prefs.timerOn(this) ? Prefs.timerMinutes(this) : 0);
        Visibility.apply(this);
        render();
    }

    private void render() {
        int mode = Prefs.mode(this);
        col.removeAllViews();
        m.paragraph(col, getString(R.string.visibility_intro, Prefs.deviceName(this)));

        option(Prefs.MODE_OFF, getString(R.string.mode_off), getString(R.string.mode_off_desc), mode);
        option(Prefs.MODE_MY_DEVICES, getString(R.string.mode_my_devices), getString(R.string.mode_my_devices_desc), mode);
        option(Prefs.MODE_CONTACTS, getString(R.string.mode_contacts), getString(R.string.mode_contacts_desc), mode);
        option(Prefs.MODE_EVERYONE, getString(R.string.mode_everyone), getString(R.string.mode_everyone_desc), mode);

        if (mode == Prefs.MODE_EVERYONE) renderTimer();
        if (mode == Prefs.MODE_MY_DEVICES || mode == Prefs.MODE_CONTACTS) renderDevices();

        if (mode != Prefs.MODE_OFF && mode != Prefs.MODE_EVERYONE) {
            m.paragraph(col, getString(R.string.visibility_note));
        }
    }

    private void option(int value, String title, String desc, int current) {
        LinearLayout row = m.listItem(col, 0, title, desc, null, v -> select(value));
        row.addView(m.radio(value == current), 0);
        row.getChildAt(0).setPadding(0, 0, m.dp(12), 0);
    }

    private void renderTimer() {
        m.sectionHeader(col, getString(R.string.time_limit));
        long until = Prefs.everyoneUntil(this);
        Switch sw = m.switchView(until > 0);
        sw.setOnCheckedChangeListener((b, on) -> {
            Prefs.setMode(this, Prefs.MODE_EVERYONE, on ? Prefs.timerMinutes(this) : 0);
            Visibility.apply(this);
            render();
        });
        String summary;
        if (until > 0) {
            int before = getSharedPreferences("sharebridge", MODE_PRIVATE).getInt("mode_before_everyone", Prefs.MODE_CONTACTS);
            summary = getString(R.string.timer_summary, getString(R.string.until_time, Prefs.timeOfDay(this, until)),
                    Prefs.modeLabel(this, before));
        } else {
            summary = getString(R.string.timer_off_summary);
        }
        m.listItem(col, 0, getString(R.string.auto_off), summary, sw, v -> sw.toggle());
        if (until <= 0) return;

        LinearLayout chips = new LinearLayout(this);
        chips.setPadding(m.dp(16), m.dp(4), m.dp(16), m.dp(8));
        int current = Prefs.timerMinutes(this);
        boolean custom = true;
        for (int minutes : TIMER_CHOICES) {
            boolean sel = minutes == current;
            if (sel) custom = false;
            chip(chips, formatDuration(this, minutes), sel, v -> setTimer(minutes));
        }
        chip(chips, custom ? formatDuration(this, current) : getString(R.string.custom), custom, v -> askCustomDuration(current));
        col.addView(chips);
    }

    private void chip(LinearLayout parent, String label, boolean sel, android.view.View.OnClickListener l) {
        TextView chip = m.text(label, 14, sel ? m.onSecondaryContainer : m.onSurfaceVariant, true);
        chip.setGravity(Gravity.CENTER);
        chip.setMaxLines(1);
        chip.setBackground(m.ripple(sel ? m.secondaryContainer : m.surface, 10, false));
        chip.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, m.dp(40), 1);
        lp.setMargins(m.dp(4), 0, m.dp(4), 0);
        parent.addView(chip, lp);
    }

    private void setTimer(int minutes) {
        Prefs.setMode(this, Prefs.MODE_EVERYONE, minutes);
        Visibility.apply(this);
        render();
    }

    static String formatDuration(android.content.Context c, int minutes) {
        int h = minutes / 60, mm = minutes % 60;
        if (h == 0) return c.getString(R.string.dur_min, mm);
        return mm == 0 ? c.getString(R.string.dur_hr, h) : c.getString(R.string.dur_hr_min, h, mm);
    }

    /** Hours + minutes wheels for a duration other than the presets. */
    private void askCustomDuration(int current) {
        MainActivity.Sheet s = new MainActivity.Sheet(this, m, getString(R.string.custom_title));
        m.paragraph(s.body, getString(R.string.custom_desc));
        LinearLayout wheels = new LinearLayout(this);
        wheels.setGravity(Gravity.CENTER);
        android.widget.NumberPicker hours = new android.widget.NumberPicker(this);
        hours.setMinValue(0);
        hours.setMaxValue(23);
        hours.setValue(Math.min(23, current / 60));
        android.widget.NumberPicker minutes = new android.widget.NumberPicker(this);
        minutes.setMinValue(0);
        minutes.setMaxValue(59);
        minutes.setValue(current % 60);
        minutes.setFormatter(v -> String.format("%02d", v));
        wheels.addView(hours);
        wheels.addView(m.text(getString(R.string.unit_hours), 16, m.onSurface, false), new LinearLayout.LayoutParams(-2, -2) {{
            setMargins(m.dp(8), 0, m.dp(24), 0);
        }});
        wheels.addView(minutes);
        wheels.addView(m.text(getString(R.string.unit_minutes), 16, m.onSurface, false), new LinearLayout.LayoutParams(-2, -2) {{
            setMargins(m.dp(8), 0, 0, 0);
        }});
        s.body.addView(wheels, new LinearLayout.LayoutParams(-1, -2));
        s.buttons(getString(R.string.cancel), s::dismiss, getString(R.string.apply), () -> {
            int total = hours.getValue() * 60 + minutes.getValue();
            s.dismiss();
            if (total > 0) setTimer(total);
        });
        s.show();
    }

    private void renderDevices() {
        m.sectionHeader(col, getString(R.string.mode_my_devices));
        Set<String> mine = Prefs.myDevices(this);
        if (mine.isEmpty()) m.paragraph(col, getString(R.string.no_devices));
        for (String name : mine) {
            m.listItem(col, R.drawable.ic_phone, name, null, m.pillButton(getString(R.string.remove), false, v -> {
                Prefs.setMyDevice(this, name, false);
                render();
            }), null);
        }
        List<String> recent = Prefs.recentSenders(this);
        recent.removeAll(mine);
        if (!recent.isEmpty()) {
            m.sectionHeader(col, getString(R.string.recent_senders));
            for (String name : recent) {
                m.listItem(col, R.drawable.ic_phone, name, null, m.pillButton(getString(R.string.add), false, v -> {
                    Prefs.setMyDevice(this, name, true);
                    render();
                }), null);
            }
        } else if (mine.isEmpty()) {
            m.paragraph(col, getString(R.string.my_devices_hint));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        render();
    }
}
