// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.util.Locale;
import java.util.Map;

/**
 * Applies the per-class keyword policy to one spotter hit (Android issue {@code #40}).
 *
 * <p>Pure orchestration behind a small {@link Host} interface, so the behaviour that caused the
 * bug is unit-tested on the host JVM instead of living inside {@code GatewayService}:
 * <ul>
 *   <li>{@code wake} keeps today's behaviour: optimistic voice-turn hint, preroll flush, then the
 *       fact.</li>
 *   <li>{@code shortcut} changes nothing locally: no {@code listening}, no
 *       {@code onVoiceTurnStarted()} (which pauses the stock Bluetooth player on the R1), no
 *       preroll flush. Core executes the word and answers with {@code assistant_state}.</li>
 *   <li>{@code retreat}/{@code exit} takes the guarded local-exit path, or forwards the fact when
 *       the self-hear guard vetoes the exit.</li>
 *   <li>a word without a known intent (an older Core that deploys no {@code intents}) is treated
 *       as a wake pending Core's answer; when none arrives the optimistic hint is reverted.</li>
 * </ul>
 */
public final class KeywordHitHandler {

    /** How long an unconfirmed optimistic voice-turn hint is kept (older Cores only). */
    public static final long WAKE_CONFIRM_REVERT_MS = 2500L;

    /**
     * Bounded uplink window after a pause word Core may hold. Core v0.33 holds a pause heard
     * while media plays for the ASR transcript of the same audio when the hit is flagged
     * self-heard or the device's echo health is not {@code healthy} (confirm window 4 s). This
     * gateway closes the uplink while idle, so without this window the confirmation could never
     * arrive and the held pause would expire unexecuted. It changes nothing the user can see: no
     * listening state, no external-player pause, no LED change. Core dedupes the transcript when
     * it had already executed the word.
     */
    public static final long SHORTCUT_CONFIRM_UPLINK_MS = 3000L;

    public static final String ECHO_HEALTH_HEALTHY = "healthy";

    public enum Action {
        WAKE,
        WAKE_PENDING,
        FACT_ONLY,
        RETREAT
    }

    /** Everything {@link #apply} will do, decided up front so it can be asserted in tests. */
    public static final class Decision {
        public final Action action;
        /** Wire {@code class} of the fact, or {@code null} to omit the field. */
        public final String wireClass;
        public final boolean selfHeard;
        /** RETREAT only: cut this device's audio before reporting. */
        public final boolean localExit;
        /** Optimistic {@code listening} + {@code onVoiceTurnStarted()} (needs a connection). */
        public final boolean enterListening;
        /** Flush the idle preroll so the phrase reaches Core ahead of the fact. */
        public final boolean flushPreroll;
        /** Revert the optimistic hint when Core does not answer in time. */
        public final boolean armRevert;
        /** Open the bounded transcript-confirmation uplink window. */
        public final boolean openTranscriptConfirm;
        public final double rmsDbfs;

        Decision(
                Action action,
                String wireClass,
                boolean selfHeard,
                boolean localExit,
                boolean enterListening,
                boolean flushPreroll,
                boolean armRevert,
                boolean openTranscriptConfirm,
                double rmsDbfs) {
            this.action = action;
            this.wireClass = wireClass;
            this.selfHeard = selfHeard;
            this.localExit = localExit;
            this.enterListening = enterListening;
            this.flushPreroll = flushPreroll;
            this.armRevert = armRevert;
            this.openTranscriptConfirm = openTranscriptConfirm;
            this.rmsDbfs = rmsDbfs;
        }
    }

    /** Gateway-side effects the decision is applied through. */
    public interface Host {
        boolean connected();

        /** Assistant state as tracked locally right now (before the hit is applied). */
        String localState();

        boolean isActiveState(String state);

        /** {@code assistantState="listening"}, {@code onVoiceTurnStarted()}, then a UI/hardware sync. */
        void beginVoiceTurnHint();

        /**
         * Sends the {@code keyword} fact. With {@code withPrerollFlush} the idle preroll is
         * flushed ahead of it inside an ordered burst and the uplink reopens; without it only the
         * fact is sent.
         */
        void sendKeywordFact(LocalKwsEngine.KwsEvent hit, double rmsDbfs, boolean selfHeard, String wireClass,
                boolean withPrerollFlush);

        /** Local exit: flush own playback, stop the stock player, report {@code local_exit_flushed} + fact. */
        void retreatLocalExit(LocalKwsEngine.KwsEvent hit, double rmsDbfs, boolean selfHeard, String wireClass);

        /** The guard vetoed the exit: forward the fact only; nothing is flushed. */
        void retreatFactOnly(LocalKwsEngine.KwsEvent hit, double rmsDbfs, boolean selfHeard, String wireClass);

        void openTranscriptConfirmWindow(long durationMs);

        void armWakeConfirmRevert(String preHitState, long delayMs);

