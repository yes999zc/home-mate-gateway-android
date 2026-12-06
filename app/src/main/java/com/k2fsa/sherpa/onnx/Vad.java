// SPDX-License-Identifier: AGPL-3.0-only

package com.k2fsa.sherpa.onnx;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java thread-safe JNI binding for the Silero voice activity detector exported by
 * {@code libsherpa-onnx-jni.so}.
 *
 * <p>Same shape as the existing {@link KeywordSpotter} stub: the natives take the native pointer
 * as an explicit {@code jlong}, so no field of this object is read by the native side, and
 * {@code AtomicLong.getAndSet(0L)} guarantees at-most-once native destruction.
 *
 * <p>Concurrency (P1-3): every JNI instance call runs inside {@code synchronized (nativeLock)}
 * with the handle re-checked under the lock. The previous read-{@code ptr}-then-JNI sequence
 * left a use-after-free window on 32-bit devices (thread A reads a valid {@code ptr}, thread B
 * runs {@code release()} -> {@code delete(p)}, thread A calls JNI on the freed pointer); the
 * lock closes it: once a caller observes a non-zero handle under the lock, no other thread can
 * reach {@code release()} until the call returns. The {@code AtomicLong} delete-once semantics
 * are kept on top of the lock.
 *
 * <p>Every native declared here must exist as a {@code Java_com_k2fsa_sherpa_onnx_Vad_<name>}
 * symbol in the packaged {@code .so} for both ABIs; {@code tools/build_apk.sh} refuses to package
 * an APK whose library lacks one of them. {@code newFromAsset} (no asset path is used) and
 * {@code front} (would require a {@code SpeechSegment} class) are deliberately not declared:
 * JNI resolves native methods lazily, so leaving them undeclared costs nothing.
 */
public final class Vad {
    private static volatile boolean nativeLoaded = false;
    private static volatile String loadError = null;

    static {
        try {
            System.loadLibrary("sherpa-onnx-jni");
            nativeLoaded = true;
        } catch (Throwable t) {
            nativeLoaded = false;
            loadError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    public static boolean isNativeAvailable() {
        return nativeLoaded;
    }

    public static String getLoadError() {
        return loadError;
    }

    private final VadModelConfig config;
    private final AtomicLong ptr = new AtomicLong(0L);
    /** Serializes every JNI call against {@link #release()} (prevents the read-p-then-JNI UAF). */
    private final Object nativeLock = new Object();

    public Vad(VadModelConfig config) {
        this.config = config;
        if (!nativeLoaded) {
            throw new IllegalStateException("libsherpa-onnx-jni.so not loaded: " + loadError);
        }
        long handle = newFromFile(config);
        if (handle == 0L) {
            throw new IllegalStateException("Sherpa-ONNX Vad newFromFile returned null pointer");
        }
        this.ptr.set(handle);
    }

    public VadModelConfig getConfig() {
        return config;
    }

    /**
     * Feeds PCM samples in [-1, 1] and returns the detector's speech verdict for the waveform
     * accepted so far, which is the verdict for the newest complete model window.
     */
    public boolean acceptWaveform(float[] samples) {
        synchronized (nativeLock) {
            long p = ptr.get();
            if (p == 0L || samples == null || samples.length == 0) {
                return false;
            }
            acceptWaveform(p, samples);
            return isSpeechDetected(p);
        }
    }

    public boolean isSpeechDetected() {
        synchronized (nativeLock) {
            long p = ptr.get();
            return p != 0L && isSpeechDetected(p);
        }
    }

    public boolean empty() {
        synchronized (nativeLock) {
            long p = ptr.get();
            return p == 0L || empty(p);
        }
    }

    public void pop() {
        synchronized (nativeLock) {
            long p = ptr.get();
            if (p != 0L) {
                pop(p);
            }
        }
    }

    public void clear() {
        synchronized (nativeLock) {
            long p = ptr.get();
            if (p != 0L) {
                clear(p);
            }
        }
    }

    public void reset() {
        synchronized (nativeLock) {
            long p = ptr.get();
            if (p != 0L) {
                reset(p);
            }
        }
    }

    public void flush() {
        synchronized (nativeLock) {
            long p = ptr.get();
            if (p != 0L) {
                flush(p);
            }
        }
    }

    public void release() {
        synchronized (nativeLock) {
            long p = ptr.getAndSet(0L);
            if (p != 0L) {
                delete(p);
            }
        }
    }

    @Override
    protected void finalize() throws Throwable {
        release();
        super.finalize();
    }

    private native void delete(long ptr);
    private native long newFromFile(VadModelConfig config);
    private native void acceptWaveform(long ptr, float[] samples);
    private native boolean isSpeechDetected(long ptr);
    private native boolean empty(long ptr);
    private native void pop(long ptr);
    private native void clear(long ptr);
    private native void reset(long ptr);
    private native void flush(long ptr);
}
