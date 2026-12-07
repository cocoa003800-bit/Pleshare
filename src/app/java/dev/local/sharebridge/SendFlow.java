package dev.local.sharebridge;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import dev.local.sharebridge.core.OutboundSession;
import java.util.ArrayList;
import java.util.List;

/** Shared by the main screen and the share-sheet screen: turns URIs into items and drives one send. */
final class SendFlow {
    private SendFlow() {}

    interface Host {
        void redraw();
        void status(String s);
    }

    static List<OutboundSession.FileItem> itemsFromUris(Context c, List<Uri> uris) {
        ContentResolver cr = c.getContentResolver();
        List<OutboundSession.FileItem> files = new ArrayList<>();
        for (Uri u : uris) {
            String name = null;
            long size = -1;
            try (Cursor cur = cr.query(u, new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                    null, null, null)) {
                if (cur != null && cur.moveToFirst()) {
                    if (!cur.isNull(0)) name = cur.getString(0);
                    if (!cur.isNull(1)) size = cur.getLong(1);
                }
            } catch (Exception e) {
                Log.w(ReceiveService.TAG, "query " + u, e);
            }
            if (name == null) name = u.getLastPathSegment() == null ? "file" : u.getLastPathSegment();
            if (size < 0) size = measure(cr, u);
            final Uri uri = u;
            files.add(new OutboundSession.FileItem(name, cr.getType(u), size, () -> cr.openInputStream(uri)));
        }
        return files;
    }

