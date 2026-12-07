package dev.local.sharebridge;

import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import dev.local.sharebridge.core.Endpoint;
import dev.local.sharebridge.core.InboundSession;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Foreground service: listens for Quick Share senders and advertises this phone over mDNS. */
public class ReceiveService extends Service {
    static final String TAG = "ShareBridge";
    static final String ACTION_STOP = "dev.local.sharebridge.STOP";
    static final String ACTION_REFRESH = "dev.local.sharebridge.REFRESH";
    static final String CH_STATUS = "status", CH_INCOMING = "incoming", CH_DONE = "done";
    static final int NOTIF_STATUS = 1;
    static final String SAVE_DIR = "Download/PleShere";

    static volatile ReceiveService instance;

    // static: a transfer in progress must survive the service being recreated (e.g. visibility toggled)
    private static final Map<Integer, InboundSession> sessions = new ConcurrentHashMap<>();
    private static final Map<Integer, List<String>> receivedTexts = new ConcurrentHashMap<>();
    private static final AtomicInteger nextId = new AtomicInteger(100);
    private Handler main;
    private NotificationManager nm;
    private volatile ServerSocket server;
    private volatile int port;
    private NsdManager nsd;
    private NsdManager.RegistrationListener regListener;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback netCallback;
    private int activeTransfers;

    static boolean isRunning() { return instance != null; }

    private BlePresence ble;
    private android.content.BroadcastReceiver btReceiver;

