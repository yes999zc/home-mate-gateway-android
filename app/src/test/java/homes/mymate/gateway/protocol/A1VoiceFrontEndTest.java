package homes.mymate.gateway.protocol;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A1 R1 voice front-end tests (Android issue {@code #40}):
 * per-class keyword handling (Contract v0.33), the retreat self-hear guard, the block-aligned
 * gateway Silero VAD wire contract ({@code vad_speech} + {@code gateway_vad}), the duplex
 * single-writer fix, Core {@code audio_eq} with honest receipts, and the provisioned stable
 * device id resolution.
 */
public final class A1VoiceFrontEndTest {

    private static final class MockTransport implements NorthboundSession.FrameTransport {
        final List<Map<String, Object>> sentFrames = new ArrayList<Map<String, Object>>();

        @Override
        public void sendJsonLine(String jsonLine) {
            sentFrames.add(MiniJson.parseObject(jsonLine));
        }

        Map<String, Object> findLastByType(String type) {
            for (int i = sentFrames.size() - 1; i >= 0; i--) {
                Map<String, Object> f = sentFrames.get(i);
                if (type.equals(f.get("type"))) {
                    return f;
                }
            }
            return null;
        }

        List<Map<String, Object>> allByType(String type) {
            List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
            for (Map<String, Object> f : sentFrames) {
                if (type.equals(f.get("type"))) {
                    out.add(f);
                }
            }
            return out;
        }
    }

    /** Records the decision-side effects so assertions stay declarative. */
    private static final class RecordingHost implements KeywordHitHandler.Host {
        boolean connected = true;
        String state = "idle";
        boolean activeState;
        boolean beginHintCalled;
        boolean resumeCalled;
        int keywordFacts;
        int flushedFacts;
        boolean retreatLocalExit;
        boolean retreatFactOnly;
        String lastSelfHeard;
        String lastWireClass;
        boolean transcriptWindowOpened;
        boolean revertArmed;
        boolean revertDone;
        String revertState;

        @Override
        public boolean connected() {
            return connected;
        }

        @Override
        public String localState() {
            return state;
        }

        @Override
        public boolean isActiveState(String s) {
            return activeState;
        }

        @Override
        public void beginVoiceTurnHint() {
            beginHintCalled = true;
            state = "listening";
        }

        @Override
        public void sendKeywordFact(LocalKwsEngine.KwsEvent hit, double rmsDbfs, boolean selfHeard,
                                    String wireClass, boolean withPrerollFlush) {
            keywordFacts++;
            if (withPrerollFlush) {
                flushedFacts++;
            }
            lastSelfHeard = String.valueOf(selfHeard);
            lastWireClass = wireClass;
        }

        @Override
        public void retreatLocalExit(LocalKwsEngine.KwsEvent hit, double rmsDbfs, boolean selfHeard, String wireClass) {
            retreatLocalExit = true;
            lastSelfHeard = String.valueOf(selfHeard);
            lastWireClass = wireClass;
        }

        @Override
        public void retreatFactOnly(LocalKwsEngine.KwsEvent hit, double rmsDbfs, boolean selfHeard, String wireClass) {
            retreatFactOnly = true;
            lastSelfHeard = String.valueOf(selfHeard);
            lastWireClass = wireClass;
        }

        @Override
        public void openTranscriptConfirmWindow(long durationMs) {
            transcriptWindowOpened = true;
        }

        @Override
        public void armWakeConfirmRevert(String preHitState, long delayMs) {
            revertArmed = true;
            revertState = preHitState;
        }

        @Override
        public void revertVoiceTurnHint(String preHitState) {
            revertDone = true;
            state = preHitState;
        }

        @Override
        public void onHandled(KeywordHitHandler.Decision d, LocalKwsEngine.KwsEvent hit) {
        }
    }

    private static LocalKwsEngine.KwsEvent hit(String keyword, String tier) {
        return new LocalKwsEngine.KwsEvent("keyword", keyword, 5L, 12L, 700L, 90L,
                tier, Boolean.TRUE, false, 0.22, 3.0, "", System.currentTimeMillis());
    }

    public static void main(String[] args) throws Exception {
        testKeywordClassPolicy();
        testKeywordHitHandlerPerClassBehaviour();
        testRetreatGuardTwoVetoRule();
        testLocalVadEngineModesWatchdogAndBenchmark();
        testVadSpeechWireContractAndPrerollCarry();
        testVadPrerollBackfillOnWakeFlush();
        testVadConcurrencyStress();
        testGatewayVadHelloCapabilityAndFacts();
        testDuplexSingleWriterFix();
        testAudioEqHonestReceipts();
        testKwsDeployIntentsAndKeywordClassOnFact();
        testRetreatFactCarriesSelfHeardClassAndOverlap();
        testProvisionedDeviceIdResolution();
        System.out.println("PASS: All 13 A1VoiceFrontEndTest suites passed.");
    }

    // ------------------------------------------------------------------
    // 1. KeywordClassPolicy (Contract v0.33 wire vocabulary)
    // ------------------------------------------------------------------
    private static void testKeywordClassPolicy() throws Exception {
        assertEquals("wake", KeywordClassPolicy.classForIntent("wake"));
        assertEquals("shortcut", KeywordClassPolicy.classForIntent("pause"));
        assertEquals("shortcut", KeywordClassPolicy.classForIntent("continue"));
        assertEquals("shortcut", KeywordClassPolicy.classForIntent("next"));
        assertEquals("shortcut", KeywordClassPolicy.classForIntent("stop"));
        assertEquals("retreat", KeywordClassPolicy.classForIntent("retreat"));
        assertTrue(KeywordClassPolicy.classForIntent("banana") == null, "unknown intent -> null class");
        assertTrue(KeywordClassPolicy.classForIntent(null) == null, "null intent -> null class");

        Map<String, String> intents = KeywordClassPolicy.parseIntents(Arrays.asList(
                (Object) Arrays.asList("你好小瑞", "wake"),
                Arrays.asList("暂停播放", "pause"),
                Arrays.asList("退下", "retreat")));
        assertEquals(3L, intents.size());
        assertEquals("pause", KeywordClassPolicy.intentForWord("暂停播放", intents));
        assertEquals("wake", KeywordClassPolicy.classForHit("你好小瑞", intents, false));
        assertEquals("shortcut", KeywordClassPolicy.classForHit("暂停播放", intents, false));
        assertEquals("retreat", KeywordClassPolicy.classForHit("退下", intents, true));
        // A word known only through the local-exit set (no intents entry) is declared `exit`.
        assertEquals("exit", KeywordClassPolicy.classForHit("退一下吧", intents, true));
        assertTrue(KeywordClassPolicy.classForHit("开放问题", intents, false) == null,
                "unknown word carries no class (field is additive)");
        // Object shape {word: intent} and tab-separated lines also parse.
        Map<String, Object> objShape = new LinkedHashMap<String, Object>();
        objShape.put("下一首", "next");
        assertEquals(1L, KeywordClassPolicy.parseIntents(objShape).size());
        assertEquals(1L, KeywordClassPolicy.parseIntents(Arrays.asList((Object) "下一首\tnext")).size());
        assertTrue(KeywordClassPolicy.parseIntents(null).isEmpty(), "null intents -> empty map, never null");
        assertTrue(KeywordClassPolicy.isShortcutClass("shortcut"), "isShortcutClass");
        assertTrue(KeywordClassPolicy.isRetreatClass("exit"), "exit normalizes to retreat");
    }

    // ------------------------------------------------------------------
    // 2. KeywordHitHandler per-class behaviour (root cause: shortcut != wake)
    // ------------------------------------------------------------------
    private static void testKeywordHitHandlerPerClassBehaviour() throws Exception {
        Map<String, String> intents = KeywordClassPolicy.parseIntents(Arrays.asList(
                (Object) Arrays.asList("你好小瑞", "wake"),
                Arrays.asList("暂停播放", "pause"),
                Arrays.asList("退下", "retreat")));
        RetreatGuard.Evidence idle = RetreatGuard.IDLE;

        // SHORTCUT (pause, healthy echo, nothing playing): fact only. NO listening hint, NO
        // external-player pause (onVoiceTurnStarted), NO preroll flush, NO confirm window.
        RecordingHost host = new RecordingHost();
        KeywordHitHandler.Decision d = KeywordHitHandler.decide(
                hit("暂停播放", "real"), intents, false, true, true, idle, -60.0);
        assertEquals("FACT_ONLY", d.action.name());
        assertEquals("shortcut", d.wireClass);
        assertFalse(d.enterListening, "shortcut must not enter listening");
        assertFalse(d.flushPreroll, "shortcut must not flush preroll");
        assertFalse(d.openTranscriptConfirm, "held pause impossible without media");
        KeywordHitHandler.apply(d, hit("暂停播放", "real"), host);
        assertFalse(host.beginHintCalled, "no voice-turn hint for a shortcut");
        assertEquals(1L, host.keywordFacts);
        assertEquals(0L, host.flushedFacts, "shortcut fact is sent WITHOUT preroll flush");

        // PAUSE during media, self-heard: Core may hold it for the ASR transcript (4 s window);
        // the gateway opens a bounded uplink window without any visible state change.
        RetreatGuard.Evidence mediaSelfHeard = evidenceFor(false, true, false, true, -120.0, -50.0, true, false);
        d = KeywordHitHandler.decide(
                hit("暂停播放", "real"), intents, false, true, false, mediaSelfHeard, -60.0);
        assertTrue(d.openTranscriptConfirm, "held pause (media + self-heard/unhealthy echo) opens the confirm window");
        assertFalse(d.enterListening, "still no voice turn");
        KeywordHitHandler.apply(d, hit("暂停播放", "real"), host);
        assertTrue(host.transcriptWindowOpened, "host opened the bounded uplink window");

        // WAKE: optimistic hint + preroll flush (today's behaviour, now only for wake class).
        d = KeywordHitHandler.decide(hit("你好小瑞", "real"), intents, false, true, true, idle, -60.0);
        assertEquals("WAKE", d.action.name());
        assertTrue(d.enterListening, "wake enters listening");
        assertTrue(d.flushPreroll, "wake flushes preroll");
        assertFalse(d.armRevert, "known wake never arms the revert");
        KeywordHitHandler.apply(d, hit("你好小瑞", "real"), host);
        assertTrue(host.beginHintCalled, "wake hints the voice turn");
        assertEquals(1L, host.flushedFacts, "wake fact flushes preroll ahead of it");

        // UNKNOWN WORD (older Core without an intents map): wake pending Core's answer,
        // revert armed so an ignored hit undoes the hint after 2.5 s.
        d = KeywordHitHandler.decide(hit("开放问题", "real"), null, false, true, true, idle, -60.0);
        assertEquals("WAKE_PENDING", d.action.name());
        assertTrue(d.wireClass == null, "unknown word carries no class");
        assertTrue(d.armRevert, "unknown word arms the 2.5 s revert");
        KeywordHitHandler.apply(d, hit("开放问题", "real"), host);
        assertTrue(host.revertArmed, "revert armed for an unconfirmed hint");

        // SUSPECT tier: fact only, whatever the class would say (acoustic tier wins).
        d = KeywordHitHandler.decide(hit("你好小瑞", "suspect"), intents, false, true, true, idle, -60.0);
        assertEquals("FACT_ONLY", d.action.name());
        assertFalse(d.enterListening, "suspect never enters listening");

        // RETREAT allowed (media-only playback: music cannot say the phrase).
        RetreatGuard.Evidence mediaOnly = evidenceFor(false, true, false, false, -120.0, -50.0, false, false);
        d = KeywordHitHandler.decide(hit("退下", "real"), intents, true, true, true, mediaOnly, -60.0);
        assertEquals("RETREAT", d.action.name());
        assertTrue(d.localExit, "media-only retreat may cut locally");
        assertFalse(d.selfHeard, "media-only retreat is not self-heard");
        KeywordHitHandler.apply(d, hit("退下", "real"), host);
        assertTrue(host.retreatLocalExit, "guard-allowed retreat cuts locally");

        // RETREAT vetoed (our own voice output live, echo path untrusted, no near-end speech).
        RetreatGuard.Evidence vetoed = evidenceFor(true, false, false, false, -120.0, -50.0, true, true);
        d = KeywordHitHandler.decide(hit("退下", "real"), intents, true, true, true, vetoed, -60.0);
        assertFalse(d.localExit, "suspected self-hear vetoes the local exit");
        assertTrue(d.selfHeard, "the fact carries the TRUE self_heard so Core can veto too");
        KeywordHitHandler.apply(d, hit("退下", "real"), host);
        assertTrue(host.retreatFactOnly, "vetoed retreat forwards the fact only");
    }

    // ------------------------------------------------------------------
    // 3. RetreatGuard: the Linux two-veto rule port
    // ------------------------------------------------------------------
    private static void testRetreatGuardTwoVetoRule() throws Exception {
        Set<String> exitWords = new java.util.HashSet<String>(Arrays.asList("退下", "退下吧", "停止播放"));
        // Meaning veto first: only exit-set words may cut.
        assertFalse(RetreatGuard.localExitAllowed("暂停播放", exitWords, false, true, -120.0),
                "a non-exit word never cuts, whatever the acoustics say");
        // Not suspected -> allowed immediately; suspected during media-only -> still allowed.
        assertTrue(RetreatGuard.localExitAllowed("退下", exitWords, false, false, -120.0), "not suspected -> exit");
        assertTrue(RetreatGuard.localExitAllowed("退下", exitWords, true, true, -120.0),
                "media-only playback: music cannot say the phrase");
        // Suspected during voice playback without near-end dominance -> NOT allowed (fail closed).
        assertFalse(RetreatGuard.localExitAllowed("退下", exitWords, true, false, -120.0),
                "suspected self-hear without near-end dominance vetoes the exit");
        // Near-end dominance (post-ref >= -4 dB) overrules the suspicion.
        assertTrue(RetreatGuard.localExitAllowed("退下", exitWords, true, false, -3.5),
                "near-end dominance overrules");

        // isEchoPathMeasuredLocked: enabled-but-unconverged is NOT cancelling (the 2.5.1 bug
        // treated erle>=3 alone as cancelling; without a delay lock ERLE is reported as 0).
        assertFalse(RetreatGuard.isEchoPathMeasuredLocked(false, 20.0), "unlocked: not cancelling");
        assertFalse(RetreatGuard.isEchoPathMeasuredLocked(true, 2.0), "locked but <3 dB ERLE: not cancelling");
        assertTrue(RetreatGuard.isEchoPathMeasuredLocked(true, 5.0), "locked + ERLE: measured cancelling path");

        // isSelfHeardHint needs positive evidence: live playback + untrusted path + mic never
        // came within 15 dB of the reference over the window.
        assertFalse(RetreatGuard.isSelfHeardHint(false, false, -20.0), "no playback: not self-heard");
        assertFalse(RetreatGuard.isSelfHeardHint(true, true, -20.0), "trusted canceller removes the echo");
        assertFalse(RetreatGuard.isSelfHeardHint(true, false, -10.0), "mic within 15 dB: near end, not echo");
        assertTrue(RetreatGuard.isSelfHeardHint(true, false, -20.0), "quiet mic under loud ref: echo");

        // PostRefMarginTracker: requires a live, fresh reference; TTS inter-word pauses must not
        // fake a positive margin (240 ms peak hold), and reset when playback stops.
        RetreatGuard.PostRefMarginTracker tracker = new RetreatGuard.PostRefMarginTracker();
        assertEquals(-120.0, tracker.observe(false, true, -20.0, -30.0), "no playback -> no evidence");
        assertEquals(-120.0, tracker.observe(true, false, -20.0, -30.0), "reference not locked -> no evidence");
        double m1 = tracker.observe(true, true, -20.0, -18.0);
        assertTrue(m1 > 0.0, "live ref + loud post -> positive margin");
        // Reference drops (inter-word pause) but the 240 ms hold keeps the margin sane.
        double m2 = tracker.observe(true, true, -90.0, -19.0);
        assertTrue(m2 > 0.0, "peak hold survives a short reference dip");
        assertEquals(-120.0, tracker.observe(false, true, -90.0, -19.0), "playback stopped -> reset");

        // evaluate(): voice live + echo-only (post always below ref) -> suspected + self-heard.
        RetreatGuard guard = new RetreatGuard();
        long t0 = 1_000_000L;
        for (int i = 0; i < 8; i++) {
            guard.onCaptureBlock(-35.0, Double.NaN, -18.0, -60.0, true, true, t0 + i * 80L);
        }
        RetreatGuard.Evidence ev = guard.evaluate(true, false, t0 + 8 * 80L);
        assertTrue(ev.localExitSuspected, "echo-only under live voice fails closed (suspected)");
        assertTrue(ev.selfHeard, "quiet post under loud ref is the self-heard hint");
        assertFalse(ev.localExitAllowed(true), "the veto holds");

        // Near-end speech blocks (snr/residual tests) overrule the suspicion.
        RetreatGuard guard2 = new RetreatGuard();
        for (int i = 0; i < 8; i++) {
            // post=-6: snr = -6-(-50) = 44 dB, residual = -6-(-18) = +12 dB -> near end.
            guard2.onCaptureBlock(-6.0, -6.0, -18.0, -50.0, true, true, t0 + i * 80L);
        }
        RetreatGuard.Evidence ev2 = guard2.evaluate(true, false, t0 + 8 * 80L);
        assertTrue(ev2.nearEndPresent, "loud post over the reference is near-end speech");
        assertFalse(ev2.localExitSuspected, "trusted path + near end -> not suspected");
        assertTrue(ev2.localExitAllowed(true), "a real person saying the word cuts locally");
    }

    // ------------------------------------------------------------------
    // 4. LocalVadEngine: budget-safe modes, watchdog, benchmark hook
    // ------------------------------------------------------------------
    private static void testLocalVadEngineModesWatchdogAndBenchmark() throws Exception {
        assertEquals("triggered", LocalVadEngine.DEFAULT_MODE.id,
                "DEFAULT must be the budget-safe TRIGGERED mode (idle CPU unchanged)");
        assertEquals(LocalVadEngine.Mode.TRIGGERED, LocalVadEngine.Mode.fromId("Triggered ", null));
        assertEquals(LocalVadEngine.Mode.CONTINUOUS, LocalVadEngine.Mode.fromId("continuous", null));
        assertEquals(LocalVadEngine.Mode.TRIGGERED, LocalVadEngine.Mode.fromId("nonsense", LocalVadEngine.DEFAULT_MODE));

        final boolean[] called = {false};
        LocalVadEngine.Scorer countingScorer = new LocalVadEngine.Scorer() {
            @Override
            public boolean accept(float[] samples, int count) {
                called[0] = true;
                return true;
            }

            @Override
            public boolean empty() {
                return true;
            }

            @Override
            public void pop() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void reset() {
            }

            @Override
            public void release() {
            }
        };

        // No scorer -> no decisions.
        LocalVadEngine engine = new LocalVadEngine();
        assertTrue(engine.processBlock(new byte[2560], 1000L, true) == null, "no scorer -> null decision");
        assertTrue(engine.benchmark(4, 2560) == null, "benchmark without a scorer -> null");

        engine.publish(countingScorer);
        assertEquals("triggered", engine.getMode().id);

        // TRIGGERED skips blocks while the uplink is closed (zero idle cost) and resets the gap.
        assertTrue(engine.processBlock(new byte[2560], 1000L, false) == null,
                "TRIGGERED must skip a block that is not wanted");
        assertEquals(1L, engine.stats().skippedMode);
        assertFalse(called[0], "scorer must NOT run for a skipped block");
        // ...and runs when the trigger window is open.
        assertTrue(Boolean.TRUE.equals(engine.processBlock(new byte[2560], 1100L, true)),
                "TRIGGERED runs a wanted block");
        assertTrue(called[0], "scorer ran for the wanted block");
        assertTrue(engine.isReady(), "engine ready after publish");

        // CONTINUOUS runs every block.
        engine.setMode(LocalVadEngine.Mode.CONTINUOUS);
        assertTrue(Boolean.TRUE.equals(engine.processBlock(new byte[2560], 1200L, false)),
                "CONTINUOUS runs every block regardless of the gate");

        // Gap reset: a >GAP_RESET_MS gap between consecutive RUNS resets the model state
        // (stats.resets++) — a skipped/gated stretch must never be mistaken for silence.
        long resetsBefore = engine.stats().resets;
        assertTrue(Boolean.TRUE.equals(engine.processBlock(new byte[2560], 1700L, false)),
                "CONTINUOUS runs the block after a 500 ms gap");
        assertEquals(resetsBefore + 1L, engine.stats().resets, "gap > GAP_RESET_MS resets the model");

        // REDUCED runs every REDUCED_RATE_DIVISOR-th block.
        engine.setMode(LocalVadEngine.Mode.REDUCED);
        long before = engine.stats().decisions;
        assertTrue(engine.processBlock(new byte[2560], 2000L, false) == null, "REDUCED skips odd blocks");
        assertTrue(Boolean.TRUE.equals(engine.processBlock(new byte[2560], 2080L, false)),
                "REDUCED runs the Nth block");
        assertEquals(before + 1L, engine.stats().decisions);

        // Watchdog: 3 consecutive slow calls (>40 ms) trip the pause; the 4th block is dropped.
        LocalVadEngine slowEngine = new LocalVadEngine();
        LocalVadEngine.Scorer slowScorer = new LocalVadEngine.Scorer() {
            @Override
            public boolean accept(float[] samples, int count) {
                try {
                    Thread.sleep(45L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }

            @Override
            public boolean empty() {
                return true;
            }

            @Override
            public void pop() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void reset() {
            }

            @Override
            public void release() {
            }
        };
        slowEngine.publish(slowScorer);
        slowEngine.setMode(LocalVadEngine.Mode.CONTINUOUS);
        long base = 10_000L;
        long tripsBefore = slowEngine.stats().watchdogTrips;
        Boolean r1 = slowEngine.processBlock(new byte[2560], base, false);
        Boolean r2 = slowEngine.processBlock(new byte[2560], base + 100L, false);
        Boolean r3 = slowEngine.processBlock(new byte[2560], base + 200L, false);
        assertEquals(tripsBefore + 1L, slowEngine.stats().watchdogTrips, "3 consecutive slow calls = 1 trip");
        assertTrue(r1 != null && r2 != null, "the first two slow calls still decide");
        assertTrue(r3 == null, "the tripping (3rd consecutive slow) call's decision is dropped");
        // Model sha gate refuses everything but the pinned file.
        assertFalse(LocalVadEngine.isPinnedModel(null), "null model refused");
    }

    // ------------------------------------------------------------------
    // 5. vad_speech wire contract + per-block preroll carry
    // ------------------------------------------------------------------
    private static void testVadSpeechWireContractAndPrerollCarry() throws Exception {
        MockTransport tx = new MockTransport();
        NorthboundSession session = new NorthboundSession(
                "android-vad-1", "R1", "2.6.0", tx, new NorthboundSession.BaseListener());
        session.handleIncomingLine("{\"type\":\"mic_session\",\"device\":\"android-vad-1\",\"action\":\"start\"}");
        byte[] pcm = makeSinePcm(1280, 440.0, 2000);

        // Non-null decision -> the field is on the frame; null -> the field is ABSENT
        // (absent means "unknown for this block"; Core energy fallback, byte-identical old wire).
        session.sendAudioChunkAndPresence(pcm, -50.0, -70.0, null, Boolean.TRUE);
        Map<String, Object> chunk1 = tx.findLastByType("audio_chunk");
        assertTrue(Boolean.TRUE.equals(chunk1.get("vad_speech")), "vad_speech true is written");
        session.sendAudioChunkAndPresence(pcm, -50.0, -70.0, null, Boolean.FALSE);
        Map<String, Object> chunk2 = tx.findLastByType("audio_chunk");
        assertTrue(Boolean.FALSE.equals(chunk2.get("vad_speech")), "vad_speech false is written");
        session.sendAudioChunkAndPresence(pcm, -50.0, -70.0, null, null);
        Map<String, Object> chunk3 = tx.findLastByType("audio_chunk");
        assertFalse(chunk3.containsKey("vad_speech"), "null decision omits the field entirely");

        // Per-block carry through the idle preroll ring: with local KWS ready and the device
        // idle, gated blocks keep their OWN decision; the flush after the wake keyword sends
        // each block with the decision computed for THAT block (never the newest one).
        tx.sentFrames.clear();
        NorthboundSession gated = new NorthboundSession(
                "android-vad-2", "R1", "2.6.0", tx, new NorthboundSession.BaseListener());
        gated.handleIncomingLine("{\"type\":\"mic_session\",\"device\":\"android-vad-2\",\"action\":\"start\"}");
        gated.setLocalOfflineKwsReady(true);
        long now = System.currentTimeMillis();
        assertTrue(!gated.sendAudioChunkWithGate(pcm, -50.0, -70.0, false, now, null, Boolean.TRUE),
                "idle block must buffer in the preroll ring");
        assertTrue(!gated.sendAudioChunkWithGate(pcm, -50.0, -70.0, false, now + 80L, null, Boolean.FALSE),
                "idle block must buffer in the preroll ring");
        assertTrue(!gated.sendAudioChunkWithGate(pcm, -50.0, -70.0, false, now + 160L, null, null),
                "idle block must buffer in the preroll ring");
        int flushed = gated.notifyWakeForUplinkAndFlushPreroll(now + 400L);
        assertEquals(3L, flushed, "all three preroll blocks flush on wake");
        List<Map<String, Object>> chunks = tx.allByType("audio_chunk");
        assertEquals(3L, chunks.size());
        assertTrue(Boolean.TRUE.equals(chunks.get(0).get("vad_speech")), "first block carries its own TRUE decision");
        assertTrue(Boolean.FALSE.equals(chunks.get(1).get("vad_speech")), "second block carries its own FALSE decision");
        assertFalse(chunks.get(2).containsKey("vad_speech"), "third block carries NO decision");
    }

    // ------------------------------------------------------------------
    // 5b. P1-2: idle-cached preroll frames get vad_speech BACKFILLED at flush time
    // (TRIGGERED idle runs zero inference; the flush scores each null block exactly once,
    // chronologically, watchdog-honouring) so the R1 core's first segment keeps neural VAD.
    // ------------------------------------------------------------------
    private static void testVadPrerollBackfillOnWakeFlush() throws Exception {
        final AtomicInteger inferenceCalls = new AtomicInteger(0);
        LocalVadEngine engine = new LocalVadEngine();
        engine.publish(new LocalVadEngine.Scorer() {
            @Override
            public boolean accept(float[] samples, int count) {
                inferenceCalls.incrementAndGet();
                return true;
            }

            @Override
            public boolean empty() {
                return true;
            }

            @Override
            public void pop() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void reset() {
            }

            @Override
            public void release() {
            }
        });
        // Default mode is TRIGGERED: an idle (gate-closed) capture block must stay inference-free.
        assertTrue(engine.processBlock(new byte[2560], 1000L, false) == null,
                "TRIGGERED idle block has no decision");
        assertEquals(0L, inferenceCalls.get(), "idle gate keeps inference off");

        MockTransport tx = new MockTransport();
        NorthboundSession session = new NorthboundSession(
                "android-vad-bf", "R1", "2.6.0", tx, new NorthboundSession.BaseListener());
        session.attachLocalVadEngine(engine);
        session.handleIncomingLine("{\"type\":\"mic_session\",\"device\":\"android-vad-bf\",\"action\":\"start\"}");
        session.setLocalOfflineKwsReady(true);
        long now = System.currentTimeMillis();
        long resetsBefore = engine.stats().resets;
        long skippedBefore = engine.stats().skippedMode;
        for (int i = 0; i < 5; i++) {
            Boolean d = engine.processBlock(new byte[2560], now + i * 80L, false);
            assertTrue(d == null, "TRIGGERED idle must not decide (block " + i + ")");
            assertFalse(session.sendAudioChunkWithGate(new byte[2560], -50.0, -70.0, false, now + i * 80L, null, d),
                    "idle block must buffer in the preroll ring");
        }
        assertEquals(0L, inferenceCalls.get(),
                "idle-caching 5 preroll frames ran ZERO inference (budget preserved)");
        assertEquals(skippedBefore + 5L, engine.stats().skippedMode,
                "every idle block counted as mode-skipped");

        int flushed = session.flushPrerollAndSendKwsKeywordFact(
                now + 500L, hit("你好小瑞", "real"), -50.0, false);
        assertEquals(5L, flushed, "all five preroll blocks flush on the wake");
        List<Map<String, Object>> chunks = tx.allByType("audio_chunk");
        assertEquals(5L, chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            assertTrue(chunks.get(i).containsKey("vad_speech"),
                    "every flushed preroll audio_chunk carries vad_speech (block " + i + ")");
            assertTrue(Boolean.TRUE.equals(chunks.get(i).get("vad_speech")),
                    "backfilled verdict matches the scorer (block " + i + ")");
        }
        assertNotNull(tx.findLastByType("keyword"), "wake keyword fact still rides after preroll");
        assertEquals(5L, inferenceCalls.get(),
                "flush backfilled exactly one inference per buffered block");
        assertEquals(resetsBefore, engine.stats().resets,
                "approximate 80 ms flush timestamps must NOT trip the gap reset");

        // The watchdog pause still governs backfill: one call over WATCHDOG_SINGLE_CALL_MS trips
        // immediately; three such calls pause inference for WATCHDOG_PAUSE_MS.
        LocalVadEngine slowEngine = new LocalVadEngine();
        slowEngine.publish(new LocalVadEngine.Scorer() {
            @Override
            public boolean accept(float[] samples, int count) {
                try {
                    Thread.sleep(LocalVadEngine.WATCHDOG_SINGLE_CALL_MS + 5L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }

            @Override
            public boolean empty() {
                return true;
            }

            @Override
            public void pop() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void reset() {
            }

            @Override
            public void release() {
            }
        });
        slowEngine.setMode(LocalVadEngine.Mode.CONTINUOUS);
        long base = 50_000L;
        slowEngine.processBlock(new byte[2560], base, false);
        slowEngine.processBlock(new byte[2560], base + 100L, false);
        slowEngine.processBlock(new byte[2560], base + 200L, false); // 3rd trip -> 30 s pause
        assertEquals(3L, slowEngine.stats().watchdogTrips, "three over-budget calls trip three times");
        assertTrue(slowEngine.scorePrerollBlock(new byte[2560], base + 1000L) == null,
                "scorePrerollBlock honours the watchdog pause");
        assertEquals(1L, slowEngine.stats().skippedPaused, "the paused backfill block is counted");

        // Budget cap: on slow 32-bit CPUs (e.g. RK3229 R1), synchronous preroll VAD backfill must
        // stop once PREROLL_VAD_BACKFILL_BUDGET_MS is spent so `keyword` is never delayed seconds
        // past the 320 ms multi-room arbitration window; remaining blocks keep vad_speech omitted.
        final AtomicInteger budgetedCalls = new AtomicInteger(0);
        LocalVadEngine budgetedEngine = new LocalVadEngine();
        budgetedEngine.publish(new LocalVadEngine.Scorer() {
            @Override
            public boolean accept(float[] samples, int count) {
                budgetedCalls.incrementAndGet();
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return true;
            }

            @Override public boolean empty() { return true; }
            @Override public void pop() {}
            @Override public void flush() {}
            @Override public void reset() {}
            @Override public void release() {}
        });
        MockTransport txBudget = new MockTransport();
        NorthboundSession budgetSession = new NorthboundSession(
                "android-vad-budget", "R1", "2.6.0", txBudget, new NorthboundSession.BaseListener());
        budgetSession.attachLocalVadEngine(budgetedEngine);
        budgetSession.handleIncomingLine("{\"type\":\"mic_session\",\"device\":\"android-vad-budget\",\"action\":\"start\"}");
        budgetSession.setLocalOfflineKwsReady(true);
        for (int i = 0; i < 15; i++) {
            assertFalse(budgetSession.sendAudioChunkWithGate(
                    new byte[2560], -50.0, -70.0, false, now + i * 80L, null, null),
                    "idle block buffers");
        }
        long tStart = System.nanoTime();
        int budgetFlushed = budgetSession.flushPrerollAndSendKwsKeywordFact(
                now + 1200L, hit("你好小瑞", "real"), -42.0, false);
        long elapsedMs = (System.nanoTime() - tStart) / 1_000_000L;
        // hit("你好小瑞", "real") has wakeDurMs=700ms -> computeWakePrerollFlushBlocks(700)=13.
        assertEquals(13L, budgetFlushed, "all 13 wake preroll blocks still flush");
        assertNotNull(txBudget.findLastByType("keyword"), "keyword emitted promptly after bounded backfill");
        assertTrue(budgetedCalls.get() >= 1 && budgetedCalls.get() <= 4,
                "budget cap stops slow backfill early (calls=" + budgetedCalls.get() + ")");
        assertTrue(elapsedMs < 200L,
                "bounded backfill must keep wake flush well under 200ms (elapsed=" + elapsedMs + "ms)");
        List<Map<String, Object>> budgetChunks = txBudget.allByType("audio_chunk");
        assertEquals(13L, budgetChunks.size());
        assertTrue(Boolean.TRUE.equals(budgetChunks.get(0).get("vad_speech")),
                "initial scored preroll block carries vad_speech");
        assertFalse(budgetChunks.get(12).containsKey("vad_speech"),
                "post-budget preroll block omits vad_speech cleanly for Core energy fallback");

        // No engine attached (or not ready): the flush stays byte-identical to pre-P1-2 (nulls kept).
        MockTransport tx2 = new MockTransport();
        NorthboundSession bare = new NorthboundSession(
                "android-vad-bf2", "R1", "2.6.0", tx2, new NorthboundSession.BaseListener());
        bare.handleIncomingLine("{\"type\":\"mic_session\",\"device\":\"android-vad-bf2\",\"action\":\"start\"}");
        bare.setLocalOfflineKwsReady(true);
        assertTrue(!bare.sendAudioChunkWithGate(new byte[2560], -50.0, -70.0, false, now, null, null),
                "idle block buffers");
        assertEquals(1L, bare.notifyWakeForUplinkAndFlushPreroll(now + 400L), "one block flushed");
        assertFalse(tx2.allByType("audio_chunk").get(0).containsKey("vad_speech"),
                "without a ready engine the null decision stays absent (energy fallback, old wire)");
    }

    // ------------------------------------------------------------------
    // 5c. P1-3 concurrency stress: capture thread + preroll-flush thread + benchmark() +
    // publish/release run concurrently with ZERO exceptions, zero use-after-release, and sane
    // stats invariants (guards the 32-bit R1 against the read-p-then-JNI UAF and long tearing).
    // ------------------------------------------------------------------
    /** Fake scorer that records releases and flags any use after its own release (UAF detector). */
    private static final class StressScorer implements LocalVadEngine.Scorer {
        final AtomicInteger accepts = new AtomicInteger(0);
        final AtomicInteger releases = new AtomicInteger(0);
        final AtomicBoolean released = new AtomicBoolean(false);
        final AtomicBoolean usedAfterRelease = new AtomicBoolean(false);

        @Override
        public boolean accept(float[] samples, int count) {
            if (released.get()) {
                usedAfterRelease.set(true);
                return false;
            }
            accepts.incrementAndGet();
            return (accepts.get() % 3) != 0;
        }

        @Override
        public boolean empty() {
            return true;
        }

        @Override
        public void pop() {
        }

        @Override
        public void flush() {
        }

        @Override
        public void reset() {
        }

        @Override
        public void release() {
            releases.incrementAndGet();
            released.set(true);
        }
    }

    private static void testVadConcurrencyStress() throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>(null);
        final List<StressScorer> created = java.util.Collections.synchronizedList(
                new ArrayList<StressScorer>());
        final LocalVadEngine.ScorerFactory factory = new LocalVadEngine.ScorerFactory() {
            @Override
            public LocalVadEngine.Scorer create(File modelFile) {
                StressScorer s = new StressScorer();
                created.add(s);
                return s;
            }
        };
        final LocalVadEngine engine = new LocalVadEngine();
        final File fakeModel = new File("unused-stress-model.onnx");
        final StressScorer initial = new StressScorer();
        created.add(initial);
        engine.publish(initial, factory, fakeModel);
        engine.setMode(LocalVadEngine.Mode.CONTINUOUS);
        final byte[] pcm = new byte[2560];

        Runnable capture = new Runnable() {
            @Override
            public void run() {
                try {
                    long t = 1_000_000L;
                    for (int i = 0; i < 400; i++) {
                        engine.processBlock(pcm, t, true);
                        t += 80L;
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        };
        Runnable flusher = new Runnable() {
            @Override
            public void run() {
                try {
                    long t = 2_000_000L;
                    for (int i = 0; i < 400; i++) {
                        engine.scorePrerollBlock(pcm, t);
                        t += 80L;
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        };
        Runnable bench = new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < 60; i++) {
                        engine.benchmark(4, 2560); // factory path: isolated scorer per call
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        };
        Runnable publisher = new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < 40; i++) {
                        StressScorer next = new StressScorer();
                        created.add(next);
                        engine.publish(next, factory, fakeModel);
                        Thread.sleep(1L);
                        engine.release();
                        Thread.sleep(1L);
                    }
                    engine.publish(new StressScorer(), factory, fakeModel); // leave it ready
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        };

        Thread t1 = new Thread(capture, "vad-stress-capture");
        Thread t2 = new Thread(flusher, "vad-stress-flush");
        Thread t3 = new Thread(bench, "vad-stress-bench");
        Thread t4 = new Thread(publisher, "vad-stress-publish");
        t1.start();
        t2.start();
        t3.start();
        t4.start();
        t1.join(60_000L);
        t2.join(60_000L);
        t3.join(60_000L);
        t4.join(60_000L);
        assertTrue(failure.get() == null,
                "no thread may throw under concurrent scorer access: " + failure.get());

        synchronized (created) {
            for (StressScorer s : created) {
                assertTrue(s.releases.get() <= 1, "a scorer must be released at most once");
                assertFalse(s.usedAfterRelease.get(), "a released scorer must never be used again");
            }
        }
        LocalVadEngine.Stats stats = engine.stats();
        assertTrue(stats.decisions <= stats.blocks, "decisions <= blocks");
        assertTrue(stats.trueDecisions <= stats.decisions, "trueDecisions <= decisions");
        assertTrue(stats.maxCallMs >= 0L, "maxCallMs sane");
        assertNotNull(stats.formatCompact(), "formatCompact renders under concurrent readers");
        assertTrue(engine.isReady(), "engine ends ready after the final publish");
        engine.release();
    }

    // ------------------------------------------------------------------
    // 6. gateway_vad Hello capability + additive vad facts
    // ------------------------------------------------------------------
    private static void testGatewayVadHelloCapabilityAndFacts() throws Exception {
        MockTransport tx = new MockTransport();
        NorthboundSession session = new NorthboundSession(
                "android-vad-3", "R1", "2.6.0", tx, new NorthboundSession.BaseListener());
        session.sendHello();
        Map<String, Object> hello = tx.findLastByType("hello");
        Map<String, Object> dev = (Map<String, Object>) MiniJson.getArray(hello, "devices").get(0);
        List<Object> caps = MiniJson.getArray(dev, "capabilities");
        assertTrue(caps.contains("config_block_audio_eq"),
                "audio_eq block capability must be advertised (Core #340 delivers the frame only to it)");
        assertFalse(caps.contains("gateway_vad"), "gateway_vad must NOT be advertised before the model is published");
        assertFalse(dev.containsKey("vad"), "no vad facts before the capability");

        // Advertised: capability + facts ride the NEXT hello (honest: never disagree).
        session.setGatewayVadAdvertised(true);
        tx.sentFrames.clear();
        session.sendHello();
        hello = tx.findLastByType("hello");
        dev = (Map<String, Object>) MiniJson.getArray(hello, "devices").get(0);
        caps = MiniJson.getArray(dev, "capabilities");
        assertTrue(caps.contains("gateway_vad"), "gateway_vad advertised once the engine is published");
        Map<String, Object> vad = MiniJson.getObject(dev, "vad");
        assertNotNull(vad, "vad facts ride the advertised hello");
        assertEquals(LocalVadEngine.MODEL_FILE, MiniJson.getString(vad, "model", ""));
        assertEquals(LocalVadEngine.MODEL_SHA256, MiniJson.getString(vad, "sha256", ""));
        assertTrue(MiniJson.getBoolean(vad, "block_aligned", false),
                "the contract promises per-block (block-aligned) decisions");
        // Capability list helper keeps the conditional consistent.
        assertTrue(NorthboundSession.getDeviceCapabilities(false, true).contains("gateway_vad"), "conditional caps helper");
        assertFalse(NorthboundSession.getDeviceCapabilities(false, false).contains("gateway_vad"), "conditional caps helper off");

        // config_validate's capability_fingerprint must be computed over the SAME advertised
        // capability list as the hello — WITH gateway_vad while advertised (A2 audit follow-up:
        // it used the static default list, so the fingerprint diverged from the advertisement).
        tx.sentFrames.clear();
        session.handleIncomingLine("{\"type\":\"config_validate\",\"request_id\":\"vad-fp-1\","
                + "\"device\":\"android-vad-3\",\"block\":\"duplex\",\"schema_version\":1,"
                + "\"block_hash\":\"h-vad-fp\",\"values\":{\"duplex_requested\":\"half\"}}");
        Map<String, Object> valAdvertised = tx.findLastByType("config_validated");
        assertNotNull(valAdvertised, "config_validated sent");
        assertEquals(
                NorthboundSession.computeCapabilityFingerprint(toStrList(caps)),
                MiniJson.getString(valAdvertised, "capability_fingerprint", ""),
                "fingerprint must mirror the advertised hello caps (gateway_vad included)");

        // Not advertised: the fingerprint stays over the base list (no gateway_vad).
        session.setGatewayVadAdvertised(false);
        tx.sentFrames.clear();
        session.handleIncomingLine("{\"type\":\"config_validate\",\"request_id\":\"vad-fp-2\","
                + "\"device\":\"android-vad-3\",\"block\":\"duplex\",\"schema_version\":1,"
                + "\"block_hash\":\"h-vad-fp2\",\"values\":{\"duplex_requested\":\"half\"}}");
        Map<String, Object> valBase = tx.findLastByType("config_validated");
        assertNotNull(valBase, "config_validated sent");
        assertFalse(
                NorthboundSession.computeCapabilityFingerprint(toStrList(caps))
                        .equals(MiniJson.getString(valBase, "capability_fingerprint", "")),
                "un-advertised fingerprint must differ (no gateway_vad in the hashed list)");
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<String> toStrList(List<Object> caps) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (Object o : caps) {
            out.add(String.valueOf(o));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 7. Duplex single-writer fix (issue #40 section 7)
    // ------------------------------------------------------------------
    private static void testDuplexSingleWriterFix() throws Exception {
        MockTransport tx = new MockTransport();
        NorthboundSession session = new NorthboundSession(
                "android-duplex-1", "R1", "2.6.0", tx, new NorthboundSession.BaseListener());

        // Writer A: mode_set from Core (the path Core actually drives: management API, S2S,
        // config-restore reprojection). It must now write ALL block fields + recompute the hash.
        session.handleIncomingLine("{\"type\":\"mode_set\",\"device\":\"android-duplex-1\","
                + "\"duplex_requested\":\"full\",\"low_latency\":true}");
        assertEquals("full", session.getDuplexMode());
        tx.sentFrames.clear();
        session.sendConfigState(null);
        Map<String, Object> duplexState = findBlock(tx, "duplex");
        assertNotNull(duplexState, "duplex block in config_state");
        Map<String, Object> values = MiniJson.getObject(duplexState, "active_values");
        // 2.5.1 left duplex_requested:"half" here after a mode_set full (the exact race).
        assertEquals("full", MiniJson.getString(values, "duplex_requested", ""),
                "mode_set must update duplex_requested too (single writer)");
        assertEquals("full", MiniJson.getString(values, "mode", ""), "mode field mirrors");
        String storedHash = MiniJson.getString(duplexState, "active_hash", "");
        assertEquals(NorthboundSession.computeBlockHash("duplex", values), storedHash,
                "active_hash must be recomputed after mode_set (2.5.1 left it stale)");

        // An invalid mode_set value is REFUSED (2.5.1 accepted it as-is).
        session.handleIncomingLine("{\"type\":\"mode_set\",\"device\":\"android-duplex-1\","
                + "\"duplex_requested\":\"banana\"}");
        assertEquals("full", session.getDuplexMode(), "invalid value must not mutate the state");
        Map<String, Object> modeReport = tx.findLastByType("mode_report");
        assertNotNull(modeReport, "a refused mode_set still answers with the truthful mode_report");
        Map<String, Object> duplexReport = MiniJson.getObject(modeReport, "duplex");
        assertEquals("full", MiniJson.getString(duplexReport, "effective", ""));

        // Restore precedence: the top-level saved duplex_mode is authoritative; a stale block
        // field must NOT drag the device back to half after a restart (2.5.1 bug #2).
        String persisted = session.exportPersistedConfigStateJson();
        Map<String, Object> root = MiniJson.parseObject(persisted);
        Map<String, Object> blocks = MiniJson.getObject(root, "blocks");
        Map<String, Object> dupBlock = MiniJson.getObject(blocks, "duplex");
        Map<String, Object> staleValues = MiniJson.getObject(dupBlock, "active_values");
        staleValues.put("duplex_requested", "half");
        staleValues.put("mode", "half");
        MockTransport tx2 = new MockTransport();
        NorthboundSession reconnected = new NorthboundSession(
                "android-duplex-1", "R1", "2.6.0", tx2, new NorthboundSession.BaseListener());
        assertTrue(reconnected.restorePersistedConfigStateJson(MiniJson.stringify(root)),
                "restore must succeed with a stale block view");
        assertEquals("full", reconnected.getDuplexMode(),
                "top-level duplex_mode wins over the stale block field");
        tx2.sentFrames.clear();
        reconnected.sendConfigState(null);
        Map<String, Object> restored = findBlock(tx2, "duplex");
        Map<String, Object> restoredValues = MiniJson.getObject(restored, "active_values");
        assertEquals("full", MiniJson.getString(restoredValues, "duplex_requested", ""),
                "block view re-derived from the authoritative mode");

        // config_apply(duplex) still works through the same single writer.
        reconnected.handleIncomingLine("{\"type\":\"config_apply\",\"device\":\"android-duplex-1\","
                + "\"data_epoch\":9,\"application_id\":\"app-1\",\"operation_id\":\"op-dup-a1\","
                + "\"desired_revision\":9,\"block_generation\":1,\"block\":\"duplex\",\"schema_version\":1,"
                + "\"values\":{\"duplex_requested\":\"half\"}}");
        assertEquals("half", reconnected.getDuplexMode());
        tx2.sentFrames.clear();
        reconnected.sendConfigState(null);
        assertEquals("half",
                MiniJson.getString(MiniJson.getObject(findBlock(tx2, "duplex"), "active_values"), "duplex_requested", ""),
                "config_apply keeps the block fields in sync");
    }

    private static Map<String, Object> findBlock(MockTransport tx, String blockName) {
        Map<String, Object> state = tx.findLastByType("config_state");
        if (state == null) {
            return null;
        }
        List<Object> blocks = MiniJson.getArray(state, "blocks");
        for (Object b : blocks) {
            Map<String, Object> bm = (Map<String, Object>) b;
            if (blockName.equals(bm.get("block"))) {
                return bm;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 8. audio_eq honest receipts (issue #40 scope 5)
    // ------------------------------------------------------------------
    private static void testAudioEqHonestReceipts() throws Exception {
        MockTransport tx = new MockTransport();
        final List<String> appliedCurves = new ArrayList<String>();
        NorthboundSession session = new NorthboundSession(
                "android-eq-1", "R1", "2.6.0", tx, new NorthboundSession.BaseListener() {
            @Override
            public NorthboundSession.AudioEqApplyResult onAudioEqRequested(String curve, List<Object> bands, String source) {
                appliedCurves.add(curve + "@" + source);
                Map<String, Object> active = new LinkedHashMap<String, Object>();
                boolean off = AudioEqPolicy.isOff(curve);
                active.put("curve", curve);
                active.put("bands", bands != null ? bands : new ArrayList<Object>());
                active.put("rendering", AudioEqPolicy.rendering(curve));
                active.put("preset", off ? "flat" : "harman_vocal");
                active.put("bands_rendered", Boolean.FALSE);
                if (!off) {
                    active.put("detail", "core curve voicing not representable on the android platform equalizer");
                }
                return new NorthboundSession.AudioEqApplyResult(true, null,
                        off ? null : "core curve voicing not representable on the android platform equalizer", active);
            }
        });

        // v2 block, curve=off -> passthrough rendering, receipt ACTIVE with the honest truth.
        session.handleIncomingLine("{\"type\":\"config_apply\",\"device\":\"android-eq-1\","
                + "\"data_epoch\":2,\"application_id\":\"app-1\",\"operation_id\":\"op-eq-1\","
                + "\"desired_revision\":2,\"block_generation\":1,\"block\":\"audio_eq\",\"schema_version\":1,"
                + "\"values\":{\"curve\":\"off\",\"bands\":[]}}");
        Map<String, Object> receipt = tx.findLastByType("config_receipt");
        assertNotNull(receipt, "audio_eq apply must answer with a config receipt");
        assertEquals("audio_eq", MiniJson.getString(receipt, "block", ""));
        assertEquals("active", MiniJson.getString(receipt, "status", ""));
        Map<String, Object> activeValues = MiniJson.getObject(receipt, "active_values");
        assertEquals("passthrough", MiniJson.getString(activeValues, "rendering", ""),
                "off -> the ONE curve this device renders exactly");
        assertEquals("flat", MiniJson.getString(activeValues, "preset", ""));

        // A Core voicing the Android EQ cannot reproduce: receipt says so IN the active_values
        // (rendering=device_preset, bands_rendered:false) and in evidence.detail — never a
        // claimed equivalence.
        tx.sentFrames.clear();
        session.handleIncomingLine("{\"type\":\"config_apply\",\"device\":\"android-eq-1\","
                + "\"data_epoch\":3,\"application_id\":\"app-1\",\"operation_id\":\"op-eq-2\","
                + "\"desired_revision\":3,\"block_generation\":1,\"block\":\"audio_eq\",\"schema_version\":1,"
                + "\"values\":{\"curve\":\"echomuse\",\"bands\":[{\"freq\":100.0,\"gain_db\":3.0,\"q\":0.7}]}}");
        receipt = tx.findLastByType("config_receipt");
        assertEquals("active", MiniJson.getString(receipt, "status", ""));
        activeValues = MiniJson.getObject(receipt, "active_values");
        assertEquals("device_preset", MiniJson.getString(activeValues, "rendering", ""),
                "the receipt honestly names the device-preset rendering");
        assertFalse(MiniJson.getBoolean(activeValues, "bands_rendered", true),
                "bands_rendered:false — the Core bands are NOT rendered on Android");
        assertTrue(activeValues.containsKey("detail"),
                "the receipt says what is NOT representable");
        assertNotNull(MiniJson.getObject(receipt, "evidence"), "evidence carries the detail too");
        assertEquals("echomuse@config_apply_v2", appliedCurves.get(appliedCurves.size() - 1));

        // A missing curve is REFUSED with a failed receipt (never guessed).
        tx.sentFrames.clear();
        session.handleIncomingLine("{\"type\":\"config_apply\",\"device\":\"android-eq-1\","
                + "\"data_epoch\":4,\"application_id\":\"app-1\",\"operation_id\":\"op-eq-3\","
                + "\"desired_revision\":4,\"block_generation\":1,\"block\":\"audio_eq\",\"schema_version\":1,"
                + "\"values\":{\"bands\":[]}}");
        receipt = tx.findLastByType("config_receipt");
        assertEquals("failed", MiniJson.getString(receipt, "status", ""));
        assertEquals("invalid_audio_eq_curve", MiniJson.getString(receipt, "error_code", ""));

        // Legacy CoreFrame::AudioEq goes through the same pipeline and refreshes config_state.
        tx.sentFrames.clear();
        session.handleIncomingLine("{\"type\":\"audio_eq\",\"device\":\"android-eq-1\",\"curve\":\"rui\",\"bands\":[]}");
        assertEquals("rui@legacy_frame", appliedCurves.get(appliedCurves.size() - 1));
        Map<String, Object> state = tx.findLastByType("config_state");
        assertNotNull(state, "legacy audio_eq refreshes config_state (no receipt frame on this path)");
        Map<String, Object> eqBlock = findBlock(tx, "audio_eq");
        assertEquals("rui", MiniJson.getString(MiniJson.getObject(eqBlock, "active_values"), "curve", ""),
                "config_state audio_eq active_values reflect the applied curve");
    }

    // ------------------------------------------------------------------
    // 9. KwsDeploy.intents + class on the keyword fact
    // ------------------------------------------------------------------
    @SuppressWarnings("unchecked")
    private static void testKwsDeployIntentsAndKeywordClassOnFact() throws Exception {
        MockTransport tx = new MockTransport();
        NorthboundSession session = new NorthboundSession(
                "android-class-1", "R1", "2.6.0", tx, new NorthboundSession.BaseListener());
        assertTrue(NorthboundFrames.getDeviceCapabilities().contains("kws_intents"),
                "NorthboundFrames.getDeviceCapabilities must include kws_intents");
        assertTrue(NorthboundSession.getDeviceCapabilities().contains("kws_intents"),
                "NorthboundSession.getDeviceCapabilities must include kws_intents");
        session.sendHello();
        Map<String, Object> hello = tx.findLastByType("hello");
        Map<String, Object> dev = (Map<String, Object>) MiniJson.getArray(hello, "devices").get(0);
        List<Object> helloCaps = MiniJson.getArray(dev, "capabilities");
        assertTrue(helloCaps.contains("kws_intents"),
                "sendHello devices[0].capabilities must advertise kws_intents");
        tx.sentFrames.clear();
        assertTrue(session.getKwsIntents().isEmpty(), "no intents before any deploy");

        session.handleIncomingLine("{\"type\":\"kws_deploy\",\"device\":\"android-class-1\","
                + "\"keywords\":\"n i h ao x i ao r u i @你好小瑞\\nz an t ing b of ang @暂停播放\","
                + "\"retreat_words\":[\"退下\"],\"intents_hash\":\"abcd1234\","
                + "\"intents\":[[\"你好小瑞\",\"wake\"],[\"暂停播放\",\"pause\"],[\"退下\",\"retreat\"]]}");
        assertEquals(3L, session.getKwsIntents().size(), "deployed intents map stored");
        assertEquals("pause", session.getKwsIntents().get("暂停播放"));
        Map<String, Object> deployReceipt = tx.findLastByType("kws_deploy_receipt");
        assertNotNull(deployReceipt, "deploy receipt present");

        // The fact carries the declared class (a declaration, not a decision — Core re-resolves).
        LocalKwsEngine.KwsEvent shortcut = new LocalKwsEngine.KwsEvent("keyword", "暂停播放",
                5L, 12L, -1L, 0L, "real", Boolean.TRUE, false, 0.22, 3.0, "", 0L);
        session.sendKwsKeywordFact(shortcut, -60.0, false, KeywordClassPolicy.CLASS_SHORTCUT);
        Map<String, Object> fact = tx.findLastByType("keyword");
        assertEquals("shortcut", MiniJson.getString(fact, "class", ""), "wire class on the keyword fact");
        assertEquals("暂停播放", MiniJson.getString(fact, "keyword", ""));

        // null class (older Core link) -> the field is omitted; Core infers from its own table.
        tx.sentFrames.clear();
        session.sendKwsKeywordFact(shortcut, -60.0, false, null);
        fact = tx.findLastByType("keyword");
        assertFalse(fact.containsKey("class"), "absent class is omitted (additive field)");
    }

    // ------------------------------------------------------------------
    // 10. Retreat fact: true self_heard, class, playback overlap; vetoed exit sends NO flush
    // ------------------------------------------------------------------
    private static void testRetreatFactCarriesSelfHeardClassAndOverlap() throws Exception {
        MockTransport tx = new MockTransport();
        NorthboundSession session = new NorthboundSession(
                "android-retreat-1", "R1", "2.6.0", tx, new NorthboundSession.BaseListener());
        session.handleIncomingLine("{\"type\":\"mic_session\",\"device\":\"android-retreat-1\",\"action\":\"start\",\"lease\":\"lease-r1\",\"capture_epoch\":\"epoch-9\",\"ticket\":\"ticket-9\"}");

        // VETOED retreat: NO local_exit_flushed, true self_heard, class, overlap on the same
        // capture clock (this is what makes Core's self_heard_retreat_overlap veto reachable on
        // the Android link — 2.5.1 never sent overlap, so it was unreachable, AND it hard-coded
        // self_heard=false).
        session.sendRetreatFull("退下", 0L, null, 5L, 12L, -55.0, true, "retreat", "P-answer-1");
        assertTrue(tx.findLastByType("local_exit_flushed") == null,
                "a vetoed retreat must NOT send local_exit_flushed");
        Map<String, Object> fact = tx.findLastByType("keyword");
        assertTrue(MiniJson.getBoolean(fact, "self_heard", false), "the TRUE self_heard verdict goes north");
        assertEquals("retreat", MiniJson.getString(fact, "class", ""));
        Map<String, Object> origin = MiniJson.getObject(fact, "origin");
        assertEquals("leased", MiniJson.getString(origin, "kind", ""));
        Map<String, Object> overlap = MiniJson.getObject(origin, "overlap");
        assertNotNull(overlap, "overlap rides the leased origin when our own answer was live");
        assertEquals("P-answer-1", MiniJson.getString(overlap, "play_id", ""));
        Map<String, Object> inner = MiniJson.getObject(origin, "origin");
        assertEquals(MiniJson.getString(inner, "capture_epoch", ""),
                MiniJson.getString(overlap, "capture_epoch", ""),
                "overlap shares the SAME capture epoch");
        assertTrue(MiniJson.getLong(overlap, "end_sample", 0L) > MiniJson.getLong(overlap, "start_sample", -1L),
                "overlap interval is well-formed");

        // ALLOWED retreat (top button / guard-allowed): local_exit_flushed FIRST, keyword second,
        // self_heard stays false, no overlap (media cannot say the phrase).
        tx.sentFrames.clear();
        session.sendRetreatFull("退下", 6L, Arrays.asList("voice", "music"), 0L, 0L, -40.0,
                false, "retreat", null);
        int exitIdx = indexOfFirstType(tx, "local_exit_flushed", 0);
        int kwIdx = indexOfFirstType(tx, "keyword", 0);
        assertTrue(exitIdx >= 0 && kwIdx > exitIdx, "local_exit_flushed precedes keyword");
        fact = tx.findLastByType("keyword");
        assertFalse(MiniJson.getBoolean(fact, "self_heard", true), "non-self-heard exit reports false");
        origin = MiniJson.getObject(fact, "origin");
        assertFalse(MiniJson.getObject(origin, "overlap") != null
                        && MiniJson.getObject(origin, "overlap").size() > 0,
                "no overlap without a live answer");
    }

    private static int indexOfFirstType(MockTransport tx, String type, int from) {
        for (int i = from; i < tx.sentFrames.size(); i++) {
            if (type.equals(tx.sentFrames.get(i).get("type"))) {
                return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // 11. Provisioned stable device id (issue #40 scope 7)
    // ------------------------------------------------------------------
    private static void testProvisionedDeviceIdResolution() throws Exception {
        assertTrue(GatewayConfigShim.isValidProvisionedDeviceId("r1-study"), "lowercase semantic id");
        assertTrue(GatewayConfigShim.isValidProvisionedDeviceId("r1_study-2"), "dash+underscore+digits");
        assertFalse(GatewayConfigShim.isValidProvisionedDeviceId(""), "empty refused");
        assertFalse(GatewayConfigShim.isValidProvisionedDeviceId(null), "null refused");
        assertFalse(GatewayConfigShim.isValidProvisionedDeviceId("R1-Study"), "uppercase refused");
        assertFalse(GatewayConfigShim.isValidProvisionedDeviceId("r1 study"), "spaces refused");
        assertFalse(GatewayConfigShim.isValidProvisionedDeviceId(
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"), "65 chars refused");

        // Provisioned (settings global) wins over the prefs-derived id.
        assertEquals("r1-study",
                GatewayConfigShim.resolveDeviceId("r1-study", "android-rk322x-box-3572"),
                "provisioned id must win (it survives reinstall)");
        // Invalid/absent provisioned value falls back to the derived prefs id.
        assertEquals("android-rk322x-box-3572",
                GatewayConfigShim.resolveDeviceId(null, "android-rk322x-box-3572"));
        assertEquals("android-rk322x-box-3572",
                GatewayConfigShim.resolveDeviceId("Not Valid!", "android-rk322x-box-3572"));
        // Never provisioned anywhere -> the 2.5.1 final fallback.
        assertEquals("android-panel-1", GatewayConfigShim.resolveDeviceId(null, null));
        assertEquals("android-panel-1", GatewayConfigShim.resolveDeviceId("", ""));
    }

    /** Test seam: GatewayConfig is Android-coupled (SharedPreferences), so the pure statics are
     *  exercised through LocalProvisioningPolicy (the one definition GatewayConfig delegates to). */
    private static final class GatewayConfigShim {
        static boolean isValidProvisionedDeviceId(String v) {
            return LocalProvisioningPolicy.isValidProvisionedDeviceId(v);
        }

        static String resolveDeviceId(String provisioned, String prefs) {
            return LocalProvisioningPolicy.resolveDeviceId(provisioned, prefs);
        }
    }

    private static RetreatGuard.Evidence evidenceFor(
            boolean voiceLive, boolean mediaLive, boolean echoPathTrusted, boolean nearEndPresent,
            double postMinusRefDb, double peakPostDb, boolean selfHeard, boolean localExitSuspected) {
        // Package-private constructor: same shape RetreatGuard.evaluate returns.
        return new RetreatGuard.Evidence(voiceLive, mediaLive, echoPathTrusted, nearEndPresent,
                postMinusRefDb, peakPostDb, selfHeard, localExitSuspected);
    }

    private static byte[] makeSinePcm(int samples, double freqHz, int amplitude) {
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            short v = (short) (Math.sin(2.0 * Math.PI * freqHz * i / 16000.0) * amplitude);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return pcm;
    }

    private static void assertEquals(Object expected, Object actual) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            return;
        }
        throw new AssertionError("assertEquals failed: expected=" + expected + " actual=" + actual);
    }

    private static void assertEquals(long expected, long actual) {
        if (expected != actual) {
            throw new AssertionError("assertEquals failed: expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertEquals(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError(msg + " (expected=" + expected + " actual=" + actual + ")");
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            return;
        }
        throw new AssertionError(msg + " (expected=" + expected + " actual=" + actual + ")");
    }

    private static void assertTrue(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError(msg);
        }
    }

    private static void assertFalse(boolean condition, String msg) {
        if (condition) {
            throw new AssertionError(msg);
        }
    }

    private static void assertNotNull(Object obj, String msg) {
        if (obj == null) {
            throw new AssertionError(msg);
        }
    }
}
