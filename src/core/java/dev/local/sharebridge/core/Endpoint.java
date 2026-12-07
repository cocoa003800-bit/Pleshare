package dev.local.sharebridge.core;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/** Discovery-level identity: endpoint id, mDNS service name and the "n" TXT record. */
public final class Endpoint {
    public static final String SERVICE_TYPE = "_FC9F5ED42C8A._tcp";
    private static final byte PCP = 0x23;
    private static final byte[] SERVICE_ID_HASH = {(byte) 0xFC, (byte) 0x9F, (byte) 0x5E};

    public static final int TYPE_UNKNOWN = 0, TYPE_PHONE = 1, TYPE_TABLET = 2, TYPE_LAPTOP = 3;

    private static final String ID_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private Endpoint() {}

    public static String newEndpointId() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) sb.append(ID_CHARS.charAt(Crypto.RNG.nextInt(ID_CHARS.length())));
        return sb.toString();
    }

    public static String b64url(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    public static byte[] unb64url(String s) {
        return Base64.getUrlDecoder().decode(s.trim().replace('+', '-').replace('/', '_').replace("=", ""));
    }

    public static String serviceName(String endpointId) {
        byte[] id = endpointId.getBytes(StandardCharsets.US_ASCII);
        byte[] b = new byte[10];
        b[0] = PCP;
        System.arraycopy(id, 0, b, 1, 4);
        System.arraycopy(SERVICE_ID_HASH, 0, b, 5, 3);
        return b64url(b);
    }

    /** Returns the 4-char endpoint id if the mDNS instance name is a Quick Share endpoint, else null. */
    public static String parseServiceName(String name) {
        try {
            byte[] b = unb64url(name);
            if (b.length < 8 || b[0] != PCP) return null;
            if (!Arrays.equals(Arrays.copyOfRange(b, 5, 8), SERVICE_ID_HASH)) return null;
            return new String(b, 1, 4, StandardCharsets.US_ASCII);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static byte[] endpointInfo(String deviceName, int deviceType, boolean visible) {
        return endpointInfo(deviceName, deviceType, visible, Crypto.random(16));
    }

    public static byte[] endpointInfo(String deviceName, int deviceType, boolean visible, byte[] rnd) {
        byte[] name = deviceName.getBytes(StandardCharsets.UTF_8);
        if (name.length > 255) name = Arrays.copyOf(name, 255);
        byte[] b = new byte[1 + 16 + 1 + name.length];
        b[0] = (byte) ((deviceType & 7) << 1 | (visible ? 0 : 1 << 4));
        System.arraycopy(rnd, 0, b, 1, 16);
        b[17] = (byte) name.length;
        System.arraycopy(name, 0, b, 18, name.length);
        return b;
    }

    public static final class Info {
        public final String name;
        public final int deviceType;
        public final boolean hidden;

        Info(String name, int deviceType, boolean hidden) {
            this.name = name;
            this.deviceType = deviceType;
            this.hidden = hidden;
        }
    }

    public static Info parseEndpointInfo(byte[] b) {
        if (b == null || b.length < 1) return new Info(null, TYPE_UNKNOWN, false);
        int type = (b[0] >> 1) & 7;
        boolean hidden = ((b[0] >> 4) & 1) != 0;
        String name = null;
        if (b.length > 18) {
            int len = b[17] & 0xFF;
            if (18 + len <= b.length) name = new String(b, 18, len, StandardCharsets.UTF_8);
        }
        return new Info(name, type, hidden);
    }
}
