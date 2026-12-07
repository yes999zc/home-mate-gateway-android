// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

import homes.mymate.gateway.GatewayConfig;
import homes.mymate.gateway.I18n;
import homes.mymate.gateway.Icons;
import homes.mymate.gateway.UiTheme;

/**
 * Android System Floating Overlay Controller for Home Mate "Xiao Rui" (小瑞).
 *
 * Lifecycle owned by {@link homes.mymate.gateway.GatewayService}:
 * - Non-focus-stealing overlay window ({@code TYPE_APPLICATION_OVERLAY} on API 26+, fallback {@code TYPE_PHONE})
 * - Default edge-docked {@code PEEK} state (left-edge mirrored so Xiao Rui always peeks inward)
 * - Single tap slides out to Half-Duplex (or Direct Full-Duplex per settings); double tap toggles Full-Duplex
 * - Long press opens lightweight quick-action capsule (Full Duplex / Mute / Open App / Hide)
 * - Drag enters {@code DRAG} state & reveals bottom circular {@code ×} dismiss target; notification restores
 * - Auto-slides out on offline wake / TTS / music and auto-docks back to {@code PEEK} after 3s idle
 * - Inward speech bubble subtitle with automatic fade-out (toggleable in Settings)
 * - Orientation & foldable geometry preservation via relative edge fraction clamping
 */
public final class FloatingPetController {

    public interface HostCallback {
        void onTapWakeHalfDuplex();
        void onSetFullDuplex(boolean fullDuplex);
        void onToggleMute();
        void onOpenMainApp();
        void onTemporaryHideChanged(boolean hidden);
        boolean isFullDuplexActive();
        boolean isMuted();
    }

    private static final int PET_SIZE_DP = 68;
    private static final int ACTIVE_EDGE_MARGIN_DP = 12;
    private static final int DISMISS_CIRCLE_DP = 60;
    private static final int DISMISS_BOTTOM_MARGIN_DP = 52;
    private static final long BUBBLE_AUTO_HIDE_MS = 3800L;
    private static final long QUICK_MENU_AUTO_HIDE_MS = 8000L;

    private final Context appContext;
    private final GatewayConfig config;
    private final HostCallback host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final WindowManager windowManager;

    private final PetGesturePolicy gesturePolicy;
    private final PetGesturePolicy.TouchRecognizer touchRecognizer;

    private volatile boolean enabled = false;
    private volatile boolean petWindowAttached = false;
    private boolean dismissWindowAttached = false;
    private boolean quickMenuAttached = false;
    private boolean bubbleWindowAttached = false;

    private FrameLayout petContainer;
    private volatile PetSpriteView petSpriteView;
    private WindowManager.LayoutParams petParams;

    private LinearLayout dismissContainer;
    private FrameLayout dismissCircle;
    private TextView dismissLabel;
    private WindowManager.LayoutParams dismissParams;
    private boolean dismissHighlighted = false;

    private LinearLayout quickMenuView;
    private WindowManager.LayoutParams quickMenuParams;

    private TextView bubbleView;
    private WindowManager.LayoutParams bubbleParams;

    private ValueAnimator slideAnimator;

    // Cached screen metrics
    private int screenWidthPx = 1080;
    private int screenHeightPx = 2200;
    private int topInsetPx = 72;
    private int bottomInsetPx = 96;
    private int petSizePx = 192;

    // Drag tracking
    private float dragStartRawX = 0f;
    private float dragStartRawY = 0f;
    private int dragStartWinX = 0;
    private int dragStartWinY = 0;

    // Latest gateway telemetry snapshot for arbitration
    private boolean lastConnected = false;
    private boolean lastMuted = false;
    private String lastAssistantState = "idle";
    private boolean lastMusicActive = false;
    private PetDirective activeInteraction = null;
    private PetDirective activeCoreDirective = null;
    private String lastBubbleRendered = "";
    private long pendingDuplexSyncIgnoreUntilMs = 0L;
    private boolean pendingDuplexExpected = false;
    private final int[] tmpDismissLoc = new int[2];

