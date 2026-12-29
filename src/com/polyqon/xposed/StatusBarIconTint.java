// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import java.util.Map;
import java.util.WeakHashMap;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Status-bar icon colour, applied where Samsung applies its own.
 *
 * <p>Replacing the icon colour resources never stuck: SystemUI recomputes every
 * icon's tint at runtime (theme change, notification arrival, dark-mode switch)
 * and overwrites whatever the resource said. {@code StatusBarIconView} has its
 * own colour entry points — {@code setIconColor(int, boolean)} for the live tint
 * and {@code setStaticDrawableColor(int)} for icons with a fixed colour — so the
 * configured colour is substituted at those calls, after Samsung has decided to
 * repaint, which is what makes it stay.
 *
 * <p>Live: the colour is read on every call, and when the configuration changes
 * every icon we have seen is asked to recolour itself ({@link Live}), so the new
 * colour appears at once with no SystemUI restart. Turning the key off puts
 * Samsung's own colour back on the next repaint.
 *
 * <p>Key: {@code sb_icon_color} ({@code #RRGGBB}, empty = feature off).
 * Nothing here may throw into SystemUI.
 */
final class StatusBarIconTint {

    private static final String TAG = "sb_icon_tint";
    private static final String KEY = "sb_icon_color";
    private static final String CLS_ICON_VIEW = "com.android.systemui.statusbar.StatusBarIconView";

    /** Icon views seen so far, so a settings change can repaint them. */
    private static final Map<Object, Boolean> VIEWS = new WeakHashMap<>();

    static String hook(ClassLoader classLoader) {
        final Class<?> view = Compat.findClass(classLoader, CLS_ICON_VIEW);
        if (view == null) return "StatusBarIconView not found";

        // setIconColor(int color, boolean animate): swap the colour argument.
        boolean attached = Compat.attached(Xp.hookAllMethods(view, "setIconColor",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            remember(param.thisObject);
                            if (param.args.length < 1) return;
                            if (!isSystemIcon(param.thisObject)) return;  // app notifications keep their own colour
                            int live = liveColour();
                            if (live == 0) return;             // feature off
                            param.args[0] = live;
                            XLog.once(TAG + ":live", "[PolyQon] status-bar icons tinted "
                                    + String.format("#%08X", live));
                        } catch (Throwable t) {
                            XLog.error(TAG, "icon colour hook failed", t);
                        }
                    }
                }));

        // setStaticDrawableColor(int colour) is used for icons that keep one colour.
        attached |= Compat.attached(Xp.hookAllMethods(view, "setStaticDrawableColor",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            remember(param.thisObject);
                            if (param.args.length < 1) return;
                            if (!isSystemIcon(param.thisObject)) return;  // app notifications keep their own colour
                            int live = liveColour();
                            if (live == 0) return;             // feature off
                            param.args[0] = live;
                            XLog.once(TAG + ":static", "[PolyQon] static status-bar icon tinted "
                                    + String.format("#%08X", live));
                        } catch (Throwable t) {
                            XLog.error(TAG, "static icon colour hook failed", t);
                        }
                    }
                }));

        if (!attached) return "StatusBarIconView has no colour entry point";

        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                repaintAll();
            }
        });
        return null;
    }

    private static void remember(Object icon) {
        if (icon == null) return;
        synchronized (VIEWS) {
            VIEWS.put(icon, Boolean.TRUE);
        }
    }

    /**
     * True when the view holds a system icon (signal, Wi-Fi, battery, alarm...)
     * rather than an app's notification icon.
     *
     * <p>Tinting every icon painted app notifications as solid blocks: their
     * drawables are full-colour bitmaps, and replacing the colour with SRC_ATOP
     * leaves a white rectangle. System icons are
     * masks, so they take a colour correctly.
     */
    private static boolean isSystemIcon(Object view) {
        try {
            Object icon = Helpers.callMethod(view, "getIcon");
            if (icon == null) return true;
            Object pkg = null;
            try {
                pkg = Helpers.getObjectField(icon, "pkg");
            } catch (Throwable a) {
                try {
                    pkg = Helpers.getObjectField(icon, "iconPackage");
                } catch (Throwable b) {
                    return true;
                }
            }
            if (pkg == null) return true;                 // system icons carry no package
            String p = String.valueOf(pkg);
            if (p.isEmpty() || "null".equals(p)) return true;
            return "android".equals(p) || "com.android.systemui".equals(p);
        } catch (Throwable t) {
            return true;
        }
    }

    /** Asks each icon view to recolour itself through Samsung's own call. */
    private static void repaintAll() {
        int live = liveColour();
        if (live == 0) return;
        java.util.List<Object> icons;
        synchronized (VIEWS) {
            icons = new java.util.ArrayList<>(VIEWS.keySet());
        }
        for (Object icon : icons) {
            try {
                if (!isSystemIcon(icon)) continue;
                Helpers.callMethod(icon, "setIconColor", live, false);
            } catch (Throwable ignored) {
            }
        }
    }

    private static int liveColour() {
        try {
            String now = Config.get(KEY, "").trim();
            if (now.isEmpty()) return 0;
            return parse(now);
        } catch (Throwable t) {
            return 0;
        }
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

    private StatusBarIconTint() {
    }
}
