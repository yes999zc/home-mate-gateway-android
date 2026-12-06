// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Retreat self-hear guard: a port of the Linux gateway's two-veto rule with the evidence an
 * Android gateway actually has (Android issue {@code #40}).
 *
 * <p>Two vetoes decide whether a retreat word may cut this device's own audio
 * ({@code crates/gateway/src/firmware/kws.rs::local_exit_allowed}):
 * <ol>
 *   <li>meaning &mdash; the word must be in the deployed exit set;</li>
 *   <li>self-hearing &mdash; the hit must not be suspected of being our own speaker, unless only
 *       media is playing (music cannot say the phrase) or near-end speech dominates the residual
 *       echo ({@code post_db - ref_db >= -4 dB} over the phrase window).</li>
 * </ol>
 * A vetoed hit is NOT flushed locally: the {@code keyword} fact goes north with the true
 * {@code self_heard} and Core decides. Before this class the Android gateway flushed
 * unconditionally and hard-coded {@code self_heard=false}.
 *
 * <p>Evidence is kept per 80 ms capture block for the last 1.6 s ({@link #WINDOW_BLOCKS}), fed on
 * the capture thread and read when the spotter fires. Because the decision is taken from the
 * blocks of the phrase itself, a real person saying the word is told apart from a quiet
 * post-phrase block (the old single-block level test could not).
 *
 * <p>Two different questions are answered from the same ring, and they must not be confused:
 * <ul>
 *   <li>{@link Evidence#selfHeard} &mdash; the {@code self_heard} HINT on a keyword fact. It needs
 *       positive evidence that the microphone heard our own speaker: our playback is live, no
 *       canceller is demonstrably removing echo (see {@link #isEchoPathMeasuredLocked}), and the
 *       microphone never came within 15 dB of the reference level over the phrase window.</li>
 *   <li>{@link Evidence#localExitSuspected} &mdash; the veto for cutting audio. It fails closed,
 *       exactly like the Linux guard: while our voice output is live the hit is suspected unless
 *       near-end speech is proven. A wrong "suspected" only costs one loopback round trip (Core
 *       still executes the retreat); a wrong local exit cuts our own answer irrecoverably.</li>
 * </ul>
 */
public final class RetreatGuard {

    /** Blocks of evidence kept: 20 x 80 ms = 1.6 s, the phrase window the Linux gateway uses. */
    public static final int WINDOW_BLOCKS = 20;
    private static final long BLOCK_MS = 80L;
    private static final long WINDOW_MS = WINDOW_BLOCKS * BLOCK_MS;

    /** {@code LOCAL_EXIT_NEAREND_MARGIN_DB}: minimum {@code post_db - ref_db} proving near-end dominance. */
    public static final double NEAREND_MARGIN_DB = -4.0;

    /** Minimum echo reduction, with the delay lock it is measured under, before a canceller counts. */
    public static final double LOCKED_ERLE_MIN_DB = 3.0;
    /** How recent a measured lock must be: blocks at the head of the ring that must show it. */
    public static final int TRUST_FRESH_BLOCKS = 3;
    public static final int TRUST_MIN_FRESH_BLOCKS = 2;

    /** Near-end energy test (the barge-in test of {@link AcousticGuard}) over the phrase window. */
    public static final int NEAREND_ENERGY_BLOCKS = 3;
    public static final double ENERGY_SNR_MIN_DB = 14.0;
    public static final double ENERGY_MIC_MIN_DB = -34.0;
    public static final double ENERGY_RESIDUAL_MIN_DB = -12.0;

    /** Self-heard hint thresholds (the wake path's level test, evaluated over the window). */
    public static final double HINT_REF_MIN_DB = -35.0;
    public static final double HINT_MARGIN_DB = -15.0;
    public static final int HINT_MIN_REF_BLOCKS = 3;

    private static final double NO_REF_DB = -96.0;
    private static final double NO_EVIDENCE_DB = -120.0;

    /**
     * Exact port of the Linux {@code PostRefMarginTracker}: {@code linear_post_db - ref_hold_db}
     * across 80 ms blocks. The 3-block (240 ms) peak-hold on the reference stops normal TTS
     * inter-word pauses (the reference drops before room reverb decays in the post signal) from
     * faking a positive near-end margin.
     */
    public static final class PostRefMarginTracker {
        public static final double MIN_ACTIVE_REF_DB = -40.0;
        public static final double MIN_NEAREND_POST_DB = -32.0;

        private final double[] recentRefDb = new double[]{-120.0, -120.0, -120.0};
        private int cursor = 0;
        private double refHoldDb = NO_EVIDENCE_DB;

        /** Returns the margin of this block, or {@code -120} when the reference is not active/locked. */
        public double observe(boolean playAny, boolean refLocked, double refDb, double linearPostDb) {
            if (!playAny || !refLocked || !isFinite(refDb)) {
                Arrays.fill(recentRefDb, NO_EVIDENCE_DB);
                cursor = 0;
                refHoldDb = NO_EVIDENCE_DB;
                return NO_EVIDENCE_DB;
            }
            recentRefDb[cursor] = refDb;
            cursor = (cursor + 1) % recentRefDb.length;
            refHoldDb = Math.max(recentRefDb[0], Math.max(recentRefDb[1], recentRefDb[2]));
            if (refHoldDb > MIN_ACTIVE_REF_DB && isFinite(linearPostDb) && linearPostDb > MIN_NEAREND_POST_DB) {
                return linearPostDb - refHoldDb;
            }
            return NO_EVIDENCE_DB;
        }

        /** Reference peak level held over the last 240 ms ({@code -120} when not active). */
        public double refHoldDb() {
            return refHoldDb;
        }
    }

    /** Immutable result of {@link #evaluate}. */
    public static final class Evidence {
        public final boolean voiceLive;
        public final boolean mediaLive;
        public final boolean echoPathTrusted;
        public final boolean nearEndPresent;
        /** Peak {@code post_db - ref_db} over the window with the Linux thresholds ({@code -120} = none). */
        public final double postMinusRefDb;
        public final double peakPostDb;
        /** The {@code self_heard} hint for the keyword fact. */
        public final boolean selfHeard;
        /** Second veto for a local exit. */
        public final boolean localExitSuspected;

        Evidence(
                boolean voiceLive,
                boolean mediaLive,
                boolean echoPathTrusted,
                boolean nearEndPresent,
                double postMinusRefDb,
                double peakPostDb,
                boolean selfHeard,
                boolean localExitSuspected) {
            this.voiceLive = voiceLive;
            this.mediaLive = mediaLive;
            this.echoPathTrusted = echoPathTrusted;
            this.nearEndPresent = nearEndPresent;
            this.postMinusRefDb = postMinusRefDb;
            this.peakPostDb = peakPostDb;
            this.selfHeard = selfHeard;
            this.localExitSuspected = localExitSuspected;
        }

        public boolean anyLive() {
            return voiceLive || mediaLive;
        }

        public boolean mediaOnly() {
            return !voiceLive && mediaLive;
        }

        /** The Linux two-veto rule applied to this evidence. */
        public boolean localExitAllowed(boolean isExitWord) {
            return RetreatGuard.localExitAllowed(isExitWord, localExitSuspected, mediaOnly(), postMinusRefDb);
        }
    }

    /** Evidence for a device with no playback at all. */
    public static final Evidence IDLE = new Evidence(false, false, false, false,
            NO_EVIDENCE_DB, NO_REF_DB, false, false);

    private final PostRefMarginTracker refPeak = new PostRefMarginTracker();
    private final double[] postDb = new double[WINDOW_BLOCKS];
    private final double[] cleanedDb = new double[WINDOW_BLOCKS];
    private final double[] refDb = new double[WINDOW_BLOCKS];
    private final double[] refHoldAtBlock = new double[WINDOW_BLOCKS];
    private final double[] noiseDb = new double[WINDOW_BLOCKS];
    private final boolean[] cleanedValid = new boolean[WINDOW_BLOCKS];
    private final long[] blockMs = new long[WINDOW_BLOCKS];
    private int count = 0;
    private int head = 0;

    public static boolean isFinite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    /**
     * Whether the active software canceller is a MEASURED, LOCKED echo path. "Enabled" is not
     * enough: the uplink filter is only cancelling while its delay is locked, and its ERLE is
     * reported as {@code 0} while it is converging, so both facts are required. This replaces
     * {@code aecCancelling = isSoftwareAecEnabled() || erleDb >= 3.0}, which treated an enabled
     * but unconverged filter as cancelling.
     */
    public static boolean isEchoPathMeasuredLocked(boolean delayLocked, double erleDb) {
        return delayLocked && isFinite(erleDb) && erleDb >= LOCKED_ERLE_MIN_DB;
    }

    /** The {@code self_heard} hint: positive evidence only (see the class comment). */
    public static boolean isSelfHeardHint(boolean anyLive, boolean echoPathTrusted, double peakHintMarginDb) {
        return anyLive && !echoPathTrusted && isFinite(peakHintMarginDb) && peakHintMarginDb < HINT_MARGIN_DB;
    }

    /** Second veto. Fails closed while our voice output is live. */
    public static boolean isLocalExitSuspected(
            boolean voiceLive,
            boolean echoPathTrusted,
            boolean nearEndPresent,
            double postMinusRefDb) {
        if (!voiceLive) {
            return false;
        }
        if (echoPathTrusted) {
            // The canceller removed the echo, so a loud-enough post-AEC level is near-end speech.
            return !nearEndPresent;
        }
        // Echo path cannot be trusted: only near-end dominance over the reference proves a person.
        return !(isFinite(postMinusRefDb) && postMinusRefDb >= NEAREND_MARGIN_DB);
    }

    /**
     * Linux {@code local_exit_allowed}, same parameters and the same outcome for every input:
     * always requires the word to be in {@code exit_words}; when the echo guard did not suspect
     * self-hearing it is allowed immediately; when suspected it is still allowed during
     * media-only playback or with near-end dominance ({@code post_minus_ref_db >= -4 dB}).
     */
    public static boolean localExitAllowed(
            String keyword,
            Set<String> exitWords,
            boolean suspected,
            boolean mediaOnly,
            double postMinusRefDb) {
        boolean inSet = keyword != null && exitWords != null && exitWords.contains(keyword.trim());
        return localExitAllowed(inSet, suspected, mediaOnly, postMinusRefDb);
    }

    public static boolean localExitAllowed(boolean isExitWord, boolean suspected, double postMinusRefDb) {
        return localExitAllowed(isExitWord, suspected, false, postMinusRefDb);
    }

    public static boolean localExitAllowed(
            boolean isExitWord,
            boolean suspected,
            boolean mediaOnly,
            double postMinusRefDb) {
        if (!isExitWord) {
            return false;
        }
        if (!suspected || mediaOnly) {
            return true;
        }
        return isFinite(postMinusRefDb) && postMinusRefDb >= NEAREND_MARGIN_DB;
    }

    /** Exit-word set view used by callers that only have the deployed retreat words. */
    public static Set<String> exitWords(Iterable<String> retreatWords) {
        LinkedHashSet<String> out = new LinkedHashSet<String>();
        if (retreatWords != null) {
            for (String w : retreatWords) {
                if (w != null && !w.trim().isEmpty()) {
                    out.add(w.trim());
                }
            }
        }
        return Collections.unmodifiableSet(out);
    }

    public synchronized void reset() {
        count = 0;
        head = 0;
        refPeak.observe(false, false, NO_EVIDENCE_DB, NO_EVIDENCE_DB);
    }

    /**
     * Feed one capture block. Called on the capture thread, for every block, whether or not the
     * uplink is open.
     *
     * @param postDb       level of the block Core receives (post hardware/software AEC, pre-gain)
     * @param cleanedDb    level after a measured-and-locked canceller, or {@code NaN} when the
     *                     echo path is not trusted for this block
     * @param refDb        scaled playback reference level, or {@code NaN} when not fresh
     * @param noiseFloorDbfs  tracked noise floor
     * @param playbackLive    the gateway's own playback is live
     * @param referenceFresh  the reference level was updated within the last 300 ms
     */
    public synchronized void onCaptureBlock(
            double postDb,
            double cleanedDb,
            double refDb,
            double noiseFloorDbfs,
            boolean playbackLive,
            boolean referenceFresh,
            long nowMs) {
        boolean refOk = playbackLive && referenceFresh && isFinite(refDb) && refDb > NO_REF_DB;
        double ref = refOk ? refDb : NO_EVIDENCE_DB;
        double post = isFinite(postDb) ? postDb : NO_REF_DB;
        refPeak.observe(playbackLive, refOk, ref, post);

        head = (head + 1) % WINDOW_BLOCKS;
        if (count < WINDOW_BLOCKS) {
            count++;
        }
        this.postDb[head] = post;
        this.cleanedDb[head] = cleanedDb;
        this.cleanedValid[head] = isFinite(cleanedDb);
        this.refDb[head] = refOk ? ref : NO_REF_DB;
        this.refHoldAtBlock[head] = refOk ? refPeak.refHoldDb() : NO_EVIDENCE_DB;
        this.noiseDb[head] = isFinite(noiseFloorDbfs) ? noiseFloorDbfs : NO_REF_DB;
        this.blockMs[head] = nowMs;
    }

    /** Evidence over the phrase window ending now. Called from the spotter's thread. */
    public synchronized Evidence evaluate(boolean voiceLive, boolean mediaLive, long nowMs) {
        int trustedFresh = 0;
        int nearEndBlocks = 0;
        int hintRefBlocks = 0;
        double dominance = NO_EVIDENCE_DB;
        double peakHintMargin = Double.NaN;
        double peakPost = NO_REF_DB;
        for (int k = 0; k < count; k++) {
            int idx = (head - k + WINDOW_BLOCKS) % WINDOW_BLOCKS;
            if (nowMs - blockMs[idx] > WINDOW_MS) {
                break;
            }
            if (k < TRUST_FRESH_BLOCKS && cleanedValid[idx]) {
                trustedFresh++;
            }
            double post = this.postDb[idx];
            if (post > peakPost) {
                peakPost = post;
            }
            double hold = refHoldAtBlock[idx];
            if (hold > PostRefMarginTracker.MIN_ACTIVE_REF_DB && post > PostRefMarginTracker.MIN_NEAREND_POST_DB) {
                double d = post - hold;
                if (d > dominance) {
                    dominance = d;
                }
            }
            if (hold > HINT_REF_MIN_DB) {
                hintRefBlocks++;
                double m = post - hold;
                if (!isFinite(peakHintMargin) || m > peakHintMargin) {
                    peakHintMargin = m;
                }
            }
            if (cleanedValid[idx]) {
                double cleaned = cleanedDb[idx];
                double snr = cleaned - noiseDb[idx];
                double residual = cleaned - this.refDb[idx];
                if (snr >= ENERGY_SNR_MIN_DB && cleaned >= ENERGY_MIC_MIN_DB && residual >= ENERGY_RESIDUAL_MIN_DB) {
                    nearEndBlocks++;
                }
            }
        }
        boolean trusted = trustedFresh >= TRUST_MIN_FRESH_BLOCKS;
        boolean nearEndPresent = nearEndBlocks >= NEAREND_ENERGY_BLOCKS;
        boolean selfHeard = hintRefBlocks >= HINT_MIN_REF_BLOCKS
                && isSelfHeardHint(voiceLive || mediaLive, trusted, peakHintMargin);
        boolean suspected = isLocalExitSuspected(voiceLive, trusted, nearEndPresent, dominance);
        return new Evidence(voiceLive, mediaLive, trusted, nearEndPresent, dominance, peakPost, selfHeard, suspected);
    }

    /** Number of blocks currently held (diagnostics and tests). */
    public synchronized int blockCount() {
        return count;
    }
}
