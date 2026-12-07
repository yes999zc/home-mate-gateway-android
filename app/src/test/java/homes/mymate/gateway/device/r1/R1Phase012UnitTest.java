package homes.mymate.gateway.device.r1;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import homes.mymate.gateway.protocol.CoreApiClient;
import homes.mymate.gateway.protocol.LocalKwsEngine;
import homes.mymate.gateway.protocol.LocalProvisioningPolicy;
import homes.mymate.gateway.protocol.MediaPlaybackBufferPolicy;
import homes.mymate.gateway.protocol.MiniJson;

/**
 * Comprehensive JVM unit test suite for Phicomm R1 Phase 0, Phase 1, and Phase 2:
 * - Phase 0: single-thread KWS on 32-bit/low-power, 15s reload timeout, stale PCM backlog drop,
 *   pre-AGC quiet-floor unity gate (-63 dBFS cross-room bleed never amplified), LAN low-latency buffer,
 *   and API-21-safe Process liveness helper.
 * - Phase 1: stock PlayerVisualizer HSB audio-reactive color math, top-button action mapping,
 *   Harman EQ preset catalog & clamping.
 * - Phase 2: Settings.Global privileged nonce verification, constant-time mismatch rejection,
 *   malformed host/token/control-char rejection, deterministic device_id/room sanitization,
 *   and Core PUT /api/v0/device-meta/{id} room propagation.
 */
public final class R1Phase012UnitTest {

    public static void main(String[] args) throws Exception {
        testPhase0KwsLowPowerAndBacklog();
        testPhase0Api21ProcessAliveHelper();
        testPhase0PreAgcCrossRoomBleedGate();
        testPhase0LanLowLatencyPlaybackPolicy();
        testPhase1R1LightingMathAndPresets();
        testPhase2LocalProvisioningSecurityPolicy();
        testPhase2CoreDeviceMetaRoomSync();
        System.out.println("PASS: All 7 R1Phase012UnitTest suites passed.");
    }

    private static void testPhase0KwsLowPowerAndBacklog() {
        // 1. Single-thread KWS on 32-bit / low-power devices (RK3229) vs multi-core phones
        assertEquals(1, LocalKwsEngine.resolveRecommendedNumThreads(4, true, 0),
                "low-power/32-bit 4-core device must default to 1 KWS thread");
        assertEquals(1, LocalKwsEngine.resolveRecommendedNumThreads(8, true, 0),
                "low-power/32-bit 8-core device must default to 1 KWS thread");
        assertEquals(2, LocalKwsEngine.resolveRecommendedNumThreads(8, false, 0),
                "64-bit 8-core phone keeps 2 KWS threads");
        assertEquals(2, LocalKwsEngine.resolveRecommendedNumThreads(4, false, 0),
                "64-bit 4-core device keeps 2 KWS threads");
        assertEquals(3, LocalKwsEngine.resolveRecommendedNumThreads(4, true, 3),
                "explicit override must be respected and clamped");
        assertEquals(4, LocalKwsEngine.resolveRecommendedNumThreads(4, false, 99),
                "override must clamp at 4 threads");

        // 2. Adaptive reload timeout (3500ms normal -> 15000ms low-power/32-bit)
        LocalKwsEngine eng = new LocalKwsEngine(null, null, "test-r1", null);
        eng.setLowPowerDevice(false);
        assertEquals(LocalKwsEngine.DEFAULT_RELOAD_WAIT_TIMEOUT_MS, eng.getReloadWaitTimeoutMs(),
                "normal device reload timeout should be 3500ms");
        eng.setLowPowerDevice(true);
        assertEquals(LocalKwsEngine.LOW_POWER_RELOAD_WAIT_TIMEOUT_MS, eng.getReloadWaitTimeoutMs(),
                "low-power device reload timeout should raise to 15000ms");
        assertEquals(1, eng.getEffectiveNumThreads(),
                "low-power engine must report 1 effective thread");

        // 3. Stale PCM backlog freshness check (prevents lag_ms=2000 spirals)
        assertTrue(!LocalKwsEngine.isStalePcmBlock(10_000L, 10_200L), "200ms block is fresh");
        assertTrue(!LocalKwsEngine.isStalePcmBlock(10_000L, 10_650L), "650ms boundary is fresh");
        assertTrue(LocalKwsEngine.isStalePcmBlock(10_000L, 10_651L), "651ms block is stale");
        assertTrue(LocalKwsEngine.isStalePcmBlock(10_000L, 12_000L), "2000ms lag block is stale");
        assertTrue(!LocalKwsEngine.isStalePcmBlock(0L, 12_000L), "unstamped 0ms block is not dropped");
    }

    private static void testPhase0PreAgcCrossRoomBleedGate() {
        // -63 dBFS faint cross-room speech (~amp 33 on S16LE, rms ~= 0.00071)
        byte[] faintCrossRoom = makeSinePcm(1280, 500.0, 33);
        float[] gainState = new float[]{3.2f}; // even immediately after a prior quiet speech boost!
        float[] outPhone = LocalKwsEngine.convertAndNormalizePcmForKws(faintCrossRoom, gainState, false);
        float maxOutPhone = maxAbs(outPhone);
        float rawPeak = 33.0f / 32768.0f;
        assertTrue(maxOutPhone <= rawPeak * 1.05f,
                "faint -63 dBFS cross-room bleed must NEVER be amplified (phone): peak=" + maxOutPhone + " raw=" + rawPeak);

        // Far-field speaker mode (-50 dBFS faint bleed, amp 145, rms ~= 0.0031)
        byte[] distantBleed = makeSinePcm(1280, 500.0, 145);
        float[] ffState = new float[]{2.2f};
        float[] outSpeaker = LocalKwsEngine.convertAndNormalizePcmForKws(distantBleed, ffState, true);
        float maxOutSpeaker = maxAbs(outSpeaker);
        float rawBleedPeak = 145.0f / 32768.0f;
        assertTrue(maxOutSpeaker <= rawBleedPeak * 1.05f,
                "far-field speaker must hold unity gain on -50 dBFS distant bleed: peak=" + maxOutSpeaker);

        // Normal near/mid-room voice (-34 dBFS, amp 920) STILL boosts cleanly, bounded at 2.2x on far-field speaker
        byte[] normalSpeech = makeSinePcm(1280, 600.0, 920);
        float[] ffSpeech = new float[]{1.5f};
        for (int i = 0; i < 6; i++) {
            LocalKwsEngine.convertAndNormalizePcmForKws(normalSpeech, ffSpeech, true);
        }
        assertTrue(ffSpeech[0] > 1.8f && ffSpeech[0] <= 2.21f,
                "far-field speaker speech gain must boost yet cap at 2.2x, got " + ffSpeech[0]);
    }

