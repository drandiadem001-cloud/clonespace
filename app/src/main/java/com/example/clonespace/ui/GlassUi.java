package com.example.clonespace.ui;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Exact iOS-inspired glass visual system for CloneSpace:
 * - Background gradient: #0B1220 -> #1B2A4A
 * - Settings/Permissions cards: 22dp radius, #FFFFFF 12% fill (0x1FFFFFFF), 1dp #FFFFFF 22% border (0x38FFFFFF)
 * - Context menu glass: 20dp radius, #FFFFFF 16% fill (0x29FFFFFF), 1dp #FFFFFF 28% border (0x47FFFFFF)
 * - Destructive red: #FF453A
 * - Custom iOS toggle switch (51x31dp track, 27dp white thumb with soft shadow, 200ms color/slide anim, RTL-aware)
 */
public final class GlassUi {
    public static final int COLOR_BG_TOP = 0xFF0B1220;
    public static final int COLOR_BG_BOTTOM = 0xFF1B2A4A;
    public static final int COLOR_GLASS_FILL = 0x24FFFFFF;        // 14% white
    public static final int COLOR_GLASS_FILL_STRONG = 0x33FFFFFF; // 20% white
    public static final int COLOR_SPEC_CARD_FILL = 0x1FFFFFFF;    // 12% white
    public static final int COLOR_SPEC_CARD_BORDER = 0x38FFFFFF;  // 22% white
    public static final int COLOR_MENU_FILL = 0x29FFFFFF;         // 16% white
    public static final int COLOR_GLASS_BORDER = 0x47FFFFFF;      // 28% white
    public static final int COLOR_DIVIDER = 0x2EFFFFFF;           // subtle hairline divider
    public static final int COLOR_WHITE = 0xFFFFFFFF;
    public static final int COLOR_WHITE_MUTED = 0x99FFFFFF;       // 60% white
    public static final int COLOR_ACCENT_BLUE = 0xFF5AC8FA;
    public static final int COLOR_DANGER = 0xFFFF453A;

    private GlassUi() {}

    public static int dp(Context ctx, float dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }

    public static float dpf(Context ctx, float dp) {
        return dp * ctx.getResources().getDisplayMetrics().density;
    }

    public static Typeface fontRegular() {
        return Typeface.create("sans-serif", Typeface.NORMAL);
    }

    public static Typeface fontMedium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    public static Typeface fontBold() {
        return Typeface.create("sans-serif", Typeface.BOLD);
    }

