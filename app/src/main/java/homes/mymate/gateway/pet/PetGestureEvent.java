// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

/**
 * Semantic gesture events for Xiao Rui (Phase-A voice controls + Phase-B {@code PAT} reserve).
 * Pure JVM model with zero Android SDK dependencies.
 */
public final class PetGestureEvent {

    public enum Type {
        TAP,
        DOUBLE_TAP,
        LONG_PRESS,
        DRAG_START,
        DRAG_MOVE,
        DRAG_END,
        DRAG_DISMISS,
        /** Reserved Phase-B companion gesture: gentle back-and-forth patting on the pet. */
        PAT
    }

    public final Type type;
    public final float x;
    public final float y;
    public final boolean inDismissZone;
    public final long timestampMs;

    public PetGestureEvent(Type type, float x, float y, boolean inDismissZone, long timestampMs) {
        this.type = type;
        this.x = x;
        this.y = y;
        this.inDismissZone = inDismissZone;
        this.timestampMs = timestampMs;
    }

    public static PetGestureEvent simple(Type type, long timestampMs) {
        return new PetGestureEvent(type, 0f, 0f, false, timestampMs);
    }
}