    private static void testPhase0LanLowLatencyPlaybackPolicy() {
        assertTrue(MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("127.0.0.1"), "loopback is LAN");
        assertTrue(MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("localhost"), "localhost is LAN");
        assertTrue(MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("192.168.10.21"), "192.168.* is LAN");
        assertTrue(MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("10.0.0.5"), "10.* is LAN");
        assertTrue(MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("172.16.0.2"), "172.16.* is LAN");
        assertTrue(MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("172.31.255.1"), "172.31.* is LAN");
        assertTrue(!MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("172.32.0.1"), "172.32.* is NOT RFC1918");
        assertTrue(!MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("100.64.1.2"), "Tailscale CGNAT is NOT LAN");
        assertTrue(!MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost("8.8.8.8"), "public IP is NOT LAN");
        assertTrue(homes.mymate.gateway.protocol.DeviceRoutingPolicy.isLoopbackHost("127.0.0.1"), "127.0.0.1 is loopback");
        assertTrue(homes.mymate.gateway.protocol.DeviceRoutingPolicy.isLoopbackHost("localhost"), "localhost is loopback");
        assertTrue(homes.mymate.gateway.protocol.DeviceRoutingPolicy.isLoopbackHost("::1"), "::1 is loopback");
        assertTrue(!homes.mymate.gateway.protocol.DeviceRoutingPolicy.isLoopbackHost("192.168.1.50"), "LAN IP is not loopback");

        int stdBuf = MediaPlaybackBufferPolicy.computeAudioTrackBufferBytes(true, 44100, 2, 14144, false);
        int lanBuf = MediaPlaybackBufferPolicy.computeAudioTrackBufferBytes(true, 44100, 2, 14144, true);
        assertEquals(176400, stdBuf, "standard 1000ms buffer unchanged");
        assertEquals(127008, lanBuf, "LAN buffer must be 720ms (127008B @ 44.1kHz stereo) for live radio jitter headroom");
        assertTrue(lanBuf < stdBuf, "LAN buffer must remain smaller than standard 1000ms WAN ring");
        assertEquals(0, lanBuf % 4, "LAN buffer must be stereo frame-aligned");

        int stdPre = MediaPlaybackBufferPolicy.computeMediaPrebufferBytes(44100, 2, false);
        int lanPre = MediaPlaybackBufferPolicy.computeMediaPrebufferBytes(44100, 2, true);
        assertTrue(lanPre < stdPre / 2, "LAN prebuffer must be < half of standard 480ms, got " + lanPre);
        assertTrue(MediaPlaybackBufferPolicy.shouldFlushMediaPrebuffer(100, 999999, false, 320, true),
                "LAN prebuffer max wait should flush at 320ms");
        assertTrue(!MediaPlaybackBufferPolicy.shouldFlushMediaPrebuffer(100, 999999, false, 320, false),
                "standard prebuffer max wait stays 850ms");
        assertTrue(!MediaPlaybackBufferPolicy.shouldFlushMediaRebuffer(100, 999999, false, 500, true),
                "LAN rebuffer must wait beyond 490ms radio packet interval");
        assertTrue(MediaPlaybackBufferPolicy.shouldFlushMediaRebuffer(100, 999999, false, 1100, true),
                "LAN rebuffer max wait must flush at 1100ms");
    }

