// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java, zero-root user-space SNTP v3 clock offset synchronizer (API 22 safe).
 *
 * <p>Background (R1 Android 5.1.1 clock drift root cause): stock Android 5.1.1's
 * {@code NetworkTimeUpdateService} enforces a hard {@code config_ntpThreshold = 5000 ms}
 * gate after its first boot sync, silently skipping {@code setCurrentTimeMillis()} until
 * crystal drift exceeds 5 seconds. On RK322x (+27.6 ppm / ~2.4 s/day), the system clock
 * sawtooths between 0 s and +5 s, exceeding multi-room wake arbitration's 2400 ms coalesce
 * window.
 *
 * <p>This class computes a user-space UTC offset ({@code utcMs - localWallMs}) via RFC 4330
 * 4-timestamp SNTP over UDP/123 without root permissions, discarding high-RTT ({@code >= 500 ms})
 * or invalid-stratum responses and degrading gracefully to the last valid offset (or {@code 0 ms}
 * before the first successful sync) when offline.
 */
public final class SntpClockSync {

    public static final int NTP_PORT = 123;
    public static final int NTP_PACKET_SIZE = 48;
    public static final int NTP_MODE_CLIENT = 3;
    public static final int NTP_MODE_SERVER = 4;
    public static final int NTP_MODE_BROADCAST = 5;
    public static final int NTP_VERSION = 3;
    public static final int NTP_LEAP_NOSYNC = 3;
    /** Seconds between NTP epoch (1900-01-01) and Unix epoch (1970-01-01). */
    public static final long OFFSET_1900_TO_1970_SECONDS = 2208988800L;

    public static final int DEFAULT_TIMEOUT_MS = 2_000;
    public static final long DEFAULT_SYNC_INTERVAL_MS = 45L * 60L * 1000L; // 45 minutes
    public static final long INITIAL_RETRY_BACKOFF_MS = 15_000L; // 15 seconds on initial failure
    public static final long MAX_RETRY_BACKOFF_MS = 5L * 60L * 1000L; // 5 minutes backoff ceiling
    public static final long MAX_ACCEPTABLE_RTT_MS = 500L;

    public static final List<String> DEFAULT_SERVERS = Collections.unmodifiableList(Arrays.asList(
            "ntp.aliyun.com",
            "cn.pool.ntp.org",
            "pool.ntp.org"
    ));

    public interface DiagnosticLog {
        void log(String line);
    }

    public interface Clock {
        long wallTimeMs();
        long monotonicNanos();
    }

    private static final Clock SYSTEM_CLOCK = new Clock() {
        @Override
        public long wallTimeMs() {
            return System.currentTimeMillis();
        }

        @Override
        public long monotonicNanos() {
            return System.nanoTime();
        }
    };

    public static final class SyncSample {
        public final long offsetMs;
        public final long rttMs;
        public final int stratum;
        public final String server;
        public final long syncedWallMs;

        public SyncSample(long offsetMs, long rttMs, int stratum, String server, long syncedWallMs) {
            this.offsetMs = offsetMs;
            this.rttMs = rttMs;
            this.stratum = stratum;
            this.server = server != null ? server : "";
            this.syncedWallMs = syncedWallMs;
        }
    }

    private final List<String> servers;
    private final int port;
    private final int timeoutMs;
    private final long syncIntervalMs;
    private final Clock clock;
    private final DiagnosticLog log;

    private final AtomicLong offsetMs = new AtomicLong(0L);
    private volatile boolean hasValidSync = false;
    private volatile long lastRttMs = -1L;
    private volatile long lastSyncWallMs = 0L;
    private volatile String lastServer = "";

    private final Object lifecycleLock = new Object();
    private volatile boolean running = false;
    private Thread syncThread = null;

    public SntpClockSync(DiagnosticLog log) {
        this(DEFAULT_SERVERS, NTP_PORT, DEFAULT_TIMEOUT_MS, DEFAULT_SYNC_INTERVAL_MS, SYSTEM_CLOCK, log);
    }

    public SntpClockSync(
            List<String> servers,
            int port,
            int timeoutMs,
            long syncIntervalMs,
            Clock clock,
            DiagnosticLog log) {
        List<String> copy = new ArrayList<String>();
        if (servers != null) {
            for (String s : servers) {
                if (s != null && !s.trim().isEmpty()) {
                    copy.add(s.trim());
                }
            }
        }
        this.servers = Collections.unmodifiableList(copy.isEmpty() ? DEFAULT_SERVERS : copy);
        this.port = port > 0 ? port : NTP_PORT;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        this.syncIntervalMs = syncIntervalMs > 0L ? syncIntervalMs : DEFAULT_SYNC_INTERVAL_MS;
        this.clock = clock != null ? clock : SYSTEM_CLOCK;
        this.log = log;
    }

    public long getOffsetMs() {
        return offsetMs.get();
    }

    public boolean hasValidOffset() {
        return hasValidSync;
    }

    public long getLastRttMs() {
        return lastRttMs;
    }

    public long getLastSyncWallMs() {
        return lastSyncWallMs;
    }

