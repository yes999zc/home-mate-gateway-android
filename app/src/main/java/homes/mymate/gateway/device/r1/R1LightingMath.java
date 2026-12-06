// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.device.r1;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java Phicomm R1 protocol constants, Dot2-aligned semantic RGB voice LED mapping,
 * beat-reactive multi-color music ambient sequencer, stock PlayerVisualizer HSB math,
 * Hi-Fi EQ presets, and physical top-button action mapping.
 *
 * Kept free of Android framework imports so every state transition and lighting calculation
 * is deterministically verified in {@code ./tools/test_jvm.sh}.
 */
public final class R1LightingMath {

    // Stock R1 msgcenter domains (android.os.MessageDispatchManager)
    public static final int DOMAIN_PLAYER = 4;
    public static final int DOMAIN_PLAYER_RESPONSE = 8;
    public static final int DOMAIN_BLUETOOTH_EXTERNAL = 64;
    public static final int DOMAIN_KEY_EVENT = 256;
    public static final int DOMAIN_LIGHT = 4096;
    public static final int DOMAIN_SYSTEM_CONTROL = 16384;
    public static final int DOMAIN_DEVICE_STATUS_SYNC = 32768;

    // DOMAIN_LIGHT (4096) arg2 actions
    public static final int LIGHT_ACTION_OPEN = 0;
    public static final int LIGHT_ACTION_CLOSE = 1;

    // DOMAIN_LIGHT (4096) stock light IDs verified against /system/etc/lights_effects.conf:
    // Channel 1 (multi_leds1, 24-LED white top ring — ONLY IDs 1..24 have mChannel=1)
    public static final int LIGHT_ID_WAKE_MIN = 1;
    public static final int LIGHT_ID_WAKE_MAX = 24;

    // Channel 2 (gpio, 4-LED red mute ring)
    public static final int LIGHT_ID_DORMANT = 100;

    // Channel 0 (multi_leds0, 15-LED full-RGB waist ambient ring; note 503 also has mChannel=0!)
    public static final int LIGHT_ID_BREATHE_AMBER = 200;
    public static final int LIGHT_ID_BREATHE_WHITE = 202;
    public static final int LIGHT_ID_LOADING = 203; // Smooth 3.3s breathing deep blue (#1414FF)
    public static final int LIGHT_ID_BREATHE_BLUE = 203;
    /** Reserved for stock EchoService external standby (never opened by Home Mate to avoid PID conflicts). */
    public static final int LIGHT_ID_WAITING_EXTERNAL_CONNECT = 204;
    public static final int LIGHT_ID_BREATHE_CYAN = 204;
    public static final int LIGHT_ID_BREATHE_RED_FAST = 206; // Fast 0.5s pulsing alert red (#FF0000)
    public static final int LIGHT_ID_COLOR_DEEP_BLUE = 251; // Solid deep blue (#1414FF)
    public static final int LIGHT_ID_COLOR_AMBER = 252; // Solid warm amber/orange (HSB 30deg)
    public static final int LIGHT_ID_COLOR_PURPLE = 253; // Solid purple/violet (HSB 275deg)
    public static final int LIGHT_ID_NET_DISCONNECT = 254; // 60s solid red (#FF0000)
    /** Reserved for stock EchoService active BT/DLNA/AirPlay session (enterBusy/exitBusy); never opened by Home Mate. */
    public static final int LIGHT_ID_EXTERNAL_CONNECT_PLAYING = 255;
    public static final int LIGHT_ID_COLOR_CYAN = 255;
    public static final int LIGHT_ID_COLOR_RED = 500; // Solid red (#FF0000, duration=0)
    public static final int LIGHT_ID_COLOR_GREEN = 501; // Solid emerald green (#00FF00, duration=0)
    public static final int LIGHT_ID_COLOR_BLUE = 502; // Solid vivid blue (#0000FF, duration=0)
    /** Note: 503 is mChannel=0 in lights_effects.conf (LEDs 16..39); do NOT combine with another Ch0 light. */
    public static final int LIGHT_ID_TOP_WHITE_SOLID = 503;
    /** Solid black (#000000) on Channel 0 (LEDs 1..15); unused by EchoService so dark idle has zero PID conflict. */
    public static final int LIGHT_ID_OFF_CH0 = 504;
    /** Reserved for stock EchoService PlayerVisualizer (never opened by Home Mate). */
    public static final int LIGHT_ID_PLAYING_MUSIC_EFFECT = 519;
    /** 16-level smooth hardware-interpolated brightness ramp UP (300..315) & DOWN (400..415) in lights_effects.conf. */
    public static final int LIGHT_ID_STEP_UP_BASE = 300;
    public static final int LIGHT_ID_STEP_DOWN_BASE = 400;
    public static final int LIGHT_STEP_LEVELS = 16;