    private static void testPhase1R1LightingMathAndPresets() {
        // 1. HSB -> RGB sanity
        assertEquals(0xFF0000, R1LightingMath.hsbToRgb24(0.0f, 1.0f, 1.0f), "hue 0 = pure red");
        assertEquals(0x00FF00, R1LightingMath.hsbToRgb24(1.0f / 3.0f, 1.0f, 1.0f), "hue 1/3 = pure green");
        assertEquals(0x0000FF, R1LightingMath.hsbToRgb24(2.0f / 3.0f, 1.0f, 1.0f), "hue 2/3 = pure blue");
        assertEquals(0x000000, R1LightingMath.hsbToRgb24(0.5f, 1.0f, 0.0f), "brightness 0 = black");
        assertEquals("ff9e44", R1LightingMath.formatLedHexRgb(R1LightingMath.DEFAULT_AMBIENT_COLOR_RGB),
                "formatLedHexRgb must emit 6-char lowercase hex");

        // 2. Audio-reactive visualizer produces brighter RGB on loud beats than near-silence
        R1LightingMath.AudioReactiveState stQuiet = new R1LightingMath.AudioReactiveState();
        R1LightingMath.AudioReactiveState stLoud = new R1LightingMath.AudioReactiveState();
        int rgbQuiet = 0;
        int rgbLoud = 0;
        for (int i = 0; i < 5; i++) {
            rgbQuiet = stQuiet.stepRgb(-58.0, -58.0, 100, 4);
            rgbLoud = stLoud.stepRgb(-12.0, -10.0, 100, 4);
        }
        assertTrue(rgbMaxChannel(rgbLoud) > rgbMaxChannel(rgbQuiet) + 120,
                "loud beat must drive markedly brighter LEDs than quiet floor");

        // 3. Physical top button action mapping
        assertEquals(R1LightingMath.ButtonAction.INTERRUPT_OR_WAKE,
                R1LightingMath.mapTopButtonEvent(R1LightingMath.KEY_SINGLE_CLICK), "1x click = stop/wake");
        assertEquals(R1LightingMath.ButtonAction.TOGGLE_AMBIENT_LIGHT,
                R1LightingMath.mapTopButtonEvent(R1LightingMath.KEY_DOUBLE_CLICK), "2x click = ambient light");
        assertEquals(R1LightingMath.ButtonAction.TOGGLE_EXTERNAL_MEDIA,
                R1LightingMath.mapTopButtonEvent(R1LightingMath.KEY_TRIPLE_CLICK), "3x click = BT/DLNA/AirPlay");
        assertEquals(R1LightingMath.ButtonAction.TOGGLE_MIC_MUTE,
                R1LightingMath.mapTopButtonEvent(R1LightingMath.KEY_LONG_CLICK), "long click = mic mute");
        assertEquals(R1LightingMath.ButtonAction.NONE,
                R1LightingMath.mapTopButtonEvent(99), "unknown key maps to NONE");

        // 4. EQ preset fallback & values (R1 defaults to FLAT passthrough for AK7755 hardware DSP)
        assertEquals(R1LightingMath.EqPreset.DEEP_BASS, R1LightingMath.EqPreset.fromId("deep_bass"), "deep_bass lookup");
        assertEquals(R1LightingMath.EqPreset.HARMAN_VOCAL, R1LightingMath.EqPreset.fromId("harman_vocal"), "harman_vocal opt-in lookup");
        assertEquals(R1LightingMath.EqPreset.FLAT, R1LightingMath.EqPreset.fromId("unknown_preset"),
                "unknown preset falls back to flat passthrough");
        assertEquals(R1LightingMath.EqPreset.FLAT, R1LightingMath.EqPreset.fromId(null),
                "null preset falls back to flat passthrough");

        // 4b. Dot2-aligned semantic RGB voice LED mapping across all 3 R1 hardware LED channels
        R1LightingMath.VoiceLedPlan pListen = R1LightingMath.resolveVoiceLedPlan("listening", false, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_COLOR_GREEN, pListen.ch0LightId, "listening = emerald green (501)");
        assertEquals(0, pListen.ch1LightId, "listening keeps top ring off (distinct from hearing)");
        assertTrue(!pListen.musicReactive, "listening must never allow music reactivity");

        R1LightingMath.VoiceLedPlan pHear = R1LightingMath.resolveVoiceLedPlan("hearing", false, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_COLOR_GREEN, pHear.ch0LightId, "hearing = solid emerald green (501)");
        assertEquals(R1LightingMath.LIGHT_ID_WAKE_MIN, pHear.ch1LightId,
                "hearing uses real Channel-1 light 1 (NOT 503 which is mChannel=0 and preempts 501)");

        R1LightingMath.VoiceLedPlan pWake = R1LightingMath.resolveVoiceLedPlan("wake", false, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_COLOR_GREEN, pWake.ch0LightId, "wake = green (501)");
        assertEquals(R1LightingMath.LIGHT_ID_WAKE_MIN, pWake.ch1LightId, "wake = white top sweep (1)");

        R1LightingMath.VoiceLedPlan pThink = R1LightingMath.resolveVoiceLedPlan("thinking", false, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_BREATHE_BLUE, pThink.ch0LightId, "thinking = breathing deep blue (203)");

        R1LightingMath.VoiceLedPlan pSpeak = R1LightingMath.resolveVoiceLedPlan("speaking", false, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_COLOR_BLUE, pSpeak.ch0LightId,
                "speaking = vivid blue (502, avoids EchoService 204 standby & 255 external-play owner conflicts)");

        R1LightingMath.VoiceLedPlan pMusic = R1LightingMath.resolveVoiceLedPlan("music", false, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_BREATHE_BLUE, pMusic.ch0LightId,
                "music uses smooth breathing sapphire base (203) while stock visualizer runs");
        assertTrue(pMusic.musicReactive, "music enables smooth music-reactive visualizer");

        R1LightingMath.VoiceLedPlan pMusicDark = R1LightingMath.resolveVoiceLedPlan("music", false, true, false);
        assertEquals(R1LightingMath.LIGHT_ID_OFF_CH0, pMusicDark.ch0LightId, "music with ambient=off uses dark 504");
        assertTrue(!pMusicDark.musicReactive, "music with ambient=off disables reactive cycling");

        R1LightingMath.VoiceLedPlan pPaused = R1LightingMath.resolveVoiceLedPlan("paused", false, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_COLOR_AMBER, pPaused.ch0LightId, "paused = amber gold (252)");

        R1LightingMath.VoiceLedPlan pMuted = R1LightingMath.resolveVoiceLedPlan("listening", true, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_COLOR_RED, pMuted.ch0LightId, "muted overrides voice to red (500)");
        assertEquals(R1LightingMath.LIGHT_ID_DORMANT, pMuted.ch2LightId, "muted lights GPIO mute ring (100)");

        R1LightingMath.VoiceLedPlan pOff = R1LightingMath.resolveVoiceLedPlan("music", false, false, true);
        assertEquals(R1LightingMath.LIGHT_ID_BREATHE_RED_FAST, pOff.ch0LightId, "offline overrides to alert red (206)");

        R1LightingMath.VoiceLedPlan pErr = R1LightingMath.resolveVoiceLedPlan("error", false, true, true);
        assertEquals(R1LightingMath.LIGHT_ID_BREATHE_RED_FAST, pErr.ch0LightId, "error = pulsing alert red (206)");

        R1LightingMath.VoiceLedPlan pIdleBtOff = R1LightingMath.resolveVoiceLedPlan("idle", false, true, true, false);
        assertEquals(R1LightingMath.LIGHT_ID_OFF_CH0, pIdleBtOff.ch0LightId,
                "idle with Bluetooth OFF extinguishes waist ring cleanly (504 dark)");

        R1LightingMath.VoiceLedPlan pIdleBtOn = R1LightingMath.resolveVoiceLedPlan("idle", false, true, true, true);
        assertEquals(0, pIdleBtOn.ch0LightId,
                "idle with Bluetooth ON releases Channel 0 so EchoService native BT light (204/255) displays");

        R1LightingMath.VoiceLedPlan pIdleDark = R1LightingMath.resolveVoiceLedPlan("idle", false, true, false, true);
        assertEquals(R1LightingMath.LIGHT_ID_OFF_CH0, pIdleDark.ch0LightId, "idle ambient=off = dark override (504)");

        // 4c. Ensure Home Mate NEVER uses EchoService-owned IDs (204, 255, 519) or Ch0-colliding 503
        String[] allStates = new String[]{"idle", "wake", "listening", "hearing", "thinking", "speaking", "music", "paused", "error"};
        for (String st : allStates) {
            for (boolean amb : new boolean[]{true, false}) {
                for (boolean bt : new boolean[]{true, false}) {
                    R1LightingMath.VoiceLedPlan plan = R1LightingMath.resolveVoiceLedPlan(st, false, true, amb, bt);
                    assertTrue(plan.ch0LightId != R1LightingMath.LIGHT_ID_WAITING_EXTERNAL_CONNECT
                            && plan.ch0LightId != R1LightingMath.LIGHT_ID_EXTERNAL_CONNECT_PLAYING
                            && plan.ch0LightId != R1LightingMath.LIGHT_ID_PLAYING_MUSIC_EFFECT,
                            "state " + st + " must never use EchoService-owned Ch0 ID: " + plan.ch0LightId);
                    assertTrue(plan.ch1LightId == 0
                            || (plan.ch1LightId >= R1LightingMath.LIGHT_ID_WAKE_MIN
                                && plan.ch1LightId <= R1LightingMath.LIGHT_ID_WAKE_MAX),
                            "state " + st + " ch1LightId must be 0 or genuine Channel-1 (1..24), got " + plan.ch1LightId);
                }
            }
        }

        // 4d. Smooth 16-level hardware-faded music light sequencer (zero hard-cut neon color cycling)
        R1LightingMath.MusicLightSequencer seq = new R1LightingMath.MusicLightSequencer();
        int s0 = seq.step(1_000L, -34.0, -34.0, 3);
        assertTrue(s0 >= R1LightingMath.LIGHT_ID_STEP_UP_BASE && s0 < R1LightingMath.LIGHT_ID_STEP_UP_BASE + 16,
                "initial music step uses smooth 300..315 ramp, got " + s0);
        int lvl0 = seq.getCurrentLevel();
        // Rapid burst within 110ms throttle window stays steady (no flicker)
        int sThrottle = seq.step(1_050L, -8.0, -8.0, 3);
        assertEquals(s0, sThrottle, "sequencer must throttle updates inside 110ms window");
        // Loud bass swells smoothly UP (300..315) by exactly +1 level per tick for adjacent fade continuity
        int sLoud = seq.step(1_200L, -10.0, -8.0, 3);
        assertTrue(sLoud >= R1LightingMath.LIGHT_ID_STEP_UP_BASE && sLoud < R1LightingMath.LIGHT_ID_STEP_UP_BASE + 16,
                "rising energy must emit smooth step-UP 300..315, got " + sLoud);
        assertEquals(lvl0 + 1, seq.getCurrentLevel(),
                "step-UP delta must be bounded to +1 level for seamless adjacent 300..315 transitions");
        // Subsequent quiet frames decay smoothly DOWN (400..415) without hard-cutting neon colors
        int sDown = sLoud;
        for (long t = 1_400L; t <= 2_600L; t += 200L) {
            sDown = seq.step(t, -46.0, -46.0, 3);
            assertTrue((sDown >= 300 && sDown <= 315) || (sDown >= 400 && sDown <= 415) || sDown == 203,
                    "smooth sequencer must NEVER emit hard-cut solid neon colors, got " + sDown);
        }
        assertTrue(sDown >= R1LightingMath.LIGHT_ID_STEP_DOWN_BASE && sDown < R1LightingMath.LIGHT_ID_STEP_DOWN_BASE + 16,
                "decaying energy must emit smooth step-DOWN 400..415, got " + sDown);
        // Sustained silence (>2.4s below -48 dBFS) settles gently onto 1500ms-fade breathing sapphire (203)
        seq.step(6_000L, -55.0, -55.0, 3);
        int sQuiet = seq.step(8_600L, -55.0, -55.0, 3);
        assertEquals(R1LightingMath.LIGHT_ID_BREATHE_BLUE, sQuiet,
                "sustained quiet passage settles gently onto breathing sapphire (203)");
        seq.reset();
        assertEquals(R1LightingMath.LIGHT_ID_BREATHE_BLUE, seq.getCurrentLightId(), "reset returns to smooth 203");

        // 4e. Stock PlayerVisualizer loopback silent WAV header & PlayRequestInfo JSON
        byte[] wav = R1LightingMath.buildSilentWavHeader(16000, 1, 16, 32000);
        assertEquals(44, wav.length, "WAV header must be 44 bytes");
        assertEquals('R', (char) wav[0], "RIFF magic");
        assertEquals('W', (char) wav[8], "WAVE magic");
        assertEquals('d', (char) wav[36], "data chunk magic");
        String playJson = R1LightingMath.buildVisualizerPlayRequestJson("http://127.0.0.1:12345/silence.wav");
        assertTrue(playJson.contains("\"itemType\":0") && playJson.contains("http://127.0.0.1:12345/silence.wav"),
                "visualizer play JSON must carry itemType=0 and loopback URL: " + playJson);

        // 4e2. Loopback WAV HTTP Range parsing (valid 206 + out-of-range 416 safety)
        long[] rOpen = R1LightingMath.parseHttpByteRange("Range: bytes=0-", 1000L);
        assertTrue(rOpen != null && rOpen[0] == 0L && rOpen[1] == 999L, "open-ended range 0-");
        long[] rExact = R1LightingMath.parseHttpByteRange("Range: bytes=10-43", 1000L);
        assertTrue(rExact != null && rExact[0] == 10L && rExact[1] == 43L, "bounded range 10-43");
        long[] rSuffix = R1LightingMath.parseHttpByteRange("Range: bytes=-200", 1000L);
        assertTrue(rSuffix != null && rSuffix[0] == 800L && rSuffix[1] == 999L, "suffix range -200");
        assertTrue(R1LightingMath.parseHttpByteRange("Range: bytes=1000-", 1000L) == null,
                "start == totalBytes must return null (416) instead of negative Content-Length");
        assertTrue(R1LightingMath.parseHttpByteRange("Range: bytes=500-100", 1000L) == null,
                "inverted range must return null (416)");

        // 4e3. Explicit BT stop while A2DP phone is connected clears bluetoothConnected immediately
        R1LightingMath.ExternalMediaState btConnStop = new R1LightingMath.ExternalMediaState();
        btConnStop.standbyEnabled = true;
        btConnStop.onBluetoothConnected("Owner iPhone");
        btConnStop.onBluetoothPlayingChanged(true);
        assertTrue(btConnStop.bluetoothConnected && btConnStop.isExternalModeActive(), "precondition: BT connected");
        btConnStop.onExternalStopped();
        assertTrue(!btConnStop.standbyEnabled && !btConnStop.bluetoothConnected
                && !btConnStop.bluetoothPlaying && btConnStop.connectedBtDeviceName.isEmpty()
                && !btConnStop.isExternalModeActive(),
                "onExternalStopped must clear bluetoothConnected + peerName so bluetooth_set(false) confirms cleanly");

        // 4f. NorthboundSession bluetooth_sink capability gate & bluetooth_set -> bluetooth_state correlation
        final java.util.List<String> sentFrames = new java.util.ArrayList<String>();
        final boolean[] btReqSeen = new boolean[]{false, false};
        final String[] btReqTask = new String[]{""};
        homes.mymate.gateway.protocol.NorthboundSession plainSession =
                new homes.mymate.gateway.protocol.NorthboundSession(
                        "dev-phone", "Phone", "2.6.0",
                        new homes.mymate.gateway.protocol.NorthboundSession.FrameTransport() {
                            @Override public void sendJsonLine(String jsonLine) { sentFrames.add(jsonLine); }
                        },
                        new homes.mymate.gateway.protocol.NorthboundSession.BaseListener());
        assertTrue(!plainSession.getActiveCapabilities().contains("bluetooth_sink"),
                "standard Android devices must NOT advertise bluetooth_sink capability");

        sentFrames.clear();
        homes.mymate.gateway.protocol.NorthboundSession btSession =
                new homes.mymate.gateway.protocol.NorthboundSession(
                        "dev-r1", "rk322x_box", "2.6.0",
                        new homes.mymate.gateway.protocol.NorthboundSession.FrameTransport() {
                            @Override public void sendJsonLine(String jsonLine) { sentFrames.add(jsonLine); }
                        },
                        new homes.mymate.gateway.protocol.NorthboundSession.BaseListener() {
                            @Override public void onBluetoothSetRequested(boolean enabled, String taskId) {
                                btReqSeen[0] = true;
                                btReqSeen[1] = enabled;
                                btReqTask[0] = taskId;
                            }
                        });
        btSession.setBluetoothSinkSupported(true);
        btSession.setInitialBluetoothState(true, false, "", true);
        assertTrue(btSession.getActiveCapabilities().contains("bluetooth_sink"),
                "BT-sink-capable device must advertise bluetooth_sink capability");
        try {
            btSession.sendHello();
            assertTrue(sentFrames.get(0).contains("\"bluetooth_sink\""),
                    "hello frame must include bluetooth_sink when supported");
            sentFrames.clear();
            btSession.handleIncomingLine("{\"type\":\"bluetooth_set\",\"task_id\":\"B99\",\"device\":\"dev-r1\",\"enabled\":false}");
            assertTrue(btReqSeen[0] && !btReqSeen[1] && "B99".equals(btReqTask[0]),
                    "bluetooth_set must invoke listener with enabled=false and task_id=B99");
            btSession.sendBluetoothState(false, false, "", false, "core_set", "B99");
            assertTrue(sentFrames.get(0).contains("\"type\":\"bluetooth_state\"")
                    && sentFrames.get(0).contains("\"enabled\":false")
                    && sentFrames.get(0).contains("\"task_id\":\"B99\""),
                    "bluetooth_state receipt must echo task_id and enabled state: " + sentFrames.get(0));
        } catch (Exception ex) {
            throw new AssertionError("NorthboundSession bluetooth test failed: " + ex.getMessage(), ex);
        }

        // 5. Owned-light tracking prevents closing lights not opened by our process (including new RGB IDs)
        R1LightingMath.LightOwnershipTracker tracker = new R1LightingMath.LightOwnershipTracker();
        assertTrue(!tracker.markCloseIfOwned(R1LightingMath.LIGHT_ID_DORMANT),
                "must NOT close LIGHT_ID_DORMANT if never opened by our process");
        assertTrue(!tracker.markCloseIfOwned(R1LightingMath.LIGHT_ID_COLOR_PURPLE),
                "must NOT close LIGHT_ID_COLOR_PURPLE if never opened by our process");
        assertTrue(tracker.markOpen(R1LightingMath.LIGHT_ID_DORMANT),
                "first open of LIGHT_ID_DORMANT must emit OPEN");
        assertTrue(tracker.markOpen(R1LightingMath.LIGHT_ID_COLOR_PURPLE),
                "first open of LIGHT_ID_COLOR_PURPLE must emit OPEN");
        assertTrue(!tracker.markOpen(R1LightingMath.LIGHT_ID_DORMANT),
                "redundant open of already-owned LIGHT_ID_DORMANT must be suppressed");
        assertTrue(tracker.markCloseIfOwned(R1LightingMath.LIGHT_ID_DORMANT),
                "closing previously-opened LIGHT_ID_DORMANT must emit CLOSE");
        assertTrue(!tracker.markCloseIfOwned(R1LightingMath.LIGHT_ID_DORMANT),
                "second close of LIGHT_ID_DORMANT must be suppressed");
        assertTrue(tracker.markCloseIfOwned(R1LightingMath.LIGHT_ID_COLOR_PURPLE),
                "closing previously-opened LIGHT_ID_COLOR_PURPLE must emit CLOSE");

        // 6. Event-driven external receiver standby re-arm policy (zero 70s restart blips)
        assertTrue(!R1LightingMath.shouldRearmExternalReceiver(true, true, false, false, false, 100_000L, 0L),
                "must NOT re-arm while external receiver is already active");
        assertTrue(!R1LightingMath.shouldRearmExternalReceiver(false, false, false, false, false, 100_000L, 0L),
                "must NOT re-arm when standby is disabled");
        assertTrue(!R1LightingMath.shouldRearmExternalReceiver(true, false, true, false, false, 100_000L, 0L),
                "must NOT re-arm while Bluetooth is connected");
        assertTrue(!R1LightingMath.shouldRearmExternalReceiver(true, false, false, true, false, 100_000L, 0L),
                "must NOT re-arm while DLNA/AirPlay is playing");
        assertTrue(!R1LightingMath.shouldRearmExternalReceiver(true, false, false, false, true, 100_000L, 0L),
                "must NOT re-arm while paused for voice turn");
        assertTrue(!R1LightingMath.shouldRearmExternalReceiver(true, false, false, false, false, 105_000L, 100_000L),
                "must respect re-arm cooldown window");
        assertTrue(R1LightingMath.shouldRearmExternalReceiver(true, false, false, false, false, 120_000L, 100_000L),
                "must allow re-arm after receiver actually stopped and cooldown elapsed");

        // 7. ExternalMediaState: BT play -> pause / disconnect must NOT poison externalPlayerPlaying
        R1LightingMath.ExternalMediaState ext = new R1LightingMath.ExternalMediaState();
        ext.standbyEnabled = true;
        ext.onBluetoothConnected("Phone");
        ext.onBluetoothPlayingChanged(true);
        ext.onEchoMusicStateChanged(true); // stock EchoService mirrors A2DP playback state
        assertTrue(ext.isExternalPlaybackActive(), "BT playing must report playback active");
        assertEquals("BT Playing: Phone", ext.formatStatusSummary("R1"), "status while BT playing");

        // User pauses BT: playback must become inactive so a voice turn won't unpause it
        ext.onBluetoothPlayingChanged(false);
        assertTrue(!ext.isExternalPlaybackActive(),
                "pausing BT must clear external playback active even if EchoService lagged");
        assertEquals("BT Connected: Phone", ext.formatStatusSummary("R1"), "status while BT paused");

        // User resumes then disconnects BT without pausing: status must NOT lie 'DLNA / AirPlay Playing'
        // and standby re-arm must be permitted.
        ext.onBluetoothPlayingChanged(true);
        ext.onEchoMusicStateChanged(true);
        ext.onBluetoothDisconnected();
        assertTrue(!ext.isExternalPlaybackActive(), "BT disconnect must clear playback active");
        assertTrue(ext.canScheduleStandbyRearm(), "BT disconnect must allow standby re-arm");
        assertTrue(ext.shouldRearmNow(120_000L), "BT disconnect must allow re-arm policy");
        assertEquals("BT / DLNA / AirPlay Ready (R1)", ext.formatStatusSummary("R1"),
                "BT disconnect must return to standby ready summary, not DLNA/AirPlay Playing");

        // 8. AirPlay / DLNA preparing, paused, and stop lifecycle:
        //    - Preparing (EchoService opens light 255 & sets BT SCAN_MODE_NONE) must NOT trigger re-arm!
        //    - Pausing AirPlay/DLNA (playState=2 while light 255 still open) must NOT trigger watchdog kill!
        //    - Stopping AirPlay/DLNA (light 255 closes / external wait -> false) MUST clear externalPlayerPlaying
        //      and re-enable standby re-arm so BT/AirPlay/DLNA never get permanently wedged.
        R1LightingMath.ExternalMediaState air = new R1LightingMath.ExternalMediaState();
        air.standbyEnabled = true;
        air.onEchoExternalWaitChanged(true);
        // Client connects via AirPlay/DLNA (preparing): EasyPlayer enters busy (255 OPEN) before playState=1
        air.onEchoExternalClientBusyChanged(true);
        assertTrue(!air.canScheduleStandbyRearm(), "AirPlay/DLNA preparing must suppress standby re-arm");
        assertTrue(!air.shouldRearmNow(120_000L), "AirPlay/DLNA preparing must block re-arm policy");
        assertEquals("DLNA / AirPlay Connected", air.formatStatusSummary("R1"), "status while AirPlay/DLNA preparing");

        // Playback begins (playState=1)
        air.onEchoMusicStateChanged(true);
        assertTrue(air.isExternalPlaybackActive(), "AirPlay/DLNA playing must report playback active");
        assertEquals("DLNA / AirPlay Playing", air.formatStatusSummary("R1"), "status while AirPlay/DLNA playing");

        // User pauses AirPlay/DLNA (playState=2, light 255 remains open!)
        air.onEchoMusicStateChanged(false);
        assertTrue(!air.isExternalPlaybackActive(), "paused AirPlay/DLNA must not report playback active");
        assertTrue(!air.canScheduleStandbyRearm(), "paused AirPlay/DLNA must NOT be killed by BT scanMode watchdog");
        assertTrue(!air.shouldRearmNow(180_000L), "paused AirPlay/DLNA must block standby re-arm");
        assertEquals("DLNA / AirPlay Connected", air.formatStatusSummary("R1"), "status while AirPlay/DLNA paused");

        // AirPlay/DLNA stops cleanly (exitBusy closes 255, EasyPlayer emits external-wait=false without playState=0)
        air.onEchoMusicStateChanged(true);
        air.onEchoExternalClientBusyChanged(false);
        air.onEchoExternalWaitChanged(false);
        assertTrue(!air.isExternalPlaybackActive(), "AirPlay/DLNA stop must clear externalPlayerPlaying");
        assertTrue(air.canScheduleStandbyRearm(), "AirPlay/DLNA stop must re-enable standby re-arm");
        assertTrue(air.shouldRearmNow(200_000L), "AirPlay/DLNA stop must allow re-arm policy");
        assertEquals("BT / DLNA / AirPlay Ready (R1)", air.formatStatusSummary("R1"),
                "AirPlay/DLNA stop must return to standby ready summary");
    }

