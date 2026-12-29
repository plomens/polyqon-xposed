// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.content.res.Configuration;
import android.view.View;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;
import java.lang.reflect.Method;

/**
 * Quick Settings tile glyph (icon) colour.
 *
 * <p>One UI 8.5 draws the quick panel in Compose ({@code SecQSPanelCompose}
 * composes {@code SecQuickSettingScene}). Every tile glyph is tinted with the
 * colour returned by {@code ResourcePickerImpl.getTileIconColor(state)}, which
 * resolves {@code color/qs_tile_icon_on_dim_tint_color} (active / unavailable)
 * and {@code color/qs_tile_icon_off_tint_color} (inactive) through
 * {@code Context.getColor}, then packs them with
 * {@code ColorKt.Color(int)} into a Compose colour. The View-based tile
 * ({@code SecQSTileBaseView.onStateChanged} -> {@code QSIconViewImpl.setIcon})
 * resolves the same two colours in {@code QSIconViewImpl.getColor(state)} and
 * applies them with {@code ImageView.setColorFilter}.
 *
 * <p>Replacing those two colour resources (see {@link ResourceTweaks}) does not
 * reach the glyphs on One UI 8.5, so the tint is overridden at the two call
 * sites that feed it. Nothing here may throw into SystemUI.
 */
public final class QsIconTint {

    private static final String TAG = "qs_icon_tint";
    private static final String CLS_PICKER =
            "com.android.systemui.samsung.common.resources.ResourcePickerImpl";
    private static final String CLS_ICON_VIEW =
            "com.android.systemui.qs.tileimpl.QSIconViewImpl";
    private static final String CLS_PANEL = "com.android.systemui.qs.QSPanel";
    private static final String CLS_TILE_STATE =
            "com.android.systemui.plugins.qs.QSTile$State";

    private static final String KEY_COLOR = "qs_icon_color";
    /** Monochrome mode: one ink for every tile glyph, state ignored. */
    private static final String KEY_MONO = "qs_mono";
    /** Fallback ink for monochrome when no icon colour was chosen. */
    private static final String KEY_LABEL = "qs_label_color";
    /** Kotlin name is mangled to {@code getTileIconColor-vNxB06k}; match the prefix. */
    private static final String METHOD_TILE_ICON_COLOR = "getTileIconColor";

    /** QSTile.State.STATE_UNAVAILABLE — Samsung dims this one to 50% alpha. */
    private static final int STATE_UNAVAILABLE = 0;

