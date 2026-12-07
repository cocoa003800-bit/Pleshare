package dev.local.sharebridge.core;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Parses another device's Quick Share BLE presence (service data on 0xFEF3).
 *
 *  fast       [hdr: v2|sock2|fast][len u8][ver/pcp][endpoint id 4][info len][info] [token 2] [extras]
 *  regular    [hdr: v2|sock2][service hash 3][len u32][ver/pcp][service hash 3][endpoint id 4][info len][info][bt mac 6]
 *             [token 2] [extras]
 *  extras     [mask] (bit0 → L2CAP PSM u16) (bit1 → u8 len + nested advertisement)
 *  GATT header (15/17 bytes or base64 text) only says "read my GATT slot" and carries no identity.
 */
public final class BleAdvert {
    public String endpointId;
    public byte[] endpointInfo;
    public String name;
    public int deviceType;
    public boolean hidden;
    public String btMac;      // null when absent / all zero
    public int psm;           // 0 when absent
    public boolean gattHeaderOnly;

    private BleAdvert() {}

    public static BleAdvert parse(byte[] sd) {
        if (sd == null || sd.length < 2) return null;
        if (sd.length == 15 || sd.length == 17 || looksLikeBase64(sd)) {
            BleAdvert a = new BleAdvert();
            a.gattHeaderOnly = true;
            return a;
        }
        try {
            int h = sd[0] & 0xFF;
            int version = (h >> 5) & 7, socket = (h >> 2) & 7;
            boolean fast = (h & 0x02) != 0;
            if (version < 1 || version > 2 || socket < 1 || socket > 2) return null;
            int o = 1, len;
            if (fast) {
                len = sd[o++] & 0xFF;
            } else {
                if (!Arrays.equals(Arrays.copyOfRange(sd, 1, 4), BleFormats.serviceIdHash())) return null;
                o = 4;
                len = ((sd[o] & 0xFF) << 24) | ((sd[o + 1] & 0xFF) << 16) | ((sd[o + 2] & 0xFF) << 8) | (sd[o + 3] & 0xFF);
                o += 4;
            }
            if (len <= 0 || o + len > sd.length) return null;
            byte[] data = Arrays.copyOfRange(sd, o, o + len);
            o += len;
            BleAdvert a = new BleAdvert();
            int d = 1; // skip ver/pcp
            if (!fast) d += 3; // service hash inside regular body
            a.endpointId = new String(data, d, 4, StandardCharsets.US_ASCII);
            d += 4;
            int infoLen = data[d++] & 0xFF;
            if (d + infoLen > data.length) return null;
            a.endpointInfo = Arrays.copyOfRange(data, d, d + infoLen);
            d += infoLen;
            if (!fast && d + 6 <= data.length) {
                byte[] mac = Arrays.copyOfRange(data, d, d + 6);
                boolean zero = true;
                for (byte b : mac) if (b != 0) zero = false;
                if (!zero) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < 6; i++) sb.append(i == 0 ? "" : ":").append(String.format("%02X", mac[i] & 0xFF));
                    a.btMac = sb.toString();
                }
            }
            if (o + 2 <= sd.length) o += 2; // device token
            if (o < sd.length) {
                int mask = sd[o++] & 0xFF;
                if ((mask & 0x01) != 0 && o + 2 <= sd.length) {
                    a.psm = ((sd[o] & 0xFF) << 8) | (sd[o + 1] & 0xFF);
                    o += 2;
                }
            }
            Endpoint.Info info = Endpoint.parseEndpointInfo(a.endpointInfo);
            a.name = info.name;
            a.deviceType = info.deviceType;
            a.hidden = info.hidden;
            return a;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean looksLikeBase64(byte[] b) {
        if (b.length < 16 || b.length > 32) return false;
        for (byte x : b) {
            char c = (char) (x & 0xFF);
            if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '+' || c == '/' || c == '=')) return false;
        }
        return true;
    }
}
