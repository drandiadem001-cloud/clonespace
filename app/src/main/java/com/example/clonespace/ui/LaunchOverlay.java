package com.example.clonespace.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.example.R;

/**
 * Full-screen cold-start splash overlay attached once per CloneSpace main-process launch
 * (on MainActivity, never inside cloned apps):
 * - #0B1220 -> #1B2A4A gradient matching CloneSpace Home and Theme.CloneSpace.Launcher
 * - Custom hardware-accelerated Canvas animation rendering the CloneSpace interlocking
 *   frosted-glass cyan/white rounded squares (zero static bitmap splash)
 * - "CloneSpace" (24sp medium/semibold white) and "Drandi-TN" (14sp 70% white, letterSpacing=0.1)
 * - Stays visible for 2000ms minimum + first frame drawn, then fades out over 250ms and removes itself.
 */
public final class LaunchOverlay {
    private static final long MIN_VISIBLE_MS = 180L;
    private static final long FADE_OUT_MS = 140L;
    private static volatile boolean mainSplashShownInProcess = false;

    private final FrameLayout overlayView;
    private final SplashSquaresView squaresView;
    private final View decorView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final long shownAtMs;
    private final Runnable onDismissedCallback;

    private boolean minTimeElapsed = false;
    private boolean firstFrameDrawn = false;
    private boolean dismissed = false;
    private ViewTreeObserver.OnPreDrawListener preDrawListener;

    private final Runnable minTimerRunnable = new Runnable() {
        @Override
        public void run() {
            minTimeElapsed = true;
            maybeFadeOut();
        }
    };

    private final Runnable fallbackFirstFrameRunnable = new Runnable() {
        @Override
        public void run() {
            firstFrameDrawn = true;
            maybeFadeOut();
        }
    };

    private LaunchOverlay(
            Activity activity,
            FrameLayout overlayView,
            SplashSquaresView squaresView,
            View decorView,
            Runnable onDismissedCallback) {
        this.overlayView = overlayView;
        this.squaresView = squaresView;
        this.decorView = decorView;
        this.shownAtMs = SystemClock.elapsedRealtime();
        this.onDismissedCallback = onDismissedCallback;
    }

    public static boolean isSplashActiveInMain() {
        return mainSplashShownInProcess;
    }

    public static LaunchOverlay attachIfColdStart(Activity activity, Bundle savedInstanceState, Runnable onDismissed) {
        if (mainSplashShownInProcess || savedInstanceState != null) {
            return null;
        }
        mainSplashShownInProcess = true;
        return attachInternal(activity, onDismissed);
    }

