package dev.local.sharebridge;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.ContactsContract;
import android.service.quicksettings.TileService;
import android.util.Log;
import java.util.HashSet;
import java.util.Set;

/** Applies the "who can share with me" mode and decides whether a sender is allowed. */
final class Visibility {
    private Visibility() {}

    /** Start/refresh/stop the receive service to match the current mode, and refresh the tile. */
    static boolean apply(Context c) {
        int m = Prefs.mode(c);
        boolean ok = true;
        try {
            if (m == Prefs.MODE_OFF) {
                if (ReceiveService.isRunning())
                    c.startService(new Intent(c, ReceiveService.class).setAction(ReceiveService.ACTION_STOP));
            } else if (ReceiveService.isRunning()) {
                c.startService(new Intent(c, ReceiveService.class).setAction(ReceiveService.ACTION_REFRESH));
            } else {
                ReceiveService.start(c);
            }
        } catch (Exception e) {
            Log.w(ReceiveService.TAG, "visibility apply", e);
            ok = false;
        }
        refreshTile(c);
        return ok;
    }

    static void refreshTile(Context c) {
        try {
            TileService.requestListeningState(c, new ComponentName(c, ShareTileService.class));
        } catch (Exception ignored) {
        }
    }

    /** Whether a transfer from this sender should even be offered to the user. */
    static boolean allowed(Context c, String senderName) {
        int m = Prefs.mode(c);
        if (m == Prefs.MODE_EVERYONE) return true;
        if (Prefs.myDevices(c).contains(senderName)) return true;
        return m == Prefs.MODE_CONTACTS && matchesContact(c, senderName);
    }

    static boolean isMyDevice(Context c, String senderName) {
        return Prefs.myDevices(c).contains(senderName);
    }

    /**
     * Device names usually carry the owner's name ("<이름>의 <모델>", "<Name>'s <model>"). Match them against
     * contact names, including the given name and, for 3-syllable Korean names, the name without the surname.
     */
    static boolean matchesContact(Context c, String senderName) {
        if (senderName == null) return false;
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false;
        String sender = senderName.toLowerCase();
        for (String n : contactNames(c)) {
            if (n.length() >= 2 && sender.contains(n.toLowerCase())) return true;
        }
        return false;
    }

    private static Set<String> contactNames(Context c) {
        Set<String> names = new HashSet<>();
        try (Cursor cur = c.getContentResolver().query(ContactsContract.Data.CONTENT_URI,
                new String[] {ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME},
                ContactsContract.Data.MIMETYPE + "=?",
                new String[] {ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE}, null)) {
            while (cur != null && cur.moveToNext()) {
                String display = cur.getString(0);
                String given = cur.getString(1);
                if (display != null) {
                    display = display.trim();
                    names.add(display);
                    if (display.length() == 3 && display.chars().allMatch(ch -> ch >= 0xAC00 && ch <= 0xD7A3))
                        names.add(display.substring(1));
                }
                if (given != null) names.add(given.trim());
            }
        } catch (Exception e) {
            Log.w(ReceiveService.TAG, "contacts query", e);
        }
        return names;
    }
}
