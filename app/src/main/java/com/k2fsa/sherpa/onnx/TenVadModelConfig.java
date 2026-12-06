// SPDX-License-Identifier: AGPL-3.0-only

package com.k2fsa.sherpa.onnx;

/**
 * Pure-Java mirror of the TenVAD model config fields read by the native VAD entry points.
 *
 * <p>The native code reads {@code VadModelConfig.tenVadModelConfig} unconditionally, so the
 * object must exist and carry the expected field names ({@code model}, {@code threshold},
 * {@code minSilenceDuration}, {@code minSpeechDuration}, {@code windowSize},
 * {@code maxSpeechDuration}). No TenVAD model is shipped: leave {@code model} empty so sherpa-onnx
 * selects the Silero branch.
 */
public final class TenVadModelConfig {
    private final String model;
    private final float threshold;
    private final float minSilenceDuration;
    private final float minSpeechDuration;
    private final int windowSize;
    private final float maxSpeechDuration;

    public TenVadModelConfig() {
        this("", 0.5f, 0.5f, 0.25f, 256, 30.0f);
    }

    public TenVadModelConfig(
            String model,
            float threshold,
            float minSilenceDuration,
            float minSpeechDuration,
            int windowSize,
            float maxSpeechDuration) {
        this.model = model != null ? model : "";
        this.threshold = threshold;
        this.minSilenceDuration = minSilenceDuration;
        this.minSpeechDuration = minSpeechDuration;
        this.windowSize = windowSize;
        this.maxSpeechDuration = maxSpeechDuration;
    }

    public String getModel() { return model; }
    public float getThreshold() { return threshold; }
    public float getMinSilenceDuration() { return minSilenceDuration; }
    public float getMinSpeechDuration() { return minSpeechDuration; }
    public int getWindowSize() { return windowSize; }
    public float getMaxSpeechDuration() { return maxSpeechDuration; }
}
