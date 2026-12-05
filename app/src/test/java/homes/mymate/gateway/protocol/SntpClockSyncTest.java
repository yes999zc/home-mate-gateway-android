package homes.mymate.gateway.protocol;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM unit tests for {@link SntpClockSync} and its {@link NorthboundSession} integration.
 */
public final class SntpClockSyncTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAILED: " + msg);
        }
        passed++;
    }

    private static byte[] buildFakeServerPacket(
            int leap,
            int version,
            int mode,
            int stratum,
            long t2Ms,
            long t3Ms) {
        byte[] buf = new byte[SntpClockSync.NTP_PACKET_SIZE];
        buf[0] = (byte) (((leap & 0x3) << 6) | ((version & 0x7) << 3) | (mode & 0x7));
        buf[1] = (byte) (stratum & 0xFF);
        SntpClockSync.writeNtpTimestamp(buf, 32, t2Ms);
        SntpClockSync.writeNtpTimestamp(buf, 40, t3Ms);
        return buf;
    }

    private static void testNtpTimestampRoundTrip() {
        long[] samples = new long[]{
                1_796_475_600_000L, // 2026-12-05T13:00:00.000Z
                1_796_475_600_001L,
                1_796_475_600_250L,
                1_796_475_600_500L,
                1_796_475_600_999L
        };
        byte[] buf = new byte[16];
        for (long ts : samples) {
            SntpClockSync.writeNtpTimestamp(buf, 4, ts);
            long decoded = SntpClockSync.readNtpTimestampMs(buf, 4);
            check(Math.abs(decoded - ts) <= 1L,
                    "NTP timestamp round-trip expected=" + ts + " got=" + decoded);
        }
        SntpClockSync.writeNtpTimestamp(buf, 0, 0L);
        check(SntpClockSync.readNtpTimestampMs(buf, 0) == 0L, "zero NTP timestamp decodes to 0");
    }

    private static void testBuildClientRequestPacket() {
        long now = 1_796_475_603_080L;
        byte[] pkt = SntpClockSync.buildClientRequestPacket(now);
        check(pkt.length == 48, "client packet must be 48 bytes");
        check((pkt[0] & 0xFF) == 0x1B, "client packet byte 0 must be 0x1B (LI=0,VN=3,Mode=3)");
        long tx = SntpClockSync.readNtpTimestampMs(pkt, 40);
        check(Math.abs(tx - now) <= 1L, "client transmit timestamp mismatch: " + tx);
    }

    private static void testParseServerResponsePositiveAndNegativeOffset() {
        // Case 1: Device clock slow by 3080 ms -> positive offset (+3080 ms)
        long t1Slow = 1_796_475_600_000L;
        long t2Slow = 1_796_475_603_090L;
        long t3Slow = 1_796_475_603_092L;
        long t4Slow = 1_796_475_600_022L; // rtt = 22 - 2 = 20 ms
        byte[] respSlow = buildFakeServerPacket(0, 3, 4, 2, t2Slow, t3Slow);
        SntpClockSync.SyncSample sSlow =
                SntpClockSync.parseServerResponse(respSlow, respSlow.length, t1Slow, t4Slow, "ntp.test");
        check(sSlow != null, "valid positive-offset response must parse");
        check(sSlow.rttMs == 20L, "expected rtt=20 got=" + sSlow.rttMs);
        check(Math.abs(sSlow.offsetMs - 3080L) <= 1L, "expected offset=+3080 got=" + sSlow.offsetMs);
        check(sSlow.stratum == 2, "stratum preserved");

        // Case 2: R1 clock fast by +3080 ms -> negative offset (-3080 ms)
        long t1Fast = 1_796_475_603_080L;
        long t2Fast = 1_796_475_600_010L;
        long t3Fast = 1_796_475_600_012L;
        long t4Fast = 1_796_475_603_102L; // rtt = 22 - 2 = 20 ms
        byte[] respFast = buildFakeServerPacket(0, 3, 4, 1, t2Fast, t3Fast);
        SntpClockSync.SyncSample sFast =
                SntpClockSync.parseServerResponse(respFast, respFast.length, t1Fast, t4Fast, "ntp.aliyun.com");
        check(sFast != null, "valid negative-offset response must parse");
        check(sFast.rttMs == 20L, "expected rtt=20 got=" + sFast.rttMs);
        check(Math.abs(sFast.offsetMs - (-3080L)) <= 1L, "expected offset=-3080 got=" + sFast.offsetMs);
    }

    private static void testRejectsHighRttAndInvalidPackets() {
        long t1 = 1_796_475_600_000L;
        long t2 = 1_796_475_600_250L;
        long t3 = 1_796_475_600_250L;
        byte[] okPkt = buildFakeServerPacket(0, 3, 4, 2, t2, t3);

        // RTT == 500 ms must be rejected; RTT == 499 ms accepted
        check(SntpClockSync.parseServerResponse(okPkt, 48, t1, t1 + 500L, "s") == null,
                "RTT == 500 ms must be discarded");
        check(SntpClockSync.parseServerResponse(okPkt, 48, t1, t1 + 750L, "s") == null,
                "RTT > 500 ms must be discarded");
        check(SntpClockSync.parseServerResponse(okPkt, 48, t1, t1 + 499L, "s") != null,
                "RTT == 499 ms must be accepted");

        // Negative RTT (server timestamps inconsistent with local elapsed) -> rejected
        byte[] negRttPkt = buildFakeServerPacket(0, 3, 4, 2, t2, t2 + 100L);
        check(SntpClockSync.parseServerResponse(negRttPkt, 48, t1, t1 + 50L, "s") == null,
                "negative RTT must be discarded");

        // Kiss-o'-Death stratum 0 & stratum 16 -> rejected
        byte[] kodPkt = buildFakeServerPacket(0, 3, 4, 0, t2, t3);
        check(SntpClockSync.parseServerResponse(kodPkt, 48, t1, t1 + 20L, "s") == null,
                "stratum 0 (KoD) must be discarded");
        byte[] strat16Pkt = buildFakeServerPacket(0, 3, 4, 16, t2, t3);
        check(SntpClockSync.parseServerResponse(strat16Pkt, 48, t1, t1 + 20L, "s") == null,
                "stratum 16 must be discarded");

        // Leap == 3 (unsynchronized) -> rejected
        byte[] unsyncPkt = buildFakeServerPacket(3, 3, 4, 2, t2, t3);
        check(SntpClockSync.parseServerResponse(unsyncPkt, 48, t1, t1 + 20L, "s") == null,
                "leap=3 (nosync) must be discarded");

        // Client mode (3) instead of server (4) -> rejected
        byte[] clientModePkt = buildFakeServerPacket(0, 3, 3, 2, t2, t3);
        check(SntpClockSync.parseServerResponse(clientModePkt, 48, t1, t1 + 20L, "s") == null,
                "mode=3 must be discarded");

        // Truncated packet -> rejected
        check(SntpClockSync.parseServerResponse(okPkt, 47, t1, t1 + 20L, "s") == null,
                "truncated packet (<48 bytes) must be discarded");
    }

    private static void testLocalUdpFakeNtpServerAndFallback() throws Exception {
        final long simulatedR1FastMs = 3080L; // R1 wall clock is +3.08s ahead of true UTC
        final DatagramSocket serverSocket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        final int serverPort = serverSocket.getLocalPort();
        final boolean[] serverReplyEnabled = new boolean[]{true};

        Thread serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] rx = new byte[64];
                while (!serverSocket.isClosed()) {
                    try {
                        DatagramPacket req = new DatagramPacket(rx, rx.length);
                        serverSocket.receive(req);
                        if (!serverReplyEnabled[0]) {
                            continue;
                        }
                        long trueUtcMs = System.currentTimeMillis() - simulatedR1FastMs;
                        byte[] resp = buildFakeServerPacket(0, 3, 4, 2, trueUtcMs, trueUtcMs + 1L);
                        DatagramPacket reply = new DatagramPacket(
                                resp, resp.length, req.getAddress(), req.getPort());
                        serverSocket.send(reply);
                    } catch (Throwable ignored) {
                        break;
                    }
                }
            }
        }, "fake-sntp-server");
        serverThread.setDaemon(true);
        serverThread.start();

        // Silent UDP socket to test timeout without valid prior sync
        final DatagramSocket silentSocket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        try {
            SntpClockSync offlineSync = new SntpClockSync(
                    Collections.singletonList("127.0.0.1"),
                    silentSocket.getLocalPort(),
                    120,
                    60_000L,
                    null,
                    null);
            check(!offlineSync.hasValidOffset(), "initial hasValidOffset must be false");
            check(offlineSync.getOffsetMs() == 0L, "initial offset must be 0");
            check(!offlineSync.syncOnce(), "sync against silent socket must return false");
            check(!offlineSync.hasValidOffset(), "failed initial sync keeps hasValidOffset=false");
            check(offlineSync.getOffsetMs() == 0L, "failed initial sync keeps offset=0");

            // Now test live local UDP fake NTP server
            final List<String> logs = new ArrayList<String>();
            SntpClockSync liveSync = new SntpClockSync(
                    Collections.singletonList("127.0.0.1"),
                    serverPort,
                    1000,
                    60_000L,
                    null,
                    new SntpClockSync.DiagnosticLog() {
                        @Override
                        public void log(String line) {
                            logs.add(line);
                        }
                    });
            check(liveSync.syncOnce(), "sync against local fake NTP server must succeed");
            check(liveSync.hasValidOffset(), "hasValidOffset must be true after sync");
            long syncedOffset = liveSync.getOffsetMs();
            check(Math.abs(syncedOffset - (-simulatedR1FastMs)) <= 20L,
                    "expected offset around -" + simulatedR1FastMs + " got=" + syncedOffset);
            check(liveSync.getLastRttMs() >= 0L && liveSync.getLastRttMs() < 500L,
                    "RTT must be in [0, 500): " + liveSync.getLastRttMs());
            check("127.0.0.1".equals(liveSync.getLastServer()), "lastServer recorded");
            check(!logs.isEmpty() && logs.get(0).contains("synced server=127.0.0.1"), "diagnostic log emitted");

            // Subsequent timeout must retain the last valid offset (never reset to 0)
            serverReplyEnabled[0] = false;
            SntpClockSync retainSync = new SntpClockSync(
                    Collections.singletonList("127.0.0.1"),
                    serverPort,
                    120,
                    60_000L,
                    null,
                    null);
            // Re-enable once, sync, then disable and confirm retention
            serverReplyEnabled[0] = true;
            check(retainSync.syncOnce(), "initial sync succeeds");
            long beforeOutage = retainSync.getOffsetMs();
            serverReplyEnabled[0] = false;
            check(!retainSync.syncOnce(), "outage sync returns false");
            check(retainSync.hasValidOffset(), "outage retains hasValidOffset=true");
            check(retainSync.getOffsetMs() == beforeOutage,
                    "outage retains last valid offset=" + beforeOutage + " got=" + retainSync.getOffsetMs());

            // NorthboundSession integration: SNTP overrides standalone Core time_set (~0)
            // and applies to both nowMs() and sendKwsKeywordFact().
            final List<String> sentFrames = new ArrayList<String>();
            NorthboundSession session = new NorthboundSession(
                    "r1-test", "phicomm-r1", "2.6.0",
                    new NorthboundSession.FrameTransport() {
                        @Override
                        public void sendJsonLine(String jsonLine) {
                            sentFrames.add(jsonLine);
                        }
                    },
                    new NorthboundSession.BaseListener());

            // 1. Before attaching synced SNTP, time_set offset (+500 ms) is used
            session.handleIncomingLine("{\"type\":\"time_set\",\"ts_ms\":" + (System.currentTimeMillis() + 500L) + "}");
            long preSntpOff = session.getEffectiveClockOffsetMs();
            check(Math.abs(preSntpOff - 500L) <= 50L,
                    "without SNTP, time_set offset must apply, got=" + preSntpOff);

            // 2. Attach unsynced SNTP -> still falls back to time_set offset
            session.setSntpClockSync(offlineSync);
            check(Math.abs(session.getEffectiveClockOffsetMs() - preSntpOff) <= 5L,
                    "unsynced SNTP must fall back to time_set offset");

            // 3. Attach synced SNTP (-3080 ms) -> wire timestamps MUST stay aligned to Core's
            // time_set clock domain (~0 on standalone R1) so heard_ms matches Core's
            // server_time_ms/sent_at_ms for multi-room RTT peer-clock normalization, while
            // getSntpClockOffsetMs() still exposes the diagnostic UTC skew.
            session.setSntpClockSync(liveSync);
            session.handleIncomingLine("{\"type\":\"time_set\",\"ts_ms\":" + System.currentTimeMillis() + "}");
            long effOff = session.getEffectiveClockOffsetMs();
            check(Math.abs(effOff) <= 50L,
                    "synced SNTP must NOT override Core time_set clock domain, got=" + effOff);
            Long diagSntpOff = session.getSntpClockOffsetMs();
            check(diagSntpOff != null && diagSntpOff.longValue() == syncedOffset,
                    "diagnostic SNTP offset must remain queryable: " + diagSntpOff);

            long localNow = System.currentTimeMillis();
            long sessionNow = session.nowMs();
            check(Math.abs((sessionNow - localNow) - effOff) <= 25L,
                    "session.nowMs() must track Core time_set clock domain");

            long hitWallMs = 1_796_475_603_080L;
            LocalKwsEngine.KwsEvent hit = new LocalKwsEngine.KwsEvent(
                    "keyword", "你好小瑞", 640L, 40L, 560L, 80L,
                    "real", Boolean.TRUE, true, 0.22, 3.00, null, hitWallMs);
            session.sendKwsKeywordFact(hit, -28.5, false, "wake");
            check(!sentFrames.isEmpty(), "keyword frame must be emitted");
            Map<String, Object> kwFrame = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
            long kwTs = MiniJson.getLong(kwFrame, "ts", 0L);
            check(kwTs == hitWallMs + effOff,
                    "keyword ts must stay in Core clock domain: expected=" + (hitWallMs + effOff) + " got=" + kwTs);
        } finally {
            serverSocket.close();
            silentSocket.close();
        }
    }

    public static void main(String[] args) throws Exception {
        testNtpTimestampRoundTrip();
        testBuildClientRequestPacket();
        testParseServerResponsePositiveAndNegativeOffset();
        testRejectsHighRttAndInvalidPackets();
        testLocalUdpFakeNtpServerAndFallback();
        System.out.println("PASS: SntpClockSyncTest (" + passed + " checks passed)");
    }
}
