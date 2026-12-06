// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-JVM floating pet interaction state machine & touch gesture policy.
 *
 * Implements the full Phase-A floating window state machine (PEEK / ACTIVE_HALF / ACTIVE_FULL /
 * ACTIVE_SHOW / DRAG / HIDDEN), 240ms double-tap disambiguation, 480ms long-press, drag & bottom
 * dismiss zone, 3-second idle auto-peek, edge coordinate clamping, and Phase-B {@code PAT} gesture
 * recognition — with zero Android SDK dependencies.
 */
public final class PetGesturePolicy {

    public static final long DEFAULT_DOUBLE_TAP_WINDOW_MS = 240L;
    public static final long DEFAULT_LONG_PRESS_MS = 480L;
    public static final long DEFAULT_AUTO_PEEK_IDLE_MS = 3000L;
    public static final float DEFAULT_DRAG_SLOP_PX = 14f;
    public static final float MIN_EDGE_Y_FRACTION = 0.08f;
    public static final float MAX_EDGE_Y_FRACTION = 0.86f;
    public static final int DEFAULT_PAT_REVERSALS = 3;
    public static final long DEFAULT_PAT_WINDOW_MS = 900L;

    public enum FloatingMode {
        PEEK,
        ACTIVE_HALF,
        ACTIVE_FULL,
        ACTIVE_SHOW,
        DRAG,
        HIDDEN
    }

    public enum EdgeSide {
        LEFT("left"),
        RIGHT("right");

        public final String id;

        EdgeSide(String id) {
            this.id = id;
        }

        public static EdgeSide fromId(String raw) {
            if (raw != null && "left".equalsIgnoreCase(raw.trim())) {
                return LEFT;
            }
            return RIGHT;
        }
    }

    public enum TapAction {
        HALF_DUPLEX("half_duplex"),
        FULL_DUPLEX("full_duplex");

        public final String id;

        TapAction(String id) {
            this.id = id;
        }

        public static TapAction fromId(String raw) {
            if (raw != null && "full_duplex".equalsIgnoreCase(raw.trim())) {
                return FULL_DUPLEX;
            }
            return HALF_DUPLEX;
        }
    }

    public enum Command {
        NONE,
        WAKE_HALF_DUPLEX,
        ENTER_FULL_DUPLEX,
        EXIT_FULL_DUPLEX,
        SHOW_QUICK_MENU,
        DISMISSED_TO_HIDDEN,
        RESTORED_TO_PEEK,
        SNAP_TO_EDGE,
        AUTO_DOCKED_TO_PEEK,
        PAT_INTERACTION
    }

    private final long autoPeekIdleMs;
    private volatile FloatingMode mode = FloatingMode.PEEK;
    private FloatingMode preDragMode = FloatingMode.PEEK;
    private EdgeSide edgeSide;
    private float edgeYFraction;
    private long idleSinceMs = -1L;
    private boolean lastActivityActive = false;

    public PetGesturePolicy() {
        this(EdgeSide.RIGHT, PetConfigStore.DEFAULT_EDGE_Y_FRACTION, DEFAULT_AUTO_PEEK_IDLE_MS);
    }

    public PetGesturePolicy(EdgeSide initialEdge, float initialYFraction, long autoPeekIdleMs) {
        this.edgeSide = initialEdge != null ? initialEdge : EdgeSide.RIGHT;
        this.edgeYFraction = clampEdgeYFraction(initialYFraction);
        this.autoPeekIdleMs = autoPeekIdleMs > 0L ? autoPeekIdleMs : DEFAULT_AUTO_PEEK_IDLE_MS;
    }

    public FloatingMode getMode() {
        return mode;
    }

    public EdgeSide getEdgeSide() {
        return edgeSide;
    }

    public float getEdgeYFraction() {
        return edgeYFraction;
    }

    public boolean isHidden() {
        return mode == FloatingMode.HIDDEN;
    }