    static List<Uri> urisFromIntent(Intent intent) {
        List<Uri> uris = new ArrayList<>();
        if (intent == null) return uris;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (list != null) uris.addAll(list);
        }
        if (uris.isEmpty() && intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                Uri u = intent.getClipData().getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        }
        return uris;
    }

    static String textFromIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return null;
        if (intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class) != null) return null;
        CharSequence t = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        return t == null || t.length() == 0 ? null : t.toString();
    }

    private static long measure(ContentResolver cr, Uri u) {
        long n = 0;
        try (java.io.InputStream is = cr.openInputStream(u)) {
            byte[] b = new byte[65536];
            int r;
            while (is != null && (r = is.read(b)) > 0) n += r;
        } catch (Exception ignored) {
        }
        return n;
    }

    static String describe(Context c, List<OutboundSession.FileItem> files, String text) {
        if (!files.isEmpty()) {
            long total = 0;
            for (OutboundSession.FileItem f : files) total += f.size;
            String what = files.size() == 1 ? files.get(0).name : c.getString(R.string.files_count, files.size());
            return what + " · " + ReceiveService.formatSize(total);
        }
        if (text != null) return text.length() > 40 ? text.substring(0, 40) + "…" : text;
        return "";
    }

    /**
     * L2CAP channel to the peer's advertised PSM, then Nearby's BLE socket on top of it.
     * plain = Samsung-style stream (introduction, then frames); otherwise Google-style handshake + multiplex.
     */
    private static dev.local.sharebridge.core.Connection openBluetooth(NearbyDevices.Device d, boolean plain)
            throws java.io.IOException {
        if (d.bleDevice == null || d.psm <= 0) throw new java.io.IOException("no Bluetooth route to " + d.name);
        android.bluetooth.BluetoothSocket ch = null;
        try {
            // The channel often refuses to open for a few seconds after another Bluetooth transfer with the
            // same phone (its link is still winding down): retry a few times before giving up.
            for (int i = 0; ; i++) {
                ch = d.bleDevice.createInsecureL2capChannel(d.psm);
                try {
                    ch.connect();
                    break;
                } catch (java.io.IOException e) {
                    try {
                        ch.close();
                    } catch (java.io.IOException ignored) {
                    }
                    ch = null;
                    if (i >= 3) throw e;
                    Log.w(ReceiveService.TAG, "BLE: L2CAP connect failed, retrying (" + (i + 1) + ")");
                    try {
                        Thread.sleep(2_000);
                    } catch (InterruptedException ie) {
                        throw new java.io.IOException(ie);
                    }
                }
            }
            dev.local.sharebridge.core.BleSocket bs = plain
                    ? dev.local.sharebridge.core.BleSocket.connectDirect(ch.getInputStream(), ch.getOutputStream(), ch)
                    : dev.local.sharebridge.core.BleSocket.connect(ch.getInputStream(), ch.getOutputStream(), ch, false);
            return new dev.local.sharebridge.core.Connection(bs.input(), bs.output(), bs);
        } catch (java.io.IOException e) {
            if (ch != null) {
                try {
                    ch.close();
                } catch (java.io.IOException ignored) {
                }
            }
            throw e;
        } catch (SecurityException e) {
            throw new java.io.IOException(e);
        }
    }

    /** Starts sending to d; updates d's radar state and reports status lines through host. */
    static OutboundSession send(Context c, NearbyDevices.Device d, List<OutboundSession.FileItem> files, String text,
                                Host host) {
        return attempt(c, d, files, text, host, true);
    }

    private static OutboundSession attempt(Context c, NearbyDevices.Device d, List<OutboundSession.FileItem> files,
                                           String text, Host host, boolean plainFirst) {
        Handler main = new Handler(Looper.getMainLooper());
        final boolean[] pinSeen = {false};
        d.state = NearbyDevices.CONNECTING;
        d.progress = -1;
        d.status = c.getString(R.string.st_connecting);
        host.redraw();
        host.status(c.getString(R.string.connecting_to, d.name));
        // Same Wi-Fi → TCP. Otherwise → Bluetooth L2CAP to the channel the device advertises (no IP needed).
        final String lanHost = d.host;
        final int lanPort = d.port;
        OutboundSession.Opener opener = lanHost != null
                ? () -> {
                    java.net.Socket s = new java.net.Socket();
                    s.connect(new java.net.InetSocketAddress(lanHost, lanPort), 10_000);
                    return new dev.local.sharebridge.core.Connection(s);
                }
                : () -> openBluetooth(d, plainFirst);
        OutboundSession session = new OutboundSession(opener, Prefs.endpointId(c), Prefs.deviceName(c),
                files, text, new OutboundSession.Listener() {
                    @Override public void onConnecting() {}

                    @Override public void onPin(String pin) {
                        pinSeen[0] = true;
                        main.post(() -> {
                            d.state = NearbyDevices.WAITING;
                            d.status = "PIN " + pin;
                            host.redraw();
                            host.status(c.getString(R.string.waiting_accept, pin, d.name));
                        });
                    }

                    @Override public void onWaitingForAccept() {}

                    @Override public void onProgress(long sent, long total) {
                        main.post(() -> {
                            d.state = NearbyDevices.SENDING;
                            d.progress = total <= 0 ? -1 : sent / (float) total;
                            d.status = total <= 0 ? c.getString(R.string.st_sending) : (int) (d.progress * 100) + "%";
                            host.redraw();
                            host.status(c.getString(R.string.sending_to, d.name, ReceiveService.formatSize(sent),
                                    ReceiveService.formatSize(total)));
                        });
                    }

                    @Override public void onRejected(int st) {
                        main.post(() -> {
                            d.state = NearbyDevices.FAILED;
                            d.status = c.getString(st == 5 ? R.string.st_timeout : st == 3 ? R.string.st_no_space : R.string.st_declined);
                            host.redraw();
                            host.status(c.getString(st == 5 ? R.string.msg_timeout : st == 3 ? R.string.msg_no_space
                                    : R.string.msg_declined, d.name));
                        });
                    }

                    @Override public void onDone() {
                        main.post(() -> {
                            d.state = NearbyDevices.DONE;
                            d.progress = 1;
                            d.status = c.getString(R.string.st_sent);
                            host.redraw();
                            host.status(c.getString(R.string.msg_sent, d.name));
                            Sounds.sent(c);
                        });
                    }

                    @Override public void onError(Exception e) {
                        Log.w(ReceiveService.TAG, "send failed", e);
                        if (lanHost == null && plainFirst && !pinSeen[0]) {
                            // the plain stream got no answer: try the handshake + multiplex form once
                            Log.w(ReceiveService.TAG, "BLE: retrying with multiplex handshake");
                            main.post(() -> attempt(c, d, files, text, host, false));
                            return;
                        }
                        main.post(() -> {
                            d.state = NearbyDevices.FAILED;
                            d.status = c.getString(R.string.st_failed);
                            host.redraw();
                            host.status(c.getString(R.string.msg_failed, Errors.text(c, e)));
                        });
                    }
                });
        if (lanHost == null) session.setDrainTimeout(20_000, 10_000); // Bluetooth: let queued data arrive
        Thread t = new Thread(session::run, "outbound");
        t.setDaemon(true);
        t.start();
        return session;
    }
}
