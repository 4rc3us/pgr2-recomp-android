package org.recomp.pgr2;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.util.Arrays;

/**
 * Translucent on-screen Xbox controller overlay for Project Gotham Racing 2 on Android.
 * Renders directly in Android's UI layer above the Vulkan SurfaceView with zero GPU render-pass
 * overhead and forwards exact multi-touch analog/digital state directly to C++ via JNI.
 */
public class TouchControlsView extends View {
    // Must match input::Control enum order in sdk/runtime/core/input.h
    private static final int CTRL_UP = 0;
    private static final int CTRL_DOWN = 1;
    private static final int CTRL_LEFT = 2;
    private static final int CTRL_RIGHT = 3;
    private static final int CTRL_START = 4;
    private static final int CTRL_BACK = 5;
    private static final int CTRL_A = 8;
    private static final int CTRL_B = 9;
    private static final int CTRL_X = 10;
    private static final int CTRL_Y = 11;
    private static final int CTRL_BLACK = 12;
    private static final int CTRL_WHITE = 13;
    private static final int CTRL_LT = 14;
    private static final int CTRL_RT = 15;
    private static final int CTRL_LS_LEFT = 16;
    private static final int CTRL_LS_RIGHT = 17;
    private static final int CTRL_LS_UP = 18;
    private static final int CTRL_LS_DOWN = 19;
    private static final int CTRL_COUNT = 24;

    private static final int SHAPE_CIRCLE = 0;
    private static final int SHAPE_ROUND_RECT = 1;

    private static final class ButtonDef {
        final int control; // -1 for local UI toggle
        final String label;
        final String subLabel;
        final int accentColor;
        final int shape;
        float cx, cy, rx, ry;
        final RectF rect = new RectF();
        boolean pressed;

        ButtonDef(int control, String label, String subLabel, int accentColor, int shape) {
            this.control = control;
            this.label = label;
            this.subLabel = subLabel;
            this.accentColor = accentColor;
            this.shape = shape;
        }

        void setCircle(float cx, float cy, float r) {
            this.cx = cx;
            this.cy = cy;
            this.rx = r;
            this.ry = r;
            this.rect.set(cx - r, cy - r, cx + r, cy + r);
        }

        void setRoundRect(float cx, float cy, float halfW, float halfH) {
            this.cx = cx;
            this.cy = cy;
            this.rx = halfW;
            this.ry = halfH;
            this.rect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
        }

        boolean hitTest(float x, float y, float slop) {
            if (shape == SHAPE_CIRCLE) {
                float dx = x - cx;
                float dy = y - cy;
                float r = rx + slop;
                return dx * dx + dy * dy <= r * r;
            }
            return x >= rect.left - slop && x <= rect.right + slop
                && y >= rect.top - slop && y <= rect.bottom + slop;
        }
    }

    // Visibility modes: 0 = normal, 1 = dim, 2 = hidden (restore pill only)
    private int visibilityMode = 0;

    // Analog left stick state
    private float stickCx, stickCy, stickRadius, knobRadius;
    private int stickPointerId = MotionEvent.INVALID_POINTER_ID;
    private float stickX = 0f; // -1..1
    private float stickY = 0f; // -1..1

    // D-pad geometry
    private float dpadCx, dpadCy, dpadArmLen, dpadArmHalfW;

    // Toggle button (separate from game controls)
    private final ButtonDef toggleBtn = new ButtonDef(-1, "PAD", null, 0xFFD0D8E4, SHAPE_ROUND_RECT);
    private int togglePointerId = MotionEvent.INVALID_POINTER_ID;

