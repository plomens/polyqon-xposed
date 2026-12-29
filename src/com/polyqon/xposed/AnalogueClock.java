// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * ClockFace — an analogue lock-screen clock.
 *
 * <p>The stock clock is a TextView; when {@code ls_clock_face=analogue} we hide
 * it and add a dial of our own next to it in the same parent, drawn with two
 * hands and a tick ring. The dial ticks once a minute (the second hand only when
 * {@code ls_clock_seconds} is on), so it costs nothing between frames.
 *
 * <p>Keys: {@code ls_clock_face} (text | analogue), {@code ls_clock_size},
 * {@code ls_clock_color}, {@code ls_clock_seconds}.
 */
public final class AnalogueClock {

    private static final String CLS_ANIMATABLE = "com.android.systemui.shared.clocks.AnimatableClockView";
    private static final java.util.Map<View, View> DIALS = new java.util.WeakHashMap<>();

    private AnalogueClock() {
    }

    public static String hook(ClassLoader cl) {
        Class<?> clock = Compat.findClass(cl, CLS_ANIMATABLE);
        if (clock == null) return Compat.missingClasses(CLS_ANIMATABLE);
        MethodHook apply = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (param.thisObject instanceof View) apply((View) param.thisObject);
                } catch (Throwable t) {
                    XLog.error("clockface", "apply failed", t);
                }
            }
        };
        boolean ok = Compat.attached(Xp.hookAllConstructors(clock, apply));
        ok |= Compat.attached(Xp.hookAllMethods(clock, "onAttachedToWindow", apply));
        if (ok) {
            Live.onConfig("clockface", new Runnable() {
                @Override
                public void run() {
                    java.util.List<View> views;
                    synchronized (DIALS) {
                        views = new java.util.ArrayList<>(DIALS.keySet());
                    }
                    for (View v : views) apply(v);
                }
            });
        }
        return ok ? null : "clock view found but no hookable member";
    }

    private static void apply(final View textClock) {
        String face = Config.get("ls_clock_face", "text").trim().toLowerCase();
        boolean analogue = "analogue".equals(face) || "analog".equals(face);
        View existing;
        synchronized (DIALS) {
            existing = DIALS.get(textClock);
        }
        if (!analogue) {
            if (existing != null) {
                try {
                    ((ViewGroup) existing.getParent()).removeView(existing);
                } catch (Throwable ignored) {
                }
                synchronized (DIALS) {
                    DIALS.remove(textClock);
                }
            }
            textClock.setVisibility(View.VISIBLE);
            return;
        }

        textClock.setVisibility(View.INVISIBLE);
        if (existing != null && existing.getParent() != null) {
            ((Dial) existing).invalidate();
            return;
        }
        if (!(textClock.getParent() instanceof ViewGroup)) return;
        final ViewGroup parent = (ViewGroup) textClock.getParent();
        int size = Config.getInt("ls_clock_size", 0);
        int px = Math.round((size > 0 ? size : 64) * parent.getResources().getDisplayMetrics().density);
        final Dial dial = new Dial(parent.getContext(), px);
        ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(px, px);
        dial.setLayoutParams(lp);
        parent.addView(dial);
        synchronized (DIALS) {
            DIALS.put(textClock, dial);
        }
        XLog.once("clockface", "[PolyQon] analogue clock added (" + px + "px)");
    }

    /** A simple two/three-hand dial. Ticks on the minute; no per-frame work. */
    static final class Dial extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hand = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                invalidate();
                handler.postDelayed(this, 1000L);
            }
        };

        Dial(Context context, int px) {
            super(context);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Math.max(2f, px * 0.02f));
            hand.setStrokeCap(Paint.Cap.ROUND);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            handler.removeCallbacks(tick);
            handler.postDelayed(tick, 1000L);
        }

        @Override
        protected void onDetachedFromWindow() {
            handler.removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f * 0.92f;
            int colour = parse(Config.get("ls_clock_color", ""), Color.WHITE);
            ring.setColor(colour);
            canvas.drawCircle(cx, cy, r, ring);

            boolean seconds = Config.getBoolean("ls_clock_seconds", false);
            java.util.Calendar c = java.util.Calendar.getInstance();
            float hour = c.get(java.util.Calendar.HOUR) + c.get(java.util.Calendar.MINUTE) / 60f;
            float minute = c.get(java.util.Calendar.MINUTE) + c.get(java.util.Calendar.SECOND) / 60f;
            float second = c.get(java.util.Calendar.SECOND);

            drawHand(canvas, cx, cy, r * 0.55f, hour / 12f, colour, Math.max(3f, r * 0.07f));
            drawHand(canvas, cx, cy, r * 0.78f, minute / 60f, colour, Math.max(2f, r * 0.05f));
            if (seconds) {
                drawHand(canvas, cx, cy, r * 0.84f, second / 60f,
                        (colour & 0x00FFFFFF) | 0x99000000, Math.max(1f, r * 0.025f));
            }
            canvas.drawCircle(cx, cy, Math.max(2f, r * 0.045f), hand);
        }

        private void drawHand(Canvas canvas, float cx, float cy, float len,
                              float fraction, int colour, float width) {
            hand.setColor(colour);
            hand.setStrokeWidth(width);
            double angle = Math.PI * 2 * fraction - Math.PI / 2;
            canvas.drawLine(cx, cy, cx + (float) Math.cos(angle) * len,
                    cy + (float) Math.sin(angle) * len, hand);
        }

        private static int parse(String value, int fallback) {
            if (value == null || value.isEmpty()) return fallback;
            try {
                return (int) (Long.parseLong(value.replace("#", ""), 16) | 0xFF000000L);
            } catch (Throwable t) {
                return fallback;
            }
        }
    }
}