        /** Restore the state from before an unconfirmed hint (external playback resumes with it). */
        void revertVoiceTurnHint(String preHitState);

        void onHandled(Decision decision, LocalKwsEngine.KwsEvent hit);
    }

    private KeywordHitHandler() {
    }

    /**
     * @param intents     deployed word&rarr;intent map ({@code null} when the Core deploys none)
     * @param isExitWord  the spotter's own retreat-word verdict (the local-exit set)
     * @param echoHealthy whether the echo health this gateway last reported to Core is
     *                    {@code "healthy"} (Core's hold rule reads exactly that)
     * @param evidence    self-hear evidence at hit time ({@code null} = none, e.g. no capture)
     * @param fallbackRms mic level used for {@code rms_dbfs} when the evidence window is empty
     */
    public static Decision decide(
            LocalKwsEngine.KwsEvent hit,
            Map<String, String> intents,
            boolean isExitWord,
            boolean connected,
            boolean echoHealthy,
            RetreatGuard.Evidence evidence,
            double fallbackRms) {
        String wireClass = KeywordClassPolicy.classForHit(hit.keyword, intents, isExitWord);
        String intent = KeywordClassPolicy.intentForWord(hit.keyword, intents);
        boolean suspect = hit.tier != null && "suspect".equalsIgnoreCase(hit.tier);
        RetreatGuard.Evidence ev = evidence != null ? evidence : RetreatGuard.IDLE;
        double rms = (evidence != null && evidence.peakPostDb > -90.0) ? evidence.peakPostDb : fallbackRms;

        if (KeywordClassPolicy.isRetreatClass(wireClass)) {
            boolean allowed = ev.localExitAllowed(isExitWord);
            return new Decision(Action.RETREAT, wireClass, ev.selfHeard, allowed, false, false, false, false, rms);
        }
        if (suspect) {
            // Acoustic tier "suspect": never a voice turn; Core decides on the fact alone.
            return new Decision(Action.FACT_ONLY, wireClass, ev.selfHeard, false, false, false, false, false, rms);
        }
        boolean wake = KeywordClassPolicy.CLASS_WAKE.equals(wireClass);
        boolean unknown = wireClass == null;
        if (wake || unknown) {
            // The revert is armed in apply() and only when the state before the hit was not
            // already an active voice turn (then there is nothing to undo).
            boolean armRevert = unknown && connected;
            return new Decision(unknown ? Action.WAKE_PENDING : Action.WAKE, wireClass, ev.selfHeard, false,
                    connected, connected, armRevert, false, rms);
        }
        // shortcut, or a deployed intent this build does not model: Core owns the word.
        boolean holdPossible = KeywordClassPolicy.INTENT_PAUSE.equals(intent)
                && ev.mediaLive
                && (ev.selfHeard || !echoHealthy);
        return new Decision(Action.FACT_ONLY, wireClass, ev.selfHeard, false, false, false, false,
                connected && holdPossible, rms);
    }

    public static void apply(Decision d, LocalKwsEngine.KwsEvent hit, Host host) {
        if (host.connected()) {
            switch (d.action) {
                case RETREAT:
                    if (d.localExit) {
                        host.retreatLocalExit(hit, d.rmsDbfs, d.selfHeard, d.wireClass);
                    } else {
                        host.retreatFactOnly(hit, d.rmsDbfs, d.selfHeard, d.wireClass);
                    }
                    break;
                case FACT_ONLY:
                    host.sendKeywordFact(hit, d.rmsDbfs, d.selfHeard, d.wireClass, false);
                    if (d.openTranscriptConfirm) {
                        host.openTranscriptConfirmWindow(SHORTCUT_CONFIRM_UPLINK_MS);
                    }
                    break;
                case WAKE:
                case WAKE_PENDING:
                default:
                    String preHitState = host.localState();
                    boolean activeBefore = host.isActiveState(preHitState);
                    host.beginVoiceTurnHint();
                    host.sendKeywordFact(hit, d.rmsDbfs, d.selfHeard, d.wireClass, true);
                    if (d.action == Action.WAKE_PENDING && !activeBefore) {
                        host.armWakeConfirmRevert(preHitState, WAKE_CONFIRM_REVERT_MS);
                    }
                    break;
            }
        }
        host.onHandled(d, hit);
    }

    /** Compact one-line diagnostic of a hit, in the {@code KWS hit=...} log format the R1 uses. */
    public static String describe(Decision d, LocalKwsEngine.KwsEvent hit) {
        return String.format(Locale.US, "hit=%s class=%s action=%s self_heard=%s local_exit=%s",
                hit.keyword,
                d.wireClass != null ? d.wireClass : "-",
                d.action.name().toLowerCase(Locale.US),
                d.selfHeard ? "1" : "0",
                d.action == Action.RETREAT ? (d.localExit ? "1" : "0") : "-");
    }
}