    // Game buttons
    private final ButtonDef btnLB = new ButtonDef(CTRL_WHITE, "LB", null, 0xFFE2E8F0, SHAPE_ROUND_RECT);
    private final ButtonDef btnRB = new ButtonDef(CTRL_BLACK, "RB", null, 0xFFE2E8F0, SHAPE_ROUND_RECT);
    private final ButtonDef btnBack = new ButtonDef(CTRL_BACK, "BACK", null, 0xFFCBD5E1, SHAPE_ROUND_RECT);
    private final ButtonDef btnStart = new ButtonDef(CTRL_START, "START", null, 0xFFCBD5E1, SHAPE_ROUND_RECT);

    private final ButtonDef btnA = new ButtonDef(CTRL_A, "A", null, 0xFF34D058, SHAPE_CIRCLE);
    private final ButtonDef btnB = new ButtonDef(CTRL_B, "B", null, 0xFFF04444, SHAPE_CIRCLE);
    private final ButtonDef btnX = new ButtonDef(CTRL_X, "X", null, 0xFF3B82F6, SHAPE_CIRCLE);
    private final ButtonDef btnY = new ButtonDef(CTRL_Y, "Y", null, 0xFFF5B727, SHAPE_CIRCLE);

    private final ButtonDef btnBrake = new ButtonDef(CTRL_LT, "BRK", "LT", 0xFFEF4444, SHAPE_ROUND_RECT);
    private final ButtonDef btnGas = new ButtonDef(CTRL_RT, "GAS", "RT", 0xFF22C55E, SHAPE_ROUND_RECT);

    private final ButtonDef[] gameButtons = new ButtonDef[] {
        btnLB, btnRB, btnBack, btnStart,
        btnA, btnB, btnX, btnY,
        btnBrake, btnGas
    };

    private boolean dpadUp, dpadDown, dpadLeft, dpadRight;

    private final float[] controlState = new float[CTRL_COUNT];
    private final float[] lastSentState = new float[CTRL_COUNT];

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();
    private final RectF tmpRect = new RectF();

    public static native void nativeSetTouchControls(float[] values);

    public TouchControlsView(Context context) {
        super(context);
        setWillNotDraw(false);
        setClickable(true);
        setFocusable(false);

        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);

        textPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        textPaint.setTextAlign(Paint.Align.CENTER);

        subTextPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        subTextPaint.setTextAlign(Paint.Align.CENTER);

