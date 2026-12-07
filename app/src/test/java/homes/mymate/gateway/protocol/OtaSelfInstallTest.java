package homes.mymate.gateway.protocol;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JVM unit tests for the OTA self-install lane (owner-mandated coverage):
 *
 * <ul>
 *   <li>SHA-256 streaming vs known vectors; resume logic (Range construction, .part
 *       continuation, corrupt-part restart).</li>
 *   <li>ADB wire codec byte-level CNXN/OPEN/OKAY/WRTE/CLSE round trips; refusal of non-loopback
 *       targets; A_AUTH clean failure.</li>
 *   <li>State machine: busy rejection, marker-file in-flight persistence across a simulated
 *       process restart, sha_mismatch path deletes files.</li>
 *   <li>Cleanup sweep: seeded fake cache dirs with stale apks/meta/pm.out wiped on start and
 *       post-install.</li>
 *   <li>Parser: ota_upgrade parsed, unknown type ignored, ota_progress serialized exactly per
 *       contract.</li>
 * </ul>
 */
public final class OtaSelfInstallTest {

    private static final long AWAIT_TIMEOUT_MS = 10000;
    /** Permission assertions only make sense on POSIX-supporting filesystems (macOS/Linux CI). */
    private static final boolean POSIX_SUPPORTED =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    public static void main(String[] args) throws Exception {
        testSha256KnownVectorsAndHelpers();
        testAdbWireCodecByteLevelRoundTrip();
        testLoopbackTargetGuardRefusal();
        testAdbShellHappyPathVsFakeAdbd();
        testAdbShellAuthRefused();
        testAdbShellOpenRefused();
        testAdbShellHandshakeTimeoutSurfacesBusyReason();
        testAdbSyncPushHappyPathWithBinaryKillerBytes();
        testAdbSyncPushFailStatusSurfaced();
        testAdbSyncPushClosedEarly();
        testLsSizeParserToolboxAndPosix();
        testStageRootInternalCacheFallback();
        testOtaUpgradeParsingAndUnknownTypeIgnored();
        testOtaProgressWireContractExact();
        testOtaSelfInstallCapabilityAdvertisement();
        testDownloaderFullDownloadCaseInsensitiveShaAndProgress();
        testDownloaderResumeFromPart();
        testDownloaderCorruptPartRestartsFresh();
        testDownloaderServerIgnoresRange200Restart();
        testDownloaderShaMismatchDeletesFiles();
        testDownloaderOversizeCapImmediateFailure();
        testDownloaderTruncatedBodyDeleted();
        testDownloaderTransportResetKeepsPart();
        testDownloaderCancelHookKeepsPartMidStream();
        testDownloaderResumeAsteriskTotalTrustsSha();
        testDownloaderResumeWithFreshUrlSameSha();
        testDownloaderSameUrlDifferentShaRestartsClean();
        testStagedApkWorldReadableAfterDownload();
        testStageRootProbeOrderTable();
        testStorageSweepTargetsAndPreserves();
        testPollOutputParserUnit();
        testInstallCommandTemplateExactness();
        testManagerInvalidCommandRejected();
        testManagerShaMismatchEmitsAndSweeps();
        testManagerSuccessPathExactDispatchPollAndSweep();
        testManagerInstallFailureReasonSanitized();
        testManagerAdbUnreachable();
        testManagerCancelOnDestroyStopsPollingQuietly();
        testManagerBusyRejectionWhileInstallInFlight();
        testMarkerInFlightPersistenceAcrossProcessRestart();
        testStartupResolutionConclusiveFailureEmits();
        testStartupResolutionSuccessQuietAndSweep();
        testStartupResolutionInconclusiveClearsMarker();
        testManagerStagePushHappyPathAndLocalCacheFreed();
        testManagerStagePushSizeMismatchAndTransferFailureAbortBeforePm();
        testStartupSweepCleansShellOwnedRemoteStageWithRetry();
        testDownloaderUnwritableDirReturnsDownloadFailedNotNpe();
        testManagerUnexpectedThrowableReportsClassAndPersistsDiagLog();
        testManagerStagePushRetriesTransientAdbUnreachableAndSucceeds();
        testManagerDispatchRetriesTransientAdbUnreachableAndSucceeds();
        testDownloader206RangeMismatchRetriesCleanFullGet();
        testManagerPollWindowExpiryPreservesMarkerAndSkipsEarlyFailed();
        testManagerDispatchMidStreamEofSkipsDuplicateWhenPmActive();
        testManagerDispatchFinalAttemptMidStreamEofSkipsSweepWhenPmActive();
        testManagerPollRc0WithFailureFailsWithSanitizedReason();
        testDownloaderHttp416CleansPartMetaAndRecoversCleanGet();
        testDownloader206RangeMismatchBoundedSingleRetry();
        testManagerStaleMarkerSelfHealsAfterTimeoutWhenPmDeadAndPreservesBusyOnAdbError();
        System.out.println("PASS: All 58 OtaSelfInstallTest suites passed.");
    }

    // ================================================================== sha256 + helpers

