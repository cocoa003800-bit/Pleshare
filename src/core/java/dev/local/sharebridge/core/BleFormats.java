package dev.local.sharebridge.core;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * Byte layouts for the Nearby/Quick Share BLE presence advertisements on service 0xFEF3.
 *
 *  fast body        [ver/pcp=0x23][endpoint_id 4][info_len][EndpointInfo]
 *  framed fast      [0x4A][body_len][fast body][sha256(body)[0..2]] (+ extra fields)
 *  GATT slot value  [ver2/socket2][service_id_hash 3][u32 len][fast body][sha256(body)[0..2]]
 *  GATT header      [ver2|ext|numSlots][bloom 10][adv hash 4][psm 2]
 */
public final class BleFormats {
    private BleFormats() {}

    public static final String SERVICE_UUID = "0000fef3-0000-1000-8000-00805f9b34fb";
    public static final String SERVICE_ID = "NearbySharing";
    public static final int SLOT_COUNT = 16;

    /** Sender-side "fast initiation" pulse that wakes nearby Quick Share receivers. */
    public static final String FAST_INIT_UUID = "0000fe2c-0000-1000-8000-00805f9b34fb";

    /**
     * 23-byte 0xFE2C service data: model id FC128E, metadata 0x00 (version 0, type NOTIFY), tx power 0x42,
     * 9 zero UWB bytes, one salt byte, then the first 8 bytes of SHA-256(endpoint id). The hash must be
     * non-zero or Samsung treats the pulse as silent.
     */
    public static byte[] fastInitPayload(String endpointId) {
        byte[] out = new byte[23];
        out[0] = (byte) 0xFC;
        out[1] = 0x12;
        out[2] = (byte) 0x8E;
        out[3] = 0x00;
        out[4] = 0x42;
        out[14] = (byte) Crypto.RNG.nextInt(256);
        byte[] hash = sha256(endpointId.getBytes(StandardCharsets.UTF_8));
        System.arraycopy(hash, 0, out, 15, 8);
        return out;
    }

    public static String slotUuid(int slot) {
        return String.format("00000000-0000-3000-8000-%012x", slot);
    }

