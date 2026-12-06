// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.View;

/**
 * Pure Java Canvas Pixel-Art Sprite Renderer for Home Mate "Xiao Rui" (小瑞).
 *
 * Reused identically across:
 * 1. MainActivity Voice Stage (switching between 3D ParticleOrbView and Pixel Xiao Rui)
 * 2. StandByOverlayView (bedside ambient OLED mode -> SLEEP with gentle burn-in shift)
 * 3. FloatingPetController (Android system overlay with edge-flush PEEK & left-edge mirroring)
 *
 * Rendering guarantees:
 * - Strict nearest-neighbor pixel scaling ({@code setFilterBitmap(false)} + {@code setAntiAlias(false)})
 * - Integer pixel multiple snapping when feasible so every pixel stays crisp and uniform
 * - Zero allocations inside {@code onDraw()} and {@code Choreographer.FrameCallback}
 * - Single-focal-point real-time warm amber chest glow strictly in {@code speaking} / {@code music}
 */
public final class PetSpriteView extends View {

    public static final int ALIGN_CENTER = 0;
    public static final int ALIGN_FLUSH_RIGHT = 1;
    public static final int ALIGN_FLUSH_LEFT = 2;

    private final Paint spritePaint = new Paint();
    private final Paint coreGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect srcRect = new Rect();
    private final RectF dstRect = new RectF();

    private PetSkinProvider skinProvider;
    private boolean ownsSkinProvider = false;
    private volatile PetSkinProvider.LoadedSkin loadedSkin = null;

    private PetVisualState currentState = PetVisualState.IDLE;
    private long stateEnteredMs = 0L;
    private int currentFrameIndex = 0;
    private int lastDrawnFrameIndex = -1;
    private long lastAudioRedrawMs = 0L;
    private long lastAmbientRedrawMs = 0L;

    private boolean mirroredForLeftEdge = false;
    private int edgeAlignment = ALIGN_CENTER;
    private boolean ambientMode = false;
    private boolean paused = false;
    private boolean frameCallbackScheduled = false;

    // Live audio energy (voice / bass) for single-focal-point chest core glow
    private volatile float targetVoiceLevel = 0f;
    private volatile float targetBassLevel = 0f;
    private float smoothCoreEnergy = 0f;

    // Cached unit-radius (r=1) radial gradient + reusable local matrix for warm amber chest glow (zero allocations in onDraw)
    private final Matrix glowMatrix = new Matrix();
    private int cachedGlowColor = -1;
    private RadialGradient cachedGlowShader = null;

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            frameCallbackScheduled = false;
            if (paused || !isAttachedToWindow() || getWindowVisibility() != VISIBLE || getVisibility() != VISIBLE) {
                return;
            }
            PetSkinProvider.LoadedSkin skin = loadedSkin;
            if (skin == null) {
                return;
            }
            long nowMs = SystemClock.uptimeMillis();
            PetPackManifest.StateSpec spec = skin.manifest.resolveState(currentState);
            int nextFrame = computeFrameIndex(spec, nowMs);
            boolean frameChanged = (nextFrame != lastDrawnFrameIndex);
            currentFrameIndex = nextFrame;

            boolean needsAudioStep = spec.isAudioReactive();
            boolean shouldRedraw = frameChanged;

            if (needsAudioStep) {
                float target = spec.isAudioReactiveBass() ? targetBassLevel : targetVoiceLevel;
                float alpha = target > smoothCoreEnergy ? 0.32f : 0.16f;
                smoothCoreEnergy += (target - smoothCoreEnergy) * alpha;
                if (nowMs - lastAudioRedrawMs >= 32L) {
                    lastAudioRedrawMs = nowMs;
                    shouldRedraw = true;
                }
            } else if (smoothCoreEnergy > 0.005f) {
                smoothCoreEnergy *= 0.80f;
                if (smoothCoreEnergy <= 0.005f) {
                    smoothCoreEnergy = 0f;
                }
                shouldRedraw = true;
            }

            if (ambientMode && (nowMs - lastAmbientRedrawMs >= 1950L)) {
                lastAmbientRedrawMs = nowMs;
                shouldRedraw = true;
            }