    public boolean isDragging() {
        return mode == FloatingMode.DRAG;
    }

    public boolean isPeeking() {
        return mode == FloatingMode.PEEK;
    }

    public boolean isSlidOut() {
        return mode == FloatingMode.ACTIVE_HALF
                || mode == FloatingMode.ACTIVE_FULL
                || mode == FloatingMode.ACTIVE_SHOW;
    }

    public long getIdleSinceMs() {
        return idleSinceMs;
    }

    public long getAutoPeekIdleMs() {
        return autoPeekIdleMs;
    }

    public static float clampEdgeYFraction(float fraction) {
        if (Float.isNaN(fraction) || Float.isInfinite(fraction)) {
            return PetConfigStore.DEFAULT_EDGE_Y_FRACTION;
        }
        return Math.max(MIN_EDGE_Y_FRACTION, Math.min(MAX_EDGE_Y_FRACTION, fraction));
    }

    /**
     * Computes clamped window top-Y pixel coordinate for any screen height (handles rotation & foldables).
     */
    public static int computeClampedWindowY(
            float edgeYFraction,
            int screenHeightPx,
            int petSizePx,
            int topInsetPx,
            int bottomInsetPx) {
        int safeH = Math.max(petSizePx, screenHeightPx);
        int minY = Math.max(0, topInsetPx);
        int maxY = Math.max(minY, safeH - petSizePx - Math.max(0, bottomInsetPx));
        int desired = Math.round(clampEdgeYFraction(edgeYFraction) * safeH) - (petSizePx / 2);
        return Math.max(minY, Math.min(maxY, desired));
    }

    public Command onSingleTap(TapAction configuredTapAction, long nowMs) {
        if (mode == FloatingMode.HIDDEN || mode == FloatingMode.DRAG) {
            return Command.NONE;
        }
        TapAction action = configuredTapAction != null ? configuredTapAction : TapAction.HALF_DUPLEX;
        if (mode == FloatingMode.ACTIVE_FULL) {
            // Already in Full Duplex live conversation: keep active and allow prompt wake
            idleSinceMs = -1L;
            return Command.WAKE_HALF_DUPLEX;
        }
        if (mode == FloatingMode.PEEK && action == TapAction.FULL_DUPLEX) {
            mode = FloatingMode.ACTIVE_FULL;
            idleSinceMs = -1L;
            return Command.ENTER_FULL_DUPLEX;
        }
        mode = FloatingMode.ACTIVE_HALF;
        // Start idle timer in case Core does not immediately enter active speech;
        // onActivitySignal(true, ...) clears idleSinceMs once listening/speaking starts.
        idleSinceMs = nowMs;
        return Command.WAKE_HALF_DUPLEX;
    }

    public Command onDoubleTap(long nowMs) {
        if (mode == FloatingMode.HIDDEN || mode == FloatingMode.DRAG) {
            return Command.NONE;
        }
        if (mode == FloatingMode.ACTIVE_FULL) {
            mode = FloatingMode.ACTIVE_HALF;
            idleSinceMs = nowMs;
            return Command.EXIT_FULL_DUPLEX;
        }
        mode = FloatingMode.ACTIVE_FULL;
        idleSinceMs = -1L;
        return Command.ENTER_FULL_DUPLEX;
    }

    public Command onLongPress(long nowMs) {
        if (mode == FloatingMode.HIDDEN || mode == FloatingMode.DRAG) {
            return Command.NONE;
        }
        return Command.SHOW_QUICK_MENU;
    }

    public Command onPatDetected(long nowMs) {
        if (mode == FloatingMode.HIDDEN || mode == FloatingMode.DRAG) {
            return Command.NONE;
        }
        if (mode == FloatingMode.PEEK) {
            mode = FloatingMode.ACTIVE_SHOW;
        }
        if (mode != FloatingMode.ACTIVE_FULL) {
            idleSinceMs = nowMs;
        }
        return Command.PAT_INTERACTION;
    }

