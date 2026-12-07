package dev.local.sharebridge;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import dev.local.sharebridge.core.InboundSession;
import dev.local.sharebridge.core.OutboundSession;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Home: nearby devices on a radar. Tap one, pick what to send. Settings live behind the ⋮ menu. */
public class MainActivity extends Activity implements NearbyDevices.Listener, SendFlow.Host {
    private static final int REQ_FILES = 10, REQ_MEDIA = 11;

    private M3 m;
    private RadarView radar;
    private ConstellationView backdrop;
    private TextView statusText;
    private TextView hint;
    private TextView visibilityLabel;
    private NearbyDevices nearby;
    private NearbyDevices.Device target;
    private final Set<Integer> shownRequests = new HashSet<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        m = new M3(this);
        LinearLayout root = m.window(false);
        LinearLayout bar = m.topBar(root, "PleShere", false, R.drawable.ic_more_vert, null);
        View more = bar.getChildAt(bar.getChildCount() - 1);
        more.setOnClickListener(v -> showMenu(more));

        // "who can share with me" pill
        LinearLayout pill = new LinearLayout(this);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(m.dp(16), m.dp(10), m.dp(12), m.dp(10));
        pill.setBackground(m.ripple(m.surface, 24, false));
        pill.addView(m.icon(R.drawable.ic_visibility, m.onSurfaceVariant, 20));
        visibilityLabel = m.text("", 15, m.onSurface, false);
        visibilityLabel.setPadding(m.dp(10), 0, m.dp(6), 0);
        pill.addView(visibilityLabel);
        pill.addView(m.icon(R.drawable.ic_chevron_right, m.onSurfaceVariant, 20));
        pill.setOnClickListener(v -> startActivity(new Intent(this, VisibilityActivity.class)));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
        plp.gravity = Gravity.CENTER_HORIZONTAL;
        plp.topMargin = m.dp(4);
        root.addView(pill, plp);

