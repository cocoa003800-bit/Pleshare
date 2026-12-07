package dev.local.sharebridge;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.local.sharebridge.core.OutboundSession;
import java.util.ArrayList;
import java.util.List;

/** Share-sheet target: what is being shared on top, nearby devices on the radar, tap one to send. */
public class SendActivity extends Activity implements NearbyDevices.Listener, SendFlow.Host {
    private M3 m;
    private RadarView radar;
    private TextView statusText;
    private NearbyDevices nearby;
    private List<OutboundSession.FileItem> files = new ArrayList<>();
    private String text;
    private boolean statusFromSend;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        m = new M3(this);
        LinearLayout root = m.window(false);
        m.topBar(root, getString(R.string.share_nearby), true, 0, null);

        TextView what = m.text(getString(R.string.loading), 15, m.onSecondaryContainer, true);
        what.setGravity(Gravity.CENTER);
        what.setPadding(m.dp(18), m.dp(10), m.dp(18), m.dp(10));
        what.setBackground(m.rounded(m.secondaryContainer, 20));
        what.setMaxLines(1);
        what.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(-2, -2);
        wl.gravity = Gravity.CENTER_HORIZONTAL;
        wl.leftMargin = wl.rightMargin = m.dp(24);
        root.addView(what, wl);

        FrameLayout stage = new FrameLayout(this);
        radar = new RadarView(this, m);
        radar.setCenterLabel(M3.ellipsize(Prefs.deviceName(this), 16));
        radar.setOnDeviceClick(this::sendTo);
        radar.setReceiving(Prefs.mode(this) != Prefs.MODE_OFF);
        stage.addView(radar, m.centered(-1, -2));
        root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));

        statusText = m.text(getString(R.string.searching), 16, m.onSurface, true);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(m.dp(24), 0, m.dp(24), m.dp(4));
        root.addView(statusText, new LinearLayout.LayoutParams(-1, -2));
        TextView hint = m.text(getString(R.string.send_hint), 13,
                m.onSurfaceVariant, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(m.dp(24), 0, m.dp(24), m.dp(28));
        root.addView(hint, new LinearLayout.LayoutParams(-1, -2));

        nearby = new NearbyDevices(this, this);
        text = SendFlow.textFromIntent(getIntent());
        List<Uri> uris = SendFlow.urisFromIntent(getIntent());
        new Thread(() -> {
            List<OutboundSession.FileItem> f = SendFlow.itemsFromUris(this, uris);
            runOnUiThread(() -> {
                files = f;
                String d = SendFlow.describe(this, files, text);
                what.setText(d.isEmpty() ? getString(R.string.nothing_to_send) : d);
            });
        }).start();
        nearby.start();
    }

    @Override
    public void onDevicesChanged() {
        radar.setDevices(nearby.list());
        if (!statusFromSend) statusText.setText(nearby.list().isEmpty() ? R.string.searching : R.string.tap_device_to_send);
    }

    @Override public void redraw() { radar.invalidate(); }

    @Override public void status(String s) {
        statusFromSend = true;
        statusText.setText(s);
    }

    private void sendTo(NearbyDevices.Device d) {
        if (files.isEmpty() && text == null) return;
        if (d.state == NearbyDevices.CONNECTING || d.state == NearbyDevices.WAITING || d.state == NearbyDevices.SENDING) return;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        SendFlow.send(this, d, files, text, this);
    }

    @Override
    protected void onDestroy() {
        nearby.stop();
        super.onDestroy();
    }
}