    private static void testSha256KnownVectorsAndHelpers() throws Exception {
        File dir = newTempDir();
        // NIST vectors, streamed through the same code path the downloader verify stage uses.
        File abc = writeBytes(new File(dir, "abc.bin"), "abc".getBytes(StandardCharsets.UTF_8));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                OtaDownloader.sha256Hex(abc));
        File empty = writeBytes(new File(dir, "empty.bin"), new byte[0]);
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                OtaDownloader.sha256Hex(empty));
        // Multi-chunk file (> 8 KiB stream buffer) must match a one-shot digest.
        byte[] big = deterministicBytes(300_000, 7);
        File bigFile = writeBytes(new File(dir, "big.bin"), big);
        MessageDigest oneShot = MessageDigest.getInstance("SHA-256");
        byte[] expected = oneShot.digest(big);
        assertEquals(OtaDownloader.toHex(expected), OtaDownloader.sha256Hex(bigFile));

        assertTrue(OtaDownloader.isValidSha256Hex(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), "valid sha");
        assertTrue(OtaDownloader.isValidSha256Hex(
                "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"), "uppercase sha");
        assertTrue(!OtaDownloader.isValidSha256Hex("abc"), "too short");
        assertTrue(!OtaDownloader.isValidSha256Hex(null), "null");
        assertTrue(!OtaDownloader.isValidSha256Hex(
                "zz7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), "non-hex");
        assertTrue(!OtaDownloader.isValidSha256Hex(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015aX"), "63+1 invalid");
        deleteRecursively(dir);
    }

    // ================================================================== adb wire codec

    private static void testAdbWireCodecByteLevelRoundTrip() throws Exception {
        byte[] payload = "shell:echo hi".getBytes(StandardCharsets.UTF_8);

        byte[] cnxn = LoopbackAdbShell.encodeFrame(
                LoopbackAdbShell.CMD_CNXN, LoopbackAdbShell.A_CNXN_VERSION,
                LoopbackAdbShell.A_MAX_DATA, new byte[0]);
        LoopbackAdbShell.AdbFrame f1 = LoopbackAdbShell.readFrame(new ByteArrayInputStream(cnxn));
        assertEquals(LoopbackAdbShell.CMD_CNXN, f1.cmd);
        assertEquals(LoopbackAdbShell.A_CNXN_VERSION, f1.arg0);
        assertEquals(LoopbackAdbShell.A_MAX_DATA, f1.arg1);
        assertEquals(0, f1.payload.length);

        byte[] open = LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_OPEN, 1, 0, payload);
        LoopbackAdbShell.AdbFrame f2 = LoopbackAdbShell.readFrame(new ByteArrayInputStream(open));
        assertEquals(LoopbackAdbShell.CMD_OPEN, f2.cmd);
        assertEquals(1, f2.arg0);
        assertEquals("shell:echo hi", f2.payloadAsUtf8());

        byte[] okay = LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_OKAY, 7, 1, new byte[0]);
        LoopbackAdbShell.AdbFrame f3 = LoopbackAdbShell.readFrame(new ByteArrayInputStream(okay));
        assertEquals(LoopbackAdbShell.CMD_OKAY, f3.cmd);
        assertEquals(7, f3.arg0);
        assertEquals(1, f3.arg1);

        byte[] wrte = LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_WRTE, 7, 1, payload);
        LoopbackAdbShell.AdbFrame f4 = LoopbackAdbShell.readFrame(new ByteArrayInputStream(wrte));
        assertEquals(LoopbackAdbShell.CMD_WRTE, f4.cmd);
        assertEquals("shell:echo hi", f4.payloadAsUtf8());

        byte[] clse = LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_CLSE, 7, 1, new byte[0]);
        LoopbackAdbShell.AdbFrame f5 = LoopbackAdbShell.readFrame(new ByteArrayInputStream(clse));
        assertEquals(LoopbackAdbShell.CMD_CLSE, f5.cmd);

        // Golden wire-byte assertions (break self-consistent mock trap): AOSP adb.h commands
        // MUST appear on the wire in ASCII order "CNXN", "OPEN", "OKAY", "WRTE", "CLSE".
        assertEquals("CNXN", new String(cnxn, 0, 4, StandardCharsets.US_ASCII), "CNXN wire 4CC");
        assertEquals("OPEN", new String(open, 0, 4, StandardCharsets.US_ASCII), "OPEN wire 4CC");
        assertEquals("OKAY", new String(okay, 0, 4, StandardCharsets.US_ASCII), "OKAY wire 4CC");
        assertEquals("WRTE", new String(wrte, 0, 4, StandardCharsets.US_ASCII), "WRTE wire 4CC");
        assertEquals("CLSE", new String(clse, 0, 4, StandardCharsets.US_ASCII), "CLSE wire 4CC");

        // Header layout: 24 bytes LE — cmd, arg0, arg1, length, byte_sum, magic.
        assertEquals(24 + payload.length, open.length);
        int len = (open[12] & 0xFF) | ((open[13] & 0xFF) << 8) | ((open[14] & 0xFF) << 16)
                | ((open[15] & 0xFF) << 24);
        assertEquals(payload.length, len);
        int magic = (open[20] & 0xFF) | ((open[21] & 0xFF) << 8) | ((open[22] & 0xFF) << 16)
                | ((open[23] & 0xFF) << 24);
        assertEquals(LoopbackAdbShell.CMD_OPEN ^ 0xFFFFFFFF, magic);

        // Corruption must be detected: flipped magic byte and flipped payload checksum.
        byte[] badMagic = open.clone();
        badMagic[20] ^= 0x55;
        try {
            LoopbackAdbShell.readFrame(new ByteArrayInputStream(badMagic));
            throw new AssertionError("magic corruption must fail");
        } catch (IOException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("adb_magic_mismatch"),
                    "magic mismatch reason, got: " + expected.getMessage());
        }
        byte[] badCrc = wrte.clone();
        badCrc[16] ^= 0x01;
        try {
            LoopbackAdbShell.readFrame(new ByteArrayInputStream(badCrc));
            throw new AssertionError("checksum corruption must fail");
        } catch (IOException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("adb_checksum_mismatch"),
                    "checksum mismatch reason, got: " + expected.getMessage());
        }
        // AOSP adb.c data_crc32 is an unsigned 32-bit byte sum (NOT CRC-32): '1'..'9' = 49..57 = 477.
        assertEquals(0L, LoopbackAdbShell.payloadChecksum(new byte[0]));
        assertEquals(477L, LoopbackAdbShell.payloadChecksum("123456789".getBytes(StandardCharsets.UTF_8)));
    }

    private static void testLoopbackTargetGuardRefusal() {
        LoopbackAdbShell.validateTarget("127.0.0.1", 5555); // must not throw
        assertThrowsIllegalArgumentException(new Runnable() {
            @Override public void run() { LoopbackAdbShell.validateTarget("10.1.2.3", 5555); }
        }, "lan ip refused");
        assertThrowsIllegalArgumentException(new Runnable() {
            @Override public void run() { LoopbackAdbShell.validateTarget("127.0.0.1", 5556); }
        }, "other port refused");
        assertThrowsIllegalArgumentException(new Runnable() {
            @Override public void run() { LoopbackAdbShell.validateTarget("localhost", 5555); }
        }, "hostname refused");
        assertThrowsIllegalArgumentException(new Runnable() {
            @Override public void run() { LoopbackAdbShell.validateTarget("0.0.0.0", 5555); }
        }, "wildcard refused");
        assertThrowsIllegalArgumentException(new Runnable() {
            @Override public void run() { LoopbackAdbShell.validateTarget(null, 5555); }
        }, "null host refused");
        assertThrowsIllegalArgumentException(new Runnable() {
            @Override public void run() { LoopbackAdbShell.validateTarget("192.168.100.50", 5555); }
        }, "private lan refused");
    }

    private static void testAdbShellHappyPathVsFakeAdbd() throws Exception {
        // Full byte-level round trip against a scripted fake adbd, including multi-WRTE flow
        // control (every WRTE must be acknowledged with OKAY) and ack-of-close.
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> failure = new AtomicReference<String>(null);
        final int port = startFakeAdbd(new FakeAdbdScript() {
            @Override
            public void run(InputStream in, OutputStream out) throws IOException {
                try {
                    BufferedInputStream bin = new BufferedInputStream(in);
                    LoopbackAdbShell.AdbFrame cnxn = LoopbackAdbShell.readFrame(bin);
                    check(cnxn.cmd == LoopbackAdbShell.CMD_CNXN, "expected CNXN");
                    check(cnxn.arg0 == LoopbackAdbShell.A_CNXN_VERSION, "client must request 0x01000000");
                    check(cnxn.arg1 == LoopbackAdbShell.A_MAX_DATA, "client must offer maxdata 4096");
                    check("host::\0".equals(cnxn.payloadAsUtf8()), "CNXN banner must be host::\\0");
                    out.write(LoopbackAdbShell.encodeFrame(
                            LoopbackAdbShell.CMD_CNXN, LoopbackAdbShell.A_CNXN_VERSION, 4096,
                            "device::ro.product.name=r1\0".getBytes(StandardCharsets.UTF_8)));
                    out.flush();
                    LoopbackAdbShell.AdbFrame open = LoopbackAdbShell.readFrame(bin);
                    check(open.cmd == LoopbackAdbShell.CMD_OPEN, "expected OPEN");
                    check("shell:echo hi\0".equals(open.payloadAsUtf8()), "NUL-terminated service string");
                    int localId = open.arg0;
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_OKAY, 7, localId, new byte[0]));
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_WRTE, 7, localId,
                            "hi\n".getBytes(StandardCharsets.UTF_8)));
                    out.flush();
                    LoopbackAdbShell.AdbFrame ack1 = LoopbackAdbShell.readFrame(bin);
                    check(ack1.cmd == LoopbackAdbShell.CMD_OKAY, "client must ack WRTE 1");
                    check(ack1.arg0 == localId && ack1.arg1 == 7, "ack ids");
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_WRTE, 7, localId,
                            "second".getBytes(StandardCharsets.UTF_8)));
                    out.flush();
                    LoopbackAdbShell.AdbFrame ack2 = LoopbackAdbShell.readFrame(bin);
                    check(ack2.cmd == LoopbackAdbShell.CMD_OKAY, "client must ack WRTE 2");
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_CLSE, 7, localId, new byte[0]));
                    out.flush();
                    LoopbackAdbShell.AdbFrame clse = LoopbackAdbShell.readFrame(bin);
                    check(clse.cmd == LoopbackAdbShell.CMD_CLSE, "client must ack close");
                } catch (Throwable t) {
                    failure.set(String.valueOf(t.getMessage()));
                } finally {
                    done.countDown();
                }
            }
        });
        String result = LoopbackAdbShell.runShellOn("127.0.0.1", port, "echo hi");
        assertTrue(done.await(10, TimeUnit.SECONDS), "fake adbd finished");
        assertTrue(failure.get() == null, "fake adbd script failed: " + failure.get());
        assertEquals("hi\nsecond", result);
    }

    private static void testAdbShellAuthRefused() throws Exception {
        // A_AUTH must fail cleanly with the stable machine reason (no AUTH implementation).
        final int port = startFakeAdbd(new FakeAdbdScript() {
            @Override
            public void run(InputStream in, OutputStream out) throws IOException {
                try {
                    BufferedInputStream bin = new BufferedInputStream(in);
                    LoopbackAdbShell.readFrame(bin); // CNXN
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_AUTH, 1, 0,
                            "token-token".getBytes(StandardCharsets.UTF_8)));
                    out.flush();
                    // Client is expected to disconnect; drain until EOF, ignore errors.
                    byte[] sink = new byte[512];
                    while (bin.read(sink) >= 0) {
                        // drain
                    }
                } catch (IOException ignored) {
                }
            }
        });
        try {
            LoopbackAdbShell.runShellOn("127.0.0.1", port, "echo hi");
            throw new AssertionError("A_AUTH must fail the shell call");
        } catch (IOException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains(
                    LoopbackAdbShell.REASON_AUTH_REQUIRED),
                    "clean auth failure reason, got: " + expected.getMessage());
        }
    }

    private static void testAdbShellOpenRefused() throws Exception {
        final int port = startFakeAdbd(new FakeAdbdScript() {
            @Override
            public void run(InputStream in, OutputStream out) throws IOException {
                try {
                    BufferedInputStream bin = new BufferedInputStream(in);
                    LoopbackAdbShell.readFrame(bin); // CNXN
                    out.write(LoopbackAdbShell.encodeFrame(
                            LoopbackAdbShell.CMD_CNXN, LoopbackAdbShell.A_CNXN_VERSION, 4096, new byte[0]));
                    out.flush();
                    LoopbackAdbShell.AdbFrame open = LoopbackAdbShell.readFrame(bin);
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_CLSE, 0, open.arg0, new byte[0]));
                    out.flush();
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                } catch (IOException ignored) {
                }
            }
        });
        try {
            LoopbackAdbShell.runShellOn("127.0.0.1", port, "echo hi");
            throw new AssertionError("OPEN refused (CLSE before OKAY) must fail");
        } catch (IOException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("adb_open_refused"),
                    "open refused reason, got: " + expected.getMessage());
        }
    }

    private static void testAdbShellHandshakeTimeoutSurfacesBusyReason() throws Exception {
        // Simulates single-threaded adbd occupied by an external adb session: TCP accepts,
        // CNXN is received, but adbd never replies.
        final CountDownLatch release = new CountDownLatch(1);
        final int port = startFakeAdbd(new FakeAdbdScript() {
            @Override
            public void run(InputStream in, OutputStream out) throws IOException {
                try {
                    LoopbackAdbShell.readFrame(new BufferedInputStream(in)); // CNXN
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) {
                }
            }
        });
        try {
            LoopbackAdbShell.runShellOn("127.0.0.1", port, "echo hi", 250);
            throw new AssertionError("silent adbd handshake must time out");
        } catch (IOException expected) {
            assertEquals(LoopbackAdbShell.REASON_ADB_UNREACHABLE + ":handshake_timeout",
                    expected.getMessage(), "handshake timeout diagnostic");
        } finally {
            release.countDown();
        }
    }

    // ================================================================== session parser / wire

    private static void testOtaUpgradeParsingAndUnknownTypeIgnored() throws Exception {
        final AtomicReference<String[]> captured = new AtomicReference<String[]>(null);
        final AtomicReference<Long> capturedVc = new AtomicReference<Long>(null);
        RecordingTransport tx = new RecordingTransport();
        NorthboundSession session = new NorthboundSession("dev-ota", "R1", "2.6.0", tx,
                new NorthboundSession.BaseListener() {
                    @Override
                    public void onOtaUpgradeRequested(String url, String sha256Hex, long versionCode) {
                        captured.set(new String[]{url, sha256Hex});
                        capturedVc.set(Long.valueOf(versionCode));
                    }
                });
        String sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        session.handleIncomingLine("{\"type\":\"ota_upgrade\",\"url\":\"http://127.0.0.1:8932/hm.apk\","
                + "\"sha256\":\"" + sha + "\",\"version_code\":455}");
        assertNotNull(captured.get(), "ota_upgrade must reach the listener");
        assertEquals("http://127.0.0.1:8932/hm.apk", captured.get()[0]);
        assertEquals(sha, captured.get()[1]);
        assertEquals(455L, capturedVc.get().longValue());

        // Missing version_code forwards -1 (manager validates and emits invalid_command).
        captured.set(null);
        session.handleIncomingLine("{\"type\":\"ota_upgrade\",\"url\":\"http://x/y.apk\",\"sha256\":\"" + sha + "\"}");
        assertEquals(-1L, capturedVc.get().longValue());

        // Unknown frame types are silently ignored: no listener call, no outbound frames.
        captured.set(null);
        int framesBefore = tx.sentFrames.size();
        session.handleIncomingLine("{\"type\":\"warp_drive\",\"payload\":1}");
        assertNull(captured.get(), "unknown type must NOT reach the OTA listener");
        assertEquals(framesBefore, tx.sentFrames.size(), "unknown type emits nothing");

        // Malformed JSON stays the session's documented IllegalArgumentException (GatewayService
        // catches it per line); the session itself does not swallow it.
        boolean threw = false;
        try {
            session.handleIncomingLine("not json at all?");
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        assertTrue(threw, "malformed JSON must throw IllegalArgumentException");
    }

    private static void testOtaProgressWireContractExact() throws Exception {
        RecordingTransport tx = new RecordingTransport();
        NorthboundSession session = new NorthboundSession("dev-ota", "R1", "2.6.0", tx,
                new NorthboundSession.BaseListener());

        // Downloading carries percent 0..100 and a null error.
        session.sendOtaProgress("downloading", Long.valueOf(42), null, Long.valueOf(454));
        Map<String, Object> f = tx.findLastByType("ota_progress");
        Set<String> keys = new HashSet<String>(f.keySet());
        Set<String> expected = new HashSet<String>(Arrays.asList(
                "type", "stage", "percent", "error", "version_code"));
        assertEquals(expected, keys, "exact wire key names");
        assertEquals("downloading", MiniJson.getString(f, "stage", ""));
        assertEquals(42L, MiniJson.getLong(f, "percent", -1));
        assertTrue(f.containsKey("error") && f.get("error") == null, "error explicit null");
        assertEquals(454L, MiniJson.getLong(f, "version_code", -1));
        String raw = tx.lastRaw;
        assertTrue(raw.startsWith("{\"type\":\"ota_progress\",\"stage\":\"downloading\",\"percent\":42,\"error\":null,\"version_code\":454}"),
                "exact serialization order + explicit nulls, got: " + raw);

        // Verifying / installing carry percent null; failed carries a machine reason.
        session.sendOtaProgress("verifying", null, null, Long.valueOf(454));
        f = tx.findLastByType("ota_progress");
        assertTrue(f.get("percent") == null, "verifying percent null");
        session.sendOtaProgress("installing", null, null, Long.valueOf(454));
        f = tx.findLastByType("ota_progress");
        assertTrue(f.get("percent") == null, "installing percent null");
        session.sendOtaProgress("failed", null, "sha_mismatch", Long.valueOf(454));
        f = tx.findLastByType("ota_progress");
        assertEquals("failed", MiniJson.getString(f, "stage", ""));
        assertEquals("sha_mismatch", MiniJson.getString(f, "error", ""));
        assertTrue(f.get("percent") == null, "failed percent null");

        // Unknown version (e.g. rejected command) is an explicit null.
        session.sendOtaProgress("failed", null, "invalid_command", null);
        raw = tx.lastRaw;
        assertTrue(raw.contains("\"version_code\":null"), "null version_code serialized");
    }

    private static void testOtaSelfInstallCapabilityAdvertisement() throws Exception {
        // Static helper: additive, mirrors gateway_vad.
        assertTrue(NorthboundSession.getDeviceCapabilities(false, false, true)
                .contains("ota_self_install"), "ota_self_install advertised");
        assertTrue(!NorthboundSession.getDeviceCapabilities(false, false, false)
                .contains("ota_self_install"), "ota_self_install off");
        assertTrue(!NorthboundSession.getDeviceCapabilities(false, false)
                .contains("ota_self_install"), "legacy 2-arg overload stays conservative");
        assertTrue(NorthboundSession.getDeviceCapabilities(true, true, true)
                .contains("gateway_vad"), "gateway_vad unaffected");

        // Instance: advertised on the Hello only after setOtaSelfInstallAdvertised(true).
        RecordingTransport tx = new RecordingTransport();
        NorthboundSession session = new NorthboundSession("dev-ota", "R1", "2.6.0", tx,
                new NorthboundSession.BaseListener());
        session.sendHello();
        Map<String, Object> dev = tx.findLastHelloDevice();
        List<Object> capsBefore = MiniJson.getArray(dev, "capabilities");
        assertTrue(!capsBefore.contains("ota_self_install"), "default hello omits the capability");
        String fpBefore = NorthboundSession.computeCapabilityFingerprint(session.getActiveCapabilities());

        session.setOtaSelfInstallAdvertised(true);
        tx.sentFrames.clear();
        session.sendHello();
        Map<String, Object> dev2 = tx.findLastHelloDevice();
        List<Object> capsAfter = MiniJson.getArray(dev2, "capabilities");
        assertTrue(capsAfter.contains("ota_self_install"), "hello advertises ota_self_install");
        String fpAfter = NorthboundSession.computeCapabilityFingerprint(session.getActiveCapabilities());
        assertTrue(!fpBefore.equals(fpAfter), "fingerprint must change with the capability set");
        // Fingerprint must hash exactly the advertised hello capability list.
        List<String> helloCaps = new ArrayList<String>();
        for (Object c : capsAfter) {
            helloCaps.add(String.valueOf(c));
        }
        assertEquals(fpAfter, NorthboundSession.computeCapabilityFingerprint(helloCaps),
                "fingerprint hashes the hello caps");
    }

    // ================================================================== downloader

    private static void testDownloaderFullDownloadCaseInsensitiveShaAndProgress() throws Exception {
        final byte[] content = deterministicBytes(2048, 1);
        final String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File dir = newTempDir();
        final List<Integer> percents = new ArrayList<Integer>();
        OtaDownloader.DownloadResult r = OtaDownloader.download(
                server.url("/hm.apk"), sha, dir, new OtaDownloader.ProgressCallback() {
                    @Override
                    public void onProgress(int percent) {
                        percents.add(Integer.valueOf(percent));
                    }
                });
        assertEquals(sha, r.sha256Hex);
        assertEquals(content.length, r.bytes);
        File apk = new File(dir, OtaStorage.APK_NAME);
        assertTrue(apk.isFile(), "update.apk materialized");
        assertTrue(Arrays.equals(content, readFile(apk)), "exact bytes");
        assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "part renamed");
        assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta deleted");
        // Monotonic non-decreasing, within 0..100, ends at 100.
        int last = -1;
        for (Integer p : percents) {
            assertTrue(p.intValue() >= last && p.intValue() >= 0 && p.intValue() <= 100, "monotonic 0..100");
            last = p.intValue();
        }
        assertEquals(100, percents.get(percents.size() - 1).intValue(), "final 100");
        // UPPERCASE expected sha must also verify (case-insensitive compare after lowering).
        OtaDownloader.DownloadResult r2 = OtaDownloader.download(
                server.url("/hm.apk"), sha.toUpperCase(Locale.US), dir, null);
        assertEquals(sha, r2.sha256Hex);
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderResumeFromPart() throws Exception {
        final byte[] content = deterministicBytes(64_000, 2);
        final String sha = sha256HexOf(content);
        final int cut = 25_000;
        final AtomicReference<String> seenRange = new AtomicReference<String>(null);
        FakeHttpServer server = new FakeHttpServer(content, true, false, cut);
        server.rangeHeaderObserver = new AtomicObserver(seenRange);
        File dir = newTempDir();
        // Seed a consistent .part + meta: exactly the first `cut` bytes already on disk.
        byte[] prefix = Arrays.copyOfRange(content, 0, cut);
        writeBytes(new File(dir, OtaStorage.PART_NAME), prefix);
        writeMeta(dir, server.url("/hm.apk"), sha, cut, content.length);
        OtaDownloader.DownloadResult r = OtaDownloader.download(
                server.url("/hm.apk"), sha, dir, null);
        assertEquals(sha, r.sha256Hex);
        assertEquals("bytes=" + cut + "-", seenRange.get(), "Range header keyed by meta");
        File apk = new File(dir, OtaStorage.APK_NAME);
        assertTrue(Arrays.equals(content, readFile(apk)), "resumed file equals full content");
        assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "part gone");
        assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta gone");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderCorruptPartRestartsFresh() throws Exception {
        final byte[] content = deterministicBytes(64_000, 3);
        final String sha = sha256HexOf(content);
        final int cut = 25_000;
        // CORRUPT: meta claims 50_000 bytes but the part holds 25_000.
        final AtomicReference<String> seenRange = new AtomicReference<String>(null);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        server.rangeHeaderObserver = new AtomicObserver(seenRange);
        File dir = newTempDir();
        byte[] prefix = Arrays.copyOfRange(content, 0, cut);
        writeBytes(new File(dir, OtaStorage.PART_NAME), prefix);
        writeMeta(dir, server.url("/hm.apk"), sha, 50_000, content.length);
        OtaDownloader.DownloadResult r = OtaDownloader.download(
                server.url("/hm.apk"), sha, dir, null);
        assertEquals(sha, r.sha256Hex);
        assertNull(seenRange.get(), "corrupt meta must restart WITHOUT a Range header");
        File apk = new File(dir, OtaStorage.APK_NAME);
        assertTrue(Arrays.equals(content, readFile(apk)), "clean restart content");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderServerIgnoresRange200Restart() throws Exception {
        final byte[] content = deterministicBytes(64_000, 4);
        final String sha = sha256HexOf(content);
        final int cut = 10_000;
        // Server ignores Range and answers a plain 200 with the FULL body.
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File dir = newTempDir();
        byte[] prefix = Arrays.copyOfRange(content, 0, cut);
        writeBytes(new File(dir, OtaStorage.PART_NAME), prefix);
        writeMeta(dir, server.url("/hm.apk"), sha, cut, content.length);
        OtaDownloader.DownloadResult r = OtaDownloader.download(
                server.url("/hm.apk"), sha, dir, null);
        assertEquals(sha, r.sha256Hex);
        File apk = new File(dir, OtaStorage.APK_NAME);
        assertTrue(Arrays.equals(content, readFile(apk)), "200 restart must not corrupt the file");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderShaMismatchDeletesFiles() throws Exception {
        final byte[] content = deterministicBytes(4096, 5);
        String realSha = sha256HexOf(content);
        String wrongSha = sha256HexOf(deterministicBytes(4096, 6));
        assertTrue(!realSha.equals(wrongSha), "test shas differ");
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File dir = newTempDir();
        try {
            OtaDownloader.download(server.url("/hm.apk"), wrongSha, dir, null);
            throw new AssertionError("sha mismatch must fail");
        } catch (OtaDownloader.FailureException fe) {
            assertEquals(OtaDownloader.REASON_SHA_MISMATCH, fe.reason);
        }
        assertTrue(!new File(dir, OtaStorage.APK_NAME).exists(), "no apk on mismatch");
        assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "part deleted on mismatch");
        assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta deleted on mismatch");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderOversizeCapImmediateFailure() throws Exception {
        // Announced total beyond the hard cap fails BEFORE the body is read (server only sends
        // a header; a huge body is never transferred).
        final byte[] content = deterministicBytes(1024, 7);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0) {
            @Override
            protected long announceTotalOverride() {
                return OtaDownloader.MAX_APK_BYTES + 1;
            }
        };
        File dir = newTempDir();
        try {
            OtaDownloader.download(server.url("/hm.apk"),
                    sha256HexOf(content), dir, null);
            throw new AssertionError("oversize must fail");
        } catch (OtaDownloader.FailureException fe) {
            assertEquals(OtaDownloader.REASON_SIZE_MISMATCH, fe.reason);
        }
        assertTrue(!new File(dir, OtaStorage.APK_NAME).exists(), "no apk");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderTruncatedBodyDeleted() throws Exception {
        // Server announces Content-Length = full but delivers full-100 bytes, then closes
        // cleanly: finalSize != total => size_mismatch => mandated delete-and-fail.
        final byte[] content = deterministicBytes(32_000, 8);
        final int deliver = content.length - 100;
        FakeHttpServer server = new FakeHttpServer(content, false, true, deliver);
        File dir = newTempDir();
        try {
            OtaDownloader.download(server.url("/hm.apk"), sha256HexOf(content), dir, null);
            throw new AssertionError("truncated body must fail");
        } catch (OtaDownloader.FailureException fe) {
            assertEquals(OtaDownloader.REASON_SIZE_MISMATCH, fe.reason);
        }
        assertTrue(!new File(dir, OtaStorage.APK_NAME).exists(), "no apk");
        assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "truncated part deleted");
        assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta deleted");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderTransportResetKeepsPart() throws Exception {
        // A real transport failure (TCP RST mid-body via SO_LINGER 0) must KEEP the .part +
        // sidecar so a retried ota_upgrade resumes, and fail with download_failed.
        final byte[] content = deterministicBytes(1 << 20, 9); // 1 MiB
        final int deliver = 16_384;
        FakeHttpServer server = new FakeHttpServer(content, false, false, deliver) {
            @Override
            protected boolean resetAfterPartialBody() {
                return true;
            }
        };
        File dir = newTempDir();
        try {
            OtaDownloader.download(server.url("/hm.apk"), sha256HexOf(content), dir, null);
            throw new AssertionError("reset mid-body must fail");
        } catch (OtaDownloader.FailureException fe) {
            assertEquals(OtaDownloader.REASON_DOWNLOAD_FAILED, fe.reason);
        }
        File part = new File(dir, OtaStorage.PART_NAME);
        File meta = new File(dir, OtaStorage.META_NAME);
        assertTrue(part.isFile(), "part retained for resume");
        assertTrue(meta.isFile(), "sidecar retained for resume");
        long partLen = part.length();
        assertTrue(partLen > 0 && partLen < content.length, "partial bytes on disk");
        Map<String, Object> metaMap = MiniJson.parseObject(
                new String(readFile(meta), StandardCharsets.UTF_8));
        assertEquals(partLen, MiniJson.getLong(metaMap, "bytes", -1),
                "meta bytes must match the part length");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderCancelHookKeepsPartMidStream() throws Exception {
        // N3: a service-destroy cancel must abort the in-flight download between reads, keep
        // the .part + sidecar (resume-friendly), and fail with download_failed.
        final byte[] content = deterministicBytes(1 << 20, 20); // 1 MiB
        final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger(0);
        OtaDownloader.CancelHook cancelAfterTwoReads = new OtaDownloader.CancelHook() {
            @Override
            public boolean cancelled() {
                return reads.incrementAndGet() > 2;
            }
        };
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File dir = newTempDir();
        try {
            OtaDownloader.download(server.url("/hm.apk"), sha256HexOf(content), dir, null,
                    cancelAfterTwoReads);
            throw new AssertionError("cancelled download must fail");
        } catch (OtaDownloader.FailureException fe) {
            assertEquals(OtaDownloader.REASON_DOWNLOAD_FAILED, fe.reason);
            assertTrue(String.valueOf(fe.getMessage()).contains("cancelled"),
                    "cancel surfaced as cancelled transport failure");
        }
        File part = new File(dir, OtaStorage.PART_NAME);
        File meta = new File(dir, OtaStorage.META_NAME);
        assertTrue(part.isFile(), "part retained on cancel");
        assertTrue(meta.isFile(), "sidecar retained on cancel");
        long partLen = part.length();
        assertTrue(partLen > 0 && partLen < content.length, "cancel hit mid-stream");
        Map<String, Object> metaMap = MiniJson.parseObject(
                new String(readFile(meta), StandardCharsets.UTF_8));
        assertEquals(partLen, MiniJson.getLong(metaMap, "bytes", -1),
                "sidecar bytes match the retained part");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderResumeAsteriskTotalTrustsSha() throws Exception {
        // N4: a 206 with an unknown Content-Range total ("bytes N-M/*") plus a PARTIAL
        // Content-Length must not misclassify a complete download as size_mismatch — the
        // streaming SHA-256 verdict decides.
        final byte[] content = deterministicBytes(64_000, 21);
        final String sha = sha256HexOf(content);
        final int cut = 25_000;
        FakeHttpServer server = new FakeHttpServer(content, true, false, cut) {
            @Override
            protected boolean asteriskTotal() {
                return true;
            }
        };
        File dir = newTempDir();
        byte[] prefix = Arrays.copyOfRange(content, 0, cut);
        writeBytes(new File(dir, OtaStorage.PART_NAME), prefix);
        writeMeta(dir, server.url("/hm.apk"), sha, cut, content.length);
        OtaDownloader.DownloadResult r = OtaDownloader.download(
                server.url("/hm.apk"), sha, dir, null);
        assertEquals(sha, r.sha256Hex, "sha verdict must win over the partial header total");
        File apk = new File(dir, OtaStorage.APK_NAME);
        assertTrue(Arrays.equals(content, readFile(apk)), "asterisk-total resume yields full file");
        assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "part gone");
        assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta gone");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderResumeWithFreshUrlSameSha() throws Exception {
        // N8 (续传契约): Core re-applies a retry with the same sha256 but a FRESH one-time
        // URL — resume must engage on the sha256 match alone.
        final byte[] content = deterministicBytes(64_000, 22);
        final String sha = sha256HexOf(content);
        final int cut = 25_000;
        final AtomicReference<String> seenRange = new AtomicReference<String>(null);
        FakeHttpServer server = new FakeHttpServer(content, true, false, cut);
        server.rangeHeaderObserver = new AtomicObserver(seenRange);
        File dir = newTempDir();
        byte[] prefix = Arrays.copyOfRange(content, 0, cut);
        writeBytes(new File(dir, OtaStorage.PART_NAME), prefix);
        // Sidecar records the ORIGINAL url; the retry presents a freshly issued one.
        writeMeta(dir, "http://127.0.0.1:1/old-one-time-token/hm.apk", sha, cut, content.length);
        OtaDownloader.DownloadResult r = OtaDownloader.download(
                server.url("/new-one-time-token/hm.apk"), sha, dir, null);
        assertEquals("bytes=" + cut + "-", seenRange.get(), "resume keyed by sha256, not url");
        assertEquals(sha, r.sha256Hex);
        File apk = new File(dir, OtaStorage.APK_NAME);
        assertTrue(Arrays.equals(content, readFile(apk)), "fresh-URL resume yields full file");
        server.close();
        deleteRecursively(dir);
    }

    private static void testDownloaderSameUrlDifferentShaRestartsClean() throws Exception {
        // N8 (identity check): the same URL with a DIFFERENT sha256 must NOT resume — content
        // identity is the sidecar key; a clean restart serves the new content.
        final byte[] oldContent = deterministicBytes(64_000, 23);
        final byte[] newContent = deterministicBytes(64_000, 24);
        final String newSha = sha256HexOf(newContent);
        final int cut = 25_000;
        final AtomicReference<String> seenRange = new AtomicReference<String>(null);
        FakeHttpServer server = new FakeHttpServer(newContent, false, false, 0);
        server.rangeHeaderObserver = new AtomicObserver(seenRange);
        File dir = newTempDir();
        byte[] prefix = Arrays.copyOfRange(oldContent, 0, cut);
        writeBytes(new File(dir, OtaStorage.PART_NAME), prefix);
        writeMeta(dir, server.url("/hm.apk"), sha256HexOf(oldContent), cut, oldContent.length);
        OtaDownloader.DownloadResult r = OtaDownloader.download(
                server.url("/hm.apk"), newSha, dir, null);
        assertNull(seenRange.get(), "different sha256 must NOT send a Range header");
        assertEquals(newSha, r.sha256Hex);
        File apk = new File(dir, OtaStorage.APK_NAME);
        assertTrue(Arrays.equals(newContent, readFile(apk)), "clean restart delivers new content");
        server.close();
        deleteRecursively(dir);
    }

    private static void testStagedApkWorldReadableAfterDownload() throws Exception {
        // Issue #52 (field-proven in the .21 acceptance run): the staged apk is written by the
        // app uid under a restrictive umask (0600 on the device); pm's parse runs as the system
        // uid and was DAC-refused (INSTALL_FAILED_INVALID_APK) until the identical file was
        // chmod'd 644. The staged artifact must therefore be world-readable after download —
        // on whichever root the probe picked (external-cache OR /data/local/tmp fallback; the
        // helper applies to the actual file, both roots covered by the same code path).
        if (!POSIX_SUPPORTED) {
            return; // permission model unsupported on this CI filesystem; skip quietly
        }
        final byte[] content = deterministicBytes(4096, 30);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File dir = newTempDir();
        OtaDownloader.DownloadResult r = OtaDownloader.download(
                server.url("/hm.apk"), sha256HexOf(content), dir, null);
        File apk = new File(dir, OtaStorage.APK_NAME);
        assertEquals(sha256HexOf(content), r.sha256Hex);

        Set<PosixFilePermission> perms = Files.getPosixFilePermissions(apk.toPath());
        assertTrue(perms.contains(PosixFilePermission.OTHERS_READ),
                "staged apk must be OTHERS-readable after download (pm reads as system uid)");
        assertTrue(perms.contains(PosixFilePermission.GROUP_READ),
                "staged apk should be GROUP-readable too");
        assertTrue(perms.contains(PosixFilePermission.OWNER_READ), "owner-read intact");

        // Deterministic absent->present control (umask-independent): strip every read bit,
        // confirm OTHERS_READ is gone, then the helper must restore it. This is the
        // "0600 before" side of the field failure, reproducible on any umask.
        File control = writeBytes(new File(dir, "control.bin"), content);
        assertTrue(control.setReadable(false, false), "control stripped");
        Set<PosixFilePermission> stripped = Files.getPosixFilePermissions(control.toPath());
        assertTrue(!stripped.contains(PosixFilePermission.OTHERS_READ), "control pre-state");
        assertTrue(OtaStorage.makeWorldReadable(control), "helper applied");
        assertTrue(Files.getPosixFilePermissions(control.toPath())
                .contains(PosixFilePermission.OTHERS_READ), "helper restored world-read");

        // Dir traverse: an app-created root must stay reachable for the system-uid pm.
        File nested = new File(dir, "nested-root");
        assertTrue(nested.mkdirs(), "nested dir created");
        nested.setReadable(false, false);
        nested.setExecutable(false, false);
        if (!Files.getPosixFilePermissions(nested.toPath())
                .contains(PosixFilePermission.OTHERS_EXECUTE)) {
            // Strip took effect: the helper must restore reachability.
            assertTrue(OtaStorage.makeDirTraversable(nested), "dir traverse helper applied");
            Set<PosixFilePermission> dirPerms = Files.getPosixFilePermissions(nested.toPath());
            assertTrue(dirPerms.contains(PosixFilePermission.OTHERS_EXECUTE), "dir OTHERS-execute");
            assertTrue(dirPerms.contains(PosixFilePermission.OTHERS_READ), "dir OTHERS-read");
        }
        server.close();
        deleteRecursively(dir);
    }

    // ================================================================== storage sweep

    private static void testStorageSweepTargetsAndPreserves() throws Exception {
        File primary = newTempDir();
        File fallback = newTempDir();
        seedStaleArtifacts(primary);
        seedStaleArtifacts(fallback);

        int deleted = OtaStorage.sweep(primary, fallback);
        // 8 targets per root: 2 apk + 1 part + 1 meta + pm.out + pm.rc + provisioning residue
        // hm-core.apk.rc + generic .out residue (marker unseeded).
        assertEquals(16, deleted, "16 stale files across both roots");
        assertTrue(new File(primary, "keep.txt").isFile(), "unrelated file preserved");
        assertTrue(new File(fallback, "keep.txt").isFile(), "unrelated file preserved");
        File sub = new File(primary, "nested");
        assertTrue(sub.isDirectory() && sub.listFiles().length == 1, "sweep is non-recursive");
        assertTrue(new File(sub, "nested.apk").isFile(), "nested apk preserved (non-recursive)");

        assertTrue(OtaStorage.isSweepTarget("update.apk"), "apk target");
        assertTrue(OtaStorage.isSweepTarget("other.APK"), "case-insensitive apk");
        assertTrue(OtaStorage.isSweepTarget("update.apk.part"), "part target");
        assertTrue(OtaStorage.isSweepTarget("update.apk.part.meta"), "meta target");
        assertTrue(OtaStorage.isSweepTarget("pm.out"), "pm.out target");
        assertTrue(OtaStorage.isSweepTarget("pm.rc"), "pm.rc target");
        assertTrue(OtaStorage.isSweepTarget("hm-core.apk.rc"), "provisioning .rc residue (N2)");
        assertTrue(OtaStorage.isSweepTarget("hm-core.apk.out"), "provisioning .out residue");
        assertTrue(OtaStorage.isSweepTarget(OtaStorage.MARKER_NAME), "marker target");
        assertTrue(!OtaStorage.isSweepTarget("keep.txt"), "unrelated kept");
        assertTrue(!OtaStorage.isSweepTarget("report.txt"), "non-target .txt kept");

        assertTrue(OtaStorage.isWritableDir(newTempDir()), "temp dir probe passes");
        File uncreatable = new File("/proc/hm-ota-certainly-not-writable");
        assertTrue(!OtaStorage.isWritableDir(uncreatable), "unwritable probe fails");
        // Environment-independent resolution via the injected candidate table: an unusable
        // stage candidate lets the external cache win.
        File blockedCandidate = new File(writeBytes(new File(primary, "not-a-dir"), new byte[]{1}),
                "hm-ota");
        File resolved = OtaStorage.resolveDownloadRootInOrder(blockedCandidate, primary);
        assertEquals(new File(primary, OtaStorage.OTA_DIR_NAME).getCanonicalPath(),
                resolved.getCanonicalPath(), "unusable stage candidate falls through to cache");
        File resolvedNull = OtaStorage.resolveDownloadRootInOrder(blockedCandidate, null);
        assertEquals(blockedCandidate.getPath(), resolvedNull.getPath(),
                "best effort with no external cache returns the (unusable) candidate path");
        deleteRecursively(primary);
        deleteRecursively(fallback);
    }

    private static void testStageRootProbeOrderTable() throws Exception {
        // BLOCKER A (issue #52): the shell-reachable /data/local/tmp/hm-ota candidate is
        // TOP priority. Field recon: internal cache is 0700 app-private (setReadable would be
        // unreachable for pm), /data/local/tmp is 0771 (app cannot create), and the external
        // cache dir does not exist on stock R1 — so when the stage root IS usable (pre-created
        // 0777 by the provisioning tool) it must WIN over the external cache, and when it is
        // unusable the probe must fall through fail-soft.
        File externalCache = newTempDir();

        // Row 1: usable (pre-created) stage candidate beats the external cache.
        File usableStage = newTempDir();
        assertEquals(usableStage.getCanonicalPath(),
                OtaStorage.resolveDownloadRootInOrder(usableStage, externalCache).getCanonicalPath(),
                "usable /data/local/tmp/hm-ota wins over external cache");

        // Row 2: unusable candidate (creation impossible: parent is a FILE) falls through.
        File blocked = new File(writeBytes(new File(externalCache, "blocker"), new byte[]{1}),
                "hm-ota");
        assertTrue(!OtaStorage.isWritableDir(blocked), "blocked candidate probe fails");
        assertEquals(new File(externalCache, OtaStorage.OTA_DIR_NAME).getCanonicalPath(),
                OtaStorage.resolveDownloadRootInOrder(blocked, externalCache).getCanonicalPath(),
                "unusable stage candidate falls through to external cache");

        // Row 3: non-existent but creatable candidate is created and chosen (try-create).
        File creatable = new File(externalCache.getParentFile(), "creatable-hm-ota");
        deleteRecursively(creatable);
        File chosen = OtaStorage.resolveDownloadRootInOrder(creatable, externalCache);
        assertEquals(creatable.getCanonicalPath(), chosen.getCanonicalPath(),
                "creatable stage candidate is created and chosen");
        assertTrue(chosen.isDirectory(), "try-create materialized the stage root");
        deleteRecursively(creatable);

        // Row 4: nothing usable anywhere -> best-effort returns the candidate path (downloads
        // then fail loudly with download_failed instead of picking an unknown path).
        assertEquals(blocked.getPath(),
                OtaStorage.resolveDownloadRootInOrder(blocked, null).getPath(),
                "best effort candidate returned when nothing is usable");

        // Real-path sanity (environment-conditional): the production entry point resolves the
        // REAL /data/local/tmp/hm-ota exactly when it is usable on this machine (on a stock R1
        // with the provisioning tool having created it, that is the operative path; the
        // external cache dir does not exist there at all).
        File realResolved = OtaStorage.resolveDownloadRoot(externalCache);
        if (OtaStorage.isWritableDir(new File(OtaStorage.STAGE_ROOT_PATH))) {
            assertEquals(OtaStorage.STAGE_ROOT_PATH, realResolved.getPath(),
                    "usable real stage root must be chosen by the production probe");
        } else {
            assertEquals(new File(externalCache, OtaStorage.OTA_DIR_NAME).getCanonicalPath(),
                    realResolved.getCanonicalPath(),
                    "unusable real stage root falls through to the external cache");
        }
        deleteRecursively(externalCache);
    }

    private static void seedStaleArtifacts(File root) throws IOException {
        writeBytes(new File(root, OtaStorage.APK_NAME), new byte[]{1});
        writeBytes(new File(root, "old-release.apk"), new byte[]{2});
        writeBytes(new File(root, OtaStorage.PART_NAME), new byte[]{3});
        writeBytes(new File(root, OtaStorage.META_NAME), "{}".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(root, OtaStorage.PM_OUT_NAME), "Success".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(root, OtaStorage.PM_RC_NAME), "0".getBytes(StandardCharsets.UTF_8));
        // Provisioning-tool residue (audit note N2): a leftover rc from a shell-side install.
        writeBytes(new File(root, "hm-core.apk.rc"), "0".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(root, "hm-core.apk.out"), "Success".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(root, "keep.txt"), "keep".getBytes(StandardCharsets.UTF_8));
        File nested = new File(root, "nested");
        nested.mkdirs();
        writeBytes(new File(nested, "nested.apk"), new byte[]{4});
    }

    // ================================================================== poll parser + template

    private static void testPollOutputParserUnit() {
        // Strict P0-1 contract: both RC=0 AND Success (without Failure) required for success.
        assertNull(OtaUpgradeManager.parsePollOutput("RC=0\nOUT_BEGIN\n"),
                "RC=0 without Success is inconclusive");
        assertNull(OtaUpgradeManager.parsePollOutput("RC=\nOUT_BEGIN\nSuccess\n"),
                "Success without RC=0 is inconclusive");
        OtaUpgradeManager.InstallResult r = OtaUpgradeManager.parsePollOutput("RC=0\nOUT_BEGIN\nSuccess\n");
        assertNotNull(r);
        assertTrue(r.success, "RC=0 + Success is success");
        // P0-1 critical regression: Android 5.1 pm prints Failure [...] while exiting 0 (RC=0).
        // failureKnown MUST take precedence over RC=0!
        r = OtaUpgradeManager.parsePollOutput(
                "RC=0\nOUT_BEGIN\nFailure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n");
        assertNotNull(r);
        assertTrue(!r.success, "RC=0 + Failure must be failure, never success");
        assertEquals("install_failed_update_incompatible", r.reason);
        // Nothing yet -> inconclusive (keep polling).
        assertNull(OtaUpgradeManager.parsePollOutput("RC=\nOUT_BEGIN\n"));
        assertNull(OtaUpgradeManager.parsePollOutput(""));
        assertNull(OtaUpgradeManager.parsePollOutput(null));
        // rc != 0 -> failure with sanitized pm reason.
        r = OtaUpgradeManager.parsePollOutput("RC=1\nOUT_BEGIN\nFailure [INSTALL_PARSE_FAILED_NO_CERTIFICATES]\n");
        assertNotNull(r);
        assertTrue(!r.success, "rc 1 is failure");
        assertEquals("install_parse_failed_no_certificates", r.reason);
        // Failure text with empty rc file -> failure with the extracted reason.
        r = OtaUpgradeManager.parsePollOutput("RC=\nOUT_BEGIN\nFailure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n");
        assertNotNull(r);
        assertTrue(!r.success, "Failure text is failure");
        assertEquals("install_failed_update_incompatible", r.reason);
        // Weird characters sanitized to shell-safe reason tokens.
        r = OtaUpgradeManager.parsePollOutput("RC=7\nOUT_BEGIN\nFailure [some thing, bad!@#]\n");
        assertEquals("some_thing__bad___", r.reason);
        // rc non-zero without a parsable Failure line -> rc_N reason.
        r = OtaUpgradeManager.parsePollOutput("RC=255\nOUT_BEGIN\n");
        assertEquals("rc_255", r.reason);
    }

    private static void testInstallCommandTemplateExactness() {
        // The owner-mandated dispatch shape, character for character (HUP trap, detached
        // subshell, all streams off the adb session, rc captured to pm.rc).
        String expected = "trap '' HUP; ( CLASSPATH=/system/framework/pm.jar app_process"
                + " /system/bin com.android.commands.pm.Pm install -r <apk_path>"
                + " > <resultdir>/pm.out 2>&1; echo $? > <resultdir>/pm.rc )"
                + " </dev/null >/dev/null 2>&1 &";
        assertEquals(expected, OtaUpgradeManager.PM_INSTALL_COMMAND_TEMPLATE);
        assertTrue(OtaUpgradeManager.PM_INSTALL_COMMAND_TEMPLATE.contains("-r <apk_path>"),
                "install -r with a substituted path slot");
        String filled = OtaUpgradeManager.PM_INSTALL_COMMAND_TEMPLATE
                .replace("<apk_path>", "/data/local/tmp/hm-ota/update.apk")
                .replace("<resultdir>", "/data/local/tmp/hm-ota");
        assertTrue(!filled.contains("<apk_path>") && !filled.contains("<resultdir>"),
                "no placeholder remains after substitution");
        assertTrue(filled.contains("install -r /data/local/tmp/hm-ota/update.apk"),
                "apk path lands after install -r");
        assertTrue(OtaUpgradeManager.POLL_COMMAND_TEMPLATE.contains("cat <resultdir>/pm.rc"),
                "poll reads pm.rc");
        assertTrue(OtaUpgradeManager.POLL_COMMAND_TEMPLATE.contains("cat <resultdir>/pm.out"),
                "poll reads pm.out");
        // The poll parser and shell-safety guard live up to their contracts.
        assertTrue(OtaUpgradeManager.isShellSafePath("/data/local/tmp/hm-ota/update.apk"),
                "normal path safe");
        assertTrue(!OtaUpgradeManager.isShellSafePath("/tmp/x y/apk"), "space unsafe");
        assertTrue(!OtaUpgradeManager.isShellSafePath("/tmp/x;rm -rf /"), "metachar unsafe");
        assertTrue(!OtaUpgradeManager.isShellSafePath(""), "empty unsafe");
    }

    // ================================================================== manager state machine

    private static void testManagerInvalidCommandRejected() throws Exception {
        File root = newTempDir();
        File fallback = newTempDir();
        FakeShell shell = new FakeShell(null, "");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);

        String sha = sha256HexOf(new byte[]{1, 2, 3});
        mgr.onCommand("ftp://not-http/x.apk", sha, 455L);
        mgr.onCommand("http://127.0.0.1:1/x.apk", "shortsha", 455L);
        mgr.onCommand("http://127.0.0.1:1/x.apk", sha, -1L);
        sink.awaitStage("failed", AWAIT_TIMEOUT_MS, 3);
        assertEquals(3, sink.countStageError("failed", "invalid_command"),
                "three invalid commands rejected");
        assertEquals(0, shell.commands.size(), "no adb dispatch for invalid commands");
        assertTrue(!OtaStorage.markerFile(root).exists(), "no marker for invalid commands");
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerShaMismatchEmitsAndSweeps() throws Exception {
        final byte[] content = deterministicBytes(4096, 10);
        String realSha = sha256HexOf(content);
        String wrongSha = sha256HexOf(deterministicBytes(4096, 11));
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        FakeShell shell = new FakeShell(null, "");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onCommand(server.url("/hm.apk"), wrongSha, 456L);

        sink.awaitStageError("failed", "sha_mismatch", AWAIT_TIMEOUT_MS);
        // Honest event sequence: the streaming digest catches the mismatch at the END of the
        // download, so the flow goes downloading (with percent) -> failed(sha_mismatch). The
        // verifying stage only runs for a download that PASSES its own digest; percent is
        // never emitted outside downloading.
        List<Object[]> all = sink.snapshot();
        assertEquals("downloading", all.get(0)[0], "first event downloading");
        assertEquals("downloading", all.get(all.size() - 2)[0], "last pre-failure event downloading");
        assertEquals("failed", all.get(all.size() - 1)[0], "terminal failed event");
        for (Object[] e : all) {
            assertEquals(456L, ((Long) e[3]).longValue(), "version_code echoed on every event");
            if (!"downloading".equals(e[0])) {
                assertNull(e[1], "percent only during downloading");
            }
        }
        // Mandated: the sha_mismatch path deletes the files (both roots clean, marker absent).
        assertTrue(!new File(root, OtaStorage.APK_NAME).exists(), "apk deleted");
        assertTrue(!new File(root, OtaStorage.PART_NAME).exists(), "part deleted");
        assertTrue(!new File(root, OtaStorage.META_NAME).exists(), "meta deleted");
        assertTrue(!OtaStorage.markerFile(root).exists(), "no marker");
        assertEquals(0, shell.commands.size(), "never dispatches pm for a bad package");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerSuccessPathExactDispatchPollAndSweep() throws Exception {
        final byte[] content = deterministicBytes(2048, 12);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        // First call (dispatch) succeeds silently; poll commands see rc=0 on the first round.
        // The wrapper snapshots the staged apk's POSIX perms AT DISPATCH TIME to prove the
        // issue-#52 DAC gate (world-readable) held at the exact moment pm would read it.
        final FakeShell shell = new FakeShell(null, "RC=0\nOUT_BEGIN\nSuccess\n");
        final AtomicReference<Set<PosixFilePermission>> permsAtDispatch =
                new AtomicReference<Set<PosixFilePermission>>(null);
        OtaUpgradeManager.ShellRunner snapshotShell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public String runShell(String command) throws IOException {
                if (!FakeShell.isPoll(command) && POSIX_SUPPORTED) {
                    File staged = new File(root, OtaStorage.APK_NAME);
                    if (staged.isFile()) {
                        permsAtDispatch.set(Files.getPosixFilePermissions(staged.toPath()));
                    }
                }
                return shell.runShell(command);
            }
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, snapshotShell);
        mgr.onCommand(server.url("/hm.apk"), sha, 457L);

        // Success path emits NO terminal event and NO failed event (device kills the app).
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return shell.commands.size() >= 2; // dispatch + at least one poll round
            }
        }, "dispatch + poll executed");
        assertEquals(0, sink.countStage("failed"), "success path never emits failed");

        if (POSIX_SUPPORTED) {
            assertNotNull(permsAtDispatch.get(), "dispatch-time perms captured");
            assertTrue(permsAtDispatch.get().contains(PosixFilePermission.OTHERS_READ),
                    "staged apk world-readable AT DISPATCH (issue #52 DAC gate)");
        }

        String dispatch = shell.commands.get(0);
        String resultDir = OtaStorage.isResultDirUsable(new File(OtaStorage.STAGE_ROOT_PATH))
                ? OtaStorage.STAGE_ROOT_PATH
                : root.getAbsolutePath();
        String expectedDispatch = OtaUpgradeManager.PM_INSTALL_COMMAND_TEMPLATE
                .replace("<apk_path>", new File(root, OtaStorage.APK_NAME).getAbsolutePath())
                .replace("<resultdir>", resultDir);
        assertEquals(expectedDispatch, dispatch, "EXACT mandated dispatch shape");
        assertTrue(dispatch.contains("install -r " + new File(root, OtaStorage.APK_NAME).getAbsolutePath()),
                "apk path substituted");
        String poll = shell.commands.get(1);
        assertTrue(poll.contains("cat " + resultDir + "/pm.rc"), "poll reads the resultdir pm.rc");

        assertTrue(!OtaStorage.markerFile(root).exists(), "marker cleared on success");
        assertTrue(!new File(root, OtaStorage.APK_NAME).exists(), "best-effort sweep on success");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerInstallFailureReasonSanitized() throws Exception {
        final byte[] content = deterministicBytes(2048, 13);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        FakeShell shell = new FakeShell(null,
                "RC=\nOUT_BEGIN\nFailure [INSTALL_PARSE_FAILED_NO_CERTIFICATES]\n");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onCommand(server.url("/hm.apk"), sha, 458L);
        sink.awaitStageError("failed", "install_failed:install_parse_failed_no_certificates",
                AWAIT_TIMEOUT_MS);
        assertEquals("installing", sink.stageAt(sink.events.size() - 2), "installing precedes failed");
        assertTrue(!OtaStorage.markerFile(root).exists(), "marker cleared on failure");
        assertTrue(!new File(root, OtaStorage.APK_NAME).exists(), "apk swept on failure");
        assertEquals(0, OtaStorage.sweep(root, fallback), "post-install sweep leaves nothing");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerAdbUnreachable() throws Exception {
        final byte[] content = deterministicBytes(2048, 14);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        FakeShell shell = new FakeShell("adb_unreachable:connection_refused", "");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onCommand(server.url("/hm.apk"), sha, 459L);
        sink.awaitStageError("failed", OtaUpgradeManager.REASON_ADB_UNREACHABLE, AWAIT_TIMEOUT_MS);
        assertTrue(!OtaStorage.markerFile(root).exists(), "marker removed when adbd refuses");
        assertTrue(!new File(root, OtaStorage.APK_NAME).exists(), "apk swept");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerCancelOnDestroyStopsPollingQuietly() throws Exception {
        // N3: cancel() (GatewayService.onDestroy) must stop the poll loop promptly and emit NO
        // events — neither failed(timeout) nor anything else. The marker is left for the next
        // service start's mandated startup resolution.
        final byte[] content = deterministicBytes(2048, 25);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        FakeShell shell = new FakeShell(null, "RC=\nOUT_BEGIN\n"); // inconclusive forever
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onCommand(server.url("/hm.apk"), sha, 462L);
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return countPolls(shell) >= 2; // polling loop running
            }
        }, "poll loop started");
        mgr.cancel();
        assertTrue(mgr.isCancelled(), "cancel flag observable");
        Thread.sleep(250); // ~25 poll rounds would run at the 10 ms test interval
        int frozen = countPolls(shell);
        Thread.sleep(250);
        assertEquals(frozen, countPolls(shell), "polls stop after cancel-on-destroy");
        assertEquals(0, sink.countStage("failed"), "cancel emits NO events (quiet stop)");
        // Calling onCommand after cancel() (worker.shutdownNow()) must be a quiet no-op, not throw RejectedExecutionException
        mgr.onCommand(server.url("/hm.apk"), sha, 463L);
        assertEquals(0, sink.countStage("failed"), "post-cancel onCommand does not emit failed or throw");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static int countPolls(FakeShell shell) {
        int n = 0;
        for (String c : shell.commands) {
            if (FakeShell.isPoll(c)) {
                n++;
            }
        }
        return n;
    }

    private static void testManagerBusyRejectionWhileInstallInFlight() throws Exception {
        final byte[] content = deterministicBytes(2048, 15);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        final CountDownLatch dispatchGate = new CountDownLatch(1);
        FakeShell shell = new FakeShell.Gated(dispatchGate, "RC=1\nOUT_BEGIN\nFailure [INSTALL_FAILED_DUPLICATE_PACKAGE]\n");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);

        mgr.onCommand(server.url("/hm.apk"), sha, 460L);       // OTA A: reaches install, blocks
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        assertTrue(OtaStorage.markerFile(root).exists(), "marker IS the in-flight signal");

        // OTA B while A is in flight: rejected with busy, echoing B's version_code.
        mgr.onCommand(server.url("/hm.apk"), sha, 461L);
        sink.awaitStageError("failed", OtaUpgradeManager.REASON_BUSY, AWAIT_TIMEOUT_MS);
        Object[] busy = sink.lastOfStage("failed");
        assertEquals("busy", busy[2], "busy reason");
        assertEquals(461L, ((Long) busy[3]).longValue(), "busy event echoes the REJECTED command");
        assertTrue(OtaStorage.markerFile(root).exists(), "marker still present while in flight");

        // Release A: poll reports pm failure; A concludes with install_failed:<reason>.
        dispatchGate.countDown();
        sink.awaitStageError("failed", "install_failed:install_failed_duplicate_package",
                AWAIT_TIMEOUT_MS);
        Object[] failedA = sink.lastOfStage("failed");
        assertEquals(460L, ((Long) failedA[3]).longValue(), "failure echoes A's version_code");
        assertTrue(!OtaStorage.markerFile(root).exists(), "marker cleared when A concludes");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testMarkerInFlightPersistenceAcrossProcessRestart() throws Exception {
        File root = newTempDir();
        File fallback = newTempDir();
        String sha = sha256HexOf(deterministicBytes(64, 16));

        // Simulate a previous process that dispatched an install and died: marker present,
        // no pm.rc yet.
        Map<String, Object> marker = new LinkedHashMap<String, Object>();
        marker.put("url", "http://127.0.0.1:1/x.apk");
        marker.put("sha256", sha);
        marker.put("version_code", Long.valueOf(450L));
        marker.put("apk_path", new File(root, OtaStorage.APK_NAME).getAbsolutePath());
        marker.put("result_dir", root.getAbsolutePath());
        marker.put("dispatched_at_ms", Long.valueOf(System.currentTimeMillis()));
        OtaStorage.writeMarker(root, marker);

        // A NEW manager instance (fresh process) must refuse a new OTA while the marker exists.
        FakeShell shell = new FakeShell(null, "");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onCommand("http://127.0.0.1:1/x.apk", sha, 451L);
        sink.awaitStageError("failed", OtaUpgradeManager.REASON_BUSY, AWAIT_TIMEOUT_MS);
        assertEquals(1, sink.events.size(), "busy rejection emits ONLY the failed event");
        assertEquals(0, shell.commands.size(), "never dispatches pm over a live marker");

        // Startup resolution: poll concludes with a pm failure -> marker cleared + failed event.
        shell.pollResponse = "RC=\nOUT_BEGIN\nFailure [INSTALL_FAILED_DUPLICATE_PACKAGE]\n";
        mgr.onServiceStarted();
        sink.awaitStageError("failed", "install_failed:install_failed_duplicate_package",
                AWAIT_TIMEOUT_MS);
        Object[] startupFail = sink.lastOfStage("failed");
        assertEquals(450L, ((Long) startupFail[3]).longValue(), "resolution echoes the marker's vc");
        assertTrue(!OtaStorage.markerFile(root).exists(), "marker cleared after resolution");

        // With the marker gone the next command is accepted (downloading starts).
        mgr.onCommand("http://127.0.0.1:1/x.apk", sha, 452L);
        sink.awaitStage("downloading", AWAIT_TIMEOUT_MS, 1);
        assertEquals(0, countDispatch(shell), "no dispatch for a refused download URL");
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static int countDispatch(FakeShell shell) {
        int n = 0;
        for (String c : shell.commands) {
            if (!FakeShell.isPoll(c)) {
                n++;
            }
        }
        return n;
    }

    private static void testStartupResolutionConclusiveFailureEmits() throws Exception {
        File root = newTempDir();
        File fallback = newTempDir();
        seedStaleArtifacts(root); // startup sweep also cleans provisioning leftovers
        Map<String, Object> marker = new LinkedHashMap<String, Object>();
        marker.put("url", "http://127.0.0.1:1/x.apk");
        marker.put("sha256", sha256HexOf(new byte[]{9}));
        marker.put("version_code", Long.valueOf(449L));
        marker.put("apk_path", new File(root, OtaStorage.APK_NAME).getAbsolutePath());
        marker.put("result_dir", root.getAbsolutePath());
        marker.put("dispatched_at_ms", Long.valueOf(1L));
        OtaStorage.writeMarker(root, marker);

        FakeShell shell = new FakeShell(null, "RC=1\nOUT_BEGIN\nFailure [INSTALL_FAILED_INVALID_URI]\n");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onServiceStarted();
        sink.awaitStageError("failed", "install_failed:install_failed_invalid_uri", AWAIT_TIMEOUT_MS);
        assertTrue(!OtaStorage.markerFile(root).exists(), "marker cleared");
        assertEquals(0, OtaStorage.sweep(root, fallback), "startup sweep cleaned both roots");
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testStartupResolutionSuccessQuietAndSweep() throws Exception {
        File root = newTempDir();
        File fallback = newTempDir();
        Map<String, Object> marker = new LinkedHashMap<String, Object>();
        marker.put("url", "http://127.0.0.1:1/x.apk");
        marker.put("sha256", sha256HexOf(new byte[]{8}));
        marker.put("version_code", Long.valueOf(448L));
        marker.put("apk_path", new File(root, OtaStorage.APK_NAME).getAbsolutePath());
        marker.put("result_dir", root.getAbsolutePath());
        marker.put("dispatched_at_ms", Long.valueOf(1L));
        OtaStorage.writeMarker(root, marker);
        writeBytes(new File(root, OtaStorage.APK_NAME), new byte[]{7});
        writeBytes(new File(root, OtaStorage.PM_OUT_NAME), "Success".getBytes(StandardCharsets.UTF_8));

        FakeShell shell = new FakeShell(null, "RC=0\nOUT_BEGIN\nSuccess\n");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onServiceStarted();
        // Success at startup is QUIET: Core derives done from the version_code readback.
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return !new File(root, OtaStorage.APK_NAME).exists();
            }
        }, "swept after conclusive success");
        assertEquals(0, sink.events.size(), "startup success emits no events");
        assertTrue(!OtaStorage.markerFile(root).exists(), "marker cleared after conclusive success");
        assertTrue(!new File(root, OtaStorage.PM_OUT_NAME).exists(), "pm.out swept");
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testStartupResolutionInconclusiveClearsMarker() throws Exception {
        File root = newTempDir();
        File fallback = newTempDir();
        Map<String, Object> marker = new LinkedHashMap<String, Object>();
        marker.put("url", "http://127.0.0.1:1/x.apk");
        marker.put("sha256", sha256HexOf(new byte[]{5}));
        marker.put("version_code", Long.valueOf(447L));
        marker.put("apk_path", new File(root, OtaStorage.APK_NAME).getAbsolutePath());
        marker.put("result_dir", root.getAbsolutePath());
        marker.put("dispatched_at_ms", Long.valueOf(1L));
        OtaStorage.writeMarker(root, marker);

        // Inconclusive polls the whole (short) startup window: the staged apk is already gone
        // per the mandated sweep, so the previous install is untrackable -> marker cleared.
        FakeShell shell = new FakeShell(null, "RC=\nOUT_BEGIN\n");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onServiceStarted();
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return !OtaStorage.markerFile(root).exists();
            }
        }, "inconclusive marker cleared at startup");
        assertEquals(0, sink.events.size(), "inconclusive startup emits no events");
        // OTA capability must be open again afterwards (documented startup-resolution policy).
        FakeShell shell2 = new FakeShell(null, "");
        RecordingSink sink2 = new RecordingSink();
        OtaUpgradeManager mgr2 = newManager(root, fallback, sink2, shell2);
        mgr2.onCommand("http://127.0.0.1:1/x.apk", sha256HexOf(new byte[]{5}), 448L);
        sink2.awaitStage("downloading", AWAIT_TIMEOUT_MS, 1);
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    // ================================================================== sync:SEND + stage push

    private static void testAdbSyncPushHappyPathWithBinaryKillerBytes() throws Exception {
        // > 16 KiB binary payload containing every PTY-killer byte (0x00, 0x03 Ctrl-C, 0x04 Ctrl-D,
        // 0x0D CR, 0x13 XOFF, 0x1A Ctrl-Z, 0x7F DEL, 0xFF) spanning 5+ ADB 4096-byte WRTE frames.
        byte[] payload = deterministicBytes(20_000, 99);
        payload[0] = 0x00;
        payload[1] = 0x03;
        payload[2] = 0x04;
        payload[3] = 0x0D;
        payload[4] = 0x13;
        payload[5] = 0x1A;
        payload[6] = 0x7F;
        payload[7] = (byte) 0xFF;
        File dir = newTempDir();
        File src = writeBytes(new File(dir, "payload.apk"), payload);

        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> failure = new AtomicReference<String>(null);
        final AtomicReference<String> receivedSpec = new AtomicReference<String>(null);
        final java.io.ByteArrayOutputStream receivedFile = new java.io.ByteArrayOutputStream();
        final java.util.concurrent.atomic.AtomicInteger dataFrames = new java.util.concurrent.atomic.AtomicInteger(0);

        final int port = startFakeAdbd(new FakeAdbdScript() {
            @Override
            public void run(InputStream in, OutputStream out) throws IOException {
                try {
                    BufferedInputStream bin = new BufferedInputStream(in);
                    LoopbackAdbShell.AdbFrame cnxn = LoopbackAdbShell.readFrame(bin);
                    check(cnxn.cmd == LoopbackAdbShell.CMD_CNXN, "sync CNXN");
                    check("host::\0".equals(cnxn.payloadAsUtf8()), "sync CNXN banner");
                    out.write(LoopbackAdbShell.encodeFrame(
                            LoopbackAdbShell.CMD_CNXN, LoopbackAdbShell.A_CNXN_VERSION, 4096,
                            "device::ro.product.name=r1\0".getBytes(StandardCharsets.UTF_8)));
                    out.flush();

                    LoopbackAdbShell.AdbFrame open = LoopbackAdbShell.readFrame(bin);
                    check(open.cmd == LoopbackAdbShell.CMD_OPEN, "sync OPEN");
                    check("sync:\0".equals(open.payloadAsUtf8()), "sync service NUL-terminated");
                    int localId = open.arg0;
                    int remoteId = 42;
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_OKAY, remoteId, localId, new byte[0]));
                    out.flush();

                    boolean sawDone = false;
                    while (!sawDone) {
                        LoopbackAdbShell.AdbFrame wrte = LoopbackAdbShell.readFrame(bin);
                        check(wrte.cmd == LoopbackAdbShell.CMD_WRTE, "expected WRTE");
                        check(wrte.payload.length <= 4096, "WRTE <= maxData");
                        out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_OKAY, remoteId, localId, new byte[0]));
                        out.flush();
                        String id = new String(wrte.payload, 0, 4, StandardCharsets.US_ASCII);
                        int arg = (wrte.payload[4] & 0xFF) | ((wrte.payload[5] & 0xFF) << 8)
                                | ((wrte.payload[6] & 0xFF) << 16) | ((wrte.payload[7] & 0xFF) << 24);
                        if ("SEND".equals(id)) {
                            receivedSpec.set(new String(wrte.payload, 8, arg, StandardCharsets.UTF_8));
                        } else if ("DATA".equals(id)) {
                            dataFrames.incrementAndGet();
                            check(arg == wrte.payload.length - 8, "DATA len matches frame");
                            receivedFile.write(wrte.payload, 8, arg);
                        } else if ("DONE".equals(id)) {
                            check(arg > 0, "DONE mtime positive");
                            sawDone = true;
                        } else {
                            throw new AssertionError("unexpected sync cmd: " + id);
                        }
                    }
                    byte[] okayReply = new byte[]{'O', 'K', 'A', 'Y', 0, 0, 0, 0};
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_WRTE, remoteId, localId, okayReply));
                    out.flush();
                    LoopbackAdbShell.AdbFrame ack = LoopbackAdbShell.readFrame(bin);
                    check(ack.cmd == LoopbackAdbShell.CMD_OKAY, "client acks sync OKAY WRTE");
                } catch (Throwable t) {
                    failure.set(String.valueOf(t.getMessage()));
                } finally {
                    done.countDown();
                }
            }
        });

        LoopbackAdbShell.syncPushOn("127.0.0.1", port, src,
                "/data/local/tmp/hm-ota/update.apk.part", LoopbackAdbShell.MODE_REGULAR_0644);
        assertTrue(done.await(10, TimeUnit.SECONDS), "fake adbd sync finished");
        assertTrue(failure.get() == null, "fake adbd sync failed: " + failure.get());
        assertEquals("/data/local/tmp/hm-ota/update.apk.part,33188", receivedSpec.get(), "SEND spec + mode");
        assertTrue(dataFrames.get() >= 5, "multi-frame transfer across 4096 maxData");
        assertTrue(Arrays.equals(payload, receivedFile.toByteArray()), "exact binary fidelity");
        deleteRecursively(dir);
    }

    private static void testAdbSyncPushFailStatusSurfaced() throws Exception {
        File dir = newTempDir();
        File src = writeBytes(new File(dir, "small.apk"), deterministicBytes(1024, 55));
        final int port = startFakeAdbd(new FakeAdbdScript() {
            @Override
            public void run(InputStream in, OutputStream out) throws IOException {
                BufferedInputStream bin = new BufferedInputStream(in);
                LoopbackAdbShell.readFrame(bin); // CNXN
                out.write(LoopbackAdbShell.encodeFrame(
                        LoopbackAdbShell.CMD_CNXN, LoopbackAdbShell.A_CNXN_VERSION, 4096, new byte[0]));
                out.flush();
                LoopbackAdbShell.AdbFrame open = LoopbackAdbShell.readFrame(bin);
                int localId = open.arg0;
                out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_OKAY, 9, localId, new byte[0]));
                out.flush();
                // Drain SEND, DATA, DONE.
                for (int i = 0; i < 3; i++) {
                    LoopbackAdbShell.readFrame(bin);
                    out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_OKAY, 9, localId, new byte[0]));
                    out.flush();
                }
                byte[] err = "No space left on device".getBytes(StandardCharsets.UTF_8);
                byte[] fail = new byte[8 + err.length];
                fail[0] = 'F'; fail[1] = 'A'; fail[2] = 'I'; fail[3] = 'L';
                fail[4] = (byte) err.length;
                System.arraycopy(err, 0, fail, 8, err.length);
                out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_WRTE, 9, localId, fail));
                out.flush();
                LoopbackAdbShell.readFrame(bin); // OKAY ack
            }
        });
        try {
            LoopbackAdbShell.syncPushOn("127.0.0.1", port, src,
                    "/data/local/tmp/hm-ota/update.apk.part", LoopbackAdbShell.MODE_REGULAR_0644);
            throw new AssertionError("FAIL reply must throw");
        } catch (IOException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("No space left on device"),
                    "exact adbd FAIL reason surfaced, got: " + expected.getMessage());
        }
        deleteRecursively(dir);
    }

    private static void testAdbSyncPushClosedEarly() throws Exception {
        File dir = newTempDir();
        File src = writeBytes(new File(dir, "small.apk"), deterministicBytes(8192, 56));
        final int port = startFakeAdbd(new FakeAdbdScript() {
            @Override
            public void run(InputStream in, OutputStream out) throws IOException {
                BufferedInputStream bin = new BufferedInputStream(in);
                LoopbackAdbShell.readFrame(bin); // CNXN
                out.write(LoopbackAdbShell.encodeFrame(
                        LoopbackAdbShell.CMD_CNXN, LoopbackAdbShell.A_CNXN_VERSION, 4096, new byte[0]));
                out.flush();
                LoopbackAdbShell.AdbFrame open = LoopbackAdbShell.readFrame(bin);
                int localId = open.arg0;
                out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_OKAY, 11, localId, new byte[0]));
                out.flush();
                LoopbackAdbShell.readFrame(bin); // SEND
                out.write(LoopbackAdbShell.encodeFrame(LoopbackAdbShell.CMD_CLSE, 11, localId, new byte[0]));
                out.flush();
            }
        });
        try {
            LoopbackAdbShell.syncPushOn("127.0.0.1", port, src,
                    "/data/local/tmp/hm-ota/update.apk.part", LoopbackAdbShell.MODE_REGULAR_0644);
            throw new AssertionError("early CLSE must throw");
        } catch (IOException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("adb_sync_closed_early"),
                    "early close reason, got: " + expected.getMessage());
        }
        deleteRecursively(dir);
    }

    private static void testLsSizeParserToolboxAndPosix() {
        // Stock Android 5.1 (API 22) toolbox ls -l: 4th token (index 3) is byte count.
        assertEquals(24123456L, OtaUpgradeManager.parseLsFileSize(
                "-rw-r--r-- shell    shell    24123456 2026-12-05 19:30 update.apk.part\r\n"));
        // POSIX / busybox ls -l: link count at index 1, byte count at index 4.
        assertEquals(24123456L, OtaUpgradeManager.parseLsFileSize(
                "-rw-r--r-- 1 shell shell 24123456 Dec  5 19:30 /data/local/tmp/hm-ota/update.apk.part\n"));
        assertEquals(-1L, OtaUpgradeManager.parseLsFileSize(
                "/data/local/tmp/hm-ota/update.apk.part: No such file or directory\n"));
        assertEquals(-1L, OtaUpgradeManager.parseLsFileSize(""));
        assertEquals(-1L, OtaUpgradeManager.parseLsFileSize(null));
    }

    private static void testStageRootInternalCacheFallback() throws Exception {
        File base = newTempDir();
        File blocker = writeBytes(new File(base, "blocker"), new byte[]{1});
        File blockedStage = new File(blocker, "hm-ota");
        File blockedExt = new File(blocker, "ext");
        File internalCache = newTempDir();
        File resolved = OtaStorage.resolveDownloadRootInOrder(blockedStage, blockedExt, internalCache);
        assertEquals(new File(internalCache, OtaStorage.OTA_DIR_NAME).getCanonicalPath(),
                resolved.getCanonicalPath(), "falls back to internal cache when stage & ext fail");
        deleteRecursively(base);
        deleteRecursively(internalCache);
    }

    private static void testManagerStagePushHappyPathAndLocalCacheFreed() throws Exception {
        final byte[] content = deterministicBytes(8192, 60);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File localCacheRoot = newTempDir();
        File fallback = newTempDir();

        final List<String> shellCmds = new ArrayList<String>();
        final AtomicReference<String> pushedRemote = new AtomicReference<String>(null);
        final AtomicReference<Integer> pushedMode = new AtomicReference<Integer>(null);
        final AtomicReference<Long> pushedLen = new AtomicReference<Long>(null);

        OtaUpgradeManager.ShellRunner shell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) {
                shellCmds.add(command);
                if (command.startsWith("ls -l ")) {
                    return "-rw-r--r-- shell    shell    " + content.length
                            + " 2026-12-05 19:30 /data/local/tmp/hm-ota/update.apk.part\r\n";
                }
                if (FakeShell.isPoll(command)) {
                    return "RC=0\nOUT_BEGIN\nSuccess\n";
                }
                return "";
            }
        };
        OtaUpgradeManager.StagePusher pusher = new OtaUpgradeManager.StagePusher() {
            @Override
            public void pushFile(File localFile, String remotePath, int mode) {
                pushedRemote.set(remotePath);
                pushedMode.set(Integer.valueOf(mode));
                pushedLen.set(Long.valueOf(localFile.length()));
            }
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = new OtaUpgradeManager(
                localCacheRoot, fallback, sink, shell, pusher,
                new OtaUpgradeManager.DiagnosticLog() { @Override public void log(String line) {} },
                10L, 4000L, 300L);
        mgr.onCommand(server.url("/hm.apk"), sha, 470L);
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                synchronized (shell) {
                    return shellCmds.size() >= 5; // mkdir+rm, ls, mv, pm dispatch, poll
                }
            }
        }, "stage + dispatch + poll ran");
        assertEquals(0, sink.countStage("failed"), "happy stage path never emits failed");
        assertEquals("/data/local/tmp/hm-ota/update.apk.part", pushedRemote.get(), "pushed to .part");
        assertEquals(LoopbackAdbShell.MODE_REGULAR_0644, pushedMode.get().intValue(), "0100644 mode");
        assertEquals((long) content.length, pushedLen.get().longValue(), "pushed full verified apk");
        assertTrue(!new File(localCacheRoot, OtaStorage.APK_NAME).exists(),
                "local cache apk deleted after remote stage to free /data before dex2oat");
        assertTrue(shellCmds.get(0).startsWith("mkdir -p /data/local/tmp/hm-ota && rm -f "),
                "prep clears stale pm.rc/pm.out before push");
        assertTrue(shellCmds.get(2).equals("mv /data/local/tmp/hm-ota/update.apk.part /data/local/tmp/hm-ota/update.apk"),
                "atomic mv after ls -l check");
        assertTrue(shellCmds.get(3).contains("install -r /data/local/tmp/hm-ota/update.apk"),
                "pm installs from shell-owned stage path");
        server.close();
        deleteRecursively(localCacheRoot);
        deleteRecursively(fallback);
    }

    private static void testManagerStagePushSizeMismatchAndTransferFailureAbortBeforePm() throws Exception {
        final byte[] content = deterministicBytes(4096, 61);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File localCacheRoot = newTempDir();
        File fallback = newTempDir();

        // Case 1: ls -l reports truncated remote size -> must NOT dispatch pm, must sweep remote.
        final List<String> cmds1 = new ArrayList<String>();
        OtaUpgradeManager.ShellRunner badSizeShell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) {
                cmds1.add(command);
                if (command.startsWith("ls -l ")) {
                    return "-rw-r--r-- shell shell 100 2026-12-05 19:30 update.apk.part\r\n";
                }
                return "";
            }
        };
        OtaUpgradeManager.StagePusher noopPusher = new OtaUpgradeManager.StagePusher() {
            @Override public void pushFile(File localFile, String remotePath, int mode) {}
        };
        RecordingSink sink1 = new RecordingSink();
        OtaUpgradeManager mgr1 = new OtaUpgradeManager(
                localCacheRoot, fallback, sink1, badSizeShell, noopPusher,
                new OtaUpgradeManager.DiagnosticLog() { @Override public void log(String line) {} },
                10L, 4000L, 300L);
        mgr1.onCommand(server.url("/hm.apk"), sha, 471L);
        sink1.awaitStageError("failed", OtaUpgradeManager.REASON_STAGE_SIZE_MISMATCH, AWAIT_TIMEOUT_MS);
        for (String c : cmds1) {
            assertTrue(!c.contains("com.android.commands.pm.Pm"), "never dispatch pm on size mismatch");
        }
        assertTrue(cmds1.get(cmds1.size() - 1).startsWith("rm -f /data/local/tmp/hm-ota/"),
                "remote stage swept on size mismatch");

        // Case 2: syncPush throws adb_sync_failed -> must NOT dispatch pm, must report stage_transfer.
        final List<String> cmds2 = new ArrayList<String>();
        OtaUpgradeManager.ShellRunner okShell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) {
                cmds2.add(command);
                return "";
            }
        };
        OtaUpgradeManager.StagePusher failingPusher = new OtaUpgradeManager.StagePusher() {
            @Override
            public void pushFile(File localFile, String remotePath, int mode) throws IOException {
                throw new IOException("adb_sync_failed:No space left on device");
            }
        };
        RecordingSink sink2 = new RecordingSink();
        OtaUpgradeManager mgr2 = new OtaUpgradeManager(
                localCacheRoot, fallback, sink2, okShell, failingPusher,
                new OtaUpgradeManager.DiagnosticLog() { @Override public void log(String line) {} },
                10L, 4000L, 300L);
        mgr2.onCommand(server.url("/hm.apk"), sha, 472L);
        sink2.awaitStageError("failed", OtaUpgradeManager.REASON_STAGE_TRANSFER_FAILED, AWAIT_TIMEOUT_MS);
        for (String c : cmds2) {
            assertTrue(!c.contains("com.android.commands.pm.Pm"), "never dispatch pm on sync failure");
        }
        server.close();
        deleteRecursively(localCacheRoot);
        deleteRecursively(fallback);
    }

    private static void testStartupSweepCleansShellOwnedRemoteStageWithRetry() throws Exception {
        File localCacheRoot = newTempDir();
        File fallback = newTempDir();
        final List<String> shellCmds = new ArrayList<String>();
        final java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger(0);
        OtaUpgradeManager.ShellRunner flakyShell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) throws IOException {
                shellCmds.add(command);
                if (attempts.incrementAndGet() == 1) {
                    throw new IOException("adb_unreachable:handshake_timeout");
                }
                return "";
            }
        };
        OtaUpgradeManager.StagePusher noopPusher = new OtaUpgradeManager.StagePusher() {
            @Override public void pushFile(File localFile, String remotePath, int mode) {}
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = new OtaUpgradeManager(
                localCacheRoot, fallback, sink, flakyShell, noopPusher,
                new OtaUpgradeManager.DiagnosticLog() { @Override public void log(String line) {} },
                10L, 4000L, 300L);
        mgr.onServiceStarted();
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                synchronized (flakyShell) {
                    return shellCmds.size() >= 2;
                }
            }
        }, "startup sweep retried shell rm after transient adbd busy");
        String cmd = shellCmds.get(1);
        assertTrue(cmd.startsWith("rm -f /data/local/tmp/hm-ota/*.apk "), "cleans *.apk: " + cmd);
        assertTrue(cmd.contains("/data/local/tmp/hm-ota/*.part "), "cleans *.part: " + cmd);
        assertTrue(cmd.contains("/data/local/tmp/hm-ota/*.part.meta "), "cleans *.part.meta: " + cmd);
        assertTrue(cmd.contains("/data/local/tmp/hm-ota/*.out "), "cleans *.out: " + cmd);
        assertTrue(cmd.contains("/data/local/tmp/hm-ota/*.rc "), "cleans *.rc: " + cmd);
        assertTrue(cmd.contains("/data/local/tmp/hm-ota/" + OtaStorage.MARKER_NAME), "cleans marker: " + cmd);
        deleteRecursively(localCacheRoot);
        deleteRecursively(fallback);
    }

    private static void testDownloaderUnwritableDirReturnsDownloadFailedNotNpe() throws Exception {
        // Regression for R1 455 crash: when new FileOutputStream(partFile) throws IOException
        // while out == null (e.g. unwritable or blocked dir), catch (IOException) must NOT
        // call out.flush() and throw NullPointerException (which became install_failed:unexpected).
        final byte[] content = deterministicBytes(2048, 70);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File parent = newTempDir();
        File blockerFile = writeBytes(new File(parent, "not-a-dir"), new byte[]{1});
        File unwritableDir = new File(blockerFile, "child-ota");
        try {
            OtaDownloader.download(server.url("/hm.apk"), sha256HexOf(content), unwritableDir, null);
            throw new AssertionError("unwritable dir must fail with download_failed");
        } catch (OtaDownloader.FailureException fe) {
            assertEquals(OtaDownloader.REASON_DOWNLOAD_FAILED, fe.reason,
                    "must surface download_failed, not NPE");
        } finally {
            server.close();
            deleteRecursively(parent);
        }
    }

    private static void testManagerUnexpectedThrowableReportsClassAndPersistsDiagLog() throws Exception {
        final byte[] content = deterministicBytes(2048, 71);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        OtaUpgradeManager.ShellRunner crashingShell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public String runShell(String command) {
                throw new IllegalStateException("simulated_worker_boom");
            }
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, crashingShell);
        mgr.onCommand(server.url("/hm.apk"), sha, 475L);
        sink.awaitStageError("failed", "install_failed:unexpected:IllegalStateException", AWAIT_TIMEOUT_MS);
        File diagFile = new File(root, OtaUpgradeManager.DIAG_LOG_NAME);
        assertTrue(diagFile.isFile(), "persistent ota-diag.log created");
        String diagText = new String(readFile(diagFile), StandardCharsets.UTF_8);
        assertTrue(diagText.contains("IllegalStateException") && diagText.contains("simulated_worker_boom"),
                "diag log captures crash detail: " + diagText);
        // Persistent diag log must survive OtaStorage.sweep() so post-mortem remains intact.
        OtaStorage.sweep(root, fallback);
        assertTrue(diagFile.isFile(), "ota-diag.log preserved across sweep");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerStagePushRetriesTransientAdbUnreachableAndSucceeds() throws Exception {
        final byte[] content = deterministicBytes(8192, 72);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File localCacheRoot = newTempDir();
        File fallback = newTempDir();

        final java.util.concurrent.atomic.AtomicInteger prepAttempts =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger pushAttempts =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final List<String> shellCmds = new ArrayList<String>();

        OtaUpgradeManager.ShellRunner flakyShell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) throws IOException {
                shellCmds.add(command);
                if (command.startsWith("mkdir -p ")) {
                    // Fail attempt 1 on mkdir with handshake_timeout (stock R1 adbd wedged).
                    if (prepAttempts.incrementAndGet() == 1) {
                        throw new IOException("adb_unreachable:handshake_timeout");
                    }
                    return "";
                }
                if (command.startsWith("ls -l ")) {
                    return "-rw-r--r-- shell    shell    " + content.length
                            + " 2026-12-05 19:30 /data/local/tmp/hm-ota/update.apk.part\r\n";
                }
                if (FakeShell.isPoll(command)) {
                    return "RC=0\nOUT_BEGIN\nSuccess\n";
                }
                return "";
            }
        };
        OtaUpgradeManager.StagePusher flakyPusher = new OtaUpgradeManager.StagePusher() {
            @Override
            public void pushFile(File localFile, String remotePath, int mode) throws IOException {
                // Fail attempt 2 during sync:SEND with adb_unreachable; succeed on attempt 3.
                if (pushAttempts.incrementAndGet() == 1) {
                    throw new IOException("adb_unreachable:handshake_timeout");
                }
            }
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = new OtaUpgradeManager(
                localCacheRoot, fallback, sink, flakyShell, flakyPusher,
                new OtaUpgradeManager.DiagnosticLog() { @Override public void log(String line) {} },
                10L, 4000L, 300L);
        mgr.onCommand(server.url("/hm.apk"), sha, 459L);
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                synchronized (flakyShell) {
                    for (String c : shellCmds) {
                        if (FakeShell.isPoll(c)) {
                            return Boolean.TRUE;
                        }
                    }
                    return Boolean.FALSE;
                }
            }
        }, "stage retry recovered and reached poll");
        assertEquals(3, prepAttempts.get(), "retried mkdir+stage 3 times total");
        assertEquals(2, pushAttempts.get(), "syncPush ran on attempts 2 and 3");
        assertEquals(0, sink.countStage("failed"), "transient adbd recovery emits no failure");
        assertTrue(!new File(localCacheRoot, OtaStorage.APK_NAME).exists(),
                "local cache apk freed only after stage succeeded");
        server.close();
        deleteRecursively(localCacheRoot);
        deleteRecursively(fallback);
    }

    private static void testManagerDispatchRetriesTransientAdbUnreachableAndSucceeds() throws Exception {
        final byte[] content = deterministicBytes(2048, 73);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();

        final java.util.concurrent.atomic.AtomicInteger dispatchAttempts =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final List<String> shellCmds = new ArrayList<String>();
        OtaUpgradeManager.ShellRunner flakyShell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) throws IOException {
                shellCmds.add(command);
                if (FakeShell.isPoll(command)) {
                    return "RC=0\nOUT_BEGIN\nSuccess\n";
                }
                if (dispatchAttempts.incrementAndGet() == 1) {
                    throw new IOException("adb_unreachable:connection_refused");
                }
                return "";
            }
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, flakyShell);
        mgr.onCommand(server.url("/hm.apk"), sha, 459L);
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                synchronized (flakyShell) {
                    for (String c : shellCmds) {
                        if (FakeShell.isPoll(c)) {
                            return Boolean.TRUE;
                        }
                    }
                    return Boolean.FALSE;
                }
            }
        }, "dispatch retry recovered and reached poll");
        assertEquals(2, dispatchAttempts.get(), "dispatch succeeded on 2nd attempt");
        assertEquals(0, sink.countStage("failed"), "recovered dispatch emits no failure");
        assertTrue(OtaUpgradeManager.isRetryableAdbFailure(new IOException("adb_unreachable:handshake_timeout")),
                "handshake_timeout retryable");
        assertTrue(!OtaUpgradeManager.isRetryableAdbFailure(new IOException("adb_auth_required")),
                "auth_required not retryable");
        assertTrue(!OtaUpgradeManager.isRetryableAdbFailure(new IOException("adb_sync_failed:ENOSPC")),
                "sync_failed not retryable");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testDownloader206RangeMismatchRetriesCleanFullGet() throws Exception {
        // Server responds 206 with a WRONG Content-Range start offset on the ranged request;
        // downloader must close that 206, delete stale part, and re-issue a clean GET without Range.
        final byte[] content = deterministicBytes(32_000, 81);
        final String sha = sha256HexOf(content);
        final int cut = 12_000;
        final List<String> seenRanges = new ArrayList<String>();
        final ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int req = 0; req < 2; req++) {
                    Socket sock = null;
                    try {
                        sock = ss.accept();
                        byte[] buf = new byte[4096];
                        int n = sock.getInputStream().read(buf);
                        String text = n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
                        String range = null;
                        for (String line : text.split("\r\n")) {
                            if (line.toLowerCase(Locale.US).startsWith("range:")) {
                                range = line.substring(6).trim();
                            }
                        }
                        synchronized (seenRanges) {
                            seenRanges.add(range);
                        }
                        OutputStream out = sock.getOutputStream();
                        if (range != null) {
                            // Misbehaving server returns 206 starting at byte 500 instead of 12000.
                            byte[] wrongSlice = Arrays.copyOfRange(content, 500, content.length);
                            out.write(("HTTP/1.1 206 Partial Content\r\n"
                                    + "Content-Length: " + wrongSlice.length + "\r\n"
                                    + "Content-Range: bytes 500-" + (content.length - 1) + "/" + content.length + "\r\n\r\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            out.write(wrongSlice);
                        } else {
                            out.write(("HTTP/1.1 200 OK\r\n"
                                    + "Content-Length: " + content.length + "\r\n\r\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            out.write(content);
                        }
                        out.flush();
                    } catch (IOException ignored) {
                    } finally {
                        if (sock != null) {
                            try { sock.close(); } catch (IOException ignored) {}
                        }
                    }
                }
            }
        }, "fake-http-206-mismatch");
        t.setDaemon(true);
        t.start();

        File dir = newTempDir();
        try {
            writeBytes(new File(dir, OtaStorage.PART_NAME), Arrays.copyOfRange(content, 0, cut));
            writeMeta(dir, "http://127.0.0.1:" + ss.getLocalPort() + "/hm.apk", sha, cut, content.length);
            OtaDownloader.DownloadResult r = OtaDownloader.download(
                    "http://127.0.0.1:" + ss.getLocalPort() + "/hm.apk", sha, dir, null);
            assertEquals(sha, r.sha256Hex, "clean retry after 206 mismatch verifies exact SHA");
            assertTrue(Arrays.equals(content, readFile(new File(dir, OtaStorage.APK_NAME))), "exact bytes");
            synchronized (seenRanges) {
                assertEquals(2, seenRanges.size(), "issued ranged request then clean retry");
                assertEquals("bytes=" + cut + "-", seenRanges.get(0), "first request carried Range");
                assertNull(seenRanges.get(1), "second request omitted Range");
            }
        } finally {
            ss.close();
            deleteRecursively(dir);
        }
    }

    private static void testManagerPollWindowExpiryPreservesMarkerAndSkipsEarlyFailed() throws Exception {
        // P0-2 regression: default poll window must cover slow RK3229 installs (900s), AND when a
        // short poll window expires without pm.rc, manager must NOT delete staged APK / marker and
        // must NOT emit STAGE_FAILED (which would clobber Core's 900s late-completion recovery).
        assertTrue(OtaUpgradeManager.DEFAULT_INSTALL_POLL_WINDOW_MS >= 600_000L,
                "DEFAULT_INSTALL_POLL_WINDOW_MS must cover slow RK3229 pm install (>= 600s)");
        final byte[] content = deterministicBytes(2048, 82);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        FakeShell shell = new FakeShell(null, "RC=\nOUT_BEGIN\n"); // pm still running past window
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = new OtaUpgradeManager(
                root, fallback, sink, shell,
                new OtaUpgradeManager.DiagnosticLog() { @Override public void log(String line) {} },
                10L, 60L, 100L);
        mgr.onCommand(server.url("/hm.apk"), sha, 461L);
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        Thread.sleep(200L); // let the 60ms poll window finish cleanly
        assertEquals(0, sink.countStage("failed"),
                "poll timeout must NOT emit STAGE_FAILED (preserves Core late-completion recovery)");
        assertTrue(OtaStorage.markerFile(root).exists(),
                "inflight marker must remain intact when poll window elapses");
        assertTrue(new File(root, OtaStorage.APK_NAME).isFile(),
                "staged apk must NOT be swept while pm install may still be running");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerDispatchMidStreamEofSkipsDuplicateWhenPmActive() throws Exception {
        // If dispatch returns mid-stream adb_stream_eof AFTER adbd already launched Pm install,
        // probing ps sees Pm running and proceeds straight to polling without a duplicate dispatch.
        final byte[] content = deterministicBytes(2048, 83);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        final java.util.concurrent.atomic.AtomicInteger pmDispatches =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger pollCount =
                new java.util.concurrent.atomic.AtomicInteger(0);
        OtaUpgradeManager.ShellRunner shell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) throws IOException {
                if (command.contains("com.android.commands.pm.Pm")) {
                    pmDispatches.incrementAndGet();
                    throw new IOException("adb_stream_eof");
                }
                if (OtaUpgradeManager.PM_ACTIVE_PROBE_COMMAND.equals(command)) {
                    // Real Linux /proc/<pid>/cmdline NUL-delimited bytes for app_process Pm install.
                    return "/init\napp_process\0/system/bin\0com.android.commands.pm.Pm\0install\0-r\0/data/local/tmp/hm-ota/update.apk\n";
                }
                if (FakeShell.isPoll(command)) {
                    int n = pollCount.incrementAndGet();
                    return n >= 2 ? "RC=0\nOUT_BEGIN\nSuccess\n" : "RC=\nOUT_BEGIN\n";
                }
                return "";
            }
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onCommand(server.url("/hm.apk"), sha, 461L);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return pollCount.get() >= 2;
            }
        }, "reached polling after detecting active pm");
        assertEquals(1, pmDispatches.get(), "must NOT dispatch a duplicate pm install when Pm is active");
        assertEquals(0, sink.countStage("failed"), "no failure emitted when active pm succeeds");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerDispatchFinalAttemptMidStreamEofSkipsSweepWhenPmActive() throws Exception {
        // Blocker #2 regression: attempts 1-2 fail pre-connect; attempt 3 (final attempt) spawns
        // Pm install then returns adb_stream_eof. Guard must still run on the final attempt so it
        // transitions into polling instead of sweeping the APK under running Pm and emitting failed.
        final byte[] content = deterministicBytes(2048, 84);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        final java.util.concurrent.atomic.AtomicInteger pmDispatches =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger pollCount =
                new java.util.concurrent.atomic.AtomicInteger(0);
        OtaUpgradeManager.ShellRunner shell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) throws IOException {
                if (command.contains("com.android.commands.pm.Pm")) {
                    int n = pmDispatches.incrementAndGet();
                    if (n < OtaUpgradeManager.DEFAULT_ADB_RETRY_ATTEMPTS) {
                        throw new IOException("adb_unreachable:connection_refused");
                    }
                    throw new IOException("adb_stream_eof");
                }
                if (OtaUpgradeManager.PM_ACTIVE_PROBE_COMMAND.equals(command)) {
                    return "app_process\0/system/bin\0com.android.commands.pm.Pm\0install\0-r\0/data/local/tmp/hm-ota/update.apk\n";
                }
                if (FakeShell.isPoll(command)) {
                    int n = pollCount.incrementAndGet();
                    return n >= 2 ? "RC=0\nOUT_BEGIN\nSuccess\n" : "RC=\nOUT_BEGIN\n";
                }
                return "";
            }
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onCommand(server.url("/hm.apk"), sha, 461L);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return pollCount.get() >= 2;
            }
        }, "final-attempt adb_stream_eof detected active pm and transitioned to polling");
        assertEquals(OtaUpgradeManager.DEFAULT_ADB_RETRY_ATTEMPTS, pmDispatches.get(),
                "dispatched on attempts 1..3");
        assertEquals(0, sink.countStage("failed"),
                "must NOT sweep or emit adb_unreachable when final attempt spawned active pm");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testManagerPollRc0WithFailureFailsWithSanitizedReason() throws Exception {
        // P0-1 regression: Android 5.1 pm prints Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]
        // and exits 0 (RC=0). Manager poll must emit failed(install_failed:...), NOT succeed.
        OtaUpgradeManager.InstallResult unit = OtaUpgradeManager.parsePollOutput(
                "RC=0\nOUT_BEGIN\nFailure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n");
        assertNotNull(unit);
        assertTrue(!unit.success, "unit parser must treat RC=0 + Failure as failure");
        assertEquals("install_failed_update_incompatible", unit.reason);

        final byte[] content = deterministicBytes(2048, 85);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();
        FakeShell shell = new FakeShell(null,
                "RC=0\nOUT_BEGIN\nFailure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n");
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = newManager(root, fallback, sink, shell);
        mgr.onCommand(server.url("/hm.apk"), sha, 463L);

        sink.awaitStageError("failed",
                "install_failed:install_failed_update_incompatible", AWAIT_TIMEOUT_MS);
        assertTrue(!OtaStorage.markerFile(root).exists(), "marker cleared on RC=0 failure");
        assertTrue(!new File(root, OtaStorage.APK_NAME).exists(), "apk swept on RC=0 failure");
        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
    }

    private static void testDownloaderHttp416CleansPartMetaAndRecoversCleanGet() throws Exception {
        // P1-4 regression:
        // (1) HTTP 416 deletes .part/.meta and recovers via a single clean GET without Range.
        final byte[] content = deterministicBytes(16_384, 86);
        final String sha = sha256HexOf(content);
        final List<String> seenRanges = new ArrayList<String>();
        final java.util.concurrent.atomic.AtomicBoolean failCleanRetry =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        final java.util.concurrent.atomic.AtomicBoolean running =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running.get()) {
                    Socket sock = null;
                    try {
                        sock = ss.accept();
                        byte[] buf = new byte[4096];
                        int n = sock.getInputStream().read(buf);
                        String text = n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
                        String range = null;
                        for (String line : text.split("\r\n")) {
                            if (line.toLowerCase(Locale.US).startsWith("range:")) {
                                range = line.substring(6).trim();
                            }
                        }
                        synchronized (seenRanges) {
                            seenRanges.add(range);
                        }
                        OutputStream out = sock.getOutputStream();
                        if (range != null) {
                            out.write(("HTTP/1.1 416 Range Not Satisfiable\r\n"
                                    + "Content-Range: bytes */" + content.length + "\r\n"
                                    + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                        } else if (failCleanRetry.get()) {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                                    .getBytes(StandardCharsets.UTF_8));
                        } else {
                            out.write(("HTTP/1.1 200 OK\r\n"
                                    + "Content-Length: " + content.length + "\r\n\r\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            out.write(content);
                        }
                        out.flush();
                    } catch (IOException ignored) {
                    } finally {
                        if (sock != null) {
                            try { sock.close(); } catch (IOException ignored) {}
                        }
                    }
                }
            }
        }, "fake-http-416");
        t.setDaemon(true);
        t.start();

        File dir = newTempDir();
        try {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/hm.apk";
            writeBytes(new File(dir, OtaStorage.PART_NAME), Arrays.copyOfRange(content, 0, 1000));
            writeMeta(dir, url, sha, 1000, content.length);
            OtaDownloader.DownloadResult r = OtaDownloader.download(url, sha, dir, null);
            assertEquals(sha, r.sha256Hex, "416 recovery download verifies exact SHA");
            assertTrue(Arrays.equals(content, readFile(new File(dir, OtaStorage.APK_NAME))), "exact bytes");
            assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "part removed after 416 recovery");
            assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta removed after 416 recovery");
            synchronized (seenRanges) {
                assertEquals(2, seenRanges.size(), "416 triggers 1 clean retry");
                assertEquals("bytes=1000-", seenRanges.get(0));
                assertNull(seenRanges.get(1));
            }

            // (2) When clean retry fails (e.g. 404), .part/.meta must stay deleted so next attempt
            // does not loop on 416.
            new File(dir, OtaStorage.APK_NAME).delete();
            failCleanRetry.set(true);
            synchronized (seenRanges) {
                seenRanges.clear();
            }
            writeBytes(new File(dir, OtaStorage.PART_NAME), Arrays.copyOfRange(content, 0, 1000));
            writeMeta(dir, url, sha, 1000, content.length);
            boolean threw = false;
            try {
                OtaDownloader.download(url, sha, dir, null);
            } catch (OtaDownloader.FailureException fe) {
                threw = true;
                assertEquals(OtaDownloader.REASON_DOWNLOAD_FAILED, fe.reason);
            }
            assertTrue(threw, "416 + 404 clean retry fails");
            assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "part deleted even when retry fails");
            assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta deleted even when retry fails");

            // (3) resumeFrom == resumeTotal with intact SHA completes immediately without HTTP.
            failCleanRetry.set(false);
            synchronized (seenRanges) {
                seenRanges.clear();
            }
            writeBytes(new File(dir, OtaStorage.PART_NAME), content);
            writeMeta(dir, url, sha, content.length, content.length);
            OtaDownloader.DownloadResult direct = OtaDownloader.download(
                    "http://127.0.0.1:1/never-called.apk", sha, dir, null);
            assertEquals(sha, direct.sha256Hex, "complete .part verified directly");
            assertEquals(content.length, direct.bytes);
            assertTrue(Arrays.equals(content, readFile(new File(dir, OtaStorage.APK_NAME))), "renamed apk matches");
            assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "part renamed away");
            assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta deleted after direct rename");

            // (4) resumeFrom == resumeTotal with corrupt .part resets and downloads cleanly.
            new File(dir, OtaStorage.APK_NAME).delete();
            byte[] corrupt = Arrays.copyOf(content, content.length);
            corrupt[0] ^= (byte) 0xFF;
            writeBytes(new File(dir, OtaStorage.PART_NAME), corrupt);
            writeMeta(dir, url, sha, corrupt.length, corrupt.length);
            OtaDownloader.DownloadResult recovered = OtaDownloader.download(url, sha, dir, null);
            assertEquals(sha, recovered.sha256Hex, "corrupt full .part restarts and succeeds");
            synchronized (seenRanges) {
                assertEquals(1, seenRanges.size(), "corrupt full .part resets before GET");
                assertNull(seenRanges.get(0), "reset request omits Range");
            }
        } finally {
            running.set(false);
            ss.close();
            deleteRecursively(dir);
        }
    }

    private static void testDownloader206RangeMismatchBoundedSingleRetry() throws Exception {
        // P1-4 regression: bounded mock verifying 206 rangeMismatch performs at most 1 clean
        // GET retry (no infinite retry loop) even when the clean retry also fails to return 200.
        final byte[] content = deterministicBytes(16_384, 87);
        final String sha = sha256HexOf(content);
        final int cut = 4096;
        final java.util.concurrent.atomic.AtomicInteger reqCount =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final List<String> seenRanges = new ArrayList<String>();
        final ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 4; i++) {
                    Socket sock = null;
                    try {
                        sock = ss.accept();
                        int idx = reqCount.incrementAndGet();
                        byte[] buf = new byte[4096];
                        int n = sock.getInputStream().read(buf);
                        String text = n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
                        String range = null;
                        for (String line : text.split("\r\n")) {
                            if (line.toLowerCase(Locale.US).startsWith("range:")) {
                                range = line.substring(6).trim();
                            }
                        }
                        synchronized (seenRanges) {
                            seenRanges.add(range);
                        }
                        OutputStream out = sock.getOutputStream();
                        byte[] wrongSlice = Arrays.copyOfRange(content, 500, content.length);
                        // Both attempt 1 and attempt 2 return 206 (simulating stubborn proxy):
                        // downloader MUST stop after 2 requests total.
                        out.write(("HTTP/1.1 206 Partial Content\r\n"
                                + "Content-Length: " + wrongSlice.length + "\r\n"
                                + "Content-Range: bytes 500-" + (content.length - 1) + "/" + content.length + "\r\n"
                                + "X-Attempt: " + idx + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                        out.write(wrongSlice);
                        out.flush();
                    } catch (IOException ignored) {
                        return;
                    } finally {
                        if (sock != null) {
                            try { sock.close(); } catch (IOException ignored) {}
                        }
                    }
                }
            }
        }, "fake-http-206-bounded");
        t.setDaemon(true);
        t.start();

        File dir = newTempDir();
        try {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/hm.apk";
            writeBytes(new File(dir, OtaStorage.PART_NAME), Arrays.copyOfRange(content, 0, cut));
            writeMeta(dir, url, sha, cut, content.length);
            boolean threw = false;
            try {
                OtaDownloader.download(url, sha, dir, null);
            } catch (OtaDownloader.FailureException fe) {
                threw = true;
                assertEquals(OtaDownloader.REASON_DOWNLOAD_FAILED, fe.reason);
            }
            assertTrue(threw, "stubborn 206 on clean retry must fail without looping");
            assertEquals(2, reqCount.get(), "strictly bounded to 1 ranged + 1 clean retry");
            synchronized (seenRanges) {
                assertEquals("bytes=" + cut + "-", seenRanges.get(0));
                assertNull(seenRanges.get(1));
            }
            assertTrue(!new File(dir, OtaStorage.PART_NAME).exists(), "part deleted on bounded 206 failure");
            assertTrue(!new File(dir, OtaStorage.META_NAME).exists(), "meta deleted on bounded 206 failure");
        } finally {
            ss.close();
            deleteRecursively(dir);
        }
    }

    private static void testManagerStaleMarkerSelfHealsAfterTimeoutWhenPmDeadAndPreservesBusyOnAdbError()
            throws Exception {
        // P1-5 regression:
        // (1) Poll window expires (900s in prod, 60ms in fast test): marker preserved while pm may run.
        // (2) If ADB probe throws IOException, isBusy() MUST stay true (preserve marker).
        // (3) If ADB probe shows Pm still alive, isBusy() MUST stay true (preserve marker).
        // (4) If ADB probe succeeds cleanly without Pm and without pm.rc/pm.out, stale marker
        //     self-heals so the next ota_upgrade command proceeds normally.
        final byte[] content = deterministicBytes(2048, 88);
        String sha = sha256HexOf(content);
        FakeHttpServer server = new FakeHttpServer(content, false, false, 0);
        File root = newTempDir();
        File fallback = newTempDir();

        final java.util.concurrent.atomic.AtomicInteger probeMode =
                new java.util.concurrent.atomic.AtomicInteger(0); // 0=inconclusive, 1=adb io err, 2=pm alive, 3=pm dead
        final java.util.concurrent.atomic.AtomicInteger secondInstallPolls =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicBoolean secondRun =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        OtaUpgradeManager.ShellRunner shell = new OtaUpgradeManager.ShellRunner() {
            @Override
            public synchronized String runShell(String command) throws IOException {
                if (OtaUpgradeManager.PM_ACTIVE_PROBE_COMMAND.equals(command)) {
                    int mode = probeMode.get();
                    if (mode == 1) {
                        throw new IOException("adb_unreachable:connection_refused");
                    }
                    if (mode == 2) {
                        return "app_process\0/system/bin\0com.android.commands.pm.Pm\0install\n";
                    }
                    return "/init\n/system/bin/sh\n";
                }
                if (FakeShell.isPoll(command)) {
                    if (secondRun.get()) {
                        int n = secondInstallPolls.incrementAndGet();
                        return n >= 1 ? "RC=0\nOUT_BEGIN\nSuccess\n" : "RC=\nOUT_BEGIN\n";
                    }
                    return "RC=\nOUT_BEGIN\n";
                }
                return "";
            }
        };
        RecordingSink sink = new RecordingSink();
        OtaUpgradeManager mgr = new OtaUpgradeManager(
                root, fallback, sink, shell,
                new OtaUpgradeManager.DiagnosticLog() { @Override public void log(String line) {} },
                10L, 60L, 100L);
        mgr.onCommand(server.url("/hm.apk"), sha, 464L);
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        Thread.sleep(160L); // let 60ms poll window finish and release inFlight
        assertTrue(OtaStorage.markerFile(root).exists(), "marker preserved right after window expiry");

        // Sub-case 1: ADB unreachable -> keep busy and keep marker.
        probeMode.set(1);
        mgr.onCommand(server.url("/hm.apk"), sha, 465L);
        sink.awaitStageError("failed", OtaUpgradeManager.REASON_BUSY, AWAIT_TIMEOUT_MS);
        assertTrue(OtaStorage.markerFile(root).exists(), "marker preserved when ADB probe fails");

        // Sub-case 2: Pm process still alive -> keep busy and keep marker.
        probeMode.set(2);
        mgr.onCommand(server.url("/hm.apk"), sha, 466L);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return sink.countStageError("failed", OtaUpgradeManager.REASON_BUSY) >= 2;
            }
        }, "busy preserved when pm process is alive");
        assertTrue(OtaStorage.markerFile(root).exists(), "marker preserved when pm is alive");

        // Sub-case 3: Pm dead & no pm.rc -> stale marker self-heals and new OTA proceeds!
        probeMode.set(3);
        secondRun.set(true);
        mgr.onCommand(server.url("/hm.apk"), sha, 467L);
        sink.awaitStage("installing", AWAIT_TIMEOUT_MS, 2);
        awaitTrue(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return secondInstallPolls.get() >= 1 && !OtaStorage.markerFile(root).exists();
            }
        }, "new OTA proceeded after dead-pm marker self-heal");

        // Part B: Verify 900s (DEFAULT_INSTALL_POLL_WINDOW_MS) boundary explicitly on a fresh manager.
        File root2 = newTempDir();
        File fallback2 = newTempDir();
        Map<String, Object> stale900 = new LinkedHashMap<String, Object>();
        stale900.put("url", server.url("/hm.apk"));
        stale900.put("sha256", sha);
        stale900.put("version_code", Long.valueOf(468L));
        stale900.put("apk_path", new File(root2, OtaStorage.APK_NAME).getAbsolutePath());
        stale900.put("result_dir", root2.getAbsolutePath());
        stale900.put("dispatched_at_ms",
                Long.valueOf(System.currentTimeMillis()
                        - OtaUpgradeManager.DEFAULT_INSTALL_POLL_WINDOW_MS - 1_000L));
        OtaStorage.writeMarker(root2, stale900);
        RecordingSink sink2 = new RecordingSink();
        secondInstallPolls.set(0);
        OtaUpgradeManager defaultWinMgr = new OtaUpgradeManager(
                root2, fallback2, sink2, shell,
                new OtaUpgradeManager.DiagnosticLog() { @Override public void log(String line) {} });
        defaultWinMgr.onCommand(server.url("/hm.apk"), sha, 469L);
        sink2.awaitStage("installing", AWAIT_TIMEOUT_MS, 1);
        assertEquals(0, sink2.countStageError("failed", OtaUpgradeManager.REASON_BUSY),
                "900s-expired dead-pm marker must self-heal");

        server.close();
        deleteRecursively(root);
        deleteRecursively(fallback);
        deleteRecursively(root2);
        deleteRecursively(fallback2);
    }

    // ================================================================== helpers

    private static OtaUpgradeManager newManager(
            File root, File fallback, RecordingSink sink, OtaUpgradeManager.ShellRunner shell) {
        return new OtaUpgradeManager(root, fallback, sink, shell,
                new OtaUpgradeManager.DiagnosticLog() {
                    @Override
                    public void log(String line) {
                        // Quiet in tests; flip to System.out for debugging.
                    }
                },
                10L,          // pollIntervalMs (fast tests)
                4000L,        // installWindowMs
                300L);        // startupResolveWindowMs
    }

    /** Records ota_progress emissions for assertions; safe across the manager worker thread. */
    static final class RecordingSink implements OtaUpgradeManager.EventSink {
        final List<Object[]> events = new ArrayList<Object[]>(); // {stage, percent(Long|null), error(String|null), versionCode(Long|null)}

        @Override
        public synchronized void onOtaProgress(String stage, Long percent, String error, Long versionCode) {
            events.add(new Object[]{stage, percent, error, versionCode});
        }

        synchronized List<Object[]> snapshot() {
            return new ArrayList<Object[]>(events);
        }

        synchronized int countStage(String stage) {
            int n = 0;
            for (Object[] e : events) {
                if (stage.equals(e[0])) {
                    n++;
                }
            }
            return n;
        }

        synchronized int countStageError(String stage, String error) {
            int n = 0;
            for (Object[] e : events) {
                if (stage.equals(e[0]) && error.equals(e[2])) {
                    n++;
                }
            }
            return n;
        }

        synchronized Object[] lastOfStage(String stage) {
            for (int i = events.size() - 1; i >= 0; i--) {
                if (stage.equals(events.get(i)[0])) {
                    return events.get(i);
                }
            }
            return null;
        }

        synchronized String stageAt(int index) {
            return (String) events.get(index)[0];
        }

        synchronized Long percentAt(int index) {
            return (Long) events.get(index)[1];
        }

        /** Waits until at least {@code atLeast} events with {@code stage} have arrived. */
        void awaitStage(String stage, long timeoutMs, int atLeast) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (countStage(stage) >= atLeast) {
                    return;
                }
                Thread.sleep(10);
            }
            throw new AssertionError("timeout waiting for stage=" + stage
                    + " (atLeast=" + atLeast + "); events=" + snapshot());
        }

        /** Waits until a failed event with the given stable reason arrives. */
        void awaitStageError(String stage, String error, long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (countStageError(stage, error) > 0) {
                    return;
                }
                Thread.sleep(10);
            }
            throw new AssertionError("timeout waiting for " + stage + "(" + error
                    + "); events=" + snapshot());
        }
    }

    /** Scriptable ShellRunner: dispatch commands fail or pass; poll commands return canned text. */
    static class FakeShell implements OtaUpgradeManager.ShellRunner {
        final List<String> commands = new ArrayList<String>();
        String dispatchFailure;   // non-null: dispatch runShell throws with this message
        String pollResponse;      // canned output for commands reading pm.rc

        FakeShell(String dispatchFailure, String pollResponse) {
            this.dispatchFailure = dispatchFailure;
            this.pollResponse = pollResponse;
        }

        @Override
        public synchronized String runShell(String command) throws IOException {
            commands.add(command);
            if (isPoll(command)) {
                return pollResponse == null ? "" : pollResponse;
            }
            if (dispatchFailure != null) {
                throw new IOException(dispatchFailure);
            }
            return "";
        }

        static boolean isPoll(String command) {
            return command.startsWith("echo RC=");
        }

        /** Dispatch blocks on a gate (simulating a mid-install window) until released. */
        static final class Gated extends FakeShell {
            private final CountDownLatch gate;

            Gated(CountDownLatch gate, String pollResponse) {
                super(null, pollResponse);
                this.gate = gate;
            }

            @Override
            public synchronized String runShell(String command) throws IOException {
                commands.add(command);
                if (isPoll(command)) {
                    return pollResponse == null ? "" : pollResponse;
                }
                try {
                    gate.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "";
            }
        }
    }

    /** Raw-line recording transport with a hello-device finder. */
    static final class RecordingTransport implements NorthboundSession.FrameTransport {
        final List<Map<String, Object>> sentFrames = new ArrayList<Map<String, Object>>();
        volatile String lastRaw = "";

        @Override
        public void sendJsonLine(String jsonLine) {
            lastRaw = jsonLine;
            sentFrames.add(MiniJson.parseObject(jsonLine));
        }

        Map<String, Object> findLastByType(String type) {
            for (int i = sentFrames.size() - 1; i >= 0; i--) {
                if (type.equals(sentFrames.get(i).get("type"))) {
                    return sentFrames.get(i);
                }
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> findLastHelloDevice() {
            Map<String, Object> hello = findLastByType("hello");
            assertNotNull(hello, "hello frame sent");
            return (Map<String, Object>) MiniJson.getArray(hello, "devices").get(0);
        }
    }

    /** Scripted single-shot HTTP server for downloader tests. */
    static class FakeHttpServer {
        private ServerSocket serverSocket;
        private Thread acceptThread;
        private final byte[] content;
        private final boolean rangeAware;      // honor Range with 206 + Content-Range
        private final boolean truncate;        // deliver only `cutOverride` bytes then close cleanly
        private final int cutOverride;         // bytes delivered for truncate / partial-reset modes
        volatile AtomicObserver rangeHeaderObserver;

        FakeHttpServer(byte[] content, boolean rangeAware, boolean truncate, int cutOverride)
                throws IOException {
            this.content = content;
            this.rangeAware = rangeAware;
            this.truncate = truncate;
            this.cutOverride = cutOverride;
            serverSocket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            final FakeHttpServer self = this;
            acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    self.acceptLoop();
                }
            }, "fake-http");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        String url(String path) {
            return "http://127.0.0.1:" + serverSocket.getLocalPort() + path;
        }

        void close() throws IOException {
            serverSocket.close();
        }

        protected long announceTotalOverride() {
            return -1; // default: announce the real content length
        }

        protected boolean resetAfterPartialBody() {
            return false;
        }

        /** 206 responses announce an unknown total ("bytes N-M/*") when true (audit N4). */
        protected boolean asteriskTotal() {
            return false;
        }

        private void acceptLoop() {
            while (true) {
                Socket sock = null;
                try {
                    sock = serverSocket.accept();
                    handle(sock);
                } catch (IOException end) {
                    closeQuietly(sock);
                    return; // server closed: test teardown
                }
            }
        }

        private void handle(Socket sock) throws IOException {
            byte[] reqBuf = new byte[8192];
            int reqLen = 0;
            InputStream in = sock.getInputStream();
            // Read until header terminator or timeout-ish cap (requests are header-only).
            while (reqLen < reqBuf.length) {
                int n = in.read(reqBuf, reqLen, reqBuf.length - reqLen);
                if (n < 0) {
                    break;
                }
                reqLen += n;
                String s = new String(reqBuf, 0, reqLen, StandardCharsets.UTF_8);
                if (s.contains("\r\n\r\n")) {
                    break;
                }
            }
            String request = new String(reqBuf, 0, reqLen, StandardCharsets.UTF_8);
            String range = header(request, "Range");
            if (rangeHeaderObserver != null) {
                rangeHeaderObserver.observe(range);
            }

            long announce = announceTotalOverride() >= 0 ? announceTotalOverride() : content.length;
            OutputStream out = sock.getOutputStream();
            boolean partial = rangeAware && range != null && range.startsWith("bytes=")
                    && !truncate;
            if (partial) {
                long start = Long.parseLong(range.substring("bytes=".length())
                        .replace("-", "").trim());
                byte[] rest = Arrays.copyOfRange(content, (int) start, content.length);
                // Asterisk-total mode pairs the unknown Content-Range total with the PARTIAL
                // Content-Length (the exact N4 misclassification scenario).
                String rangeTotal = asteriskTotal() ? "*" : String.valueOf(content.length);
                out.write(("HTTP/1.1 206 Partial Content\r\n"
                        + "Content-Type: application/vnd.android.package-archive\r\n"
                        + "Content-Length: " + rest.length + "\r\n"
                        + "Content-Range: bytes " + start + "-" + (content.length - 1)
                        + "/" + rangeTotal + "\r\n"
                        + "Accept-Ranges: bytes\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(rest);
                out.flush();
            } else {
                int deliver = content.length;
                if (truncate || resetAfterPartialBody()) {
                    // Truncate mode: clean FIN after a short body. Reset mode: partial body
                    // followed by a forced TCP RST (never a clean EOF).
                    deliver = Math.min(cutOverride, content.length);
                }
                byte[] body = Arrays.copyOfRange(content, 0, deliver);
                out.write(("HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/vnd.android.package-archive\r\n"
                        + "Content-Length: " + announce + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                if (resetAfterPartialBody()) {
                    // Force a TCP RST instead of FIN so the client sees a transport error.
                    try {
                        sock.setSoLinger(true, 0);
                    } catch (Exception ignored) {
                    }
                }
            }
            closeQuietly(out);
            closeQuietly(sock);
        }

        private static String header(String request, String name) {
            for (String line : request.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && name.equalsIgnoreCase(line.substring(0, colon).trim())) {
                    return line.substring(colon + 1).trim();
                }
            }
            return null;
        }

        private static void closeQuietly(java.io.Closeable c) {
            if (c != null) {
                try {
                    c.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    static final class AtomicObserver {
        private final AtomicReference<String> target;
        AtomicObserver(AtomicReference<String> target) {
            this.target = target;
        }
        void observe(String value) {
            target.set(value);
        }
    }

    interface FakeAdbdScript {
        void run(InputStream in, OutputStream out) throws IOException;
    }

    /** Binds 127.0.0.1:0, serves exactly ONE connection with the scripted session. */
    static int startFakeAdbd(final FakeAdbdScript script) throws IOException {
        final ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Socket sock = null;
                try {
                    sock = ss.accept();
                    script.run(sock.getInputStream(), sock.getOutputStream());
                } catch (IOException ignored) {
                } finally {
                    if (sock != null) {
                        try {
                            sock.close();
                        } catch (IOException ignored) {
                        }
                    }
                    try {
                        ss.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }, "fake-adbd");
        t.setDaemon(true);
        t.start();
        return ss.getLocalPort();
    }

    // ------------------------------------------------------------------ small utils

    private static File newTempDir() throws IOException {
        File base = new File(System.getProperty("java.io.tmpdir"), "hm-ota-test");
        base.mkdirs();
        File dir = new File(base, UUID.randomUUID().toString());
        assertTrue(dir.mkdirs(), "temp dir created: " + dir);
        return dir;
    }

    private static File writeBytes(File f, byte[] bytes) throws IOException {
        FileOutputStream out = new FileOutputStream(f, false);
        try {
            out.write(bytes);
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
        return f;
    }

    private static byte[] readFile(File f) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[(int) f.length()];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            return Arrays.copyOf(buf, read);
        } finally {
            in.close();
        }
    }

    private static void writeMeta(File dir, String url, String sha, long bytes, long total)
            throws IOException {
        Map<String, Object> meta = new LinkedHashMap<String, Object>();
        meta.put("url", url);
        meta.put("sha256", sha);
        meta.put("bytes", Long.valueOf(bytes));
        meta.put("total", Long.valueOf(total));
        writeBytes(new File(dir, OtaStorage.META_NAME),
                MiniJson.stringify(meta).getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] deterministicBytes(int length, int seed) {
        byte[] out = new byte[length];
        int x = seed * 0x9E3779B9 + 1;
        for (int i = 0; i < length; i++) {
            x = x * 1103515245 + 12345;
            out[i] = (byte) ((x >>> 16) & 0xFF);
        }
        return out;
    }

    private static String sha256HexOf(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return OtaDownloader.toHex(md.digest(bytes));
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c);
            }
        }
        f.delete();
    }

    private static void awaitTrue(java.util.concurrent.Callable<Boolean> condition, String msg)
            throws Exception {
        long deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(condition.call())) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timeout: " + msg);
    }

    private static void check(boolean condition, String msg) {
        assertTrue(condition, msg);
    }

    private static void assertThrowsIllegalArgumentException(Runnable r, String msg) {
        try {
            r.run();
            throw new AssertionError("Expected IllegalArgumentException: " + msg);
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void assertNull(Object obj, String msg) {
        if (obj != null) {
            throw new AssertionError("Expected null but got [" + obj + "]: " + msg);
        }
    }

    private static void assertNotNull(Object obj) {
        assertNotNull(obj, "value must not be null");
    }

    private static void assertNull(Object obj) {
        assertNull(obj, "value must be null");
    }

    private static void assertEquals(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("Expected [" + expected + "] but got [" + actual + "]: " + msg);
        }
    }

    private static void assertEquals(int expected, int actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("Expected [" + expected + "] but got [" + actual + "]: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            return;
        }
        throw new AssertionError("Expected [" + expected + "] but got [" + actual + "]: " + msg);
    }

    private static void assertEquals(Object expected, Object actual) {
        assertEquals(expected, actual, "no message");
    }

    private static void assertEquals(long expected, long actual) {
        assertEquals(expected, actual, "no message");
    }

    private static void assertTrue(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertNotNull(Object obj, String msg) {
        if (obj == null) {
            throw new AssertionError("Expected non-null: " + msg);
        }
    }
}

