package dev.local.sharebridge.core;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/** Sends files and/or text to a Quick Share receiver. Call {@link #run()} on a background thread. */
public final class OutboundSession {
    public interface Listener {
        void onConnecting();
        void onPin(String pin);
        void onWaitingForAccept();
        void onProgress(long sent, long total);
        void onRejected(int status);
        void onDone();
        void onError(Exception e);
    }

    public interface StreamOpener {
        InputStream open() throws IOException;
    }

    public static final class FileItem {
        public final String name;
        public final String mime;
        public final long size;
        public final StreamOpener opener;
        final long payloadId = Crypto.RNG.nextLong() & Long.MAX_VALUE;

        public FileItem(String name, String mime, long size, StreamOpener opener) {
            this.name = name;
            this.mime = mime == null ? "application/octet-stream" : mime;
            this.size = size;
            this.opener = opener;
        }
    }

    private static final int CHUNK = 512 * 1024;

    private final String host;
    private final int port;
    private final String endpointId;
    private final String deviceName;
    private final List<FileItem> files;
    private final String text;
    private final Listener listener;
    private final long textPayloadId = Crypto.RNG.nextLong() & Long.MAX_VALUE;

    private volatile Connection conn;
    private volatile boolean finished;
    /** All data handed to the transport; now waiting for the receiver to confirm (it disconnects). */
    private volatile boolean allSent;
    private final java.util.concurrent.CountDownLatch peerDone = new java.util.concurrent.CountDownLatch(1);
    private long drainTimeoutMs = 2_000;
    private long drainPerMbMs = 0;

    /**
     * How long to wait after the last chunk for the receiver to confirm before closing. Bluetooth needs
     * much longer than Wi-Fi: data is still queued in the radio when our writes return, and closing early
     * cuts the file short.
     */
    public void setDrainTimeout(long baseMs, long perMegabyteMs) {
        drainTimeoutMs = baseMs;
        drainPerMbMs = perMegabyteMs;
    }
    private volatile boolean cancelled;

    /** Opens the byte pipe to the receiver (TCP on the LAN, or a Bluetooth socket). */
    public interface Opener {
        Connection open() throws IOException;
    }

    private final Opener opener;