            if (shouldRedraw) {
                invalidate();
            }
            scheduleNextFrame();
        }
    };

    public PetSpriteView(Context context) {
        this(context, null);
    }

    public PetSpriteView(Context context, PetSkinProvider externalProvider) {
        super(context);
        spritePaint.setFilterBitmap(false);
        spritePaint.setAntiAlias(false);
        spritePaint.setDither(false);
        coreGlowPaint.setStyle(Paint.Style.FILL);
        stateEnteredMs = SystemClock.uptimeMillis();

        if (externalProvider != null) {
            this.skinProvider = externalProvider;
            this.ownsSkinProvider = false;
        } else {
            this.skinProvider = new AssetPetSkinProvider(context);
            this.ownsSkinProvider = true;
        }
        loadSkinIfNeeded();
    }

    private void loadSkinIfNeeded() {
        if (skinProvider == null) {
            return;
        }
        PetSkinProvider.LoadedSkin existing = skinProvider.getLoadedSkin();
        if (existing != null) {
            loadedSkin = existing;
            ensureGlowShader(existing.manifest.coreGlowColorArgb);
            invalidate();
            return;
        }
        skinProvider.loadAsync(new PetSkinProvider.LoadCallback() {
            @Override
            public void onSkinLoaded(PetSkinProvider.LoadedSkin skin) {
                loadedSkin = skin;
                ensureGlowShader(skin.manifest.coreGlowColorArgb);
                lastDrawnFrameIndex = -1;
                invalidate();
                scheduleNextFrame();
            }

            @Override
            public void onSkinLoadFailed(String reason) {
                // Gracefully render empty if slim APK or missing asset
            }
        });
    }

    public void setVisualState(PetVisualState state) {
        PetVisualState next = state != null ? state : PetVisualState.IDLE;
        if (this.currentState == next) {
            return;
        }
        this.currentState = next;
        this.stateEnteredMs = SystemClock.uptimeMillis();
        this.currentFrameIndex = 0;
        this.lastDrawnFrameIndex = -1;
        if (loadedSkin != null && !loadedSkin.manifest.resolveState(next).isAudioReactive()) {
            this.smoothCoreEnergy = 0f;
        }
        cancelScheduledFrame();
        invalidate();
        scheduleNextFrame();
    }

    public PetVisualState getVisualState() {
        return currentState;
    }

    public void setMirroredForLeftEdge(boolean mirrored) {
        if (this.mirroredForLeftEdge != mirrored) {
            this.mirroredForLeftEdge = mirrored;
            invalidate();
        }
    }

    public void setEdgeFlushAlignment(int alignment) {
        if (this.edgeAlignment != alignment) {
            this.edgeAlignment = alignment;
            invalidate();
        }
    }

    public void setAmbientMode(boolean ambient) {
        if (this.ambientMode != ambient) {
            this.ambientMode = ambient;
            this.lastAmbientRedrawMs = SystemClock.uptimeMillis();
            invalidate();
            if (ambient) {
                scheduleNextFrame();
            }
        }
    }

    public void setPaused(boolean paused) {
        if (this.paused == paused) {
            return;
        }
        this.paused = paused;
        if (paused) {
            cancelScheduledFrame();
        } else {
            scheduleNextFrame();
        }
    }

    public void setLiveAudioEnergy(double rmsDbfs, double bassDbfs, boolean isMusic) {
        float voiceNorm = normalizeDbfs(rmsDbfs, -56.0, -14.0);
        float bassNorm = normalizeDbfs(bassDbfs, -52.0, -12.0);
        targetVoiceLevel = voiceNorm;
        targetBassLevel = isMusic ? Math.max(bassNorm, voiceNorm * 0.7f) : voiceNorm;
    }

    private static float normalizeDbfs(double dbfs, double minDb, double maxDb) {
        if (Double.isNaN(dbfs) || Double.isInfinite(dbfs)) {
            return 0f;
        }
        double norm = (dbfs - minDb) / Math.max(1.0, (maxDb - minDb));
        return (float) Math.max(0.0, Math.min(1.0, norm));
    }

    public void release() {
        cancelScheduledFrame();
        loadedSkin = null;
        if (ownsSkinProvider && skinProvider != null) {
            skinProvider.release();
        }
        skinProvider = null;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (loadedSkin == null && skinProvider != null) {
            loadSkinIfNeeded();
        }
        scheduleNextFrame();
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelScheduledFrame();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) {
            scheduleNextFrame();
        } else {
            cancelScheduledFrame();
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            scheduleNextFrame();
        } else {
            cancelScheduledFrame();
        }
    }

    private void scheduleNextFrame() {
        if (paused || frameCallbackScheduled || loadedSkin == null
                || !isAttachedToWindow() || getWindowVisibility() != VISIBLE || getVisibility() != VISIBLE) {
            return;
        }
        PetPackManifest.StateSpec spec = loadedSkin.manifest.resolveState(currentState);
        if (spec != null && !spec.isAudioReactive() && smoothCoreEnergy <= 0.005f) {
            if (spec.frames > 1) {
                if (!spec.loop && currentFrameIndex >= spec.frames - 1 && !ambientMode) {
                    return;
                }
                long delayMs = computeDelayToNextFrameMs(spec, SystemClock.uptimeMillis());
                frameCallbackScheduled = true;
                Choreographer.getInstance().postFrameCallbackDelayed(frameCallback, delayMs);
                return;
            }
            if (!ambientMode) {
                return;
            }
            frameCallbackScheduled = true;
            Choreographer.getInstance().postFrameCallbackDelayed(frameCallback, 2000L);
            return;
        }
        frameCallbackScheduled = true;
        Choreographer.getInstance().postFrameCallback(frameCallback);
    }

    private long computeDelayToNextFrameMs(PetPackManifest.StateSpec spec, long nowMs) {
        if (spec == null || spec.frames <= 1 || spec.fps <= 0.0) {
            return 16L;
        }
        long elapsed = Math.max(0L, nowMs - stateEnteredMs);
        long curRaw = (long) ((elapsed * spec.fps) / 1000.0);
        long nextBoundaryMs = (long) Math.ceil(((curRaw + 1L) * 1000.0) / spec.fps);
        long delayMs = nextBoundaryMs - elapsed;
        return Math.max(16L, Math.min(2000L, delayMs));
    }

    private void cancelScheduledFrame() {
        if (frameCallbackScheduled) {
            frameCallbackScheduled = false;
            try {
                Choreographer.getInstance().removeFrameCallback(frameCallback);
            } catch (Throwable ignored) {
            }
        }
    }

    private int computeFrameIndex(PetPackManifest.StateSpec spec, long nowMs) {
        if (spec == null || spec.frames <= 1) {
            return 0;
        }
        long elapsed = Math.max(0L, nowMs - stateEnteredMs);
        long rawFrame = (long) ((elapsed * spec.fps) / 1000.0);
        if (spec.loop) {
            return (int) (rawFrame % spec.frames);
        }
        return (int) Math.min(spec.frames - 1, rawFrame);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        PetSkinProvider.LoadedSkin skin = loadedSkin;
        if (skin == null) {
            return;
        }
        int vw = getWidth() - getPaddingLeft() - getPaddingRight();
        int vh = getHeight() - getPaddingTop() - getPaddingBottom();
        if (vw <= 0 || vh <= 0) {
            return;
        }

        PetPackManifest manifest = skin.manifest;
        PetPackManifest.StateSpec spec = manifest.resolveState(currentState);
        Bitmap sheet = skin.getSpriteBitmap(spec);
        if (sheet == null || sheet.isRecycled()) {
            return;
        }

        int fw = manifest.frameWidth;
        int fh = manifest.frameHeight;
        int maxCols = Math.max(1, sheet.getWidth() / fw);
        int frameIdx = Math.max(0, Math.min(maxCols - 1, currentFrameIndex));
        lastDrawnFrameIndex = frameIdx;

        srcRect.set(frameIdx * fw, 0, (frameIdx + 1) * fw, Math.min(fh, sheet.getHeight()));

        // Snap to largest exact integer multiple of 48px when it fills >= 78% of view to keep
        // every pixel strictly square with zero subpixel shimmer.
        int availSide = Math.min(vw, vh);
        int intScale = availSide / Math.max(fw, fh);
        float drawW;
        float drawH;
        if (intScale >= 1 && (intScale * Math.max(fw, fh)) >= availSide * 0.78f) {
            drawW = fw * intScale;
            drawH = fh * intScale;
        } else {
            float scale = Math.min(vw / (float) fw, vh / (float) fh);
            drawW = fw * scale;
            drawH = fh * scale;
        }

        float left;
        if (edgeAlignment == ALIGN_FLUSH_RIGHT) {
            left = getWidth() - getPaddingRight() - drawW;
        } else if (edgeAlignment == ALIGN_FLUSH_LEFT) {
            left = getPaddingLeft();
        } else {
            left = getPaddingLeft() + (vw - drawW) * 0.5f;
        }
        float top = getPaddingTop() + (vh - drawH) * 0.5f;

        // Gentle OLED burn-in protection shift in StandBy bedside mode (±6dp over 10 min)
        if (ambientMode) {
            double t = (SystemClock.uptimeMillis() % 600_000L) / 600_000.0 * Math.PI * 2.0;
            float maxShift = 6f * getResources().getDisplayMetrics().density;
            left += (float) (Math.sin(t) * maxShift);
            top += (float) (Math.sin(t * 2.0) * maxShift * 0.65f);
        }

        dstRect.set(left, top, left + drawW, top + drawH);

        boolean shouldMirror = mirroredForLeftEdge && spec.mirrorOnLeftEdge;
        canvas.save();
        if (shouldMirror) {
            canvas.scale(-1f, 1f, dstRect.centerX(), dstRect.centerY());
        }

        // Subtle real-time warm tungsten amber chest pulse strictly on SPEAKING / MUSIC
        if (spec.isAudioReactive() && smoothCoreEnergy > 0.04f) {
            drawCoreAudioGlow(canvas, manifest, dstRect, smoothCoreEnergy);
        }

        canvas.drawBitmap(sheet, srcRect, dstRect, spritePaint);

        // Gentle additive-feel highlight dot over core anchor during strong speech/beat peaks
        if (spec.isAudioReactive() && smoothCoreEnergy > 0.12f) {
            drawCoreAudioAccent(canvas, manifest, dstRect, smoothCoreEnergy);
        }

        canvas.restore();
    }

    private void ensureGlowShader(int coreGlowColorArgb) {
        int baseRgb = coreGlowColorArgb & 0x00FFFFFF;
        if (cachedGlowShader != null && cachedGlowColor == baseRgb) {
            return;
        }
        cachedGlowColor = baseRgb;
        int inner = (0x88 << 24) | baseRgb;
        int mid = (0x36 << 24) | baseRgb;
        int outer = baseRgb; // alpha 0
        cachedGlowShader = new RadialGradient(
                0f, 0f, 1f,
                new int[]{inner, mid, outer},
                new float[]{0f, 0.45f, 1f},
                Shader.TileMode.CLAMP);
    }

    private void drawCoreAudioGlow(Canvas canvas, PetPackManifest manifest, RectF bounds, float energy) {
        float scaleX = bounds.width() / (float) manifest.frameWidth;
        float scaleY = bounds.height() / (float) manifest.frameHeight;
        float cx = bounds.left + (manifest.coreAnchorX + 0.5f) * scaleX;
        float cy = bounds.top + (manifest.coreAnchorY + 0.5f) * scaleY;
        float radius = Math.max(2f, (6.0f + 5.5f * energy) * Math.min(scaleX, scaleY));

        ensureGlowShader(manifest.coreGlowColorArgb);
        glowMatrix.setScale(radius, radius);
        glowMatrix.postTranslate(cx, cy);
        cachedGlowShader.setLocalMatrix(glowMatrix);
        coreGlowPaint.setShader(cachedGlowShader);
        coreGlowPaint.setAlpha(Math.min(255, Math.round(110f + 130f * energy)));
        canvas.drawCircle(cx, cy, radius, coreGlowPaint);
        coreGlowPaint.setShader(null);
    }

    private void drawCoreAudioAccent(Canvas canvas, PetPackManifest manifest, RectF bounds, float energy) {
        float scaleX = bounds.width() / (float) manifest.frameWidth;
        float scaleY = bounds.height() / (float) manifest.frameHeight;
        float cx = bounds.left + (manifest.coreAnchorX + 0.5f) * scaleX;
        float cy = bounds.top + (manifest.coreAnchorY + 0.5f) * scaleY;
        float r = (2.2f + 1.8f * energy) * Math.min(scaleX, scaleY);
        int baseRgb = manifest.coreGlowColorArgb & 0x00FFFFFF;
        coreGlowPaint.setShader(null);
        coreGlowPaint.setColor(Color.argb(Math.min(120, Math.round(30f + 85f * energy)),
                Color.red(baseRgb), Color.green(baseRgb), Color.blue(baseRgb)));
        canvas.drawCircle(cx, cy, r, coreGlowPaint);
    }
}