    // DOMAIN_PLAYER (4) stock commands
    public static final int PLAYER_CMD_PAUSE = 2;
    public static final int PLAYER_CMD_RESUME = 3;
    public static final int PLAYER_CMD_STOP = 4;
    public static final int PLAYER_CMD_PREV = 5;
    public static final int PLAYER_CMD_NEXT = 6;
    public static final int PLAYER_CMD_PLAY_MODE = 7;
    public static final int PLAYER_CMD_STOP_FADEOUT = 10;
    public static final int PLAYER_CMD_PLAY_LIST_INDEX = 15;
    public static final int PLAY_MODE_SINGLE_CYCLE = 3;
    public static final int PLAYER_CMD_MUSIC_LIGHT_ONOFF = 64;
    public static final int PLAYER_CMD_MUSIC_LIGHT_LUMA = 65;
    public static final int PLAYER_CMD_MUSIC_LIGHT_CHROMA = 66;
    public static final int PLAYER_CMD_MUSIC_LIGHT_MODE = 67;

    // DOMAIN_BLUETOOTH_EXTERNAL (64) stock commands (boots BT A2DP Sink + DLNA + AirPlay in EchoService)
    public static final int EXTERNAL_CMD_START_WAIT = 1;
    public static final int EXTERNAL_CMD_STOP = 2;
    public static final int EXTERNAL_CMD_RESTART_WAIT = 3;

    // DOMAIN_SYSTEM_CONTROL (16384) stock sound effect toggle
    public static final int SYSTEM_CMD_SOUND_EFFECT = 100;

    // DOMAIN_DEVICE_STATUS_SYNC (32768) stock EchoService status arg1 values
    public static final int DEVICE_STATUS_MUSIC_STATE = 51;
    public static final int DEVICE_STATUS_EXTERNAL_WAIT_STATE = 52;

    // DOMAIN_KEY_EVENT (256) stock top-button arg1 values
    public static final int KEY_SINGLE_CLICK = 1;
    public static final int KEY_DOUBLE_CLICK = 2;
    public static final int KEY_TRIPLE_CLICK = 3;
    public static final int KEY_LONG_CLICK = 5;

    // Event-driven re-arm timing when EchoService's 90s external-connect timer stops BT/DLNA/AirPlay
    public static final long EXTERNAL_REARM_DELAY_MS = 1_500L;
    public static final long EXTERNAL_REARM_COOLDOWN_MS = 10_000L;

    public static final int DEFAULT_AMBIENT_COLOR_RGB = 0xFF9E44; // Warm amber night/ambient glow
    public static final int DEFAULT_LUMA_GAIN = 85;
    public static final int DEFAULT_CHROMA_GAIN = 3;

    public enum ButtonAction {
        NONE,
        INTERRUPT_OR_WAKE,
        TOGGLE_AMBIENT_LIGHT,
        TOGGLE_EXTERNAL_MEDIA,
        TOGGLE_MIC_MUTE
    }

    public enum EqPreset {
        FLAT("flat", "原声直通", "Flat (Passthrough)", new short[]{0, 0, 0, 0, 0}, (short) 0),
        HARMAN_VOCAL("harman_vocal", "哈曼人声", "Harman Vocal", new short[]{150, 100, 250, 200, 100}, (short) 250),
        DEEP_BASS("deep_bass", "澎湃低音", "Deep Bass", new short[]{450, 250, 0, 100, 150}, (short) 650),
        NIGHT_SOFT("night_soft", "夜间柔音", "Night Soft", new short[]{-200, -100, 100, -150, -300}, (short) 0);

        public final String id;
        public final String labelZh;
        public final String labelEn;
        /** 5-band gains in millibels (e.g., 300 = +3.0 dB), mapped across device equalizer bands. */
        public final short[] bandMillibels;
        /** BassBoost strength in [0, 1000]. */
        public final short bassBoostStrength;

        EqPreset(String id, String labelZh, String labelEn, short[] bandMillibels, short bassBoostStrength) {
            this.id = id;
            this.labelZh = labelZh;
            this.labelEn = labelEn;
            this.bandMillibels = bandMillibels;
            this.bassBoostStrength = bassBoostStrength;
        }

        public static EqPreset fromId(String id) {
            if (id != null) {
                String clean = id.trim().toLowerCase(Locale.US);
                for (EqPreset p : values()) {
                    if (p.id.equals(clean)) {
                        return p;
                    }
                }
            }
            return FLAT;
        }
    }

