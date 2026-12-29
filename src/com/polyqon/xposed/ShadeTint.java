// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;

import java.util.Map;
import java.util.WeakHashMap;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * Shade tint, applied to the view instead of the resource.
 *
 * <p>The old attempt replaced the scrim colour resources and bled into the lock
 * screen, because the shade and the lock screen share them. This paints the
 * notification panel view itself, so only an open shade is affected and the
 * lock screen keeps its own scrim.
 *
 * <p>Live: the colour is read at paint time and every known panel is repainted
 * when the configuration file changes ({@link Live}), so moving the colour
 * picker is visible immediately — no SystemUI restart. Turning the key off puts
 * the panel's original background back.
 *
 * <p>Keys: {@code shade_color} ({@code #RRGGBB}, empty = feature off) and
 * {@code shade_alpha} (20-100, percent). {@link QuickPanelTheme} reuses the same
 * scoped path with {@code qs_theme_color} / {@code qs_theme_alpha}, which is how
 * the QS tint stays off the lock screen. Nothing here may throw into SystemUI.
 */
final class ShadeTint {

    private static final String TAG = "shade_tint";
    private static final String CLS_PANEL = "com.android.systemui.shade.NotificationPanelView";

    /** Panels seen so far, with the background they had before we touched them. */
    private static final Map<View, Drawable> PANELS = new WeakHashMap<>();

    static String hook(ClassLoader classLoader) {
        return tint(classLoader, TAG, "shade_color", "shade_alpha");
    }

    /**
     * Installs the scoped panel tint for one key pair. The lock-screen guard is
     * inside {@link #paint}, so a second caller (the QS theme) can never paint
     * the lock screen either.
     */
    static String tint(ClassLoader classLoader, final String tag,
                       final String colourKey, final String alphaKey) {
        final Class<?> panel = Compat.findClass(classLoader, CLS_PANEL);
        if (panel == null) return "NotificationPanelView not found";

        // onAttachedToWindow is declared on View, not on the panel, so
        // hookAllMethods(panel, ...) finds nothing: hook View and filter.
        boolean attached = false;
        try {
            Class<?> view = Class.forName("android.view.View", false, classLoader);
            attached = Compat.attached(Xp.hookAllMethods(view, "onAttachedToWindow",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                if (panel.isInstance(param.thisObject)) {
                                    track((View) param.thisObject, colourKey, alphaKey, tag);
                                }
                            } catch (Throwable t) {
                                XLog.error(tag, "attach filter failed", t);
                            }
                        }
                    }));
        } catch (Throwable t) {
            XLog.error(tag, "attach hook failed", t);
        }

        // Second trigger, for the case where the panel is already attached when
        // the module loads (SystemUI restarted with the shade open).
        attached |= Compat.attached(Xp.hookAllConstructors(panel,
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        if (param.thisObject instanceof View) {
                            track((View) param.thisObject, colourKey, alphaKey, tag);
                        }
                    }
                }));

        // Repaint when the shade is shown: after a lock/unlock cycle the panel is
        // the same view, and it must be re-evaluated rather than left tinted.
        try {
            Class<?> viewClass = Class.forName("android.view.View", false, classLoader);
            attached |= Compat.attached(Xp.hookAllMethods(viewClass,
                    "onVisibilityChanged", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                if (!panel.isInstance(param.thisObject)) return;
                                View v = (View) param.thisObject;
                                if (v.getVisibility() == View.VISIBLE) {
                                    paint(v, colourKey, alphaKey, tag);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }));
        } catch (Throwable t) {
            XLog.error(tag, "visibility hook failed", t);
        }

        // Any settings change repaints every panel we know about.
        Live.onConfig(tag, new Runnable() {
            @Override
            public void run() {
                repaintAll(colourKey, alphaKey, tag);
            }
        });

        return attached ? null : "NotificationPanelView has no hookable attach";
    }

    private static void track(View view, String colourKey, String alphaKey, String tag) {
        synchronized (PANELS) {
            if (!PANELS.containsKey(view)) PANELS.put(view, view.getBackground());
        }
        paint(view, colourKey, alphaKey, tag);
    }

    private static void repaintAll(String colourKey, String alphaKey, String tag) {
        java.util.List<View> views;
        synchronized (PANELS) {
            views = new java.util.ArrayList<>(PANELS.keySet());
        }
        for (View view : views) {
            if (view != null) paint(view, colourKey, alphaKey, tag);
        }
    }

    /**
     * True while the device is locked. The shade and the lock screen share
     * {@code NotificationPanelView} / {@code NotificationShadeWindowView} on
     * One UI, so painting unconditionally made the whole lock screen purple.
     */
    static boolean locked(View view) {
        try {
            android.app.KeyguardManager km = (android.app.KeyguardManager) view.getContext()
                    .getSystemService(android.content.Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Paints the panel once it has a window; posts so it cannot disturb layout. */
    private static void paint(final View view, final String colourKey,
                              final String alphaKey, final String tag) {
        if (view == null) return;
        view.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (locked(view)) {
                        restore(view);                  // lock screen keeps its own scrim
                        ShadeUniform.restore(view);
                        return;
                    }
                    String colour = Config.get(colourKey, "").trim();
                    if (colour.isEmpty()) {
                        restore(view);
                        ShadeUniform.restore(view);
                        return;
                    }
                    int argb = parse(colour);
                    if (argb == 0) {
                        restore(view);
                        ShadeUniform.restore(view);
                        return;
                    }
                    // One colour, one alpha, whole screen: the QS card's own blur
                    // layers are faded out so they cannot make it a second surface.
                    ShadeUniform.uniform(view);
                    int percent = Math.max(20, Math.min(100, Config.getInt(alphaKey, 100)));
                    int alpha = Math.round(percent * 255f / 100f);
                    view.setBackground(new ColorDrawable(Color.argb(alpha,
                            Color.red(argb), Color.green(argb), Color.blue(argb))));
                    XLog.once(tag, "[PolyQon] " + tag + " tint applied ("
                            + String.format("#%08X", argb) + " @ " + (alpha * 100 / 255) + "%)");
                } catch (Throwable t) {
                    XLog.error(tag, tag + " tint failed", t);
                }
            }
        });
    }

    private static void restore(View view) {
        Drawable original;
        synchronized (PANELS) {
            original = PANELS.get(view);
        }
        view.setBackground(original);
    }

    private static int parse(String value) {
        try {
            String hex = value.startsWith("#") ? value.substring(1) : value;
            long parsed = Long.parseLong(hex, 16);
            if (hex.length() <= 6) parsed |= 0xFF000000L;
            return (int) parsed;
        } catch (Throwable t) {
            return 0;
        }
    }

    private ShadeTint() {
    }
}
