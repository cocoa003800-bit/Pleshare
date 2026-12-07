package dev.local.sharebridge.core;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Nearby's BLE socket over a raw Bluetooth byte pipe (L2CAP CoC), as stock Quick Share uses when the
 * devices share no network:
 *
 *  physical packet   [u32 length][bytes]
 *  data connection   client → [0x03]     server → [0x17]
 *  control packet    [00 00 00] + SocketControlFrame (introduction / disconnection / ack)
 *  data packet       [service hash FC9F5E] + bytes of the multiplex stream
 *  multiplex stream  [u32 length][MultiplexFrame] ... — one virtual socket opened with
 *                    CONNECTION_REQUEST / CONNECTION_RESPONSE, then DATA frames
 *
 * The virtual socket's streams carry the normal Quick Share protocol (same as over TCP).
 */
public final class BleSocket implements Closeable {
    private static final int CMD_REQUEST_DATA_CONNECTION = 3, CMD_DATA_CONNECTION_READY = 23;
    private static final int CTRL_INTRODUCTION = 1, CTRL_DISCONNECTION = 2, CTRL_ACK = 3;
    private static final int MUX_CONTROL = 1, MUX_DATA = 2;
    private static final int MUX_REQUEST = 1, MUX_RESPONSE = 2, MUX_DISCONNECT = 3;
    private static final byte[] CONTROL_PREFIX = new byte[3];
    private static final int MAX_DATA_CHUNK = 16 * 1024;

    private final DataInputStream in;
    private final OutputStream out;
    private final Closeable physical;
    private final boolean client;
    private final Object writeLock = new Object();
    private final byte[] serviceHash = BleFormats.serviceIdHash();
    private final QueueInputStream virtualIn = new QueueInputStream();
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile boolean accepted;
    /** false = plain stream: Quick Share bytes go straight into data packets (what Samsung peers do). */
    private volatile boolean mux = true;
    /** Tag on our outgoing plain-mode data packets; a sender switches to the salted hash (see connectDirect). */
    private volatile byte[] outTag;
    private final java.util.concurrent.atomic.AtomicLong sentData = new java.util.concurrent.atomic.AtomicLong(); // bytes
    private final java.util.concurrent.atomic.AtomicLong ackedData = new java.util.concurrent.atomic.AtomicLong(); // bytes
    private volatile boolean peerGone;
    private boolean modeDecided;
    private volatile long lastRx;
    private volatile boolean closed;
    private byte[] saltedHash;
    private String salt;
    private final ByteArrayOutputStream muxBuffer = new ByteArrayOutputStream();

    private BleSocket(InputStream in, OutputStream out, Closeable physical, boolean client) {
        this.in = new DataInputStream(in);
        this.out = out;
        this.physical = physical;
        this.client = client;
    }

    /** Sender side: open the data connection and one virtual socket; blocks until accepted. */
    public static BleSocket connect(InputStream in, OutputStream out, Closeable physical) throws IOException {
        return connect(in, out, physical, false);
    }