        FrameLayout stage = new FrameLayout(this);
        backdrop = new ConstellationView(this, m);
        stage.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
        radar = new RadarView(this, m);
        radar.setCenterLabel(M3.ellipsize(Prefs.deviceName(this), 16));
        radar.setOnDeviceClick(this::chooseWhatToSend);
        stage.addView(radar, m.centered(-1, -2));
        root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));

        statusText = m.text("", 16, m.onSurface, true);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(m.dp(24), 0, m.dp(24), m.dp(4));
        root.addView(statusText, new LinearLayout.LayoutParams(-1, -2));
        hint = m.text("", 14, m.onSurfaceVariant, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(m.dp(24), 0, m.dp(24), m.dp(28));
        root.addView(hint, new LinearLayout.LayoutParams(-1, -2));

        nearby = new NearbyDevices(this, this);

        List<String> missing = new ArrayList<>();
        for (String p : new String[] {Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]), 1);
        if (Prefs.receiveEnabled(this) && !ReceiveService.isRunning()) ReceiveService.start(this);
    }

    private void showMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, getString(R.string.settings));
        pm.getMenu().add(0, 2, 1, getString(R.string.who_can_share));
        pm.getMenu().add(0, 3, 2, getString(R.string.menu_rescan));
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) startActivity(new Intent(this, SettingsActivity.class));
            else if (item.getItemId() == 2) startActivity(new Intent(this, VisibilityActivity.class));
            else nearby.restart();
            return true;
        });
        pm.show();
    }

    // ------------------------------------------------------------------ radar

    @Override
    public void onDevicesChanged() {
        radar.setDevices(nearby.list());
        refresh();
    }

    @Override public void redraw() { radar.invalidate(); }

    private boolean statusFromSend;

    @Override public void status(String s) {
        statusFromSend = true;
        statusText.setText(s);
    }

    private void chooseWhatToSend(NearbyDevices.Device d) {
        if (d.state == NearbyDevices.CONNECTING || d.state == NearbyDevices.WAITING || d.state == NearbyDevices.SENDING) return;
        target = d;
        Sheet s = new Sheet(this, m, getString(R.string.send_to, d.name));
        m.listItem(s.body, R.drawable.ic_image, getString(R.string.photos_videos), null, null, v -> {
            s.dismiss();
            pickMedia();
        });
        m.listItem(s.body, R.drawable.ic_file, getString(R.string.files), null, null, v -> {
            s.dismiss();
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_FILES);
        });
        m.listItem(s.body, R.drawable.ic_text, getString(R.string.text_or_link), null, null, v -> {
            s.dismiss();
            askText();
        });
        s.show();
    }

    private void pickMedia() {
        try {
            startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES)
                    .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, Math.min(100, MediaStore.getPickImagesMaxLimit())), REQ_MEDIA);
        } catch (Exception e) {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"image/*", "video/*"})
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_MEDIA);
        }
    }

    private void askText() {
        if (target == null) return;
        Sheet s = new Sheet(this, m, getString(R.string.send_text_to, target.name));
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(3);
        input.setHint(R.string.text_or_link);
        input.setTextColor(m.onSurface);
        input.setHintTextColor(m.onSurfaceVariant);
        input.setBackground(m.rounded(m.surfaceHigh, 16));
        input.setPadding(m.dp(16), m.dp(12), m.dp(16), m.dp(12));
        ClipboardManager cb = getSystemService(ClipboardManager.class);
        ClipData clip = cb.getPrimaryClip();
        if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
            input.setText(clip.getItemAt(0).getText());
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(m.dp(20), m.dp(4), m.dp(20), m.dp(12));
        s.body.addView(input, lp);
        s.buttons(getString(R.string.cancel), s::dismiss, getString(R.string.send), () -> {
            String text = input.getText().toString().trim();
            s.dismiss();
            if (!text.isEmpty()) startSend(new ArrayList<>(), text);
        });
        s.show();
    }

    private void startSend(List<OutboundSession.FileItem> files, String text) {
        NearbyDevices.Device d = target;
        if (d == null) return;
        SendFlow.send(this, d, files, text, this);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if ((requestCode != REQ_FILES && requestCode != REQ_MEDIA) || resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        new Thread(() -> {
            List<OutboundSession.FileItem> files = SendFlow.itemsFromUris(this, uris);
            runOnUiThread(() -> startSend(files, null));
        }).start();
    }

    // ------------------------------------------------------------------ status + incoming requests

    private void refresh() {
        visibilityLabel.setText(getString(R.string.share_with_me, Prefs.modeSummary(this)));
        radar.setReceiving(Prefs.mode(this) != Prefs.MODE_OFF);
        backdrop.setReceiving(Prefs.mode(this) != Prefs.MODE_OFF);
        boolean busy = false;
        for (NearbyDevices.Device d : nearby.list()) {
            if (d.state == NearbyDevices.CONNECTING || d.state == NearbyDevices.WAITING || d.state == NearbyDevices.SENDING) busy = true;
        }
        android.bluetooth.BluetoothManager bm = getSystemService(android.bluetooth.BluetoothManager.class);
        boolean bt = bm != null && bm.getAdapter() != null && bm.getAdapter().isEnabled();
        if (!bt) {
            // Bluetooth off: tap the hint to turn it on; everything starts as soon as it is on.
            hint.setText(R.string.hint_bt_off);
            hint.setTextColor(m.primary);
            hint.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE));
                } catch (Exception e) {
                    startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
                }
            });
        } else {
            hint.setText(nearby.list().isEmpty() ? R.string.hint_searching : R.string.hint_tap_device);
            hint.setTextColor(m.onSurfaceVariant);
            hint.setOnClickListener(null);
            hint.setClickable(false);
        }
        if (!busy && !statusFromSend) statusText.setText(nearby.list().isEmpty() ? getString(R.string.searching) : "");

        ReceiveService svc = ReceiveService.instance;
        if (svc == null) return;
        for (InboundSession s : svc.pendingRequests()) {
            if (shownRequests.add(s.id)) showIncoming(svc, s);
        }
    }

    private void showIncoming(ReceiveService svc, InboundSession s) {
        Sheet sheet = new Sheet(this, m, getString(R.string.wants_to_send, s.remoteName));
        m.paragraph(sheet.body, ReceiveService.describe(this, s));
        TextView pin = m.text("PIN " + s.pin, 32, m.onSurface, true);
        pin.setGravity(Gravity.CENTER);
        pin.setPadding(0, m.dp(12), 0, m.dp(4));
        sheet.body.addView(pin, new LinearLayout.LayoutParams(-1, -2));
        TextView sub = m.text(getString(R.string.check_pin), 13, m.onSurfaceVariant, false);
        sub.setGravity(Gravity.CENTER);
        sheet.body.addView(sub, new LinearLayout.LayoutParams(-1, -2));
        sheet.buttons(getString(R.string.decline), () -> {
            sheet.dismiss();
            svc.respond(s.id, false);
        }, getString(R.string.accept), () -> {
            sheet.dismiss();
            svc.respond(s.id, true);
        });
        sheet.show();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        radar.setCenterLabel(M3.ellipsize(Prefs.deviceName(this), 16));
        nearby.start();
        radar.setScanning(true);
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
        nearby.stop(); // stop the wake pulse and discovery while the screen isn't visible
    }

    @Override
    protected void onDestroy() {
        nearby.stop();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (ReceiveService.isRunning())
            startService(new Intent(this, ReceiveService.class).setAction(ReceiveService.ACTION_REFRESH));
    }

    // ------------------------------------------------------------------ bottom sheet

    /** Minimal Material bottom sheet: rounded top, drag-handle bar, title, body, optional buttons. */
    static final class Sheet {
        final Dialog dialog;
        final LinearLayout body;
        private final M3 m;
        private final LinearLayout box;

        Sheet(Activity a, M3 m, String title) {
            this.m = m;
            dialog = new Dialog(a);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            box = new LinearLayout(a);
            box.setOrientation(LinearLayout.VERTICAL);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(m.surface);
            float r = m.dp(28);
            bg.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
            box.setBackground(bg);
            box.setPadding(0, m.dp(10), 0, m.dp(24));
            View handle = new View(a);
            handle.setBackground(m.rounded((m.onSurfaceVariant & 0x00FFFFFF) | 0x66000000, 2));
            LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(m.dp(32), m.dp(4));
            hl.gravity = Gravity.CENTER_HORIZONTAL;
            hl.bottomMargin = m.dp(14);
            box.addView(handle, hl);
            TextView t = m.text(title, 20, m.onSurface, false);
            t.setPadding(m.dp(20), 0, m.dp(20), m.dp(8));
            box.addView(t);
            body = new LinearLayout(a);
            body.setOrientation(LinearLayout.VERTICAL);
            box.addView(body);
            dialog.setContentView(box);
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
                w.setGravity(Gravity.BOTTOM);
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
                w.setDimAmount(0.32f);
                w.getAttributes().windowAnimations = android.R.style.Animation_InputMethod;
            }
        }

        void buttons(String negative, Runnable neg, String positive, Runnable pos) {
            LinearLayout row = new LinearLayout(body.getContext());
            row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            row.setPadding(m.dp(16), m.dp(16), m.dp(16), 0);
            row.addView(m.pillButton(negative, false, v -> neg.run()));
            TextView p = m.pillButton(positive, true, v -> pos.run());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = m.dp(8);
            row.addView(p, lp);
            box.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }

        void show() { dialog.show(); }

        void dismiss() { dialog.dismiss(); }
    }
}
