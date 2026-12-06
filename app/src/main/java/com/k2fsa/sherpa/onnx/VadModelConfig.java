// SPDX-License-Identifier: AGPL-3.0-only

package com.k2fsa.sherpa.onnx;

/**
 * Pure-Java mirror of the top-level VAD model config read by the native
 * {@code Java_com_k2fsa_sherpa_onnx_Vad_newFromFile} entry point.
 *
 * <p>JNI contract: the native code looks up {@code sileroVadModelConfig}, {@code tenVadModelConfig},
 * {@code sampleRate}, {@code numThreads}, {@code provider} and {@code debug} by field name.
 * Both nested configs must be non-null objects, because the native reader dereferences them
 * without a null check.
 */
public final class VadModelConfig {
    private final SileroVadModelConfig sileroVadModelConfig;
    private final TenVadModelConfig tenVadModelConfig;
    private final int sampleRate;
    private final int numThreads;
    private final String provider;
    private final boolean debug;

    public VadModelConfig(
            SileroVadModelConfig sileroVadModelConfig,
            TenVadModelConfig tenVadModelConfig,
            int sampleRate,
            int numThreads,
            String provider,
            boolean debug) {
        this.sileroVadModelConfig = sileroVadModelConfig != null
                ? sileroVadModelConfig
                : new SileroVadModelConfig("", 0.5f, 0.5f, 0.25f, 512, 30.0f);
        this.tenVadModelConfig = tenVadModelConfig != null ? tenVadModelConfig : new TenVadModelConfig();
        this.sampleRate = sampleRate;
        this.numThreads = Math.max(1, numThreads);
        this.provider = provider != null ? provider : "cpu";
        this.debug = debug;
    }

    public SileroVadModelConfig getSileroVadModelConfig() { return sileroVadModelConfig; }
    public TenVadModelConfig getTenVadModelConfig() { return tenVadModelConfig; }
    public int getSampleRate() { return sampleRate; }
    public int getNumThreads() { return numThreads; }
    public String getProvider() { return provider; }
    public boolean getDebug() { return debug; }
}
