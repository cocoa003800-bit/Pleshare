package dev.local.sharebridge.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Cipher;

/**
 * One Quick Share TCP connection: length-prefixed frames, the UKEY2 handshake (as either side),
 * the D2D SecureMessage channel and payload reassembly.
 */
public final class Connection implements Closeable {
    private static final int MAX_FRAME = 16 * 1024 * 1024;

    private final java.io.Closeable resource;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final Object writeLock = new Object();

    private byte[] encryptKey, decryptKey, sendHmacKey, recvHmacKey;
    private int sendSeq = 0;
    private int recvSeq = 0;
    private volatile boolean closed;

    /** 4-digit confirmation code, available after the handshake. */
    public String pin;

    public Connection(Socket socket) throws IOException {
        this(socket.getInputStream(), socket.getOutputStream(), socket);
        socket.setTcpNoDelay(true);
    }

    /** Any byte pipe works: TCP, a Bluetooth L2CAP/RFCOMM socket, or a virtual multiplexed stream. */
    public Connection(java.io.InputStream input, java.io.OutputStream output, java.io.Closeable resource) {
        this.resource = resource;
        this.in = new DataInputStream(new BufferedInputStream(input, 256 * 1024));
        this.out = new DataOutputStream(new BufferedOutputStream(output, 256 * 1024));
    }

    /** The underlying pipe (a Socket or a BleSocket). */
    public java.io.Closeable resource() { return resource; }

    // ------------------------------------------------------------------ raw framing

