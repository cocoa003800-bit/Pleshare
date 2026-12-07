package dev.local.sharebridge;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.AdvertisingSet;
import android.bluetooth.le.AdvertisingSetCallback;
import android.bluetooth.le.AdvertisingSetParameters;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.ParcelUuid;
import android.util.Log;
import dev.local.sharebridge.core.BleFormats;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Makes this phone show up in stock Quick Share share sheets: a connectable legacy 0xFEF3 advertisement
 * whose header points at a GATT advertisement slot, the visible-name extended advertisement, and the
 * GATT server hosting that slot. Senders pair this BLE presence with our mDNS record and then connect
 * over Wi-Fi LAN.
 */
final class BlePresence {
    private static final String TAG = "ShareBridge";
    private static final ParcelUuid SERVICE = ParcelUuid.fromString(BleFormats.SERVICE_UUID);

    private final Context context;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattServer gattServer;
    private AdvertiseCallback legacyCallback;
    private AdvertisingSetCallback extendedCallback;
    private final Map<UUID, byte[]> slotValues = new HashMap<>();
    private String lastState;

    BlePresence(Context context) {
        this.context = context.getApplicationContext();
        this.lastState = this.context.getString(R.string.ble_off);
    }

    String state() { return lastState; }

    static boolean hasPermissions(Context c) {
        return c.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
                && c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    synchronized void start(String endpointId, byte[] endpointInfo, int psm) {
        stop();
        if (!hasPermissions(context)) {
            lastState = context.getString(R.string.ble_no_permission);
            Log.w(TAG, "BLE: permissions missing");
            return;
        }
        BluetoothManager bm = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            lastState = context.getString(R.string.ble_off);
            Log.w(TAG, "BLE: adapter off");
            return;
        }
        advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            lastState = context.getString(R.string.ble_unsupported);
            return;
        }
        boolean extended = adapter.isLeExtendedAdvertisingSupported();
        byte[] gattAdv = BleFormats.gattAdvertisement(endpointId, endpointInfo, psm);
        byte[] header = BleFormats.gattHeader(gattAdv, extended, psm);

        try {
            startGattServer(bm, gattAdv);
        } catch (Exception e) {
            Log.w(TAG, "BLE: GATT server failed", e);
        }

        try {
            legacyCallback = new AdvertiseCallback() {
                @Override public void onStartSuccess(AdvertiseSettings s) {}
                @Override public void onStartFailure(int err) {
                    Log.w(TAG, "BLE: legacy advertising failed " + err);
                    lastState = context.getString(R.string.ble_failed, err);
                }
            };
            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(true)
                    .build();
            AdvertiseData data = new AdvertiseData.Builder()
                    .addServiceData(SERVICE, header)
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .build();
            advertiser.startAdvertising(settings, data, legacyCallback);
        } catch (Exception e) {
            Log.w(TAG, "BLE: legacy start threw", e);
        }

        if (extended) {
            try {
                byte[] visible = BleFormats.framedFastWithRx(endpointId, endpointInfo, gattAdv, psm);
                if (visible.length + 4 <= adapter.getLeMaximumAdvertisingDataLength()) {
                    extendedCallback = new AdvertisingSetCallback() {
                        @Override public void onAdvertisingSetStarted(AdvertisingSet set, int tx, int status) {
                            if (status != AdvertisingSetCallback.ADVERTISE_SUCCESS) Log.w(TAG, "BLE: extended advertising failed " + status);
                        }
                    };
                    AdvertisingSetParameters params = new AdvertisingSetParameters.Builder()
                            .setLegacyMode(false)
                            .setConnectable(true)
                            .setScannable(false)
                            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
                            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                            .build();
                    AdvertiseData data = new AdvertiseData.Builder()
                            .addServiceData(SERVICE, visible)
                            .setIncludeDeviceName(false)
                            .setIncludeTxPowerLevel(false)
                            .build();
                    advertiser.startAdvertisingSet(params, data, null, null, null, extendedCallback);
                }
            } catch (Exception e) {
                Log.w(TAG, "BLE: extended start threw", e);
            }
        }
        lastState = context.getString(extended ? R.string.ble_on : R.string.ble_no_extended);
    }

    private void startGattServer(BluetoothManager bm, byte[] slot0) {
        slotValues.clear();
        BluetoothGattService service = new BluetoothGattService(UUID.fromString(BleFormats.SERVICE_UUID),
                BluetoothGattService.SERVICE_TYPE_PRIMARY);
        for (int i = 0; i < BleFormats.SLOT_COUNT; i++) {
            UUID u = UUID.fromString(BleFormats.slotUuid(i));
            slotValues.put(u, i == 0 ? slot0 : new byte[0]);
            service.addCharacteristic(new BluetoothGattCharacteristic(u,
                    BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ));
        }
        gattServer = bm.openGattServer(context, new BluetoothGattServerCallback() {
            @Override
            public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                                                     BluetoothGattCharacteristic ch, boolean prepared,
                                                     boolean responseNeeded, int offset, byte[] value) {
                BluetoothGattServer s = gattServer;
                if (responseNeeded && s != null) {
                    try {
                        s.sendResponse(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null);
                    } catch (SecurityException ignored) {
                    }
                }
            }

            @Override
            public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset,
                                                    BluetoothGattCharacteristic ch) {
                byte[] v = slotValues.get(ch.getUuid());
                BluetoothGattServer s = gattServer;
                if (s == null) return;
                try {
                    if (v == null) {
                        s.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null);
                    } else if (offset > v.length) {
                        s.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                    } else {
                        s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                                Arrays.copyOfRange(v, offset, v.length));
                    }
                } catch (SecurityException e) {
                    Log.w(TAG, "BLE: GATT response denied", e);
                }
            }
        });
        if (gattServer != null) gattServer.addService(service);
    }

    synchronized void stop() {
        try {
            if (advertiser != null) {
                if (legacyCallback != null) advertiser.stopAdvertising(legacyCallback);
                if (extendedCallback != null) advertiser.stopAdvertisingSet(extendedCallback);
            }
        } catch (Exception ignored) {
        }
        legacyCallback = null;
        extendedCallback = null;
        try {
            if (gattServer != null) gattServer.close();
        } catch (Exception ignored) {
        }
        gattServer = null;
        lastState = context.getString(R.string.ble_off);
    }
}
