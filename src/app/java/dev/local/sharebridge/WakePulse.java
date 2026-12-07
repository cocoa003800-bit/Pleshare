package dev.local.sharebridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.ParcelUuid;
import android.util.Log;
import dev.local.sharebridge.core.BleFormats;

/**
 * While we are looking for devices to send to, broadcast the Quick Share "fast initiation" BLE pulse
 * (0xFE2C) like a stock sender does. Many phones only start advertising themselves on Wi-Fi (mDNS)
 * after they see this pulse, so without it they never appear.
 */
final class WakePulse {
    private final Context context;
    private BluetoothLeAdvertiser advertiser;
    private AdvertiseCallback callback;

    WakePulse(Context context) {
        this.context = context.getApplicationContext();
    }

    synchronized void start() {
        if (callback != null || !BlePresence.hasPermissions(context)) return;
        BluetoothManager bm = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) return;
        callback = new AdvertiseCallback() {
            @Override public void onStartSuccess(AdvertiseSettings s) {}
            @Override public void onStartFailure(int err) { Log.w(ReceiveService.TAG, "BLE: wake pulse failed " + err); }
        };
        try {
            advertiser.startAdvertising(new AdvertiseSettings.Builder()
                            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                            .setConnectable(false)
                            .build(),
                    new AdvertiseData.Builder()
                            .addServiceData(ParcelUuid.fromString(BleFormats.FAST_INIT_UUID),
                                    BleFormats.fastInitPayload(Prefs.endpointId(context)))
                            .setIncludeDeviceName(false)
                            .setIncludeTxPowerLevel(false)
                            .build(),
                    callback);
        } catch (Exception e) {
            Log.w(ReceiveService.TAG, "BLE: wake pulse threw", e);
            callback = null;
        }
    }

    synchronized void stop() {
        if (callback == null) return;
        try {
            if (advertiser != null) advertiser.stopAdvertising(callback);
        } catch (Exception ignored) {
        }
        callback = null;
    }
}
