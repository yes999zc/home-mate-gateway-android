// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import java.util.Locale;

/**
 * Deterministic visual state priority arbitrator for Xiao Rui.
 *
 * Strict priority hierarchy (Pet Pack Spec v1):
 * <pre>
 * DRAG
 *   > SPEAKING / LISTENING / THINKING
 *   > INTERACTION (Phase-B local pat/poke)
 *   > CORE_DIRECTIVE (Phase-B hm-core pet_event)
 *   > MUSIC
 *   > SLEEP / OFFLINE / MUTED
 *   > PEEK / IDLE
 * </pre>
 */
public final class PetStateArbitrator {

    public enum Source {
        DRAG,
        VOICE_SPEAKING,
        VOICE_LISTENING,
        VOICE_THINKING,
        INTERACTION,
        CORE_DIRECTIVE,
        MUSIC,
        SLEEP_STANDBY,
        OFFLINE,
        MUTED,
        PEEK,
        IDLE
    }

    public static final class Input {
        public final boolean dragging;
        public final boolean connected;
        public final boolean muted;
        public final String assistantState;
        public final boolean musicActive;
        public final boolean standByMode;
        public final boolean peeking;
        public final PetDirective activeInteraction;
        public final PetDirective activeCoreDirective;
        public final long nowMs;

        public Input(
                boolean dragging,
                boolean connected,
                boolean muted,
                String assistantState,
                boolean musicActive,
                boolean standByMode,
                boolean peeking,
                PetDirective activeInteraction,
                PetDirective activeCoreDirective,
                long nowMs) {
            this.dragging = dragging;
            this.connected = connected;
            this.muted = muted;
            this.assistantState = assistantState != null ? assistantState.trim().toLowerCase(Locale.US) : "idle";
            this.musicActive = musicActive;
            this.standByMode = standByMode;
            this.peeking = peeking;
            this.activeInteraction = activeInteraction;
            this.activeCoreDirective = activeCoreDirective;
            this.nowMs = nowMs;
        }
    }

    public static final class Result {
        public final PetVisualState visualState;
        public final Source source;
        public final PetDirective activeDirective;
        public final String bubbleText;

        public Result(PetVisualState visualState, Source source, PetDirective activeDirective) {
            this.visualState = visualState;
            this.source = source;
            this.activeDirective = activeDirective;
            this.bubbleText = activeDirective != null ? activeDirective.bubbleText : "";
        }
    }

    private PetStateArbitrator() {
    }

    public static PetVisualState arbitrateState(Input input) {
        return arbitrate(input).visualState;
    }

    public static Result arbitrate(Input input) {
        if (input == null) {
            return new Result(PetVisualState.IDLE, Source.IDLE, null);
        }

        // 1. DRAG always wins while user is physically lifting Xiao Rui
        if (input.dragging) {
            return new Result(PetVisualState.DRAG, Source.DRAG, null);
        }

        // 2. Active voice turn (SPEAKING / LISTENING / THINKING)
        if ("speaking".equals(input.assistantState)) {
            return new Result(PetVisualState.SPEAKING, Source.VOICE_SPEAKING, null);
        }
        if ("listening".equals(input.assistantState) || "hearing".equals(input.assistantState)) {
            return new Result(PetVisualState.LISTENING, Source.VOICE_LISTENING, null);
        }
        if ("thinking".equals(input.assistantState)) {
            return new Result(PetVisualState.THINKING, Source.VOICE_THINKING, null);
        }

        // 3. Phase-B local touch interaction (e.g., PAT / POKE)
        if (input.activeInteraction != null && !input.activeInteraction.isExpired(input.nowMs)) {
            return new Result(input.activeInteraction.toVisualStateHint(), Source.INTERACTION, input.activeInteraction);
        }

        // 4. Phase-B hm-core pet_event directive
        if (input.activeCoreDirective != null && !input.activeCoreDirective.isExpired(input.nowMs)) {
            return new Result(input.activeCoreDirective.toVisualStateHint(), Source.CORE_DIRECTIVE, input.activeCoreDirective);
        }

        // 5. Music playback
        if (input.musicActive || "music".equals(input.assistantState)) {
            return new Result(PetVisualState.MUSIC, Source.MUSIC, null);
        }

        // 6. StandBy Sleep / Offline / Muted -> cozy SLEEP state
        if (input.standByMode) {
            return new Result(PetVisualState.SLEEP, Source.SLEEP_STANDBY, null);
        }
        if (!input.connected) {
            return new Result(PetVisualState.SLEEP, Source.OFFLINE, null);
        }
        if (input.muted) {
            return new Result(PetVisualState.SLEEP, Source.MUTED, null);
        }

        // 7. Edge-docked PEEK vs full IDLE
        if (input.peeking) {
            return new Result(PetVisualState.PEEK, Source.PEEK, null);
        }
        return new Result(PetVisualState.IDLE, Source.IDLE, null);
    }

    /**
     * Pure-JVM decision rule for whether a newly observed transcript entry should pop a floating
     * speech bubble. Suppresses stale historical entries on cold start, while allowing a fresh
     * background voice-turn reply even when no baseline snapshot has been seeded yet.
     */
    public static boolean shouldShowTranscriptBubble(
            String previousKey,
            String nextKey,
            String role,
            long entryTsMs,
            long lastVoiceActiveMs,
            long nowMs) {
        boolean baselineSeeded = (previousKey != null && !previousKey.isEmpty());
        return shouldShowTranscriptBubble(
                baselineSeeded, previousKey, nextKey, role, entryTsMs, lastVoiceActiveMs, nowMs);
    }

    /**
     * Explicit baseline-aware decision rule distinguishing "no reachable snapshot observed yet"
     * ({@code baselineSeeded == false}) from "observed an empty initial transcript"
     * ({@code baselineSeeded == true, previousKey == ""}) so the first reply in a fresh session
     * is never suppressed by Core/Android clock skew or missing {@code ts_ms}.
     */
    public static boolean shouldShowTranscriptBubble(
            boolean baselineSeeded,
            String previousKey,
            String nextKey,
            String role,
            long entryTsMs,
            long lastVoiceActiveMs,
            long nowMs) {
        if (nextKey == null || nextKey.isEmpty() || nextKey.equals(previousKey)) {
            return false;
        }
        boolean recentTurn = lastVoiceActiveMs > 0L && (nowMs - lastVoiceActiveMs) < 20_000L;
        if (!baselineSeeded) {
            return recentTurn && entryTsMs > 0L && entryTsMs >= (lastVoiceActiveMs - 5_000L);
        }
        return recentTurn || "assistant".equalsIgnoreCase(role);
    }
}
