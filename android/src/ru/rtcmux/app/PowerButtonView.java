package ru.rtcmux.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

public final class PowerButtonView extends View {
    private RtcmuxVpnService.State state = RtcmuxVpnService.State.OFFLINE;
    private float sweepAngle = 0f;
    private float pulsePhase = 0f;
    private float activityLevel = 0f;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF ringRect = new RectF();
    private final RectF iconRect = new RectF();

    public PowerButtonView(Context context) {
        super(context);
        float d = context.getResources().getDisplayMetrics().density;

        fillPaint.setStyle(Paint.Style.FILL);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2.6f * d);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);

        tickPaint.setStyle(Paint.Style.STROKE);
        tickPaint.setStrokeCap(Paint.Cap.ROUND);

        iconPaint.setStyle(Paint.Style.STROKE);
        iconPaint.setStrokeWidth(3.4f * d);
        iconPaint.setStrokeCap(Paint.Cap.ROUND);

        setClickable(true);
        setFocusable(true);
    }

    public void setState(RtcmuxVpnService.State newState) {
        if (this.state != newState) {
            this.state = newState;
            invalidate();
        }
    }

    public void setActivityLevel(float level) {
        float clamped = Math.max(0f, Math.min(1f, level));
        if (Math.abs(clamped - this.activityLevel) > 0.02f) {
            this.activityLevel = clamped;
            if (state == RtcmuxVpnService.State.CONNECTED) {
                invalidate();
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start();
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                animate().scaleX(1.0f).scaleY(1.0f).setDuration(140).start();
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
        float rOuter = Math.min(w, h) / 2f - 4f * d;
        float rTickIn = rOuter - 9f * d;
        float rDial = rTickIn - 10f * d;

        int ticks = 36;
        for (int i = 0; i < ticks; i++) {
            float deg = i * (360f / ticks);
            double rad = Math.toRadians(deg - 90f);
            boolean major = (i % 9 == 0);
            float len = major ? 9.5f * d : 5.5f * d;
            float r0 = rOuter - len;
            float r1 = rOuter;

            int color;
            if (state == RtcmuxVpnService.State.CONNECTED) {

                float wave = 0.5f + 0.5f * (float) Math.sin(Math.toRadians(deg - pulsePhase));
                int alpha = (int) (95 + (major ? 110 : 65) * (0.55f + 0.45f * wave) + 45 * activityLevel);
                alpha = Math.min(255, alpha);
                color = (alpha << 24) | 0x00FFFFFF;
            } else if (state == RtcmuxVpnService.State.CONNECTING) {
                float diff = ((deg - sweepAngle) % 360f + 360f) % 360f;
                if (diff < 75f) {
                    int alpha = (int) (255 * (1f - diff / 75f));
                    color = (Math.max(48, alpha) << 24) | 0x00FFFFFF;
                } else {
                    color = major ? 0xFF3A3A3A : 0xFF202020;
                }
            } else {
                color = major ? 0xFF454545 : 0xFF222222;
            }

            tickPaint.setColor(color);
            tickPaint.setStrokeWidth((major ? 2.0f : 1.2f) * d);
            canvas.drawLine(
                    cx + (float) Math.cos(rad) * r0,
                    cy + (float) Math.sin(rad) * r0,
                    cx + (float) Math.cos(rad) * r1,
                    cy + (float) Math.sin(rad) * r1,
                    tickPaint
            );
        }

        if (state == RtcmuxVpnService.State.CONNECTED) {
            fillPaint.setColor(0xFFFFFFFF);
            canvas.drawCircle(cx, cy, rDial, fillPaint);
            iconPaint.setColor(0xFF000000);
            pulsePhase = (pulsePhase + 2.2f + activityLevel * 5.0f) % 360f;
            postInvalidateOnAnimation();
        } else {
            fillPaint.setColor(0xFF0B0B0B);
            canvas.drawCircle(cx, cy, rDial, fillPaint);

            ringPaint.setColor(state == RtcmuxVpnService.State.CONNECTING ? 0xFF2E2E2E : 0xFFFFFFFF);
            canvas.drawCircle(cx, cy, rDial, ringPaint);

            if (state == RtcmuxVpnService.State.CONNECTING) {
                ringRect.set(cx - rDial, cy - rDial, cx + rDial, cy + rDial);
                ringPaint.setColor(0xFFFFFFFF);
                canvas.drawArc(ringRect, sweepAngle - 90f, 100f, false, ringPaint);
                sweepAngle = (sweepAngle + 6.5f) % 360f;
                postInvalidateOnAnimation();
            }
            iconPaint.setColor(0xFFFFFFFF);
        }

        float ir = rDial * 0.30f;
        iconRect.set(cx - ir, cy - ir, cx + ir, cy + ir);
        canvas.drawArc(iconRect, -55f, 290f, false, iconPaint);
        canvas.drawLine(cx, cy - ir * 1.20f, cx, cy - ir * 0.12f, iconPaint);
    }
}
