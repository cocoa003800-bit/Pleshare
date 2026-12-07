package dev.local.sharebridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;
import dev.local.sharebridge.core.BleAdvert;
import dev.local.sharebridge.core.BleFormats;
import dev.local.sharebridge.core.Endpoint;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Finds Quick Share receivers two ways and merges them by endpoint id:
 *  - Wi-Fi (mDNS) → host/port, used when both devices share a network
 *  - Bluetooth LE adverts on 0xFEF3 → the peer's L2CAP channel, used when there is no shared network
 * Callbacks arrive on the main thread.
 */
final class NearbyDevices {
    static final int IDLE = 0, CONNECTING = 1, WAITING = 2, SENDING = 3, DONE = 4, FAILED = 5;
    private static final long BLE_STALE_MS = 20_000;

    static final class Device {
        final String key; // endpoint id
        String endpointId;
        String name;
        int type;
        boolean hidden;
        boolean pleShere;
        // Wi-Fi
        String host;
        int port;
        // Bluetooth
        BluetoothDevice bleDevice;
        int psm;
        long bleSeenAt;
        // UI state for the radar
        int state = IDLE;
        float progress = -1f;
        String status;
        long appearedAt;

        Device(String key) { this.key = key; }

        boolean onLan() { return host != null; }

        boolean reachableOverBluetooth() { return bleDevice != null && psm > 0; }
    }

    interface Listener {
        void onDevicesChanged();
    }

    private static final String TAG = "ShareBridge";
    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor mainExecutor = main::post;
    private final Map<String, Device> devices = new LinkedHashMap<>();
    private final Map<String, String> serviceToEid = new HashMap<>();
    private final Map<String, NsdManager.ServiceInfoCallback> callbacks = new LinkedHashMap<>();
    private final NsdManager nsd;
    private NsdManager.DiscoveryListener discovery;
    private final WakePulse pulse;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private final Runnable prune = this::pruneStaleBle;

    NearbyDevices(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.nsd = context.getSystemService(NsdManager.class);
        this.pulse = new WakePulse(context);
    }

    List<Device> list() { return new ArrayList<>(devices.values()); }

    boolean running() { return discovery != null; }

    void start() {
        watchBluetooth();
        pulse.start(); // wakes phones that only advertise after seeing a sender nearby
        startBleScan();
        if (discovery != null) return;
        discovery = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { Log.w(TAG, "discovery failed " + e); }
            @Override public void onStopDiscoveryFailed(String t, int e) {}
            @Override public void onDiscoveryStarted(String t) {}
            @Override public void onDiscoveryStopped(String t) {}
            @Override public void onServiceFound(NsdServiceInfo info) { main.post(() -> found(info)); }
            @Override public void onServiceLost(NsdServiceInfo info) { main.post(() -> lost(info.getServiceName())); }
        };
        try {
            nsd.discoverServices(Endpoint.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
        } catch (Exception e) {
            Log.w(TAG, "discoverServices", e);
            discovery = null;
        }
    }

    /** Stops discovery; keeps the current list (so the device being sent to stays on screen). */
    void stop() {
        unwatchBluetooth();
        pulse.stop();
        stopBleScan();
        if (discovery != null) {
            try {
                nsd.stopServiceDiscovery(discovery);
            } catch (Exception ignored) {
            }
            discovery = null;
        }
        for (NsdManager.ServiceInfoCallback cb : callbacks.values()) {
            try {
                nsd.unregisterServiceInfoCallback(cb);
            } catch (Exception ignored) {
            }
        }
        callbacks.clear();
    }

    /** Drops devices that are not mid-transfer and searches again. */
    void restart() {
        stop();
        devices.values().removeIf(NearbyDevices::idle);
        listener.onDevicesChanged();
        start();
    }

    private static boolean idle(Device d) {
        return d.state == IDLE || d.state == DONE || d.state == FAILED;
    }

    private Device device(String eid) {
        Device d = devices.get(eid);
        if (d == null) {
            d = new Device(eid);
            d.endpointId = eid;
            d.appearedAt = SystemClock.uptimeMillis();
            devices.put(eid, d);
        }
        return d;
    }

    // ------------------------------------------------------------------ Wi-Fi (mDNS)