    public void onDragStart(long nowMs) {
        if (mode == FloatingMode.HIDDEN) {
            return;
        }
        if (mode != FloatingMode.DRAG) {
            preDragMode = mode;
        }
        mode = FloatingMode.DRAG;
        idleSinceMs = -1L;
    }

    public Command onDragEnd(
            boolean droppedInDismissZone,
            float normalizedCenterX,
            float normalizedCenterY,
            long nowMs) {
        if (mode != FloatingMode.DRAG) {
            return Command.NONE;
        }
        if (droppedInDismissZone) {
            mode = FloatingMode.HIDDEN;
            idleSinceMs = -1L;
            return Command.DISMISSED_TO_HIDDEN;
        }
        edgeSide = normalizedCenterX < 0.5f ? EdgeSide.LEFT : EdgeSide.RIGHT;
        edgeYFraction = clampEdgeYFraction(normalizedCenterY);
        if (preDragMode == FloatingMode.ACTIVE_FULL) {
            mode = FloatingMode.ACTIVE_FULL;
            idleSinceMs = -1L;
        } else {
            mode = FloatingMode.ACTIVE_SHOW;
            idleSinceMs = nowMs;
        }
        return Command.SNAP_TO_EDGE;
    }

    /**
     * Cancels an in-progress drag (e.g. {@code MotionEvent.ACTION_CANCEL} from incoming call or
     * system gesture) without mutating persisted {@code edgeSide}/{@code edgeYFraction}, returning
     * to {@code ACTIVE_FULL} if full-duplex was active or {@code ACTIVE_SHOW} with 3s auto-peek.
     */
    public Command onDragCancel(long nowMs) {
        if (mode != FloatingMode.DRAG) {
            return Command.NONE;
        }
        if (preDragMode == FloatingMode.ACTIVE_FULL) {
            mode = FloatingMode.ACTIVE_FULL;
            idleSinceMs = -1L;
        } else {
            mode = FloatingMode.ACTIVE_SHOW;
            idleSinceMs = nowMs;
        }
        return Command.SNAP_TO_EDGE;
    }

    public Command hideTemporarily() {
        mode = FloatingMode.HIDDEN;
        idleSinceMs = -1L;
        return Command.DISMISSED_TO_HIDDEN;
    }

    public Command restoreFromHidden(long nowMs) {
        if (mode != FloatingMode.HIDDEN) {
            return Command.NONE;
        }
        mode = FloatingMode.PEEK;
        idleSinceMs = -1L;
        return Command.RESTORED_TO_PEEK;
    }

    /**
     * Synchronizes Core duplex mode changes (via voice retreat, Rooms tab, or quick menu).
     */
    public void onDuplexModeSynced(boolean isFullDuplex, long nowMs) {
        if (mode == FloatingMode.HIDDEN) {
            return;
        }
        if (mode == FloatingMode.DRAG) {
            preDragMode = isFullDuplex ? FloatingMode.ACTIVE_FULL : FloatingMode.ACTIVE_HALF;
            return;
        }
        if (isFullDuplex) {
            mode = FloatingMode.ACTIVE_FULL;
            idleSinceMs = -1L;
        } else if (mode == FloatingMode.ACTIVE_FULL) {
            mode = FloatingMode.ACTIVE_HALF;
            idleSinceMs = lastActivityActive ? -1L : nowMs;
        }
    }