    /**
     * @param rawHandshake send the data-connection request as a bare byte (what older / Samsung builds
     *                     expect) instead of a length-framed packet (newer Google builds).
     */
    public static BleSocket connect(InputStream in, OutputStream out, Closeable physical, boolean rawHandshake)
            throws IOException {
        BleSocket s = new BleSocket(in, out, physical, true);
        // a peer that never answers must not hang us: close the pipe after a timeout
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(rawHandshake ? 5_000 : 10_000);
                if (!s.accepted) s.close();
            } catch (InterruptedException ignored) {
            }
        }, "ble-connect-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        boolean ok;
        if (rawHandshake) {
            synchronized (s.writeLock) {
                out.write(CMD_REQUEST_DATA_CONNECTION);
                out.flush();
            }
            int first = s.in.read();
            if (first < 0) throw new EOFException();
            if (first == CMD_DATA_CONNECTION_READY) {
                ok = true;
            } else {
                // reply came back framed: [00 00 00 len][0x17]
                byte[] rest = new byte[3];
                s.in.readFully(rest);
                int len = (first << 24) | ((rest[0] & 0xFF) << 16) | ((rest[1] & 0xFF) << 8) | (rest[2] & 0xFF);
                if (len <= 0 || len > 512) throw new IOException("bad BLE handshake reply");
                byte[] p = new byte[len];
                s.in.readFully(p);
                ok = (p[0] & 0xFF) == CMD_DATA_CONNECTION_READY;
            }
        } else {
            s.writePacket(new byte[] {CMD_REQUEST_DATA_CONNECTION});
            byte[] resp = s.readPacket();
            ok = resp.length >= 1 && (resp[0] & 0xFF) == CMD_DATA_CONNECTION_READY;
        }
        if (!ok) {
            s.close();
            throw new IOException("BLE data connection refused");
        }
        s.writePacket(s.controlPacket(new Pb.W().varint(1, CTRL_INTRODUCTION)
                .msg(2, new Pb.W().bytes(1, s.serviceHash).varint(2, 2))));
        s.salt = Crypto.hex(Crypto.random(8)).toLowerCase();
        s.saltedHash = saltedHash(s.salt);
        s.sendMux(muxControl(s.saltedHash, s.salt, MUX_REQUEST, new Pb.W()));
        s.startPump();
        try {
            if (!s.ready.await(10, TimeUnit.SECONDS) || !s.accepted) {
                s.close();
                throw new IOException("BLE virtual socket not accepted");
            }
        } catch (InterruptedException e) {
            s.close();
            throw new IOException(e);
        }
        return s;
    }

    /**
     * Sender side, plain-stream mode — exactly what a Samsung phone does when it sends to us:
     * framed data-connection request → wait for the reply → socket introduction carrying a salt
     * string → Quick Share frames directly (no multiplex). Fails if the peer stays silent.
     */
    public static BleSocket connectDirect(InputStream in, OutputStream out, Closeable physical) throws IOException {
        BleSocket s = new BleSocket(in, out, physical, true);
        s.mux = false;
        s.modeDecided = true;
        Thread handshakeWatchdog = new Thread(() -> {
            try {
                Thread.sleep(5_000);
                if (!s.accepted) s.close();
            } catch (InterruptedException ignored) {
            }
        }, "ble-direct-handshake");
        handshakeWatchdog.setDaemon(true);
        handshakeWatchdog.start();
        s.writePacket(new byte[] {CMD_REQUEST_DATA_CONNECTION});
        int first = s.in.read();
        if (first < 0) throw new EOFException();
        boolean ready;
        if (first == CMD_DATA_CONNECTION_READY) {
            ready = true; // bare reply
        } else {
            byte[] rest = new byte[3];
            s.in.readFully(rest);
            int len = (first << 24) | ((rest[0] & 0xFF) << 16) | ((rest[1] & 0xFF) << 8) | (rest[2] & 0xFF);
            if (len <= 0 || len > 512) throw new IOException("bad BLE handshake reply");
            byte[] p = new byte[len];
            s.in.readFully(p);
            ready = (p[0] & 0xFF) == CMD_DATA_CONNECTION_READY;
        }
        if (!ready) {
            s.close();
            throw new IOException("BLE data connection refused");
        }
        // salt: 22 url-safe characters, like the stock sender's introduction
        String salt = Endpoint.b64url(Crypto.random(16));
        // a Samsung receiver tags its packets with SHA-256("NearbySharing" + salt)[0..3] and only accepts
        // our later packets under the same tag
        s.outTag = saltedHash(salt);
        s.writePacket(s.controlPacket(new Pb.W().varint(1, CTRL_INTRODUCTION)
                .msg(2, new Pb.W().bytes(1, s.serviceHash).varint(2, 2).string(3, salt))));
        s.accepted = true;
        s.ready.countDown();
        s.lastRx = System.currentTimeMillis();
        s.startPump();
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(8_000);
                if (s.lastRx == s.startedAt && !s.closed) s.close(); // nothing ever came back
            } catch (InterruptedException ignored) {
            }
        }, "ble-direct-watchdog");
        watchdog.setDaemon(true);
        s.startedAt = s.lastRx;
        watchdog.start();
        return s;
    }

    private volatile long startedAt;
    private byte[] firstPacket;

    /** Receiver side: answer the data-connection request; the virtual socket opens when the peer asks. */
    public static BleSocket accept(InputStream in, OutputStream out, Closeable physical) throws IOException {
        BleSocket s = new BleSocket(in, out, physical, false);
        int first = s.in.read();
        if (first < 0) throw new EOFException();
        if (first == CMD_REQUEST_DATA_CONNECTION) {
            // unframed single-byte request → unframed reply
            synchronized (s.writeLock) {
                out.write(CMD_DATA_CONNECTION_READY);
                out.flush();
            }
        } else {
            byte[] rest = new byte[3];
            s.in.readFully(rest);
            int len = (first << 24) | ((rest[0] & 0xFF) << 16) | ((rest[1] & 0xFF) << 8) | (rest[2] & 0xFF);
            if (len <= 0 || len > 512) throw new IOException("unexpected BLE socket start");
            byte[] pkt = new byte[len];
            s.in.readFully(pkt);
            if ((pkt[0] & 0xFF) == CMD_REQUEST_DATA_CONNECTION) {
                s.writePacket(new byte[] {CMD_DATA_CONNECTION_READY});
            } else {
                s.firstPacket = pkt; // no handshake: the stream starts right away (plain mode)
            }
        }
        s.startPump();
        return s;
    }

    /** Receiver: wait until the sender opened its virtual socket. */
    public boolean awaitOpen(long ms) throws InterruptedException {
        return ready.await(ms, TimeUnit.MILLISECONDS) && accepted;
    }

    public InputStream input() { return virtualIn; }

    public OutputStream output() {
        return new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }

            @Override public void write(byte[] b, int off, int len) throws IOException {
                // keep each physical packet modest; stock peers buffer per packet
                for (int o = off; o < off + len; o += MAX_DATA_CHUNK) {
                    byte[] chunk = Arrays.copyOfRange(b, o, Math.min(off + len, o + MAX_DATA_CHUNK));
                    if (!mux) {
                        byte[] p = new byte[3 + chunk.length];
                        System.arraycopy(outTag != null ? outTag : serviceHash, 0, p, 0, 3);
                        System.arraycopy(chunk, 0, p, 3, chunk.length);
                        writePacket(p);
                        sentData.addAndGet(p.length);
                        continue;
                    }
                    sendMux(new Pb.W().msg(1, new Pb.W().bytes(1, saltedHash)).varint(2, MUX_DATA)
                            .msg(4, new Pb.W().bytes(1, chunk)).toByteArray());
                }
            }

            @Override public void close() { BleSocket.this.close(); }
        };
    }

    // ------------------------------------------------------------------ framing

    private static byte[] saltedHash(String salt) {
        try {
            return Arrays.copyOf(Crypto.sha256((BleFormats.SERVICE_ID + salt).getBytes(StandardCharsets.UTF_8)), 3);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] muxControl(byte[] saltedHash, String salt, int type, Pb.W body) {
        Pb.W control = new Pb.W().varint(1, type);
        if (type == MUX_REQUEST) control.msg(2, body);
        else if (type == MUX_RESPONSE) control.msg(3, body);
        else control.msg(4, body);
        Pb.W header = new Pb.W().bytes(1, saltedHash);
        if (salt != null) header.string(2, salt);
        return new Pb.W().msg(1, header).varint(2, MUX_CONTROL).msg(3, control).toByteArray();
    }

    private byte[] controlPacket(Pb.W frame) {
        byte[] f = frame.toByteArray();
        byte[] p = new byte[3 + f.length];
        System.arraycopy(f, 0, p, 3, f.length);
        return p;
    }

    private void writePacket(byte[] p) throws IOException {
        synchronized (writeLock) {
            byte[] buf = new byte[4 + p.length];
            buf[0] = (byte) (p.length >>> 24);
            buf[1] = (byte) (p.length >>> 16);
            buf[2] = (byte) (p.length >>> 8);
            buf[3] = (byte) p.length;
            System.arraycopy(p, 0, buf, 4, p.length);
            out.write(buf);
            out.flush();
        }
    }

    private byte[] readPacket() throws IOException {
        int len = in.readInt();
        if (len <= 0 || len > 4 * 1024 * 1024) throw new IOException("bad BLE packet length " + len);
        byte[] p = new byte[len];
        in.readFully(p);
        return p;
    }

    /** One multiplex frame, length-prefixed, inside one data packet. */
    private void sendMux(byte[] frame) throws IOException {
        if (closed) throw new IOException("BLE socket closed");
        byte[] p = new byte[3 + 4 + frame.length];
        System.arraycopy(serviceHash, 0, p, 0, 3);
        p[3] = (byte) (frame.length >>> 24);
        p[4] = (byte) (frame.length >>> 16);
        p[5] = (byte) (frame.length >>> 8);
        p[6] = (byte) frame.length;
        System.arraycopy(frame, 0, p, 7, frame.length);
        writePacket(p);
    }

    private void startPump() {
        Thread t = new Thread(this::pump, client ? "ble-socket-client" : "ble-socket-server");
        t.setDaemon(true);
        t.start();
    }

    private void pump() {
        try {
            while (!closed) {
                byte[] p;
                if (firstPacket != null) {
                    p = firstPacket;
                    firstPacket = null;
                } else {
                    p = readPacket();
                }
                if (p.length < 3) continue;
                byte[] prefix = Arrays.copyOf(p, 3);
                if (Arrays.equals(prefix, CONTROL_PREFIX)) {
                    Pb.R ctl = new Pb.R(Arrays.copyOfRange(p, 3, p.length));
                    if (ctl.getInt(1, 0) == CTRL_ACK) {
                        Pb.R ack = ctl.getMsg(4);
                        if (ack != null) ackedData.addAndGet(ack.getLong(2, 0));
                    }
                    if (ctl.getInt(1, 0) == CTRL_DISCONNECTION) {
                        peerGone = true;
                        break;
                    }
                } else {
                    // Data packet. Its 3-byte tag is the service hash, or — from Samsung receivers — a hash
                    // salted with our introduction's salt; either way it belongs to our one stream.
                    byte[] payload = Arrays.copyOfRange(p, 3, p.length);
                    // acknowledge the whole packet length (tag included) with the peer's own tag;
                    // a wrong size makes the sender wait ~2 s before every packet
                    writePacket(controlPacket(new Pb.W().varint(1, CTRL_ACK)
                            .msg(4, new Pb.W().bytes(1, prefix).varint(2, p.length))));
                    lastRx = System.currentTimeMillis();
                    if (!client && !modeDecided) {
                        // multiplex frames start with [u32 len][0x0A header]; plain Quick Share frames with [u32 len][0x08]
                        modeDecided = true;
                        if (payload.length > 4 && payload[4] != 0x0A) {
                            mux = false;
                            accepted = true;
                            ready.countDown();
                        }
                    }
                    if (!mux) {
                        if (payload.length > 0) virtualIn.offer(payload);
                        continue;
                    }
                    muxBuffer.write(payload, 0, payload.length);
                    drainMux();
                }
            }
        } catch (IOException | RuntimeException ignored) {
        } finally {
            close();
        }
    }

    private void drainMux() throws IOException {
        byte[] buf = muxBuffer.toByteArray();
        int o = 0;
        while (buf.length - o >= 4) {
            int len = ((buf[o] & 0xFF) << 24) | ((buf[o + 1] & 0xFF) << 16) | ((buf[o + 2] & 0xFF) << 8) | (buf[o + 3] & 0xFF);
            if (len < 0 || buf.length - o - 4 < len) break;
            handleMux(Arrays.copyOfRange(buf, o + 4, o + 4 + len));
            o += 4 + len;
        }
        muxBuffer.reset();
        muxBuffer.write(buf, o, buf.length - o);
    }

    private void handleMux(byte[] frameBytes) throws IOException {
        Pb.R f = new Pb.R(frameBytes);
        Pb.R header = f.getMsg(1);
        int type = f.getInt(2, 0);
        if (type == MUX_DATA) {
            Pb.R data = f.getMsg(4);
            byte[] bytes = data == null ? null : data.getBytes(1);
            if (bytes != null && bytes.length > 0) virtualIn.offer(bytes);
            return;
        }
        if (type != MUX_CONTROL) return;
        Pb.R control = f.getMsg(3);
        int ct = control == null ? 0 : control.getInt(1, 0);
        if (ct == MUX_REQUEST && !client) {
            saltedHash = header == null ? saltedHash("") : header.getBytes(1);
            salt = header == null ? "" : header.getString(2);
            sendMux(muxControl(saltedHash, salt, MUX_RESPONSE, new Pb.W().varint(1, 1 /* CONNECTION_ACCEPTED */)));
            accepted = true;
            ready.countDown();
        } else if (ct == MUX_RESPONSE && client) {
            Pb.R resp = control.getMsg(3);
            accepted = resp != null && resp.getInt(1, 0) == 1;
            ready.countDown();
        } else if (ct == MUX_DISCONNECT) {
            close();
        }
    }

    /** True once the peer has acknowledged every data packet we sent (plain mode only). */
    public boolean allAcked() {
        return !mux && sentData.get() > 0 && ackedData.get() >= sentData.get();
    }

    @Override
    public void close() {
        if (closed) return;
        // Don't cut the stream short: give the peer up to 15 s to acknowledge every data packet we sent.
        long deadline = System.currentTimeMillis() + 15_000;
        while (!peerGone && !mux && ackedData.get() < sentData.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                break;
            }
        }
        if (closed) return;
        closed = true;
        ready.countDown();
        try {
            writePacket(controlPacket(new Pb.W().varint(1, CTRL_DISCONNECTION).msg(3, new Pb.W().bytes(1, serviceHash))));
        } catch (Exception ignored) {
        }
        virtualIn.end();
        try {
            physical.close();
        } catch (IOException ignored) {
        }
    }

    /** Blocking input stream fed by the pump thread. */
    private static final class QueueInputStream extends InputStream {
        private static final byte[] END = new byte[0];
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        private byte[] cur;
        private int pos;
        private boolean ended;

        void offer(byte[] b) { queue.add(b); }

        void end() { queue.add(END); }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (cur == null || pos >= cur.length) {
                if (ended) return -1;
                try {
                    cur = queue.take();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                pos = 0;
                if (cur == END) {
                    ended = true;
                    return -1;
                }
            }
            int n = Math.min(len, cur.length - pos);
            System.arraycopy(cur, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override public int available() { return cur == null ? 0 : cur.length - pos; }
    }
}
