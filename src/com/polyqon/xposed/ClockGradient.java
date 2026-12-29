// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.graphics.LinearGradient;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.widget.TextView;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Paints a clock with the gradient configured in the PolyQon app.
 *
 * <p>The app writes {@code <prefix>_gradient_stops} as
 * {@code #RRGGBB-#RRGGBB[-#RRGGBB...]} (2-8 colours, in order), plus
 * {@code <prefix>_gradient_kind} ({@code linear}, {@code radial} or
 * {@code conic}) and {@code <prefix>_gradient_angle} (0-360, CSS convention:
 * 0 points up, 90 right).
 *
 * <p>When the stops key holds valid colours the shader goes on the text paint
 * and the flat {@code <prefix>_color} is ignored, so it can never blank the
 * gradient. An unusable key falls back to the flat colour — nothing here may
 * throw into SystemUI.
 */
final class ClockGradient {

    private static final int MIN_STOPS = 2;
    private static final int MAX_STOPS = 8;

    /** True when a stops key is present, i.e. the app turned the gradient on. */
    static boolean configured(String prefix) {
        try {
            return !Config.get(prefix + "_gradient_stops", "").trim().isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Applies (or clears) the gradient on {@code clock}. Called from every
     * place that already re-applies the clock colour, so a repaint by
     * TextAnimator / refreshFormat / doze transitions picks it up again.
     *
     * @return true when a gradient shader is now on the text paint.
     */
    static boolean apply(TextView clock, String prefix) {
        if (clock == null) return false;
        if (prefix.endsWith("#post")) prefix = prefix.substring(0, prefix.length() - 5);
        String report = prefix + "_gradient";
        try {
            String stopsValue = Config.get(prefix + "_gradient_stops", "").trim();
            if (stopsValue.isEmpty()) {
                // Switched off: drop a shader applied by an earlier pass so the
                // flat colour can be seen again.
                clearShader(clock);
                return false;
            }

            int[] colors = parseColors(stopsValue);
            if (colors == null) {
                clearShader(clock);
                StatusReport.record(report, StatusReport.SKIPPED, "invalid stops — flat colour kept");
                return false;
            }

            // The view's width is Samsung's container, which is narrower than the
            // text and re-used for every time string; the shader must span the
            // text itself (measureText) or it clamps to one stop and the last
            // glyph is clipped.
            CharSequence text = clock.getText();
            int width = (int) Math.ceil(text == null ? 0 : clock.getPaint().measureText(text.toString()));
            if (width <= 0) width = clock.getWidth();
            int height = clock.getHeight();
            if (width <= 0 || height <= 0) {
                // The restyle runs from constructors and onAttachedToWindow, i.e.
                // before the first measure pass, so the view has no bounds yet.
                // Post one retry so the shader lands after layout; the next restyle
                // (refreshFormat / doze / updateResources) covers later passes.
                final TextView target = clock;
                final String pfx = prefix;
                clock.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (target.getWidth() > 0 && target.getHeight() > 0) {
                                apply(target, pfx + "#post");
                            }
                        } catch (Throwable t) {
                            XLog.error("clock-gradient-post", "gradient post err", t);
                        }
                    }
                });
                StatusReport.record(report, StatusReport.SKIPPED, "deferred until layout");
                return false;
            }

            String kind = Config.get(prefix + "_gradient_kind", "linear").trim().toLowerCase();
            int angle = clampAngle(Config.getInt(prefix + "_gradient_angle", 180));

            // Where the text actually starts inside the view. The ramp is built in
            // the text's own space, so the origin must be the same origin TextView
            // draws from: the compound padding plus the line's own start offset.
            // getPrimaryHorizontal() alone is *layout* space (0 for a left-hand
            // line start) and missed the shared clock container's padding, which
            // put the glyphs past the end of the ramp so CLAMP painted them all in
            // the last stop — the measured "solid blue clock".
            float textLeft = 0f;
            String origin = "no-layout";
            // A measured view can still have no Layout: the restyle runs from the
            // constructor / onAttachedToWindow, before the first layout pass. The
            // gravity branch then anchors the ramp at x=0, while the ticker's glyphs
            // live at layout x=scrollX (524250) — measured 2026-11-27: solid last
            // stop (blue) with glyphs past the ramp. Defer until a layout exists.
            if (clock.getLayout() == null || clock.getLayout().getLineCount() == 0) {
                final TextView target = clock;
                final String pfx = prefix;
                clock.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (target.getLayout() != null && target.getWidth() > 0) {
                                apply(target, pfx + "#post");
                            }
                        } catch (Throwable t) {
                            XLog.error("clock-gradient-layout", "gradient layout retry", t);
                        }
                    }
                });
                StatusReport.record(report, StatusReport.SKIPPED, "deferred until layout");
                return false;
            }
            int scrollX = 0;
            try {
                scrollX = clock.getScrollX();
                int padLeft = clock.getCompoundPaddingLeft();
                android.text.Layout layout = clock.getLayout();
                if (layout != null && layout.getLineCount() > 0) {
                    textLeft = padLeft + layout.getLineLeft(0);
                    int lineWidth = (int) Math.ceil(layout.getLineWidth(0));
                    if (lineWidth > 0) width = lineWidth;
                    origin = "layout pad=" + padLeft + " lineLeft=" + layout.getLineLeft(0)
                            + " primary=" + layout.getPrimaryHorizontal(0);
                } else {
                    int content = clock.getWidth() - clock.getCompoundPaddingLeft()
                            - clock.getCompoundPaddingRight();
                    int gravity = clock.getGravity() & android.view.Gravity.HORIZONTAL_GRAVITY_MASK;
                    if (gravity == android.view.Gravity.CENTER_HORIZONTAL) {
                        textLeft = padLeft + Math.max(0f, (content - width) / 2f);
                    } else if (gravity == android.view.Gravity.RIGHT) {
                        textLeft = padLeft + Math.max(0f, content - width);
                    } else {
                        textLeft = padLeft;
                    }
                    origin = "gravity pad=" + padLeft + " content=" + content + " g=" + gravity;
                }
                // Samsung's status clock is a ticker whose layout already carries the
                // scroll offset: measured 2026-11-27, scrollX=524250 and
                // layout.getLineLeft(0)=524250. The shader is sampled in layout
                // space, so it must start at lineLeft and need no scroll maths.
                // Measured with the two wrong variants: +scrollX → every glyph the
                // first stop (solid red), -scrollX → every glyph the last stop
                // (solid blue). No adjustment is the correct origin.
                textLeft = padLeft + layout.getLineLeft(0);
                if (scrollX == 0) {
                    float maxLeft = Math.max(0f, clock.getWidth() - width);
                    if (textLeft < 0f) textLeft = 0f;
                    if (textLeft > maxLeft) textLeft = maxLeft;
                }
            } catch (Throwable t) {
                textLeft = 0f;
                origin = "err " + t;
            }
            int[] loc = new int[2];
            try {
                clock.getLocationOnScreen(loc);
            } catch (Throwable ignored) {
            }
            XLog.once("clock-gradient-origin-" + prefix,
                    "[PolyQon] clock origin x=" + loc[0] + " y=" + loc[1]
                            + " view=" + clock.getWidth() + "x" + clock.getHeight()
                            + " scrollX=" + scrollX
                            + " textW=" + width + " left=" + textLeft + " " + origin);

            Shader shader;
            if ("radial".equals(kind)) {
                float radius = Math.max(width, height) / 2f;
                android.graphics.RadialGradient rg = new android.graphics.RadialGradient(
                        textLeft + width / 2f, height / 2f, radius,
                        colors, null, Shader.TileMode.CLAMP);
                shader = rg;
            } else if ("conic".equals(kind)) {
                shader = new SweepGradient(textLeft + width / 2f, height / 2f, colors, null);
            } else {
                shader = linear(colors, width, height, angle, textLeft);
            }

            // Android multiplies the text colour's alpha with the shader, so a
            // cleared/transparent colour renders the gradient invisible. Force an
            // opaque base before the shader goes on (the alpha-multiply trap).
            StatusBarClock.GRADIENT_PAINTING.set(Boolean.TRUE);
            try {
                clock.setTextColor(0xFFFFFFFF);
            } finally {
                StatusBarClock.GRADIENT_PAINTING.remove();
            }
            // A gradient has no contrast guard of its own: on a busy or bright
            // wallpaper the stop colours can vanish (measured on the Fold 6 inner
            // display, 2026-11-20 — red over yellow was invisible). A 1 px dark
            // shadow keeps any ramp legible without changing its colours.
            try {
                clock.setShadowLayer(2f, 0f, 1f, 0xCC000000);
            } catch (Throwable ignored) {
            }
            CLOCKS.put(clock, prefix);
            registerLive();
            clock.getPaint().setShader(shader);
            XLog.once("clock-gradient-bounds-" + prefix,
                    "[PolyQon] clock gradient bounds w=" + width + " h=" + height
                            + " text=\"" + clock.getText() + "\"");
            // Does the shader survive the next frames, or does Samsung repaint
            // over it? One delayed check answers that instead of guessing.
            final TextView later = clock;
            final String pfx2 = prefix;
            later.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        boolean has = later.getPaint().getShader() != null;
                        XLog.once("clock-gradient-survive-" + pfx2,
                                "[PolyQon] clock gradient after 250ms: shader=" + has
                                        + " colour=" + String.format("#%08X", later.getCurrentTextColor()));
                    } catch (Throwable ignored) {
                    }
                }
            }, 250);
            clock.invalidate();
            StatusReport.record(report, StatusReport.INSTALLED,
                    "stops=" + colors.length + " kind=" + kind + " angle=" + angle);
            XLog.once("clock-gradient-" + prefix,
                    "[PolyQon] " + prefix + " clock gradient: " + colors.length
                            + " stops, " + kind + " " + angle + "°");
            return true;
        } catch (Throwable t) {
            // A broken shader must never leave the clock invisible.
            clearShader(clock);
            StatusReport.record(report, StatusReport.FAILED, String.valueOf(t));
            XLog.error("clock-gradient-" + prefix, "clock gradient err", t);
            return false;
        }
    }

    /**
     * CSS angles start at "up" and run clockwise; Android's y axis points
     * down, so the direction vector is (sin a, -cos a). The line runs through
     * the centre and is long enough to cover the view at any angle.
     */
    private static Shader linear(int[] colors, int width, int height, int angle, float left) {
        double rad = Math.toRadians(angle);
        float dx = (float) Math.sin(rad);
        float dy = (float) -Math.cos(rad);
        float half = (Math.abs(dx) * width + Math.abs(dy) * height) / 2f;
        float cx = width / 2f;
        float cy = height / 2f;
        // The text is drawn inside a wider view (centred), so a shader anchored at
        // 0..width sits to the left of every glyph and clamps to the last colour —
        // which is exactly the "single colour clock" we measured. Shift it onto
        // the text's own origin.
        android.graphics.LinearGradient g = new android.graphics.LinearGradient(
                cx - dx * half, cy - dy * half,
                cx + dx * half, cy + dy * half, colors, null, Shader.TileMode.CLAMP);
        if (left != 0f) {
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setTranslate(left, 0f);
            g.setLocalMatrix(m);
        }
        return g;
    }

    /** "#FF2D00-#3B82F6" -> {0xFFFF2D00, 0xFF3B82F6}; null when unusable. */
    private static int[] parseColors(String value) {
        String[] parts = value.split("-");
        if (parts.length < MIN_STOPS || parts.length > MAX_STOPS) return null;
        int[] colors = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            int color = parseColor(parts[i]);
            if (color == -1) return null;
            colors[i] = color;
        }
        return colors;
    }

    private static int parseColor(String token) {
        try {
            if (token == null) return -1;
            String hex = token.trim();
            if (hex.startsWith("#")) hex = hex.substring(1);
            if (!hex.matches("[0-9a-fA-F]{6}") && !hex.matches("[0-9a-fA-F]{8}")) return -1;
            long value = Long.parseLong(hex, 16);
            return hex.length() == 6 ? (int) (value | 0xFF000000L) : (int) value;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int clampAngle(int value) {
        if (value < 0) return 0;
        return Math.min(value, 360);
    }

    private static void clearShader(TextView clock) {
        try {
            if (clock.getPaint().getShader() != null) {
                clock.getPaint().setShader(null);
                clock.invalidate();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Live registry: every clock currently carrying a gradient. */
    private static final Map<TextView, String> CLOCKS =
            Collections.synchronizedMap(new WeakHashMap<TextView, String>());
    private static boolean registered;

    private static void registerLive() {
        if (registered) return;
        registered = true;
        Live.onConfig("clock_gradient_live", new Runnable() {
            @Override
            public void run() {
                java.util.List<TextView> views;
                synchronized (CLOCKS) {
                    views = new java.util.ArrayList<>(CLOCKS.keySet());
                }
                for (TextView view : views) {
                    if (view == null) continue;
                    String prefix = CLOCKS.get(view);
                    if (prefix == null) continue;
                    try {
                        apply(view, prefix);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private ClockGradient() {
    }
}
