package dev.local.sharebridge.core;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Handles one incoming Quick Share connection. Call {@link #run()} on a background thread. */
public final class InboundSession {
    public interface Listener {
        /** Ask the user; call {@link InboundSession#accept()} or {@link InboundSession#reject()} later. */
        void onIntroduction(InboundSession session);
        OutputStream openFile(IncomingFile file) throws IOException;
        void onFileDone(IncomingFile file);
        void onText(String text, boolean isUrl);
        void onProgress(long received, long total);
        void onDone(InboundSession session);
        void onError(InboundSession session, Exception e);
    }

    public static final class IncomingFile {
        public final String name;
        public final String mime;
        public final long size;
        public final long payloadId;
        public Object tag; // free slot for the app (e.g. the saved Uri)
        OutputStream out;
        long received;
        boolean done;

        IncomingFile(String name, String mime, long size, long payloadId) {
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.payloadId = payloadId;
        }
    }

    public static final class IncomingText {
        public final String title;
        public final boolean isUrl;
        public final long size;
        public final long payloadId;
        boolean done;

        IncomingText(String title, boolean isUrl, long size, long payloadId) {
            this.title = title;
            this.isUrl = isUrl;
            this.size = size;
            this.payloadId = payloadId;
        }
    }

    private final Socket socket;
    private final Listener listener;
    private Connection conn;
    private volatile boolean finished;
    private volatile boolean accepted;

    public final int id;
    public String remoteName; // null until the sender introduces itself
    public int remoteType;
    public String pin;
    public final List<IncomingFile> files = new ArrayList<>();
    public final List<IncomingText> texts = new ArrayList<>();

    public InboundSession(int id, Socket socket, Listener listener) {
        this.id = id;
        this.socket = socket;
        this.listener = listener;
    }

    /** For non-TCP transports (Bluetooth): the connection is already set up over its streams. */
    public InboundSession(int id, Connection connection, Listener listener) {
        this.id = id;
        this.socket = null;
        this.conn = connection;
        this.listener = listener;
    }

    public long totalBytes() {
        long t = 0;
        for (IncomingFile f : files) t += f.size;
        return t;
    }

    public void accept() {
        if (finished || accepted) return;
        accepted = true;
        try {
            conn.sendSharingFrame(Frames.sharingResponse(Frames.SHARE_ACCEPT));
            listener.onProgress(0, totalBytes());
        } catch (IOException e) {
            fail(e);
        }
    }

    public void reject() {
        if (finished) return;
        finished = true;
        try {
            conn.sendSharingFrame(Frames.sharingResponse(Frames.SHARE_REJECT));
            conn.sendDisconnection();
        } catch (IOException ignored) {
        }
        closeLater();
    }

    private void closeLater() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ignored) {
            }
            if (conn != null) conn.close();
        });
        t.setDaemon(true);
        t.start();
    }

    private void fail(Exception e) {
        if (finished) return;
        finished = true;
        closeOutputs();
        listener.onError(this, e);
        if (conn != null) conn.close();
    }

    private void closeOutputs() {
        for (IncomingFile f : files) {
            if (f.out != null) {
                try {
                    f.out.close();
                } catch (IOException ignored) {
                }
                f.out = null;
            }
        }
    }

    public void run() {
        Thread keepAlive = null;
        try {
            if (conn == null) conn = new Connection(socket);
            Pb.R request = conn.serverHandshake();
            Pb.R req = request.getMsg(2).getMsg(2);
            if (req != null) {
                Endpoint.Info info = Endpoint.parseEndpointInfo(req.getBytes(6));
                if (info.name != null && !info.name.isEmpty()) remoteName = info.name;
                else if (req.getString(2) != null) remoteName = req.getString(2);
                remoteType = info.deviceType;
            }
            pin = conn.pin;

            Pb.R resp = conn.readPlainOffline().getMsg(2);
            if (resp == null || resp.getInt(1, 0) != Frames.OF_CONNECTION_RESPONSE)
                throw new IOException("expected connection response");
            conn.sendPlainConnectionResponse();

            final Connection c = conn;
            keepAlive = new Thread(() -> {
                try {
                    while (!finished && !c.isClosed()) {
                        Thread.sleep(5_000); // short enough for Bluetooth links, which time out sooner than Wi-Fi
                        if (!finished) c.sendKeepAlive(false);
                    }
                } catch (Exception ignored) {
                }
            }, "keepalive-in");
            keepAlive.setDaemon(true);
            keepAlive.start();

            conn.sendSharingFrame(Frames.sharingPairedKeyEncryption());
            readLoop();
        } catch (Exception e) {
            fail(e);
        } finally {
            if (keepAlive != null) keepAlive.interrupt();
        }
    }

    private void readLoop() throws IOException {
        Connection.BytesAssembler bytes = new Connection.BytesAssembler();
        Map<Long, IncomingFile> fileById = new HashMap<>();
        Map<Long, IncomingText> textById = new HashMap<>();
        long received = 0;
        while (!finished) {
            Pb.R v1;
            try {
                v1 = conn.readOffline();
            } catch (IOException e) {
                if (finished) return;
                throw e;
            }
            int type = v1.getInt(1, 0);
            if (type == Frames.OF_KEEP_ALIVE) {
                Pb.R ka = v1.getMsg(6);
                if (ka == null || !ka.getBool(1)) conn.sendKeepAlive(true);
            } else if (type == Frames.OF_DISCONNECTION) {
                if (accepted && allDone()) {
                    finished = true;
                    conn.close();
                    return;
                }
                throw new ShareException(ShareException.Code.PEER_DISCONNECTED);
            } else if (type == Frames.OF_PAYLOAD_TRANSFER) {
                Pb.R pt = v1.getMsg(4);
                if (pt == null) continue;
                if (pt.getInt(1, 0) == Frames.PACKET_CONTROL) {
                    Pb.R ctl = pt.getMsg(4);
                    if (ctl != null && ctl.getInt(1, 0) == 2 /* PAYLOAD_CANCELED */)
                        throw new ShareException(ShareException.Code.PEER_CANCELLED);
                    continue;
                }
                Pb.R header = pt.getMsg(2);
                Pb.R chunk = pt.getMsg(3);
                if (header == null || chunk == null) continue;
                long pid = header.getLong(1, 0);
                int flags = chunk.getInt(1, 0);
                byte[] body = chunk.getBytes(3);

                IncomingFile f = fileById.get(pid);
                if (f != null && header.getInt(2, 0) == Frames.PAYLOAD_FILE) {
                    if (!accepted) throw new IOException("file data before acceptance");
                    if (f.out == null && !f.done) f.out = listener.openFile(f);
                    if (body != null && body.length > 0) {
                        f.out.write(body);
                        f.received += body.length;
                        received += body.length;
                        listener.onProgress(received, totalBytes());
                    }
                    if ((flags & Frames.FLAG_LAST_CHUNK) != 0) {
                        f.out.close();
                        f.out = null;
                        f.done = true;
                        listener.onFileDone(f);
                        if (allDone()) finishOk();
                    }
                    continue;
                }

                byte[] data = bytes.feed(pid, body, flags);
                if (data == null) continue;
                IncomingText t = textById.get(pid);
                if (t != null) {
                    t.done = true;
                    listener.onText(new String(data, StandardCharsets.UTF_8), t.isUrl);
                    if (allDone()) finishOk();
                    continue;
                }
                Pb.R sv1 = new Pb.R(data).getMsg(2);
                if (sv1 == null) continue;
                int st = sv1.getInt(1, 0);
                if (st == Frames.SF_PAIRED_KEY_ENCRYPTION) {
                    conn.sendSharingFrame(Frames.sharingPairedKeyResult());
                } else if (st == Frames.SF_INTRODUCTION) {
                    Pb.R intro = sv1.getMsg(2);
                    if (intro == null) continue;
                    for (Pb.R fm : intro.getMsgs(1)) {
                        String name = sanitize(fm.getString(1));
                        String mime = fm.getString(5);
                        IncomingFile nf = new IncomingFile(name, mime == null ? "application/octet-stream" : mime,
                                fm.getLong(4, 0), fm.getLong(3, 0));
                        files.add(nf);
                        fileById.put(nf.payloadId, nf);
                    }
                    for (Pb.R tm : intro.getMsgs(2)) {
                        IncomingText nt = new IncomingText(tm.getString(2), tm.getInt(3, 0) == Frames.TEXT_URL,
                                tm.getLong(5, 0), tm.getLong(4, 0));
                        texts.add(nt);
                        textById.put(nt.payloadId, nt);
                    }
                    if (files.isEmpty() && texts.isEmpty()) {
                        conn.sendSharingFrame(Frames.sharingResponse(Frames.SHARE_UNSUPPORTED));
                        throw new ShareException(ShareException.Code.UNSUPPORTED);
                    }
                    listener.onIntroduction(this);
                } else if (st == Frames.SF_CANCEL) {
                    throw new ShareException(ShareException.Code.PEER_CANCELLED);
                }
            }
        }
    }

    private boolean allDone() {
        for (IncomingFile f : files) if (!f.done) return false;
        for (IncomingText t : texts) if (!t.done) return false;
        return true;
    }

    private void finishOk() {
        if (finished) return;
        finished = true;
        listener.onDone(this);
        try {
            conn.sendDisconnection();
        } catch (IOException ignored) {
        }
        closeLater();
    }

    static String sanitize(String name) {
        if (name == null || name.isEmpty()) return "file";
        String n = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1F]", "_").trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) n = "file";
        return n;
    }

    public List<IncomingFile> filesView() { return Collections.unmodifiableList(files); }
}
