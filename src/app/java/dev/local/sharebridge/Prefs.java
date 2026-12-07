package dev.local.sharebridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import dev.local.sharebridge.core.Endpoint;

final class Prefs {
    private Prefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("sharebridge", Context.MODE_PRIVATE);
    }

    static String endpointId(Context c) {
        String id = sp(c).getString("endpoint_id", null);
        if (id == null) {
            id = Endpoint.newEndpointId();
            sp(c).edit().putString("endpoint_id", id).apply();
        }
        return id;
    }

    static String deviceName(Context c) {
        String n = sp(c).getString("device_name", null);
        if (n != null && !n.trim().isEmpty()) return n.trim();
        // Prefer the marketing model name over the model code that vivo puts in device_name.
        for (String prop : new String[] {"ro.vivo.market.name", "ro.product.marketname", "ro.product.vendor.marketname"}) {
            String v = systemProperty(prop);
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        try {
            String bt = Settings.Secure.getString(c.getContentResolver(), "bluetooth_name");
            if (bt != null && !bt.trim().isEmpty()) return bt.trim();
        } catch (Exception ignored) {
        }
        try {
            if (c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                android.bluetooth.BluetoothManager bm = c.getSystemService(android.bluetooth.BluetoothManager.class);
                String bt = bm == null || bm.getAdapter() == null ? null : bm.getAdapter().getName();
                if (bt != null && !bt.trim().isEmpty()) return bt.trim();
            }
        } catch (Exception ignored) {
        }
        try {
            String sys = Settings.Global.getString(c.getContentResolver(), "device_name");
            if (sys != null && !sys.trim().isEmpty()) return sys.trim();
        } catch (Exception ignored) {
        }
        return Build.MODEL;
    }

    private static String systemProperty(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            return (String) sp.getMethod("get", String.class).invoke(null, key);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Stable 16 random bytes for the endpoint info, so our identity doesn't change on every re-advertise. */
    static byte[] endpointSalt(Context c) {
        String s = sp(c).getString("endpoint_salt", null);
        if (s == null) {
            s = Endpoint.b64url(dev.local.sharebridge.core.Crypto.random(16));
            sp(c).edit().putString("endpoint_salt", s).apply();
        }
        return Endpoint.unb64url(s);
    }

    static void setDeviceName(Context c, String name) {
        sp(c).edit().putString("device_name", name).apply();
    }

    // ------------------------------------------------------------------ "who can share with me"

    static final int MODE_OFF = 0, MODE_MY_DEVICES = 1, MODE_CONTACTS = 2, MODE_EVERYONE = 3;

    static String modeLabel(Context c, int m) {
        switch (m) {
            case MODE_MY_DEVICES: return c.getString(R.string.mode_my_devices);
            case MODE_CONTACTS: return c.getString(R.string.mode_contacts);
            case MODE_EVERYONE: return c.getString(R.string.mode_everyone);
            default: return c.getString(R.string.mode_off);
        }
    }

    /** "10:42 PM" / "오후 10:42" — the OS's own time format for the current language. */
    static String timeOfDay(Context c, long millis) {
        return android.text.format.DateFormat.getTimeFormat(c).format(new java.util.Date(millis));
    }

    /** Current mode, after applying an expired "everyone" timer. */
    static int mode(Context c) {
        SharedPreferences p = sp(c);
        int m = p.getInt("mode", p.getBoolean("receive", true) ? MODE_EVERYONE : MODE_OFF);
        long until = p.getLong("everyone_until", 0);
        if (m == MODE_EVERYONE && until > 0 && System.currentTimeMillis() >= until) {
            m = p.getInt("mode_before_everyone", MODE_CONTACTS);
            p.edit().putInt("mode", m).putLong("everyone_until", 0).apply();
        }
        return m;
    }

    /** Sets the mode. For MODE_EVERYONE, timerMinutes > 0 makes it revert after that long; 0 = always. */
    static void setMode(Context c, int m, int timerMinutes) {
        SharedPreferences p = sp(c);
        SharedPreferences.Editor e = p.edit();
        int current = mode(c);
        if (m == MODE_EVERYONE) {
            if (current != MODE_EVERYONE) e.putInt("mode_before_everyone", current);
            e.putLong("everyone_until", timerMinutes > 0 ? System.currentTimeMillis() + timerMinutes * 60_000L : 0);
            e.putInt("timer_minutes", timerMinutes > 0 ? timerMinutes : p.getInt("timer_minutes", 10));
            e.putBoolean("timer_on", timerMinutes > 0);
        } else {
            e.putLong("everyone_until", 0);
        }
        if (m != MODE_OFF) e.putInt("last_on_mode", m);
        e.putInt("mode", m).apply();
    }

    static long everyoneUntil(Context c) { return sp(c).getLong("everyone_until", 0); }

    static int timerMinutes(Context c) { return sp(c).getInt("timer_minutes", 10); }

    static boolean timerOn(Context c) { return sp(c).getBoolean("timer_on", true); }

    static int lastOnMode(Context c) { return sp(c).getInt("last_on_mode", MODE_EVERYONE); }

    static boolean receiveEnabled(Context c) { return mode(c) != MODE_OFF; }

    static String modeSummary(Context c) {
        int m = mode(c);
        String label = modeLabel(c, m);
        if (m != MODE_EVERYONE) return label;
        long until = everyoneUntil(c);
        return until > 0 ? c.getString(R.string.mode_until, label, timeOfDay(c, until))
                : c.getString(R.string.mode_always, label);
    }

    // ------------------------------------------------------------------ my devices / recent senders

    static java.util.Set<String> myDevices(Context c) {
        return new java.util.TreeSet<>(sp(c).getStringSet("my_devices", new java.util.HashSet<>()));
    }

    static void setMyDevice(Context c, String name, boolean mine) {
        java.util.Set<String> s = myDevices(c);
        if (mine) s.add(name);
        else s.remove(name);
        sp(c).edit().putStringSet("my_devices", s).apply();
    }

    static java.util.List<String> recentSenders(Context c) {
        String raw = sp(c).getString("recent_senders", "");
        java.util.List<String> l = new java.util.ArrayList<>();
        for (String s : raw.split("\n")) if (!s.isEmpty()) l.add(s);
        return l;
    }

    static void addRecentSender(Context c, String name) {
        java.util.List<String> l = recentSenders(c);
        l.remove(name);
        l.add(0, name);
        while (l.size() > 10) l.remove(l.size() - 1);
        sp(c).edit().putString("recent_senders", String.join("\n", l)).apply();
    }

    static boolean sounds(Context c) { return sp(c).getBoolean("sounds", true); }

    static void setSounds(Context c, boolean v) { sp(c).edit().putBoolean("sounds", v).apply(); }


    static boolean autoAccept(Context c) { return sp(c).getBoolean("auto_accept", false); }

    static void setAutoAccept(Context c, boolean v) { sp(c).edit().putBoolean("auto_accept", v).apply(); }
}
