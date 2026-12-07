package dev.local.sharebridge.core;

import java.io.IOException;

/** A transfer failure the app shows to the user; the app turns {@link #code} into localized text. */
public final class ShareException extends IOException {
    public enum Code { PEER_DISCONNECTED, PEER_CANCELLED, UNSUPPORTED }

    public final Code code;

    public ShareException(Code code) {
        super(code.name());
        this.code = code;
    }
}
