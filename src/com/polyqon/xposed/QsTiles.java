// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.res.Resources;
import android.view.View;

import java.util.Map;
import java.util.WeakHashMap;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Quick Settings tile appearance — the QuickStar half.
 *
 * <p>Every View-based tile resolves its colours through
 * {@code QSTileViewImpl.getBackgroundColorForState(state, wide)} and
 * {@code getLabelColorForState(state, wide)}, and its rounding through
 * {@code changeCornerRadius(float)}. Substituting the argument at those calls is
 * what makes a tile colour stick: Samsung recomputes all three on every state
 * change (Wi-Fi toggled, theme switched, panel reopened).
 *
 * <p>Keys (all optional; empty/0 leaves Samsung's value):
 * {@code qs_tile_color} (inactive, {@code #RRGGBB}), {@code qs_tile_active_color}
 * (active), {@code qs_label_color}, {@code qs_tile_radius} (dp, 1-40),
 * {@code qs_hide_labels} ({@code true} hides tile captions).
 *
 * <p>Live: values are read per call, and every tile seen so far is redrawn with
 * its own last state when the configuration changes ({@link Live}).
 */
final class QsTiles {

    private static final String TAG = "qs_tiles";
    private static final String CLS_TILE = "com.android.systemui.qs.tileimpl.QSTileViewImpl";
    /** AOSP name for the same tile view; tried only when the Samsung one is absent. */
    private static final String CLS_TILE_AOSP = "com.android.systemui.qs.tileimpl.QSTileView";

    private static final int STATE_UNAVAILABLE = 0;
    private static final int STATE_INACTIVE = 1;
    private static final int STATE_ACTIVE = 2;

    /** Tile views seen so far, with the state they were last drawn for. */
    private static final Map<View, Object> TILES = new WeakHashMap<>();

    static String hook(ClassLoader classLoader) {
        Class<?> tile = Compat.findClass(classLoader, CLS_TILE);
        if (tile == null) tile = Compat.findClass(classLoader, CLS_TILE_AOSP);
        if (tile == null) return Compat.missingClasses(CLS_TILE);

        // Safety net: a theme can resolve the tile fill to pure
        // black, which reads as an invisible tile. Guard whatever Samsung
        // returns, after our own colour hook has had its say.
        try {
            Xp.hookAllMethods(tile, "getBackgroundColorForState", new MethodHook(9999) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        Object r = param.getResult();
                        if (r instanceof Integer) {
                            int c = (Integer) r;
                            int fixed = ColorGuard.surface(c);
                            if (fixed != c) param.setResult(fixed);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }

        boolean attached = Compat.attached(Xp.hookAllMethods(tile,
                "getBackgroundColorForState", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            if (param.args.length < 1 || !(param.args[0] instanceof Integer)) return;
                            int state = (Integer) param.args[0];
                            if (Config.getBoolean("debug_qs", false)) {
                                XLog.info("[PolyQon] debug_qs QSTileViewImpl.bg state=" + state
                                        + " class=" + param.thisObject.getClass().getName());
                            }
                            // This call happens on every tile paint, so it is the
                            // reliable place to learn the tile views for a live replay.
                            if (param.thisObject instanceof View) {
                                synchronized (TILES) {
                                    TILES.put((View) param.thisObject, null);
                                }
                            }
                            if (state == STATE_UNAVAILABLE) return;   // keep "greyed out"
                            int colour = state == STATE_ACTIVE
                                    ? liveColour("qs_tile_active_color", "qs_tile_color")
                                    : liveColour("qs_tile_color", "");
                            if (colour == 0) return;
                            param.setResult(colour);
                            XLog.once(TAG + ":bg", "[PolyQon] QS tile background "
                                    + String.format("#%08X", colour) + " (state " + state + ")");
                        } catch (Throwable t) {
                            XLog.error(TAG, "tile background err", t);
                        }
                    }
                }));

        // Gradient tiles: the state button returns a colour, so the ramp is injected into
        // the tile's own background after Samsung has applied its state/tint (doctrine
        // 2026-11-27). Compose grids use the separate QsComposeTiles path.
        attached |= Compat.attached(Xp.hookAllMethods(tile, "handleStateChanged",
                new MethodHook(9999) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            if (!(param.thisObject instanceof View)) return;
                            View view = (View) param.thisObject;
                            if (DrawableGradient.inject(view.getBackground(), "qs_gradient_stops",
                                    android.graphics.drawable.GradientDrawable.Orientation.BL_TR)) {
                                view.invalidate();
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }));

        attached |= Compat.attached(Xp.hookAllMethods(tile, "getLabelColorForState",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            int colour = liveColour("qs_label_color", "");
                            if (colour == 0) return;
                            param.setResult(colour);
                            XLog.once(TAG + ":label", "[PolyQon] QS label colour "
                                    + String.format("#%08X", colour));
                        } catch (Throwable t) {
                            XLog.error(TAG, "tile label colour err", t);
                        }
                    }
                }));

        attached |= Compat.attached(Xp.hookAllMethods(tile, "changeCornerRadius",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            float radius = liveRadiusPx(param.thisObject);
                            if (radius <= 0f) return;
                            // Only the argument is replaced: the method still has
                            // to run its own geometry update.
                            if (param.args.length >= 1) param.args[0] = radius;
                        } catch (Throwable t) {
                            XLog.error(TAG, "tile radius err", t);
                        }
                    }
                }));

        attached |= Compat.attached(Xp.hookAllMethods(tile, "handleStateChanged",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            remember(param.thisObject, param.args.length > 0 ? param.args[0] : null);
                            applyLabel(param.thisObject);
                        } catch (Throwable t) {
                            XLog.error(TAG, "tile handleState err", t);
                        }
                    }
                }));

        attached |= Compat.attached(Xp.hookAllMethods(tile, "onStateChanged",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            remember(param.thisObject, param.args.length > 0 ? param.args[0] : null);
                            applyLabel(param.thisObject);
                        } catch (Throwable t) {
                            XLog.error(TAG, "tile state err", t);
                        }
                    }
                }));

        if (!attached) return "QSTileViewImpl has no colour/radius/state entry point";

        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                java.util.List<View> tiles;
                synchronized (TILES) {
                    tiles = new java.util.ArrayList<>(TILES.keySet());
                }
                XLog.once(TAG + ":live-n", "[PolyQon] live re-tint requested for "
                        + tiles.size() + " tile(s)");
                for (View view : tiles) {
                    try {
                        if (view == null) continue;
                        Object state;
                        synchronized (TILES) {
                            state = TILES.get(view);
                        }
                        if (state != null) {
                            // Re-running the tile's own state handler re-asks for
                            // every colour, and our hooks answer with the new ones.
                            Helpers.callMethod(view, "onStateChanged", state);
                        }
                        applyLabel(view);
                        view.invalidate();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });

        XLog.once(TAG, "[PolyQon] QS tile appearance installed (live)");
        return null;
    }

    private static void remember(Object view, Object state) {
        if (!(view instanceof View)) return;
        synchronized (TILES) {
            if (state != null) {
                TILES.put((View) view, state);
            } else if (!TILES.containsKey(view)) {
                TILES.put((View) view, null);
            }
        }
    }

    /** Replays every known tile's last state — used by the icon-tint hook too. */
    static void replay() {
        java.util.List<View> tiles;
        synchronized (TILES) {
            tiles = new java.util.ArrayList<>(TILES.keySet());
        }
        XLog.once(TAG + ":replay", "[PolyQon] tile replay for " + tiles.size() + " tile(s)");
        for (View view : tiles) {
            try {
                if (view == null) continue;
                Object state;
                synchronized (TILES) {
                    state = TILES.get(view);
                }
                if (state != null) {
                    // One UI 7 tiles dispatch through handleStateChanged, newer
                    // ones through onStateChanged; try both, first one wins.
                    boolean done = false;
                    try {
                        Helpers.callMethod(view, "handleStateChanged", state);
                        done = true;
                    } catch (Throwable ignored) {
                    }
                    if (!done) Helpers.callMethod(view, "onStateChanged", state);
                }
                view.invalidate();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Shows or hides a tile's caption according to {@code qs_hide_labels}. */
    private static void applyLabel(Object tile) {
        try {
            Object label = Helpers.callMethod(tile, "getLabel");
            if (!(label instanceof View)) return;
            boolean hide = Config.getBoolean("qs_hide_labels", false);
            View view = (View) label;
            // INVISIBLE keeps the tile's geometry, so nothing jumps.
            int wanted = hide ? View.INVISIBLE : View.VISIBLE;
            if (view.getVisibility() != wanted) view.setVisibility(wanted);
        } catch (Throwable ignored) {
        }
    }

    /** First configured colour of the two names, or 0. */
    private static int liveColour(String primary, String fallback) {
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

    private static float liveRadiusPx(Object view) {
        try {
            int dp = Config.getInt("qs_tile_radius", 0);
            if (dp <= 0) return 0f;
            dp = Math.min(40, dp);
            float density = 1f;
            if (view instanceof View) {
                Resources resources = ((View) view).getResources();
                if (resources != null) density = resources.getDisplayMetrics().density;
            }
            return dp * density;
        } catch (Throwable t) {
            return 0f;
        }
    }

    private QsTiles() {
    }
}
