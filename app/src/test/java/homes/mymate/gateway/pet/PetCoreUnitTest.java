package homes.mymate.gateway.pet;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import homes.mymate.gateway.I18n;

/**
 * Pure-JVM unit tests for Home Mate "Xiao Rui" (小瑞) Pixel Pet Core (Phases 0–2):
 * 1. Pet Pack Spec v1 manifest.json parsing & PNG strip dimension validation
 * 2. Manifest edge cases, path traversal rejection & Phase-B reserved state fallbacks
 * 3. PetStateArbitrator strict priority hierarchy & PetDirective TTL expiration
 * 4. PetGesturePolicy floating state machine (PEEK/tap/double-tap/full-duplex/drag/dismiss/3s auto-peek)
 * 5. PetGesturePolicy.TouchRecognizer (240ms double-tap, 480ms long-press, drag, Phase-B PAT)
 * 6. PetConfigStore persistence round-trip, input sanitization & device-profile eligibility rules
 */
public final class PetCoreUnitTest {

    private static final class InMemoryBackend implements PetConfigStore.KeyValueBackend {
        final Map<String, Object> data = new HashMap<String, Object>();

        @Override
        public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
        }

        @Override
        public void putString(String key, String value) {
            data.put(key, value);
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? ((Boolean) v).booleanValue() : defValue;
        }

        @Override
        public void putBoolean(String key, boolean value) {
            data.put(key, Boolean.valueOf(value));
        }

        @Override
        public float getFloat(String key, float defValue) {
            Object v = data.get(key);
            return v instanceof Float ? ((Float) v).floatValue() : defValue;
        }

