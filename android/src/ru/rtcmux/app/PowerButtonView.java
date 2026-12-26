package ru.rtcmux.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.OvershootInterpolator;

public final class PowerButtonView extends View {
    private RtcmuxVpnService.State state = RtcmuxVpnService.State.OFFLINE;
    private float sweepAngle = 0f;
    private float pulsePhase = 0f;
    private float activityLevel = 0f;
    private boolean rippleDark = false;
    private float lastDiscRadius = -1f;

    private final Paint outerRingFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outerRingStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bloomPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint discPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint discStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF trackRect = new RectF();
    private final RectF iconRect = new RectF();

    private RadialGradient offlineShader;
    private RadialGradient bloomShader;
    private float lastBloomRadius = -1f;

    public PowerButtonView(Context context) {
        super(context);
        float d = context.getResources().getDisplayMetrics().density;

        outerRingFill.setStyle(Paint.Style.FILL);
        outerRingFill.setColor(0xFF131313);

        outerRingStroke.setStyle(Paint.Style.STROKE);
        outerRingStroke.setStrokeWidth(1.2f * d);
        outerRingStroke.setColor(0xFF2B2B2B);

        bloomPaint.setStyle(Paint.Style.FILL);

        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(5.5f * d);
        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        trackPaint.setColor(0xFF262626);

        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeWidth(5.5f * d);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        arcPaint.setColor(0xFFFFFFFF);

        discPaint.setStyle(Paint.Style.FILL);

        discStrokePaint.setStyle(Paint.Style.STROKE);
        discStrokePaint.setStrokeWidth(1.4f * d);

        iconPaint.setStyle(Paint.Style.STROKE);
        iconPaint.setStrokeWidth(5.4f * d);
        iconPaint.setStrokeCap(Paint.Cap.ROUND);

        updateForegroundRipple(false);
        setContentDescription("Toggle connection");
        setClickable(true);
        setFocusable(true);
    }