    /**
     * Feeds live gateway voice/music activity into the floating state machine.
     * - Automatically slides out from PEEK when wake/speaking/listening/thinking/music begins.
     * - Starts the 3-second auto-peek countdown when activity stops in ACTIVE_HALF / ACTIVE_SHOW.
     */
    public boolean onActivitySignal(boolean voiceActive, boolean musicActive, long nowMs) {
        boolean active = voiceActive || musicActive;
        lastActivityActive = active;
        if (mode == FloatingMode.HIDDEN || mode == FloatingMode.DRAG) {
            return false;
        }
        if (active) {
            idleSinceMs = -1L;
            if (mode == FloatingMode.PEEK) {
                mode = FloatingMode.ACTIVE_SHOW;
                return true;
            }
            return false;
        }
        if ((mode == FloatingMode.ACTIVE_HALF || mode == FloatingMode.ACTIVE_SHOW) && idleSinceMs < 0L) {
            idleSinceMs = nowMs;
        }
        return false;
    }

    /**
     * Checks whether the 3-second idle window has elapsed to smoothly dock back to PEEK.
     */
    public Command tickAutoPeek(long nowMs) {
        if (mode == FloatingMode.ACTIVE_HALF || mode == FloatingMode.ACTIVE_SHOW) {
            if (idleSinceMs >= 0L && (nowMs - idleSinceMs) >= autoPeekIdleMs) {
                mode = FloatingMode.PEEK;
                idleSinceMs = -1L;
                return Command.AUTO_DOCKED_TO_PEEK;
            }
        }
        return Command.NONE;
    }

    /**
     * Pure-JVM pointer gesture recognizer separating TAP, DOUBLE_TAP, LONG_PRESS, DRAG, and PAT.
     */
    public static final class TouchRecognizer {
        private final long doubleTapWindowMs;
        private final long longPressMs;
        private final float dragSlopPx;
        private final boolean patDetectionEnabled;

        private boolean pointerDown = false;
        private boolean dragging = false;
        private boolean longPressFired = false;
        private boolean patFired = false;
        private float downX = 0f;
        private float downY = 0f;
        private float lastX = 0f;
        private float lastY = 0f;
        private long downTimeMs = 0L;

        private boolean pendingSingleTap = false;
        private long lastTapUpMs = 0L;
        private float lastTapX = 0f;
        private float lastTapY = 0f;

        // Phase-B gentle pat oscillation tracker
        private int patDirection = 0;
        private int patReversals = 0;

        public TouchRecognizer() {
            this(DEFAULT_DOUBLE_TAP_WINDOW_MS, DEFAULT_LONG_PRESS_MS, DEFAULT_DRAG_SLOP_PX, false);
        }

        public TouchRecognizer(
                long doubleTapWindowMs,
                long longPressMs,
                float dragSlopPx,
                boolean patDetectionEnabled) {
            this.doubleTapWindowMs = doubleTapWindowMs;
            this.longPressMs = longPressMs;
            this.dragSlopPx = dragSlopPx;
            this.patDetectionEnabled = patDetectionEnabled;
        }

        public boolean hasPendingSingleTap() {
            return pendingSingleTap;
        }

        public boolean isDragging() {
            return dragging;
        }

        public List<PetGestureEvent> onDown(float x, float y, long nowMs) {
            List<PetGestureEvent> events = new ArrayList<PetGestureEvent>(1);
            pointerDown = true;
            dragging = false;
            longPressFired = false;
            patFired = false;
            downX = x;
            downY = y;
            lastX = x;
            lastY = y;
            downTimeMs = nowMs;
            patDirection = 0;
            patReversals = 0;
            return events;
        }

