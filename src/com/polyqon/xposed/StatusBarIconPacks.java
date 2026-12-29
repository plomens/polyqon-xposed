// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Status-bar icon packs (signal bars + Wi-Fi), the Iconify-style feature.
 *
 * <p>SystemUI draws each status-bar item with {@code StatusBarIconView}, which is
 * an ImageView holding a level-list drawable. Instead of swapping that drawable
 * (Samsung keeps its own reference, so the swap is never visible) this hooks
 * {@code draw()} and paints our own geometry for the two slots we own, then
 * suppresses the stock drawing for that frame. Every other slot is untouched.
 *
 * <p>The signal level comes from the drawable's own level (0..4), so the pack
 * still tracks the real connection instead of drawing a static icon.
 */
public final class StatusBarIconPacks {

    private static final String CLS_ICON_VIEW = "com.android.systemui.statusbar.StatusBarIconView";
    private static final String TAG = "iconpack";

    private static final Paint PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Path PATH = new Path();

    public static String hook(final ClassLoader classLoader) {
        final String pack = Config.get("sb_icon_pack", "").trim().toLowerCase();
        if (pack.isEmpty() || "off".equals(pack) || "system".equals(pack)) {
            return "disabled (sb_icon_pack=system)";
        }

        Class<?> view = Compat.findClass(classLoader, CLS_ICON_VIEW);
        if (view == null) return Compat.missingClasses(CLS_ICON_VIEW);

        boolean attached = Compat.attached(Xp.hookAllMethods(view, "draw", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void beforeHookedMethod(HookParam param) {
                try {
                    if (!(param.thisObject instanceof View)) return;
                    View v = (View) param.thisObject;
                    String slot = slotOf(v);
                    if (slot == null) return;
                    // Learn the real slot names once; a wrong guess fails silently
                    // otherwise, which is exactly what a guess deserves.
                    XLog.once("slot-" + slot, "[PolyQon] status icon slot: " + slot);
                    String live = Config.get("sb_icon_pack", "").trim().toLowerCase();
                    if (live.isEmpty() || "off".equals(live) || "system".equals(live)) return;
                    if (!Config.targetMatches(v)) return;
                    if (!"mobile".equals(slot) && !"wifi".equals(slot)) return;

                    Canvas canvas = null;
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof Canvas) {
                        canvas = (Canvas) param.args[0];
                    }
                    if (canvas == null) return;

                    int level = 4;
                    Drawable d = v.getBackground() != null ? v.getBackground() : null;
                    if (v instanceof android.widget.ImageView) {
                        Drawable dr = ((android.widget.ImageView) v).getDrawable();
                        if (dr != null) d = dr;
                    }
                    if (d != null) level = d.getLevel();

                    draw(canvas, v, slot, level, live);
                    param.setResult(null);
                } catch (Throwable t) {
                    XLog.error(TAG, "icon pack draw err", t);
                }
            }
        }));

        if (!attached) return "class found but no hookable members";
        XLog.once("icon-pack", "[PolyQon] status icon pack installed (" + pack + ")");
        return null;
    }

    private static String slotOf(View v) {
        try {
            Object s = Helpers.callMethod(v, "getSlot");
            return s instanceof String ? (String) s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void draw(Canvas canvas, View v, String slot, int level, String pack) {
        Rect b = new Rect(0, 0, v.getWidth(), v.getHeight());
        if (b.isEmpty()) {
            Drawable d = v.getBackground();
            if (d == null) return;
            b = d.getBounds();
        }
        if (b.isEmpty()) return;

        int colour = parseColour(Config.get("sb_icon_color", "#ffffff"));
        PAINT.setStyle(Paint.Style.FILL);
        PAINT.setColor(colour);
        PAINT.setStrokeWidth(Math.max(1.2f, b.width() * 0.09f));
        PAINT.setStrokeCap(Paint.Cap.ROUND);

        int steps = level <= 0 ? 0 : Math.min(4, level);
        if ("mobile".equals(slot)) {
            if ("rounded".equals(pack) || "ios".equals(pack)) drawRoundedBars(canvas, b, steps);
            else drawTriangleBars(canvas, b, steps);
        } else {
            if ("rounded".equals(pack) || "ios".equals(pack)) drawArcWifi(canvas, b, steps);
            else drawDotWifi(canvas, b, steps);
        }
    }

    /** Four ascending bars; unfilled ones stay faint so the slot keeps its width. */
    private static void drawTriangleBars(Canvas canvas, Rect b, int steps) {
        float w = b.width(), h = b.height();
        float barW = w * 0.19f, gap = w * 0.055f;
        for (int i = 0; i < 4; i++) {
            float bh = h * (0.34f + 0.22f * i);
            float left = b.left + i * (barW + gap);
            float top = b.bottom - bh;
            PAINT.setAlpha(i < steps ? 255 : 70);
            canvas.drawRoundRect(new RectF(left, top, left + barW, b.bottom), barW * 0.30f, barW * 0.30f, PAINT);
        }
        PAINT.setAlpha(255);
    }

    private static void drawRoundedBars(Canvas canvas, Rect b, int steps) {
        float w = b.width(), h = b.height();
        float barW = w * 0.20f, gap = w * 0.055f;
        for (int i = 0; i < 4; i++) {
            float bh = h * (0.30f + 0.23f * i);
            float left = b.left + i * (barW + gap);
            float top = b.bottom - bh;
            PAINT.setAlpha(i < steps ? 255 : 70);
            canvas.drawRoundRect(new RectF(left, top, left + barW, b.bottom), barW * 0.5f, barW * 0.5f, PAINT);
        }
        PAINT.setAlpha(255);
    }

    /** Two arcs plus a dot, brightness follows the level. */
    private static void drawArcWifi(Canvas canvas, Rect b, int steps) {
        float w = b.width(), h = b.height();
        float cx = b.centerX(), cy = b.bottom - h * 0.14f;
        float r = Math.min(w, h) * 0.42f;
        PAINT.setStyle(Paint.Style.STROKE);
        for (int i = 0; i < 3; i++) {
            float rr = r * (0.42f + 0.29f * i);
            RectF arc = new RectF(cx - rr, cy - rr * 1.15f, cx + rr, cy + rr * 0.85f);
            PAINT.setAlpha(steps > i ? 255 : 70);
            canvas.drawArc(arc, -145f, 110f, false, PAINT);
        }
        PAINT.setStyle(Paint.Style.FILL);
        PAINT.setAlpha(255);
        canvas.drawCircle(cx, b.bottom - h * 0.12f, Math.max(1.2f, w * 0.055f), PAINT);
    }

    private static void drawDotWifi(Canvas canvas, Rect b, int steps) {
        float w = b.width(), h = b.height();
        float cx = b.centerX();
        PAINT.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 3; i++) {
            float r = w * (0.10f + 0.11f * i) * (i == 2 ? 1.35f : 1f);
            float cy = b.bottom - h * (0.18f + 0.24f * i);
            PAINT.setAlpha(steps > i ? 255 : 70);
            canvas.drawCircle(cx, cy, r, PAINT);
        }
        PAINT.setAlpha(255);
    }

    private static int parseColour(String value) {
        try {
            return (int) (Long.parseLong(value.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable t) {
            return 0xFFFFFFFF;
        }
    }

    private StatusBarIconPacks() {
    }
}