    private static void testPhase2LocalProvisioningSecurityPolicy() {
        String goodNonce = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
        assertTrue(LocalProvisioningPolicy.verifyPrivilegedNonce(goodNonce, goodNonce),
                "matching 32-char hex nonce must verify");
        assertTrue(!LocalProvisioningPolicy.verifyPrivilegedNonce(goodNonce, "a1b2c3d4e5f60718293a4b5c6d7e8f91"),
                "1-char mismatch must be rejected");
        assertTrue(!LocalProvisioningPolicy.verifyPrivilegedNonce("short", "short"),
                "short nonce (<16 chars) must be rejected");
        assertTrue(!LocalProvisioningPolicy.verifyPrivilegedNonce("", ""),
                "empty nonce must be rejected");
        assertTrue(!LocalProvisioningPolicy.verifyPrivilegedNonce(null, goodNonce),
                "null intent nonce must be rejected");
        assertTrue(!LocalProvisioningPolicy.verifyPrivilegedNonce(goodNonce, null),
                "null global nonce must be rejected");
        assertTrue(!LocalProvisioningPolicy.verifyPrivilegedNonce("bad nonce with spaces!!", "bad nonce with spaces!!"),
                "unsafe chars in nonce must be rejected");

        // Valid request with explicit token
        LocalProvisioningPolicy.ProvisionRequest ok = LocalProvisioningPolicy.validateRequest(
                goodNonce, goodNonce, "192.168.10.50", 8932, 8930,
                "hm1_test_token", "客厅", "android-rk322x-box-7f38", "zh", "headless_speaker",
                Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, Boolean.FALSE, "harman_vocal",
                Boolean.TRUE, "reduced");
        assertTrue(ok.valid, "valid provisioning request must pass: " + ok.errorReason);
        assertEquals("192.168.10.50", ok.coreHost, "coreHost preserved");
        assertEquals("hm1_test_token", ok.bearerToken, "explicit token preserved");
        assertEquals("客厅", ok.roomName, "room preserved");
        assertEquals("android-rk322x-box-7f38", ok.deviceId, "deviceId preserved");
        assertEquals(Boolean.TRUE, ok.gatewayVadEnabled, "gateway_vad switch preserved");
        assertEquals("reduced", ok.gatewayVadMode, "gateway_vad_mode preserved");

        // Omitted token (null) must remain null so upsertProfileAndSelect preserves existing saved token
        LocalProvisioningPolicy.ProvisionRequest omitTok = LocalProvisioningPolicy.validateRequest(
                goodNonce, goodNonce, "192.168.10.50", 8932, 8930,
                null, "书房", "", "zh", "headless_speaker", null, null, null, null, null,
                null, null);
        assertTrue(omitTok.valid, "provisioning without token must pass");
        assertEquals(null, omitTok.bearerToken, "omitted token must remain null to preserve saved host token");
        assertEquals(null, omitTok.gatewayVadEnabled, "omitted gateway_vad extra must stay null (keep current switch)");
        assertEquals("", omitTok.gatewayVadMode, "omitted gateway_vad_mode extra must stay empty (keep current mode)");

        // Unknown gateway_vad_mode never silently applies a default; it is simply not applied.
        LocalProvisioningPolicy.ProvisionRequest badVadMode = LocalProvisioningPolicy.validateRequest(
                goodNonce, goodNonce, "192.168.10.50", 8932, 8930,
                null, "客厅", "", "zh", "headless_speaker", null, null, null, null, null,
                Boolean.FALSE, "continous");
        assertTrue(badVadMode.valid, "an unknown VAD mode must not invalidate the whole provision");
        assertEquals(Boolean.FALSE, badVadMode.gatewayVadEnabled, "switch still applied");
        assertEquals("", badVadMode.gatewayVadMode, "unknown mode must be dropped, never defaulted");
        assertTrue(LocalProvisioningPolicy.isValidGatewayVadMode("triggered")
                && LocalProvisioningPolicy.isValidGatewayVadMode("reduced")
                && LocalProvisioningPolicy.isValidGatewayVadMode("continuous"),
                "the three shipped VAD modes must validate");
        assertTrue(!LocalProvisioningPolicy.isValidGatewayVadMode("always")
                && !LocalProvisioningPolicy.isValidGatewayVadMode("")
                && !LocalProvisioningPolicy.isValidGatewayVadMode(null),
                "anything else must fail the VAD mode validator");

        // Invalid host rejected even with valid nonce
        LocalProvisioningPolicy.ProvisionRequest badHost = LocalProvisioningPolicy.validateRequest(
                goodNonce, goodNonce, "javascript:alert(1)", 8932, 8930,
                "", "客厅", "", "zh", "headless_speaker", null, null, null, null, null,
                null, null);
        assertTrue(!badHost.valid, "malicious host must be rejected");

        // Pipe / control chars stripped from room & deviceId
        assertEquals("LivingRoom", LocalProvisioningPolicy.sanitizeSafeText("Living|Room\r\n", 48),
                "pipe and CR/LF must be stripped from room");
        assertEquals("r1-living_1", LocalProvisioningPolicy.sanitizeDeviceId("r1-living_1;/$! "),
                "shell metachars must be stripped from deviceId");
    }