        public List<PetGestureEvent> onMove(float x, float y, boolean inDismissZone, long nowMs) {
            List<PetGestureEvent> events = new ArrayList<PetGestureEvent>(2);
            if (!pointerDown || longPressFired) {
                return events;
            }
            float dxTotal = x - downX;
            float dyTotal = y - downY;
            float distSq = dxTotal * dxTotal + dyTotal * dyTotal;

            if (patDetectionEnabled && !dragging && !patFired) {
                float stepDx = x - lastX;
                if (Math.abs(stepDx) >= 4f && Math.abs(dyTotal) <= dragSlopPx * 1.5f
                        && Math.abs(dxTotal) <= dragSlopPx * 2.5f
                        && (nowMs - downTimeMs) <= DEFAULT_PAT_WINDOW_MS) {
                    int dir = stepDx > 0f ? 1 : -1;
                    if (patDirection != 0 && dir != patDirection) {
                        patReversals++;
                        if (patReversals >= DEFAULT_PAT_REVERSALS) {
                            patFired = true;
                            pendingSingleTap = false;
                            events.add(new PetGestureEvent(PetGestureEvent.Type.PAT, x, y, false, nowMs));
                            lastX = x;
                            lastY = y;
                            return events;
                        }
                    }
                    patDirection = dir;
                }
            }

            if (!dragging && !patFired && distSq >= (dragSlopPx * dragSlopPx)) {
                dragging = true;
                pendingSingleTap = false;
                events.add(new PetGestureEvent(PetGestureEvent.Type.DRAG_START, x, y, inDismissZone, nowMs));
            }
            if (dragging) {
                events.add(new PetGestureEvent(PetGestureEvent.Type.DRAG_MOVE, x, y, inDismissZone, nowMs));
            }
            lastX = x;
            lastY = y;
            return events;
        }

        public List<PetGestureEvent> onUp(float x, float y, boolean inDismissZone, long nowMs) {
            List<PetGestureEvent> events = new ArrayList<PetGestureEvent>(2);
            if (!pointerDown) {
                return events;
            }
            pointerDown = false;
            if (dragging) {
                dragging = false;
                PetGestureEvent.Type endType = inDismissZone
                        ? PetGestureEvent.Type.DRAG_DISMISS
                        : PetGestureEvent.Type.DRAG_END;
                events.add(new PetGestureEvent(endType, x, y, inDismissZone, nowMs));
                return events;
            }
            if (longPressFired || patFired) {
                return events;
            }
            if (pendingSingleTap && (nowMs - lastTapUpMs) <= doubleTapWindowMs) {
                pendingSingleTap = false;
                events.add(new PetGestureEvent(PetGestureEvent.Type.DOUBLE_TAP, x, y, false, nowMs));
                return events;
            }
            pendingSingleTap = true;
            lastTapUpMs = nowMs;
            lastTapX = x;
            lastTapY = y;
            return events;
        }

        public void onCancel() {
            pointerDown = false;
            dragging = false;
            longPressFired = false;
            patFired = false;
            pendingSingleTap = false;
        }

        /**
         * Must be polled/scheduled at {@code downTimeMs + longPressMs} and {@code lastTapUpMs + doubleTapWindowMs}.
         */
        public List<PetGestureEvent> onTimeoutCheck(long nowMs) {
            List<PetGestureEvent> events = new ArrayList<PetGestureEvent>(2);
            if (pointerDown && !dragging && !longPressFired && !patFired
                    && (nowMs - downTimeMs) >= longPressMs) {
                longPressFired = true;
                pendingSingleTap = false;
                events.add(new PetGestureEvent(PetGestureEvent.Type.LONG_PRESS, lastX, lastY, false, nowMs));
            }
            if (pendingSingleTap && !pointerDown && (nowMs - lastTapUpMs) >= doubleTapWindowMs) {
                pendingSingleTap = false;
                events.add(new PetGestureEvent(PetGestureEvent.Type.TAP, lastTapX, lastTapY, false, nowMs));
            }
            return events;
        }
    }

    public static String normalizeVisualMode(String raw) {
        if (raw != null && "pet".equalsIgnoreCase(raw.trim())) {
            return PetConfigStore.VISUAL_MODE_PET;
        }
        return PetConfigStore.VISUAL_MODE_ORB;
    }

    public static String formatEdgeSide(EdgeSide side) {
        return (side == EdgeSide.LEFT) ? "left" : "right";
    }

    public static String describeMode(FloatingMode m) {
        return m != null ? m.name().toLowerCase(Locale.US) : "peek";
    }
}