    public static byte[] serviceIdHash() {
        try {
            return Arrays.copyOf(Crypto.sha256(SERVICE_ID.getBytes(StandardCharsets.UTF_8)), 3);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] sha256(byte[] b) {
        try {
            return Crypto.sha256(b);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] fastBody(String endpointId, byte[] endpointInfo) {
        byte[] id = endpointId.getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[6 + endpointInfo.length];
        out[0] = 0x23; // version 1, PCP_HIGH (3)
        System.arraycopy(id, 0, out, 1, 4);
        out[5] = (byte) endpointInfo.length;
        System.arraycopy(endpointInfo, 0, out, 6, endpointInfo.length);
        return out;
    }

    /** Extended-advertising 0xFEF3 value: framed fast advertisement + RX instant-connection extra field. */
    public static byte[] framedFastWithRx(String endpointId, byte[] endpointInfo, byte[] rxAdvertisement) {
        return framedFastWithRx(endpointId, endpointInfo, rxAdvertisement, 0);
    }

    /** As above, plus our BLE L2CAP channel (PSM) so senders without a shared network can connect. */
    public static byte[] framedFastWithRx(String endpointId, byte[] endpointInfo, byte[] rxAdvertisement, int psm) {
        byte[] body = fastBody(endpointId, endpointInfo);
        byte[] token = Arrays.copyOf(sha256(body), 2);
        int mask = (psm > 0 ? 0x01 : 0) | (rxAdvertisement != null ? 0x02 : 0);
        int extra = mask == 0 ? 0 : 1 + (psm > 0 ? 2 : 0) + (rxAdvertisement == null ? 0 : 1 + rxAdvertisement.length);
        byte[] out = new byte[2 + body.length + 2 + extra];
        out[0] = 0x4A;
        out[1] = (byte) body.length;
        System.arraycopy(body, 0, out, 2, body.length);
        System.arraycopy(token, 0, out, 2 + body.length, 2);
        int o = 2 + body.length + 2;
        if (mask != 0) out[o++] = (byte) mask; // extra fields: PSM, then RX instant connection
        if (psm > 0) {
            out[o++] = (byte) (psm >>> 8);
            out[o++] = (byte) psm;
        }
        if (rxAdvertisement != null) {
            out[o++] = (byte) rxAdvertisement.length;
            System.arraycopy(rxAdvertisement, 0, out, o, rxAdvertisement.length);
        }
        return out;
    }

    /** Non-fast Mediums wrapper published in GATT advertisement slot 0. */
    public static byte[] gattAdvertisement(String endpointId, byte[] endpointInfo) {
        return gattAdvertisement(endpointId, endpointInfo, 0);
    }

    public static byte[] gattAdvertisement(String endpointId, byte[] endpointInfo, int psm) {
        byte[] data = fastBody(endpointId, endpointInfo);
        byte[] hash = serviceIdHash();
        byte[] out = new byte[1 + 3 + 4 + data.length + 2 + (psm > 0 ? 3 : 0)];
        int o = 0;
        out[o++] = (byte) ((2 << 5) | (2 << 2)); // version 2, socket version 2, not fast
        System.arraycopy(hash, 0, out, o, 3);
        o += 3;
        out[o++] = (byte) (data.length >>> 24);
        out[o++] = (byte) (data.length >>> 16);
        out[o++] = (byte) (data.length >>> 8);
        out[o++] = (byte) data.length;
        System.arraycopy(data, 0, out, o, data.length);
        o += data.length;
        System.arraycopy(Arrays.copyOf(sha256(data), 2), 0, out, o, 2);
        o += 2;
        if (psm > 0) {
            out[o++] = 0x01; // extra field: PSM
            out[o++] = (byte) (psm >>> 8);
            out[o] = (byte) psm;
        }
        return out;
    }

    /** Legacy-advertising 0xFEF3 value pointing scanners at the GATT slot. */
    public static byte[] gattHeader(byte[] gattAdvertisement, boolean supportsExtended) {
        return gattHeader(gattAdvertisement, supportsExtended, 0);
    }

    public static byte[] gattHeader(byte[] gattAdvertisement, boolean supportsExtended, int psm) {
        byte[] dummy = Crypto.random(128);
        Bloom bloom = new Bloom();
        bloom.add(dummy);
        bloom.add(SERVICE_ID.getBytes(StandardCharsets.UTF_8));
        byte[] dummyHash = Arrays.copyOf(sha256(dummy), 4);
        byte[] chained = new byte[dummyHash.length + gattAdvertisement.length];
        System.arraycopy(dummyHash, 0, chained, 0, 4);
        System.arraycopy(gattAdvertisement, 0, chained, 4, gattAdvertisement.length);
        byte[] advHash = Arrays.copyOf(sha256(chained), 4);

        byte[] out = new byte[17];
        out[0] = (byte) ((2 << 5) | (supportsExtended ? 0x10 : 0) | 1);
        System.arraycopy(bloom.toBytes(), 0, out, 1, 10);
        System.arraycopy(advHash, 0, out, 11, 4);
        out[15] = (byte) (psm >>> 8);
        out[16] = (byte) psm;
        return out;
    }

    /** 80-bit bloom filter over service ids, MurmurHash3 x64 128 (low 64 bits), 5 probes. */
    static final class Bloom {
        private final boolean[] bits = new boolean[80];

        void add(byte[] b) {
            long low = murmur3Low64(b);
            int h1 = (int) low;
            int h2 = (int) (low >>> 32);
            for (int i = 1; i <= 5; i++) {
                int c = h1 + i * h2;
                if (c < 0) c = ~c;
                bits[c % bits.length] = true;
            }
        }

        byte[] toBytes() {
            byte[] out = new byte[10];
            for (int i = 0; i < 80; i++) if (bits[i]) out[i / 8] |= (byte) (1 << (i % 8));
            return out;
        }
    }

    private static final long C1 = 0x87c37b91114253d5L, C2 = 0x4cf5ad432745937fL;

    static long murmur3Low64(byte[] b) {
        long h1 = 0, h2 = 0;
        int blockEnd = b.length & ~15;
        for (int o = 0; o < blockEnd; o += 16) {
            long k1 = le64(b, o), k2 = le64(b, o + 8);
            k1 *= C1; k1 = Long.rotateLeft(k1, 31); k1 *= C2; h1 ^= k1;
            h1 = Long.rotateLeft(h1, 27); h1 += h2; h1 = h1 * 5 + 0x52dce729L;
            k2 *= C2; k2 = Long.rotateLeft(k2, 33); k2 *= C1; h2 ^= k2;
            h2 = Long.rotateLeft(h2, 31); h2 += h1; h2 = h2 * 5 + 0x38495ab5L;
        }
        long k1 = 0, k2 = 0;
        int tail = b.length - blockEnd;
        for (int i = 0; i < Math.min(tail, 8); i++) k1 |= (b[blockEnd + i] & 0xFFL) << (8 * i);
        for (int i = 8; i < tail; i++) k2 |= (b[blockEnd + i] & 0xFFL) << (8 * (i - 8));
        if (tail > 8) { k2 *= C2; k2 = Long.rotateLeft(k2, 33); k2 *= C1; h2 ^= k2; }
        if (tail > 0) { k1 *= C1; k1 = Long.rotateLeft(k1, 31); k1 *= C2; h1 ^= k1; }
        h1 ^= b.length;
        h2 ^= b.length;
        h1 += h2;
        h2 += h1;
        h1 = fmix(h1);
        h2 = fmix(h2);
        return h1 + h2;
    }

    private static long fmix(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return k;
    }

    private static long le64(byte[] b, int o) {
        long v = 0;
        for (int i = 0; i < 8; i++) v |= (b[o + i] & 0xFFL) << (8 * i);
        return v;
    }
}