    private static void testPhase0Api21ProcessAliveHelper() {
        assertTrue(!LocalKwsEngine.isProcessAlive(null), "null process must not be alive");
        Process aliveProc = new Process() {
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
            @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
            @Override public int waitFor() { return 0; }
            @Override public int exitValue() { throw new IllegalThreadStateException("still running"); }
            @Override public void destroy() {}
        };
        Process exitedProc = new Process() {
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
            @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
            @Override public int waitFor() { return 0; }
            @Override public int exitValue() { return 0; }
            @Override public void destroy() {}
        };
        assertTrue(LocalKwsEngine.isProcessAlive(aliveProc), "running process throwing IllegalThreadStateException must be alive");
        assertTrue(!LocalKwsEngine.isProcessAlive(exitedProc), "exited process returning 0 must not be alive");
    }

    private static void testPhase2CoreDeviceMetaRoomSync() throws Exception {
        final AtomicReference<String> capturedAuth = new AtomicReference<String>("");
        final AtomicReference<String> capturedBody = new AtomicReference<String>("");
        final AtomicReference<String> capturedPath = new AtomicReference<String>("");
        final java.util.concurrent.atomic.AtomicInteger getStatus = new java.util.concurrent.atomic.AtomicInteger(200);
        final AtomicReference<String> storedRoom = new AtomicReference<String>("");
        final java.util.concurrent.atomic.AtomicInteger putCount = new java.util.concurrent.atomic.AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/api/v0/device-meta", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                String method = ex.getRequestMethod();
                String path = ex.getRequestURI().getPath();
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                if ("GET".equals(method)) {
                    int st = getStatus.get();
                    if (st != 200) {
                        ex.sendResponseHeaders(st, -1);
                        ex.close();
                        return;
                    }
                    String json = "{\"meta\":{\"android-rk322x-box-7f38\":{\"name\":\"客厅斐讯R1\",\"room\":\"" + storedRoom.get() + "\"}}}";
                    byte[] body = json.getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                    return;
                }
                if ("PUT".equals(method)) {
                    putCount.incrementAndGet();
                    if (!"Bearer hm1_test_tok".equals(auth)) {
                        byte[] err = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(401, err.length);
                        ex.getResponseBody().write(err);
                        ex.close();
                        return;
                    }
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[512];
                    int n;
                    while ((n = ex.getRequestBody().read(buf)) > 0) {
                        baos.write(buf, 0, n);
                    }
                    capturedAuth.set(auth);
                    capturedPath.set(path);
                    capturedBody.set(new String(baos.toByteArray(), StandardCharsets.UTF_8));
                    Map<String, Object> parsed = MiniJson.parseObject(capturedBody.get());
                    if (parsed.get("room") instanceof String) {
                        storedRoom.set((String) parsed.get("room"));
                    }
                    byte[] ok = "{\"state\":\"applied\"}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, ok.length);
                    ex.getResponseBody().write(ok);
                    ex.close();
                    return;
                }
                ex.sendResponseHeaders(405, -1);
                ex.close();
            }
        });
        server.start();
        try {
            // 1. Authorized PUT with displayName=null preserves existing custom name from GET /api/v0/device-meta
            CoreApiClient.ActionOutcome ok = CoreApiClient.updateDeviceMetaWithResult(
                    "127.0.0.1", port, "android-rk322x-box-7f38", null, "客厅", "hm1_test_tok", null);
            assertTrue(ok.ok && ok.httpCode == 200, "device-meta PUT with valid Bearer token must succeed");
            assertEquals("/api/v0/device-meta/android-rk322x-box-7f38", capturedPath.get(), "device-meta path");
            assertEquals("Bearer hm1_test_tok", capturedAuth.get(), "Bearer auth header");
            Map<String, Object> sent = MiniJson.parseObject(capturedBody.get());
            assertEquals("客厅斐讯R1", sent.get("name"), "existing custom name must be preserved");
            assertEquals("客厅", sent.get("room"), "room must be synced to Core");

            // 2. Already-synced room on LAN-exempt Core (GET 200, PUT 401) short-circuits cleanly without PUT
            int putsBeforeShortCircuit = putCount.get();
            CoreApiClient.ActionOutcome already = CoreApiClient.updateDeviceMetaWithResult(
                    "127.0.0.1", port, "android-rk322x-box-7f38", null, "客厅", "", null);
            assertTrue(already.ok && already.httpCode == 200, "already-synced room must short-circuit as success");
            assertTrue(putCount.get() == putsBeforeShortCircuit, "already-synced room must not issue redundant PUT");

            // 3. Unauthorized PUT for a DIFFERENT room fails cleanly with HTTP 401
            CoreApiClient.ActionOutcome unauth = CoreApiClient.updateDeviceMetaWithResult(
                    "127.0.0.1", port, "android-rk322x-box-7f38", null, "书房", "", null);
            assertTrue(!unauth.ok && unauth.httpCode == 401, "missing Bearer token must return 401 failure");

            // 4. Transient GET 500 must abort WITHOUT issuing a destructive PUT that wipes custom speaker name
            getStatus.set(500);
            int putsBeforeErr = putCount.get();
            CoreApiClient.ActionOutcome getFail = CoreApiClient.updateDeviceMetaWithResult(
                    "127.0.0.1", port, "android-rk322x-box-7f38", null, "书房", "hm1_test_tok", null);
            assertTrue(!getFail.ok && getFail.httpCode == 500, "transient GET 500 must fail with 500");
            assertTrue(putCount.get() == putsBeforeErr, "transient GET 500 must never send PUT with empty name");
        } finally {
            server.stop(0);
        }
    }

    private static byte[] makeSinePcm(int samples, double freqHz, int amplitude) {
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            short v = (short) Math.round(amplitude * Math.sin(2.0 * Math.PI * freqHz * i / 16000.0));
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return pcm;
    }

    private static float maxAbs(float[] arr) {
        float m = 0f;
        for (float v : arr) {
            m = Math.max(m, Math.abs(v));
        }
        return m;
    }

    private static int rgbMaxChannel(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return Math.max(r, Math.max(g, b));
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }
}
