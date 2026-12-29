// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.view.View;
import android.widget.TextView;

import java.util.Map;
import java.util.WeakHashMap;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Quick Settings tile colours on One UI 7 and older.
 *
 * <p>One UI 7's tiles are {@code SecQSTileView extends SecQSTileBaseView}, not the
 * {@code QSTileViewImpl} used by 8.5. Everything visible about a tile resolves
 * through two of its own methods:
 * <ul>
 *   <li>{@code getCircleColor(int state)} — the pill colour: 0 inactive,
 *       1 disabled, 2 active</li>
 *   <li>{@code setShowLabels(boolean)} and {@code handleStateChanged(State)} —
 *       the caption and its colour</li>
 * </ul>
 * Substituting at those calls is what makes the colour survive a state change,
 * because Samsung asks again every time the tile repaints.
 *
 * <p>Same keys as the 8.5 path: {@code qs_tile_color}, {@code qs_tile_active_color},
 * {@code qs_label_color}, {@code qs_hide_labels}. Live: values are read per call
 * and every tile seen is replayed on a settings change.
 */
final class QsTilesOneUi7 {

    private static final String TAG = "qs_tiles_7";
    private static final String CLS_BASE = "com.android.systemui.qs.tileimpl.SecQSTileBaseView";
    private static final String CLS_TILE = "com.android.systemui.qs.tileimpl.SecQSTileView";
    /** The painter the real grid uses: NoLabelTileView/LargeTileView delegate here. */
    private static final String CLS_COMMON = "com.android.systemui.qs.tileimpl.SecQSCommonTileView";
    private static final String CLS_NO_LABEL = "com.android.systemui.qs.tileimpl.NoLabelTileView";
    private static final String CLS_LARGE = "com.android.systemui.qs.tileimpl.LargeTileView";

    private static final int STATE_INACTIVE = 0;
    private static final int STATE_DISABLED = 1;
    private static final int STATE_ACTIVE = 2;

    /** Tiles seen, with the last state they were drawn for. */
    private static final Map<View, Object> TILES = new WeakHashMap<>();