    /**
     * Dot2-aligned semantic LED plan across R1's 3 hardware LED channels:
     * - ch0LightId: 15-LED full-RGB waist ambient ring (multi_leds0), 0 = none
     * - ch1LightId: 24-LED white top ring (multi_leds1), 0 = none
     * - ch2LightId: 4-LED red mute GPIO ring (gpio), 0 = none
     * - musicReactive: true when live audio energy should drive colorful music ambient shifts on ch0
     */
    public static final class VoiceLedPlan {
        public final int ch0LightId;
        public final int ch1LightId;
        public final int ch2LightId;
        public final boolean musicReactive;

        public VoiceLedPlan(int ch0LightId, int ch1LightId, int ch2LightId, boolean musicReactive) {
            this.ch0LightId = ch0LightId;
            this.ch1LightId = ch1LightId;
            this.ch2LightId = ch2LightId;
            this.musicReactive = musicReactive;
        }
    }

    /**
     * Maps Home Mate assistant semantic state to Phicomm R1's real RGB hardware light IDs,
     * aligned with Echo Dot 2's semantic palette ({@code leds.rs}), while strictly avoiding
     * stock EchoService-owned IDs ({@code 204}, {@code 255}, {@code 519}) and Channel-0 collisions:
     * - disconnected / error: fast pulsing alert red (206)
     * - muted: solid red waist ring (500) + red mute GPIO top LEDs (100)
     * - wake: emerald green waist ring (501, Ch0) + white directional top ring flash (1, Ch1)
     * - listening: emerald green waist ring (501, Ch0)
     * - hearing / recording: emerald green waist ring (501, Ch0) + white top ring halo (1, Ch1)
     * - thinking / processing / connecting: smooth breathing deep blue (203, Ch0)
     * - speaking: solid vivid blue (502, Ch0 — distinct from breathing 203, zero EchoService conflict)
     * - music / playing: Dot2 purple base (253, Ch0) + beat-reactive colorful RGB ambient show
     * - paused: solid warm amber gold (252, Ch0)
     * - idle: gentle breathing warm amber (200, Ch0) if ambientLightEnabled, else dark override (504, Ch0)
     */
    public static VoiceLedPlan resolveVoiceLedPlan(
            String assistantState,
            boolean muted,
            boolean connected,
            boolean ambientLightEnabled) {
        return resolveVoiceLedPlan(assistantState, muted, connected, ambientLightEnabled, false);
    }

    /**
     * Resolves the 3-channel LED plan including Bluetooth-sink light coupling:
     * - When idle and {@code bluetoothSinkActive == false}: Channel 0 is DARK ({@code 504}) so
     *   turning Bluetooth off cleanly extinguishes Bluetooth ambient lighting with zero linger.
     * - When idle and {@code bluetoothSinkActive == true}: Channel 0 is released ({@code 0}) so
     *   stock {@code EchoService}'s native cyan BT indicator ({@code 204} breathing / {@code 255}
     *   connected) displays without Home Mate overwriting it.
     * - When playing Home Mate music with {@code ambientLightEnabled}: uses smooth breathing
     *   sapphire ({@code 203}) as base while {@link R1StockVisualizerBridge} drives continuous
     *   60fps HSB + FFT lighting via {@code EchoService} {@code PlayerVisualizer(0)}.
     */
    public static VoiceLedPlan resolveVoiceLedPlan(
            String assistantState,
            boolean muted,
            boolean connected,
            boolean ambientLightEnabled,
            boolean bluetoothSinkActive) {
        if (!connected) {
            return new VoiceLedPlan(LIGHT_ID_BREATHE_RED_FAST, 0, 0, false);
        }
        if (muted) {
            return new VoiceLedPlan(LIGHT_ID_COLOR_RED, 0, LIGHT_ID_DORMANT, false);
        }
        String norm = assistantState != null ? assistantState.trim().toLowerCase(Locale.US) : "idle";
        if ("error".equals(norm)) {
            return new VoiceLedPlan(LIGHT_ID_BREATHE_RED_FAST, 0, 0, false);
        }
        if ("wake".equals(norm)) {
            return new VoiceLedPlan(LIGHT_ID_COLOR_GREEN, LIGHT_ID_WAKE_MIN, 0, false);
        }
        if ("listening".equals(norm)) {
            return new VoiceLedPlan(LIGHT_ID_COLOR_GREEN, 0, 0, false);
        }
        if ("hearing".equals(norm) || "recording".equals(norm)) {
            // Use Channel-1 light 1 (mChannel=1) rather than 503 (mChannel=0), so LightsEffectService
            // runs both emerald green waist (Ch0) and crisp top white halo (Ch1) simultaneously.
            return new VoiceLedPlan(LIGHT_ID_COLOR_GREEN, LIGHT_ID_WAKE_MIN, 0, false);
        }
        if ("thinking".equals(norm) || "processing".equals(norm) || "connecting".equals(norm)) {
            return new VoiceLedPlan(LIGHT_ID_BREATHE_BLUE, 0, 0, false);
        }
        if ("speaking".equals(norm)) {
            // Use solid vivid blue (502) rather than 204/255 so Home Mate never steals
            // LightsEffectService owner PID from EchoService external standby (204) or playback (255).
            return new VoiceLedPlan(LIGHT_ID_COLOR_BLUE, 0, 0, false);
        }
        if ("music".equals(norm) || "playing".equals(norm)) {
            if (!ambientLightEnabled) {
                return new VoiceLedPlan(LIGHT_ID_OFF_CH0, 0, 0, false);
            }
            return new VoiceLedPlan(LIGHT_ID_BREATHE_BLUE, 0, 0, true);
        }
        if ("paused".equals(norm)) {
            return new VoiceLedPlan(LIGHT_ID_COLOR_AMBER, 0, 0, false);
        }
        // idle / unknown: coupled with Bluetooth sink state so turning BT off turns off BT light.
        if (bluetoothSinkActive && ambientLightEnabled) {
            return new VoiceLedPlan(0, 0, 0, false);
        }
        return new VoiceLedPlan(LIGHT_ID_OFF_CH0, 0, 0, false);
    }

