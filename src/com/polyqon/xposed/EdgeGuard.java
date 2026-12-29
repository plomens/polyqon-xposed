// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.view.MotionEvent;
import android.view.View;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * Edge Touch — reject accidental touches in the side strips of the navigation
 * bar (the classic palm-on-edge case that fires "back").
 *
 * <p>Hooked once on ViewGroup.dispatchTouchEvent; only navigation-bar views are
 * filtered, and only the first DOWN inside the strip is swallowed, so normal
 * touches and the rest of the gesture stream behave exactly as before.
 *
 * <p>Keys: {@code edge_guard} (on/off), {@code edge_guard_dp} (strip width).
 */
public final class EdgeGuard {

    private static volatile boolean hooked;
    private static final java.util.Map<View, Boolean> BLOCKED = new java.util.WeakHashMap<>();

    private EdgeGuard() {
    }

    public static String hook(ClassLoader cl) {
        if (hooked) return null;
        try {
            boolean ok = Compat.attached(Xp.hookAllMethods(android.view.ViewGroup.class,
                    "dispatchTouchEvent", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void beforeHookedMethod(HookParam param) {
                            try {
                                if (!Config.getBoolean("edge_guard", false)) return;
                                if (!(param.thisObject instanceof View)) return;
                                if (!(param.args.length > 0 && param.args[0] instanceof MotionEvent)) return;
                                View v = (View) param.thisObject;
                                if (v.getClass().getName().indexOf("NavigationBar") < 0) return;
                                MotionEvent ev = (MotionEvent) param.args[0];
                                int action = ev.getActionMasked();
                                if (action == MotionEvent.ACTION_DOWN) {
                                    float width = v.getResources().getDisplayMetrics().widthPixels;
                                    float strip = Config.getInt("edge_guard_dp", 12)
                                            * v.getResources().getDisplayMetrics().density;
                                    boolean edge = ev.getX() < strip || ev.getX() > width - strip;
                                    synchronized (BLOCKED) {
                                        if (edge) BLOCKED.put(v, Boolean.TRUE);
                                        else BLOCKED.remove(v);
                                    }
                                    if (edge) {
                                        param.setResult(true);
                                        XLog.once("edgeguard", "[PolyQon] edge touch rejected");
                                    }
                                } else if (action == MotionEvent.ACTION_UP
                                        || action == MotionEvent.ACTION_CANCEL) {
                                    boolean blocked;
                                    synchronized (BLOCKED) {
                                        blocked = BLOCKED.remove(v) != null;
                                    }
                                    if (blocked) param.setResult(true);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }));
            hooked = ok;
            return ok ? null : "dispatchTouchEvent not hookable";
        } catch (Throwable t) {
            return "hook failed: " + t;
        }
    }
}