    String statusLine() {
        return server == null ? getString(R.string.status_starting)
                : getString(R.string.status_visible_as, Prefs.deviceName(this), ble.state());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        main = new Handler(Looper.getMainLooper());
        nm = getSystemService(NotificationManager.class);
        nsd = getSystemService(NsdManager.class);
        createChannels();
        WifiManager wm = getSystemService(WifiManager.class);
        multicastLock = wm.createMulticastLock("PleShere-mdns");
        multicastLock.setReferenceCounted(false);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "PleShere-transfer");
        wifiLock.setReferenceCounted(false);
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PleShere:transfer");
        wakeLock.setReferenceCounted(false);
        ble = new BlePresence(this);
        btReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int st = i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1);
                if (st == android.bluetooth.BluetoothAdapter.STATE_ON) reRegister();
                else if (st == android.bluetooth.BluetoothAdapter.STATE_OFF) { ble.stop(); stopL2cap(); updateStatus(); }
            }
        };
        registerReceiver(btReceiver,
                new android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED),
                Context.RECEIVER_NOT_EXPORTED);
    }

    private void createChannels() {
        NotificationChannel status = new NotificationChannel(CH_STATUS, getString(R.string.ch_status), NotificationManager.IMPORTANCE_MIN);
        status.setShowBadge(false);
        NotificationChannel incoming = new NotificationChannel(CH_INCOMING, getString(R.string.ch_incoming), NotificationManager.IMPORTANCE_HIGH);
        NotificationChannel done = new NotificationChannel(CH_DONE, getString(R.string.ch_done), NotificationManager.IMPORTANCE_DEFAULT);
        nm.createNotificationChannel(status);
        nm.createNotificationChannel(incoming);
        nm.createNotificationChannel(done);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        startForeground(NOTIF_STATUS, statusNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        if (ACTION_STOP.equals(action) || Prefs.mode(this) == Prefs.MODE_OFF) {
            if (Prefs.mode(this) != Prefs.MODE_OFF) Prefs.setMode(this, Prefs.MODE_OFF, 0);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            Visibility.refreshTile(this);
            return START_NOT_STICKY;
        }
        if (ACTION_REFRESH.equals(action) && server != null) {
            reRegister();
        }
        startServer();
        scheduleTimer();
        updateStatus();
        Visibility.refreshTile(this);
        return START_STICKY;
    }

    /** Ends "everyone" mode when its timer runs out (reverts to the previous mode). */
    private final Runnable timerCheck = () -> {
        Prefs.mode(this); // applies the revert if expired
        Visibility.apply(this);
    };

    private void scheduleTimer() {
        main.removeCallbacks(timerCheck);
        long until = Prefs.everyoneUntil(this);
        if (Prefs.mode(this) == Prefs.MODE_EVERYONE && until > 0) {
            main.postDelayed(timerCheck, Math.max(1000, until - System.currentTimeMillis() + 500));
        }
    }

    private Notification statusNotification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ReceiveService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH_STATUS)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.share_with_me, Prefs.modeSummary(this)))
                .setContentText(statusLine())
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, getString(R.string.turn_off), stop).build())
                .build();
    }

    private void updateStatus() {
        main.post(() -> nm.notify(NOTIF_STATUS, statusNotification()));
    }

    // ------------------------------------------------------------------ server + mDNS

    private void startServer() {
        if (server != null) return;
        Thread t = new Thread(() -> {
            try {
                ServerSocket ss = new ServerSocket(0);
                server = ss;
                port = ss.getLocalPort();
                main.post(() -> {
                    registerNsd();
                    watchNetwork();
                    updateStatus();
                });
                while (!ss.isClosed()) {
                    Socket s = ss.accept();
                    handle(s);
                }
            } catch (IOException e) {
                if (server != null) Log.w(TAG, "server stopped", e);
            }
        }, "accept");
        t.setDaemon(true);
        t.start();
    }

    private void registerNsd() {
        // Only one registration at a time: a second one with the same name gets renamed "… (2)",
        // which Quick Share peers cannot parse.
        if (server == null || regListener != null) return;
        multicastLock.acquire();
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(Endpoint.serviceName(Prefs.endpointId(this)));
        info.setServiceType(Endpoint.SERVICE_TYPE);
        info.setPort(port);
        byte[] endpointInfo = Endpoint.endpointInfo(Prefs.deviceName(this), Endpoint.TYPE_PHONE, true,
                Prefs.endpointSalt(this));
        info.setAttribute("n", Endpoint.b64url(endpointInfo));
        info.setAttribute("ps", "1"); // marks this receiver as PleShere for other PleShere phones; Quick Share ignores it
        startL2cap();
        ble.start(Prefs.endpointId(this), endpointInfo, l2Psm);
        regListener = new NsdManager.RegistrationListener() {
            @Override public void onRegistrationFailed(NsdServiceInfo s, int err) { Log.w(TAG, "mDNS register failed " + err); }
            @Override public void onUnregistrationFailed(NsdServiceInfo s, int err) { Log.w(TAG, "mDNS unregister failed " + err); }
            @Override public void onServiceRegistered(NsdServiceInfo s) {}
            @Override public void onServiceUnregistered(NsdServiceInfo s) {}
        };
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener);
        } catch (Exception e) {
            Log.w(TAG, "registerService", e);
        }
    }

    private void unregisterNsd() {
        ble.stop();
        if (regListener != null) {
            try {
                nsd.unregisterService(regListener);
            } catch (Exception ignored) {
            }
            regListener = null;
        }
    }

    /** Re-advertise (new name, or after the Wi-Fi network changed). */
    private final Runnable doRegister = () -> {
        registerNsd();
        updateStatus();
    };

    void reRegister() {
        main.post(() -> {
            main.removeCallbacks(doRegister); // coalesce bursts (network + Bluetooth + refresh events)
            unregisterNsd();
            main.postDelayed(doRegister, 800);
        });
    }

    private void watchNetwork() {
        if (netCallback != null) return;
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        final Network[] current = {cm.getActiveNetwork()};
        netCallback = new ConnectivityManager.NetworkCallback() {
            // Re-advertise only when we actually joined a different Wi-Fi network; repeated callbacks for
            // the same network would otherwise make us disappear and reappear for senders.
            @Override public void onAvailable(Network network) {
                if (network.equals(current[0])) return;
                current[0] = network;
                reRegister();
            }
        };
        cm.registerNetworkCallback(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), netCallback);
    }

    // ------------------------------------------------------------------ sessions

    // ------------------------------------------------------------------ Bluetooth L2CAP (no shared network)

    private android.bluetooth.BluetoothServerSocket l2Server;
    private volatile int l2Psm;

    /** Listen on an L2CAP channel; its PSM goes into our BLE adverts so senders can reach us without an IP. */
    private void startL2cap() {
        if (l2Server != null || !BlePresence.hasPermissions(this)) return;
        android.bluetooth.BluetoothManager bm = getSystemService(android.bluetooth.BluetoothManager.class);
        android.bluetooth.BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        try {
            l2Server = adapter.listenUsingInsecureL2capChannel();
            l2Psm = l2Server.getPsm();
        } catch (IOException | SecurityException e) {
            Log.w(TAG, "BLE: L2CAP listen failed", e);
            l2Server = null;
            l2Psm = 0;
            return;
        }
        final android.bluetooth.BluetoothServerSocket srv = l2Server;
        Thread t = new Thread(() -> {
            while (true) {
                android.bluetooth.BluetoothSocket s;
                try {
                    s = srv.accept();
                } catch (IOException e) {
                    break;
                }
                handleBluetooth(s);
            }
        }, "l2cap-accept");
        t.setDaemon(true);
        t.start();
    }

    private void stopL2cap() {
        if (l2Server != null) {
            try {
                l2Server.close();
            } catch (IOException ignored) {
            }
        }
        l2Server = null;
        l2Psm = 0;
    }

    private void handleBluetooth(android.bluetooth.BluetoothSocket s) {
        Thread t = new Thread(() -> {
            try {
                dev.local.sharebridge.core.BleSocket bs = dev.local.sharebridge.core.BleSocket.accept(
                        s.getInputStream(), s.getOutputStream(), s);
                if (!bs.awaitOpen(15_000)) {
                    bs.close();
                    return;
                }
                int id = nextId.incrementAndGet();
                InboundSession session = new InboundSession(id,
                        new dev.local.sharebridge.core.Connection(bs.input(), bs.output(), bs), new SessionListener(id));
                sessions.put(id, session);
                session.run();
            } catch (Exception e) {
                Log.w(TAG, "BLE: incoming L2CAP failed", e);
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }, "inbound-ble");
        t.setDaemon(true);
        t.start();
    }

    private void handle(Socket s) {
        int id = nextId.incrementAndGet();
        InboundSession session = new InboundSession(id, s, new SessionListener(id));
        sessions.put(id, session);
        Thread t = new Thread(session::run, "inbound-" + id);
        t.setDaemon(true);
        t.start();
    }

    List<InboundSession> pendingRequests() {
        List<InboundSession> l = new ArrayList<>();
        for (InboundSession s : sessions.values()) if (pending.containsKey(s.id)) l.add(s);
        return l;
    }

    private static final Map<Integer, Boolean> pending = new ConcurrentHashMap<>();

    void respond(int id, boolean accept) {
        InboundSession s = sessions.get(id);
        pending.remove(id);
        nm.cancel(notifId(id));
        if (s == null) return;
        if (accept) {
            beginTransfer();
            new Thread(s::accept).start();
            showProgress(s, 0, s.totalBytes());
        } else {
            new Thread(s::reject).start();
            sessions.remove(id);
        }
    }

    private synchronized void beginTransfer() {
        if (activeTransfers++ == 0) {
            wifiLock.acquire();
            wakeLock.acquire(60 * 60 * 1000L);
        }
    }

    private synchronized void endTransfer() {
        if (activeTransfers > 0 && --activeTransfers == 0) {
            if (wifiLock.isHeld()) wifiLock.release();
            if (wakeLock.isHeld()) wakeLock.release();
        }
    }

    private static int notifId(int sessionId) { return 1000 + sessionId; }

    private static int doneId(int sessionId) { return 5000 + sessionId; }

    static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    static String describe(Context c, InboundSession s) {
        StringBuilder sb = new StringBuilder();
        if (!s.files.isEmpty()) {
            sb.append(s.files.size() == 1 ? s.files.get(0).name : c.getString(R.string.files_count, s.files.size()));
            sb.append(" (").append(formatSize(s.totalBytes())).append(")");
        }
        if (!s.texts.isEmpty()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(c.getString(s.texts.get(0).isUrl ? R.string.link : R.string.text));
        }
        return sb.toString();
    }

    private void showIncoming(InboundSession s) {
        pending.put(s.id, true);
        PendingIntent accept = PendingIntent.getBroadcast(this, s.id * 2,
                new Intent(this, ActionReceiver.class).setAction(ActionReceiver.ACCEPT).putExtra("id", s.id),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent reject = PendingIntent.getBroadcast(this, s.id * 2 + 1,
                new Intent(this, ActionReceiver.class).setAction(ActionReceiver.REJECT).putExtra("id", s.id),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(this, s.id,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CH_INCOMING)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.wants_to_send, s.remoteName))
                .setContentText(describe(this, s) + " · PIN " + s.pin)
                .setStyle(new Notification.BigTextStyle().bigText(
                        getString(R.string.notif_pin_body, describe(this, s), s.pin)))
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setContentIntent(open)
                .setOngoing(true)
                .setTimeoutAfter(120_000)
                .addAction(new Notification.Action.Builder(null, getString(R.string.accept), accept).build())
                .addAction(new Notification.Action.Builder(null, getString(R.string.decline), reject).build())
                .build();
        main.post(() -> nm.notify(notifId(s.id), n));
    }

    private final Map<Integer, Long> lastProgress = new ConcurrentHashMap<>();

    private void showProgress(InboundSession s, long received, long total) {
        long now = SystemClock.elapsedRealtime();
        Long last = lastProgress.get(s.id);
        if (last != null && now - last < 500 && received < total) return;
        lastProgress.put(s.id, now);
        int pct = total <= 0 ? 0 : (int) (received * 100 / total);
        Notification n = new Notification.Builder(this, CH_STATUS)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.receiving_from, s.remoteName))
                .setContentText(formatSize(received) + " / " + formatSize(total))
                .setProgress(100, pct, total <= 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
        main.post(() -> {
            if (sessions.containsKey(s.id)) nm.notify(notifId(s.id), n);
        });
    }

    private void showDone(InboundSession s) {
        List<String> texts = receivedTexts.remove(s.id);
        String title;
        String text;
        Intent tap;
        if (!s.files.isEmpty()) {
            title = s.files.size() == 1 ? getString(R.string.received_file, s.remoteName)
                    : getString(R.string.received_files, s.remoteName, s.files.size());
            text = describe(this, s) + " · " + SAVE_DIR;
            if (s.files.size() == 1 && s.files.get(0).tag instanceof Uri) {
                tap = new Intent(Intent.ACTION_VIEW).setDataAndType((Uri) s.files.get(0).tag, s.files.get(0).mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            } else {
                tap = new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
        } else {
            String t = texts == null || texts.isEmpty() ? "" : texts.get(0);
            boolean url = !s.texts.isEmpty() && s.texts.get(0).isUrl;
            title = getString(url ? R.string.received_link : R.string.received_text, s.remoteName);
            text = t;
            tap = url ? new Intent(Intent.ACTION_VIEW, Uri.parse(t.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    : new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        PendingIntent pi = PendingIntent.getActivity(this, doneId(s.id), tap, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        main.post(() -> {
            nm.cancel(notifId(s.id));
            nm.notify(doneId(s.id), n);
        });
    }

    private void showError(InboundSession s, Exception e) {
        String msg = Errors.text(this, e);
        Notification n = new Notification.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.receive_failed, s.remoteName == null ? getString(R.string.unknown_device) : s.remoteName))
                .setContentText(msg)
                .setAutoCancel(true)
                .build();
        main.post(() -> {
            nm.cancel(notifId(s.id));
            nm.notify(doneId(s.id), n);
        });
    }

    private final class SessionListener implements InboundSession.Listener {
        final int id;
        final List<Uri> created = new ArrayList<>();

        SessionListener(int id) { this.id = id; }

        @Override public void onIntroduction(InboundSession s) {
            if (s.remoteName == null) s.remoteName = getString(R.string.unknown_device);
            if (!Visibility.allowed(ReceiveService.this, s.remoteName)) {
                sessions.remove(s.id);
                new Thread(s::reject).start();
                return;
            }
            Prefs.addRecentSender(ReceiveService.this, s.remoteName);
            boolean mine = Visibility.isMyDevice(ReceiveService.this, s.remoteName);
            if (Prefs.autoAccept(ReceiveService.this) || mine) {
                respond(s.id, true);
            } else {
                showIncoming(s);
            }
        }

        @Override public OutputStream openFile(InboundSession.IncomingFile f) throws IOException {
            ContentResolver cr = getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, f.name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, f.mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, SAVE_DIR);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Errors.UserError(getString(R.string.err_create_file));
            created.add(uri);
            f.tag = uri;
            OutputStream os = cr.openOutputStream(uri);
            if (os == null) throw new Errors.UserError(getString(R.string.err_open_file));
            return new java.io.BufferedOutputStream(os, 256 * 1024);
        }

        @Override public void onFileDone(InboundSession.IncomingFile f) {
            if (f.tag instanceof Uri) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update((Uri) f.tag, v, null, null);
                created.remove(f.tag);
            }
        }

        @Override public void onText(String text, boolean isUrl) {
            receivedTexts.computeIfAbsent(id, k -> new ArrayList<>()).add(text);
            main.post(() -> {
                ClipboardManager cb = getSystemService(ClipboardManager.class);
                cb.setPrimaryClip(ClipData.newPlainText("PleShere", text));
            });
        }

        @Override public void onProgress(long received, long total) {
            InboundSession s = sessions.get(id);
            if (s != null && total > 0) showProgress(s, received, total);
        }

        @Override public void onDone(InboundSession s) {
            sessions.remove(id);
            lastProgress.remove(id);
            showDone(s);
            Sounds.received(ReceiveService.this);
            endTransfer();
        }

        @Override public void onError(InboundSession s, Exception e) {
            Log.w(TAG, "session " + id + " failed", e);
            boolean wasPending = pending.remove(id) != null;
            boolean started = sessions.remove(id) != null && (wasPending || !s.files.isEmpty() || !s.texts.isEmpty());
            lastProgress.remove(id);
            for (Uri u : created) {
                try {
                    getContentResolver().delete(u, null, null);
                } catch (Exception ignored) {
                }
            }
            created.clear();
            if (started) {
                showError(s, e);
                if (!wasPending) endTransfer();
            }
        }
    }

    @Override
    public void onDestroy() {
        instance = null;
        main.removeCallbacks(timerCheck);
        unregisterNsd();
        stopL2cap();
        try {
            unregisterReceiver(btReceiver);
        } catch (Exception ignored) {
        }
        if (netCallback != null) {
            try {
                getSystemService(ConnectivityManager.class).unregisterNetworkCallback(netCallback);
            } catch (Exception ignored) {
            }
        }
        ServerSocket ss = server;
        server = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        if (multicastLock.isHeld()) multicastLock.release();
        if (wifiLock.isHeld()) wifiLock.release();
        if (wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    static void start(Context c) {
        c.startForegroundService(new Intent(c, ReceiveService.class));
    }
}
