// SPDX-License-Identifier: AGPL-3.0-only

package com.k2fsa.sherpa.onnx;

/**
 * Pure-Java mirror of the fields the native {@code Java_com_k2fsa_sherpa_onnx_Vad_newFromFile}
 * entry point reads from a Silero VAD model config.
 *
 * <p>Field names and types are part of the JNI contract: {@code libsherpa-onnx-jni.so} looks them
 * up by name and signature ({@code model}, {@code threshold}, {@code minSilenceDuration},
 * {@code minSpeechDuration}, {@code windowSize}, {@code maxSpeechDuration}), so they must stay
 * exactly as declared here. Only the {@code silero_vad.onnx} model is shipped, so the other
 * vendor-specific options of the upstream Kotlin class are intentionally omitted.
 */
public final class SileroVadModelConfig {
    private final String model;
    private final float threshold;
    private final float minSilenceDuration;
    private final float minSpeechDuration;
    private final int windowSize;
    private final float maxSpeechDuration;

    public SileroVadModelConfig(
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