    private byte[] readRaw() throws IOException {
        int len = in.readInt();
        if (len < 0 || len > MAX_FRAME) throw new IOException("bad frame length " + len);
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    private void writeRaw(byte[] b) throws IOException {
        synchronized (writeLock) {
            // length and body in one write, so packet transports (Bluetooth) don't send a 4-byte packet first
            byte[] f = new byte[4 + b.length];
            f[0] = (byte) (b.length >>> 24);
            f[1] = (byte) (b.length >>> 16);
            f[2] = (byte) (b.length >>> 8);
            f[3] = (byte) b.length;
            System.arraycopy(b, 0, f, 4, b.length);
            out.write(f);
            out.flush();
        }
    }

    // ------------------------------------------------------------------ handshake

    /** Receiver side. Returns the raw ConnectionRequest frame that was read first. */
    public Pb.R serverHandshake() throws IOException, GeneralSecurityException {
        Pb.R request = new Pb.R(readRaw());
        Pb.R v1 = request.getMsg(2);
        if (v1 == null || v1.getInt(1, 0) != Frames.OF_CONNECTION_REQUEST)
            throw new IOException("expected connection request, got " + Frames.describeOffline(request));

        byte[] clientInitRaw = readRaw();
        Pb.R clientInitMsg = new Pb.R(clientInitRaw);
        if (clientInitMsg.getInt(1, 0) != Frames.UKEY_CLIENT_INIT) throw new IOException("expected UKEY2 client init");
        Pb.R clientInit = new Pb.R(clientInitMsg.getBytes(2));
        if (clientInit.getInt(1, 0) != 1) throw new IOException("unsupported UKEY2 version");
        byte[] commitment = null;
        for (Pb.R cc : clientInit.getMsgs(3)) {
            if (cc.getInt(1, 0) == Frames.P256_SHA512) commitment = cc.getBytes(2);
        }
        if (commitment == null) {
            writeRaw(Frames.ukeyAlert(3, "no P256 cipher"));
            throw new IOException("peer offers no P256_SHA512 cipher");
        }

        KeyPair kp = Crypto.newP256KeyPair();
        byte[] serverInitRaw = Frames.ukeyServerInit(Crypto.encodeGenericPublicKey(kp.getPublic()));
        writeRaw(serverInitRaw);

        byte[] clientFinishRaw = readRaw();
        if (!MessageDigest.isEqual(Crypto.sha512(clientFinishRaw), commitment))
            throw new IOException("UKEY2 commitment mismatch");
        Pb.R finishMsg = new Pb.R(clientFinishRaw);
        if (finishMsg.getInt(1, 0) != Frames.UKEY_CLIENT_FINISH) throw new IOException("expected UKEY2 client finish");
        byte[] peerKeyBytes = new Pb.R(finishMsg.getBytes(2)).getBytes(1);
        PublicKey peer = Crypto.decodeGenericPublicKey(peerKeyBytes, kp.getPublic());

        deriveKeys(Crypto.ecdh(kp.getPrivate(), peer), clientInitRaw, serverInitRaw, false);
        return request;
    }

    /** Sender side. Sends the ConnectionRequest then runs UKEY2 as the client. */
    public void clientHandshake(String endpointId, String endpointName, byte[] endpointInfo)
            throws IOException, GeneralSecurityException {
        writeRaw(Frames.connectionRequest(endpointId, endpointName, endpointInfo));

        KeyPair kp = Crypto.newP256KeyPair();
        byte[] clientFinishRaw = Frames.ukeyClientFinish(Crypto.encodeGenericPublicKey(kp.getPublic()));
        byte[] clientInitRaw = Frames.ukeyClientInit(Crypto.sha512(clientFinishRaw));
        writeRaw(clientInitRaw);

        byte[] serverInitRaw = readRaw();
        Pb.R msg = new Pb.R(serverInitRaw);
        if (msg.getInt(1, 0) == Frames.UKEY_ALERT) throw new IOException("peer sent UKEY2 alert");
        if (msg.getInt(1, 0) != Frames.UKEY_SERVER_INIT) throw new IOException("expected UKEY2 server init");
        Pb.R serverInit = new Pb.R(msg.getBytes(2));
        if (serverInit.getInt(3, 0) != Frames.P256_SHA512) throw new IOException("peer chose unsupported cipher");
        PublicKey peer = Crypto.decodeGenericPublicKey(serverInit.getBytes(4), kp.getPublic());

        writeRaw(clientFinishRaw);
        deriveKeys(Crypto.ecdh(kp.getPrivate(), peer), clientInitRaw, serverInitRaw, true);
    }

    private void deriveKeys(byte[] sharedX, byte[] clientInitRaw, byte[] serverInitRaw, boolean isClient)
            throws GeneralSecurityException {
        byte[] dhs = Crypto.sha256(sharedX);
        byte[] info = new byte[clientInitRaw.length + serverInitRaw.length];
        System.arraycopy(clientInitRaw, 0, info, 0, clientInitRaw.length);
        System.arraycopy(serverInitRaw, 0, info, clientInitRaw.length, serverInitRaw.length);

        byte[] authString = Crypto.hkdf(dhs, Crypto.utf8("UKEY2 v1 auth"), info, 32);
        byte[] nextSecret = Crypto.hkdf(dhs, Crypto.utf8("UKEY2 v1 next"), info, 32);

        byte[] d2dSalt = Crypto.sha256(Crypto.utf8("D2D"));
        byte[] clientKey = Crypto.hkdf(nextSecret, d2dSalt, Crypto.utf8("client"), 32);
        byte[] serverKey = Crypto.hkdf(nextSecret, d2dSalt, Crypto.utf8("server"), 32);

        byte[] smSalt = Crypto.sha256(Crypto.utf8("SecureMessage"));
        byte[] mine = isClient ? clientKey : serverKey;
        byte[] theirs = isClient ? serverKey : clientKey;
        encryptKey = Crypto.hkdf(mine, smSalt, Crypto.utf8("ENC:2"), 32);
        sendHmacKey = Crypto.hkdf(mine, smSalt, Crypto.utf8("SIG:1"), 32);
        decryptKey = Crypto.hkdf(theirs, smSalt, Crypto.utf8("ENC:2"), 32);
        recvHmacKey = Crypto.hkdf(theirs, smSalt, Crypto.utf8("SIG:1"), 32);

        pin = Crypto.pinCode(authString);
    }

    /** Exchange of the plaintext ConnectionResponse frames that ends the handshake. */
    public void sendPlainConnectionResponse() throws IOException {
        writeRaw(Frames.connectionResponse(true));
    }

    public Pb.R readPlainOffline() throws IOException {
        return new Pb.R(readRaw());
    }

    // ------------------------------------------------------------------ encrypted channel

    public void sendOffline(byte[] offlineFrame) throws IOException {
        try {
            synchronized (writeLock) {
                sendSeq++;
                byte[] d2d = new Pb.W().bytes(1, offlineFrame).varint(2, sendSeq).toByteArray();
                byte[] iv = Crypto.random(16);
                byte[] body = Crypto.aesCbc(Cipher.ENCRYPT_MODE, encryptKey, iv, d2d);
                byte[] gcmMeta = new Pb.W().varint(1, 13 /* DEVICE_TO_DEVICE_MESSAGE */).varint(2, 1).toByteArray();
                Pb.W header = new Pb.W()
                        .varint(1, 1 /* HMAC_SHA256 */)
                        .varint(2, 2 /* AES_256_CBC */)
                        .bytes(5, iv)
                        .bytes(6, gcmMeta);
                byte[] headerAndBody = new Pb.W().msg(1, header).bytes(2, body).toByteArray();
                byte[] sig = Crypto.hmacSha256(sendHmacKey, headerAndBody);
                writeRaw(new Pb.W().bytes(1, headerAndBody).bytes(2, sig).toByteArray());
            }
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    /** Reads and decrypts one OfflineFrame; returns its V1Frame. */
    public Pb.R readOffline() throws IOException {
        byte[] raw = readRaw();
        try {
            Pb.R sm = new Pb.R(raw);
            byte[] headerAndBody = sm.getBytes(1);
            byte[] sig = sm.getBytes(2);
            if (headerAndBody == null || sig == null) throw new IOException("malformed SecureMessage");
            if (!MessageDigest.isEqual(Crypto.hmacSha256(recvHmacKey, headerAndBody), sig))
                throw new IOException("SecureMessage signature mismatch");
            Pb.R hb = new Pb.R(headerAndBody);
            Pb.R header = hb.getMsg(1);
            byte[] iv = header.getBytes(5);
            byte[] d2dBytes = Crypto.aesCbc(Cipher.DECRYPT_MODE, decryptKey, iv, hb.getBytes(2));
            Pb.R d2d = new Pb.R(d2dBytes);
            int seq = d2d.getInt(2, 0);
            if (seq <= recvSeq) throw new IOException("replayed frame: seq " + seq + " after " + recvSeq);
            recvSeq = seq;
            Pb.R frame = new Pb.R(d2d.getBytes(1));
            Pb.R v1 = frame.getMsg(2);
            if (v1 == null) throw new IOException("empty offline frame");
            return v1;
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    // ------------------------------------------------------------------ payloads

    /** Sends a sharing.nearby.Frame as a BYTES payload (data chunk + empty last chunk). */
    public void sendSharingFrame(byte[] frame) throws IOException {
        long id = Crypto.RNG.nextLong() & Long.MAX_VALUE;
        sendBytesPayload(id, frame);
    }

    public void sendBytesPayload(long id, byte[] data) throws IOException {
        sendOffline(Frames.payloadChunk(id, Frames.PAYLOAD_BYTES, data.length, 0, 0, data, 0, data.length));
        sendOffline(Frames.payloadChunk(id, Frames.PAYLOAD_BYTES, data.length, data.length, Frames.FLAG_LAST_CHUNK,
                null, 0, 0));
    }

    public void sendKeepAlive(boolean ack) throws IOException {
        sendOffline(Frames.keepAlive(ack));
    }

    public void sendDisconnection() throws IOException {
        sendOffline(Frames.disconnection());
    }

    /** Reassembles BYTES payloads from PayloadTransfer frames. */
    public static final class BytesAssembler {
        private final Map<Long, java.io.ByteArrayOutputStream> buffers = new HashMap<>();

        /** Feeds one chunk; returns the full payload when the last chunk arrives, else null. */
        public byte[] feed(long id, byte[] body, int flags) {
            java.io.ByteArrayOutputStream buf = buffers.computeIfAbsent(id, k -> new java.io.ByteArrayOutputStream());
            if (body != null) buf.write(body, 0, body.length);
            if ((flags & Frames.FLAG_LAST_CHUNK) != 0) {
                buffers.remove(id);
                return buf.toByteArray();
            }
            return null;
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            resource.close();
        } catch (IOException ignored) {
        }
    }

    public boolean isClosed() { return closed; }
}
