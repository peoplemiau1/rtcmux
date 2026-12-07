package ru.rtcmux.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

public final class GearIconView extends View {
    private boolean active = false;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gearFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint toothPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint holePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bgRect = new RectF();

    public GearIconView(Context context) {
        super(context);
        float d = context.getResources().getDisplayMetrics().density;

        bgPaint.setStyle(Paint.Style.FILL);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(1.0f * d);

        gearFillPaint.setStyle(Paint.Style.FILL);

        toothPaint.setStyle(Paint.Style.STROKE);
        toothPaint.setStrokeWidth(2.3f * d);
        toothPaint.setStrokeCap(Paint.Cap.ROUND);

        holePaint.setStyle(Paint.Style.FILL);

        setClickable(true);
        setFocusable(true);
    }

    public void setActive(boolean isActive) {
        if (this.active != isActive) {
            this.active = isActive;
            animate().rotation(isActive ? 60f : 0f).setDuration(220).start();
            invalidate();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                animate().scaleX(0.90f).scaleY(0.90f).setDuration(80).start();
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                animate().scaleX(1.0f).scaleY(1.0f).setDuration(130).start();
                break;
        }
        return super.onTouchEvent(event);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float d = getResources().getDisplayMetrics().density;

        int fillColor = active ? 0xFFFFFFFF : 0xFF0A0A0A;
        int strokeColor = active ? 0xFFFFFFFF : 0xFF444444;
        int iconColor = active ? 0xFF000000 : 0xFFFFFFFF;

        float inset = 0.75f * d;
        bgRect.set(inset, inset, w - inset, h - inset);
        float radius = Math.min(w, h) / 2f;

        bgPaint.setColor(fillColor);
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint);

        borderPaint.setColor(strokeColor);
        canvas.drawRoundRect(bgRect, radius, radius, borderPaint);

        gearFillPaint.setColor(iconColor);
        toothPaint.setColor(iconColor);
        holePaint.setColor(fillColor);

        float rBody = 5.3f * d;
        float rToothStart = 4.5f * d;
        float rToothEnd = 6.7f * d;
        float rHole = 2.5f * d;

        for (int i = 0; i < 8; i++) {
            double rad = Math.toRadians(i * 45.0);
            float cos = (float) Math.cos(rad);
            float sin = (float) Math.sin(rad);
            canvas.drawLine(
                    cx + cos * rToothStart,
                    cy + sin * rToothStart,
                    cx + cos * rToothEnd,
                    cy + sin * rToothEnd,
                    toothPaint
            );
        }

        canvas.drawCircle(cx, cy, rBody, gearFillPaint);
        canvas.drawCircle(cx, cy, rHole, holePaint);
    }
}
