// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * QuickStar — "open Quick Settings directly".
 *
 * <p>Double-tapping the status bar expands the Quick Settings panel instead of
 * just the notification shade. The status bar view holds a reference to the
 * SystemUI controller; every known field name is tried, and the action is a
 * single reflective call. When neither the view nor the controller is found the
 * hook reports itself skipped — it never guesses.
 *
 * <p>Key: {@code qs_double_tap} (off | qs | shade).
 */
public final class QuickPull {

    private static final String[] BAR_VIEWS = {
            "com.android.systemui.shade.NotificationShadeWindowView",
            "com.android.systemui.statusbar.phone.PhoneStatusBarView",
            "com.android.systemui.statusbar.phone.PhoneStatusBarViewController",
            "com.android.systemui.statusbar.phone.StatusBarWindowView"
    };
    private static final String[] HOST_FIELDS = {
            "mCentralSurfaces", "mCentralSurfacesImpl", "mBar", "mStatusBar", "mPhoneStatusBar"
    };

    private static final java.util.Map<View, GestureDetector> DETECTORS =
            new java.util.WeakHashMap<>();
    /** The SystemUI controller (CentralSurfaces), captured when it starts. */
    private static volatile Object central;
    private static final String[] CENTRAL = {
            "com.android.systemui.shade.CentralSurfacesImpl",
            "com.android.systemui.statusbar.phone.CentralSurfacesImpl",
            "com.android.systemui.SystemUIApplication"
    };

    private QuickPull() {
    }

    public static String hook(ClassLoader cl) {
        boolean any = false;
        captureCentral(cl);
        for (String name : BAR_VIEWS) {
            Class<?> view = Compat.findClass(cl, name);
            if (view == null) continue;
            any |= armClass(view);
        }
        return any ? null : Compat.missingClasses(BAR_VIEWS);
    }

    private static void captureCentral(ClassLoader cl) {
        for (String name : CENTRAL) {
            Class<?> c = Compat.findClass(cl, name);
            if (c == null) continue;
            MethodHook grab = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    if (param.thisObject != null) central = param.thisObject;
                }
            };
            Compat.attached(Xp.hookAllConstructors(c, grab));
            Compat.attached(Xp.hookAllMethods(c, "start", grab));
            Compat.attached(Xp.hookAllMethods(c, "onCreate", grab));
        }
    }

    /** Hooked once: framework-level dispatch catches every status-bar touch. */
    private static volatile boolean globalHooked;

    private static boolean armClass(Class<?> view) {
        if (globalHooked) return true;
        globalHooked = true;
        // hookAllMethods only sees methods DECLARED on the class — the bar's
        // dispatch lives in ViewGroup, so hooking the subclass was a no-op.
        // Hooking ViewGroup.dispatchTouchEvent catches every touch, then the
        // instance filter keeps it to the status bar strip.
        MethodHook feed = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void beforeHookedMethod(HookParam param) {
                try {
                    if (!(param.thisObject instanceof View)) return;
                    if (!(param.args.length > 0 && param.args[0] instanceof MotionEvent)) return;
                    View v = (View) param.thisObject;
                    String cls = v.getClass().getName();
                    if (cls.indexOf("PhoneStatusBar") < 0
                            && cls.indexOf("StatusBarWindow") < 0
                            && cls.indexOf("NotificationShadeWindow") < 0
                            && cls.indexOf("StatusBarView") < 0) return;
                    MotionEvent ev = (MotionEvent) param.args[0];
                    float top = v.getResources().getDisplayMetrics().density * 140f;
                    if (ev.getRawY() > top) return;
                    GestureDetector d;
                    synchronized (DETECTORS) {
                        d = DETECTORS.get(v);
                        if (d == null) {
                            d = new GestureDetector(v.getContext(),
                                    new GestureDetector.SimpleOnGestureListener() {
                                        @Override
                                        public boolean onDoubleTap(MotionEvent e) {
                                            String mode = Config.get("qs_double_tap", "off").trim().toLowerCase();
                                            if ("off".equals(mode)) return false;
                                            expand(v, "shade".equals(mode));
                                            return true;
                                        }
                                    });
                            DETECTORS.put(v, d);
                            XLog.once("quickpull", "[PolyQon] double-tap armed on " + v.getClass().getSimpleName());
                        }
                    }
                    d.onTouchEvent(ev);
                } catch (Throwable t) {
                    XLog.error("quickpull", "touch feed failed", t);
                }
            }
        };
        boolean ok = false;
        try {
            ok = Compat.attached(Xp.hookAllMethods(android.view.View.class,
                    "dispatchTouchEvent", feed));
            ok |= Compat.attached(Xp.hookAllMethods(android.view.ViewGroup.class,
                    "dispatchTouchEvent", feed));
        } catch (Throwable t) {
            XLog.error("quickpull", "ViewGroup hook failed", t);
        }
        return ok;
    }

    private static void expand(View bar, boolean shadeOnly) {
        try {
            Object host = null;
            for (String f : HOST_FIELDS) {
                try {
                    host = Helpers.getObjectField(bar, f);
                    if (host != null) break;
                } catch (Throwable ignored) {
                }
            }
            if (host == null) host = central;
            if (host == null) host = bar.getContext();
            String[] methods = shadeOnly
                    ? new String[]{"expandNotificationsPanel", "animateExpandNotificationsPanel"}
                    : new String[]{"expandSettingsPanel", "animateExpandSettingsPanel", "expandNotificationsPanel"};
            for (String method : methods) {
                for (Class<?> c = host.getClass(); c != null; c = c.getSuperclass()) {
                    try {
                        java.lang.reflect.Method m = c.getDeclaredMethod(method);
                        m.setAccessible(true);
                        m.invoke(host);
                        XLog.once("quickpull", "[PolyQon] " + method + " fired on " + host.getClass().getSimpleName());
                        return;
                    } catch (NoSuchMethodException ignored) {
                    }
                }
            }
            // Last resort without spawning a process: the platform's own
            // status bar service (the binder `cmd statusbar` drives).
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Object binder = sm.getMethod("getService", String.class).invoke(null, "statusbar");
                if (binder != null) {
                    Class<?> stub = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub");
                    Object service = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
                    String method = shadeOnly ? "expandNotificationsPanel" : "expandSettingsPanel";
                    service.getClass().getMethod(method).invoke(service);
                    XLog.once("quickpull", "[PolyQon] statusbar service " + method + " fired");
                    return;
                }
            } catch (Throwable ignored) {
            }
            XLog.once("quickpull", "[PolyQon] no expand method on " + host.getClass().getName());
        } catch (Throwable t) {
            XLog.error("quickpull", "expand failed", t);
        }
    }
}