    private void found(NsdServiceInfo info) {
        String serviceName = info.getServiceName();
        String eid = Endpoint.parseServiceName(serviceName);
        if (eid == null || eid.equals(Prefs.endpointId(context)) || callbacks.containsKey(serviceName)) return;
        serviceToEid.put(serviceName, eid);
        NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
            @Override public void onServiceInfoCallbackRegistrationFailed(int err) { Log.w(TAG, "resolve failed " + err); }
            @Override public void onServiceUpdated(NsdServiceInfo si) { resolved(eid, si); }
            @Override public void onServiceLost() { lost(serviceName); }
            @Override public void onServiceInfoCallbackUnregistered() {}
        };
        callbacks.put(serviceName, cb);
        try {
            nsd.registerServiceInfoCallback(info, mainExecutor, cb);
        } catch (Exception e) {
            Log.w(TAG, "registerServiceInfoCallback", e);
        }
    }

    private void resolved(String eid, NsdServiceInfo si) {
        String host = null;
        for (InetAddress a : si.getHostAddresses()) {
            if (a instanceof Inet4Address) {
                host = a.getHostAddress();
                break;
            }
        }
        if (host == null && !si.getHostAddresses().isEmpty()) host = si.getHostAddresses().get(0).getHostAddress();
        if (host == null || si.getPort() <= 0) return;
        Device d = device(eid);
        d.host = host;
        d.port = si.getPort();
        d.pleShere = si.getAttributes().containsKey("ps");
        byte[] n = si.getAttributes().get("n");
        if (n != null) {
            try {
                Endpoint.Info ei = Endpoint.parseEndpointInfo(Endpoint.unb64url(new String(n, StandardCharsets.US_ASCII)));
                if (ei.name != null) d.name = ei.name;
                d.type = ei.deviceType;
                d.hidden = ei.hidden;
            } catch (Exception ignored) {
            }
        }
        if (d.name == null || d.name.isEmpty()) d.name = context.getString(R.string.unnamed_device);
        listener.onDevicesChanged();
    }

    private void lost(String serviceName) {
        String eid = serviceToEid.remove(serviceName);
        Device d = eid == null ? null : devices.get(eid);
        if (d != null) {
            d.host = null;
            d.port = 0;
            if (idle(d) && !d.reachableOverBluetooth()) devices.remove(eid);
            listener.onDevicesChanged();
        }
        NsdManager.ServiceInfoCallback cb = callbacks.remove(serviceName);
        if (cb != null) {
            try {
                nsd.unregisterServiceInfoCallback(cb);
            } catch (Exception ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ Bluetooth LE

    /** Bluetooth turned on while the screen is open → start finding devices right away; off → stop. */
    private android.content.BroadcastReceiver btWatcher;

    private void watchBluetooth() {
        if (btWatcher != null) return;
        btWatcher = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, android.content.Intent i) {
                int st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                if (st == BluetoothAdapter.STATE_ON) {
                    pulse.start();
                    startBleScan();
                } else if (st == BluetoothAdapter.STATE_TURNING_OFF || st == BluetoothAdapter.STATE_OFF) {
                    pulse.stop();
                    stopBleScan();
                }
                listener.onDevicesChanged();
            }
        };
        context.registerReceiver(btWatcher, new android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                Context.RECEIVER_NOT_EXPORTED);
    }

    private void unwatchBluetooth() {
        if (btWatcher == null) return;
        try {
            context.unregisterReceiver(btWatcher);
        } catch (Exception ignored) {
        }
        btWatcher = null;
    }

    private void startBleScan() {
        if (scanCallback != null || !BlePresence.hasPermissions(context)) return;
        if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        BluetoothManager bm = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return;
        ParcelUuid fef3 = ParcelUuid.fromString(BleFormats.SERVICE_UUID);
        scanCallback = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) { main.post(() -> bleResult(r, fef3)); }

            @Override public void onBatchScanResults(List<ScanResult> results) {
                main.post(() -> {
                    for (ScanResult r : results) bleResult(r, fef3);
                });
            }

            @Override public void onScanFailed(int errorCode) { Log.w(TAG, "BLE scan failed " + errorCode); }
        };
        try {
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setServiceData(fef3, new byte[0]).build()),
                    new ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .setLegacy(false)
                            .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
                            .build(),
                    scanCallback);
            main.postDelayed(prune, 5000);
        } catch (Exception e) {
            Log.w(TAG, "BLE scan start", e);
            scanCallback = null;
        }
    }

    private void stopBleScan() {
        main.removeCallbacks(prune);
        if (scanCallback == null) return;
        try {
            if (scanner != null) scanner.stopScan(scanCallback);
        } catch (Exception ignored) {
        }
        scanCallback = null;
    }

    private void bleResult(ScanResult r, ParcelUuid fef3) {
        ScanRecord rec = r.getScanRecord();
        byte[] sd = rec == null ? null : rec.getServiceData(fef3);
        BleAdvert a = BleAdvert.parse(sd);
        if (a == null || a.gattHeaderOnly || a.endpointId == null || a.hidden) return;
        if (a.endpointId.equals(Prefs.endpointId(context))) return;
        if (a.psm <= 0 && devices.get(a.endpointId) == null) return; // nothing we can connect to yet
        Device d = device(a.endpointId);
        boolean changed = d.bleDevice == null || d.psm != a.psm;
        d.bleDevice = r.getDevice();
        if (a.psm > 0) d.psm = a.psm;
        d.bleSeenAt = SystemClock.uptimeMillis();
        if (a.name != null && !a.name.isEmpty() && (d.name == null || !d.onLan())) d.name = a.name;
        if (d.name == null) d.name = context.getString(R.string.unnamed_device);
        if (!d.onLan()) d.type = a.deviceType;
        if (changed) {
            listener.onDevicesChanged();
        }
    }

    private void pruneStaleBle() {
        long now = SystemClock.uptimeMillis();
        boolean changed = false;
        for (java.util.Iterator<Device> it = devices.values().iterator(); it.hasNext(); ) {
            Device d = it.next();
            if (d.bleDevice != null && now - d.bleSeenAt > BLE_STALE_MS && idle(d)) {
                d.bleDevice = null;
                d.psm = 0;
                if (!d.onLan()) it.remove();
                changed = true;
            }
        }
        if (changed) listener.onDevicesChanged();
        if (scanCallback != null) main.postDelayed(prune, 5000);
    }
}
