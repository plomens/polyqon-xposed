// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.view.View;
import android.view.ViewTreeObserver;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Battery icon hide / tint.
 *
 * <p>One UI's {@code SamsungBatteryMeterDrawable} implements
 * {@code setColorFilter()} as a no-op, so tinting the drawable never changed a
 * pixel. The colour is applied immediately before every draw instead, by
 * rewriting the paint colours that Samsung's own draw code reads. This keeps
 * the stock shape, dark-mode handling and percentage rendering intact.
 */
public final class Battery {

    private static final String CLS_BATTERY = "com.android.systemui.battery.BatteryMeterView";
    private static final String CLS_SAMSUNG_DRAWABLE =
            "com.android.systemui.battery.SamsungBatteryMeterDrawable";
    private static final String TAG = "battery";
    private static final java.util.WeakHashMap<View, Boolean> HIDDEN = new java.util.WeakHashMap<>();

    public static String hook(ClassLoader classLoader) {
        // Both halves install unconditionally and read their keys at use time,
        // so either one can be switched on later without reloading the module.
        final boolean hide = Config.getBoolean("battery_hide", false);

        Class<?> battery = Compat.findClass(classLoader, CLS_BATTERY);
        if (battery == null) return Compat.missingClasses(CLS_BATTERY);

        boolean attached = false;

        if (hide) {
            attached = Compat.attached(Xp.hookAllConstructors(battery, new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        if (param.thisObject instanceof View) {
                            View view = (View) param.thisObject;
                            if (Config.targetMatches(view)) hideView(view);
                        }
                    } catch (Throwable t) {
                        XLog.error(TAG + ":hide", "battery hide err", t);
                    }
                }
            }));
        }

        {
            Class<?> drawable = Compat.findClass(classLoader, CLS_SAMSUNG_DRAWABLE);
            if (drawable != null) {
                boolean tinted = Compat.attached(Xp.hookAllMethods(drawable, "draw",
                        new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                            @Override
                            protected void beforeHookedMethod(HookParam param) {
                                try {
                                    applyTint(param.thisObject);
                                } catch (Throwable t) {
                                    XLog.error(TAG + ":tint", "battery tint err", t);
                                }
                            }
                        }));
                attached |= tinted;
            }

            if (!attached) {
                // Older One UI builds: the drawable is created in the view
                // constructor and the colour fields can be set then.
                attached = Compat.attached(Xp.hookAllConstructors(battery, new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            Object raw = Helpers.getObjectField(param.thisObject, "mSamsungDrawable");
                            if (raw != null) {
                                applyTint(raw);
                                if (param.thisObject instanceof View) ((View) param.thisObject).invalidate();
                            }
                        } catch (Throwable t) {
                            XLog.error(TAG + ":tint-view", "battery tint err", t);
                        }
                    }
                }));
            }
        }

        if (!attached) return "class found but no hookable members";

        XLog.once(TAG, "[PolyQon] battery tweaks installed (live)");
        return null;
    }

    /**
     * Keeps the battery hidden even when a controller re-shows the view —
     * and puts it back the moment {@code battery_hide} is switched off.
     */
    private static void hideView(final View view) {
        if (view == null) return;
        final int[] original = {view.getVisibility()};
        view.setVisibility(View.GONE);
        view.setAlpha(0f);
        synchronized (HIDDEN) {
            if (HIDDEN.put(view, Boolean.TRUE) != null) return;
        }
        try {
            view.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    try {
                        if (Config.getBoolean("battery_hide", false)) {
                            if (view.getVisibility() != View.GONE) view.setVisibility(View.GONE);
                            if (view.getAlpha() != 0f) view.setAlpha(0f);
                        } else {
                            if (view.getVisibility() != original[0] && original[0] != 0) {
                                view.setVisibility(original[0]);
                            }
                            if (view.getAlpha() != 1f) view.setAlpha(1f);
                        }
                    } catch (Throwable ignored) {
                    }
                    return true;
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** First colours seen per drawable, so clearing the keys restores them. */
    private static final java.util.WeakHashMap<Object, int[]> ORIGINALS = new java.util.WeakHashMap<>();

    /** Rewrites the colours Samsung's draw() reads for this frame (live). */
    private static void applyTint(Object target) {
        if (target == null) return;
        String configured = Config.get("battery_color", "").trim();
        if (configured.isEmpty()) {
            restore(target);                              // unapplied: stock colours
            return;
        }
        int normal = parseColor(configured);
        int low = Config.get("battery_low_color", "").isEmpty()
                ? normal : parseColor(Config.get("battery_low_color", configured));
        int charging = Config.get("battery_charging_color", "").isEmpty()
                ? normal : parseColor(Config.get("battery_charging_color", configured));
        int threshold = Config.getInt("battery_low_threshold", 20);
        try {
            Object context = Helpers.getObjectField(target, "context");
            if (context instanceof Context && !Config.targetMatches((Context) context)) return;
        } catch (Throwable ignored) {
        }
        synchronized (ORIGINALS) {
            if (!ORIGINALS.containsKey(target)) {
                int levelColor = 0, iconTint = 0, paintColor = 0;
                try { levelColor = Helpers.getIntField(target, "batteryLevelColor"); } catch (Throwable ignored) { }
                try { iconTint = Helpers.getIntField(target, "iconTint"); } catch (Throwable ignored) { }
                try {
                    Object p = Helpers.getObjectField(target, "batteryLevelPaint");
                    if (p instanceof android.graphics.Paint) paintColor = ((android.graphics.Paint) p).getColor();
                } catch (Throwable ignored) { }
                ORIGINALS.put(target, new int[]{levelColor, iconTint, paintColor});
            }
        }

        int level = 100;
        boolean isCharging = false;
        try {
            Object state = Helpers.getObjectField(target, "batteryState");
            level = Helpers.getIntField(state, "level");
            Object chargingValue = Helpers.getObjectField(state, "charging");
            isCharging = chargingValue instanceof Boolean && (Boolean) chargingValue;
        } catch (Throwable ignored) {
        }
        int color = isCharging ? charging : (level <= threshold ? low : normal);
        try {
            Helpers.setIntField(target, "batteryLevelColor", color);
        } catch (Throwable ignored) {
        }
        try {
            Helpers.setIntField(target, "iconTint", color);
        } catch (Throwable ignored) {
        }
        try {
            int[] colors = (int[]) Helpers.getObjectField(target, "colors");
            if (colors != null) {
                for (int i = 1; i < colors.length; i += 2) colors[i] = color;
            }
        } catch (Throwable ignored) {
        }
        try {
            // Samsung keeps a cached Paint for the fill; update it as well so
            // the very first frame after a SystemUI restart is already tinted.
            Object paint = Helpers.getObjectField(target, "batteryLevelPaint");
            if (paint instanceof android.graphics.Paint) {
                ((android.graphics.Paint) paint).setColor(color);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Puts the drawable's own colours back when battery_color is cleared. */
    private static void restore(Object target) {
        int[] original;
        synchronized (ORIGINALS) {
            original = ORIGINALS.get(target);
        }
        if (original == null) return;
        try {
            Helpers.setIntField(target, "batteryLevelColor", original[0]);
        } catch (Throwable ignored) {
        }
        try {
            Helpers.setIntField(target, "iconTint", original[1]);
        } catch (Throwable ignored) {
        }
        try {
            Object paint = Helpers.getObjectField(target, "batteryLevelPaint");
            if (paint instanceof android.graphics.Paint) {
                ((android.graphics.Paint) paint).setColor(original[2]);
            }
        } catch (Throwable ignored) {
        }
    }

    private static int parseColor(String value) {
        try {
            return (int) (Long.parseLong(value.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable t) {
            return -11870592;
        }
    }

    private Battery() {
    }
}
