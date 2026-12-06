// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.device.r1;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Phicomm R1 Dot2-Aligned Semantic RGB Voice LED & Colorful Beat-Reactive Music Ambient Controller.
 *
 * Drives Phicomm R1's 3 independent hardware LED channels via {@link R1MsgCenterBus}
 * ({@code LightsEffectService} / {@code /system/etc/lights_effects.conf}) with zero root:
 * - Channel 0 ({@code multi_leds0}): 15-LED full-RGB waist ambient ring (vivid semantic colors
 *   matching Echo Dot 2's palette + beat-reactive colorful music ambient show!)
 * - Channel 1 ({@code multi_leds1}): 24-LED white top ring (wake flash + active hearing halo)
 * - Channel 2 ({@code gpio}): 4-LED red mute ring
 * - Optional direct sysfs RGB fast path ({@code /sys/class/leds/multi_leds0/led_color}) probed
 *   once at runtime for rooted R1 units.
 */
public final class R1LightController {

    private static final String TAG = "HomeMateR1Light";
    private static final String SYSFS_TOP_RING = "/sys/class/leds/multi_leds0/led_color";
    private static final String SYSFS_BOTTOM_RING = "/sys/class/leds/multi_leds1/led_color";

    public interface VisualizerCarrierListener {
        void onVisualizerCarrierActiveChanged(boolean active);
    }

    private static final long VISUALIZER_CONFIRM_GRACE_MS = 1_500L;

    private final R1MsgCenterBus bus;
    private final R1StockVisualizerBridge visualizerBridge;
    private final R1LightingMath.AudioReactiveState reactiveState = new R1LightingMath.AudioReactiveState();
    private final R1LightingMath.MusicLightSequencer musicSequencer = new R1LightingMath.MusicLightSequencer();
    private final R1LightingMath.LightOwnershipTracker lightOwnership = new R1LightingMath.LightOwnershipTracker();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Object stateLock = new Object();

    private volatile VisualizerCarrierListener carrierListener;
    private volatile boolean sysfsWritable = false;
    private volatile boolean ambientLightEnabled = true;
    private volatile boolean audioReactiveEnabled = true;
    private volatile int lumaGain = R1LightingMath.DEFAULT_LUMA_GAIN;
    private volatile int chromaGain = R1LightingMath.DEFAULT_CHROMA_GAIN;
    private volatile int ambientColorRgb = R1LightingMath.DEFAULT_AMBIENT_COLOR_RGB;

    private String lastAssistantState = "idle";
    private volatile boolean lastMuted = false;
    private volatile boolean lastConnected = true;
    private volatile boolean bluetoothSinkActive = false;
    private volatile boolean musicReactiveAllowed = false;
    private volatile boolean stockVisDeferredForBt = false;

    private volatile int activeCh0LightId = 0;
    private volatile int activeCh1LightId = 0;
    private volatile int activeCh2LightId = 0;

    private boolean hasReactiveFrame = false;
    private long lastReactiveFrameMonoMs = 0L;
    private int lastSysfsColor = -1;

    private final Runnable reassertCh0Task = new Runnable() {
        @Override
        public void run() {
            reassertActiveChannel0LightNow();
        }
    };

    public R1LightController(R1MsgCenterBus bus) {
        this.bus = bus;
        this.visualizerBridge = new R1StockVisualizerBridge(bus);
    }

    public void setVisualizerCarrierListener(VisualizerCarrierListener listener) {
        this.carrierListener = listener;
    }

    public void attach(boolean ambientEnabled, boolean audioReactive, int luma, int chroma, int colorRgb) {
        attach(ambientEnabled, audioReactive, luma, chroma, colorRgb, false);
    }

    public void attach(
            boolean ambientEnabled,
            boolean audioReactive,
            int luma,
            int chroma,
            int colorRgb,
            boolean btSinkActive) {
        synchronized (stateLock) {
            this.ambientLightEnabled = ambientEnabled;
            this.audioReactiveEnabled = audioReactive;
            this.lumaGain = R1LightingMath.clampPercent(luma, 0, 100);
            this.chromaGain = R1LightingMath.clampPercent(chroma, 1, 100);
            this.ambientColorRgb = colorRgb & 0xFFFFFF;
            this.bluetoothSinkActive = btSinkActive;
            this.sysfsWritable = probeSysfsWritable();
        }
        bus.registerReceiver(R1LightingMath.DOMAIN_LIGHT, new R1MsgCenterBus.MsgListener() {
            @Override
            public void onMessage(int what, int arg1, int arg2, Object unwrappedPayload) {
                if (arg1 == R1LightingMath.LIGHT_ID_PLAYING_MUSIC_EFFECT) {
                    boolean opened = (arg2 == R1LightingMath.LIGHT_ACTION_OPEN);
                    visualizerBridge.onStockVisualizerLightState(opened);
                    if (opened && visualizerBridge.isCarrierActive()) {
                        // Release any priority-3 fallback light (300..315 / 400..415) so
                        // priority-0 EchoService light 519 cleanly owns Channel 0.
                        synchronized (stateLock) {
                            switchChannel0Locked(0);
                        }
                    }
                }
            }
        });
        Log.i(TAG, "R1LightController attached (msgcenter=" + bus.isAvailable()
                + ", sysfsWritable=" + sysfsWritable
                + ", ambient=" + ambientLightEnabled
                + ", audioReactive=" + audioReactiveEnabled
                + ", btSinkActive=" + bluetoothSinkActive + ")");
        syncStockVisualizerPreferences();
        applyCurrentStatePlan(true);
    }

    public boolean isSysfsWritable() {
        return sysfsWritable;
    }

    public boolean isAmbientLightEnabled() {
        return ambientLightEnabled;
    }

    public boolean isAudioReactiveEnabled() {
        return audioReactiveEnabled;
    }

    public int getLumaGain() {
        return lumaGain;
    }

    public int getChromaGain() {
        return chromaGain;
    }

    public int getAmbientColorRgb() {
        return ambientColorRgb;
    }

    public int getActiveChannel0LightId() {
        return activeCh0LightId;
    }

    public void setAmbientLightEnabled(boolean enabled) {
        synchronized (stateLock) {
            this.ambientLightEnabled = enabled;
            if (!enabled) {
                reactiveState.reset();
                musicSequencer.reset();
            }
        }
        bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_ONOFF,
                enabled ? 1 : 0);
        if (!enabled) {
            writeSysfsRgbIfWritable(0x000000);
        }
        applyCurrentStatePlan(true);
    }

    public void setAudioReactiveEnabled(boolean enabled) {
        synchronized (stateLock) {
            this.audioReactiveEnabled = enabled;
            if (!enabled) {
                reactiveState.reset();
                musicSequencer.reset();
            }
        }
        applyCurrentStatePlan(true);
    }

    public void syncAssistantLedState(String assistantState, boolean muted, boolean connected) {
        String norm = assistantState != null ? assistantState.trim().toLowerCase() : "idle";
        synchronized (stateLock) {
            if (norm.equals(lastAssistantState) && muted == lastMuted && connected == lastConnected) {
                return;
            }
            boolean enteringMusic = ("music".equals(norm) || "playing".equals(norm))
                    && !("music".equals(lastAssistantState) || "playing".equals(lastAssistantState));
            lastAssistantState = norm;
            lastMuted = muted;
            lastConnected = connected;
            if (enteringMusic) {
                stockVisDeferredForBt = false;
                musicSequencer.reset();
                reactiveState.reset();
            }
        }
        applyCurrentStatePlan(false);
    }

    /**
     * Stops the stock {@code NetPlayer4} silent visualizer carrier BEFORE starting
     * {@code EchoService} external BT/DLNA/AirPlay standby so {@code PLAYER_CMD_STOP}
     * never races with {@code EXTERNAL_CMD_START_WAIT}, and defers restarting the carrier
     * for the rest of the current music session so Bluetooth stays discoverable.
     */
    public void prepareForBluetoothSinkEnable() {
        synchronized (stateLock) {
            if ("music".equals(lastAssistantState) || "playing".equals(lastAssistantState)) {
                stockVisDeferredForBt = true;
            }
        }
        if (visualizerBridge.isCarrierActive()) {
            stopStockVisualizerCarrier();
        }
    }

    /**
     * Couples Bluetooth sink state with idle ambient lighting:
     * - Turning Bluetooth OFF immediately extinguishes any Bluetooth indicator light on Channel 0
     *   (forcing {@code 504} dark when idle, plus a 400ms settle re-assertion so EchoService teardown
     *   never leaves cyan breathing {@code 204} or solid {@code 255} lingering).
     * - Turning Bluetooth ON while idle releases Channel 0 so EchoService's native cyan indicator
     *   displays cleanly.
     */
    public void onBluetoothSinkStateChanged(boolean enabled, boolean connected) {
        boolean nextActive = enabled || connected;
        boolean turnedOff;
        boolean isIdleNow;
        synchronized (stateLock) {
            turnedOff = !nextActive && bluetoothSinkActive;
            bluetoothSinkActive = nextActive;
            if (!nextActive) {
                stockVisDeferredForBt = false;
            }
            isIdleNow = "idle".equals(lastAssistantState) && lastConnected && !lastMuted;
        }
        applyCurrentStatePlan(turnedOff && isIdleNow);
        if (!nextActive && isIdleNow) {
            handler.removeCallbacks(reassertCh0Task);
            handler.postDelayed(reassertCh0Task, 400L);
        }
    }

    /**
     * Feeds real-time Home Mate audio energy (~35 Hz) into the R1 ambient ring.
     * - On rooted units ({@code sysfsWritable}): drives smooth EMA-filtered continuous HSB RGB.
     * - On unrooted stock firmware: delegates to {@link R1StockVisualizerBridge} (stock
     *   {@code EchoService} {@code PlayerVisualizer(0)}, continuous 24-bit HSB + FFT brightness).
     * - Fallback if stock visualizer hasn't confirmed within {@value #VISUALIZER_CONFIRM_GRACE_MS}ms:
     *   drives smooth hardware-interpolated 16-level brightness ramp ({@code 300..315}/{@code 400..415}),
     *   never hard-cutting between clashing solid colors.
     */
    public void onLiveAudioEnergy(double rmsDbfs, double bassDbfs, boolean isMusic) {
        if (!isMusic || !ambientLightEnabled || !audioReactiveEnabled || !musicReactiveAllowed) {
            return;
        }
        long now = System.nanoTime() / 1_000_000L;
        if (hasReactiveFrame && (now - lastReactiveFrameMonoMs) < 45L) {
            return;
        }
        hasReactiveFrame = true;
        lastReactiveFrameMonoMs = now;

        if (sysfsWritable) {
            int rgb = reactiveState.stepRgb(rmsDbfs, bassDbfs, lumaGain, chromaGain);
            writeSysfsRgbIfWritable(rgb);
        } else {
            if (visualizerBridge.isCarrierActive()) {
                if (visualizerBridge.isVisualizerConfirmed()) {
                    // Stock EchoService PlayerVisualizer(0) owns Channel 0 with smooth 24-bit HSB.
                    return;
                }
                if (visualizerBridge.hasCarrierStart()
                        && (now - visualizerBridge.getCarrierStartMs()) < VISUALIZER_CONFIRM_GRACE_MS) {
                    // Allow EchoService NetPlayer4 a brief moment to open light 519 & Visualizer(0).
                    return;
                }
            }
            int desiredCh0 = musicSequencer.step(now, rmsDbfs, bassDbfs, chromaGain);
            synchronized (stateLock) {
                if (!musicReactiveAllowed || visualizerBridge.isVisualizerConfirmed()) {
                    return;
                }
                switchChannel0Locked(desiredCh0);
            }
        }
    }

    public void onPlaybackStopped() {
        stopStockVisualizerCarrier();
        synchronized (stateLock) {
            stockVisDeferredForBt = false;
            reactiveState.reset();
            musicSequencer.reset();
            if ("music".equals(lastAssistantState) || "playing".equals(lastAssistantState)) {
                lastAssistantState = "idle";
            }
        }
        applyCurrentStatePlan(false);
    }

    /**
     * Called when stock EchoService arms external BT/DLNA/AirPlay standby (which briefly
     * opens Channel-0 light 204 owned by EchoService). Re-asserts Home Mate's active
     * Channel-0 voice/music/dark light when Home Mate owns Channel 0, while letting
     * EchoService's cyan BT indicator stay visible during Bluetooth-enabled idle.
     */
    public void scheduleReassertAfterExternalStandby() {
        handler.removeCallbacks(reassertCh0Task);
        handler.postDelayed(reassertCh0Task, 350L);
    }

    private void reassertActiveChannel0LightNow() {
        synchronized (stateLock) {
            if (visualizerBridge.isVisualizerConfirmed()) {
                return;
            }
            int current = activeCh0LightId;
            if (current <= 0) {
                return;
            }
            // Close our pending copy (if preempted by EchoService 204) before re-opening so
            // LightsEffectService.mPendingLights stays duplicate-free.
            closeOwnedLight(current);
            openOwnedLight(current);
            Log.d(TAG, "Re-asserted Channel-0 light " + current + " over EchoService standby");
        }
    }

    public void detach() {
        handler.removeCallbacks(reassertCh0Task);
        visualizerBridge.shutdown();
        notifyCarrierActive(false);
        synchronized (stateLock) {
            musicReactiveAllowed = false;
            int[] owned = lightOwnership.snapshotOwnedOpenIds();
            for (int id : owned) {
                closeOwnedLight(id);
            }
            activeCh0LightId = 0;
            activeCh1LightId = 0;
            activeCh2LightId = 0;
        }
        writeSysfsRgbIfWritable(0x000000);
    }

    private void startStockVisualizerCarrierIfNeeded() {
        if (sysfsWritable || visualizerBridge.isCarrierActive()) {
            return;
        }
        // Release Home Mate's Ch0 light first so EchoService's 519 + LedLight.setColor owns multi_leds0.
        synchronized (stateLock) {
            switchChannel0Locked(0);
        }
        notifyCarrierActive(true);
        if (!visualizerBridge.startVisualizer(lumaGain, chromaGain)) {
            notifyCarrierActive(false);
        }
    }

    private void stopStockVisualizerCarrier() {
        if (visualizerBridge.isCarrierActive()) {
            visualizerBridge.stopVisualizer();
            notifyCarrierActive(false);
        }
    }

    private void notifyCarrierActive(boolean active) {
        VisualizerCarrierListener l = this.carrierListener;
        if (l != null) {
            l.onVisualizerCarrierActiveChanged(active);
        }
    }

    private void applyCurrentStatePlan(boolean forceReapplyCh0) {
        R1LightingMath.VoiceLedPlan plan;
        boolean sysfsIdleApply = false;
        boolean shouldStartStockVis = false;
        boolean shouldStopStockVis = false;
        synchronized (stateLock) {
            plan = R1LightingMath.resolveVoiceLedPlan(
                    lastAssistantState,
                    lastMuted,
                    lastConnected,
                    ambientLightEnabled,
                    bluetoothSinkActive);
            musicReactiveAllowed = plan.musicReactive && audioReactiveEnabled;

            if (musicReactiveAllowed && !sysfsWritable && !stockVisDeferredForBt) {
                shouldStartStockVis = true;
            } else if (visualizerBridge.isCarrierActive()) {
                shouldStopStockVis = true;
            }

            if (shouldStartStockVis) {
                // Release Ch0 to EchoService PlayerVisualizer(0) (fallback engages only if 519 doesn't open).
                switchChannel0Locked(0);
            } else {
                int desiredCh0 = plan.ch0LightId;
                if (forceReapplyCh0 && desiredCh0 > 0 && desiredCh0 == activeCh0LightId) {
                    closeOwnedLight(desiredCh0);
                    openOwnedLight(desiredCh0);
                } else {
                    switchChannel0Locked(desiredCh0);
                }
            }
            switchChannel1Locked(plan.ch1LightId);
            switchChannel2Locked(plan.ch2LightId);

            if (sysfsWritable && "idle".equals(lastAssistantState) && lastConnected && !lastMuted) {
                sysfsIdleApply = true;
            }
        }
        if (shouldStopStockVis) {
            stopStockVisualizerCarrier();
            // Re-assert our Ch0 light right after stopping EchoService 519 so transition is instant.
            synchronized (stateLock) {
                if (activeCh0LightId > 0) {
                    closeOwnedLight(activeCh0LightId);
                    openOwnedLight(activeCh0LightId);
                }
            }
        } else if (shouldStartStockVis) {
            startStockVisualizerCarrierIfNeeded();
        }
        if (sysfsIdleApply) {
            applyIdleAmbientIfEnabled();
        }
        Log.d(TAG, "LED state=" + lastAssistantState
                + " muted=" + lastMuted
                + " conn=" + lastConnected
                + " bt=" + bluetoothSinkActive
                + " -> ch0=" + activeCh0LightId
                + " ch1=" + activeCh1LightId
                + " ch2=" + activeCh2LightId
                + " reactive=" + musicReactiveAllowed
                + " stockVis=" + visualizerBridge.isCarrierActive());
    }

    private void switchChannel0Locked(int desiredId) {
        int prev = activeCh0LightId;
        if (prev == desiredId) {
            return;
        }
        // Open new light BEFORE closing previous owned light so LightsEffectService transitions
        // smoothly with zero black flicker and cleanly removes prev from mPendingLights.
        if (desiredId > 0) {
            openOwnedLight(desiredId);
        }
        if (prev > 0) {
            closeOwnedLight(prev);
        }
        activeCh0LightId = desiredId;
    }

    private void switchChannel1Locked(int desiredId) {
        int prev = activeCh1LightId;
        if (prev == desiredId) {
            return;
        }
        if (desiredId > 0) {
            openOwnedLight(desiredId);
        }
        if (prev > 0) {
            closeOwnedLight(prev);
        }
        activeCh1LightId = desiredId;
    }

    private void switchChannel2Locked(int desiredId) {
        int prev = activeCh2LightId;
        if (prev == desiredId) {
            return;
        }
        if (desiredId > 0) {
            openOwnedLight(desiredId);
        }
        if (prev > 0) {
            closeOwnedLight(prev);
        }
        activeCh2LightId = desiredId;
    }

    private void openOwnedLight(int lightId) {
        if (lightId <= 0) {
            return;
        }
        if (lightOwnership.markOpen(lightId)) {
            if (!bus.sendMessage(R1LightingMath.DOMAIN_LIGHT, lightId, R1LightingMath.LIGHT_ACTION_OPEN)) {
                lightOwnership.markCloseIfOwned(lightId);
            }
        }
    }

    private void closeOwnedLight(int lightId) {
        if (lightId <= 0) {
            return;
        }
        if (lightOwnership.markCloseIfOwned(lightId)) {
            bus.sendMessage(R1LightingMath.DOMAIN_LIGHT, lightId, R1LightingMath.LIGHT_ACTION_CLOSE);
        }
    }

    private void syncStockVisualizerPreferences() {
        bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_ONOFF,
                ambientLightEnabled ? 1 : 0);
        bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_LUMA,
                lumaGain);
        bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_CHROMA,
                chromaGain);
        bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_MODE,
                0); // SCALING_MODE_NORMALIZED
    }

    private void applyIdleAmbientIfEnabled() {
        if (!ambientLightEnabled) {
            return;
        }
        if (sysfsWritable) {
            int scaledRgb = scaleRgbByLuma(ambientColorRgb, lumaGain);
            writeSysfsRgbIfWritable(scaledRgb);
        }
    }

    private static int scaleRgbByLuma(int rgb24, int lumaPct) {
        float f = R1LightingMath.clampPercent(lumaPct, 0, 100) / 100.0f;
        int r = Math.round(((rgb24 >> 16) & 0xFF) * f);
        int g = Math.round(((rgb24 >> 8) & 0xFF) * f);
        int b = Math.round((rgb24 & 0xFF) * f);
        return (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }

    private static boolean probeSysfsWritable() {
        return tryWriteSysfsFile(SYSFS_BOTTOM_RING, null) || tryWriteSysfsFile(SYSFS_TOP_RING, null);
    }

    private void writeSysfsRgbIfWritable(int rgb24) {
        if (!sysfsWritable) {
            return;
        }
        int masked = rgb24 & 0xFFFFFF;
        if (masked == lastSysfsColor) {
            return;
        }
        String hex = R1LightingMath.formatLedHexRgb(masked);
        boolean okBottom = tryWriteSysfsFile(SYSFS_BOTTOM_RING, hex);
        boolean okTop = tryWriteSysfsFile(SYSFS_TOP_RING, hex);
        if (okBottom || okTop) {
            lastSysfsColor = masked;
        } else {
            // SELinux denied write — disable sysfs fast path and rely on msgcenter
            sysfsWritable = false;
        }
    }

    private static boolean tryWriteSysfsFile(String path, String payload) {
        File f = new File(path);
        if (!f.exists() || !f.canWrite()) {
            return false;
        }
        if (payload == null) {
            // Probe open-for-write (append mode avoids truncating or changing current LED state)
            try (FileOutputStream fos = new FileOutputStream(f, true)) {
                return fos.getFD().valid();
            } catch (Throwable ignored) {
                return false;
            }
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(payload.getBytes(StandardCharsets.US_ASCII));
            fos.flush();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
