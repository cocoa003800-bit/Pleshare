package dev.local.sharebridge;

import android.content.Context;
import dev.local.sharebridge.core.ShareException;
import java.io.IOException;

/**
 * Turns transfer failures into text in the phone's language. Raw system messages (which can contain
 * IP addresses, ports or stack details) are never shown.
 */
final class Errors {
    private Errors() {}

    /** An error whose message is already user-facing, localized text. */
    static final class UserError extends IOException {
        UserError(String message) { super(message); }
    }

    static String text(Context c, Exception e) {
        if (e instanceof ShareException) {
            switch (((ShareException) e).code) {
                case PEER_DISCONNECTED: return c.getString(R.string.err_peer_disconnected);
                case PEER_CANCELLED: return c.getString(R.string.err_peer_cancelled);
                case UNSUPPORTED: return c.getString(R.string.err_unsupported);
            }
        }
        if (e instanceof UserError && e.getMessage() != null) return e.getMessage();
        return c.getString(R.string.err_connect);
    }
}