    private final Runnable gestureTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!enabled || !petWindowAttached) {
                return;
            }
            handleGestureEvents(touchRecognizer.onTimeoutCheck(SystemClock.uptimeMillis()));
        }
    };

    private final Runnable autoPeekRunnable = new Runnable() {
        @Override
        public void run() {
            if (!enabled || !petWindowAttached) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            PetGesturePolicy.Command cmd = gesturePolicy.tickAutoPeek(now);
            if (cmd == PetGesturePolicy.Command.AUTO_DOCKED_TO_PEEK) {
                hideQuickMenu();
                animatePetToTargetPosition(true);
                refreshVisualStateNow();
            } else if (gesturePolicy.isSlidOut() && gesturePolicy.getIdleSinceMs() >= 0L) {
                long remaining = gesturePolicy.getAutoPeekIdleMs() - (now - gesturePolicy.getIdleSinceMs());
                mainHandler.postDelayed(this, Math.max(120L, remaining));
            }
        }
    };

    private final Runnable hideBubbleRunnable = new Runnable() {
        @Override
        public void run() {
            removeBubbleWindow();
        }
    };

    private final Runnable hideQuickMenuRunnable = new Runnable() {
        @Override
        public void run() {
            hideQuickMenu();
        }
    };

    private final Runnable directiveExpiryRunnable = new Runnable() {
        @Override
        public void run() {
            if (!enabled || !petWindowAttached) {
                return;
            }
            refreshVisualStateNow();
            scheduleDirectiveExpiryIfNeeded(monotonicNowMs());
        }
    };

    public FloatingPetController(Context context, GatewayConfig config, HostCallback host) {
        this.appContext = context.getApplicationContext();
        this.config = config;
        this.host = host;
        this.windowManager = (WindowManager) appContext.getSystemService(Context.WINDOW_SERVICE);
        this.gesturePolicy = new PetGesturePolicy(
                PetGesturePolicy.EdgeSide.fromId(config.getFloatingPetEdgeSide()),
                config.getFloatingPetEdgeYFraction(),
                PetGesturePolicy.DEFAULT_AUTO_PEEK_IDLE_MS);
        float slopPx = Math.max(10f, dp(10));
        this.touchRecognizer = new PetGesturePolicy.TouchRecognizer(
                PetGesturePolicy.DEFAULT_DOUBLE_TAP_WINDOW_MS,
                PetGesturePolicy.DEFAULT_LONG_PRESS_MS,
                slopPx,
                false);
        refreshDisplayMetrics();
    }

    public static boolean canDrawOverlays(Context context) {
        if (context == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                return Settings.canDrawOverlays(context.getApplicationContext());
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isAttached() {
        return enabled && petWindowAttached;
    }

    public boolean isTemporarilyHidden() {
        return gesturePolicy.isHidden();
    }

    public void setEnabled(final boolean shouldEnable) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (shouldEnable) {
                    enableInternal();
                } else {
                    disableInternal();
                }
            }
        });
    }

    public void restoreFromHidden() {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (!gesturePolicy.isHidden() && enabled && petWindowAttached) {
                    return;
                }
                enableInternal();
            }
        });
    }

    public void onTelemetryUpdated(
            final boolean connected,
            final boolean muted,
            final String assistantState,
            final boolean musicActive,
            final boolean fullDuplex) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                lastConnected = connected;
                lastMuted = muted;
                lastAssistantState = assistantState != null ? assistantState : "idle";
                lastMusicActive = musicActive;

                if (!enabled) {
                    return;
                }
                long now = SystemClock.uptimeMillis();
                boolean wasPeeking = gesturePolicy.isPeeking();
                if (now < pendingDuplexSyncIgnoreUntilMs) {
                    if (fullDuplex == pendingDuplexExpected) {
                        pendingDuplexSyncIgnoreUntilMs = 0L;
                        gesturePolicy.onDuplexModeSynced(fullDuplex, now);
                    }
                } else {
                    gesturePolicy.onDuplexModeSynced(fullDuplex, now);
                }
                boolean voiceActive = isVoiceActiveState(lastAssistantState);
                boolean slidOut = gesturePolicy.onActivitySignal(voiceActive, musicActive, now)
                        || (wasPeeking && !gesturePolicy.isPeeking());

                if (!petWindowAttached) {
                    return;
                }
                if (slidOut) {
                    animatePetToTargetPosition(true);
                }
                scheduleAutoPeekCheckIfNeeded();
                refreshVisualStateNow();

                // Lightweight listening/thinking status bubble if enabled and no reply bubble is showing
                if (config.isFloatingPetBubbleEnabled() && !gesturePolicy.isDragging() && !gesturePolicy.isHidden()) {
                    if ("listening".equalsIgnoreCase(lastAssistantState) || "hearing".equalsIgnoreCase(lastAssistantState)) {
                        if (!bubbleWindowAttached) {
                            showBubbleInternal(tr("pet_bubble_listening"), 2400L);
                        }
                    } else if ("thinking".equalsIgnoreCase(lastAssistantState)) {
                        showBubbleInternal(tr("pet_bubble_thinking"), 3000L);
                    }
                }
            }
        });
    }

    public void onLiveAudioEnergy(double rmsDbfs, double bassDbfs, boolean isMusic) {
        PetSpriteView view = petSpriteView;
        if (view != null && enabled && petWindowAttached) {
            view.setLiveAudioEnergy(rmsDbfs, bassDbfs, isMusic);
        }
    }

    public void showTranscriptBubble(final String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        final String clean = text.trim().replace('\n', ' ');
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (!enabled || !petWindowAttached || !config.isFloatingPetBubbleEnabled()
                        || gesturePolicy.isHidden() || gesturePolicy.isDragging()) {
                    return;
                }
                if (clean.equals(lastBubbleRendered) && bubbleWindowAttached) {
                    return;
                }
                lastBubbleRendered = clean;
                showBubbleInternal(clean, BUBBLE_AUTO_HIDE_MS);
            }
        });
    }

    public void clearPendingDuplexChange() {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                pendingDuplexSyncIgnoreUntilMs = 0L;
            }
        });
    }

    public void applyCoreDirective(final PetDirective directive) {
        final long receiptWallNowMs = System.currentTimeMillis();
        final long receiptMonoNowMs = monotonicNowMs();
        final PetDirective anchored = PetDirective.reanchorToMonotonic(
                directive, receiptWallNowMs, receiptMonoNowMs);
        runOnMain(new Runnable() {
            @Override
            public void run() {
                activeCoreDirective = anchored;
                if (!enabled || !petWindowAttached || gesturePolicy.isHidden()) {
                    return;
                }
                long monoNow = monotonicNowMs();
                if (anchored != null && !anchored.isExpired(monoNow)
                        && !anchored.bubbleText.isEmpty() && config.isFloatingPetBubbleEnabled()) {
                    showBubbleInternal(anchored.bubbleText, Math.min(6000L, Math.max(2500L, anchored.ttlMs)));
                }
                refreshVisualStateNow();
                scheduleDirectiveExpiryIfNeeded(monoNow);
            }
        });
    }

    public void onConfigChangedFromUi() {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (!config.isFloatingPetBubbleEnabled()) {
                    removeBubbleWindow();
                }
            }
        });
    }

    public void onConfigurationChanged(final Configuration newConfig) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                refreshDisplayMetrics();
                if (!enabled || !petWindowAttached) {
                    return;
                }
                hideQuickMenu();
                removeBubbleWindow();
                cancelSlideAnimation();
                positionPetImmediately();
                refreshVisualStateNow();
            }
        });
    }

    public void destroy() {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                disableInternal();
            }
        });
    }

    private void enableInternal() {
        if (!AssetPetSkinProvider.isPetFeatureAvailable(appContext) || !canDrawOverlays(appContext)) {
            disableInternal();
            return;
        }
        if (enabled) {
            boolean wasHidden = gesturePolicy.isHidden();
            if (wasHidden) {
                gesturePolicy.restoreFromHidden(SystemClock.uptimeMillis());
            }
            attachPetWindowIfNeeded();
            if (!petWindowAttached) {
                enabled = false;
                if (wasHidden) {
                    gesturePolicy.hideTemporarily();
                }
                return;
            }
            if (wasHidden) {
                positionPetImmediately();
            }
            refreshVisualStateNow();
            scheduleDirectiveExpiryIfNeeded(monotonicNowMs());
            if (wasHidden && host != null) {
                host.onTemporaryHideChanged(false);
            }
            return;
        }
        enabled = true;
        refreshDisplayMetrics();
        boolean wasHidden = gesturePolicy.isHidden();
        if (wasHidden) {
            gesturePolicy.restoreFromHidden(SystemClock.uptimeMillis());
        }
        attachPetWindowIfNeeded();
        if (!petWindowAttached) {
            enabled = false;
            if (wasHidden) {
                gesturePolicy.hideTemporarily();
            }
            return;
        }
        positionPetImmediately();
        refreshVisualStateNow();
        scheduleDirectiveExpiryIfNeeded(monotonicNowMs());
        if (host != null) {
            host.onTemporaryHideChanged(false);
        }
    }

    private void disableInternal() {
        boolean wasEnabled = enabled;
        boolean wasHidden = isTemporarilyHidden();
        enabled = false;
        mainHandler.removeCallbacks(gestureTimeoutRunnable);
        mainHandler.removeCallbacks(autoPeekRunnable);
        mainHandler.removeCallbacks(hideBubbleRunnable);
        mainHandler.removeCallbacks(hideQuickMenuRunnable);
        mainHandler.removeCallbacks(directiveExpiryRunnable);
        cancelSlideAnimation();
        hideQuickMenu();
        removeBubbleWindow();
        removeDismissWindow();
        detachPetWindow();
        if (wasEnabled && wasHidden && host != null) {
            host.onTemporaryHideChanged(false);
        }
    }

    private void attachPetWindowIfNeeded() {
        if (petWindowAttached || windowManager == null || !canDrawOverlays(appContext)) {
            return;
        }
        petSizePx = dp(PET_SIZE_DP);
        petContainer = new FrameLayout(appContext);
        petContainer.setBackgroundColor(Color.TRANSPARENT);

        petSpriteView = new PetSpriteView(appContext);
        petContainer.addView(petSpriteView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        petContainer.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                return handlePetTouch(event);
            }
        });

        petParams = createOverlayLayoutParams(
                petSizePx,
                petSizePx,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        petParams.gravity = Gravity.TOP | Gravity.LEFT;
        petParams.x = computeTargetWindowX();
        petParams.y = computeTargetWindowY();

        try {
            windowManager.addView(petContainer, petParams);
            petWindowAttached = true;
        } catch (Throwable ignored) {
            petWindowAttached = false;
            if (petSpriteView != null) {
                petSpriteView.release();
                petSpriteView = null;
            }
            petContainer = null;
        }
    }

    private void detachPetWindow() {
        if (petWindowAttached && windowManager != null && petContainer != null) {
            try {
                windowManager.removeView(petContainer);
            } catch (Throwable ignored) {
            }
        }
        petWindowAttached = false;
        if (petSpriteView != null) {
            petSpriteView.release();
            petSpriteView = null;
        }
        petContainer = null;
        petParams = null;
    }

    private boolean handlePetTouch(MotionEvent event) {
        if (!enabled || !petWindowAttached || petParams == null) {
            return false;
        }
        long now = SystemClock.uptimeMillis();
        float rawX = event.getRawX();
        float rawY = event.getRawY();

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                cancelSlideAnimation();
                hideQuickMenu();
                dragStartRawX = rawX;
                dragStartRawY = rawY;
                dragStartWinX = petParams.x;
                dragStartWinY = petParams.y;
                touchRecognizer.onDown(rawX, rawY, now);
                mainHandler.removeCallbacks(gestureTimeoutRunnable);
                mainHandler.postDelayed(gestureTimeoutRunnable, PetGesturePolicy.DEFAULT_LONG_PRESS_MS + 10L);
                return true;

            case MotionEvent.ACTION_MOVE: {
                boolean inDismiss = isInDismissZone(rawX, rawY);
                List<PetGestureEvent> events = touchRecognizer.onMove(rawX, rawY, inDismiss, now);
                if (touchRecognizer.isDragging()) {
                    mainHandler.removeCallbacks(gestureTimeoutRunnable);
                    int nextX = Math.round(dragStartWinX + (rawX - dragStartRawX));
                    int nextY = Math.round(dragStartWinY + (rawY - dragStartRawY));
                    nextX = Math.max(-petSizePx / 4, Math.min(screenWidthPx - (petSizePx * 3) / 4, nextX));
                    int maxDragY = Math.max(topInsetPx / 2, screenHeightPx - petSizePx / 2);
                    nextY = Math.max(topInsetPx / 2, Math.min(maxDragY, nextY));
                    petParams.x = nextX;
                    petParams.y = nextY;
                    updateWindowLayoutSafe(petContainer, petParams);
                    updateDismissHighlight(inDismiss);
                }
                handleGestureEvents(events);
                return true;
            }

            case MotionEvent.ACTION_UP: {
                boolean inDismiss = isInDismissZone(rawX, rawY);
                List<PetGestureEvent> events = touchRecognizer.onUp(rawX, rawY, inDismiss, now);
                mainHandler.removeCallbacks(gestureTimeoutRunnable);
                if (touchRecognizer.hasPendingSingleTap()) {
                    mainHandler.postDelayed(gestureTimeoutRunnable, PetGesturePolicy.DEFAULT_DOUBLE_TAP_WINDOW_MS + 10L);
                }
                handleGestureEvents(events);
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                mainHandler.removeCallbacks(gestureTimeoutRunnable);
                touchRecognizer.onCancel();
                if (gesturePolicy.isDragging()) {
                    removeDismissWindow();
                    gesturePolicy.onDragCancel(now);
                    animatePetToTargetPosition(true);
                    scheduleAutoPeekCheckIfNeeded();
                    refreshVisualStateNow();
                } else {
                    // Recover any slide animation that ACTION_DOWN cancelled mid-flight
                    animatePetToTargetPosition(true);
                }
                return true;

            default:
                return false;
        }
    }

    private void handleGestureEvents(List<PetGestureEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        for (PetGestureEvent ev : events) {
            switch (ev.type) {
                case TAP: {
                    PetGesturePolicy.TapAction tapAction = PetGesturePolicy.TapAction.fromId(config.getFloatingPetTapAction());
                    PetGesturePolicy.Command cmd = gesturePolicy.onSingleTap(tapAction, now);
                    animatePetToTargetPosition(true);
                    scheduleAutoPeekCheckIfNeeded();
                    refreshVisualStateNow();
                    if (cmd == PetGesturePolicy.Command.ENTER_FULL_DUPLEX) {
                        notePendingDuplexChange(true, now);
                        if (host != null) {
                            host.onSetFullDuplex(true);
                            host.onTapWakeHalfDuplex();
                        }
                    } else if (cmd == PetGesturePolicy.Command.WAKE_HALF_DUPLEX) {
                        if (host != null) {
                            host.onTapWakeHalfDuplex();
                        }
                    }
                    break;
                }
                case DOUBLE_TAP: {
                    PetGesturePolicy.Command cmd = gesturePolicy.onDoubleTap(now);
                    animatePetToTargetPosition(true);
                    scheduleAutoPeekCheckIfNeeded();
                    refreshVisualStateNow();
                    if (cmd == PetGesturePolicy.Command.ENTER_FULL_DUPLEX) {
                        notePendingDuplexChange(true, now);
                        if (host != null) {
                            host.onSetFullDuplex(true);
                        }
                    } else if (cmd == PetGesturePolicy.Command.EXIT_FULL_DUPLEX) {
                        notePendingDuplexChange(false, now);
                        if (host != null) {
                            host.onSetFullDuplex(false);
                        }
                    }
                    break;
                }
                case LONG_PRESS: {
                    if (gesturePolicy.onLongPress(now) == PetGesturePolicy.Command.SHOW_QUICK_MENU) {
                        if (petContainer != null) {
                            petContainer.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                        }
                        showQuickMenu();
                    }
                    break;
                }
                case DRAG_START: {
                    hideQuickMenu();
                    removeBubbleWindow();
                    gesturePolicy.onDragStart(now);
                    showDismissWindow();
                    refreshVisualStateNow();
                    break;
                }
                case DRAG_MOVE:
                    break;
                case DRAG_END: {
                    removeDismissWindow();
                    float normX = (petParams != null ? (petParams.x + petSizePx * 0.5f) : ev.x) / Math.max(1f, screenWidthPx);
                    float normY = (petParams != null ? (petParams.y + petSizePx * 0.5f) : ev.y) / Math.max(1f, screenHeightPx);
                    gesturePolicy.onDragEnd(false, normX, normY, now);
                    config.setFloatingPetEdgeSide(gesturePolicy.getEdgeSide().id);
                    config.setFloatingPetEdgeYFraction(gesturePolicy.getEdgeYFraction());
                    animatePetToTargetPosition(true);
                    scheduleAutoPeekCheckIfNeeded();
                    refreshVisualStateNow();
                    break;
                }
                case DRAG_DISMISS: {
                    removeDismissWindow();
                    gesturePolicy.onDragEnd(true, 0.5f, 0.9f, now);
                    enterTemporaryHiddenState();
                    break;
                }
                case PAT: {
                    gesturePolicy.onPatDetected(now);
                    long monoNow = monotonicNowMs();
                    activeInteraction = new PetDirective(
                            "happy", "pat", "", 2200L, 10, monoNow, PetDirective.SOURCE_INTERACTION);
                    animatePetToTargetPosition(true);
                    scheduleAutoPeekCheckIfNeeded();
                    refreshVisualStateNow();
                    scheduleDirectiveExpiryIfNeeded(monoNow);
                    break;
                }
            }
        }
    }

    private void enterTemporaryHiddenState() {
        enabled = false;
        mainHandler.removeCallbacks(gestureTimeoutRunnable);
        mainHandler.removeCallbacks(autoPeekRunnable);
        mainHandler.removeCallbacks(hideBubbleRunnable);
        mainHandler.removeCallbacks(hideQuickMenuRunnable);
        mainHandler.removeCallbacks(directiveExpiryRunnable);
        hideQuickMenu();
        removeBubbleWindow();
        removeDismissWindow();
        cancelSlideAnimation();
        detachPetWindow();
        Toast.makeText(appContext, tr("pet_toast_hidden"), Toast.LENGTH_SHORT).show();
        if (host != null) {
            host.onTemporaryHideChanged(true);
        }
    }

    private void refreshVisualStateNow() {
        if (petSpriteView == null || !petWindowAttached) {
            return;
        }
        long monoNow = monotonicNowMs();
        if (activeInteraction != null && activeInteraction.isExpired(monoNow)) {
            activeInteraction = null;
        }
        if (activeCoreDirective != null && activeCoreDirective.isExpired(monoNow)) {
            activeCoreDirective = null;
        }
        PetStateArbitrator.Result res = PetStateArbitrator.arbitrate(new PetStateArbitrator.Input(
                gesturePolicy.isDragging(),
                lastConnected,
                lastMuted,
                lastAssistantState,
                lastMusicActive,
                false,
                gesturePolicy.isPeeking(),
                activeInteraction,
                activeCoreDirective,
                monoNow));

        boolean isLeftEdge = gesturePolicy.getEdgeSide() == PetGesturePolicy.EdgeSide.LEFT;
        boolean flushPeek = (res.visualState == PetVisualState.PEEK);
        petSpriteView.setMirroredForLeftEdge(isLeftEdge);
        if (flushPeek) {
            petSpriteView.setEdgeFlushAlignment(isLeftEdge
                    ? PetSpriteView.ALIGN_FLUSH_LEFT
                    : PetSpriteView.ALIGN_FLUSH_RIGHT);
        } else {
            petSpriteView.setEdgeFlushAlignment(PetSpriteView.ALIGN_CENTER);
        }
        petSpriteView.setVisualState(res.visualState);
    }

    private void scheduleDirectiveExpiryIfNeeded(long monoNowMs) {
        mainHandler.removeCallbacks(directiveExpiryRunnable);
        if (!enabled || !petWindowAttached) {
            return;
        }
        long delayMs = PetDirective.nextExpiryDelayMs(activeInteraction, activeCoreDirective, monoNowMs);
        if (delayMs >= 0L) {
            mainHandler.postDelayed(directiveExpiryRunnable, Math.max(20L, delayMs + 20L));
        }
    }

    private void scheduleAutoPeekCheckIfNeeded() {
        mainHandler.removeCallbacks(autoPeekRunnable);
        if (!enabled || !petWindowAttached) {
            return;
        }
        if ((gesturePolicy.getMode() == PetGesturePolicy.FloatingMode.ACTIVE_HALF
                || gesturePolicy.getMode() == PetGesturePolicy.FloatingMode.ACTIVE_SHOW)
                && gesturePolicy.getIdleSinceMs() >= 0L) {
            long elapsed = SystemClock.uptimeMillis() - gesturePolicy.getIdleSinceMs();
            long delay = Math.max(80L, gesturePolicy.getAutoPeekIdleMs() - elapsed);
            mainHandler.postDelayed(autoPeekRunnable, delay);
        }
    }

    private int computeTargetWindowX() {
        boolean isLeft = gesturePolicy.getEdgeSide() == PetGesturePolicy.EdgeSide.LEFT;
        if (gesturePolicy.isPeeking()) {
            return isLeft ? 0 : Math.max(0, screenWidthPx - petSizePx);
        }
        int margin = dp(ACTIVE_EDGE_MARGIN_DP);
        return isLeft ? margin : Math.max(0, screenWidthPx - petSizePx - margin);
    }

    private int computeTargetWindowY() {
        return PetGesturePolicy.computeClampedWindowY(
                gesturePolicy.getEdgeYFraction(),
                screenHeightPx,
                petSizePx,
                topInsetPx,
                bottomInsetPx);
    }

    private void positionPetImmediately() {
        if (!petWindowAttached || petParams == null || petContainer == null) {
            return;
        }
        petParams.x = computeTargetWindowX();
        petParams.y = computeTargetWindowY();
        updateWindowLayoutSafe(petContainer, petParams);
    }

    private void animatePetToTargetPosition(boolean animate) {
        if (!petWindowAttached || petParams == null || petContainer == null) {
            return;
        }
        final int targetX = computeTargetWindowX();
        final int targetY = computeTargetWindowY();
        if (!animate) {
            petParams.x = targetX;
            petParams.y = targetY;
            updateWindowLayoutSafe(petContainer, petParams);
            return;
        }
        cancelSlideAnimation();
        final int startX = petParams.x;
        final int startY = petParams.y;
        if (startX == targetX && startY == targetY) {
            return;
        }
        slideAnimator = ValueAnimator.ofFloat(0f, 1f);
        slideAnimator.setDuration(220L);
        slideAnimator.setInterpolator(new DecelerateInterpolator());
        slideAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                if (!petWindowAttached || petParams == null || petContainer == null) {
                    return;
                }
                float f = ((Float) animation.getAnimatedValue()).floatValue();
                petParams.x = Math.round(startX + (targetX - startX) * f);
                petParams.y = Math.round(startY + (targetY - startY) * f);
                updateWindowLayoutSafe(petContainer, petParams);
                repositionBubbleIfAttached();
            }
        });
        slideAnimator.start();
    }

    private void cancelSlideAnimation() {
        if (slideAnimator != null) {
            try {
                slideAnimator.cancel();
            } catch (Throwable ignored) {
            }
            slideAnimator = null;
        }
    }

    // =========================================================================
    // Bottom Circular × Dismiss Target Window (visible only during DRAG)
    // =========================================================================

    private void showDismissWindow() {
        if (dismissWindowAttached || windowManager == null) {
            return;
        }
        dismissHighlighted = false;
        dismissContainer = new LinearLayout(appContext);
        dismissContainer.setOrientation(LinearLayout.VERTICAL);
        dismissContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        dismissContainer.setPadding(dp(12), dp(8), dp(12), dp(8));

        int circlePx = dp(DISMISS_CIRCLE_DP);
        dismissCircle = new FrameLayout(appContext);
        dismissCircle.setBackground(UiTheme.pill(Color.parseColor("#D81C1C1E"), Color.parseColor("#55FFFFFF"), dp(1)));
        ImageView ivClose = new ImageView(appContext);
        int iconSz = dp(24);
        ivClose.setImageDrawable(Icons.of(Icons.Name.CLOSE, Color.WHITE, iconSz));
        dismissCircle.addView(ivClose, new FrameLayout.LayoutParams(iconSz, iconSz, Gravity.CENTER));
        dismissContainer.addView(dismissCircle, new LinearLayout.LayoutParams(circlePx, circlePx));

        dismissLabel = new TextView(appContext);
        dismissLabel.setText(tr("pet_dismiss_hint"));
        dismissLabel.setTextColor(Color.parseColor("#E6FFFFFF"));
        dismissLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        dismissLabel.setBackground(UiTheme.pill(Color.parseColor("#A8000000"), 0, 0));
        dismissLabel.setPadding(dp(10), dp(3), dp(10), dp(3));
        LinearLayout.LayoutParams lblLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lblLp.topMargin = dp(8);
        dismissContainer.addView(dismissLabel, lblLp);

        dismissParams = createOverlayLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        dismissParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        dismissParams.y = dp(DISMISS_BOTTOM_MARGIN_DP);
        dismissParams.alpha = resolveSafeUntrustedTouchAlpha();

        try {
            windowManager.addView(dismissContainer, dismissParams);
            dismissWindowAttached = true;
        } catch (Throwable ignored) {
            dismissWindowAttached = false;
            dismissContainer = null;
        }
    }

    private void updateDismissHighlight(boolean highlighted) {
        if (!dismissWindowAttached || dismissCircle == null || highlighted == dismissHighlighted) {
            return;
        }
        dismissHighlighted = highlighted;
        dismissCircle.setBackground(UiTheme.pill(
                highlighted ? Color.parseColor("#EEFF453A") : Color.parseColor("#D81C1C1E"),
                highlighted ? Color.WHITE : Color.parseColor("#55FFFFFF"),
                dp(1)));
        float scale = highlighted ? 1.15f : 1.0f;
        dismissCircle.animate().scaleX(scale).scaleY(scale).setDuration(120L).start();
        if (highlighted) {
            dismissCircle.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        }
    }

    private void removeDismissWindow() {
        if (dismissCircle != null) {
            try {
                dismissCircle.animate().cancel();
            } catch (Throwable ignored) {
            }
        }
        if (dismissWindowAttached && windowManager != null && dismissContainer != null) {
            try {
                windowManager.removeView(dismissContainer);
            } catch (Throwable ignored) {
            }
        }
        dismissWindowAttached = false;
        dismissHighlighted = false;
        dismissContainer = null;
        dismissCircle = null;
        dismissLabel = null;
        dismissParams = null;
    }

    private void notePendingDuplexChange(boolean expectedFull, long nowMs) {
        pendingDuplexExpected = expectedFull;
        pendingDuplexSyncIgnoreUntilMs = nowMs + 3000L;
    }

    private boolean isInDismissZone(float rawX, float rawY) {
        float targetX = screenWidthPx * 0.5f;
        float targetY = screenHeightPx - dp(DISMISS_BOTTOM_MARGIN_DP) - dp(DISMISS_CIRCLE_DP) * 0.5f - dp(28);
        if (dismissWindowAttached && dismissCircle != null && dismissCircle.getWidth() > 0) {
            dismissCircle.getLocationOnScreen(tmpDismissLoc);
            if (tmpDismissLoc[0] > 0 || tmpDismissLoc[1] > 0) {
                targetX = tmpDismissLoc[0] + dismissCircle.getWidth() * 0.5f;
                targetY = tmpDismissLoc[1] + dismissCircle.getHeight() * 0.5f;
            }
        }
        float dx = rawX - targetX;
        float dy = rawY - targetY;
        float radius = dp(72);
        return (dx * dx + dy * dy) <= (radius * radius);
    }

    // =========================================================================
    // Long-Press Quick Action Capsule Window
    // =========================================================================

    private void showQuickMenu() {
        hideQuickMenu();
        if (!enabled || !petWindowAttached || windowManager == null || petParams == null) {
            return;
        }
        UiTheme.Palette p = UiTheme.resolve(appContext, config.getThemeMode());
        boolean fullDuplex = host != null && host.isFullDuplexActive();
        boolean muted = host != null && host.isMuted();

        quickMenuView = new LinearLayout(appContext);
        quickMenuView.setOrientation(LinearLayout.VERTICAL);
        quickMenuView.setBackground(UiTheme.roundedRect(
                p.isLight ? Color.parseColor("#F5FFFFFF") : Color.parseColor("#F01C1C1E"),
                p.borderSubtle,
                dp(16),
                UiTheme.hairlinePx(appContext)));
        quickMenuView.setPadding(dp(6), dp(6), dp(6), dp(6));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            quickMenuView.setElevation(dp(8));
        }

        addQuickMenuItem(quickMenuView, p,
                fullDuplex ? tr("pet_menu_half_duplex") : tr("pet_menu_full_duplex"),
                fullDuplex ? p.accent : p.textPrimary,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        hideQuickMenu();
                        boolean targetFull = !(host != null && host.isFullDuplexActive());
                        long now = SystemClock.uptimeMillis();
                        notePendingDuplexChange(targetFull, now);
                        gesturePolicy.onDuplexModeSynced(targetFull, now);
                        animatePetToTargetPosition(true);
                        scheduleAutoPeekCheckIfNeeded();
                        refreshVisualStateNow();
                        if (host != null) {
                            host.onSetFullDuplex(targetFull);
                        }
                    }
                });
        quickMenuView.addView(UiTheme.hairlineDivider(appContext, p));

        addQuickMenuItem(quickMenuView, p,
                muted ? tr("pet_menu_unmute") : tr("pet_menu_mute"),
                muted ? p.destructive : p.textPrimary,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        hideQuickMenu();
                        if (host != null) {
                            host.onToggleMute();
                        }
                    }
                });
        quickMenuView.addView(UiTheme.hairlineDivider(appContext, p));

        addQuickMenuItem(quickMenuView, p,
                tr("pet_menu_open_app"),
                p.textPrimary,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        hideQuickMenu();
                        if (host != null) {
                            host.onOpenMainApp();
                        }
                    }
                });
        quickMenuView.addView(UiTheme.hairlineDivider(appContext, p));

        addQuickMenuItem(quickMenuView, p,
                tr("pet_menu_hide"),
                p.textSecondary,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        hideQuickMenu();
                        gesturePolicy.hideTemporarily();
                        enterTemporaryHiddenState();
                    }
                });

        quickMenuView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                    hideQuickMenu();
                    return true;
                }
                return false;
            }
        });

        int menuW = dp(148);
        int estMenuH = dp(186);
        boolean isLeft = gesturePolicy.getEdgeSide() == PetGesturePolicy.EdgeSide.LEFT;
        int x = isLeft
                ? Math.min(screenWidthPx - menuW - dp(12), petParams.x + petSizePx + dp(8))
                : Math.max(dp(12), petParams.x - menuW - dp(8));
        int maxMenuY = Math.max(topInsetPx, screenHeightPx - estMenuH - bottomInsetPx);
        int y = Math.max(topInsetPx, Math.min(maxMenuY, petParams.y - dp(24)));

        quickMenuParams = createOverlayLayoutParams(
                menuW,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH);
        quickMenuParams.gravity = Gravity.TOP | Gravity.LEFT;
        quickMenuParams.x = x;
        quickMenuParams.y = y;

        try {
            windowManager.addView(quickMenuView, quickMenuParams);
            quickMenuAttached = true;
            mainHandler.removeCallbacks(hideQuickMenuRunnable);
            mainHandler.postDelayed(hideQuickMenuRunnable, QUICK_MENU_AUTO_HIDE_MS);
        } catch (Throwable ignored) {
            quickMenuAttached = false;
            quickMenuView = null;
        }
    }

    private void addQuickMenuItem(
            LinearLayout parent,
            UiTheme.Palette p,
            String label,
            int textColor,
            View.OnClickListener onClick) {
        TextView tv = new TextView(appContext);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(dp(14), dp(11), dp(14), dp(11));
        tv.setBackground(UiTheme.rippleRoundedRect(p, Color.TRANSPARENT, 0, dp(10), 0));
        tv.setClickable(true);
        tv.setOnClickListener(onClick);
        parent.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void hideQuickMenu() {
        mainHandler.removeCallbacks(hideQuickMenuRunnable);
        if (quickMenuAttached && windowManager != null && quickMenuView != null) {
            try {
                windowManager.removeView(quickMenuView);
            } catch (Throwable ignored) {
            }
        }
        quickMenuAttached = false;
        quickMenuView = null;
        quickMenuParams = null;
    }

    // =========================================================================
    // Inward Speech Bubble Window (Auto-Fade)
    // =========================================================================

    private void showBubbleInternal(String text, long durationMs) {
        if (!enabled || !petWindowAttached || windowManager == null || petParams == null) {
            return;
        }
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        UiTheme.Palette p = UiTheme.resolve(appContext, config.getThemeMode());
        int maxBubbleW = Math.min(dp(220), Math.max(dp(120), screenWidthPx - petSizePx - dp(36)));

        if (!bubbleWindowAttached || bubbleView == null) {
            bubbleView = new TextView(appContext);
            bubbleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            bubbleView.setMaxLines(3);
            bubbleView.setEllipsize(TextUtils.TruncateAt.END);
            bubbleView.setMaxWidth(maxBubbleW);
            bubbleView.setPadding(dp(12), dp(8), dp(12), dp(8));
            bubbleView.setBackground(UiTheme.roundedRect(
                    p.isLight ? Color.parseColor("#F4FFFFFF") : Color.parseColor("#EB1C1C1E"),
                    p.borderSubtle,
                    dp(14),
                    UiTheme.hairlinePx(appContext)));
            bubbleView.setTextColor(p.textPrimary);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                bubbleView.setElevation(dp(4));
            }
            bubbleParams = createOverlayLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            bubbleParams.gravity = Gravity.TOP | Gravity.LEFT;
            bubbleParams.alpha = resolveSafeUntrustedTouchAlpha();
            bubbleView.setText(text);
            computeBubblePosition(maxBubbleW);
            try {
                windowManager.addView(bubbleView, bubbleParams);
                bubbleWindowAttached = true;
            } catch (Throwable ignored) {
                bubbleWindowAttached = false;
                bubbleView = null;
                return;
            }
        } else {
            bubbleView.setTextColor(p.textPrimary);
            bubbleView.setBackground(UiTheme.roundedRect(
                    p.isLight ? Color.parseColor("#F4FFFFFF") : Color.parseColor("#EB1C1C1E"),
                    p.borderSubtle,
                    dp(14),
                    UiTheme.hairlinePx(appContext)));
            bubbleView.setMaxWidth(maxBubbleW);
            bubbleView.setText(text);
            computeBubblePosition(maxBubbleW);
            updateWindowLayoutSafe(bubbleView, bubbleParams);
        }

        mainHandler.removeCallbacks(hideBubbleRunnable);
        mainHandler.postDelayed(hideBubbleRunnable, Math.max(1500L, durationMs));
    }

    private void repositionBubbleIfAttached() {
        if (!bubbleWindowAttached || bubbleView == null || bubbleParams == null || petParams == null) {
            return;
        }
        int maxBubbleW = Math.min(dp(220), Math.max(dp(120), screenWidthPx - petSizePx - dp(36)));
        computeBubblePosition(maxBubbleW);
        updateWindowLayoutSafe(bubbleView, bubbleParams);
    }

    private void computeBubblePosition(int maxBubbleW) {
        if (bubbleParams == null || petParams == null || bubbleView == null) {
            return;
        }
        int specW = View.MeasureSpec.makeMeasureSpec(maxBubbleW, View.MeasureSpec.AT_MOST);
        int specH = View.MeasureSpec.makeMeasureSpec(dp(120), View.MeasureSpec.AT_MOST);
        bubbleView.measure(specW, specH);
        int bw = Math.min(maxBubbleW, Math.max(dp(64), bubbleView.getMeasuredWidth()));
        int bh = Math.max(dp(34), bubbleView.getMeasuredHeight());

        boolean isLeft = gesturePolicy.getEdgeSide() == PetGesturePolicy.EdgeSide.LEFT;
        int bx = isLeft
                ? Math.min(screenWidthPx - bw - dp(10), petParams.x + petSizePx + dp(6))
                : Math.max(dp(10), petParams.x - bw - dp(6));
        int by = petParams.y + (petSizePx - bh) / 2;
        int maxBubbleY = Math.max(topInsetPx, screenHeightPx - bh - bottomInsetPx);
        by = Math.max(topInsetPx, Math.min(maxBubbleY, by));
        bubbleParams.x = bx;
        bubbleParams.y = by;
    }

    private void removeBubbleWindow() {
        mainHandler.removeCallbacks(hideBubbleRunnable);
        if (bubbleWindowAttached && windowManager != null && bubbleView != null) {
            try {
                windowManager.removeView(bubbleView);
            } catch (Throwable ignored) {
            }
        }
        bubbleWindowAttached = false;
        bubbleView = null;
        bubbleParams = null;
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private float resolveSafeUntrustedTouchAlpha() {
        float maxOpacity = 0.8f;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                android.hardware.input.InputManager im =
                        (android.hardware.input.InputManager) appContext.getSystemService(Context.INPUT_SERVICE);
                if (im != null) {
                    float sysMax = im.getMaximumObscuringOpacityForTouch();
                    if (!Float.isNaN(sysMax) && sysMax > 0f && sysMax <= 1f) {
                        maxOpacity = sysMax;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return Math.min(0.8f, maxOpacity);
    }

    private static WindowManager.LayoutParams createOverlayLayoutParams(int width, int height, int flags) {
        int type = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        return new WindowManager.LayoutParams(width, height, type, flags, PixelFormat.TRANSLUCENT);
    }

    private void updateWindowLayoutSafe(View view, WindowManager.LayoutParams params) {
        if (windowManager == null || view == null || params == null) {
            return;
        }
        try {
            windowManager.updateViewLayout(view, params);
        } catch (Throwable ignored) {
        }
    }

    private void refreshDisplayMetrics() {
        DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
        if (windowManager != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    android.graphics.Rect bounds = windowManager.getCurrentWindowMetrics().getBounds();
                    screenWidthPx = Math.max(320, bounds.width());
                    screenHeightPx = Math.max(320, bounds.height());
                } else {
                    DisplayMetrics real = new DisplayMetrics();
                    windowManager.getDefaultDisplay().getRealMetrics(real);
                    screenWidthPx = Math.max(320, real.widthPixels);
                    screenHeightPx = Math.max(320, real.heightPixels);
                }
            } catch (Throwable ignored) {
                screenWidthPx = Math.max(320, dm.widthPixels);
                screenHeightPx = Math.max(320, dm.heightPixels);
            }
        } else {
            screenWidthPx = Math.max(320, dm.widthPixels);
            screenHeightPx = Math.max(320, dm.heightPixels);
        }
        petSizePx = dp(PET_SIZE_DP);
        int statusBarH = dp(32);
        try {
            int resId = appContext.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (resId > 0) {
                statusBarH = Math.max(statusBarH, appContext.getResources().getDimensionPixelSize(resId));
            }
        } catch (Throwable ignored) {
        }
        topInsetPx = statusBarH + dp(6);
        bottomInsetPx = dp(48);
    }

    private static boolean isVoiceActiveState(String state) {
        if (state == null) {
            return false;
        }
        return "listening".equalsIgnoreCase(state)
                || "hearing".equalsIgnoreCase(state)
                || "thinking".equalsIgnoreCase(state)
                || "speaking".equalsIgnoreCase(state);
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private String tr(String key) {
        return I18n.t(config.getLanguage(), key);
    }

    private static long monotonicNowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private int dp(int v) {
        return UiTheme.dp(appContext, v);
    }
}
