// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.TenVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Gateway-side Silero VAD (Android issue {@code #40}, option A): one block-aligned
 * {@code vad_speech} decision per 80 ms uplink block.
 *
 * <p>The Android Core is built {@code --no-default-features}, so it has no Silero of its own and
 * takes the per-block loud/quiet decision from the gateway ({@code AudioChunk.vad_speech}).
 * Inference runs on the capture thread, on the same block Core receives, before the uplink gate,
 * so a block kept in the idle preroll ring carries its own decision when it is flushed later.
 * A "latest state" read at send time (the Linux sidecar design) would stamp every flushed preroll
 * block with the newest decision; here the decision describes the PCM in the same frame.
 *
 * <p>Configuration mirrors the LX06 sidecar ({@code kws/driver.c}): Silero v4 16 kHz, threshold
 * 0.5, {@code min_silence}/{@code min_speech} 0.001 s so sherpa's own segmentation stays
 * transparent and Core owns hysteresis, window 512, {@code max_speech} 30 s, one thread, input
 * gain x3.0 clamped to [-1, 1]; segments are drained every block and the ring flushed every 5 s.
 *
 * <p>CPU cost is bounded four ways (the R1 gateway already uses about 22% CPU and the
 * whole-device idle budget must stay above ~40%; the budget rule is documented in
 * {@code docs/phicomm-r1-guide.md}):
 * <ul>
 *   <li>one thread, at the model's native window, only while a session can consume it;</li>
 *   <li>{@link Mode} &mdash; {@code triggered} (the DEFAULT: inference only while the uplink is
 *       actually open after a KWS trigger or an active voice turn, so idle CPU is unchanged),
 *       {@code reduced} (every {@link #REDUCED_RATE_DIVISOR}-th block everywhere else), or
 *       {@code continuous} (every block; ONLY behind the explicit {@code gateway_vad_mode}
 *       switch, and only while the on-device measurement keeps whole-device idle CPU above
 *       ~40%). Skipped blocks carry no decision and Core falls back to energy for them;</li>
 *   <li>a watchdog on the capture thread: one call over 60 ms, or three consecutive calls over
 *       40 ms, drops that block's decision; after three trips inference is paused for 30 s;</li>
 *   <li>{@link #benchmark(int, int)} measures real per-block cost on THIS device before the
 *       continuous switch is used (pre-verification B: a Java-side measure hook, no soak).</li>
 * </ul>
 */
public final class LocalVadEngine {

    public enum Mode {
        /** Every block. Explicit switch only; must be validated against the device CPU budget. */
        CONTINUOUS("continuous"),
        /** Every {@link #REDUCED_RATE_DIVISOR}-th block; halves the cost, keeps coarse decisions. */
        REDUCED("reduced"),
        /** DEFAULT: only while the uplink is open (after a KWS trigger / during a voice turn). */
        TRIGGERED("triggered");

        public final String id;

        Mode(String id) {
            this.id = id;
        }

        public static Mode fromId(String id, Mode fallback) {
            if (id != null) {
                String n = id.trim().toLowerCase(Locale.US);
                for (Mode m : values()) {
                    if (m.id.equals(n)) {
                        return m;
                    }
                }
            }
            return fallback;
        }
    }

    /** Default operating mode: budget-safe; the device probe may promote it explicitly. */
    public static final Mode DEFAULT_MODE = Mode.TRIGGERED;
    /** {@link Mode#REDUCED} runs every Nth block (2 = ~every 160 ms, half the cost). */
    public static final int REDUCED_RATE_DIVISOR = 2;

    public static final String MODEL_FILE = "silero_vad.onnx";
    /** Pinned in Core ({@code hm-release manifest.rs::SILERO_VAD_SHA256}); a different file is refused. */
    public static final String MODEL_SHA256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6";
    public static final String MODEL_LICENSE = "MIT";

    public static final int SAMPLE_RATE = 16000;
    public static final int NATIVE_WINDOW_SAMPLES = 512;
    public static final float THRESHOLD = 0.5f;
    public static final float MIN_SILENCE_SECONDS = 0.001f;
    public static final float MIN_SPEECH_SECONDS = 0.001f;
    public static final float MAX_SPEECH_SECONDS = 30.0f;
    public static final float INPUT_GAIN = 3.0f;

    public static final long WATCHDOG_SINGLE_CALL_MS = 60L;
    public static final long WATCHDOG_CONSECUTIVE_CALL_MS = 40L;
    public static final int WATCHDOG_TRIPS_TO_PAUSE = 3;
    public static final long WATCHDOG_PAUSE_MS = 30_000L;
    /** A gap longer than this between blocks (mute, capture re-init, mode gating) resets the model. */
    public static final long GAP_RESET_MS = 400L;
    private static final long FLUSH_INTERVAL_SAMPLES = 5L * SAMPLE_RATE;

    /** The model behind the decision logic; the native one is swapped for a fake in tests. */
    public interface Scorer {
        /** Feeds {@code count} samples and returns the speech verdict for the newest window. */
        boolean accept(float[] samples, int count);

        boolean empty();

        void pop();

        void flush();

        void reset();

        void release();
    }

    /** Creates the scorer once the model file is verified. */
    public interface ScorerFactory {
        Scorer create(File modelFile);
    }

    /** Live counters for diagnostics ({@code VAD ...} log line and the device-step measurement). */
    public static final class Stats {
        // volatile: all WRITES happen under the engine's scorerLock (single writer at a time, so
        // no lost increments), while the diagnostics reader thread may run concurrently — on
        // 32-bit ARM (R1) an unsynchronized long read/write can TEAR; volatile makes both atomic.
        public volatile long blocks;
        public volatile long decisions;
        public volatile long trueDecisions;
        public volatile long skippedMode;
        public volatile long skippedPaused;
        public volatile long slowCalls;
        public volatile long watchdogTrips;
        public volatile long resets;
        public volatile long maxCallMs;
        public volatile Boolean lastDecision;

        public String formatCompact() {
            return String.format(Locale.US,
                    "blocks=%d decided=%d speech=%d mode_skip=%d paused_skip=%d slow=%d trips=%d "
                            + "resets=%d max_ms=%d last=%s",
                    blocks, decisions, trueDecisions, skippedMode, skippedPaused, slowCalls,
                    watchdogTrips, resets, maxCallMs, lastDecision == null ? "-" : (lastDecision ? "1" : "0"));
        }
    }

    /** The sherpa-onnx Silero detector reached through the {@code Vad_*} JNI entry points. */
    public static final class SherpaScorerFactory implements ScorerFactory {
        @Override
        public Scorer create(File modelFile) {
            if (!Vad.isNativeAvailable()) {
                throw new IllegalStateException("libsherpa-onnx-jni.so not loaded: " + Vad.getLoadError());
            }
            final Vad vad = new Vad(new VadModelConfig(
                    new SileroVadModelConfig(
                            modelFile.getAbsolutePath(),
                            THRESHOLD,
                            MIN_SILENCE_SECONDS,
                            MIN_SPEECH_SECONDS,
                            NATIVE_WINDOW_SAMPLES,
                            MAX_SPEECH_SECONDS),
                    new TenVadModelConfig(),
                    SAMPLE_RATE,
                    1,
                    "cpu",
                    false));
            return new Scorer() {
                @Override
                public boolean accept(float[] samples, int count) {
                    float[] slice = (samples.length == count) ? samples : copyOf(samples, count);
                    return vad.acceptWaveform(slice);
                }

                @Override
                public boolean empty() {
                    return vad.empty();
                }

                @Override
                public void pop() {
                    vad.pop();
                }

                @Override
                public void flush() {
                    vad.flush();
                }

                @Override
                public void reset() {
                    vad.reset();
                }

                @Override
                public void release() {
                    vad.release();
                }
            };
        }

        private static float[] copyOf(float[] src, int n) {
            float[] out = new float[n];
            System.arraycopy(src, 0, out, 0, n);
            return out;
        }
    }

    private final Stats stats = new Stats();
    private final AtomicInteger inCall = new AtomicInteger(0);
    /**
     * Serializes ALL scorer/model-state access (P1-3): the capture thread's
     * {@link #processBlock}, the preroll-flush thread's {@link #scorePrerollBlock}, and the
     * no-factory {@link #benchmark} fallback used to interleave freely — on a 32-bit device a
     * concurrent {@code release()} could free the model between a reader's handle check and the
     * JNI call. Every mutation of {@code scorer}/{@code scorerFactory}/{@code modelFile} and of
     * the buffer/watchdog fields below happens under this lock.
     */
    private final Object scorerLock = new Object();
    private volatile Scorer scorer;
    /** Recorded by {@link #publish(Scorer, ScorerFactory, File)} so {@link #benchmark(int, int)} can measure on an ISOLATED scorer. */
    private volatile ScorerFactory scorerFactory;
    private volatile File modelFile;
    private volatile Mode mode = DEFAULT_MODE;
    private volatile boolean hasPausedUntil = false;
    private volatile long pausedUntilMs = 0L;

    // Model/buffer state — guarded by scorerLock (was capture-thread-only before P1-3).
    private float[] sampleBuf = new float[1280];
    private boolean hasLastBlock = false;
    private long lastBlockMs = 0L;
    private long samplesSinceFlush = 0L;
    private int slowStreak = 0;
    private int trips = 0;
    private long blocksSeenForRate = 0L;

    public void setMode(Mode next) {
        if (next == null) {
            return;
        }
        synchronized (scorerLock) {
            if (next != mode) {
                mode = next;
                // A fresh cadence must not inherit the previous phase.
                blocksSeenForRate = 0L;
                hasLastBlock = false;
                lastBlockMs = 0L;
            }
        }
    }

    public Mode getMode() {
        return mode;
    }

    public boolean isReady() {
        return scorer != null;
    }

    /** Publishes a loaded scorer (loader thread). Replaces and releases any previous one. */
    public void publish(Scorer next) {
        publish(next, null, null);
    }

    /**
     * Publishes a loaded scorer together with its factory + model file (loader thread). The
     * factory lets {@link #benchmark(int, int)} measure on an ISOLATED temporary scorer so the
     * live capture model's state is never perturbed by synthetic benchmark audio. A fake scorer
     * injected via {@link #publish(Scorer)} (tests) records no factory: benchmark then measures
     * on the live scorer under {@code scorerLock}.
     */
    public void publish(Scorer next, ScorerFactory factory, File modelFile) {
        Scorer old;
        synchronized (scorerLock) {
            old = scorer;
            scorer = next;
            this.scorerFactory = (next == null) ? null : factory;
            this.modelFile = (next == null) ? null : modelFile;
            hasLastBlock = false;
            lastBlockMs = 0L;
            samplesSinceFlush = 0L;
        }
        if (old != null && old != next) {
            releaseSafely(old);
        }
    }

    public Stats stats() {
        return stats;
    }

    /**
     * Runs the model on one capture block.
     *
     * @param inferenceWanted in {@link Mode#TRIGGERED}: whether the uplink is wanted now (after a
     *                        KWS trigger, while the voice turn or its grace window lasts). Ignored
     *                        in {@link Mode#CONTINUOUS} and {@link Mode#REDUCED}.
     * @return the decision for THIS block, or {@code null} when there is none (no model, gated off
     *         by the mode, paused by the watchdog): the caller then omits {@code vad_speech}.
     */
    public Boolean processBlock(byte[] pcm16le, long nowWallMs, boolean inferenceWanted) {
        if (pcm16le == null || pcm16le.length < 2) {
            return null;
        }
        synchronized (scorerLock) {
            Scorer s = scorer;
            if (s == null) {
                return null;
            }
            stats.blocks++;
            if (mode == Mode.TRIGGERED && !inferenceWanted) {
                stats.skippedMode++;
                // The model must not see a gap as silence: reset before it is used again.
                hasLastBlock = false;
                lastBlockMs = 0L;
                return null;
            }
            if (mode == Mode.REDUCED) {
                blocksSeenForRate++;
                if (blocksSeenForRate % REDUCED_RATE_DIVISOR != 0L) {
                    stats.skippedMode++;
                    hasLastBlock = false;
                    lastBlockMs = 0L;
                    return null;
                }
            }
            if (hasPausedUntil && (nowWallMs - pausedUntilMs) < 0L) {
                stats.skippedPaused++;
                hasLastBlock = false;
                lastBlockMs = 0L;
                return null;
            }
            return runInference(s, pcm16le, nowWallMs);
        }
    }

    /**
     * Scores ONE buffered preroll block at flush time ({@code P1-2}): preroll frames cached
     * while the idle uplink gate kept {@link #processBlock} gated off carry no
     * {@code vad_speech} of their own; the flush calls this per still-null block so the
     * {@code --no-default-features} R1 core gets block-aligned neural verdicts for the FIRST
     * segment after a wake instead of falling back to energy VAD.
     *
     * <p>Deliberately IGNORES the {@link Mode#TRIGGERED}/{@link Mode#REDUCED} cadence gates:
     * this runs only for the few ring blocks flushed at a wake (idle budget untouched — zero
     * calls while idle), but it still honours the watchdog pause and the per-call watchdog:
     * slow backfill calls trip and pause exactly like capture calls. The caller passes
     * monotonically increasing approximate wall timestamps spaced ~80 ms apart (the ring's real
     * spacing), so inference stays chronological and the {@link #GAP_RESET_MS} gap reset never
     * trips mid-flush.
     *
     * @return the decision for THIS block, or {@code null} when there is none (no model, paused
     *         by the watchdog): the caller then omits {@code vad_speech} for the block.
     */
    public Boolean scorePrerollBlock(byte[] pcm16le, long blockWallMs) {
        if (pcm16le == null || pcm16le.length < 2) {
            return null;
        }
        synchronized (scorerLock) {
            Scorer s = scorer;
            if (s == null) {
                return null;
            }
            stats.blocks++;
            if (hasPausedUntil && (blockWallMs - pausedUntilMs) < 0L) {
                stats.skippedPaused++;
                return null;
            }
            return runInference(s, pcm16le, blockWallMs);
        }
    }

    /** Shared inference tail of {@link #processBlock} and {@link #scorePrerollBlock}; caller holds {@code scorerLock}. */
    private Boolean runInference(Scorer s, byte[] pcm16le, long nowWallMs) {
        if (hasLastBlock && (nowWallMs - lastBlockMs) > GAP_RESET_MS) {
            s.reset();
            stats.resets++;
            samplesSinceFlush = 0L;
        }
        hasLastBlock = true;
        lastBlockMs = nowWallMs;

        int count = pcm16le.length / 2;
        if (sampleBuf.length < count) {
            sampleBuf = new float[count];
        }
        for (int i = 0; i < count; i++) {
            int lo = pcm16le[i * 2] & 0xFF;
            int hi = pcm16le[i * 2 + 1];
            float x = ((short) ((hi << 8) | lo)) / 32768.0f * INPUT_GAIN;
            if (x > 1.0f) {
                x = 1.0f;
            } else if (x < -1.0f) {
                x = -1.0f;
            }
            sampleBuf[i] = x;
        }

        boolean speech;
        long callMs;
        inCall.incrementAndGet();
        try {
            long t0 = System.nanoTime();
            speech = s.accept(sampleBuf, count);
            callMs = (System.nanoTime() - t0) / 1_000_000L;
            while (!s.empty()) {
                s.pop();
            }
        } catch (Throwable t) {
            callMs = Long.MAX_VALUE;
            speech = false;
        } finally {
            inCall.decrementAndGet();
        }
        if (callMs > stats.maxCallMs) {
            stats.maxCallMs = callMs;
        }
        if (trip(callMs, nowWallMs)) {
            return null;
        }
        samplesSinceFlush += count;
        if (samplesSinceFlush >= FLUSH_INTERVAL_SAMPLES) {
            s.flush();
            samplesSinceFlush = 0L;
        }
        stats.decisions++;
        if (speech) {
            stats.trueDecisions++;
        }
        stats.lastDecision = Boolean.valueOf(speech);
        return Boolean.valueOf(speech);
    }

    /** Returns {@code true} when this block's decision must be dropped. Caller holds {@code scorerLock}. */
    private boolean trip(long callMs, long nowWallMs) {
        boolean tooSlow = callMs > WATCHDOG_SINGLE_CALL_MS;
        if (callMs > WATCHDOG_CONSECUTIVE_CALL_MS) {
            slowStreak++;
            stats.slowCalls++;
            if (slowStreak >= 3) {
                tooSlow = true;
            }
        } else {
            slowStreak = 0;
        }
        if (!tooSlow) {
            return false;
        }
        slowStreak = 0;
        trips++;
        stats.watchdogTrips++;
        if (trips >= WATCHDOG_TRIPS_TO_PAUSE) {
            trips = 0;
            pausedUntilMs = nowWallMs + WATCHDOG_PAUSE_MS;
            hasPausedUntil = true;
            hasLastBlock = false;
            lastBlockMs = 0L;
        }
        return true;
    }

    /** Releases the native model. Never frees a scorer that is still inside a call. */
    public void release() {
        Scorer s;
        synchronized (scorerLock) {
            s = scorer;
            scorer = null;
            scorerFactory = null;
            modelFile = null;
        }
        if (s != null) {
            releaseSafely(s);
        }
    }

    /**
     * Pre-verification B measure hook (pre-verification A is the JNI export proof in
     * {@code tools/build_apk.sh}): runs {@code blocks} synthetic 80 ms blocks through the loaded
     * scorer on the CALLER's thread and returns the measured per-call times in ms.
     *
     * <p>Budget rule (documented in {@code docs/phicomm-r1-guide.md}): the gateway idles at
     * roughly 22% CPU; whole-device idle CPU must stay above ~40%. With the measured mean
     * {@code meanMs} per 80 ms block, {@code continuous} mode adds about
     * {@code meanMs / 80ms} of one core; run the benchmark on the device and only flip the
     * {@code gateway_vad_mode=continuous} switch if the projected total keeps the whole device
     * above the budget. Called OFF the capture thread (KWS preparer or a diagnostic thread).
     * Returns {@code null} when no scorer is loaded.
     *
     * <p>P1-3 isolation: when the scorer was published WITH its factory + model file (the
     * production {@code publish(scorer, factory, modelFile)} path), the measurement runs on an
     * ISOLATED temporary scorer created via {@code factory.create(modelFile)} and released in a
     * {@code finally} — the live capture scorer is never touched (sharing it would both distort
     * the measurement with benchmark audio and serialize inference against the capture thread
     * on the native model). A fake scorer published without a factory (tests) still measures
     * on the live scorer under {@code scorerLock}.
     */
    public long[] benchmark(int blocks, int blockBytes) {
        if (blocks <= 0 || blockBytes < 2) {
            return null;
        }
        ScorerFactory factory = scorerFactory;
        File model = modelFile;
        if (factory != null && model != null) {
            Scorer temp;
            try {
                temp = factory.create(model);
            } catch (Throwable t) {
                return null;
            }
            if (temp == null) {
                return null;
            }
            try {
                return runBenchmark(temp, blocks, blockBytes);
            } finally {
                releaseSafely(temp);
            }
        }
        synchronized (scorerLock) {
            Scorer s = scorer;
            if (s == null) {
                return null;
            }
            return runBenchmark(s, blocks, blockBytes);
        }
    }

    /** Runs the synthetic-block loop on the given scorer. */
    private long[] runBenchmark(Scorer s, int blocks, int blockBytes) {
        int count = blockBytes / 2;
        float[] samples = new float[count];
        for (int i = 0; i < count; i++) {
            // A quiet but non-silent sine so the model does real work.
            samples[i] = (float) (0.09 * Math.sin(i * 2.0 * Math.PI * 220.0 / SAMPLE_RATE));
        }
        long[] times = new long[blocks];
        inCall.incrementAndGet();
        try {
            for (int b = 0; b < blocks; b++) {
                long t0 = System.nanoTime();
                try {
                    s.accept(samples, count);
                    while (!s.empty()) {
                        s.pop();
                    }
                } catch (Throwable ignored) {
                    times[b] = -1L;
                    continue;
                }
                times[b] = (System.nanoTime() - t0) / 1_000_000L;
            }
        } finally {
            inCall.decrementAndGet();
            s.reset();
        }
        return times;
    }

    private void releaseSafely(Scorer s) {
        long deadlineNs = System.nanoTime() + 500_000_000L;
        while (inCall.get() > 0 && (System.nanoTime() - deadlineNs) < 0L) {
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (inCall.get() == 0) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
        // Still inside a call: leak rather than free memory the capture thread is using.
    }

    /** Hex SHA-256 of a file, or {@code null} when it cannot be read. */
    public static String sha256Hex(File file) {
        if (file == null || !file.isFile() || !file.canRead()) {
            return null;
        }
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            return null;
        }
        byte[] buf = new byte[32768];
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest()) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /** {@code true} only when the file is the pinned Silero VAD model (by SHA-256). */
    public static boolean isPinnedModel(File file) {
        String hash = sha256Hex(file);
        return hash != null && MODEL_SHA256.equals(hash);
    }
}