    public String getLastServer() {
        return lastServer;
    }

    /** Starts the background daemon thread ({@code hm-sntp-sync}) to sync immediately and periodically. */
    public void start() {
        synchronized (lifecycleLock) {
            if (running) {
                return;
            }
            running = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runSyncLoop();
                }
            }, "hm-sntp-sync");
            t.setDaemon(true);
            syncThread = t;
            t.start();
        }
    }

    /** Stops the background daemon thread cleanly without throwing. */
    public void stop() {
        Thread t;
        synchronized (lifecycleLock) {
            running = false;
            t = syncThread;
            syncThread = null;
            lifecycleLock.notifyAll();
        }
        if (t != null) {
            t.interrupt();
        }
    }

    private void runSyncLoop() {
        int consecutiveFailures = 0;
        while (running && !Thread.currentThread().isInterrupted()) {
            boolean ok = false;
            try {
                ok = syncOnce();
            } catch (Throwable t) {
                emitLog("sync loop error: " + t.getClass().getSimpleName());
            }
            if (ok) {
                consecutiveFailures = 0;
            } else {
                consecutiveFailures = Math.min(consecutiveFailures + 1, 16);
            }
            long waitMs = nextWaitMs(ok, hasValidSync, consecutiveFailures, syncIntervalMs);
            synchronized (lifecycleLock) {
                if (!running) {
                    break;
                }
                try {
                    lifecycleLock.wait(waitMs);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
    }

    /**
     * Computes the sleep duration before the next SNTP round: full {@code syncIntervalMs} after a
     * successful sync, or short exponential backoff (15s -> 30s -> 60s -> 120s -> 240s -> 300s)
     * when initial sync fails so a cold-boot offline unit catches up quickly once Wi-Fi comes up.
     */
    static long nextWaitMs(
            boolean lastOk,
            boolean hasValidSync,
            int consecutiveFailures,
            long syncIntervalMs) {
        long interval = Math.max(1L, syncIntervalMs);
        if (lastOk) {
            return interval;
        }
        int exp = Math.max(0, Math.min(consecutiveFailures - 1, 10));
        long backoff = INITIAL_RETRY_BACKOFF_MS << exp;
        if (backoff <= 0L) {
            backoff = MAX_RETRY_BACKOFF_MS;
        }
        long cap = hasValidSync ? interval : Math.min(MAX_RETRY_BACKOFF_MS, interval);
        return Math.min(backoff, cap);
    }

    /**
     * Attempts one SNTP sync round across configured servers in order.
     *
     * @return {@code true} if a valid sample was accepted and applied; {@code false} if all
     *         servers failed or were rejected (retaining the previous valid offset).
     */
    public boolean syncOnce() {
        for (int i = 0; i < servers.size(); i++) {
            String host = servers.get(i);
            SyncSample sample = queryServer(host, port, timeoutMs);
            if (sample != null) {
                offsetMs.set(sample.offsetMs);
                lastRttMs = sample.rttMs;
                lastSyncWallMs = sample.syncedWallMs;
                lastServer = sample.server;
                hasValidSync = true;
                emitLog(String.format(Locale.US,
                        "synced server=%s offset=%+dms rtt=%dms stratum=%d",
                        sample.server, sample.offsetMs, sample.rttMs, sample.stratum));
                return true;
            }
        }
        emitLog(String.format(Locale.US,
                "sync failed across %d server(s); retaining offset=%+dms (valid=%s)",
                servers.size(), offsetMs.get(), hasValidSync ? "1" : "0"));
        return false;
    }

    /**
     * Performs a single UDP SNTP v3 query against {@code host:port}. Never throws.
     *
     * @return a validated {@link SyncSample}, or {@code null} on timeout/network/validation failure.
     */
    public SyncSample queryServer(String host, int targetPort, int soTimeoutMs) {
        if (host == null || host.trim().isEmpty()) {
            return null;
        }
        DatagramSocket socket = null;
        try {
            InetAddress address = InetAddress.getByName(host.trim());
            socket = new DatagramSocket();
            socket.setSoTimeout(soTimeoutMs > 0 ? soTimeoutMs : DEFAULT_TIMEOUT_MS);

            long t1WallMs = clock.wallTimeMs();
            long t1MonoNanos = clock.monotonicNanos();
            byte[] reqBuf = buildClientRequestPacket(t1WallMs);
            DatagramPacket reqPacket = new DatagramPacket(reqBuf, reqBuf.length, address, targetPort);
            socket.send(reqPacket);

            byte[] respBuf = new byte[NTP_PACKET_SIZE];
            DatagramPacket respPacket = new DatagramPacket(respBuf, respBuf.length);
            socket.receive(respPacket);

            long elapsedNanos = clock.monotonicNanos() - t1MonoNanos;
            long elapsedMs = elapsedNanos > 0L ? (elapsedNanos / 1_000_000L) : 0L;
            long t4WallMs = t1WallMs + elapsedMs;

            return parseServerResponse(respBuf, respPacket.getLength(), t1WallMs, t4WallMs, host.trim());
        } catch (IOException ignored) {
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Builds a 48-byte SNTP v3 client request packet (byte 0 = {@code 0x1B}). */
    public static byte[] buildClientRequestPacket(long transmitWallMs) {
        byte[] buf = new byte[NTP_PACKET_SIZE];
        buf[0] = (byte) ((NTP_VERSION << 3) | NTP_MODE_CLIENT); // LI=0, VN=3, Mode=3 -> 0x1B
        writeNtpTimestamp(buf, 40, transmitWallMs);
        return buf;
    }

    /**
     * Parses and validates a 48-byte SNTP server response using standard RFC 4330 4-timestamp math:
     * {@code offset = ((t2 - t1) + (t3 - t4)) / 2}, {@code rtt = (t4 - t1) - (t3 - t2)}.
     *
     * @return validated {@link SyncSample}, or {@code null} if malformed, KoD/unsynced, or RTT &ge; 500 ms.
     */
    public static SyncSample parseServerResponse(
            byte[] response,
            int length,
            long t1WallMs,
            long t4WallMs,
            String server) {
        if (response == null || length < NTP_PACKET_SIZE || response.length < NTP_PACKET_SIZE) {
            return null;
        }
        int firstByte = response[0] & 0xFF;
        int leap = (firstByte >> 6) & 0x03;
        int mode = firstByte & 0x07;
        int stratum = response[1] & 0xFF;

        if (leap == NTP_LEAP_NOSYNC) {
            return null;
        }
        if (mode != NTP_MODE_SERVER && mode != NTP_MODE_BROADCAST) {
            return null;
        }
        if (stratum == 0 || stratum > 15) {
            return null;
        }

        long t2WallMs = readNtpTimestampMs(response, 32);
        long t3WallMs = readNtpTimestampMs(response, 40);
        if (t2WallMs <= 0L || t3WallMs <= 0L) {
            return null;
        }

        long rawRttMs = (t4WallMs - t1WallMs) - (t3WallMs - t2WallMs);
        // Allow up to 2 ms of sub-ms NTP fractional rounding on loopback / fast LAN.
        if (rawRttMs < -2L || rawRttMs >= MAX_ACCEPTABLE_RTT_MS) {
            return null;
        }
        long rttMs = Math.max(0L, rawRttMs);

        long offsetMs = ((t2WallMs - t1WallMs) + (t3WallMs - t4WallMs)) / 2L;
        return new SyncSample(offsetMs, rttMs, stratum, server, t4WallMs);
    }

    /** Encodes a Unix epoch timestamp in milliseconds as an 8-byte big-endian NTP timestamp. */
    public static void writeNtpTimestamp(byte[] buf, int offset, long unixTimeMs) {
        if (buf == null || offset < 0 || offset + 8 > buf.length) {
            throw new IllegalArgumentException("Invalid NTP timestamp buffer/offset");
        }
        if (unixTimeMs <= 0L) {
            for (int i = 0; i < 8; i++) {
                buf[offset + i] = 0;
            }
            return;
        }
        long unixSec = unixTimeMs / 1000L;
        long ms = unixTimeMs - (unixSec * 1000L);
        long ntpSec = unixSec + OFFSET_1900_TO_1970_SECONDS;
        long frac = (ms * 0x100000000L) / 1000L;

        writeUnsigned32(buf, offset, ntpSec);
        writeUnsigned32(buf, offset + 4, frac);
    }

    /** Decodes an 8-byte big-endian NTP timestamp into Unix epoch milliseconds ({@code 0L} if zero). */
    public static long readNtpTimestampMs(byte[] buf, int offset) {
        if (buf == null || offset < 0 || offset + 8 > buf.length) {
            return 0L;
        }
        long ntpSec = readUnsigned32(buf, offset);
        long frac = readUnsigned32(buf, offset + 4);
        if (ntpSec == 0L && frac == 0L) {
            return 0L;
        }
        long unixSec = ntpSec - OFFSET_1900_TO_1970_SECONDS;
        long ms = ((frac * 1000L) + 0x80000000L) >>> 32;
        return (unixSec * 1000L) + ms;
    }

    private static void writeUnsigned32(byte[] buf, int offset, long value) {
        buf[offset] = (byte) ((value >>> 24) & 0xFFL);
        buf[offset + 1] = (byte) ((value >>> 16) & 0xFFL);
        buf[offset + 2] = (byte) ((value >>> 8) & 0xFFL);
        buf[offset + 3] = (byte) (value & 0xFFL);
    }

    private static long readUnsigned32(byte[] buf, int offset) {
        long b0 = buf[offset] & 0xFFL;
        long b1 = buf[offset + 1] & 0xFFL;
        long b2 = buf[offset + 2] & 0xFFL;
        long b3 = buf[offset + 3] & 0xFFL;
        return (b0 << 24) | (b1 << 16) | (b2 << 8) | b3;
    }

    private void emitLog(String line) {
        if (log != null) {
            try {
                log.log(line);
            } catch (Throwable ignored) {
            }
        }
    }
}
