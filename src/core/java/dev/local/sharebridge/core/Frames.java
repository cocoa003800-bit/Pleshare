package dev.local.sharebridge.core;

/**
 * Builders and field numbers for the three protobuf layers Quick Share uses:
 * location.nearby.connections.OfflineFrame (transport), securegcm UKEY2 / securemessage (crypto),
 * sharing.nearby.Frame (the file-sharing application layer, carried inside BYTES payloads).
 */
public final class Frames {
    private Frames() {}

    // ---- OfflineFrame.V1Frame.FrameType
    public static final int OF_CONNECTION_REQUEST = 1, OF_CONNECTION_RESPONSE = 2, OF_PAYLOAD_TRANSFER = 3,
            OF_BANDWIDTH_UPGRADE = 4, OF_KEEP_ALIVE = 5, OF_DISCONNECTION = 6, OF_PAIRED_KEY_ENCRYPTION = 7;

    // ---- PayloadTransferFrame
    public static final int PACKET_DATA = 1, PACKET_CONTROL = 2;
    public static final int PAYLOAD_BYTES = 1, PAYLOAD_FILE = 2, PAYLOAD_STREAM = 3;
    public static final int FLAG_LAST_CHUNK = 1;

    // ---- sharing.nearby.V1Frame.FrameType
    public static final int SF_INTRODUCTION = 1, SF_RESPONSE = 2, SF_PAIRED_KEY_ENCRYPTION = 3,
            SF_PAIRED_KEY_RESULT = 4, SF_CERTIFICATE_INFO = 5, SF_CANCEL = 6, SF_PROGRESS_UPDATE = 7;
    public static final int SHARE_ACCEPT = 1, SHARE_REJECT = 2, SHARE_NOT_ENOUGH_SPACE = 3,
            SHARE_UNSUPPORTED = 4, SHARE_TIMED_OUT = 5;
    public static final int PAIRED_KEY_UNABLE = 3;

    // ---- FileMetadata.Type / TextMetadata.Type
    public static final int FILE_UNKNOWN = 0, FILE_IMAGE = 1, FILE_VIDEO = 2, FILE_APP = 3, FILE_AUDIO = 4;
    public static final int TEXT_TEXT = 1, TEXT_URL = 2;

    // ---- UKEY2
    public static final int UKEY_ALERT = 1, UKEY_CLIENT_INIT = 2, UKEY_SERVER_INIT = 3, UKEY_CLIENT_FINISH = 4;
    public static final int P256_SHA512 = 100;
    public static final String NEXT_PROTOCOL = "AES_256_CBC-HMAC_SHA256";

    public static final int MEDIUM_WIFI_LAN = 5;
    public static final int OS_ANDROID = 1;

    // ---------------------------------------------------------------- OfflineFrame builders

    public static byte[] offline(int type, int bodyField, Pb.W body) {
        Pb.W v1 = new Pb.W().varint(1, type);
        if (body != null) v1.msg(bodyField, body);
        return new Pb.W().varint(1, 1).msg(2, v1).toByteArray();
    }

    public static byte[] connectionRequest(String endpointId, String endpointName, byte[] endpointInfo) {
        Pb.W req = new Pb.W()
                .string(1, endpointId)
                .string(2, endpointName)
                .varint(5, MEDIUM_WIFI_LAN)
                .bytes(6, endpointInfo);
        return offline(OF_CONNECTION_REQUEST, 2, req);
    }

    public static byte[] connectionResponse(boolean accept) {
        Pb.W resp = new Pb.W()
                .varint(1, accept ? 0 : 1)
                .varint(3, accept ? 1 : 2)
                .msg(4, new Pb.W().varint(1, OS_ANDROID));
        return offline(OF_CONNECTION_RESPONSE, 3, resp);
    }

    public static byte[] keepAlive(boolean ack) {
        return offline(OF_KEEP_ALIVE, 6, new Pb.W().bool(1, ack));
    }

    public static byte[] disconnection() {
        return offline(OF_DISCONNECTION, 7, new Pb.W());
    }

    public static byte[] payloadChunk(long payloadId, int payloadType, long totalSize, long offset, int flags,
                                      byte[] body, int bodyOff, int bodyLen) {
        Pb.W header = new Pb.W()
                .varint(1, payloadId)
                .varint(2, payloadType)
                .varint(3, totalSize)
                .bool(4, false);
        byte[] b = body;
        if (body != null && (bodyOff != 0 || bodyLen != body.length)) {
            b = new byte[bodyLen];
            System.arraycopy(body, bodyOff, b, 0, bodyLen);
        }
        Pb.W chunk = new Pb.W().varint(1, flags).varint(2, offset);
        if (b != null) chunk.bytes(3, b);
        Pb.W transfer = new Pb.W().varint(1, PACKET_DATA).msg(2, header).msg(3, chunk);
        return offline(OF_PAYLOAD_TRANSFER, 4, transfer);
    }

    // ---------------------------------------------------------------- sharing.nearby.Frame builders

    public static byte[] sharing(int type, int bodyField, Pb.W body) {
        Pb.W v1 = new Pb.W().varint(1, type);
        if (body != null) v1.msg(bodyField, body);
        return new Pb.W().varint(1, 1).msg(2, v1).toByteArray();
    }

    public static byte[] sharingPairedKeyEncryption() {
        Pb.W pke = new Pb.W().bytes(1, Crypto.random(72)).bytes(2, Crypto.random(6));
        return sharing(SF_PAIRED_KEY_ENCRYPTION, 4, pke);
    }

    public static byte[] sharingPairedKeyResult() {
        return sharing(SF_PAIRED_KEY_RESULT, 5, new Pb.W().varint(1, PAIRED_KEY_UNABLE));
    }

    public static byte[] sharingResponse(int status) {
        return sharing(SF_RESPONSE, 3, new Pb.W().varint(1, status));
    }

    public static byte[] sharingCancel() {
        return sharing(SF_CANCEL, 0, null);
    }

    // ---------------------------------------------------------------- UKEY2

    public static byte[] ukey(int type, byte[] data) {
        return new Pb.W().varint(1, type).bytes(2, data).toByteArray();
    }

    public static byte[] ukeyClientInit(byte[] commitment) {
        Pb.W cc = new Pb.W().varint(1, P256_SHA512).bytes(2, commitment);
        Pb.W init = new Pb.W()
                .varint(1, 1)
                .bytes(2, Crypto.random(32))
                .msg(3, cc)
                .string(4, NEXT_PROTOCOL);
        return ukey(UKEY_CLIENT_INIT, init.toByteArray());
    }

    public static byte[] ukeyServerInit(byte[] genericPublicKey) {
        Pb.W init = new Pb.W()
                .varint(1, 1)
                .bytes(2, Crypto.random(32))
                .varint(3, P256_SHA512)
                .bytes(4, genericPublicKey);
        return ukey(UKEY_SERVER_INIT, init.toByteArray());
    }

    public static byte[] ukeyClientFinish(byte[] genericPublicKey) {
        return ukey(UKEY_CLIENT_FINISH, new Pb.W().bytes(1, genericPublicKey).toByteArray());
    }

    public static byte[] ukeyAlert(int type, String message) {
        return ukey(UKEY_ALERT, new Pb.W().varint(1, type).string(2, message).toByteArray());
    }

    public static String describeOffline(Pb.R frame) {
        Pb.R v1 = frame.getMsg(2);
        return v1 == null ? "?" : "offline type " + v1.getInt(1, 0);
    }
}