        iconPaint.setStyle(Paint.Style.FILL);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutControls(w, h);
    }

    private void layoutControls(int w, int h) {
        if (w <= 0 || h <= 0) return;
        float W = w;
        float H = h;
        float u = Math.min(H, W * 0.5625f); // scales cleanly on 16:9 and ultrawide 19.5:9 displays

        // Top shoulders (inset safely from rounded display corners & camera cutout)
        float shoulderW = u * 0.072f;
        float shoulderH = u * 0.034f;
        btnLB.setRoundRect(W * 0.068f, H * 0.110f, shoulderW, shoulderH);
        btnRB.setRoundRect(W * 0.932f, H * 0.110f, shoulderW, shoulderH);

        // Top-center utility pills (clear of PGR2's HUD and rearview mirror)
        float pillW = u * 0.062f;
        float pillH = u * 0.028f;
        float topY = H * 0.064f;
        btnBack.setRoundRect(W * 0.422f, topY, pillW, pillH);
        btnStart.setRoundRect(W * 0.506f, topY, pillW, pillH);
        toggleBtn.setRoundRect(W * 0.588f, topY, u * 0.052f, pillH);

        // Left side: D-Pad (upper-mid) + Analog Steering Stick (lower-left, clear of minimap)
        dpadCx = W * 0.088f;
        dpadCy = H * 0.355f;
        dpadArmLen = u * 0.112f;
        dpadArmHalfW = u * 0.037f;

        stickCx = W * 0.098f;
        stickCy = H * 0.755f;
        stickRadius = u * 0.146f;
        knobRadius = u * 0.060f;

        // Right side: Xbox ABXY diamond (upper-mid-right)
        float abxyCx = W * 0.900f;
        float abxyCy = H * 0.365f;
        float btnR = u * 0.051f;
        float spread = u * 0.104f;
        btnY.setCircle(abxyCx, abxyCy - spread, btnR);
        btnA.setCircle(abxyCx, abxyCy + spread, btnR);
        btnX.setCircle(abxyCx - spread, abxyCy, btnR);
        btnB.setCircle(abxyCx + spread, abxyCy, btnR);

        // Right side: Racing Pedals (BRK / LT and GAS / RT), framed right of speedometer readout
        btnGas.setRoundRect(W * 0.946f, H * 0.765f, u * 0.052f, u * 0.130f);
        btnBrake.setRoundRect(W * 0.874f, H * 0.815f, u * 0.046f, u * 0.096f);
    }

    public void clearAll() {
        stickPointerId = MotionEvent.INVALID_POINTER_ID;
        togglePointerId = MotionEvent.INVALID_POINTER_ID;
        stickX = 0f;
        stickY = 0f;
        dpadUp = dpadDown = dpadLeft = dpadRight = false;
        for (ButtonDef b : gameButtons) b.pressed = false;
        toggleBtn.pressed = false;
        Arrays.fill(controlState, 0f);
        pushNativeState(true);
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int actionIndex = event.getActionIndex();
        int actionPointerId = event.getPointerId(actionIndex);
        float slop = Math.max(12f, getHeight() * 0.016f);

        // In hidden mode, only intercept touches on the small restore pill
        if (visibilityMode == 2) {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                float px = event.getX(actionIndex);
                float py = event.getY(actionIndex);
                if (toggleBtn.hitTest(px, py, slop * 1.5f)) {
                    togglePointerId = actionPointerId;
                    toggleBtn.pressed = true;
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    invalidate();
                    return true;
                }
                return false;
            }
            if (togglePointerId != MotionEvent.INVALID_POINTER_ID) {
                if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                        && actionPointerId == togglePointerId) {
                    togglePointerId = MotionEvent.INVALID_POINTER_ID;
                    toggleBtn.pressed = false;
                    visibilityMode = 0;
                    invalidate();
                    return true;
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    togglePointerId = MotionEvent.INVALID_POINTER_ID;
                    toggleBtn.pressed = false;
                    invalidate();
                    return true;
                }
                return true;
            }
            return false;
        }

        // Handle visibility toggle pill press/release
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            float px = event.getX(actionIndex);
            float py = event.getY(actionIndex);
            if (toggleBtn.hitTest(px, py, slop)) {
                togglePointerId = actionPointerId;
                toggleBtn.pressed = true;
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                invalidate();
                return true;
            }
            // Capture stick pointer if finger starts near the analog steering stick
            if (stickPointerId == MotionEvent.INVALID_POINTER_ID) {
                float dx = px - stickCx;
                float dy = py - stickCy;
                float grabR = stickRadius * 1.30f;
                if (dx * dx + dy * dy <= grabR * grabR) {
                    stickPointerId = actionPointerId;
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                }
            }
        }

        if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                && actionPointerId == togglePointerId) {
            togglePointerId = MotionEvent.INVALID_POINTER_ID;
            toggleBtn.pressed = false;
            visibilityMode = (visibilityMode + 1) % 3;
            if (visibilityMode == 2) {
                clearAll();
            } else {
                invalidate();
            }
            return true;
        }

        if (action == MotionEvent.ACTION_CANCEL) {
            clearAll();
            return true;
        }

        if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                && actionPointerId == stickPointerId) {
            stickPointerId = MotionEvent.INVALID_POINTER_ID;
            stickX = 0f;
            stickY = 0f;
        }

        // Track previously pressed buttons for crisp haptic tick on fresh presses
        boolean[] wasPressed = new boolean[gameButtons.length];
        for (int i = 0; i < gameButtons.length; i++) {
            wasPressed[i] = gameButtons[i].pressed;
            gameButtons[i].pressed = false;
        }
        boolean wasDpad = dpadUp || dpadDown || dpadLeft || dpadRight;
        dpadUp = dpadDown = dpadLeft = dpadRight = false;

        int skipIndex = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
            ? actionIndex : -1;

        boolean stickUpdated = false;
        int count = event.getPointerCount();
        for (int i = 0; i < count; i++) {
            if (i == skipIndex) continue;
            int pid = event.getPointerId(i);
            if (pid == togglePointerId) continue;

            float px = event.getX(i);
            float py = event.getY(i);

            if (pid == stickPointerId) {
                float dx = (px - stickCx) / Math.max(stickRadius, 1f);
                float dy = (py - stickCy) / Math.max(stickRadius, 1f);
                float mag = (float) Math.hypot(dx, dy);
                if (mag > 1f) {
                    dx /= mag;
                    dy /= mag;
                }
                stickX = dx;
                stickY = dy;
                stickUpdated = true;
                continue;
            }

            // Check game buttons
            boolean hitAny = false;
            for (ButtonDef b : gameButtons) {
                if (b.hitTest(px, py, slop)) {
                    b.pressed = true;
                    hitAny = true;
                }
            }
            if (hitAny) continue;

            // Check D-pad cross
            float ddx = px - dpadCx;
            float ddy = py - dpadCy;
            float dpadR = dpadArmLen + slop * 1.2f;
            if (Math.abs(ddx) <= dpadR && Math.abs(ddy) <= dpadR) {
                float dead = dpadArmHalfW * 0.45f;
                if (Math.abs(ddx) >= Math.abs(ddy)) {
                    if (ddx < -dead) dpadLeft = true;
                    else if (ddx > dead) dpadRight = true;
                } else {
                    if (ddy < -dead) dpadUp = true;
                    else if (ddy > dead) dpadDown = true;
                }
            }
        }

        if (!stickUpdated && stickPointerId == MotionEvent.INVALID_POINTER_ID) {
            stickX = 0f;
            stickY = 0f;
        }

        // Haptic feedback on newly pressed digital/pedal controls
        boolean newPress = (!wasDpad && (dpadUp || dpadDown || dpadLeft || dpadRight));
        for (int i = 0; i < gameButtons.length; i++) {
            if (gameButtons[i].pressed && !wasPressed[i]) newPress = true;
        }
        if (newPress) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        }

        // Assemble normalized 24-channel Xbox control state
        Arrays.fill(controlState, 0f);
        if (dpadUp) controlState[CTRL_UP] = 1f;
        if (dpadDown) controlState[CTRL_DOWN] = 1f;
        if (dpadLeft) controlState[CTRL_LEFT] = 1f;
        if (dpadRight) controlState[CTRL_RIGHT] = 1f;

        for (ButtonDef b : gameButtons) {
            if (b.pressed && b.control >= 0 && b.control < CTRL_COUNT) {
                controlState[b.control] = 1f;
            }
        }

        // Smooth steering response with small center deadzone
        float sx = applyDeadzone(stickX, 0.08f);
        float sy = applyDeadzone(stickY, 0.14f);
        if (sx < 0f) controlState[CTRL_LS_LEFT] = -sx;
        else if (sx > 0f) controlState[CTRL_LS_RIGHT] = sx;
        if (sy < 0f) controlState[CTRL_LS_UP] = -sy;
        else if (sy > 0f) controlState[CTRL_LS_DOWN] = sy;

        pushNativeState(false);
        invalidate();
        return true;
    }

    private static float applyDeadzone(float v, float dz) {
        float av = Math.abs(v);
        if (av <= dz) return 0f;
        float scaled = (av - dz) / (1f - dz);
        return v < 0f ? -scaled : scaled;
    }

    private void pushNativeState(boolean force) {
        if (!force && Arrays.equals(controlState, lastSentState)) return;
        System.arraycopy(controlState, 0, lastSentState, 0, CTRL_COUNT);
        try {
            nativeSetTouchControls(controlState);
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (getWidth() <= 0 || getHeight() <= 0) return;

        float u = Math.min(getHeight(), getWidth() * 0.5625f);
        float strokeW = Math.max(2f, u * 0.0032f);

        // Hidden mode: draw only a minimal subtle restore pill at top-center
        if (visibilityMode == 2) {
            drawButton(canvas, toggleBtn, 0.24f, strokeW, u, "SHOW");
            return;
        }

        float opacity = (visibilityMode == 1) ? 0.36f : 0.78f;

        // Analog steering stick
        drawAnalogStick(canvas, opacity, strokeW, u);

        // D-pad cross
        drawDPad(canvas, opacity, strokeW);

        // All Xbox game buttons & pedals
        for (ButtonDef b : gameButtons) {
            drawButton(canvas, b, opacity, strokeW, u, b.label);
        }

        // Visibility/opacity toggle pill
        drawButton(canvas, toggleBtn, opacity * 0.85f, strokeW, u, visibilityMode == 1 ? "DIM" : "PAD");
    }

    private void drawAnalogStick(Canvas canvas, float opacity, float strokeW, float u) {
        boolean active = (stickPointerId != MotionEvent.INVALID_POINTER_ID);
        float aScale = active ? Math.min(1f, opacity + 0.20f) : opacity;

        // Outer steering well
        fillPaint.setColor(withAlpha(0xFF0A0D14, active ? 0.58f * aScale : 0.44f * aScale));
        canvas.drawCircle(stickCx, stickCy, stickRadius, fillPaint);

        // Subtle inner guide ring
        strokePaint.setStrokeWidth(strokeW * 0.8f);
        strokePaint.setColor(withAlpha(0xFFFFFFFF, 0.16f * aScale));
        canvas.drawCircle(stickCx, stickCy, stickRadius * 0.56f, strokePaint);

        // Outer rim (accent cyan/white when steering)
        strokePaint.setStrokeWidth(active ? strokeW * 1.45f : strokeW);
        strokePaint.setColor(withAlpha(active ? 0xFF38BDF8 : 0xFFFFFFFF, (active ? 0.88f : 0.55f) * aScale));
        canvas.drawCircle(stickCx, stickCy, stickRadius, strokePaint);

        // Directional steering chevrons inside the ring
        float chevDist = stickRadius * 0.74f;
        float chevSize = stickRadius * 0.12f;
        drawChevron(canvas, stickCx - chevDist, stickCy, chevSize, -1, 0,
            withAlpha(stickX < -0.15f ? 0xFF38BDF8 : 0xFFFFFFFF, (stickX < -0.15f ? 0.95f : 0.36f) * aScale));
        drawChevron(canvas, stickCx + chevDist, stickCy, chevSize, 1, 0,
            withAlpha(stickX > 0.15f ? 0xFF38BDF8 : 0xFFFFFFFF, (stickX > 0.15f ? 0.95f : 0.36f) * aScale));

        // Movable thumb knob
        float travel = stickRadius - knobRadius * 0.72f;
        float kx = stickCx + stickX * travel;
        float ky = stickCy + stickY * travel;

        // Soft outer glow when active
        if (active) {
            fillPaint.setColor(withAlpha(0xFF38BDF8, 0.22f * aScale));
            canvas.drawCircle(kx, ky, knobRadius * 1.18f, fillPaint);
        }

        fillPaint.setColor(withAlpha(active ? 0xFF1E293B : 0xFF141923, 0.82f * aScale));
        canvas.drawCircle(kx, ky, knobRadius, fillPaint);

        strokePaint.setStrokeWidth(strokeW * 1.25f);
        strokePaint.setColor(withAlpha(active ? 0xFF7DD3FC : 0xFFE2E8F0, 0.85f * aScale));
        canvas.drawCircle(kx, ky, knobRadius, strokePaint);

        // Center grip dot
        fillPaint.setColor(withAlpha(active ? 0xFF38BDF8 : 0xFFFFFFFF, 0.55f * aScale));
        canvas.drawCircle(kx, ky, u * 0.011f, fillPaint);
    }

    private void drawDPad(Canvas canvas, float opacity, float strokeW) {
        float r = dpadArmHalfW * 0.38f;

        // Up
        drawDPadArm(canvas, dpadCx - dpadArmHalfW, dpadCy - dpadArmLen,
            dpadCx + dpadArmHalfW, dpadCy - dpadArmHalfW * 0.65f, r, dpadUp, opacity, strokeW, 0, -1);
        // Down
        drawDPadArm(canvas, dpadCx - dpadArmHalfW, dpadCy + dpadArmHalfW * 0.65f,
            dpadCx + dpadArmHalfW, dpadCy + dpadArmLen, r, dpadDown, opacity, strokeW, 0, 1);
        // Left
        drawDPadArm(canvas, dpadCx - dpadArmLen, dpadCy - dpadArmHalfW,
            dpadCx - dpadArmHalfW * 0.65f, dpadCy + dpadArmHalfW, r, dpadLeft, opacity, strokeW, -1, 0);
        // Right
        drawDPadArm(canvas, dpadCx + dpadArmHalfW * 0.65f, dpadCy - dpadArmHalfW,
            dpadCx + dpadArmLen, dpadCy + dpadArmHalfW, r, dpadRight, opacity, strokeW, 1, 0);

        // Center hub
        fillPaint.setColor(withAlpha(0xFF0A0D14, 0.42f * opacity));
        canvas.drawCircle(dpadCx, dpadCy, dpadArmHalfW * 0.55f, fillPaint);
    }

    private void drawDPadArm(Canvas canvas, float l, float t, float r, float b, float corner,
                             boolean pressed, float opacity, float strokeW, int dirX, int dirY) {
        float aScale = pressed ? Math.min(1f, opacity + 0.22f) : opacity;
        tmpRect.set(l, t, r, b);

        fillPaint.setColor(withAlpha(pressed ? 0xFF38BDF8 : 0xFF0B0E16, (pressed ? 0.46f : 0.46f) * aScale));
        canvas.drawRoundRect(tmpRect, corner, corner, fillPaint);

        strokePaint.setStrokeWidth(pressed ? strokeW * 1.3f : strokeW * 0.9f);
        strokePaint.setColor(withAlpha(pressed ? 0xFF7DD3FC : 0xFFFFFFFF, (pressed ? 0.92f : 0.52f) * aScale));
        canvas.drawRoundRect(tmpRect, corner, corner, strokePaint);

        float cx = (l + r) * 0.5f;
        float cy = (t + b) * 0.5f;
        float sz = Math.min(r - l, b - t) * 0.24f;
        drawChevron(canvas, cx, cy, sz, dirX, dirY,
            withAlpha(0xFFFFFFFF, (pressed ? 0.98f : 0.72f) * aScale));
    }

    private void drawChevron(Canvas canvas, float cx, float cy, float size, int dx, int dy, int color) {
        arrowPath.reset();
        if (dx != 0) {
            arrowPath.moveTo(cx + dx * size, cy);
            arrowPath.lineTo(cx - dx * size * 0.75f, cy - size * 0.85f);
            arrowPath.lineTo(cx - dx * size * 0.75f, cy + size * 0.85f);
        } else {
            arrowPath.moveTo(cx, cy + dy * size);
            arrowPath.lineTo(cx - size * 0.85f, cy - dy * size * 0.75f);
            arrowPath.lineTo(cx + size * 0.85f, cy - dy * size * 0.75f);
        }
        arrowPath.close();
        iconPaint.setColor(color);
        canvas.drawPath(arrowPath, iconPaint);
    }

    private void drawButton(Canvas canvas, ButtonDef b, float opacity, float strokeW, float u, String label) {
        boolean pressed = b.pressed;
        float aScale = pressed ? Math.min(1f, opacity + 0.22f) : opacity;
        float corner = Math.min(b.rx, b.ry) * 0.48f;

        // Outer pressed glow
        if (pressed) {
            fillPaint.setColor(withAlpha(b.accentColor, 0.26f * aScale));
            if (b.shape == SHAPE_CIRCLE) {
                canvas.drawCircle(b.cx, b.cy, b.rx * 1.16f, fillPaint);
            } else {
                tmpRect.set(b.rect);
                tmpRect.inset(-strokeW * 2.2f, -strokeW * 2.2f);
                canvas.drawRoundRect(tmpRect, corner + strokeW * 2f, corner + strokeW * 2f, fillPaint);
            }
        }

        // Translucent dark glass base + subtle accent tint when pressed
        int bgColor = pressed ? blendColors(0xFF0A0D14, b.accentColor, 0.42f) : 0xFF0A0D14;
        fillPaint.setColor(withAlpha(bgColor, (pressed ? 0.74f : 0.50f) * aScale));
        if (b.shape == SHAPE_CIRCLE) {
            canvas.drawCircle(b.cx, b.cy, b.rx, fillPaint);
        } else {
            canvas.drawRoundRect(b.rect, corner, corner, fillPaint);
        }

        // Crisp colored / white border ring
        strokePaint.setStrokeWidth(pressed ? strokeW * 1.55f : strokeW * 1.05f);
        strokePaint.setColor(withAlpha(b.accentColor, (pressed ? 0.98f : 0.72f) * aScale));
        if (b.shape == SHAPE_CIRCLE) {
            canvas.drawCircle(b.cx, b.cy, b.rx, strokePaint);
        } else {
            canvas.drawRoundRect(b.rect, corner, corner, strokePaint);
        }

        // Label text
        float textSize;
        if (b.shape == SHAPE_CIRCLE) {
            textSize = b.rx * 0.88f;
        } else if (b.subLabel != null) {
            textSize = Math.min(b.rx * 0.68f, u * 0.036f);
        } else {
            textSize = Math.min(b.ry * 0.88f, u * 0.025f);
        }
        textPaint.setTextSize(textSize);
        textPaint.setColor(withAlpha(pressed ? Color.WHITE : b.accentColor, (pressed ? 1.0f : 0.94f) * aScale));
        textPaint.setShadowLayer(strokeW * 1.6f, 0f, strokeW * 0.5f, withAlpha(Color.BLACK, 0.75f * aScale));

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baselineShift = -(fm.ascent + fm.descent) * 0.5f;

        if (b.subLabel != null) {
            canvas.drawText(label, b.cx, b.cy - b.ry * 0.16f + baselineShift, textPaint);
            subTextPaint.setTextSize(textSize * 0.68f);
            subTextPaint.setColor(withAlpha(Color.WHITE, 0.72f * aScale));
            Paint.FontMetrics sfm = subTextPaint.getFontMetrics();
            float subShift = -(sfm.ascent + sfm.descent) * 0.5f;
            canvas.drawText(b.subLabel, b.cx, b.cy + b.ry * 0.34f + subShift, subTextPaint);
        } else {
            canvas.drawText(label, b.cx, b.cy + baselineShift, textPaint);
        }
    }

    private static int withAlpha(int rgb, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (a << 24) | (rgb & 0x00FFFFFF);
    }

    private static int blendColors(int c0, int c1, float t) {
        int r = Math.round(Color.red(c0) * (1f - t) + Color.red(c1) * t);
        int g = Math.round(Color.green(c0) * (1f - t) + Color.green(c1) * t);
        int b = Math.round(Color.blue(c0) * (1f - t) + Color.blue(c1) * t);
        return Color.rgb(r, g, b);
    }
}