        @Override
        public void putFloat(String key, float value) {
            data.put(key, Float.valueOf(value));
        }
    }

    public static void main(String[] args) throws Exception {
        testRealDefaultPackManifestAndSprites();
        testManifestValidationAndFallbacks();
        testStateArbitratorPriorityHierarchy();
        testFloatingStateMachineAndAutoPeek();
        testTouchRecognizerGesturesAndPat();
        testConfigStorePersistenceAndEligibility();
        testAuditRemediationEdgeCases();
        System.out.println("PASS: All 7 PetCoreUnitTest suites passed.");
    }

    private static void testRealDefaultPackManifestAndSprites() throws Exception {
        File packDir = new File("app/src/pet/assets/pet/default");
        File manifestFile = new File(packDir, "manifest.json");
        assertTrue(manifestFile.isFile(), "Default pet manifest.json must exist at " + manifestFile.getPath());

        String json = readFileUtf8(manifestFile);
        PetPackManifest manifest = PetPackManifest.parse(json);

        assertEquals(1, manifest.specVersion, "spec_version");
        assertEquals("xiaorui-lumen-default", manifest.id, "pack id");
        assertEquals(48, manifest.frameWidth, "frame_width");
        assertEquals(48, manifest.frameHeight, "frame_height");
        assertTrue(manifest.pixelArt, "pixel_art must be true");
        assertEquals(26, manifest.coreAnchorX, "core_anchor x");
        assertEquals(32, manifest.coreAnchorY, "core_anchor y");
        assertEquals(0xFFE5A952, manifest.coreGlowColorArgb, "core_glow_color ARGB");
        assertEquals(8, manifest.states.size(), "must have all 8 v1 states");

        // Verify strict single-focal-point rules
        assertEquals("halo", manifest.resolveState(PetVisualState.LISTENING).focus, "listening focus");
        assertEquals("none", manifest.resolveState(PetVisualState.LISTENING).audioReactive, "listening audioReactive");
        assertEquals("halo", manifest.resolveState(PetVisualState.THINKING).focus, "thinking focus");
        assertEquals("core", manifest.resolveState(PetVisualState.SPEAKING).focus, "speaking focus");
        assertEquals("voice", manifest.resolveState(PetVisualState.SPEAKING).audioReactive, "speaking audioReactive");
        assertEquals("music", manifest.resolveState(PetVisualState.MUSIC).focus, "music focus");
        assertEquals("bass", manifest.resolveState(PetVisualState.MUSIC).audioReactive, "music audioReactive");
        assertTrue(manifest.resolveState(PetVisualState.PEEK).mirrorOnLeftEdge, "peek mirror_on_left_edge");
        assertTrue(!manifest.resolveState(PetVisualState.IDLE).mirrorOnLeftEdge, "idle mirror_on_left_edge");

        // Verify reserved B states
        assertTrue(manifest.reservedBStates.contains("pat"), "reserved_b_states must contain pat");
        assertTrue(manifest.reservedBStates.contains("remind"), "reserved_b_states must contain remind");

        // Verify every sprite strip PNG exists and matches exact (frameWidth * frames) x frameHeight
        for (PetPackManifest.StateSpec spec : manifest.states.values()) {
            File spriteFile = new File(packDir, spec.spritePath);
            assertTrue(spriteFile.isFile(), "Missing sprite sheet: " + spriteFile.getPath());
            int[] dims = readPngDimensions(spriteFile);
            assertEquals(manifest.frameWidth * spec.frames, dims[0], "PNG width mismatch for " + spec.name);
            assertEquals(manifest.frameHeight, dims[1], "PNG height mismatch for " + spec.name);
        }
    }

    private static void testManifestValidationAndFallbacks() {
        // Minimal valid manifest
        String minimal = "{\"spec_version\":1,\"id\":\"test\",\"frame_width\":48,\"frame_height\":48,"
                + "\"states\":{\"idle\":{\"sprite\":\"sprites/idle.png\",\"frames\":2,\"fps\":4,\"loop\":true},"
                + "\"speaking\":{\"sprite\":\"sprites/speaking.png\",\"frames\":4,\"fps\":8,\"loop\":true,\"audio_reactive\":\"voice\"}}}";
        PetPackManifest m = PetPackManifest.parse(minimal);
        assertEquals("idle", m.resolveStateName("happy").name, "Unknown B state 'happy' must fall back to idle");
        assertEquals("speaking", m.resolveStateName("remind").name, "B state 'remind' must fall back to speaking");
        assertEquals("idle", m.resolveState(PetVisualState.MUSIC).name, "Missing music state must fall back to idle");
        assertEquals(0xFFE5A952, m.coreGlowColorArgb, "Default glow color fallback");

        // Invalid manifests must throw IllegalArgumentException
        expectThrows(() -> PetPackManifest.parse(""), "empty json");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":2,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,\"states\":{\"idle\":{\"sprite\":\"a.png\",\"frames\":1,\"fps\":1}}}"), "unsupported spec_version");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"\",\"frame_width\":48,\"frame_height\":48,\"states\":{\"idle\":{\"sprite\":\"a.png\",\"frames\":1,\"fps\":1}}}"), "empty id");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":0,\"frame_height\":48,\"states\":{\"idle\":{\"sprite\":\"a.png\",\"frames\":1,\"fps\":1}}}"), "zero frame_width");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,\"states\":{\"listening\":{\"sprite\":\"a.png\",\"frames\":1,\"fps\":1}}}"), "missing idle");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,\"states\":{\"idle\":{\"sprite\":\"../evil.png\",\"frames\":1,\"fps\":1}}}"), "path traversal");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,\"states\":{\"idle\":{\"sprite\":\"/abs.png\",\"frames\":1,\"fps\":1}}}"), "absolute path");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,\"states\":{\"idle\":{\"sprite\":\"a.png\",\"frames\":0,\"fps\":1}}}"), "zero frames");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,\"states\":{\"idle\":{\"sprite\":\"a.png\",\"frames\":2,\"fps\":0}}}"), "zero fps");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":512,\"frame_height\":512,\"states\":{\"idle\":{\"sprite\":\"a.png\",\"frames\":64,\"fps\":4}}}"), "oversized texture strip width");
        expectThrows(() -> PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,\"states\":{\"idle\":{\"sprite\":\"a\\u0000.png\",\"frames\":1,\"fps\":4}}}"), "control char in sprite path");
        StringBuilder manyStates = new StringBuilder("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,\"states\":{");
        for (int i = 0; i < 65; i++) {
            if (i > 0) manyStates.append(',');
            manyStates.append("\"s").append(i).append("\":{\"sprite\":\"a.png\",\"frames\":1,\"fps\":4}");
        }
        manyStates.append("}}");
        expectThrows(() -> PetPackManifest.parse(manyStates.toString()), "excessive states table (>64)");
    }

    private static void testStateArbitratorPriorityHierarchy() {
        long t0 = 10_000L;
        PetDirective interaction = new PetDirective("happy", "pat", "嘿嘿~", 2000L, 10, t0, PetDirective.SOURCE_INTERACTION);
        PetDirective coreDir = PetDirective.fromJson(
                "{\"mood\":\"calm\",\"action\":\"remind\",\"bubble_text\":\"该喝水啦\",\"ttl_ms\":3000,\"priority\":5}", t0);
        assertTrue(coreDir != null, "PetDirective.fromJson must parse valid pet_event");
        assertEquals("该喝水啦", coreDir.bubbleText, "bubble_text");
        assertTrue(!coreDir.isExpired(t0 + 2999L), "directive active before ttl");
        assertTrue(coreDir.isExpired(t0 + 3000L), "directive expired at ttl boundary");

        // 1. DRAG beats everything
        PetStateArbitrator.Result rDrag = PetStateArbitrator.arbitrate(new PetStateArbitrator.Input(
                true, true, false, "speaking", true, true, true, interaction, coreDir, t0 + 100L));
        assertEquals(PetVisualState.DRAG, rDrag.visualState, "DRAG must outrank speaking/music/directives");

        // 2. SPEAKING / LISTENING / HEARING / THINKING beat interaction, core directive, music, sleep, peek
        assertEquals(PetVisualState.SPEAKING, PetStateArbitrator.arbitrateState(new PetStateArbitrator.Input(
                false, true, false, "speaking", true, true, true, interaction, coreDir, t0 + 100L)), "SPEAKING priority");
        assertEquals(PetVisualState.LISTENING, PetStateArbitrator.arbitrateState(new PetStateArbitrator.Input(
                false, true, false, "hearing", true, true, true, interaction, coreDir, t0 + 100L)), "HEARING -> LISTENING");
        assertEquals(PetVisualState.THINKING, PetStateArbitrator.arbitrateState(new PetStateArbitrator.Input(
                false, true, false, "thinking", true, true, true, interaction, coreDir, t0 + 100L)), "THINKING priority");

        // 3. INTERACTION beats CORE_DIRECTIVE and MUSIC
        PetStateArbitrator.Result rInter = PetStateArbitrator.arbitrate(new PetStateArbitrator.Input(
                false, true, false, "idle", true, false, true, interaction, coreDir, t0 + 500L));
        assertEquals(PetStateArbitrator.Source.INTERACTION, rInter.source, "INTERACTION beats CORE_DIRECTIVE");
        assertEquals("嘿嘿~", rInter.bubbleText, "interaction bubble text");

        // 4. Once INTERACTION expires, CORE_DIRECTIVE beats MUSIC
        PetStateArbitrator.Result rCore = PetStateArbitrator.arbitrate(new PetStateArbitrator.Input(
                false, true, false, "idle", true, false, true, interaction, coreDir, t0 + 2500L));
        assertEquals(PetStateArbitrator.Source.CORE_DIRECTIVE, rCore.source, "CORE_DIRECTIVE beats MUSIC");
        assertEquals(PetVisualState.SPEAKING, rCore.visualState, "remind directive maps to SPEAKING");
        assertEquals("该喝水啦", rCore.bubbleText, "core directive bubble text");

        // 5. Once CORE_DIRECTIVE expires, MUSIC beats StandBy SLEEP / OFFLINE / MUTED / PEEK
        PetStateArbitrator.Result rMusic = PetStateArbitrator.arbitrate(new PetStateArbitrator.Input(
                false, false, true, "idle", true, true, true, interaction, coreDir, t0 + 4000L));
        assertEquals(PetVisualState.MUSIC, rMusic.visualState, "MUSIC beats SLEEP/OFFLINE/MUTED");

        // 6. StandBy SLEEP / OFFLINE / MUTED beat PEEK / IDLE
        assertEquals(PetVisualState.SLEEP, PetStateArbitrator.arbitrateState(new PetStateArbitrator.Input(
                false, true, false, "idle", false, true, true, null, null, t0)), "StandBy -> SLEEP");
        assertEquals(PetVisualState.SLEEP, PetStateArbitrator.arbitrateState(new PetStateArbitrator.Input(
                false, false, false, "idle", false, false, true, null, null, t0)), "Offline -> SLEEP");
        assertEquals(PetVisualState.SLEEP, PetStateArbitrator.arbitrateState(new PetStateArbitrator.Input(
                false, true, true, "idle", false, false, true, null, null, t0)), "Muted -> SLEEP");

        // 7. PEEK vs IDLE
        assertEquals(PetVisualState.PEEK, PetStateArbitrator.arbitrateState(new PetStateArbitrator.Input(
                false, true, false, "idle", false, false, true, null, null, t0)), "Docked online idle -> PEEK");
        assertEquals(PetVisualState.IDLE, PetStateArbitrator.arbitrateState(new PetStateArbitrator.Input(
                false, true, false, "idle", false, false, false, null, null, t0)), "Normal online idle -> IDLE");
    }

    private static void testFloatingStateMachineAndAutoPeek() {
        PetGesturePolicy policy = new PetGesturePolicy(PetGesturePolicy.EdgeSide.RIGHT, 0.40f, 3000L);
        assertEquals(PetGesturePolicy.FloatingMode.PEEK, policy.getMode(), "starts in PEEK");

        // 1. Single tap from PEEK with default HALF_DUPLEX -> ACTIVE_HALF + WAKE_HALF_DUPLEX
        assertEquals(PetGesturePolicy.Command.WAKE_HALF_DUPLEX,
                policy.onSingleTap(PetGesturePolicy.TapAction.HALF_DUPLEX, 1000L), "tap half duplex");
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_HALF, policy.getMode(), "mode ACTIVE_HALF");

        // Voice starts -> clears idle countdown
        policy.onActivitySignal(true, false, 1200L);
        assertEquals(PetGesturePolicy.Command.NONE, policy.tickAutoPeek(5000L), "must not auto-peek while speaking");

        // Voice ends at 6000ms -> 2999ms later still out, 3000ms later auto-docks to PEEK
        policy.onActivitySignal(false, false, 6000L);
        assertEquals(PetGesturePolicy.Command.NONE, policy.tickAutoPeek(8999L), "must not dock before 3s");
        assertEquals(PetGesturePolicy.Command.AUTO_DOCKED_TO_PEEK, policy.tickAutoPeek(9000L), "docks at 3s");
        assertEquals(PetGesturePolicy.FloatingMode.PEEK, policy.getMode(), "back to PEEK");

        // 2. Single tap from PEEK with FULL_DUPLEX tap config -> ACTIVE_FULL + ENTER_FULL_DUPLEX
        assertEquals(PetGesturePolicy.Command.ENTER_FULL_DUPLEX,
                policy.onSingleTap(PetGesturePolicy.TapAction.FULL_DUPLEX, 10000L), "tap full duplex");
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_FULL, policy.getMode(), "mode ACTIVE_FULL");
        assertEquals(PetGesturePolicy.Command.NONE, policy.tickAutoPeek(20000L), "ACTIVE_FULL must not auto-peek");

        // 3. Double tap from ACTIVE_FULL -> ACTIVE_HALF + EXIT_FULL_DUPLEX -> 3s idle -> PEEK
        assertEquals(PetGesturePolicy.Command.EXIT_FULL_DUPLEX, policy.onDoubleTap(21000L), "double tap exits full");
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_HALF, policy.getMode(), "mode ACTIVE_HALF after exit");
        assertEquals(PetGesturePolicy.Command.AUTO_DOCKED_TO_PEEK, policy.tickAutoPeek(24000L), "docks 3s after exit");

        // 4. Offline wake / TTS / music while PEEK -> auto slides out to ACTIVE_SHOW -> 3s idle -> PEEK
        assertTrue(policy.onActivitySignal(true, false, 30000L), "wake slides out from PEEK");
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_SHOW, policy.getMode(), "mode ACTIVE_SHOW");
        policy.onActivitySignal(false, false, 35000L);
        assertEquals(PetGesturePolicy.Command.AUTO_DOCKED_TO_PEEK, policy.tickAutoPeek(38000L), "auto-dock from ACTIVE_SHOW");

        // 5. Drag & snap to left edge with Y clamping, then 3s auto-dock
        policy.onDragStart(40000L);
        assertTrue(policy.isDragging(), "dragging flag");
        assertEquals(PetGesturePolicy.Command.SNAP_TO_EDGE, policy.onDragEnd(false, 0.22f, 0.99f, 41000L), "snap left");
        assertEquals(PetGesturePolicy.EdgeSide.LEFT, policy.getEdgeSide(), "snapped to LEFT");
        assertTrue(Math.abs(policy.getEdgeYFraction() - PetGesturePolicy.MAX_EDGE_Y_FRACTION) < 0.001f, "clamped max Y");
        assertEquals(PetGesturePolicy.Command.AUTO_DOCKED_TO_PEEK, policy.tickAutoPeek(44000L), "docks 3s after drop");

        // 6. Drag into bottom dismiss zone -> HIDDEN -> ignores activity -> notification restore -> PEEK
        policy.onDragStart(50000L);
        assertEquals(PetGesturePolicy.Command.DISMISSED_TO_HIDDEN, policy.onDragEnd(true, 0.50f, 0.92f, 51000L), "dismissed");
        assertTrue(policy.isHidden(), "hidden state");
        assertTrue(!policy.onActivitySignal(true, false, 52000L), "activity must NOT unhide dismissed pet");
        assertEquals(PetGesturePolicy.Command.RESTORED_TO_PEEK, policy.restoreFromHidden(55000L), "restore from notification");
        assertEquals(PetGesturePolicy.FloatingMode.PEEK, policy.getMode(), "restored to PEEK");

        // 7. Orientation/foldable coordinate clamp safety
        int yPortrait = PetGesturePolicy.computeClampedWindowY(0.5f, 2400, 200, 80, 120);
        assertTrue(yPortrait >= 80 && yPortrait <= 2400 - 200 - 120, "portrait clamp bounds");
        int yLandscape = PetGesturePolicy.computeClampedWindowY(0.95f, 1080, 200, 40, 40);
        assertTrue(yLandscape >= 40 && yLandscape <= 1080 - 200 - 40, "landscape clamp bounds");
        int yTiny = PetGesturePolicy.computeClampedWindowY(Float.NaN, 120, 200, 20, 20);
        assertTrue(yTiny >= 20, "NaN & tiny screen safe clamp");
    }

    private static void testTouchRecognizerGesturesAndPat() {
        PetGesturePolicy.TouchRecognizer rec = new PetGesturePolicy.TouchRecognizer(240L, 480L, 14f, true);

        // 1. Single tap emits only after 240ms window
        rec.onDown(100f, 100f, 1000L);
        List<PetGestureEvent> up1 = rec.onUp(102f, 101f, false, 1080L);
        assertTrue(up1.isEmpty(), "single tap waits for double-tap window");
        assertTrue(rec.onTimeoutCheck(1319L).isEmpty(), "still within 240ms window");
        List<PetGestureEvent> tapEvents = rec.onTimeoutCheck(1320L);
        assertEquals(1, tapEvents.size(), "single tap emitted at 240ms");
        assertEquals(PetGestureEvent.Type.TAP, tapEvents.get(0).type, "event type TAP");

        // 2. Double tap within 240ms cancels pending single tap
        rec.onDown(100f, 100f, 2000L);
        rec.onUp(100f, 100f, false, 2050L);
        rec.onDown(101f, 101f, 2150L);
        List<PetGestureEvent> dtEvents = rec.onUp(101f, 101f, false, 2200L);
        assertEquals(1, dtEvents.size(), "double tap emitted immediately on 2nd up");
        assertEquals(PetGestureEvent.Type.DOUBLE_TAP, dtEvents.get(0).type, "event type DOUBLE_TAP");
        assertTrue(rec.onTimeoutCheck(2600L).isEmpty(), "no stale TAP after DOUBLE_TAP");

        // 3. Long press at 480ms suppresses subsequent tap on up
        rec.onDown(100f, 100f, 3000L);
        assertTrue(rec.onTimeoutCheck(3479L).isEmpty(), "not long press yet");
        List<PetGestureEvent> lpEvents = rec.onTimeoutCheck(3480L);
        assertEquals(1, lpEvents.size(), "long press fired at 480ms");
        assertEquals(PetGestureEvent.Type.LONG_PRESS, lpEvents.get(0).type, "event type LONG_PRESS");
        assertTrue(rec.onUp(100f, 100f, false, 3600L).isEmpty(), "no tap after long press");

        // 4. Drag & dismiss
        rec.onDown(200f, 200f, 4000L);
        List<PetGestureEvent> dragStart = rec.onMove(230f, 220f, false, 4050L);
        assertEquals(2, dragStart.size(), "DRAG_START + DRAG_MOVE");
        assertEquals(PetGestureEvent.Type.DRAG_START, dragStart.get(0).type, "DRAG_START");
        List<PetGestureEvent> dragDismiss = rec.onUp(230f, 900f, true, 4200L);
        assertEquals(1, dragDismiss.size(), "DRAG_DISMISS on up in dismiss zone");
        assertEquals(PetGestureEvent.Type.DRAG_DISMISS, dragDismiss.get(0).type, "DRAG_DISMISS");

        // 5. Phase-B PAT oscillation detection (3 direction reversals inside small stroke)
        rec.onDown(100f, 100f, 5000L);
        assertTrue(rec.onMove(108f, 100f, false, 5050L).isEmpty(), "pat stroke 1 right");
        assertTrue(rec.onMove(100f, 100f, false, 5100L).isEmpty(), "pat reversal 1 left");
        assertTrue(rec.onMove(109f, 100f, false, 5150L).isEmpty(), "pat reversal 2 right");
        List<PetGestureEvent> patEvents = rec.onMove(101f, 100f, false, 5200L);
        assertEquals(1, patEvents.size(), "PAT emitted on 3rd reversal");
        assertEquals(PetGestureEvent.Type.PAT, patEvents.get(0).type, "event type PAT");
        rec.onUp(101f, 100f, false, 5250L);
    }

    private static void testConfigStorePersistenceAndEligibility() {
        InMemoryBackend backend = new InMemoryBackend();
        PetConfigStore store = new PetConfigStore(backend);

        // Verify defaults
        assertEquals("orb", store.getVoiceVisualMode(), "default visual mode");
        assertTrue(!store.isFloatingPetEnabled(), "default floating disabled");
        assertEquals("half_duplex", store.getFloatingPetTapAction(), "default tap action");
        assertTrue(store.isFloatingPetBubbleEnabled(), "default bubble enabled");
        assertEquals("right", store.getFloatingPetEdgeSide(), "default edge side");
        assertTrue(Math.abs(store.getFloatingPetEdgeYFraction() - 0.38f) < 0.001f, "default Y fraction");

        // Round-trip persistence
        store.setVoiceVisualMode("pet");
        store.setFloatingPetEnabled(true);
        store.setFloatingPetTapAction("full_duplex");
        store.setFloatingPetBubbleEnabled(false);
        store.setFloatingPetEdgeSide("left");
        store.setFloatingPetEdgeYFraction(0.62f);

        PetConfigStore reloaded = new PetConfigStore(backend);
        assertEquals("pet", reloaded.getVoiceVisualMode(), "persisted visual mode");
        assertTrue(reloaded.isFloatingPetEnabled(), "persisted floating enabled");
        assertEquals("full_duplex", reloaded.getFloatingPetTapAction(), "persisted tap action");
        assertTrue(!reloaded.isFloatingPetBubbleEnabled(), "persisted bubble disabled");
        assertEquals("left", reloaded.getFloatingPetEdgeSide(), "persisted edge side");
        assertTrue(Math.abs(reloaded.getFloatingPetEdgeYFraction() - 0.62f) < 0.001f, "persisted Y fraction");

        // Sanitization & clamping of corrupted values
        store.setVoiceVisualMode("bogus");
        store.setFloatingPetTapAction("unknown");
        store.setFloatingPetEdgeSide("center");
        store.setFloatingPetEdgeYFraction(-5.0f);
        assertEquals("orb", store.getVoiceVisualMode(), "sanitized visual mode");
        assertEquals("half_duplex", store.getFloatingPetTapAction(), "sanitized tap action");
        assertEquals("right", store.getFloatingPetEdgeSide(), "sanitized edge side");
        assertTrue(Math.abs(store.getFloatingPetEdgeYFraction() - PetGesturePolicy.MIN_EDGE_Y_FRACTION) < 0.001f, "min Y clamp");

        store.setFloatingPetEdgeYFraction(Float.NaN);
        assertTrue(Math.abs(store.getFloatingPetEdgeYFraction() - PetConfigStore.DEFAULT_EDGE_Y_FRACTION) < 0.001f, "NaN Y clamp");

        // Device-profile & APK-packaging eligibility rules
        assertTrue(!PetConfigStore.shouldAllowFloatingPet("phone", false, false), "slim APK must hide floating pet");
        assertTrue(!PetConfigStore.shouldAllowFloatingPet("headless_speaker", false, true), "R1 headless speaker hides floating pet");
        assertTrue(!PetConfigStore.shouldAllowFloatingPet("wall_panel_86", true, true), "Kiosk 86 panel hides floating pet");
        assertTrue(PetConfigStore.shouldAllowFloatingPet("phone", false, true), "phone full APK allows floating pet");
        assertTrue(PetConfigStore.shouldAllowFloatingPet("foldable", false, true), "foldable/tablet full APK allows floating pet");
        assertTrue(PetConfigStore.shouldAllowFloatingPet("wall_panel_86", false, true), "non-kiosk 86 panel allows toggle");

        // Verify I18n keys resolve cleanly in both languages
        String[] requiredKeys = new String[]{
                "visual_mode_orb", "visual_mode_pet", "settings_pet_title",
                "settings_floating_pet", "settings_floating_tap_action",
                "settings_floating_bubble", "pet_notif_summon", "pet_dismiss_hint"
        };
        for (String key : requiredKeys) {
            assertTrue(!key.equals(I18n.t(I18n.LANG_ZH, key)), "Missing ZH i18n key: " + key);
            assertTrue(!key.equals(I18n.t(I18n.LANG_EN, key)), "Missing EN i18n key: " + key);
        }
    }

    private static void testAuditRemediationEdgeCases() {
        // 1. Background voice-turn speech bubble cold-start vs fresh-turn gating (Item 5)
        long wallNow = 1_796_000_100_000L;
        long voiceActiveAt = wallNow - 1_200L;

        // Cold start with stale historical message and no voice turn -> suppressed
        assertTrue(!PetStateArbitrator.shouldShowTranscriptBubble(
                "", "assistant|" + (wallNow - 3_600_000L) + "|old", "assistant",
                wallNow - 3_600_000L, 0L, wallNow),
                "cold start historical message must be suppressed");

        // Cold start with stale historical message even during recent voice turn -> suppressed
        assertTrue(!PetStateArbitrator.shouldShowTranscriptBubble(
                "", "assistant|" + (voiceActiveAt - 10_000L) + "|old", "assistant",
                voiceActiveAt - 10_000L, voiceActiveAt, wallNow),
                "stale historical message older than voice turn - 5s must be suppressed");

        // Cold start with missing entry timestamp (0) -> suppressed
        assertTrue(!PetStateArbitrator.shouldShowTranscriptBubble(
                "", "assistant|0|unknown_ts", "assistant",
                0L, voiceActiveAt, wallNow),
                "zero timestamp on initial seed must be suppressed");

        // Cold background start with fresh first voice-turn reply (within 5s skew tolerance) -> SHOWN
        assertTrue(PetStateArbitrator.shouldShowTranscriptBubble(
                "", "assistant|" + (voiceActiveAt + 400L) + "|你好呀", "assistant",
                voiceActiveAt + 400L, voiceActiveAt, wallNow),
                "first background voice turn reply must NOT be suppressed on cold start");
        assertTrue(PetStateArbitrator.shouldShowTranscriptBubble(
                "", "assistant|" + (voiceActiveAt - 5_000L) + "|skew_boundary", "assistant",
                voiceActiveAt - 5_000L, voiceActiveAt, wallNow),
                "5s clock-skew boundary must be allowed on fresh turn");

        // Duplicate key -> suppressed
        assertTrue(!PetStateArbitrator.shouldShowTranscriptBubble(
                "assistant|100|hi", "assistant|100|hi", "assistant",
                wallNow, voiceActiveAt, wallNow),
                "duplicate bubble key must be suppressed");

        // Seeded key -> new assistant message allowed; stale user message suppressed
        assertTrue(PetStateArbitrator.shouldShowTranscriptBubble(
                "assistant|1|prev", "assistant|2|proactive", "assistant",
                wallNow, 0L, wallNow),
                "seeded key allows proactive assistant message");
        assertTrue(!PetStateArbitrator.shouldShowTranscriptBubble(
                "assistant|1|prev", "user|2|old_user", "user",
                wallNow - 60_000L, 0L, wallNow),
                "stale user message outside recent turn suppressed");
        assertTrue(PetStateArbitrator.shouldShowTranscriptBubble(
                "assistant|1|prev", "user|2|fresh_user", "user",
                wallNow - 500L, voiceActiveAt, wallNow),
                "fresh user message during recent turn shown");

        // Empty-transcript baseline already observed (baselineSeeded=true, previousKey="")
        // must show first reply even with missing ts_ms (0) or >5s Core/Android clock skew!
        assertTrue(PetStateArbitrator.shouldShowTranscriptBubble(
                true, "", "assistant|0|first_after_empty", "assistant",
                0L, voiceActiveAt, wallNow),
                "seeded empty baseline allows first reply with tsMs=0");
        assertTrue(PetStateArbitrator.shouldShowTranscriptBubble(
                true, "", "assistant|" + (voiceActiveAt - 60_000L) + "|skewed_core_clock", "assistant",
                voiceActiveAt - 60_000L, voiceActiveAt, wallNow),
                "seeded empty baseline allows first reply despite 60s Core clock skew");
        assertTrue(!PetStateArbitrator.shouldShowTranscriptBubble(
                false, "", "assistant|" + (voiceActiveAt - 60_000L) + "|unseeded_old", "assistant",
                voiceActiveAt - 60_000L, voiceActiveAt, wallNow),
                "unseeded cold start still suppresses stale historical message");

        // 2. PetDirective wall-clock TTL expiry calculation & nearest delay (Item 6)
        PetDirective patDir = new PetDirective("happy", "pat", "", 2200L, 10, wallNow, PetDirective.SOURCE_INTERACTION);
        PetDirective coreDir = new PetDirective("calm", "remind", "喝水", 4000L, 5, wallNow + 500L, PetDirective.SOURCE_CORE);

        assertEquals(2200L, patDir.remainingMs(wallNow), "pat remaining at t0");
        assertEquals(1200L, PetDirective.nextExpiryDelayMs(patDir, coreDir, wallNow + 1000L),
                "earliest expiry picks shorter pat directive");
        assertEquals(2000L, PetDirective.nextExpiryDelayMs(patDir, coreDir, wallNow + 2500L),
                "after pat expires, picks remaining core directive TTL");
        assertEquals(-1L, PetDirective.nextExpiryDelayMs(patDir, coreDir, wallNow + 4500L),
                "after both expire, returns -1");
        assertEquals(-1L, PetDirective.nextExpiryDelayMs(null, null, wallNow),
                "null directives return -1");

        // Verify PetStateArbitrator expires wall-clock directives cleanly
        PetStateArbitrator.Result beforeExp = PetStateArbitrator.arbitrate(new PetStateArbitrator.Input(
                false, true, false, "idle", false, false, true, patDir, coreDir, wallNow + 2199L));
        assertEquals(PetStateArbitrator.Source.INTERACTION, beforeExp.source, "interaction active before TTL");
        PetStateArbitrator.Result midExp = PetStateArbitrator.arbitrate(new PetStateArbitrator.Input(
                false, true, false, "idle", false, false, true, patDir, coreDir, wallNow + 2200L));
        assertEquals(PetStateArbitrator.Source.CORE_DIRECTIVE, midExp.source, "falls through to core directive after pat TTL");
        PetStateArbitrator.Result afterExp = PetStateArbitrator.arbitrate(new PetStateArbitrator.Input(
                false, true, false, "idle", false, false, true, patDir, coreDir, wallNow + 4500L));
        assertEquals(PetStateArbitrator.Source.PEEK, afterExp.source, "returns to PEEK once all directives expire");

        // 3. Full-duplex failure rollback & ACTION_CANCEL drag auto-peek (Item 7)
        PetGesturePolicy policy = new PetGesturePolicy(PetGesturePolicy.EdgeSide.RIGHT, 0.38f, 3000L);
        assertEquals(PetGesturePolicy.Command.ENTER_FULL_DUPLEX, policy.onDoubleTap(1000L), "optimistic full duplex");
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_FULL, policy.getMode(), "in ACTIVE_FULL");
        assertEquals(PetGesturePolicy.Command.NONE, policy.tickAutoPeek(5000L), "ACTIVE_FULL suppresses auto-peek");

        // Simulate Core failure rollback via onDuplexModeSynced(false, ...)
        policy.onDuplexModeSynced(false, 1500L);
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_HALF, policy.getMode(), "rolled back to ACTIVE_HALF");
        assertEquals(1500L, policy.getIdleSinceMs(), "rollback starts idle countdown");
        assertEquals(PetGesturePolicy.Command.NONE, policy.tickAutoPeek(4499L), "not docked before 3s");
        assertEquals(PetGesturePolicy.Command.AUTO_DOCKED_TO_PEEK, policy.tickAutoPeek(4500L), "docks 3s after rollback");

        // Simulate mid-drag ACTION_CANCEL from PEEK -> snaps to ACTIVE_SHOW and auto-docks after 3s
        policy.onDragStart(10_000L);
        assertTrue(policy.isDragging(), "dragging started");
        assertEquals(PetGesturePolicy.Command.SNAP_TO_EDGE,
                policy.onDragEnd(false, 0.8f, 0.4f, 10_200L), "drag cancel snaps to edge");
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_SHOW, policy.getMode(), "ACTIVE_SHOW after drag cancel");
        assertEquals(10_200L, policy.getIdleSinceMs(), "drag cancel records idleSinceMs");
        assertEquals(PetGesturePolicy.Command.AUTO_DOCKED_TO_PEEK,
                policy.tickAutoPeek(13_200L), "auto-docks 3s after drag cancel");

        // Simulate mid-drag ACTION_CANCEL while in ACTIVE_FULL -> preserves ACTIVE_FULL without auto-peek
        policy.onDuplexModeSynced(true, 20_000L);
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_FULL, policy.getMode(), "full duplex synced from PEEK");
        policy.onDragStart(21_000L);
        policy.onDragEnd(false, 0.2f, 0.5f, 21_300L);
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_FULL, policy.getMode(), "ACTIVE_FULL preserved after drag cancel");
        assertEquals(PetGesturePolicy.Command.NONE, policy.tickAutoPeek(30_000L), "ACTIVE_FULL does not auto-peek");

        // Dedicated onDragCancel() preserves pre-drag edgeSide & edgeYFraction (keeps in sync with config)
        PetGesturePolicy cancelPolicy = new PetGesturePolicy(PetGesturePolicy.EdgeSide.RIGHT, 0.38f, 3000L);
        assertEquals(PetGesturePolicy.Command.NONE, cancelPolicy.onDragCancel(1000L), "no-op when not dragging");
        cancelPolicy.onDragStart(1000L);
        assertEquals(PetGesturePolicy.Command.SNAP_TO_EDGE, cancelPolicy.onDragCancel(1200L), "cancel snaps back");
        assertEquals(PetGesturePolicy.EdgeSide.RIGHT, cancelPolicy.getEdgeSide(), "edge side unchanged on cancel");
        assertTrue(Math.abs(cancelPolicy.getEdgeYFraction() - 0.38f) < 0.001f, "edge Y unchanged on cancel");
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_SHOW, cancelPolicy.getMode(), "ACTIVE_SHOW after cancel");
        assertEquals(1200L, cancelPolicy.getIdleSinceMs(), "cancel starts auto-peek idle countdown");
        assertEquals(PetGesturePolicy.Command.AUTO_DOCKED_TO_PEEK,
                cancelPolicy.tickAutoPeek(4200L), "docks back to PEEK 3s after onDragCancel");

        // onDragCancel from ACTIVE_FULL preserves ACTIVE_FULL and edge
        cancelPolicy.onDuplexModeSynced(true, 5000L);
        cancelPolicy.onDragStart(5100L);
        assertEquals(PetGesturePolicy.Command.SNAP_TO_EDGE, cancelPolicy.onDragCancel(5300L), "cancel snaps back in full duplex");
        assertEquals(PetGesturePolicy.FloatingMode.ACTIVE_FULL, cancelPolicy.getMode(), "ACTIVE_FULL preserved on cancel");
        assertEquals(PetGesturePolicy.Command.NONE, cancelPolicy.tickAutoPeek(15_000L), "no auto-peek in ACTIVE_FULL");

        // TouchRecognizer.onCancel() must clear pendingSingleTap so next tap does not spuriously fire DOUBLE_TAP
        PetGesturePolicy.TouchRecognizer cancelRec = new PetGesturePolicy.TouchRecognizer(240L, 480L, 14f, false);
        cancelRec.onDown(100f, 100f, 0L);
        cancelRec.onUp(100f, 100f, false, 40L);
        assertTrue(cancelRec.hasPendingSingleTap(), "first tap arms pendingSingleTap");
        cancelRec.onDown(100f, 100f, 80L);
        cancelRec.onCancel();
        assertTrue(!cancelRec.hasPendingSingleTap(), "onCancel must clear pendingSingleTap");
        cancelRec.onDown(100f, 100f, 120L);
        List<PetGestureEvent> afterCancelUp = cancelRec.onUp(100f, 100f, false, 160L);
        assertEquals(0, afterCancelUp.size(), "tap right after cancelled gesture must not fire DOUBLE_TAP");
        List<PetGestureEvent> afterCancelTimeout = cancelRec.onTimeoutCheck(410L);
        assertEquals(1, afterCancelTimeout.size(), "resolves cleanly as single TAP");
        assertEquals(PetGestureEvent.Type.TAP, afterCancelTimeout.get(0).type, "single TAP after cancel");

        // PetDirective.reanchorToMonotonic preserves remaining TTL across wall-clock jumps
        long wallT0 = 1_796_000_000_000L;
        long monoT0 = 25_000L;
        PetDirective wallDir = new PetDirective("calm", "remind", "喝水", 4000L, 5, wallT0, PetDirective.SOURCE_CORE);
        PetDirective reanchored = PetDirective.reanchorToMonotonic(wallDir, wallT0 + 500L, monoT0);
        assertTrue(reanchored != null, "unexpired wall directive reanchors cleanly");
        assertEquals(3500L, reanchored.remainingMs(monoT0), "remaining TTL preserved after 500ms elapsed");
        assertTrue(!reanchored.isExpired(monoT0 + 3499L), "not expired before remaining TTL elapses");
        assertTrue(reanchored.isExpired(monoT0 + 3500L), "expires at exact monotonic deadline");

        // Wall-clock backward jump at receipt clamps elapsed to 0 instead of inflating TTL
        PetDirective backJump = PetDirective.reanchorToMonotonic(wallDir, wallT0 - 3_600_000L, monoT0);
        assertTrue(backJump != null, "backward wall-clock jump keeps directive active");
        assertEquals(4000L, backJump.remainingMs(monoT0), "backward jump clamps elapsed to 0 (full 4000ms TTL)");

        // Already-expired wall-clock directive returns null
        assertTrue(PetDirective.reanchorToMonotonic(wallDir, wallT0 + 4000L, monoT0) == null,
                "expired directive reanchors to null");
        assertTrue(PetDirective.reanchorToMonotonic(null, wallT0, monoT0) == null,
                "null directive reanchors to null");

        // Already-monotonic directive keeps its monotonic anchor even if wall clock differs wildly
        PetDirective monoDir = new PetDirective("happy", "pat", "", 2200L, 10, monoT0 - 200L, PetDirective.SOURCE_INTERACTION);
        PetDirective monoKept = PetDirective.reanchorToMonotonic(monoDir, wallT0, monoT0);
        assertTrue(monoKept != null, "already-monotonic directive kept");
        assertEquals(2000L, monoKept.remainingMs(monoT0), "already-monotonic remaining TTL preserved");
    }

    private static String readFileUtf8(File file) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) >= 0) {
                out.write(buf, 0, r);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Reads width & height directly from PNG IHDR chunk (bytes 16..23) in pure JVM. */
    private static int[] readPngDimensions(File file) throws Exception {
        byte[] header = new byte[24];
        try (FileInputStream in = new FileInputStream(file)) {
            int n = in.read(header);
            assertTrue(n == 24, "PNG header too short: " + file.getName());
        }
        assertTrue((header[0] & 0xFF) == 0x89 && header[1] == 'P' && header[2] == 'N' && header[3] == 'G',
                "Invalid PNG signature: " + file.getName());
        int w = ((header[16] & 0xFF) << 24) | ((header[17] & 0xFF) << 16)
                | ((header[18] & 0xFF) << 8) | (header[19] & 0xFF);
        int h = ((header[20] & 0xFF) << 24) | ((header[21] & 0xFF) << 16)
                | ((header[22] & 0xFF) << 8) | (header[23] & 0xFF);
        return new int[]{w, h};
    }

    private static void expectThrows(Runnable r, String label) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException for: " + label);
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Assertion failed (" + msg + "): expected=" + expected + " actual=" + actual);
        }
    }
}