    public static String hook(final ClassLoader classLoader, Context context) {
        // Installed unconditionally: the colour is read at use time, so the
        // feature can be switched on later without reloading the framework.
        boolean compose = hookPicker(classLoader);
        boolean views = hookIconView(classLoader);
        if (views) {
            try {
                Class<?> iconView = Compat.findClass(classLoader, CLS_ICON_VIEW);
                if (iconView != null) guardGlyphs(iconView);
            } catch (Throwable ignored) {
            }
        }
        boolean panels = hookPanel(classLoader);

        if (!compose && !views) {
            return "no tint call site found (" + CLS_PICKER + " / " + CLS_ICON_VIEW + ")";
        }
        // Prove the first time either hook actually rewrites a glyph colour.
        XLog.once(TAG + ":install", "[PolyQon] QS glyph colour installed ("
                + (compose ? "compose" : "") + (compose && views ? "+" : "")
                + (views ? "view" : "") + (panels ? "+panel" : "") + ")");

        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                replayIcons();
                // Tile backgrounds/labels live on the tile view, the glyphs on
                // the icon view: replay both so a change is visible at once.
                QsTiles.replay();
            }
        });
        return null;
    }

    /**
     * Keeps a handle on the quick panel so a settings change can make it lay its
     * tiles out again; that is what re-runs the colour lookup. No process start.
     */
    private static boolean hookPanel(ClassLoader classLoader) {
        final Class<?> panel = Compat.findClass(classLoader, CLS_PANEL);
        if (panel == null) return false;
        boolean attached = Compat.attached(Xp.hookAllConstructors(panel,
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        rememberPanel(param.thisObject);
                    }
                }));
        attached |= Compat.attached(Xp.hookAllMethods(panel, "onFinishInflate",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        rememberPanel(param.thisObject);
                    }
                }));
        return attached;
    }

    /** One tile icon plus the last state it was drawn for. */
    private static final class Cell {
        final Object view;
        Object state;

        Cell(Object view, Object state) {
            this.view = view;
            this.state = state;
        }
    }

    private static final java.util.Map<Object, Cell> CELLS = new java.util.WeakHashMap<>();
    /** Icon views seen while painting, with the tile state they were drawn for. */
    private static final java.util.Map<Object, Object> ICONS = new java.util.WeakHashMap<>();
    private static final java.util.Map<Object, Object> PANELS = new java.util.WeakHashMap<>();

    private static void rememberPanel(Object target) {
        if (target == null) return;
        synchronized (PANELS) {
            PANELS.put(target, Boolean.TRUE);
        }
    }

    private static void rememberCell(Object target, Object state) {
        if (target == null || state == null) return;
        synchronized (CELLS) {
            Cell cell = CELLS.get(target);
            if (cell == null) CELLS.put(target, new Cell(target, state));
            else cell.state = state;
        }
    }

    /** Re-draws every tile we have seen with the state it already had. */
    private static void repaintAll() {
        java.util.List<Cell> cells;
        synchronized (CELLS) {
            cells = new java.util.ArrayList<>(CELLS.values());
        }
        for (Cell cell : cells) {
            try {
                if (cell.state != null) {
                    Helpers.callMethod(cell.view, "setIcon", cell.state, Boolean.FALSE);
                }
            } catch (Throwable ignored) {
            }
        }
        java.util.List<Object> panels;
        synchronized (PANELS) {
            panels = new java.util.ArrayList<>(PANELS.keySet());
        }
        for (Object panel : panels) {
            try {
                if (panel instanceof View) {
                    Configuration configuration = ((View) panel).getResources().getConfiguration();
                    Helpers.callMethod(panel, "onConfigurationChanged", configuration);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * One UI 8.5 Compose grid. The method name carries a Kotlin inline-class
     * mangling suffix that changes between builds, so it is matched by prefix
     * and by the (int) -> long shape instead of by exact name.
     */
    private static boolean hookPicker(ClassLoader classLoader) {
        Class<?> picker = Compat.findClass(classLoader, CLS_PICKER);
        if (picker == null) return false;

        Method[] methods;
        try {
            methods = picker.getDeclaredMethods();
        } catch (Throwable t) {
            XLog.error(TAG + ":scan", "ResourcePickerImpl scan failed", t);
            return false;
        }

        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (Method method : methods) {
            try {
                if (method == null || !method.getName().startsWith(METHOD_TILE_ICON_COLOR)) continue;
                Class<?>[] params = method.getParameterTypes();
                if (params.length != 1 || params[0] != int.class) continue;
                if (method.getReturnType() != long.class) continue;
                names.add(method.getName());
            } catch (Throwable t) {
                XLog.error(TAG + ":scan", "ResourcePickerImpl scan failed", t);
            }
        }

        boolean attached = false;
        for (String name : names) {
            try {
                attached |= Compat.attached(Xp.hookAllMethods(picker, name,
                        new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                            @Override
                            protected void beforeHookedMethod(HookParam param) {
                                try {
                                    if (param.args.length != 1 || !(param.args[0] instanceof Integer)) return;
                                    int state = (Integer) param.args[0];
                                    // Live read: the same call decides the colour
                                    // every time, so a settings change needs no
                                    // SystemUI restart.
                                    int ink = inkFor(state);
                                    if (ink == 0) return;          // switched off
                                    param.setResult(packCompose(ink));
                                    XLog.once(TAG + ":compose",
                                            "[PolyQon] QS glyph (compose) tinted #" + String.format("%08X", ink)
                                                    + (monoOn() ? " mono" : ""));
                                } catch (Throwable t) {
                                    XLog.error(TAG + ":compose", "QS glyph compose tint err", t);
                                }
                            }
                        }));
            } catch (Throwable t) {
                XLog.error(TAG + ":hook", "ResourcePickerImpl hook failed", t);
            }
        }
        return attached;
    }

    /** View grid: SecQSTileBaseView / QSTileViewImpl -> QSIconViewImpl.getColor(state). */
    private static boolean hookIconView(ClassLoader classLoader) {
        Class<?> iconView = Compat.findClass(classLoader, CLS_ICON_VIEW);
        if (iconView == null) return false;

        // Remember the last state each icon was asked to draw, so the same call
        // can be repeated when the colour changes — no restart.
        Xp.hookAllMethods(iconView, "setIcon", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void beforeHookedMethod(HookParam param) {
                try {
                    if (param.args.length == 2 && param.args[0] != null) {
                        rememberCell(param.thisObject, param.args[0]);
                    }
                } catch (Throwable ignored) {
                }
            }
        });

        return Compat.attached(Xp.hookAllMethods(iconView, "getColor",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            if (param.args.length != 1 || param.args[0] == null) return;
                            // The declared parameter is QSTile$State, but the
                            // runtime argument is usually a subclass
                            // (BooleanState, etc.), so an exact class-name match
                            // would only ever tint the plain tiles.
                            if (!isTileState(param.args[0].getClass())) return;
                            // Remembered here because this call happens on every
                            // tile paint: it is what a live colour change replays.
                            rememberIcon(param.thisObject, param.args[0]);
                            int state = Helpers.getIntField(param.args[0], "state");
                            int ink = inkFor(state);
                            if (ink == 0) return;              // switched off
                            XLog.once(TAG + ":live-call", "[PolyQon] glyph colour asked (view path)");
                            param.setResult(ink);
                            XLog.once(TAG + ":view",
                                    "[PolyQon] QS glyph (view) tinted #" + String.format("%08X", ink)
                                            + (monoOn() ? " mono" : ""));
                        } catch (Throwable t) {
                            XLog.error(TAG + ":view", "QS glyph view tint err", t);
                        }
                    }
                }));
    }

    private static void rememberIcon(Object view, Object state) {
        if (view == null || state == null) return;
        synchronized (ICONS) {
            ICONS.put(view, state);
        }
    }

    /** Re-draws every known tile icon with the state it already had. */
    static void replayIcons() {
        java.util.Map<Object, Object> snapshot;
        synchronized (ICONS) {
            snapshot = new java.util.HashMap<>(ICONS);
        }
        for (java.util.Map.Entry<Object, Object> entry : snapshot.entrySet()) {
            try {
                Object view = entry.getKey();
                Object state = entry.getValue();
                if (view == null || state == null) continue;
                boolean done = false;
                try {
                    Helpers.callMethod(view, "setIcon", state, Boolean.FALSE);
                    done = true;
                } catch (Throwable ignored) {
                }
                if (!done) Helpers.callMethod(view, "setIcon", state);
            } catch (Throwable ignored) {
            }
        }
        XLog.once(TAG + ":replay-icons", "[PolyQon] tile icons replayed ("
                + snapshot.size() + ")");
    }

    private static boolean isTileState(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (CLS_TILE_STATE.equals(c.getName())) return true;
        }
        return false;
    }

    /**
     * Unavailable tiles keep Samsung's 50% alpha so they still read as disabled;
     * every other state gets the configured colour at full opacity.
     */
    private static int tintFor(int state, int color) {
        if (state != STATE_UNAVAILABLE) return color;
        int alpha = (color >>> 24) & 0xFF;
        return (color & 0x00FFFFFF) | (((alpha / 2) & 0xFF) << 24);
    }

    /**
     * androidx.compose.ui.graphics.ColorKt.Color(int) is
     * {@code (long) argb << 32} (verified in the SystemUI dex: ColorKt.java
     * "long j2 = j << 32").
     */
    private static long packCompose(int argb) {
        return ((long) argb) << 32;
    }

    /** True when "Monochrome icons" is on. */
    private static boolean monoOn() {
        try {
            String v = Config.get(KEY_MONO, "").trim();
            return v.equals("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on")
                    || v.equalsIgnoreCase("yes");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The colour to paint one glyph with, or 0 to leave Samsung's own.
     *
     * <p>Plain mode paints every state with {@code qs_icon_color}. Monochrome
     * paints every state with one ink as well, but it may fall back to the
     * label colour when no icon colour was chosen — the point of the switch is
     * that the glyphs stop carrying per-state accents, so it must not silently
     * do nothing just because the palette was left alone.
     */
    private static int inkFor(int state) {
        int live = liveColour();
        if (!monoOn()) return live == 0 ? 0 : tintFor(state, live);
        int ink = live != 0 ? live : parseColor(Config.get(KEY_LABEL, "").trim());
        if (ink == 0) {
            XLog.once(TAG + ":mono-no-colour",
                    "[PolyQon] monochrome QS icons: set an icon or label colour");
            return 0;
        }
        return tintFor(state, ink);
    }

    /**
     * Safety net: whatever Samsung returns, a glyph that is effectively black is
     * unreadable on a dark tile — seen on a retail Fold 6. Runs after
     * our own colour hook, so a configured colour is untouched.
     */
    static void guardGlyphs(Class<?> iconView) {
        try {
            Xp.hookAllMethods(iconView, "getColor", new MethodHook(9999) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        Object r = param.getResult();
                        if (r instanceof Integer) {
                            int c = (Integer) r;
                            int fixed = ColorGuard.ink(c);
                            if (fixed != c) param.setResult(fixed);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** Current colour from the config, or 0 when the feature is off. */
    private static int liveColour() {
        try {
            String now = Config.get(KEY_COLOR, "").trim();
            if (now.isEmpty()) return 0;
            return parseColor(now);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int parseColor(String value) {
        try {
            String hex = value.startsWith("#") ? value.substring(1) : value;
            long parsed = Long.parseLong(hex, 16);
            if (hex.length() <= 6) parsed |= 0xFF000000L;
            return (int) parsed;
        } catch (Throwable t) {
            return 0;
        }
    }

    private QsIconTint() {
    }
}
