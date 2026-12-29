// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.graphics.drawable.Drawable;
import android.view.View;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * QS panel / notification shade background alpha.
 *
 * <p>Hooks constructors plus the first inflate/attach so a background that is
 * assigned after construction is still caught. Both the Android 12+
 * ({@code shade.}) and the Android 11 ({@code statusbar.phone.}) shade class
 * names are supported.
 */
public final class Transparency {

    private static final String CLS_QSPANEL = "com.android.systemui.qs.QSPanel";
    private static final String CLS_SHADE = "com.android.systemui.shade.NotificationShadeWindowView";
    private static final String CLS_SHADE_OLD = "com.android.systemui.statusbar.phone.NotificationShadeWindowView";

    public static String hook(ClassLoader classLoader) {
        final int qsAlpha = Config.getInt("qs_alpha", 100);
        final int shadeAlpha = Config.getInt("shade_alpha", 100);
        int installed = 0;
        StringBuilder missing = new StringBuilder();

        {
            Class<?> panel = Compat.findClass(classLoader, CLS_QSPANEL);
            if (panel == null) {
                append(missing, CLS_QSPANEL);
            } else if (hookAlpha(panel, qsAlpha, "qs")) {
                installed++;
            }
        }

        {
            Class<?> shade = Compat.firstClass(classLoader, CLS_SHADE, CLS_SHADE_OLD);
            if (shade == null) {
                append(missing, CLS_SHADE);
            } else if (hookAlpha(shade, shadeAlpha, "shade")) {
                installed++;
            }
        }

        if (installed > 0) {
            Live.onConfig("transparency", new Runnable() {
                @Override
                public void run() {
                    java.util.List<View> views;
                    synchronized (SURFACES) {
                        views = new java.util.ArrayList<>(SURFACES.keySet());
                    }
                    for (View view : views) {
                        try {
                            if (view != null) applyAlpha(view, livePercent(SURFACES.get(view)), SURFACES.get(view));
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            XLog.once("transparency", "[PolyQon] transparency hook installed (live)");
            return null;
        }
        return missing.length() == 0 ? "no hookable panel class" : "class not found: " + missing;
    }

    private static boolean hookAlpha(Class<?> type, final int percent, final String key) {
        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    applyAlpha(param.thisObject, livePercent(key), key);
                } catch (Throwable t) {
                    XLog.error("alpha:" + key, key + " alpha err", t);
                }
            }
        };

        boolean attached = Compat.attached(Xp.hookAllConstructors(type, hook));

        // onFinishInflate()/onAttachedToWindow() are declared per subclass (or
        // only on View), so hooking those names on `type` returned an empty set
        // for the shade view and is not the right shape. Hook the one method
        // View itself declares and filter by the target class instead.
        attached |= Compat.attached(Xp.hookAllMethods(View.class, "onAttachedToWindow",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            if (!type.isInstance(param.thisObject)) return;
                            applyAlpha(param.thisObject, livePercent(key), key);
                        } catch (Throwable t) {
                            XLog.error("alpha:" + key, key + " alpha err", t);
                        }
                    }
                }));
        return attached;
    }

    /** Current alpha for this surface; 100 means "not transparent". */
    private static int livePercent(String key) {
        try {
            String configKey = "qs".equals(key) ? "qs_alpha" : "shade_alpha";
            return Math.max(0, Math.min(100, Config.getInt(configKey, 100)));
        } catch (Throwable t) {
            return 100;
        }
    }

    /** Surfaces seen so far (weakly held) with the key that governs them. */
    private static final java.util.Map<View, String> SURFACES = new java.util.WeakHashMap<>();

    private static void applyAlpha(Object target, int percent, String key) {
        if (!(target instanceof View)) return;
        // The shade window is also what the lock screen shows: transparency on it
        // turned her lock screen into a coloured sheet. Leave it alone while locked.
        if (ShadeTint.locked((View) target)) {
            Drawable background = ((View) target).getBackground();
            if (background != null) background.mutate().setAlpha(255);
            return;
        }
        remember(target, key);
        Drawable background = ((View) target).getBackground();
        if (background == null) return;
        background.mutate().setAlpha(percent >= 100 ? 255 : (int) (percent * 2.55f));
        XLog.once("alpha-done:" + key, "[PolyQon] " + key + " background alpha " + percent + "%");
    }

    private static void remember(Object target, String key) {
        if (!(target instanceof View)) return;
        synchronized (SURFACES) {
            SURFACES.put((View) target, key);
        }
    }

    private static void append(StringBuilder sb, String value) {
        if (sb.length() > 0) sb.append(" / ");
        sb.append(value);
    }

    private Transparency() {
    }
}
