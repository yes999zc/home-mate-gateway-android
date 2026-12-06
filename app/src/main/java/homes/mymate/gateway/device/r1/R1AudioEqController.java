// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.device.r1;

import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.util.Log;

/**
 * Phicomm R1 Audio & Hardware DSP Controller:
 * - Keeps stock R1 AK7755EN hardware Harman DSP sound effect enabled via {@link R1MsgCenterBus}
 *   ({@code DOMAIN_SYSTEM_CONTROL=16384, SYSTEM_CMD_SOUND_EFFECT=100})
 * - Defaults to {@link R1LightingMath.EqPreset#FLAT} (true software passthrough: releases Android
 *   software {@link Equalizer} and {@link BassBoost} so zero NXP software coloring sits in
 *   AudioFlinger's 48 kHz output chain), while keeping {@code harman_vocal}, {@code deep_bass},
 *   and {@code night_soft} available as opt-in presets.
 */
public final class R1AudioEqController {

    private static final String TAG = "HomeMateR1Eq";

    private final R1MsgCenterBus bus;
    private Equalizer equalizer;
    private BassBoost bassBoost;
    private volatile boolean stockSoundEffectEnabled = true;
    private volatile R1LightingMath.EqPreset activePreset = R1LightingMath.EqPreset.FLAT;
    private volatile boolean audioFxAttached = false;

    public R1AudioEqController(R1MsgCenterBus bus) {
        this.bus = bus;
    }

    public void attach(boolean stockSoundEffect, String presetId) {
        this.stockSoundEffectEnabled = stockSoundEffect;
        this.activePreset = R1LightingMath.EqPreset.fromId(presetId);

        setStockSoundEffectEnabled(stockSoundEffect);
        applyPreset(this.activePreset);
    }

    public boolean isStockSoundEffectEnabled() {
        return stockSoundEffectEnabled;
    }

    public R1LightingMath.EqPreset getActivePreset() {
        return activePreset;
    }

    public boolean isAudioFxAttached() {
        return audioFxAttached;
    }

    public void setStockSoundEffectEnabled(boolean enabled) {
        this.stockSoundEffectEnabled = enabled;
        boolean ok = bus.sendMessage(
                R1LightingMath.DOMAIN_SYSTEM_CONTROL,
                R1LightingMath.SYSTEM_CMD_SOUND_EFFECT,
                0,
                Integer.valueOf(enabled ? 1 : 0));
        Log.i(TAG, "Stock R1 AK7755 hardware DSP sound effect enabled=" + enabled + " (sent=" + ok + ")");
    }

    public void applyPreset(R1LightingMath.EqPreset preset) {
        if (preset == null) {
            return;
        }
        this.activePreset = preset;
        if (preset == R1LightingMath.EqPreset.FLAT) {
            // True Hi-Fi passthrough: detach and release Android software Equalizer/BassBoost
            // so AudioFlinger runs 0 software effect chains and feeds R1's AK7755 hardware DSP clean.
            releaseOutputMixAudioEffects();
            Log.i(TAG, "Applied R1 EQ preset=flat (software AudioEffect bypassed/released for Hi-Fi passthrough)");
            return;
        }
        if (!audioFxAttached) {
            attachOutputMixAudioEffects();
        }
        try {
            if (equalizer != null) {
                short numBands = equalizer.getNumberOfBands();
                short[] range = equalizer.getBandLevelRange();
                short minMb = (range != null && range.length >= 2) ? range[0] : (short) -1500;
                short maxMb = (range != null && range.length >= 2) ? range[1] : (short) 1500;
                for (short b = 0; b < numBands; b++) {
                    int idx = Math.min(preset.bandMillibels.length - 1, b);
                    short target = preset.bandMillibels[idx];
                    if (target < minMb) target = minMb;
                    if (target > maxMb) target = maxMb;
                    equalizer.setBandLevel(b, target);
                }
                equalizer.setEnabled(true);
            }
            if (bassBoost != null && bassBoost.getStrengthSupported()) {
                short s = (short) Math.max(0, Math.min(1000, preset.bassBoostStrength));
                bassBoost.setStrength(s);
                bassBoost.setEnabled(s > 0);
            }
            Log.i(TAG, "Applied R1 EQ preset=" + preset.id + " (audioFx=" + audioFxAttached + ")");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to apply R1 EQ preset " + preset.id + ": " + t.getMessage());
        }
    }

    public void detach() {
        releaseOutputMixAudioEffects();
    }

    private void releaseOutputMixAudioEffects() {
        audioFxAttached = false;
        if (equalizer != null) {
            try {
                equalizer.setEnabled(false);
            } catch (Throwable ignored) {
            }
            try {
                equalizer.release();
            } catch (Throwable ignored) {
            }
            equalizer = null;
        }
        if (bassBoost != null) {
            try {
                bassBoost.setEnabled(false);
            } catch (Throwable ignored) {
            }
            try {
                bassBoost.release();
            } catch (Throwable ignored) {
            }
            bassBoost = null;
        }
    }

    private void attachOutputMixAudioEffects() {
        if (audioFxAttached) {
            return;
        }
        try {
            // Session 0 attaches to the global Android output mix (works on Android 5.1 R1)
            equalizer = new Equalizer(0, 0);
            bassBoost = new BassBoost(0, 0);
            audioFxAttached = true;
            Log.i(TAG, "Attached global output-mix Equalizer (" + equalizer.getNumberOfBands()
                    + " bands) & BassBoost");
        } catch (Throwable t) {
            audioFxAttached = false;
            Log.w(TAG, "Global AudioEffect unavailable on this device: " + t.getMessage());
            releaseOutputMixAudioEffects();
        }
    }
}
