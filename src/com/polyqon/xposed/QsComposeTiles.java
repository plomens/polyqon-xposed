// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * Quick Settings tile colours on One UI 8.5, where the grid is Compose.
 *
 * <p>Measured on the user's Fold 6: the whole QS card is one
 * {@code androidx.compose.ui.platform.ComposeView}, the View-based
 * {@code QSTileViewImpl} hooks never fire (the status report said "0 tile(s)"),
 * and the tile pills are painted from
 * {@code com.android.systemui.qs.panels.ui.compose.infinitegrid.TileColors} — a
 * Kotlin data class of five packed Compose colours (background, iconBackground,
 * label, secondaryLabel, icon). {@code TileDefaults.getColorForState(state, …)}
 * builds one per tile draw and {@code TileKt} reads it, so replacing that result
 * is what actually recolours the pills on this firmware.
 *
 * <p>Compose packs a colour as {@code (argb & 0xffffffffL) << 32}; the low bits
 * are the colour-space id, and sRGB is 0.
 *
 * <p>Same keys as the View path: {@code qs_tile_color},
 * {@code qs_tile_active_color}, {@code qs_label_color}, {@code qs_icon_color}.
 * Values are read per call, so the colour pickers stay live. State 0
 * ("unavailable") is never touched: a disabled tile should still look disabled.
 */
final class QsComposeTiles {

    private static final String TAG = "qs_compose_tiles";
    private static final String CLS_DEFAULTS =
            "com.android.systemui.qs.panels.ui.compose.infinitegrid.TileDefaults";
    private static final String CLS_COLORS =
            "com.android.systemui.qs.panels.ui.compose.infinitegrid.TileColors";
    private static final String CLS_STATE =
            "com.android.systemui.qs.panels.ui.viewmodel.TileUiState";

    /** TileUiState.state: 0 unavailable, 1 inactive, 2 active (same as QSTile). */
    private static final int STATE_UNAVAILABLE = 0;
    private static final int STATE_ACTIVE = 2;

    static String hook(ClassLoader classLoader) {
        final Class<?> defaults = Compat.findClass(classLoader, CLS_DEFAULTS);
        final Class<?> colors = Compat.findClass(classLoader, CLS_COLORS);
        final Class<?> state = Compat.findClass(classLoader, CLS_STATE);
        if (defaults == null) return Compat.missingClasses(CLS_DEFAULTS);
        if (colors == null) return Compat.missingClasses(CLS_COLORS);
        if (state == null) return Compat.missingClasses(CLS_STATE);

        final Constructor<?> ctor;
        final Field background, iconBackground, label, secondaryLabel, icon;
        final Field stateField;
        try {
            ctor = colors.getDeclaredConstructor(long.class, long.class, long.class,
                    long.class, long.class);
            ctor.setAccessible(true);
            background = colors.getDeclaredField("background");
            iconBackground = colors.getDeclaredField("iconBackground");
            label = colors.getDeclaredField("label");
            secondaryLabel = colors.getDeclaredField("secondaryLabel");
            icon = colors.getDeclaredField("icon");
            for (Field f : new Field[]{background, iconBackground, label, secondaryLabel, icon}) {
                f.setAccessible(true);
            }
            stateField = state.getDeclaredField("state");
            stateField.setAccessible(true);
        } catch (Throwable t) {
            XLog.error(TAG + ":reflect", "Compose tile colours are not shaped as expected", t);
            return "TileColors shape changed";
        }

        boolean attached = Compat.attached(Xp.hookAllMethods(defaults, "getColorForState",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            Object result = param.getResult();
                            if (result == null || !colors.isInstance(result)) return;
                            Object tileState = param.args.length > 0 ? param.args[0] : null;
                            if (tileState == null) return;
                            int s = stateField.getInt(tileState);
                            if (s == STATE_UNAVAILABLE) return;      // keep "greyed out"

                            boolean active = s == STATE_ACTIVE;
                            int fill = active
                                    ? liveColour("qs_tile_active_color", "qs_tile_color")
                                    : liveColour("qs_tile_color", "");
                            if (fill == 0) return;                   // feature off

                            int labelColour = liveColour("qs_label_color", "");
                            int iconColour = liveColour("qs_icon_color", "");

                            long bg = pack(fill);
                            // The icon sits on a slightly lighter plate than the
                            // pill, the way One UI draws it; blending keeps any
                            // picked colour coherent instead of stacking a fixed
                            // grey on top of it.
                            long iconBg = pack(blend(fill, 0xFFFFFFFF, active ? 0.30f : 0.18f));
                            long lb = labelColour == 0 ? label.getLong(result) : pack(labelColour);
                            long sec = labelColour == 0
                                    ? secondaryLabel.getLong(result)
                                    : pack(withAlpha(labelColour, 0.72f));
                            long ic = iconColour == 0 ? icon.getLong(result) : pack(iconColour);

                            Object replaced = ctor.newInstance(bg, iconBg, lb, sec, ic);
                            param.setResult(replaced);
                            XLog.once(TAG + ":paint", "[PolyQon] Compose tile colours "
                                    + String.format("#%08X", fill) + " (state " + s
                                    + (active ? ", active" : ", inactive") + ")");
                        } catch (Throwable t) {
                            XLog.error(TAG, "compose tile colour err", t);
                        }
                    }
                }));

        if (!attached) return "TileDefaults.getColorForState not found";

        XLog.once(TAG, "[PolyQon] Compose QS tile colours installed (live)");
        return null;
    }

    /** Compose packs sRGB as {@code (argb & 0xffffffffL) << 32}. */
    private static long pack(int argb) {
        return ((long) argb & 0xFFFFFFFFL) << 32;
    }

    /** Mixes {@code base} toward {@code toward} by {@code amount} (0..1). */
    private static int blend(int base, int toward, float amount) {
        try {
            int a = (base >>> 24) & 0xFF;
            int r = Math.round(((base >> 16) & 0xFF) + ((((toward >> 16) & 0xFF) - ((base >> 16) & 0xFF)) * amount));
            int g = Math.round(((base >> 8) & 0xFF) + ((((toward >> 8) & 0xFF) - ((base >> 8) & 0xFF)) * amount));
            int b = Math.round((base & 0xFF) + (((toward & 0xFF) - (base & 0xFF)) * amount));
            return (a << 24) | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
        } catch (Throwable t) {
            return base;
        }
    }

    private static int withAlpha(int argb, float factor) {
        int a = Math.round(((argb >>> 24) & 0xFF) * factor);
        return (clamp(a) << 24) | (argb & 0x00FFFFFF);
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** Reads {@code key}, falling back to {@code fallbackKey}; 0 means "off". */
    private static int liveColour(String key, String fallbackKey) {
        int colour = parse(Config.get(key, ""));
        if (colour == 0 && fallbackKey != null && !fallbackKey.isEmpty()) {
            colour = parse(Config.get(fallbackKey, ""));
        }
        return colour;
    }

    private static int parse(String value) {
        try {
            if (value == null) return 0;
            String hex = value.trim();
            if (hex.isEmpty()) return 0;
            if (hex.startsWith("#")) hex = hex.substring(1);
            if (hex.length() == 6) hex = "ff" + hex;
            if (hex.length() != 8) return 0;
            return (int) Long.parseLong(hex, 16);
        } catch (Throwable t) {
            return 0;
        }
    }

    private QsComposeTiles() {
    }
}
