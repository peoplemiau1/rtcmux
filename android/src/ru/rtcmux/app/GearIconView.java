package ru.rtcmux.app;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.CornerPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.OvershootInterpolator;

public final class GearIconView extends View {
    private static final int C_IDLE_BG = 0xFF1D1D1D;
    private static final int C_IDLE_STROKE = 0xFF333333;
    private static final int C_IDLE_ICON = 0xFFF3F3F3;
    private static final int C_ACTIVE_BG = 0xFFFFFFFF;
    private static final int C_ACTIVE_STROKE = 0xFFFFFFFF;
    private static final int C_ACTIVE_ICON = 0xFF000000;

    private boolean active = false;
    private float progress = 0f;
    private float gearAngle = 0f;
    private ValueAnimator stateAnim;

    private final float density;
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint holePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ArgbEvaluator argb = new ArgbEvaluator();
    private final RectF bgRect = new RectF();
    private final Path gearPath = new Path();
    private final float cornerRadiusPx;
    private float lastBuiltRadius = -1f;

    public GearIconView(Context context) {
        super(context);
        this.density = context.getResources().getDisplayMetrics().density;
        this.cornerRadiusPx = 1.0f * density;

        bgPaint.setStyle(Paint.Style.FILL);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(1.0f * density);

        gearPaint.setStyle(Paint.Style.FILL);
        gearPaint.setPathEffect(new CornerPathEffect(cornerRadiusPx));

        holePaint.setStyle(Paint.Style.FILL);

        updateForegroundRipple(false);
        setContentDescription("Settings");
        setClickable(true);
        setFocusable(true);
    }

    private void updateForegroundRipple(boolean isActive) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        int rippleColor = isActive ? 0x24000000 : 0x2CFFFFFF;
        setForeground(new RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask));
    }

    public void setActive(boolean isActive) {
        if (this.active == isActive) return;
        this.active = isActive;
        updateForegroundRipple(isActive);

        if (stateAnim != null) {
            stateAnim.cancel();
        }
        float startP = progress;
        float endP = isActive ? 1f : 0f;
        float startAngle = gearAngle;
        float endAngle = isActive ? 60f : 0f;

        stateAnim = ValueAnimator.ofFloat(0f, 1f);
        stateAnim.setDuration(260L);
        stateAnim.setInterpolator(new OvershootInterpolator(1.2f));
        stateAnim.addUpdateListener(anim -> {
            float t = (Float) anim.getAnimatedValue();
            progress = Math.max(0f, Math.min(1f, startP + (endP - startP) * t));
            gearAngle = startAngle + (endAngle - startAngle) * t;
            invalidate();
        });
        stateAnim.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (stateAnim != null) {
            stateAnim.cancel();
            stateAnim = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                animate().scaleX(0.91f).scaleY(0.91f).setDuration(80)
                        .setInterpolator(null).start();
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                animate().scaleX(1.0f).scaleY(1.0f).setDuration(180)
                        .setInterpolator(new OvershootInterpolator(1.6f)).start();
                break;
        }
        return super.onTouchEvent(event);
    }

    private void buildGearPath(float rOuter) {
        if (Math.abs(rOuter - lastBuiltRadius) < 0.05f) return;
        lastBuiltRadius = rOuter;

        float rRoot = rOuter * 0.71f;
        final int teeth = 8;
        final float stepDeg = 360f / teeth;
        final float halfTipDeg = 7.8f;
        final float halfBaseDeg = 12.8f;

        gearPath.reset();
        for (int i = 0; i < teeth; i++) {
            float c = i * stepDeg;
            double a0 = Math.toRadians(c - halfBaseDeg);
            double a1 = Math.toRadians(c - halfTipDeg);
            double a2 = Math.toRadians(c + halfTipDeg);
            double a3 = Math.toRadians(c + halfBaseDeg);

            float x0 = (float) Math.cos(a0) * rRoot;
            float y0 = (float) Math.sin(a0) * rRoot;
            float x1 = (float) Math.cos(a1) * rOuter;
            float y1 = (float) Math.sin(a1) * rOuter;
            float x2 = (float) Math.cos(a2) * rOuter;
            float y2 = (float) Math.sin(a2) * rOuter;
            float x3 = (float) Math.cos(a3) * rRoot;
            float y3 = (float) Math.sin(a3) * rRoot;

            if (i == 0) {
                gearPath.moveTo(x0, y0);
            } else {
                gearPath.lineTo(x0, y0);
            }
            gearPath.lineTo(x1, y1);
            gearPath.lineTo(x2, y2);
            gearPath.lineTo(x3, y3);
        }
        gearPath.close();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;

        int fillColor = (Integer) argb.evaluate(progress, C_IDLE_BG, C_ACTIVE_BG);
        int strokeColor = (Integer) argb.evaluate(progress, C_IDLE_STROKE, C_ACTIVE_STROKE);
        int iconColor = (Integer) argb.evaluate(progress, C_IDLE_ICON, C_ACTIVE_ICON);

        float inset = 0.75f * density;
        bgRect.set(inset, inset, w - inset, h - inset);
        float radius = Math.min(w, h) / 2f;

        bgPaint.setColor(fillColor);
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint);

        borderPaint.setColor(strokeColor);
        canvas.drawRoundRect(bgRect, radius, radius, borderPaint);

        float rOuter = Math.min(w, h) * 0.265f;
        float rHole = rOuter * 0.355f;
        buildGearPath(rOuter);

        canvas.save();
        canvas.translate(cx, cy);
        canvas.rotate(gearAngle);

        gearPaint.setColor(iconColor);
        canvas.drawPath(gearPath, gearPaint);

        holePaint.setColor(fillColor);
        canvas.drawCircle(0f, 0f, rHole, holePaint);

        canvas.restore();
    }
}