    /**
     * Smooth, audio-visualizer best-practice fallback sequencer for unrooted Phicomm R1 when
     * {@link R1StockVisualizerBridge} is unavailable.
     *
     * Instead of hard-cutting between clashing neon solid presets (253/502/501/252/500), drives
     * the hardware-interpolated 16-level brightness ramp in {@code /system/etc/lights_effects.conf}
     * ({@code 300..315} smooth 100ms step UP, {@code 400..415} smooth 100ms step DOWN) using an
     * asymmetric fast-attack / slow-release EMA envelope (clamped to +-2 steps/frame) and falls
     * back to silky 1500ms-fade sapphire breathing ({@code 203}) during sustained quiet passages.
     */
    public static final class MusicLightSequencer {
        private static final long MIN_STEP_INTERVAL_MS = 110L;
        private static final long QUIET_BREATHE_MS = 2_400L;
        private static final double ATTACK_ALPHA = 0.42;
        private static final double RELEASE_ALPHA = 0.14;

        private int currentLevel = 4;
        private int currentLightId = LIGHT_ID_BREATHE_BLUE;
        private double envelope = 0.25;
        private long lastStepMs = 0L;
        private boolean hasQuietSince = false;
        private long quietSinceMs = 0L;
        private boolean initialized = false;

        public synchronized void reset() {
            currentLevel = 4;
            currentLightId = LIGHT_ID_BREATHE_BLUE;
            envelope = 0.25;
            lastStepMs = 0L;
            hasQuietSince = false;
            quietSinceMs = 0L;
            initialized = false;
        }

        public synchronized int getCurrentLightId() {
            return currentLightId;
        }

        public synchronized int getCurrentLevel() {
            return currentLevel;
        }

        /**
         * Evaluates live music RMS & bass energy and returns the next smoothly hardware-faded
         * Channel-0 light ID ({@code 300..315} ramp up, {@code 400..415} ramp down, or {@code 203}
         * gentle breathing during prolonged silence). Never emits clashing hard-cut neon presets.
         */
        public synchronized int step(long nowMs, double rmsDbfs, double bassDbfs, int chromaGain) {
            double blendedDbfs = 0.40 * rmsDbfs + 0.60 * bassDbfs;
            double rawNorm = (blendedDbfs + 50.0) / 38.0;
            if (rawNorm < 0.0) {
                rawNorm = 0.0;
            } else if (rawNorm > 1.0) {
                rawNorm = 1.0;
            }
            // Perceptual gamma curve so gentle passages glow softly and bass beats swell smoothly.
            double targetEnv = Math.pow(rawNorm, 1.35);

            if (!initialized) {
                initialized = true;
                lastStepMs = nowMs;
                envelope = targetEnv;
                currentLevel = Math.max(1, Math.min(LIGHT_STEP_LEVELS - 1, (int) Math.round(envelope * 15.0)));
                currentLightId = LIGHT_ID_STEP_UP_BASE + currentLevel;
                return currentLightId;
            }

            double alpha = (targetEnv > envelope) ? ATTACK_ALPHA : RELEASE_ALPHA;
            envelope = envelope + alpha * (targetEnv - envelope);

            if (blendedDbfs < -48.0) {
                if (!hasQuietSince) {
                    hasQuietSince = true;
                    quietSinceMs = nowMs;
                } else if (nowMs - quietSinceMs >= QUIET_BREATHE_MS) {
                    currentLightId = LIGHT_ID_BREATHE_BLUE;
                    return currentLightId;
                }
            } else {
                hasQuietSince = false;
                quietSinceMs = 0L;
            }

            long elapsed = (nowMs >= lastStepMs) ? (nowMs - lastStepMs) : MIN_STEP_INTERVAL_MS;
            if (elapsed < MIN_STEP_INTERVAL_MS) {
                return currentLightId;
            }

            int desiredLevel = Math.max(0, Math.min(LIGHT_STEP_LEVELS - 1, (int) Math.round(envelope * 15.0)));
            int delta = desiredLevel - currentLevel;
            if (delta == 0) {
                if (currentLightId == LIGHT_ID_BREATHE_BLUE && blendedDbfs >= -48.0) {
                    currentLightId = LIGHT_ID_STEP_UP_BASE + currentLevel;
                    lastStepMs = nowMs;
                }
                return currentLightId;
            }
            // Clamp step size to +-1 so adjacent 300..315 / 400..415 100ms kernel fades connect seamlessly.
            int clampedDelta = Math.max(-1, Math.min(1, delta));
            int nextLevel = Math.max(0, Math.min(LIGHT_STEP_LEVELS - 1, currentLevel + clampedDelta));
            currentLightId = (nextLevel > currentLevel)
                    ? (LIGHT_ID_STEP_UP_BASE + nextLevel)
                    : (LIGHT_ID_STEP_DOWN_BASE + nextLevel);
            currentLevel = nextLevel;
            lastStepMs = nowMs;
            return currentLightId;
        }
    }