    public OutboundSession(String host, int port, String endpointId, String deviceName,
                           List<FileItem> files, String text, Listener listener) {
        this(() -> {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(host, port), 10_000);
            return new Connection(s);
        }, endpointId, deviceName, files, text, listener);
    }

    public OutboundSession(Opener opener, String endpointId, String deviceName,
                           List<FileItem> files, String text, Listener listener) {
        this.opener = opener;
        this.host = null;
        this.port = 0;
        this.endpointId = endpointId;
        this.deviceName = deviceName;
        this.files = files == null ? new ArrayList<>() : files;
        this.text = text;
        this.listener = listener;
    }

    public void cancel() {
        cancelled = true;
        Connection c = conn;
        if (c != null) {
            try {
                c.sendSharingFrame(Frames.sharingCancel());
                c.sendDisconnection();
            } catch (IOException ignored) {
            }
            c.close();
        }
    }

    private long totalBytes() {
        long t = 0;
        for (FileItem f : files) t += f.size;
        return t;
    }

    public void run() {
        Thread keepAlive = null;
        try {
            listener.onConnecting();
            conn = opener.open();
            conn.clientHandshake(endpointId, deviceName,
                    Endpoint.endpointInfo(deviceName, Endpoint.TYPE_PHONE, true));
            listener.onPin(conn.pin);

            conn.sendPlainConnectionResponse();
            Pb.R resp = conn.readPlainOffline().getMsg(2);
            if (resp == null || resp.getInt(1, 0) != Frames.OF_CONNECTION_RESPONSE)
                throw new IOException("expected connection response");
            Pb.R cr = resp.getMsg(3);
            if (cr != null && cr.has(3) && cr.getInt(3, 0) != 1) {
                listener.onRejected(Frames.SHARE_REJECT);
                return;
            }

            final Connection c = conn;
            keepAlive = new Thread(() -> {
                try {
                    while (!finished && !c.isClosed()) {
                        Thread.sleep(5_000); // short enough for Bluetooth links, which time out sooner than Wi-Fi
                        if (!finished) c.sendKeepAlive(false);
                    }
                } catch (Exception ignored) {
                }
            }, "keepalive-out");
            keepAlive.setDaemon(true);
            keepAlive.start();

            conn.sendSharingFrame(Frames.sharingPairedKeyEncryption());
            readLoop();
        } catch (Exception e) {
            if (!cancelled && !finished) listener.onError(e);
        } finally {
            finished = true;
            if (keepAlive != null) keepAlive.interrupt();
            if (conn != null) conn.close();
        }
    }

    private void readLoop() throws Exception {
        Connection.BytesAssembler bytes = new Connection.BytesAssembler();
        boolean sentIntro = false;
        while (!finished) {
            Pb.R v1;
            try {
                v1 = conn.readOffline();
            } catch (IOException e) {
                if (allSent) peerDone.countDown(); // receiver closed after taking everything
                if (finished || cancelled || allSent) return;
                throw e;
            }
            int type = v1.getInt(1, 0);
            if (type == Frames.OF_KEEP_ALIVE) {
                Pb.R ka = v1.getMsg(6);
                if (ka == null || !ka.getBool(1)) conn.sendKeepAlive(true);
            } else if (type == Frames.OF_DISCONNECTION) {
                if (allSent) {
                    peerDone.countDown();
                    return;
                }
                if (!finished) throw new ShareException(ShareException.Code.PEER_DISCONNECTED);
                return;
            } else if (type == Frames.OF_PAYLOAD_TRANSFER) {
                Pb.R pt = v1.getMsg(4);
                if (pt == null || pt.getInt(1, 0) != Frames.PACKET_DATA) continue;
                Pb.R header = pt.getMsg(2);
                Pb.R chunk = pt.getMsg(3);
                if (header == null || chunk == null) continue;
                byte[] data = bytes.feed(header.getLong(1, 0), chunk.getBytes(3), chunk.getInt(1, 0));
                if (data == null) continue;
                Pb.R sv1 = new Pb.R(data).getMsg(2);
                if (sv1 == null) continue;
                int st = sv1.getInt(1, 0);
                if (st == Frames.SF_PAIRED_KEY_ENCRYPTION) {
                    conn.sendSharingFrame(Frames.sharingPairedKeyResult());
                } else if (st == Frames.SF_PAIRED_KEY_RESULT && !sentIntro) {
                    sentIntro = true;
                    conn.sendSharingFrame(introduction());
                    listener.onWaitingForAccept();
                } else if (st == Frames.SF_RESPONSE) {
                    Pb.R r = sv1.getMsg(3);
                    int status = r == null ? 0 : r.getInt(1, 0);
                    if (status != Frames.SHARE_ACCEPT) {
                        finished = true;
                        listener.onRejected(status);
                        try {
                            conn.sendDisconnection();
                        } catch (IOException ignored) {
                        }
                        return;
                    }
                    Thread sender = new Thread(this::sendAll, "payload-out");
                    sender.setDaemon(true);
                    sender.start();
                } else if (st == Frames.SF_CANCEL) {
                    finished = true;
                    listener.onError(new ShareException(ShareException.Code.PEER_CANCELLED));
                    return;
                }
            }
        }
    }

    private byte[] introduction() {
        Pb.W intro = new Pb.W();
        for (FileItem f : files) {
            Pb.W fm = new Pb.W()
                    .string(1, f.name)
                    .varint(2, fileType(f.mime))
                    .varint(3, f.payloadId)
                    .varint(4, f.size)
                    .string(5, f.mime)
                    .varint(6, Crypto.RNG.nextLong() & Long.MAX_VALUE);
            intro.msg(1, fm);
        }
        if (text != null) {
            byte[] t = Crypto.utf8(text);
            boolean url = text.matches("(?i)^https?://\\S+$");
            String title = text.length() > 40 ? text.substring(0, 40) + "…" : text;
            Pb.W tm = new Pb.W()
                    .string(2, title)
                    .varint(3, url ? Frames.TEXT_URL : Frames.TEXT_TEXT)
                    .varint(4, textPayloadId)
                    .varint(5, t.length)
                    .varint(6, Crypto.RNG.nextLong() & Long.MAX_VALUE);
            intro.msg(2, tm);
        }
        return Frames.sharing(Frames.SF_INTRODUCTION, 2, intro);
    }

    static int fileType(String mime) {
        if (mime.startsWith("image/")) return Frames.FILE_IMAGE;
        if (mime.startsWith("video/")) return Frames.FILE_VIDEO;
        if (mime.startsWith("audio/")) return Frames.FILE_AUDIO;
        if (mime.equals("application/vnd.android.package-archive")) return Frames.FILE_APP;
        return Frames.FILE_UNKNOWN;
    }

    private void sendAll() {
        try {
            long total = totalBytes();
            long sent = 0;
            listener.onProgress(0, total);
            if (text != null) conn.sendBytesPayload(textPayloadId, Crypto.utf8(text));
            byte[] buf = new byte[CHUNK];
            for (FileItem f : files) {
                long offset = 0;
                try (InputStream is = f.opener.open()) {
                    while (true) {
                        int n = readUpTo(is, buf);
                        if (n <= 0) break;
                        if (cancelled) return;
                        conn.sendOffline(Frames.payloadChunk(f.payloadId, Frames.PAYLOAD_FILE, f.size, offset, 0,
                                buf, 0, n));
                        offset += n;
                        sent += n;
                        listener.onProgress(sent, total);
                    }
                }
                conn.sendOffline(Frames.payloadChunk(f.payloadId, Frames.PAYLOAD_FILE, f.size, offset,
                        Frames.FLAG_LAST_CHUNK, null, 0, 0));
            }
            allSent = true;
            // Wait for the receiver to confirm it has everything (it disconnects), so nothing still queued
            // in the transport is thrown away by closing too early.
            // On Bluetooth the peer acknowledges each packet: once everything is acknowledged the file is there,
            // so give the receiver only a moment to hang up itself instead of sitting out the whole timeout.
            long deadline = System.currentTimeMillis() + drainTimeoutMs + drainPerMbMs * (total / (1024 * 1024));
            while (peerDone.getCount() > 0 && System.currentTimeMillis() < deadline) {
                if (transportDrained()) {
                    peerDone.await(1_000, java.util.concurrent.TimeUnit.MILLISECONDS);
                    break;
                }
                peerDone.await(50, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            finished = true;
            listener.onDone();
            try {
                conn.sendDisconnection();
            } catch (IOException ignored) {
            }
            Thread.sleep(300);
            conn.close();
        } catch (Exception e) {
            if (!cancelled) {
                finished = true;
                listener.onError(e);
            }
            conn.close();
        }
    }

    private boolean transportDrained() {
        Connection c = conn;
        return c != null && c.resource() instanceof BleSocket && ((BleSocket) c.resource()).allAcked();
    }

    private static int readUpTo(InputStream is, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int n = is.read(buf, total, buf.length - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }
}
