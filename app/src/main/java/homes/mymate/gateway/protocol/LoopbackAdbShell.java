// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Minimal pure-Java ADB client for silent OTA self-install on the SAME device only.
 *
 * <p>The gateway app stages APKs and dispatches {@code pm install} through the device's own adbd,
 * which listens on {@code 127.0.0.1:5555} and accepts connections without authentication on the
 * stock R1 firmware family ({@code ro.adb.secure=0}, verified in the field). Implementing the wire
 * protocol in-process avoids depending on any external {@code adb} binary (the device ships
 * stripped toolbox/mksh and has no curl/wget/nohup/wc).</p>
 *
 * <p>Implemented subset of the ADB wire protocol (24-byte little-endian header: cmd, arg0, arg1,
 * data_length, data_check=unsigned 32-bit byte sum, magic=cmd^0xFFFFFFFF, followed by payload):</p>
 * <ul>
 *   <li>{@code A_CNXN} — handshake, version {@code 0x01000000}, maxdata 4096, banner {@code host::\0}.</li>
 *   <li>{@code A_AUTH} — NOT implemented: fails cleanly with {@link #REASON_AUTH_REQUIRED} so the
 *       manager reports a stable machine reason instead of hanging.</li>
 *   <li>{@code A_OPEN} with {@code shell:<command>\0} or {@code sync:\0} services.</li>
 *   <li>{@code A_OKAY}/{@code A_WRTE} — strict stop-and-wait per-stream payload flow control.</li>
 *   <li>{@code A_CLSE} — stream teardown in both directions.</li>
 *   <li>{@code sync:} subprotocol ({@code SEND}/{@code DATA}/{@code DONE}/{@code OKAY|FAIL}/{@code QUIT})
 *       for binary-clean APK staging into {@code /data/local/tmp/hm-ota} under the {@code shell}
 *       uid and {@code shell_data_file} SELinux context (bypassing Android 5.1 {@code shell:} PTY
 *       line-discipline corruption).</li>
 * </ul>
 *
 * <p><b>Security constraint:</b> connections are hard-refused for any host other than
 * {@code 127.0.0.1} or any port other than {@code 5555}. This is a guard, not a hint.</p>
 */
public final class LoopbackAdbShell {

    public static final String LOOPBACK_HOST = "127.0.0.1";
    public static final int LOOPBACK_ADB_PORT = 5555;

    /** ADB protocol version the client requests (Android 5.1 adbd wire version). */
    public static final int A_CNXN_VERSION = 0x01000000;
    /** Max payload size the client accepts (matches stock Android 5.1 adbd MAX_PAYLOAD). */
    public static final int A_MAX_DATA = 4096;

    /** Regular file with 0644 permissions (octal 0100644 = decimal 33188, S_IFREG | 0644). */
    public static final int MODE_REGULAR_0644 = 0100644;

    // AOSP system/core/adb/adb.h little-endian 4CC command constants:
    // on the wire (LE), byte[0..3] are literally "CNXN", "AUTH", "OPEN", "OKAY", "WRTE", "CLSE".
    public static final int CMD_CNXN = 'C' | ('N' << 8) | ('X' << 16) | ('N' << 24);
    public static final int CMD_AUTH = 'A' | ('U' << 8) | ('T' << 16) | ('H' << 24);
    public static final int CMD_OPEN = 'O' | ('P' << 8) | ('E' << 16) | ('N' << 24);
    public static final int CMD_OKAY = 'O' | ('K' << 8) | ('A' << 16) | ('Y' << 24);
    public static final int CMD_WRTE = 'W' | ('R' << 8) | ('T' << 16) | ('E' << 24);
    public static final int CMD_CLSE = 'C' | ('L' << 8) | ('S' << 16) | ('E' << 24);

    /** Stable machine reason emitted when adbd demands the AUTH handshake (unsupported). */
    public static final String REASON_AUTH_REQUIRED = "adb_auth_required";
    /** Stable machine reason emitted when the loopback adb endpoint is unreachable/refuses. */
    public static final String REASON_ADB_UNREACHABLE = "adb_unreachable";

    private static final int HEADER_LENGTH = 24;
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final int SYNC_READ_TIMEOUT_MS = 15000;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final byte[] CNXN_BANNER = "host::\0".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SYNC_SERVICE = "sync:\0".getBytes(StandardCharsets.UTF_8);

    private LoopbackAdbShell() {
    }

    /** Decoded ADB message (header fields + payload). */
    public static final class AdbFrame {
        public final int cmd;
        public final int arg0;
        public final int arg1;
        public final byte[] payload;

        AdbFrame(int cmd, int arg0, int arg1, byte[] payload) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload != null ? payload : new byte[0];
        }

        public String payloadAsUtf8() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    /** Runs one command through the device's own adbd. Production entry point: loopback only. */
    public static String runShell(String command) throws IOException {
        validateTarget(LOOPBACK_HOST, LOOPBACK_ADB_PORT);
        return runShellOn(LOOPBACK_HOST, LOOPBACK_ADB_PORT, command);
    }

    /**
     * Pushes a local file to {@code remotePath} with POSIX {@code mode} through the device's own
     * adbd {@code sync:} service (binary-clean, no PTY, atomic {@code OKAY}/{@code FAIL} reply).
     * Production entry point: loopback 127.0.0.1:5555 only.
     */
    public static void syncPush(File localFile, String remotePath, int mode) throws IOException {
        validateTarget(LOOPBACK_HOST, LOOPBACK_ADB_PORT);
        syncPushOn(LOOPBACK_HOST, LOOPBACK_ADB_PORT, localFile, remotePath, mode);
    }

    /**
     * Package-private shell session runner. STILL refuses any non-loopback host (no LAN/remote adb
     * ever), but accepts any local port so JVM tests can drive the byte-level protocol against
     * a fake adbd on an ephemeral socket.
     */
    static String runShellOn(String host, int port, String command) throws IOException {
        return runShellOn(host, port, command, READ_TIMEOUT_MS);
    }

    static String runShellOn(String host, int port, String command, int readTimeoutMs)
            throws IOException {
        validateLoopbackHostAndPortRange(host, port);
        if (command == null || command.isEmpty()) {
            throw new IOException("adb_shell_empty_command");
        }
        byte[] service = ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8);
        if (service.length > A_MAX_DATA) {
            throw new IOException("adb_command_too_long");
        }
        Socket socket = connectWithRetry(host, port, readTimeoutMs);
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            int maxData = performHandshake(in, out);

            final int localId = 1;
            writeFrame(out, CMD_OPEN, localId, 0, service, 0, service.length);

            int remoteId = -1;
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            while (true) {
                AdbFrame f;
                try {
                    f = readFrame(in);
                } catch (EOFException eof) {
                    if (remoteId >= 0) {
                        // adbd closed after acknowledging the stream without a trailing CLSE
                        // (seen on some toolbox-era builds): the result is complete even when
                        // the command produced no output (e.g. the detached pm dispatch).
                        break;
                    }
                    throw new IOException("adb_stream_eof");
                }
                if (f.cmd == CMD_OKAY) {
                    remoteId = f.arg0;
                } else if (f.cmd == CMD_WRTE) {
                    if (remoteId < 0) {
                        // adbd streamed before acknowledging OPEN; still adopt its stream id.
                        remoteId = f.arg0;
                    }
                    if (f.payload.length > maxData) {
                        throw new IOException("adb_payload_exceeds_maxdata");
                    }
                    received.write(f.payload);
                    if (received.size() > MAX_RESPONSE_BYTES) {
                        throw new IOException("adb_response_too_large");
                    }
                    writeFrame(out, CMD_OKAY, localId, remoteId, new byte[0], 0, 0);
                } else if (f.cmd == CMD_CLSE) {
                    if (remoteId >= 0 && f.arg0 != remoteId) {
                        continue; // close for a different stream; ignore while ours is still open
                    }
                    break;
                } else {
                    throw new IOException("adb_unexpected_frame");
                }
            }
            if (remoteId < 0) {
                // adbd closed without ever acknowledging the OPEN (service refused).
                throw new IOException("adb_open_refused");
            }
            try {
                writeFrame(out, CMD_CLSE, localId, remoteId, new byte[0], 0, 0);
            } catch (IOException ignored) {
                // adbd may have already torn the stream down; the result is complete.
            }
            return new String(received.toByteArray(), StandardCharsets.UTF_8);
        } catch (java.net.ConnectException refused) {
            throw new IOException(REASON_ADB_UNREACHABLE + ":connection_refused");
        } catch (java.net.SocketTimeoutException timeout) {
            throw new IOException(REASON_ADB_UNREACHABLE + ":timeout");
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("adb_")) {
                throw e;
            }
            throw new IOException(REASON_ADB_UNREACHABLE + ":io");
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Package-private {@code sync:SEND} runner. Refuses any non-loopback host; accepts any local
     * port so JVM tests can verify full binary transfer against a fake adbd.
     */
    static void syncPushOn(String host, int port, File localFile, String remotePath, int mode)
            throws IOException {
        validateLoopbackHostAndPortRange(host, port);
        if (localFile == null || !localFile.isFile()) {
            throw new IOException("adb_sync_local_missing");
        }
        if (remotePath == null || remotePath.isEmpty()) {
            throw new IOException("adb_sync_empty_path");
        }

        Socket socket = connectWithRetry(host, port, SYNC_READ_TIMEOUT_MS);
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            int maxData = performHandshake(in, out);
            if (maxData <= 16) {
                throw new IOException("adb_handshake_failed");
            }

            final int localId = 1;
            writeFrame(out, CMD_OPEN, localId, 0, SYNC_SERVICE, 0, SYNC_SERVICE.length);
            int remoteId = -1;
            while (remoteId < 0) {
                AdbFrame f = readFrame(in);
                if (f.cmd == CMD_OKAY) {
                    remoteId = f.arg0;
                } else if (f.cmd == CMD_CLSE) {
                    throw new IOException("adb_open_refused");
                } else {
                    throw new IOException("adb_unexpected_frame");
                }
            }

            // 1. SEND "<remotePath>,<decimalMode>"
            byte[] specBytes = (remotePath + "," + mode).getBytes(StandardCharsets.UTF_8);
            if (8 + specBytes.length > maxData) {
                throw new IOException("adb_sync_path_too_long");
            }
            byte[] sendHdr = new byte[8 + specBytes.length];
            putSyncHeader(sendHdr, 'S', 'E', 'N', 'D', specBytes.length);
            System.arraycopy(specBytes, 0, sendHdr, 8, specBytes.length);
            writeSyncWrteAndAwaitOkay(in, out, localId, remoteId, sendHdr, 0, sendHdr.length);

            // 2. DATA chunks: each DATA packet fits inside one ADB WRTE frame (chunk <= maxData - 8)
            // using a single reused buffer to avoid GC pressure on 4-core ARMv7 hardware.
            int maxChunk = maxData - 8;
            byte[] frameBuf = new byte[maxData];
            FileInputStream fis = new FileInputStream(localFile);
            try {
                int n;
                while ((n = fis.read(frameBuf, 8, maxChunk)) > 0) {
                    putSyncHeader(frameBuf, 'D', 'A', 'T', 'A', n);
                    writeSyncWrteAndAwaitOkay(in, out, localId, remoteId, frameBuf, 0, 8 + n);
                }
            } finally {
                fis.close();
            }

            // 3. DONE <mtime_epoch_seconds>
            byte[] donePkt = new byte[8];
            int mtimeSec = (int) (System.currentTimeMillis() / 1000L);
            putSyncHeader(donePkt, 'D', 'O', 'N', 'E', mtimeSec);
            writeSyncWrteAndAwaitOkay(in, out, localId, remoteId, donePkt, 0, 8);

            // 4. Await adbd OKAY / FAIL reply
            awaitSyncStatus(in, out, localId, remoteId);

            // 5. Graceful QUIT + CLSE (best-effort)
            try {
                byte[] quitPkt = new byte[8];
                putSyncHeader(quitPkt, 'Q', 'U', 'I', 'T', 0);
                writeFrame(out, CMD_WRTE, localId, remoteId, quitPkt, 0, 8);
                writeFrame(out, CMD_CLSE, localId, remoteId, new byte[0], 0, 0);
            } catch (IOException ignored) {
            }
        } catch (java.net.ConnectException refused) {
            throw new IOException(REASON_ADB_UNREACHABLE + ":connection_refused");
        } catch (java.net.SocketTimeoutException timeout) {
            throw new IOException(REASON_ADB_UNREACHABLE + ":timeout");
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("adb_")) {
                throw e;
            }
            throw new IOException(REASON_ADB_UNREACHABLE + ":io");
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Connects to loopback adbd with a single short backoff retry on transient
     * {@link java.net.ConnectException} (e.g. adbd restarting), and always enables
     * {@code TCP_NODELAY} (critical for stop-and-wait WRTE/OKAY throughput).
     */
    private static Socket connectWithRetry(String host, int port, int readTimeoutMs)
            throws IOException {
        java.net.ConnectException lastRefused = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                socket.setSoTimeout(readTimeoutMs);
                socket.setTcpNoDelay(true);
                return socket;
            } catch (java.net.ConnectException refused) {
                lastRefused = refused;
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
                if (attempt == 0) {
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } catch (java.net.SocketTimeoutException timeout) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
                throw new IOException(REASON_ADB_UNREACHABLE + ":connect_timeout");
            } catch (IOException e) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
                throw new IOException(REASON_ADB_UNREACHABLE + ":io");
            }
        }
        throw new IOException(REASON_ADB_UNREACHABLE + ":connection_refused", lastRefused);
    }

    private static int performHandshake(InputStream in, OutputStream out) throws IOException {
        writeFrame(out, CMD_CNXN, A_CNXN_VERSION, A_MAX_DATA, CNXN_BANNER, 0, CNXN_BANNER.length);
        for (int i = 0; i < 4; i++) {
            AdbFrame f;
            try {
                f = readFrame(in);
            } catch (java.net.SocketTimeoutException timeout) {
                // Connected to 127.0.0.1:5555 and sent CNXN, but adbd never answered —
                // characteristic of single-threaded adbd being held by an external adb session.
                throw new IOException(REASON_ADB_UNREACHABLE + ":handshake_timeout");
            }
            if (f.cmd == CMD_CNXN) {
                int peerMax = f.arg1 > 0 ? f.arg1 : A_MAX_DATA;
                return Math.min(A_MAX_DATA, peerMax);
            } else if (f.cmd == CMD_AUTH) {
                throw new IOException(REASON_AUTH_REQUIRED);
            } else {
                throw new IOException("adb_handshake_failed");
            }
        }
        throw new IOException("adb_handshake_failed");
    }

    private static void putSyncHeader(byte[] buf, char c0, char c1, char c2, char c3, int le32) {
        buf[0] = (byte) c0;
        buf[1] = (byte) c1;
        buf[2] = (byte) c2;
        buf[3] = (byte) c3;
        buf[4] = (byte) (le32 & 0xFF);
        buf[5] = (byte) ((le32 >>> 8) & 0xFF);
        buf[6] = (byte) ((le32 >>> 16) & 0xFF);
        buf[7] = (byte) ((le32 >>> 24) & 0xFF);
    }

    private static void writeSyncWrteAndAwaitOkay(
            InputStream in, OutputStream out, int localId, int remoteId,
            byte[] data, int offset, int length) throws IOException {
        writeFrame(out, CMD_WRTE, localId, remoteId, data, offset, length);
        while (true) {
            AdbFrame f = readFrame(in);
            if (f.cmd == CMD_OKAY && f.arg0 == remoteId && f.arg1 == localId) {
                return;
            }
            if (f.cmd == CMD_WRTE && f.arg0 == remoteId) {
                // adbd may send an early FAIL (e.g. ENOSPC / EACCES) mid-transfer; acknowledge
                // the WRTE then surface the exact adbd error message.
                writeFrame(out, CMD_OKAY, localId, remoteId, new byte[0], 0, 0);
                throwParsedSyncFailure(f.payload);
            }
            if (f.cmd == CMD_CLSE && f.arg0 == remoteId) {
                throw new IOException("adb_sync_closed_early");
            }
        }
    }

    private static void awaitSyncStatus(InputStream in, OutputStream out, int localId, int remoteId)
            throws IOException {
        ByteArrayOutputStream acc = new ByteArrayOutputStream();
        while (true) {
            AdbFrame f = readFrame(in);
            if (f.cmd == CMD_OKAY) {
                continue;
            }
            if (f.cmd == CMD_WRTE && f.arg0 == remoteId) {
                writeFrame(out, CMD_OKAY, localId, remoteId, new byte[0], 0, 0);
                acc.write(f.payload);
                byte[] buf = acc.toByteArray();
                if (buf.length < 8) {
                    continue;
                }
                String id = new String(buf, 0, 4, StandardCharsets.US_ASCII);
                int arg = (buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8)
                        | ((buf[6] & 0xFF) << 16) | ((buf[7] & 0xFF) << 24);
                if ("OKAY".equals(id)) {
                    return;
                }
                if ("FAIL".equals(id)) {
                    if (arg < 0 || arg > 4096) {
                        throw new IOException("adb_sync_failed:invalid_err_len");
                    }
                    if (buf.length < 8 + arg) {
                        continue; // error text split across WRTE frames
                    }
                    String msg = new String(buf, 8, arg, StandardCharsets.UTF_8).trim();
                    throw new IOException("adb_sync_failed:" + (msg.isEmpty() ? "unknown" : msg));
                }
                throw new IOException("adb_sync_unexpected_status:" + id);
            }
            if (f.cmd == CMD_CLSE && f.arg0 == remoteId) {
                throw new IOException("adb_sync_closed_without_status");
            }
        }
    }

    private static void throwParsedSyncFailure(byte[] buf) throws IOException {
        if (buf != null && buf.length >= 8) {
            String id = new String(buf, 0, 4, StandardCharsets.US_ASCII);
            if ("FAIL".equals(id)) {
                int arg = (buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8)
                        | ((buf[6] & 0xFF) << 16) | ((buf[7] & 0xFF) << 24);
                int avail = Math.max(0, Math.min(arg, buf.length - 8));
                String msg = new String(buf, 8, avail, StandardCharsets.UTF_8).trim();
                throw new IOException("adb_sync_failed:" + (msg.isEmpty() ? "unknown" : msg));
            }
        }
        throw new IOException("adb_sync_unexpected_early_wrte");
    }

    private static void validateLoopbackHostAndPortRange(String host, int port) {
        if (host == null || !LOOPBACK_HOST.equals(host.trim())) {
            throw new IllegalArgumentException(
                    "refusing adb target " + host + ":" + port + ": loopback host only");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("refusing adb port " + port + ": out of range");
        }
    }

    /** Only 127.0.0.1:5555 is ever allowed (security guard, not a hint). */
    public static void validateTarget(String host, int port) {
        if (host == null || !LOOPBACK_HOST.equals(host.trim()) || port != LOOPBACK_ADB_PORT) {
            throw new IllegalArgumentException(String.format(Locale.US,
                    "refusing adb target %s:%d: loopback self-install may only use %s:%d",
                    String.valueOf(host), port, LOOPBACK_HOST, LOOPBACK_ADB_PORT));
        }
    }

    /** Encodes one ADB message (header + payload). Visible for the JVM fake-adbd tests. */
    public static byte[] encodeFrame(int cmd, int arg0, int arg1, byte[] payload) {
        byte[] data = payload != null ? payload : new byte[0];
        return encodeFrame(cmd, arg0, arg1, data, 0, data.length);
    }

    /** Encodes one ADB message from a payload slice (avoids per-chunk array copies). */
    public static byte[] encodeFrame(
            int cmd, int arg0, int arg1, byte[] payload, int offset, int length) {
        int len = payload != null ? Math.max(0, length) : 0;
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(HEADER_LENGTH + len);
        buf.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buf.putInt(cmd);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(len);
        buf.putInt((int) payloadChecksum(payload, offset, len));
        buf.putInt(cmd ^ 0xFFFFFFFF);
        if (len > 0) {
            buf.put(payload, offset, len);
        }
        return buf.array();
    }

    /** Reads and validates exactly one ADB message. Visible for the JVM fake-adbd tests. */
    public static AdbFrame readFrame(InputStream in) throws IOException {
        byte[] header = readFully(in, HEADER_LENGTH);
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(header);
        buf.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int cmd = buf.getInt();
        int arg0 = buf.getInt();
        int arg1 = buf.getInt();
        int length = buf.getInt();
        int checksum = buf.getInt();
        int magic = buf.getInt();
        if (magic != (cmd ^ 0xFFFFFFFF)) {
            throw new IOException("adb_magic_mismatch");
        }
        if (length < 0 || length > MAX_RESPONSE_BYTES) {
            throw new IOException("adb_invalid_length");
        }
        byte[] payload = length > 0 ? readFully(in, length) : new byte[0];
        if ((int) payloadChecksum(payload, 0, payload.length) != checksum) {
            throw new IOException("adb_checksum_mismatch");
        }
        return new AdbFrame(cmd, arg0, arg1, payload);
    }

    /**
     * ADB wire payload checksum: unsigned 32-bit byte sum (despite AOSP's struct field name
     * {@code data_crc32}, {@code system/core/adb/adb.c} has always summed raw unsigned bytes).
     */
    public static long payloadChecksum(byte[] data, int offset, int length) {
        long sum = 0L;
        if (data != null && length > 0) {
            int end = offset + length;
            for (int i = offset; i < end; i++) {
                sum = (sum + (data[i] & 0xFFL)) & 0xFFFFFFFFL;
            }
        }
        return sum;
    }

    public static long payloadChecksum(byte[] data) {
        return data == null ? 0L : payloadChecksum(data, 0, data.length);
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(out, read, length - read);
            if (n < 0) {
                throw new EOFException("adb_stream_eof");
            }
            read += n;
        }
        return out;
    }

    private static void writeFrame(
            OutputStream out, int cmd, int arg0, int arg1, byte[] payload, int offset, int length)
            throws IOException {
        out.write(encodeFrame(cmd, arg0, arg1, payload, offset, length));
        out.flush();
    }
}