    private void updateForegroundRipple(boolean dark) {
        this.rippleDark = dark;
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        int rippleColor = dark ? 0x1F000000 : 0x22FFFFFF;
        setForeground(new RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask));
    }

    public void setState(RtcmuxVpnService.State newState) {
        if (this.state != newState) {
            this.state = newState;
            boolean wantDark = (newState == RtcmuxVpnService.State.CONNECTED);
            if (wantDark != rippleDark) {
                updateForegroundRipple(wantDark);
            }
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
                animate().scaleX(0.92f).scaleY(0.92f).setDuration(85)
                        .setInterpolator(null).start();
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                animate().scaleX(1.0f).scaleY(1.0f).setDuration(220)
                        .setInterpolator(new OvershootInterpolator(1.8f)).start();
                break;
        }
        return super.onTouchEvent(event);
    }

    private void ensureShaders(float cx, float cy, float rDisc, float rBloom) {
        if (Math.abs(rDisc - lastDiscRadius) > 0.5f) {
            lastDiscRadius = rDisc;
            offlineShader = new RadialGradient(
                    cx, cy - rDisc * 0.35f, rDisc * 1.45f,
                    new int[]{0xFF2B2B2B, 0xFF1F1F1F, 0xFF171717},
                    new float[]{0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP
            );
        }
        if (Math.abs(rBloom - lastBloomRadius) > 0.5f) {
            lastBloomRadius = rBloom;
            bloomShader = new RadialGradient(
                    cx, cy, rBloom,
                    new int[]{0x44FFFFFF, 0x18FFFFFF, 0x00FFFFFF},
                    new float[]{0.55f, 0.80f, 1f},
                    Shader.TileMode.CLAMP
            );
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float d = getResources().getDisplayMetrics().density;
        float minDim = Math.min(w, h);

        float rBloom = minDim * 0.5f;
        float rOuter = minDim * 0.455f;
        float rTrack = minDim * 0.405f;
        float rDiscBase = minDim * 0.345f;

        ensureShaders(cx, cy, rDiscBase, rBloom);

        if (state == RtcmuxVpnService.State.CONNECTED) {
            float breath = 0.5f + 0.5f * (float) Math.sin(Math.toRadians(pulsePhase));
            int bloomAlpha = Math.min(255, Math.round(135 + 65 * breath + 55 * activityLevel));
            bloomPaint.setShader(bloomShader);
            bloomPaint.setAlpha(bloomAlpha);
            canvas.drawCircle(cx, cy, rBloom, bloomPaint);

            // Outer sculpted ring
            outerRingFill.setColor(0xFF1C1C1C);
            outerRingStroke.setColor(0x45FFFFFF);
            canvas.drawCircle(cx, cy, rOuter, outerRingFill);
            canvas.drawCircle(cx, cy, rOuter, outerRingStroke);

            // Crisp luminous progress halo ring
            trackPaint.setColor(0x30FFFFFF);
            trackPaint.setStrokeWidth(4.0f * d);
            canvas.drawCircle(cx, cy, rTrack, trackPaint);

            float rDisc = rDiscBase + (1.8f + 1.6f * activityLevel) * d * breath;
            discPaint.setShader(null);
            discPaint.setColor(0xFFFFFFFF);
            canvas.drawCircle(cx, cy, rDisc, discPaint);

            iconPaint.setColor(0xFF000000);
            pulsePhase = (pulsePhase + 2.4f + activityLevel * 5.0f) % 360f;
            postInvalidateOnAnimation();
        } else if (state == RtcmuxVpnService.State.CONNECTING) {
            outerRingFill.setColor(0xFF141414);
            outerRingStroke.setColor(0xFF2D2D2D);
            canvas.drawCircle(cx, cy, rOuter, outerRingFill);
            canvas.drawCircle(cx, cy, rOuter, outerRingStroke);

            // Thick M3 Expressive progress track + rotating arc
            trackPaint.setColor(0xFF2A2A2A);
            trackPaint.setStrokeWidth(5.8f * d);
            canvas.drawCircle(cx, cy, rTrack, trackPaint);

            trackRect.set(cx - rTrack, cy - rTrack, cx + rTrack, cy + rTrack);
            float breath = 0.5f + 0.5f * (float) Math.sin(Math.toRadians(sweepAngle * 1.5f));
            arcPaint.setStrokeWidth(5.8f * d);
            arcPaint.setColor(0xFFFFFFFF);
            canvas.drawArc(trackRect, sweepAngle - 90f, 88f + 34f * breath, false, arcPaint);

            float rDisc = rDiscBase - 2.0f * d * (1f - breath);
            discPaint.setShader(offlineShader);
            discPaint.setAlpha(255);
            canvas.drawCircle(cx, cy, rDisc, discPaint);

            discStrokePaint.setColor(0xFF3E3E3E);
            canvas.drawCircle(cx, cy, rDisc, discStrokePaint);

            iconPaint.setColor(0xFFF3F3F3);
            sweepAngle = (sweepAngle + 5.8f) % 360f;
            postInvalidateOnAnimation();
        } else {
            // Layered Material 3 tonal disc (offline)
            outerRingFill.setColor(0xFF131313);
            outerRingStroke.setColor(0xFF2C2C2C);
            canvas.drawCircle(cx, cy, rOuter, outerRingFill);
            canvas.drawCircle(cx, cy, rOuter, outerRingStroke);

            // Inner elevated recessed track ring
            trackPaint.setColor(0xFF202020);
            trackPaint.setStrokeWidth(4.5f * d);
            canvas.drawCircle(cx, cy, rTrack, trackPaint);

            discPaint.setShader(offlineShader);
            discPaint.setAlpha(255);
            canvas.drawCircle(cx, cy, rDiscBase, discPaint);

            discStrokePaint.setColor(0xFF424242);
            canvas.drawCircle(cx, cy, rDiscBase, discStrokePaint);

            iconPaint.setColor(0xFFF5F5F5);
        }

        // Bold sculpted power symbol
        float ir = rDiscBase * 0.30f;
        iconRect.set(cx - ir, cy - ir + 1.5f * d, cx + ir, cy + ir + 1.5f * d);
        canvas.drawArc(iconRect, -50f, 280f, false, iconPaint);
        canvas.drawLine(cx, cy - ir * 1.18f + 1.5f * d, cx, cy - ir * 0.08f + 1.5f * d, iconPaint);
    }
}