    static String hook(ClassLoader classLoader) {
        final Class<?> base = Compat.findClass(classLoader, CLS_BASE);
        final Class<?> tile = Compat.findClass(classLoader, CLS_TILE);
        if (base == null) return Compat.missingClasses(CLS_BASE);

        boolean attached = false;

        // Tile pill colour, resolved by Samsung from mColorInactive/Active.
        attached |= Compat.attached(Xp.hookAllMethods(base, "getCircleColor",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            if (param.args.length < 1 || !(param.args[0] instanceof Integer)) return;
                            int state = (Integer) param.args[0];
                            if (state == STATE_DISABLED) return;      // keep the disabled look
                            int colour = state == STATE_ACTIVE
                                    ? colour("qs_tile_active_color", "qs_tile_color")
                                    : colour("qs_tile_color", "");
                            if (colour == 0) return;                  // feature off
                            param.setResult(colour);
                            if (Config.getBoolean("debug_qs", false)) {
                                XLog.info("[PolyQon] debug_qs getCircleColor state=" + state
                                        + " -> " + String.format("#%08X", colour)
                                        + " obj=" + param.thisObject.getClass().getName()
                                        + " font=" + describe(param.thisObject));
                            }
                            XLog.once(TAG + ":bg", "[PolyQon] One UI 7 tile colour "
                                    + String.format("#%08X", colour) + " (state " + state + ")");
                        } catch (Throwable t) {
                            XLog.error(TAG, "circle colour err", t);
                        }
                    }
                }));

        if (tile != null) {
            // Captions: colour and visibility.
            attached |= Compat.attached(Xp.hookAllMethods(tile, "setShowLabels",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void beforeHookedMethod(HookParam param) {
                            try {
                                if (Config.getBoolean("qs_hide_labels", false) && param.args.length >= 1) {
                                    param.args[0] = Boolean.FALSE;
                                }
                            } catch (Throwable t) {
                                XLog.error(TAG, "label toggle err", t);
                            }
                        }
                    }));

            attached |= Compat.attached(Xp.hookAllMethods(tile, "handleStateChanged",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                if (param.thisObject instanceof View) {
                                    Object state = param.args.length > 0 ? param.args[0] : null;
                                    remember((View) param.thisObject, state);
                                    applyLabel(param.thisObject);
                                }
                            } catch (Throwable t) {
                                XLog.error(TAG, "tile state err", t);
                            }
                        }
                    }));
        }

        // The One UI 7 grid paints through SecQSCommonTileView: it resolves the
        // pill colour and calls tileBg.setImageTintList(...) from it. Writing our
        // colour straight onto that drawable, after Samsung has painted, is what
        // makes it stick.
        final Class<?> common = Compat.findClass(classLoader, CLS_COMMON);
        if (common != null) {
            attached |= Compat.attached(Xp.hookAllMethods(common, "handleStateChanged",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                rememberCommon(param.thisObject);
                                // Prefer the state we were just handed over the
                                // field: lastState is still -1 on the first paint.
                                int state = -1;
                                try {
                                    if (param.args.length > 0 && param.args[0] != null) {
                                        state = Helpers.getIntField(param.args[0], "state");
                                    }
                                } catch (Throwable ignored) {
                                }
                                applyCommon(param.thisObject, state);
                            } catch (Throwable t) {
                                XLog.error(TAG, "common tile paint err", t);
                            }
                        }
                    }));

            // The tile views hand us the painter; remembering them lets a
            // settings change repaint what is already on screen.
            for (String name : new String[]{CLS_NO_LABEL, CLS_LARGE}) {
                Class<?> type = Compat.findClass(classLoader, name);
                if (type == null) continue;
                attached |= Compat.attached(Xp.hookAllConstructors(type,
                        new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                            @Override
                            protected void afterHookedMethod(HookParam param) {
                                try {
                                    Object painter = Helpers.getObjectField(param.thisObject, "commonTileView");
                                    rememberCommon(painter);
                                    applyCommon(painter);
                                } catch (Throwable ignored) {
                                }
                            }
                        }));
            }
        }

        if (!attached) return "no tile colour entry point on this build";

        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                replay();
                java.util.List<Object> painters;
                synchronized (PAINTERS) {
                    painters = new java.util.ArrayList<>(PAINTERS.keySet());
                }
                for (Object painter : painters) {
                    applyCommon(painter);
                }
            }
        });

        XLog.once(TAG, "[PolyQon] One UI 7 tile colours installed (live)");
        return null;
    }

    /** What the tile is actually painting with — for debug_qs only. */
    private static String describe(Object tile) {
        try {
            Object frame = Helpers.getObjectField(tile, "mIconFrame");
            if (!(frame instanceof View)) return "no-frame";
            View f = (View) frame;
            android.graphics.drawable.Drawable bg = f.getBackground();
            if (bg == null) return f.getClass().getSimpleName() + ":bg=null";
            String tint = "";
            try {
                Object cf = bg.getColorFilter();
                tint = " cf=" + (cf == null ? "none" : cf.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
            return f.getClass().getSimpleName() + ":bg=" + bg.getClass().getSimpleName() + tint;
        } catch (Throwable t) {
            return "describe-failed";
        }
    }

    /** The painters (SecQSCommonTileView) seen so far. */
    private static final java.util.Map<Object, Boolean> PAINTERS = new java.util.WeakHashMap<>();
    /** First label colour we saw on each painter, so "unapplied" can go back. */
    private static final java.util.Map<Object, Integer> LABEL_ORIGINAL = new java.util.WeakHashMap<>();

    private static void rememberCommon(Object painter) {
        if (painter == null) return;
        synchronized (PAINTERS) {
            PAINTERS.put(painter, Boolean.TRUE);
        }
    }

    /**
     * Puts our pill colour and label styling onto a SecQSCommonTileView after it
     * has painted itself. {@code lastState} is the int state it last drew
     * (0 inactive, 1 disabled, 2 active).
     */
    private static void applyCommon(Object painter) {
        applyCommon(painter, -1);
    }

    private static void applyCommon(Object painter, int hint) {
        if (painter == null) return;
        int state = hint;
        if (state < 0) {
            try {
                state = Helpers.getIntField(painter, "lastState");
            } catch (Throwable t) {
                state = -1;
            }
        }
        if (state < 0) return;                 // not painted yet — never guess

        if (state != STATE_DISABLED) {
            Object tileBg = Helpers.getObjectField(painter, "tileBg");
            // Combine the two proven paths: the One UI 7 painter is the live tile
            // surface on 8.6, and DrawableGradient is the mutation that worked on
            // notification cards. Mutate Samsung's own pill drawable, never replace
            // it, and clear the image tint or the ramp collapses to one colour.
            boolean gradient = false;
            if (GradientUtil.configured("qs_gradient_stops")) {
                try {
                    Object d = Helpers.callMethod(tileBg, "getDrawable");
                    if (d instanceof android.graphics.drawable.Drawable) {
                        gradient = DrawableGradient.inject((android.graphics.drawable.Drawable) d,
                                "qs_gradient_stops",
                                android.graphics.drawable.GradientDrawable.Orientation.BL_TR);
                        if (gradient) {
                            Helpers.callMethod(tileBg, "setImageTintList", (Object) null);
                            XLog.once(TAG + ":gradient",
                                    "[PolyQon] One UI 7 tile gradient injected (state " + state + ")");
                        }
                    }
                } catch (Throwable t) {
                    XLog.error(TAG, "pill gradient err", t);
                }
            }
            if (!gradient) {
                int colour = state == STATE_ACTIVE
                        ? colour("qs_tile_active_color", "qs_tile_color")
                        : colour("qs_tile_color", "");
                try {
                    if (colour != 0) {
                        Helpers.callMethod(tileBg, "setImageTintList",
                                android.content.res.ColorStateList.valueOf(colour));
                        Helpers.setIntField(painter, "circleColor", colour);
                        XLog.once(TAG + ":pill", "[PolyQon] One UI 7 pill tinted "
                                + String.format("#%08X", colour) + " (state " + state + ")");
                    } else {
                        // Unapplied: drop our tint so Samsung's own colour shows again.
                        Helpers.callMethod(tileBg, "setImageTintList", (Object) null);
                    }
                } catch (Throwable t) {
                    XLog.error(TAG, "pill tint err", t);
                }
            }
        }

        try {
            Object label = Helpers.getObjectField(painter, "label");
            if (label instanceof TextView) {
                TextView text = (TextView) label;
                synchronized (LABEL_ORIGINAL) {
                    if (!LABEL_ORIGINAL.containsKey(painter)) {
                        LABEL_ORIGINAL.put(painter, text.getCurrentTextColor());
                    }
                }
                int colour = colour("qs_label_color", "");
                if (colour != 0) text.setTextColor(colour);
                else {
                    Integer original;
                    synchronized (LABEL_ORIGINAL) {
                        original = LABEL_ORIGINAL.get(painter);
                    }
                    if (original != null) text.setTextColor(original);
                }
                int wanted = Config.getBoolean("qs_hide_labels", false) ? View.INVISIBLE : View.VISIBLE;
                if (text.getVisibility() != wanted) text.setVisibility(wanted);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void remember(View view, Object state) {
        synchronized (TILES) {
            if (state != null) TILES.put(view, state);
            else if (!TILES.containsKey(view)) TILES.put(view, null);
        }
    }

    /** Re-runs each tile's own state handler so the new colours are asked for. */
    static void replay() {
        java.util.List<View> tiles;
        synchronized (TILES) {
            tiles = new java.util.ArrayList<>(TILES.keySet());
        }
        for (View view : tiles) {
            try {
                if (view == null) continue;
                Object state;
                synchronized (TILES) {
                    state = TILES.get(view);
                }
                if (state != null) {
                    Helpers.callMethod(view, "handleStateChanged", state);
                }
                applyLabel(view);
                view.invalidate();
            } catch (Throwable ignored) {
            }
        }
        XLog.once(TAG + ":replay", "[PolyQon] One UI 7 tile replay for " + tiles.size() + " tile(s)");
    }

    /** Caption colour and visibility, read from the config at use time. */
    private static void applyLabel(Object tile) {
        try {
            Object label = Helpers.callMethod(tile, "getLabel");
            if (!(label instanceof TextView)) return;
            TextView text = (TextView) label;
            int colour = colour("qs_label_color", "");
            if (colour != 0) text.setTextColor(colour);
            int wanted = Config.getBoolean("qs_hide_labels", false) ? View.INVISIBLE : View.VISIBLE;
            if (text.getVisibility() != wanted) text.setVisibility(wanted);
        } catch (Throwable ignored) {
        }
    }

    private static int colour(String primary, String fallback) {
        try {
            String value = Config.get(primary, "").trim();
            if (value.isEmpty() && !fallback.isEmpty()) value = Config.get(fallback, "").trim();
            if (value.isEmpty()) return 0;
            String hex = value.startsWith("#") ? value.substring(1) : value;
            long parsed = Long.parseLong(hex, 16);
            if (hex.length() <= 6) parsed |= 0xFF000000L;
            return (int) parsed;
        } catch (Throwable t) {
            return 0;
        }
    }

    private QsTilesOneUi7() {
    }
}