    public static Drawable createBackgroundGradient() {
        return new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{COLOR_BG_TOP, COLOR_BG_BOTTOM}
        );
    }

    public static GradientDrawable createGlassSurface(Context ctx, float cornerRadiusDp) {
        return createGlassSurface(ctx, cornerRadiusDp, COLOR_GLASS_FILL);
    }

    public static GradientDrawable createGlassSurface(Context ctx, float cornerRadiusDp, int fillColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(fillColor);
        gd.setStroke(Math.max(1, dp(ctx, 1)), COLOR_GLASS_BORDER);
        gd.setCornerRadius(dpf(ctx, cornerRadiusDp));
        return gd;
    }

    public static GradientDrawable createSpecCardSurface(Context ctx, float cornerRadiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(COLOR_SPEC_CARD_FILL);
        gd.setStroke(Math.max(1, dp(ctx, 1)), COLOR_SPEC_CARD_BORDER);
        gd.setCornerRadius(dpf(ctx, cornerRadiusDp));
        return gd;
    }

    public static GradientDrawable createGlassMenuSurface(Context ctx, float cornerRadiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(COLOR_MENU_FILL);
        gd.setStroke(Math.max(1, dp(ctx, 1)), COLOR_GLASS_BORDER);
        gd.setCornerRadius(dpf(ctx, cornerRadiusDp));
        return gd;
    }

    public static GradientDrawable createSettingsPillBg(Context ctx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(COLOR_SPEC_CARD_FILL);
        gd.setStroke(Math.max(1, dp(ctx, 1)), COLOR_SPEC_CARD_BORDER);
        gd.setCornerRadius(dpf(ctx, 18));
        return gd;
    }

    public static GradientDrawable createTopSheetGlassSurface(Context ctx, float topRadiusDp) {
        float r = dpf(ctx, topRadiusDp);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(0xD9121D33);
        gd.setStroke(Math.max(1, dp(ctx, 1)), COLOR_GLASS_BORDER);
        gd.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        return gd;
    }

    public static GradientDrawable createGlassCircle(Context ctx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(COLOR_GLASS_FILL);
        gd.setStroke(Math.max(1, dp(ctx, 1)), COLOR_GLASS_BORDER);
        return gd;
    }

    public static View createHairlineDivider(Context ctx, int insetDp) {
        View divider = new View(ctx);
        divider.setBackgroundColor(COLOR_DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 0.5f)));
        int insetPx = dp(ctx, insetDp);
        lp.leftMargin = insetPx;
        lp.rightMargin = insetPx;
        divider.setLayoutParams(lp);
        return divider;
    }

    public static void applyPressAnimation(View view) {
        view.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.94f).scaleY(0.94f)
                        .setDuration(180)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_OUTSIDE) {
                v.animate().scaleX(1.0f).scaleY(1.0f)
                        .setDuration(200)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
            }
            return false;
        });
    }

    public static void applyBackdropBlur(View backdropView, boolean enabled) {
        if (backdropView == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (enabled) {
                backdropView.setRenderEffect(RenderEffect.createBlurEffect(26f, 26f, Shader.TileMode.CLAMP));
            } else {
                backdropView.setRenderEffect(null);
            }
        }
    }

    public static void applyWindowBlur(Window window, int radiusPx) {
        if (window == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
                window.getAttributes().setBlurBehindRadius(radiusPx);
                window.setBackgroundBlurRadius(radiusPx);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void showMessageDialog(Activity activity, String titleText, String bodyText, String buttonText) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(createGlassSurface(activity, 22, 0xD916243E));
        int pad = dp(activity, 20);
        card.setPadding(pad, pad, pad, pad);

        if (titleText != null && !titleText.isEmpty()) {
            TextView title = new TextView(activity);
            title.setText(titleText);
            title.setTextColor(COLOR_WHITE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            title.setTypeface(fontBold());
            title.setGravity(Gravity.CENTER);
            card.addView(title);
        }

        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(true);
        TextView body = new TextView(activity);
        body.setText(bodyText != null ? bodyText : "");
        body.setTextColor(COLOR_WHITE_MUTED);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        body.setTypeface(fontRegular());
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(body);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scrollLp.topMargin = dp(activity, 10);
        card.addView(scroll, scrollLp);

        TextView okBtn = new TextView(activity);
        okBtn.setText(buttonText != null && !buttonText.isEmpty() ? buttonText : activity.getString(android.R.string.ok));
        okBtn.setTextColor(COLOR_WHITE);
        okBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        okBtn.setTypeface(fontMedium());
        okBtn.setGravity(Gravity.CENTER);
        okBtn.setMinimumHeight(dp(activity, 48));
        okBtn.setBackground(createGlassSurface(activity, 16, COLOR_GLASS_FILL_STRONG));
        applyPressAnimation(okBtn);
        okBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 48));
        okLp.topMargin = dp(activity, 18);
        card.addView(okBtn, okLp);

        dialog.setContentView(card);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.width = Math.min(dp(activity, 320),
                    activity.getResources().getDisplayMetrics().widthPixels - dp(activity, 48));
            lp.dimAmount = 0.4f;
            win.setAttributes(lp);
            applyWindowBlur(win, 24);
        }
        dialog.show();
    }

    public static Drawable createPlusIcon(Context ctx, int sizeDp, int color) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int sizePx = dp(ctx, sizeDp);

            {
                paint.setColor(color);
                paint.setStrokeWidth(dpf(ctx, 2.2f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStyle(Paint.Style.STROKE);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float cx = b.exactCenterX();
                float cy = b.exactCenterY();
                float half = sizePx / 2f;
                canvas.drawLine(cx - half, cy, cx + half, cy, paint);
                canvas.drawLine(cx, cy - half, cx, cy + half, paint);
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    public static Drawable createBackIcon(Context ctx, int sizeDp, int color) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int sizePx = dp(ctx, sizeDp);

            {
                paint.setColor(color);
                paint.setStrokeWidth(dpf(ctx, 2.2f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStyle(Paint.Style.STROKE);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float cx = b.exactCenterX();
                float cy = b.exactCenterY();
                float r = sizePx * 0.35f;
                Path path = new Path();
                path.moveTo(cx + r * 0.4f, cy - r);
                path.lineTo(cx - r * 0.6f, cy);
                path.lineTo(cx + r * 0.4f, cy + r);
                canvas.drawPath(path, paint);
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    public static Drawable createCloseIcon(Context ctx, int sizeDp, int color) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int sizePx = dp(ctx, sizeDp);

            {
                paint.setColor(color);
                paint.setStrokeWidth(dpf(ctx, 2.2f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStyle(Paint.Style.STROKE);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float cx = b.exactCenterX();
                float cy = b.exactCenterY();
                float half = sizePx * 0.36f;
                canvas.drawLine(cx - half, cy - half, cx + half, cy + half, paint);
                canvas.drawLine(cx + half, cy - half, cx - half, cy + half, paint);
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    public static Drawable createGearIcon(Context ctx, int sizeDp, int color) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int sizePx = dp(ctx, sizeDp);

            {
                paint.setColor(color);
                paint.setStrokeWidth(dpf(ctx, 1.75f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStyle(Paint.Style.STROKE);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float cx = b.exactCenterX();
                float cy = b.exactCenterY();
                float rOuter = Math.min(b.width(), b.height()) * 0.38f;
                float rMid = rOuter * 0.72f;
                float rInner = rOuter * 0.34f;
                canvas.drawCircle(cx, cy, rInner, paint);
                canvas.drawCircle(cx, cy, rMid, paint);
                for (int i = 0; i < 8; i++) {
                    double angle = i * Math.PI / 4.0;
                    float cos = (float) Math.cos(angle);
                    float sin = (float) Math.sin(angle);
                    canvas.drawLine(
                            cx + cos * rMid, cy + sin * rMid,
                            cx + cos * rOuter, cy + sin * rOuter, paint);
                }
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    public static Drawable createTrashIcon(Context ctx, int sizeDp, int color) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int sizePx = dp(ctx, sizeDp);

            {
                paint.setColor(color);
                paint.setStrokeWidth(dpf(ctx, 1.75f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStyle(Paint.Style.STROKE);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float w = b.width() > 0 ? b.width() : sizePx;
                float h = b.height() > 0 ? b.height() : sizePx;
                float left = b.left + w * 0.18f;
                float right = b.right - w * 0.18f;
                float topBar = b.top + h * 0.25f;
                float bottom = b.bottom - h * 0.16f;
                float cx = b.exactCenterX();

                // Lid & handle
                canvas.drawLine(left - w * 0.04f, topBar, right + w * 0.04f, topBar, paint);
                canvas.drawLine(cx - w * 0.12f, topBar - h * 0.10f, cx + w * 0.12f, topBar - h * 0.10f, paint);

                // Can body
                Path body = new Path();
                body.moveTo(left + w * 0.05f, topBar);
                body.lineTo(left + w * 0.10f, bottom);
                body.lineTo(right - w * 0.10f, bottom);
                body.lineTo(right - w * 0.05f, topBar);
                canvas.drawPath(body, paint);

                // Vertical inner lines
                float lineTop = topBar + h * 0.14f;
                float lineBot = bottom - h * 0.12f;
                canvas.drawLine(cx - w * 0.11f, lineTop, cx - w * 0.09f, lineBot, paint);
                canvas.drawLine(cx + w * 0.11f, lineTop, cx + w * 0.09f, lineBot, paint);
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    public static Drawable createFolderIcon(Context ctx, int sizeDp, int color) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int sizePx = dp(ctx, sizeDp);

            {
                paint.setColor(color);
                paint.setStrokeWidth(dpf(ctx, 1.75f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStyle(Paint.Style.STROKE);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float w = b.width() > 0 ? b.width() : sizePx;
                float h = b.height() > 0 ? b.height() : sizePx;
                float left = b.left + w * 0.12f;
                float right = b.right - w * 0.12f;
                float top = b.top + h * 0.22f;
                float bottom = b.bottom - h * 0.18f;
                Path path = new Path();
                path.moveTo(left, top + h * 0.08f);
                path.lineTo(left, bottom);
                path.lineTo(right, bottom);
                path.lineTo(right, top + h * 0.12f);
                path.lineTo(b.left + w * 0.48f, top + h * 0.12f);
                path.lineTo(b.left + w * 0.39f, top);
                path.lineTo(left + w * 0.04f, top);
                path.close();
                canvas.drawPath(path, paint);
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    public static Drawable createCheckIcon(Context ctx, boolean checked) {
        return new Drawable() {
            private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint checkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int sizePx = dp(ctx, 24);

            {
                bgPaint.setStyle(Paint.Style.FILL);
                bgPaint.setColor(checked ? COLOR_ACCENT_BLUE : COLOR_GLASS_FILL);
                strokePaint.setStyle(Paint.Style.STROKE);
                strokePaint.setStrokeWidth(dpf(ctx, 1.2f));
                strokePaint.setColor(checked ? COLOR_ACCENT_BLUE : COLOR_GLASS_BORDER);
                checkPaint.setStyle(Paint.Style.STROKE);
                checkPaint.setStrokeWidth(dpf(ctx, 2.2f));
                checkPaint.setStrokeCap(Paint.Cap.ROUND);
                checkPaint.setStrokeJoin(Paint.Join.ROUND);
                checkPaint.setColor(Color.WHITE);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float cx = b.exactCenterX();
                float cy = b.exactCenterY();
                float radius = Math.min(b.width(), b.height()) / 2f - dpf(ctx, 1f);
                canvas.drawCircle(cx, cy, radius, bgPaint);
                canvas.drawCircle(cx, cy, radius, strokePaint);
                if (checked) {
                    Path p = new Path();
                    p.moveTo(cx - radius * 0.42f, cy + radius * 0.02f);
                    p.lineTo(cx - radius * 0.1f, cy + radius * 0.34f);
                    p.lineTo(cx + radius * 0.44f, cy - radius * 0.28f);
                    canvas.drawPath(p, checkPaint);
                }
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public void setAlpha(int alpha) {}
            @Override public void setColorFilter(ColorFilter colorFilter) {}
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    public static Drawable createShieldIcon(Context ctx, int sizeDp, int color) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int sizePx = dp(ctx, sizeDp);

            {
                paint.setColor(color);
                paint.setStrokeWidth(dpf(ctx, 1.85f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStyle(Paint.Style.STROKE);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float w = b.width() > 0 ? b.width() : sizePx;
                float h = b.height() > 0 ? b.height() : sizePx;
                float cx = b.exactCenterX();
                float top = b.top + h * 0.14f;
                float midY = b.top + h * 0.52f;
                float bot = b.bottom - h * 0.12f;
                float halfW = w * 0.36f;

                Path shield = new Path();
                shield.moveTo(cx, top);
                shield.lineTo(cx + halfW, top + h * 0.12f);
                shield.lineTo(cx + halfW, midY);
                shield.quadTo(cx + halfW * 0.72f, bot - h * 0.10f, cx, bot);
                shield.quadTo(cx - halfW * 0.72f, bot - h * 0.10f, cx - halfW, midY);
                shield.lineTo(cx - halfW, top + h * 0.12f);
                shield.close();
                canvas.drawPath(shield, paint);

                float dotR = Math.max(1.2f, w * 0.055f);
                canvas.drawLine(cx, top + h * 0.22f, cx, midY + h * 0.04f, paint);
                canvas.drawPoint(cx, midY + h * 0.17f, paint);
                if (dotR > 0f) {
                    canvas.drawCircle(cx, midY + h * 0.17f, dotR * 0.4f, paint);
                }
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    public interface OnSwitchChangedListener {
        void onChanged(boolean isChecked);
    }

    /**
     * Custom iOS toggle switch:
     * - 51x31dp track (#39393D off -> #34C759 on, 200ms ArgbEvaluator transition)
     * - 27dp white thumb with 2dp margin inside track ends and soft shadow (never clipped)
     * - Drawn inside 59x48dp View bounds with 4dp horizontal padding for the thumb shadow
     * - Full RTL support
     */
    public static final class GlassSwitch extends View {
        private static final int TRACK_OFF_COLOR = 0xFF39393D;
        private static final int TRACK_ON_COLOR = 0xFF34C759;

        private final float trackWidthPx;
        private final float trackHeightPx;
        private final float thumbDiameterPx;
        private final float thumbMarginPx;
        private final int viewWidthPx;
        private final int viewHeightPx;

        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private final ArgbEvaluator argbEvaluator = new ArgbEvaluator();

        private boolean checked;
        private float progress; // 0f = off, 1f = on
        private ValueAnimator animator;
        private OnSwitchChangedListener listener;

        public GlassSwitch(Context context, boolean initialChecked) {
            super(context);
            this.checked = initialChecked;
            this.progress = initialChecked ? 1f : 0f;

            this.trackWidthPx = dpf(context, 51f);
            this.trackHeightPx = dpf(context, 31f);
            this.thumbDiameterPx = dpf(context, 27f);
            this.thumbMarginPx = dpf(context, 2f);
            this.viewWidthPx = dp(context, 59f);
            this.viewHeightPx = dp(context, 48f);

            setMinimumWidth(viewWidthPx);
            setMinimumHeight(viewHeightPx);
            setClickable(true);
            setFocusable(true);
            setLayerType(LAYER_TYPE_SOFTWARE, null);

            trackPaint.setStyle(Paint.Style.FILL);
            thumbPaint.setStyle(Paint.Style.FILL);
            thumbPaint.setColor(COLOR_WHITE);
            thumbPaint.setShadowLayer(dpf(context, 2.5f), 0f, dpf(context, 1.5f), 0x45000000);

            setOnClickListener(v -> {
                setChecked(!checked, true);
                if (listener != null) listener.onChanged(checked);
            });
        }

        public void setOnSwitchChangedListener(OnSwitchChangedListener listener) {
            this.listener = listener;
        }

        public boolean isChecked() {
            return checked;
        }

        public void setChecked(boolean value, boolean animate) {
            if (this.checked == value && (animate || progress == (value ? 1f : 0f))) {
                return;
            }
            this.checked = value;
            float target = value ? 1f : 0f;
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
            if (animate) {
                animator = ValueAnimator.ofFloat(progress, target);
                animator.setDuration(200L);
                animator.setInterpolator(new DecelerateInterpolator());
                animator.addUpdateListener(a -> {
                    progress = (Float) a.getAnimatedValue();
                    invalidate();
                });
                animator.start();
            } else {
                progress = target;
                invalidate();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = resolveSize(viewWidthPx, widthMeasureSpec);
            int h = resolveSize(viewHeightPx, heightMeasureSpec);
            setMeasuredDimension(w, h);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float trackLeft = (getWidth() - trackWidthPx) / 2f;
            float trackTop = (getHeight() - trackHeightPx) / 2f;
            trackRect.set(trackLeft, trackTop, trackLeft + trackWidthPx, trackTop + trackHeightPx);

            int trackColor = (Integer) argbEvaluator.evaluate(progress, TRACK_OFF_COLOR, TRACK_ON_COLOR);
            trackPaint.setColor(trackColor);
            float trackRadius = trackHeightPx / 2f;
            canvas.drawRoundRect(trackRect, trackRadius, trackRadius, trackPaint);

            float thumbRadius = thumbDiameterPx / 2f;
            float startX = trackLeft + thumbMarginPx + thumbRadius;
            float endX = trackLeft + trackWidthPx - thumbMarginPx - thumbRadius;
            boolean isRtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            float visualProgress = isRtl ? (1f - progress) : progress;
            float thumbCx = startX + (endX - startX) * visualProgress;
            float thumbCy = trackTop + trackHeightPx / 2f;
            canvas.drawCircle(thumbCx, thumbCy, thumbRadius, thumbPaint);
        }
    }
}