    /** Builds a standard 44-byte RIFF/WAVE PCM header for the loopback silent visualizer carrier. */
    public static byte[] buildSilentWavHeader(int sampleRate, int channels, int bitsPerSample, int dataBytes) {
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        int chunkSize = 36 + dataBytes;
        byte[] h = new byte[44];
        h[0] = 'R'; h[1] = 'I'; h[2] = 'F'; h[3] = 'F';
        putLe32(h, 4, chunkSize);
        h[8] = 'W'; h[9] = 'A'; h[10] = 'V'; h[11] = 'E';
        h[12] = 'f'; h[13] = 'm'; h[14] = 't'; h[15] = ' ';
        putLe32(h, 16, 16); // PCM fmt chunk size
        putLe16(h, 20, 1);  // AudioFormat = 1 (PCM)
        putLe16(h, 22, channels);
        putLe32(h, 24, sampleRate);
        putLe32(h, 28, byteRate);
        putLe16(h, 32, blockAlign);
        putLe16(h, 34, bitsPerSample);
        h[36] = 'd'; h[37] = 'a'; h[38] = 't'; h[39] = 'a';
        putLe32(h, 40, dataBytes);
        return h;
    }

    private static void putLe16(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
    }

    private static void putLe32(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    /** Builds the exact Gson PlayRequestInfo JSON expected by stock EchoService CMD_PLAY_LIST_INDEX (15). */
    public static String buildVisualizerPlayRequestJson(String url) {
        String safeUrl = url != null ? url.replace("\\", "\\\\").replace("\"", "\\\"") : "";
        return "{\"index\":0,\"itemList\":[{\"itemId\":\"hm_vis\",\"title\":\"Home Mate\",\"itemType\":0,\"url\":\""
                + safeUrl + "\"}]}";
    }

    /**
     * Parses a single HTTP {@code Range: bytes=...} header against {@code totalBytes}.
     * Returns {@code long[]{start, end}} (inclusive) for a valid satisfiable range, or
     * {@code null} when unsatisfiable (caller should respond {@code 416 Range Not Satisfiable}).
     */
    public static long[] parseHttpByteRange(String rangeHeaderLine, long totalBytes) {
        if (rangeHeaderLine == null || totalBytes <= 0L) {
            return null;
        }
        String lower = rangeHeaderLine.trim().toLowerCase(Locale.US);
        String prefix = "range: bytes=";
        if (!lower.startsWith(prefix)) {
            return null;
        }
        String spec = lower.substring(prefix.length()).trim();
        int comma = spec.indexOf(',');
        if (comma >= 0) {
            spec = spec.substring(0, comma).trim();
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String a = spec.substring(0, dash).trim();
        String b = spec.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (a.isEmpty()) {
                if (b.isEmpty()) {
                    return null;
                }
                long suffixLen = Long.parseLong(b);
                if (suffixLen <= 0L) {
                    return null;
                }
                start = Math.max(0L, totalBytes - suffixLen);
                end = totalBytes - 1L;
            } else {
                start = Long.parseLong(a);
                if (start < 0L || start >= totalBytes) {
                    return null;
                }
                if (b.isEmpty()) {
                    end = totalBytes - 1L;
                } else {
                    end = Math.min(totalBytes - 1L, Long.parseLong(b));
                }
            }
            if (start > end) {
                return null;
            }
            return new long[]{start, end};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** Stateful asymmetric-EMA & continuous HSB audio-reactive ambient light engine (sysfs fast path). */
    public static final class AudioReactiveState {
        private static final float CHROMA_STEP = 0.001f;
        private static final float ATTACK_ALPHA = 0.35f;
        private static final float RELEASE_ALPHA = 0.10f;
        private float hue = 0.0f;
        private float envelope = 0.0f;

        public void reset() {
            envelope = 0.0f;
        }

        /**
         * Advances hue smoothly & computes 24-bit RGB (0xRRGGBB) from live playback energy in dBFS.
         * Uses asymmetric fast-attack / slow-release EMA smoothing + perceptual gamma curve so
         * brightness breathes naturally with beats while hue drifts continuously without jumps.
         */
        public int stepRgb(double rmsDbfs, double bassDbfs, int lumaGain, int chromaGain) {
            double blendedDbfs = 0.40 * rmsDbfs + 0.60 * bassDbfs;
            float norm = (float) ((blendedDbfs + 50.0) / 40.0);
            if (norm < 0.0f) {
                norm = 0.0f;
            } else if (norm > 1.0f) {
                norm = 1.0f;
            }
            float alpha = (norm > envelope) ? ATTACK_ALPHA : RELEASE_ALPHA;
            envelope = envelope + alpha * (norm - envelope);

            int clampedLuma = Math.max(0, Math.min(100, lumaGain));
            int clampedChroma = Math.max(1, Math.min(100, chromaGain));

            // Smooth, steady hue drift (no abrupt beat jumps)
            hue = (hue + clampedChroma * CHROMA_STEP * 1.4f) % 1.0f;
            if (hue < 0.0f) {
                hue += 1.0f;
            }

            float curved = (float) Math.pow(envelope, 1.35);
            float brightness = (0.08f + 0.92f * curved) * (clampedLuma / 100.0f);
            if (brightness < 0.0f) {
                brightness = 0.0f;
            } else if (brightness > 1.0f) {
                brightness = 1.0f;
            }
            return hsbToRgb24(hue, 0.92f, brightness);
        }
    }

    private R1LightingMath() {
    }

    public static ButtonAction mapTopButtonEvent(int keyArg1) {
        switch (keyArg1) {
            case KEY_SINGLE_CLICK:
                return ButtonAction.INTERRUPT_OR_WAKE;
            case KEY_DOUBLE_CLICK:
                return ButtonAction.TOGGLE_AMBIENT_LIGHT;
            case KEY_TRIPLE_CLICK:
                return ButtonAction.TOGGLE_EXTERNAL_MEDIA;
            case KEY_LONG_CLICK:
                return ButtonAction.TOGGLE_MIC_MUTE;
            default:
                return ButtonAction.NONE;
        }
    }

    /**
     * Pure-Java HSB -> 24-bit RGB (0xRRGGBB), identical to Android's Color.HSBtoColor
     * without requiring android.graphics.Color during JVM unit tests.
     */
    public static int hsbToRgb24(float hue, float saturation, float brightness) {
        float h = hue - (float) Math.floor(hue);
        float s = Math.max(0.0f, Math.min(1.0f, saturation));
        float v = Math.max(0.0f, Math.min(1.0f, brightness));
        if (s <= 0.0001f) {
            int g = Math.round(v * 255.0f);
            return ((g & 0xFF) << 16) | ((g & 0xFF) << 8) | (g & 0xFF);
        }
        float sector = h * 6.0f;
        int i = (int) Math.floor(sector);
        float f = sector - i;
        float p = v * (1.0f - s);
        float q = v * (1.0f - s * f);
        float t = v * (1.0f - s * (1.0f - f));
        float r;
        float g;
        float b;
        switch (i % 6) {
            case 0:
                r = v; g = t; b = p;
                break;
            case 1:
                r = q; g = v; b = p;
                break;
            case 2:
                r = p; g = v; b = t;
                break;
            case 3:
                r = p; g = q; b = v;
                break;
            case 4:
                r = t; g = p; b = v;
                break;
            default:
                r = v; g = p; b = q;
                break;
        }
        int ri = Math.max(0, Math.min(255, Math.round(r * 255.0f)));
        int gi = Math.max(0, Math.min(255, Math.round(g * 255.0f)));
        int bi = Math.max(0, Math.min(255, Math.round(b * 255.0f)));
        return (ri << 16) | (gi << 8) | bi;
    }

    public static String formatLedHexRgb(int rgb24) {
        return String.format(Locale.US, "%06x", rgb24 & 0xFFFFFF);
    }

    public static int clampPercent(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * Pure-Java policy deciding whether {@code R1ExternalMediaController} should re-arm
     * stock EchoService's external receiver (BT/DLNA/AirPlay).
     *
     * Avoids periodic restart blips while the receiver is already active, and enforces a
     * cooldown so repeated stop notifications cannot spin in a tight loop.
     */
    public static boolean shouldRearmExternalReceiver(
            boolean standbyEnabled,
            boolean receiverActive,
            boolean bluetoothConnected,
            boolean externalPlayerPlaying,
            boolean pausedForVoiceTurn,
            long nowMs,
            long lastArmAttemptMs) {
        return shouldRearmExternalReceiver(
                standbyEnabled,
                receiverActive,
                bluetoothConnected,
                false,
                externalPlayerPlaying,
                pausedForVoiceTurn,
                nowMs,
                lastArmAttemptMs);
    }

    public static boolean shouldRearmExternalReceiver(
            boolean standbyEnabled,
            boolean receiverActive,
            boolean bluetoothConnected,
            boolean externalClientBusy,
            boolean externalPlayerPlaying,
            boolean pausedForVoiceTurn,
            long nowMs,
            long lastArmAttemptMs) {
        return shouldRearmExternalReceiver(
                standbyEnabled,
                receiverActive,
                bluetoothConnected,
                externalClientBusy,
                externalPlayerPlaying,
                pausedForVoiceTurn,
                lastArmAttemptMs > 0L,
                nowMs,
                lastArmAttemptMs);
    }

    public static boolean shouldRearmExternalReceiver(
            boolean standbyEnabled,
            boolean receiverActive,
            boolean bluetoothConnected,
            boolean externalClientBusy,
            boolean externalPlayerPlaying,
            boolean pausedForVoiceTurn,
            boolean hasArmAttempt,
            long nowMs,
            long lastArmAttemptMs) {
        if (!standbyEnabled || receiverActive || bluetoothConnected || externalClientBusy
                || externalPlayerPlaying || pausedForVoiceTurn) {
            return false;
        }
        if (hasArmAttempt && (nowMs - lastArmAttemptMs) >= 0L
                && (nowMs - lastArmAttemptMs) < EXTERNAL_REARM_COOLDOWN_MS) {
            return false;
        }
        return true;
    }

    /**
     * Tracks which stock R1 {@code DOMAIN_LIGHT} IDs were opened by our own process.
     *
     * Stock R1 {@code LightsEffectService} enforces per-PID light ownership and logs
     * {@code "can not close other process's lights"} if a process sends
     * {@link #LIGHT_ACTION_CLOSE} for a light ID it did not previously open.
     */
    public static final class LightOwnershipTracker {
        private final Set<Integer> ownedOpenIds = new HashSet<Integer>();

        /** Marks a light ID as opened by our process; returns true if an OPEN command should be sent. */
        public synchronized boolean markOpen(int lightId) {
            if (lightId <= 0) {
                return false;
            }
            return ownedOpenIds.add(Integer.valueOf(lightId));
        }

        /** Marks a light ID as closed; returns true ONLY if our process previously opened it. */
        public synchronized boolean markCloseIfOwned(int lightId) {
            if (lightId <= 0) {
                return false;
            }
            return ownedOpenIds.remove(Integer.valueOf(lightId));
        }

        public synchronized boolean isOwnedOpen(int lightId) {
            return ownedOpenIds.contains(Integer.valueOf(lightId));
        }

        public synchronized int[] snapshotOwnedOpenIds() {
            int[] out = new int[ownedOpenIds.size()];
            int i = 0;
            for (Integer id : ownedOpenIds) {
                out[i++] = id.intValue();
            }
            return out;
        }
    }

    /**
     * Pure-Java external BT/DLNA/AirPlay receiver state tracker for deterministic JVM testing.
     *
     * Keeps Bluetooth A2DP Sink playback state decoupled from DLNA/AirPlay EchoService music state
     * so pausing or disconnecting Bluetooth never leaves {@code externalPlayerPlaying} stuck true
     * (which would otherwise block standby re-arm, misreport "DLNA / AirPlay Playing", or cause
     * post-voice-turn resume of user-paused Bluetooth audio).
     */
    public static final class ExternalMediaState {
        public boolean standbyEnabled = false;
        public boolean discoveryActive = false;
        public boolean receiverActive = false;
        public boolean bluetoothConnected = false;
        public boolean bluetoothPlaying = false;
        public String connectedBtDeviceName = "";
        /** True while EchoService EasyPlayer is in STATUS_BUSY for any external player (BT/DLNA/AirPlay). */
        public boolean externalClientBusy = false;
        public boolean externalPlayerPlaying = false;
        public boolean pausedForVoiceTurn = false;
        public boolean hasArmAttempt = false;
        public long lastArmAttemptMs = 0L;

        public synchronized void markArmAttempt(long nowMs) {
            hasArmAttempt = true;
            lastArmAttemptMs = nowMs;
        }

        public synchronized void clearArmAttempt() {
            hasArmAttempt = false;
            lastArmAttemptMs = 0L;
        }

        public synchronized void onBluetoothConnected(String deviceName) {
            bluetoothConnected = true;
            externalClientBusy = true;
            connectedBtDeviceName = deviceName != null ? deviceName : "";
            discoveryActive = false;
            receiverActive = true;
        }

        public synchronized void onBluetoothDisconnected() {
            bluetoothConnected = false;
            bluetoothPlaying = false;
            externalClientBusy = false;
            externalPlayerPlaying = false;
            connectedBtDeviceName = "";
            receiverActive = false;
        }

        /** Clears all external standby, discovery, and active BT/DLNA/AirPlay session flags on explicit stop. */
        public synchronized void onExternalStopped() {
            standbyEnabled = false;
            discoveryActive = false;
            receiverActive = false;
            bluetoothConnected = false;
            bluetoothPlaying = false;
            connectedBtDeviceName = "";
            externalClientBusy = false;
            externalPlayerPlaying = false;
            pausedForVoiceTurn = false;
        }

        public synchronized void onBluetoothPlayingChanged(boolean playing) {
            bluetoothPlaying = playing;
            if (playing) {
                receiverActive = true;
            } else if (bluetoothConnected) {
                // Stock EchoService may emit DEVICE_STATUS_MUSIC_STATE=true during A2DP playback
                // without clearing it immediately on A2DP pause; clear it so voice turns do not
                // unpause user-paused Bluetooth audio.
                externalPlayerPlaying = false;
            }
        }

        /**
         * Tracks EchoService EasyPlayer enterBusy/exitBusy (DOMAIN_LIGHT 255 OPEN/CLOSE) for
         * external BT/DLNA/AirPlay sessions, protecting AirPlay & DLNA during preparing and pause
         * windows (when EchoService intentionally sets BT SCAN_MODE_NONE) and guaranteeing clean
         * standby re-arm once the external client disconnects.
         */
        public synchronized void onEchoExternalClientBusyChanged(boolean busy) {
            externalClientBusy = busy;
            if (busy) {
                discoveryActive = false;
                receiverActive = true;
            } else {
                externalPlayerPlaying = false;
                if (!bluetoothConnected) {
                    receiverActive = false;
                }
            }
        }

        public synchronized void onEchoMusicStateChanged(boolean playing) {
            externalPlayerPlaying = playing;
            if (playing) {
                externalClientBusy = true;
                receiverActive = true;
            }
        }

        public synchronized void onEchoExternalWaitChanged(boolean active) {
            receiverActive = active;
            discoveryActive = active;
            // EasyPlayer emits DEVICE_STATUS_EXTERNAL_WAIT_STATE=false exclusively on transition
            // to STATUS_IDLE (both 90s timeout and external BT/DLNA/AirPlay stop), so clear stale
            // external playback/busy flags to guarantee standby re-arm.
            externalClientBusy = false;
            externalPlayerPlaying = false;
        }

        public synchronized boolean isExternalModeActive() {
            return discoveryActive || bluetoothConnected || externalClientBusy || externalPlayerPlaying || standbyEnabled;
        }

        public synchronized boolean isExternalPlaybackActive() {
            return bluetoothPlaying || externalPlayerPlaying;
        }

        public synchronized boolean canScheduleStandbyRearm() {
            return standbyEnabled && !receiverActive && !bluetoothConnected && !externalClientBusy
                    && !externalPlayerPlaying && !pausedForVoiceTurn;
        }

        public synchronized boolean shouldRearmNow(long nowMs) {
            return shouldRearmExternalReceiver(
                    standbyEnabled,
                    receiverActive,
                    bluetoothConnected,
                    externalClientBusy,
                    externalPlayerPlaying,
                    pausedForVoiceTurn,
                    hasArmAttempt || lastArmAttemptMs > 0L,
                    nowMs,
                    lastArmAttemptMs);
        }

        public synchronized String formatStatusSummary(String localBtName) {
            if (bluetoothConnected) {
                String dev = connectedBtDeviceName.isEmpty() ? "Bluetooth" : connectedBtDeviceName;
                return bluetoothPlaying ? ("BT Playing: " + dev) : ("BT Connected: " + dev);
            }
            if (externalPlayerPlaying) {
                return "DLNA / AirPlay Playing";
            }
            if (externalClientBusy) {
                return "DLNA / AirPlay Connected";
            }
            if (discoveryActive || standbyEnabled) {
                String suffix = (localBtName != null && !localBtName.isEmpty()) ? (" (" + localBtName + ")") : "";
                return "BT / DLNA / AirPlay Ready" + suffix;
            }
            return "Off";
        }
    }
}
