package com.example.clonespace.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * Renders a squircle icon (corner radius 14dp) with soft drop shadow
 * (offset 0/3dp, blur 8dp, 25% black) or a matching glass "+" tile.
 */
public final class SquircleIconView extends View {
    private final float cornerRadiusPx;
    private final float shadowRadiusPx;
    private final float shadowOffsetYPx;
    private final float iconInsetPx;
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint plusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();
    private final RectF iconRect = new RectF();
    private Bitmap iconBitmap;
    private boolean isAddTile = false;

    public SquircleIconView(Context context) {
        super(context);
        this.cornerRadiusPx = GlassUi.dpf(context, 14f);
        this.shadowRadiusPx = GlassUi.dpf(context, 8f);
        this.shadowOffsetYPx = GlassUi.dpf(context, 3f);
        this.iconInsetPx = GlassUi.dpf(context, 8f);

        // Software layer ensures Paint.setShadowLayer renders reliably on all Android 7-14 devices
        setLayerType(LAYER_TYPE_SOFTWARE, null);

        shadowPaint.setColor(0x01000000);
        shadowPaint.setShadowLayer(shadowRadiusPx, 0f, shadowOffsetYPx, 0x40000000); // 25% black

        glassFillPaint.setColor(GlassUi.COLOR_GLASS_FILL);
        glassFillPaint.setStyle(Paint.Style.FILL);

        glassBorderPaint.setColor(GlassUi.COLOR_GLASS_BORDER);
        glassBorderPaint.setStyle(Paint.Style.STROKE);
        glassBorderPaint.setStrokeWidth(Math.max(1f, GlassUi.dpf(context, 1f)));

        plusPaint.setColor(GlassUi.COLOR_WHITE);
        plusPaint.setStyle(Paint.Style.STROKE);
        plusPaint.setStrokeWidth(GlassUi.dpf(context, 2.4f));
        plusPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    public void setIconBitmap(Bitmap bitmap) {
        this.iconBitmap = bitmap;
        this.isAddTile = false;
        invalidate();
    }

    public void setAddTileMode(boolean addTile) {
        this.isAddTile = addTile;
        if (addTile) {
            this.iconBitmap = null;
        }
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float left = iconInsetPx;
        float top = iconInsetPx;
        float right = getWidth() - iconInsetPx;
        float bottom = getHeight() - iconInsetPx;
        if (right <= left || bottom <= top) return;

        iconRect.set(left, top, right, bottom);
        canvas.drawRoundRect(iconRect, cornerRadiusPx, cornerRadiusPx, shadowPaint);

        if (isAddTile) {
            canvas.drawRoundRect(iconRect, cornerRadiusPx, cornerRadiusPx, glassFillPaint);
            canvas.drawRoundRect(iconRect, cornerRadiusPx, cornerRadiusPx, glassBorderPaint);
            float cx = iconRect.centerX();
            float cy = iconRect.centerY();
            float arm = GlassUi.dpf(getContext(), 11f);
            canvas.drawLine(cx - arm, cy, cx + arm, cy, plusPaint);
            canvas.drawLine(cx, cy - arm, cx, cy + arm, plusPaint);
        } else {
            canvas.save();
            clipPath.reset();
            clipPath.addRoundRect(iconRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW);
            canvas.clipPath(clipPath);
            if (iconBitmap != null && !iconBitmap.isRecycled()) {
                canvas.drawBitmap(iconBitmap, null, iconRect, bitmapPaint);
            } else {
                canvas.drawRect(iconRect, glassFillPaint);
            }
            canvas.restore();
            canvas.drawRoundRect(iconRect, cornerRadiusPx, cornerRadiusPx, glassBorderPaint);
        }
    }
}
