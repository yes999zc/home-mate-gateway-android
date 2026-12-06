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

    private static void testMonotonicTimeAnchorSurvivesWallClockJumps() throws Exception {
        final long coreT0 = 1_796_526_758_000L; // 2026-12-06 11:12:38 CST
        final long[] fakeWallMs = new long[]{coreT0};
        final long[] fakeMonoNs = new long[]{100_000_000_000L}; // arbitrary non-zero monotonic start

        final List<String> sentFrames = new ArrayList<String>();
        NorthboundSession session = new NorthboundSession(
                "r1-study", "phicomm-r1", "2.6.0",
                new NorthboundSession.FrameTransport() {
                    @Override
                    public void sendJsonLine(String jsonLine) {
                        sentFrames.add(jsonLine);
                    }
                },
                new NorthboundSession.BaseListener());
        session.setClockForTest(new NorthboundSession.SessionClock() {
            @Override public long wallTimeMs() { return fakeWallMs[0]; }
            @Override public long monotonicNanos() { return fakeMonoNs[0]; }
        });

        // 1. Anchor session to Core's 2026-12-06 time_set
        session.handleIncomingLine("{\"type\":\"time_set\",\"ts_ms\":" + coreT0 + "}");
        check(session.nowMs() == coreT0, "initial nowMs must match time_set");

        // 2. Simulate Phicomm R1 RK3229 RTC reset backward ~8.88 years to 2018-01-21 00:00:00 CST
        //    while real monotonic time advances +52_976 ms and then +7_662 ms.
        long r1RtcEpoch2018 = 1_516_464_000_000L;
        fakeWallMs[0] = r1RtcEpoch2018 + 52_976L;
        fakeMonoNs[0] += 52_976L * 1_000_000L;

        check(session.nowMs() == coreT0 + 52_976L,
                "nowMs must ignore backward RTC reset to 2018: got=" + session.nowMs());

        LocalKwsEngine.KwsEvent hit1 = new LocalKwsEngine.KwsEvent(
                "keyword", "你好小瑞", 640L, 45L, 560L, 80L,
                "real", Boolean.TRUE, true, 0.22, 3.00, null,
                fakeWallMs[0], fakeMonoNs[0]);
        session.sendKwsKeywordFact(hit1, -32.4, false, "wake");
        Map<String, Object> frame1 = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
        long ts1 = MiniJson.getLong(frame1, "ts", 0L);
        check(ts1 == coreT0 + 52_976L,
                "keyword #1 ts must stay in 2026 Core domain: expected=" + (coreT0 + 52_976L) + " got=" + ts1);

        // Advance +7_662 ms (matches 1516464060638 - 1516464052976 in incident log)
        fakeWallMs[0] += 7_662L;
        fakeMonoNs[0] += 7_662L * 1_000_000L;
        LocalKwsEngine.KwsEvent hit2 = new LocalKwsEngine.KwsEvent(
                "keyword", "你好小瑞", 1200L, 40L, 540L, 70L,
                "real", Boolean.TRUE, true, 0.22, 3.00, null,
                fakeWallMs[0], fakeMonoNs[0]);
        session.sendKwsKeywordFact(hit2, -27.5, false, "wake");
        Map<String, Object> frame2 = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
        long ts2 = MiniJson.getLong(frame2, "ts", 0L);
        check(ts2 == coreT0 + 52_976L + 7_662L,
                "keyword #2 ts must advance monotonically in 2026: got=" + ts2);
        check(ts2 - ts1 == 7_662L, "pairwise keyword diff must be exact 7662ms");

        // 3. Simulate sudden forward NTP jump (+1 hour) mid-session while monotonic advances +1000ms
        fakeWallMs[0] += 3_600_000L;
        fakeMonoNs[0] += 1_000L * 1_000_000L;
        long expectedAfterJump = coreT0 + 52_976L + 7_662L + 1_000L;
        check(session.nowMs() == expectedAfterJump,
                "nowMs must ignore forward NTP wall-clock jump: got=" + session.nowMs());

        // Legacy 13-arg KwsEvent fallback (detectedMonoNs == 0) still derives Core clock domain
        LocalKwsEngine.KwsEvent legacyHit = new LocalKwsEngine.KwsEvent(
                "keyword", "你好小瑞", 1500L, 35L, 520L, 60L,
                "real", Boolean.TRUE, true, 0.22, 3.00, null, fakeWallMs[0]);
        session.sendKwsKeywordFact(legacyHit, -29.0, false, "wake");
        Map<String, Object> frame3 = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
        long ts3 = MiniJson.getLong(frame3, "ts", 0L);
        check(ts3 == expectedAfterJump,
                "legacy wall-only KwsEvent fallback must also stay in Core domain: expected="
                        + expectedAfterJump + " got=" + ts3);
    }

    private static void testSameHostLoopbackTracksBootNtpJumpAndIgnoresStaleTimeSet() throws Exception {
        final long boot2018Ms = 1_516_464_004_822L; // 2018-01-21 00:00:04.822 CST (RK3229 cold boot)
        final long ntp2026Ms = 1_796_526_842_016L;  // 2026-12-06 11:14:02.016 CST (post-NTP sync)
        final long[] fakeWallMs = new long[]{boot2018Ms};
        final long[] fakeMonoNs = new long[]{50_000_000_000L};

        final List<String> sentFrames = new ArrayList<String>();
        NorthboundSession session = new NorthboundSession(
                "r1-study", "phicomm-r1", "2.6.0",
                new NorthboundSession.FrameTransport() {
                    @Override
                    public void sendJsonLine(String jsonLine) {
                        sentFrames.add(jsonLine);
                    }
                },
                new NorthboundSession.BaseListener());
        session.setClockForTest(new NorthboundSession.SessionClock() {
            @Override public long wallTimeMs() { return fakeWallMs[0]; }
            @Override public long monotonicNanos() { return fakeMonoNs[0]; }
        });
        session.setSameHostLoopback(true);
        check(session.isSameHostLoopback(), "sameHostLoopback flag must be readable");

        // Case 1: Cold-boot post-time_set NTP jump (100%-repro hazard with naive TimeAnchor).
        // Core and Gateway connect at boot in 2018; Core sends time_set(2018) once on hello;
        // 5 seconds later Android NTP jumps shared OS CLOCK_REALTIME forward +8.88 years to 2026.
        session.handleIncomingLine("{\"type\":\"time_set\",\"ts_ms\":" + boot2018Ms + "}");
        check(session.getEffectiveClockOffsetMs() == 0L, "loopback offset must stay 0");
        check(session.nowMs() == boot2018Ms, "loopback nowMs follows shared 2018 boot clock");

        fakeWallMs[0] = ntp2026Ms;
        fakeMonoNs[0] += 5_000L * 1_000_000L;
        check(session.nowMs() == ntp2026Ms,
                "loopback nowMs MUST follow shared OS NTP jump into 2026, got=" + session.nowMs());

        // Case 2: Exact 2026-12-06 11:14 26ms boot race: Core serialized time_set(2018) BEFORE NTP,
        // Android NTP jumped OS wall clock to 2026 BEFORE Gateway processed onTimeSetFrame.
        session.handleIncomingLine("{\"type\":\"time_set\",\"ts_ms\":" + boot2018Ms + "}");
        check(session.getEffectiveClockOffsetMs() == 0L,
                "loopback must ignore stale 2018 time_set after NTP jump, got="
                        + session.getEffectiveClockOffsetMs());
        check(session.nowMs() == ntp2026Ms,
                "loopback nowMs must remain in 2026 after stale time_set, got=" + session.nowMs());

        // Normal keyword detection 48s later in 2026 (with 35ms send lag)
        fakeWallMs[0] += 48_000L;
        fakeMonoNs[0] += 48_000L * 1_000_000L;
        long detectMonoNs = fakeMonoNs[0];
        long detectWallMs = fakeWallMs[0];
        fakeWallMs[0] += 35L;
        fakeMonoNs[0] += 35L * 1_000_000L;
        LocalKwsEngine.KwsEvent hit1 = new LocalKwsEngine.KwsEvent(
                "keyword", "你好小瑞", 43040L, 45L, 560L, 80L,
                "real", Boolean.TRUE, true, 0.22, 3.00, null,
                detectWallMs, detectMonoNs);
        session.sendKwsKeywordFact(hit1, -32.4, false, "wake");
        Map<String, Object> frame1 = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
        long ts1 = MiniJson.getLong(frame1, "ts", 0L);
        check(ts1 == detectWallMs,
                "loopback keyword ts must back-project exact 35ms lag in 2026: expected="
                        + detectWallMs + " got=" + ts1);

        // Case 3: NTP jump occurs BETWEEN KWS detection (2018) and sendKwsKeywordFact (2026, +25ms)
        long preJumpDetectMonoNs = fakeMonoNs[0];
        long preJumpWall2018 = boot2018Ms + 60_000L;
        long postJumpWall2026 = ntp2026Ms + 100_000L;
        fakeWallMs[0] = postJumpWall2026;
        fakeMonoNs[0] = preJumpDetectMonoNs + 25L * 1_000_000L;
        LocalKwsEngine.KwsEvent midJumpHit = new LocalKwsEngine.KwsEvent(
                "keyword", "你好小瑞", 50720L, 40L, 540L, 70L,
                "real", Boolean.TRUE, true, 0.22, 3.00, null,
                preJumpWall2018, preJumpDetectMonoNs);
        session.sendKwsKeywordFact(midJumpHit, -27.5, false, "wake");
        Map<String, Object> frame2 = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
        long ts2 = MiniJson.getLong(frame2, "ts", 0L);
        check(ts2 == postJumpWall2026 - 25L,
                "mid-detection NTP jump must project into Core's 2026 wall clock: expected="
                        + (postJumpWall2026 - 25L) + " got=" + ts2);

        // Case 4: Legacy 13-arg KwsEvent (detectedMonoNs == 0) carrying stale 2018 detectedWallMs
        // must clamp to current 2026 wall clock instead of leaking 2018 into Arbiter.
        LocalKwsEngine.KwsEvent staleLegacyHit = new LocalKwsEngine.KwsEvent(
                "keyword", "你好小瑞", 55000L, 35L, 520L, 60L,
                "real", Boolean.TRUE, true, 0.22, 3.00, null, preJumpWall2018);
        session.sendKwsKeywordFact(staleLegacyHit, -29.0, false, "wake");
        Map<String, Object> frame3 = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
        long ts3 = MiniJson.getLong(frame3, "ts", 0L);
        check(ts3 == postJumpWall2026,
                "stale legacy wall-only hit on loopback must fall back to current 2026 wall clock: expected="
                        + postJumpWall2026 + " got=" + ts3);

        // Fresh (<=60s) legacy 13-arg hit on loopback preserves its detectedWallMs
        long freshLegacyWall = postJumpWall2026 - 120L;
        LocalKwsEngine.KwsEvent freshLegacyHit = new LocalKwsEngine.KwsEvent(
                "keyword", "你好小瑞", 56000L, 35L, 520L, 60L,
                "real", Boolean.TRUE, true, 0.22, 3.00, null, freshLegacyWall);
        session.sendKwsKeywordFact(freshLegacyHit, -29.0, false, "wake");
        Map<String, Object> frame4 = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
        long ts4 = MiniJson.getLong(frame4, "ts", 0L);
        check(ts4 == freshLegacyWall,
                "fresh legacy wall-only hit on loopback must preserve detectedWallMs: expected="
                        + freshLegacyWall + " got=" + ts4);

        // Out-of-range detectedMonoNs (>60s old or future) clamps cleanly to [0, 60_000] ms
        LocalKwsEngine.KwsEvent futureMonoHit = new LocalKwsEngine.KwsEvent(
                "keyword", "你好小瑞", 57000L, 35L, 520L, 60L,
                "real", Boolean.TRUE, true, 0.22, 3.00, null,
                postJumpWall2026, fakeMonoNs[0] + 5_000L * 1_000_000L);
        session.sendKwsKeywordFact(futureMonoHit, -29.0, false, "wake");
        Map<String, Object> frame5 = MiniJson.parseObject(sentFrames.get(sentFrames.size() - 1));
        check(MiniJson.getLong(frame5, "ts", 0L) == postJumpWall2026,
                "future detectedMonoNs must clamp ageMs to 0");
    }

    private static void testInitialSyncFailureBackoffAndReset() {
        long interval = SntpClockSync.DEFAULT_SYNC_INTERVAL_MS;
        // Initial failures (hasValidSync=false) use short exponential backoff: 15s, 30s, 60s, 120s, 240s, 300s cap.
        check(SntpClockSync.nextWaitMs(false, false, 1, interval) == 15_000L, "1st fail -> 15s");
        check(SntpClockSync.nextWaitMs(false, false, 2, interval) == 30_000L, "2nd fail -> 30s");
        check(SntpClockSync.nextWaitMs(false, false, 3, interval) == 60_000L, "3rd fail -> 60s");
        check(SntpClockSync.nextWaitMs(false, false, 4, interval) == 120_000L, "4th fail -> 120s");
        check(SntpClockSync.nextWaitMs(false, false, 5, interval) == 240_000L, "5th fail -> 240s");
        check(SntpClockSync.nextWaitMs(false, false, 6, interval) == 300_000L, "6th fail -> 300s cap");
        check(SntpClockSync.nextWaitMs(false, false, 12, interval) == 300_000L, "high fail stays capped at 300s");
        // Success resets wait back to full syncIntervalMs.
        check(SntpClockSync.nextWaitMs(true, true, 0, interval) == interval, "success -> full interval");
        // Custom short interval clamps backoff cleanly.
        check(SntpClockSync.nextWaitMs(false, false, 1, 5_000L) == 5_000L, "short interval clamps backoff");
    }

    public static void main(String[] args) throws Exception {
        testNtpTimestampRoundTrip();
        testBuildClientRequestPacket();
        testParseServerResponsePositiveAndNegativeOffset();
        testRejectsHighRttAndInvalidPackets();
        testLocalUdpFakeNtpServerAndFallback();
        testMonotonicTimeAnchorSurvivesWallClockJumps();
        testSameHostLoopbackTracksBootNtpJumpAndIgnoresStaleTimeSet();
        testInitialSyncFailureBackoffAndReset();
        System.out.println("PASS: SntpClockSyncTest (" + passed + " checks passed)");
    }
}
