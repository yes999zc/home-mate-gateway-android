// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import java.util.Locale;
import java.util.Map;

import homes.mymate.gateway.protocol.MiniJson;

/**
 * Phase-B Companion Pet Directive contract ({@code hm-core} Northbound v2 {@code pet_event}
 * or local touch-interaction directive). Pure JVM with zero Android SDK dependencies.
 */
public final class PetDirective {

    public static final long DEFAULT_TTL_MS = 4000L;
    public static final long MIN_TTL_MS = 500L;
    public static final long MAX_TTL_MS = 60_000L;
    public static final int MAX_BUBBLE_TEXT_LENGTH = 240;
    public static final String SOURCE_CORE = "core";
    public static final String SOURCE_INTERACTION = "interaction";

    public final String mood;
    public final String action;
    public final String bubbleText;
    public final long ttlMs;
    public final int priority;
    public final long createdAtMs;
    public final String source;

    public PetDirective(
            String mood,
            String action,
            String bubbleText,
            long ttlMs,
            int priority,
            long createdAtMs,
            String source) {
        this.mood = mood != null ? mood.trim().toLowerCase(Locale.US) : "";
        this.action = action != null ? action.trim().toLowerCase(Locale.US) : "";
        String cleanBubble = bubbleText != null ? bubbleText.trim() : "";
        this.bubbleText = cleanBubble.length() > MAX_BUBBLE_TEXT_LENGTH
                ? cleanBubble.substring(0, MAX_BUBBLE_TEXT_LENGTH)
                : cleanBubble;
        long rawTtl = ttlMs > 0L ? ttlMs : DEFAULT_TTL_MS;
        this.ttlMs = Math.max(MIN_TTL_MS, Math.min(MAX_TTL_MS, rawTtl));
        this.priority = priority;
        this.createdAtMs = createdAtMs;
        this.source = (source != null && !source.trim().isEmpty()) ? source.trim() : SOURCE_CORE;
    }

    public PetDirective(String mood, String action, String bubbleText, long ttlMs, int priority, long createdAtMs) {
        this(mood, action, bubbleText, ttlMs, priority, createdAtMs, SOURCE_CORE);
    }

    public boolean isExpired(long nowMs) {
        return nowMs >= (createdAtMs + ttlMs);
    }

    public long remainingMs(long nowMs) {
        long rem = (createdAtMs + ttlMs) - nowMs;
        return rem > 0L ? rem : 0L;
    }

    /**
     * Returns the earliest positive delay (ms) until any non-null, unexpired directive expires,
     * or {@code -1L} when neither directive is currently active.
     */
    public static long nextExpiryDelayMs(PetDirective first, PetDirective second, long nowMs) {
        long earliest = -1L;
        if (first != null && !first.isExpired(nowMs)) {
            long rem = first.remainingMs(nowMs);
            earliest = (earliest < 0L || rem < earliest) ? rem : earliest;
        }
        if (second != null && !second.isExpired(nowMs)) {
            long rem = second.remainingMs(nowMs);
            earliest = (earliest < 0L || rem < earliest) ? rem : earliest;
        }
        return earliest;
    }

    /**
     * Maps Phase-B mood/action tokens onto currently available v1 sprite states.
     * Reserved Phase-B states gracefully map onto speaking/sleep/idle until custom sprites exist.
     */
    public PetVisualState toVisualStateHint() {
        String key = !action.isEmpty() ? action : mood;
        if ("remind".equals(key) || "speak".equals(key) || "speaking".equals(key)) {
            return PetVisualState.SPEAKING;
        }
        if ("listening".equals(key) || "curious".equals(key)) {
            return PetVisualState.LISTENING;
        }
        if ("thinking".equals(key)) {
            return PetVisualState.THINKING;
        }
        if ("music".equals(key) || "dance".equals(key)) {
            return PetVisualState.MUSIC;
        }
        if ("sleep".equals(key) || "sleepy".equals(key) || "nap".equals(key)) {
            return PetVisualState.SLEEP;
        }
        return PetVisualState.IDLE;
    }

    public static PetDirective fromJson(String json, long nowMs) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        return fromMap(MiniJson.parseObject(json), nowMs);
    }

    public static PetDirective fromMap(Map<String, Object> map, long nowMs) {
        if (map == null) {
            return null;
        }
        String mood = MiniJson.getString(map, "mood", "");
        String action = MiniJson.getString(map, "action", "");
        String bubble = MiniJson.getString(map, "bubble_text", "");
        if (bubble.isEmpty()) {
            bubble = MiniJson.getString(map, "bubbleText", "");
        }
        long ttl = MiniJson.getLong(map, "ttl_ms", 0L);
        if (ttl <= 0L) {
            ttl = MiniJson.getLong(map, "ttlMs", DEFAULT_TTL_MS);
        }
        int priority = MiniJson.getInt(map, "priority", 0);
        String source = MiniJson.getString(map, "source", SOURCE_CORE);
        if (mood.trim().isEmpty() && action.trim().isEmpty() && bubble.trim().isEmpty()) {
            return null;
        }
        return new PetDirective(mood, action, bubble, ttl, priority, nowMs, source);
    }

    /**
     * Re-anchors a directive stamped with wall-clock {@code createdAtMs} onto a monotonic
     * millisecond clock ({@code System.nanoTime() / 1_000_000L}) while preserving its remaining
     * TTL. Returns {@code null} if {@code directive} is null or already expired.
     */
    public static PetDirective reanchorToMonotonic(
            PetDirective directive, long wallNowMs, long monoNowMs) {
        if (directive == null) {
            return null;
        }
        long monoDelta = monoNowMs - directive.createdAtMs;
        long wallDelta = wallNowMs - directive.createdAtMs;
        if (Math.abs(monoDelta) <= MAX_TTL_MS && Math.abs(wallDelta) > MAX_TTL_MS) {
            return directive.isExpired(monoNowMs) ? null : directive;
        }
        if (directive.isExpired(wallNowMs)) {
            return null;
        }
        long elapsedMs = Math.max(0L, wallDelta);
        long monoCreatedAtMs = monoNowMs - elapsedMs;
        return new PetDirective(
                directive.mood,
                directive.action,
                directive.bubbleText,
                directive.ttlMs,
                directive.priority,
                monoCreatedAtMs,
                directive.source);
    }
}