    private static LaunchOverlay attachInternal(Activity activity, Runnable onDismissed) {
        if (activity == null || activity.getWindow() == null) return null;
        View rawDecor = activity.getWindow().getDecorView();
        if (!(rawDecor instanceof ViewGroup)) return null;
        ViewGroup decor = (ViewGroup) rawDecor;

        FrameLayout root = new FrameLayout(activity);
        root.setClickable(true);
        root.setFocusable(true);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        root.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{GlassUi.COLOR_BG_TOP, GlassUi.COLOR_BG_BOTTOM}
        ));
        root.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        LinearLayout centerCol = new LinearLayout(activity);
        centerCol.setOrientation(LinearLayout.VERTICAL);
        centerCol.setGravity(Gravity.CENTER);

        SplashSquaresView logoView = new SplashSquaresView(activity);
        logoView.setContentDescription(activity.getString(R.string.app_name));
        logoView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        int logoPx = GlassUi.dp(activity, 128);
        centerCol.addView(logoView, new LinearLayout.LayoutParams(logoPx, logoPx));

        TextView brandTitle = new TextView(activity);
        brandTitle.setText(R.string.app_name);
        brandTitle.setTextColor(GlassUi.COLOR_WHITE);
        brandTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        brandTitle.setTypeface(GlassUi.fontMedium());
        brandTitle.setGravity(Gravity.CENTER);
        brandTitle.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = GlassUi.dp(activity, 14);
        centerCol.addView(brandTitle, titleLp);

        TextView credit = new TextView(activity);
        credit.setText(R.string.developer_credit);
        credit.setTextColor(0xB3FFFFFF);
        credit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        credit.setTypeface(GlassUi.fontRegular());
        credit.setLetterSpacing(0.1f);
        credit.setGravity(Gravity.CENTER);
        credit.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        LinearLayout.LayoutParams creditLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        creditLp.topMargin = GlassUi.dp(activity, 6);
        centerCol.addView(credit, creditLp);

        FrameLayout.LayoutParams colLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        colLp.gravity = Gravity.CENTER;
        root.addView(centerCol, colLp);

        decor.addView(root, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LaunchOverlay instance = new LaunchOverlay(activity, root, logoView, decor, onDismissed);
        instance.startAnimations(logoView, brandTitle, credit);
        instance.startLifecycleTracking();
        return instance;
    }

    private void startAnimations(SplashSquaresView logoView, TextView brandTitle, TextView credit) {
        logoView.start();

        brandTitle.setAlpha(0f);
        brandTitle.setTranslationY(GlassUi.dpf(brandTitle.getContext(), 8));
        brandTitle.animate()
                .alpha(1.0f)
                .translationY(0f)
                .setStartDelay(30)
                .setDuration(180)
                .setInterpolator(new DecelerateInterpolator())
                .start();

        credit.setAlpha(0f);
        credit.setTranslationY(GlassUi.dpf(credit.getContext(), 6));
        credit.animate()
                .alpha(1.0f)
                .translationY(0f)
                .setStartDelay(60)
                .setDuration(160)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void startLifecycleTracking() {
        handler.postDelayed(minTimerRunnable, MIN_VISIBLE_MS);
        handler.postDelayed(fallbackFirstFrameRunnable, 600L);

        ViewTreeObserver vto = decorView.getViewTreeObserver();
        if (vto != null && vto.isAlive()) {
            preDrawListener = () -> {
                if (!firstFrameDrawn) {
                    firstFrameDrawn = true;
                    handler.removeCallbacks(fallbackFirstFrameRunnable);
                    handler.post(this::maybeFadeOut);
                }
                detachPreDrawListener();
                return true;
            };
            vto.addOnPreDrawListener(preDrawListener);
        } else {
            firstFrameDrawn = true;
        }
    }

    public boolean isDismissed() {
        return dismissed;
    }

    private void maybeFadeOut() {
        if (dismissed) return;
        long elapsed = SystemClock.elapsedRealtime() - shownAtMs;
        if (elapsed >= MIN_VISIBLE_MS) {
            minTimeElapsed = true;
        }
        if (!minTimeElapsed || !firstFrameDrawn) {
            return;
        }
        dismissed = true;
        cancelTimersAndPulse();
        overlayView.animate()
                .alpha(0f)
                .setDuration(FADE_OUT_MS)
                .setInterpolator(new DecelerateInterpolator())
                .setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        removeViewFromDecorAndNotify();
                    }

                    @Override
                    public void onAnimationCancel(Animator animation) {
                        removeViewFromDecorAndNotify();
                    }
                })
                .start();
    }

    public void removeImmediately() {
        if (dismissed) {
            removeViewFromDecor();
            return;
        }
        dismissed = true;
        cancelTimersAndPulse();
        overlayView.animate().cancel();
        removeViewFromDecorAndNotify();
    }

    private void cancelTimersAndPulse() {
        handler.removeCallbacks(minTimerRunnable);
        handler.removeCallbacks(fallbackFirstFrameRunnable);
        detachPreDrawListener();
        if (squaresView != null) {
            squaresView.stop();
        }
    }

    private void detachPreDrawListener() {
        if (preDrawListener != null) {
            try {
                ViewTreeObserver vto = decorView.getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    vto.removeOnPreDrawListener(preDrawListener);
                }
            } catch (Throwable ignored) {
            }
            preDrawListener = null;
        }
    }

    private void removeViewFromDecorAndNotify() {
        removeViewFromDecor();
        if (onDismissedCallback != null) {
            try {
                onDismissedCallback.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private void removeViewFromDecor() {
        try {
            overlayView.setLayerType(View.LAYER_TYPE_NONE, null);
            if (overlayView.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlayView.getParent()).removeView(overlayView);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Hardware-accelerated Canvas animation rendering CloneSpace's two interlocking frosted-glass
     * rounded squares (cyan/white luminous border, subtle glass fill, specular sheen, and pulse).
     */
    private static final class SplashSquaresView extends View {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloOuterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloInnerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF backRect = new RectF();
        private final RectF frontRect = new RectF();
        private final RectF sheenRect = new RectF();

        private ValueAnimator entranceAnimator;
        private ValueAnimator pulseAnimator;
        private float entranceProgress = 0f;
        private float pulsePhase = 0f;
        private Shader cyanStrokeShader;
        private Shader frontFillShader;
        private Shader backFillShader;
        private int lastW = -1;
        private int lastH = -1;

        SplashSquaresView(Context context) {
            super(context);
            fillPaint.setStyle(Paint.Style.FILL);
            haloOuterPaint.setStyle(Paint.Style.STROKE);
            haloInnerPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStyle(Paint.Style.STROKE);
            highlightPaint.setStyle(Paint.Style.STROKE);
        }

        void start() {
            stop();
            entranceAnimator = ValueAnimator.ofFloat(0f, 1f);
            entranceAnimator.setDuration(680L);
            entranceAnimator.setInterpolator(new OvershootInterpolator(1.12f));
            entranceAnimator.addUpdateListener(anim -> {
                entranceProgress = (float) anim.getAnimatedValue();
                invalidate();
            });
            entranceAnimator.start();

            pulseAnimator = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2.0));
            pulseAnimator.setDuration(1900L);
            pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
            pulseAnimator.setRepeatMode(ValueAnimator.RESTART);
            pulseAnimator.addUpdateListener(anim -> {
                pulsePhase = (float) anim.getAnimatedValue();
                invalidate();
            });
            pulseAnimator.start();
        }

        void stop() {
            if (entranceAnimator != null) {
                entranceAnimator.cancel();
                entranceAnimator = null;
            }
            if (pulseAnimator != null) {
                pulseAnimator.cancel();
                pulseAnimator = null;
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            stop();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            if (w != lastW || h != lastH) {
                lastW = w;
                lastH = h;
                cyanStrokeShader = new LinearGradient(
                        0f, 0f, w, h,
                        new int[]{0xFFFFFFFF, 0xFF7BE8FF, 0xFF39C5FF, 0xFFE6FAFF},
                        new float[]{0f, 0.35f, 0.72f, 1f},
                        Shader.TileMode.CLAMP);
                backFillShader = new LinearGradient(
                        0f, 0f, w * 0.7f, h * 0.7f,
                        new int[]{0x2E7CE7FF, 0x101E3A5F},
                        null,
                        Shader.TileMode.CLAMP);
                frontFillShader = new LinearGradient(
                        w * 0.25f, h * 0.25f, w, h,
                        new int[]{0x389CF0FF, 0x18254B7C},
                        null,
                        Shader.TileMode.CLAMP);
            }

            float p = Math.max(0f, Math.min(1.25f, entranceProgress));
            float clampedAlpha = Math.max(0f, Math.min(1f, entranceProgress * 1.35f));
            float breath = 0.5f + 0.5f * (float) Math.sin(pulsePhase);
            float baseScale = (0.74f + 0.26f * p) * (1.0f + 0.022f * breath);

            float unit = Math.min(w, h);
            float sqSize = unit * 0.48f;
            float radius = sqSize * 0.23f;
            float finalOffset = unit * 0.105f;
            float spread = finalOffset + (1f - Math.min(1f, p)) * unit * 0.11f;
            float tiltDeg = -8f * (1f - Math.min(1f, p));

            float cx = w * 0.5f;
            float cy = h * 0.5f;

            canvas.save();
            canvas.scale(baseScale, baseScale, cx, cy);

            // Back-left glass square (slightly recessed)
            float backCx = cx - spread;
            float backCy = cy - spread;
            backRect.set(backCx - sqSize * 0.5f, backCy - sqSize * 0.5f,
                    backCx + sqSize * 0.5f, backCy + sqSize * 0.5f);
            canvas.save();
            canvas.rotate(tiltDeg, backCx, backCy);
            drawGlassSquare(canvas, backRect, radius, unit, backFillShader,
                    0.82f * clampedAlpha, 0.72f + 0.28f * breath);
            canvas.restore();

            // Front-right glass square (overlapping)
            float frontCx = cx + spread;
            float frontCy = cy + spread;
            frontRect.set(frontCx - sqSize * 0.5f, frontCy - sqSize * 0.5f,
                    frontCx + sqSize * 0.5f, frontCy + sqSize * 0.5f);
            canvas.save();
            canvas.rotate(-tiltDeg, frontCx, frontCy);
            drawGlassSquare(canvas, frontRect, radius, unit, frontFillShader,
                    clampedAlpha, 0.85f + 0.15f * breath);
            canvas.restore();

            canvas.restore();
        }

        private void drawGlassSquare(
                Canvas canvas,
                RectF rect,
                float radius,
                float unit,
                Shader fillShader,
                float alphaFactor,
                float glowStrength) {
            int fillAlpha = Math.round(255 * alphaFactor);

            // Outer soft neon cyan glow halo (hardware-accelerated via concentric alpha strokes)
            haloOuterPaint.setColor(0xFF42D3FF);
            haloOuterPaint.setAlpha(Math.round(34 * alphaFactor * glowStrength));
            haloOuterPaint.setStrokeWidth(unit * 0.068f);
            canvas.drawRoundRect(rect, radius, radius, haloOuterPaint);

            haloInnerPaint.setColor(0xFF7BE8FF);
            haloInnerPaint.setAlpha(Math.round(68 * alphaFactor * glowStrength));
            haloInnerPaint.setStrokeWidth(unit * 0.034f);
            canvas.drawRoundRect(rect, radius, radius, haloInnerPaint);

            // Frosted glass interior
            fillPaint.setShader(fillShader);
            fillPaint.setAlpha(fillAlpha);
            canvas.drawRoundRect(rect, radius, radius, fillPaint);

            // Inner specular inset border
            float inset = unit * 0.012f;
            sheenRect.set(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset);
            highlightPaint.setColor(0xFFFFFFFF);
            highlightPaint.setAlpha(Math.round(78 * alphaFactor));
            highlightPaint.setStrokeWidth(Math.max(1f, unit * 0.008f));
            canvas.drawRoundRect(sheenRect, Math.max(2f, radius - inset), Math.max(2f, radius - inset), highlightPaint);

            // Crisp luminous cyan-white edge stroke
            borderPaint.setShader(cyanStrokeShader);
            borderPaint.setAlpha(Math.round(240 * alphaFactor));
            borderPaint.setStrokeWidth(Math.max(2f, unit * 0.018f));
            canvas.drawRoundRect(rect, radius, radius, borderPaint);
        }
    }
}
