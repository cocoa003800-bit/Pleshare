package dev.local.sharebridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Accept / decline buttons on the incoming-transfer notification. */
public class ActionReceiver extends BroadcastReceiver {
    static final String ACCEPT = "dev.local.sharebridge.ACCEPT";
    static final String REJECT = "dev.local.sharebridge.REJECT";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!ACCEPT.equals(action) && !REJECT.equals(action)) return;
        int id = intent.getIntExtra("id", -1);
        ReceiveService s = ReceiveService.instance;
        if (s != null && id >= 0) s.respond(id, ACCEPT.equals(action));
    }
}
