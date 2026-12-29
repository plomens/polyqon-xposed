// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * NavStar — the gesture handle under the navigation bar.
 *
 * <p>The handle is an ordinary View inside the navigation bar. Class names move
 * between One UI releases, so every candidate is tried and the first one that
 * exists is used; when none exists the hook reports itself skipped instead of
 * pretending to work.
 *
 * <p>Keys: {@code nav_handle_hide}, {@code nav_handle_color},
 * {@code nav_handle_width} (dp, 0 = stock).
 */
public final class NavStar {

    private static final String[] BAR_CLASSES = {
            "com.android.systemui.navigationbar.NavigationBarView",
            "com.android.systemui.navigationbar.NavigationBar",
            "com.android.systemui.navigationbar.views.NavigationBarView"
    };
    private static final String[] HANDLE_IDS = {
            "navigation_bar_handle", "navbar_handle", "gesture_handle", "home_handle"
    };

    private NavStar() {
    }

    public static String hook(ClassLoader cl) {
        Class<?> bar = null;
        for (String name : BAR_CLASSES) {
            bar = Compat.findClass(cl, name);
            if (bar != null) break;
        }
        if (bar == null) return Compat.missingClasses(BAR_CLASSES);

        MethodHook apply = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (param.thisObject instanceof View) paint((View) param.thisObject);
                } catch (Throwable t) {
                    XLog.error("navstar", "paint failed", t);
                }
            }
        };
        boolean attached;
        attached = Compat.attached(Xp.hookAllMethods(bar, "onAttachedToWindow", apply));
        attached |= Compat.attached(Xp.hookAllMethods(bar, "onFinishInflate", apply));
        attached |= Compat.attached(Xp.hookAllMethods(bar, "updateNavigationBar", apply));

        if (attached) {
            Live.onConfig("navstar", new Runnable() {
                @Override
                public void run() {
                    // views repaint themselves on the next layout pass
                }
            });
        }
        return attached ? null : "navigation bar found but no hookable members";
    }

    private static void paint(View bar) {
        View handle = findHandle(bar);
        if (handle == null) return;
        boolean hide = Config.getBoolean("nav_handle_hide", false);
        handle.setVisibility(hide ? View.GONE : View.VISIBLE);
        if (hide) return;

        int width = Config.getInt("nav_handle_width", 0);
        if (width > 0) {
            ViewGroup.LayoutParams lp = handle.getLayoutParams();
            if (lp != null) {
                lp.width = Math.round(width * handle.getResources().getDisplayMetrics().density);
                handle.setLayoutParams(lp);
            }
        }

        String colour = Config.get("nav_handle_color", "");
        if (colour != null && !colour.isEmpty()) {
            try {
                int c = (int) (Long.parseLong(colour.replace("#", ""), 16) | 0xFF000000L);
                Drawable bg = handle.getBackground();
                if (bg != null) bg.setTintList(ColorStateList.valueOf(c));
                handle.setBackgroundTintList(ColorStateList.valueOf(c));
            } catch (Throwable ignored) {
            }
        }
    }

    private static View findHandle(View bar) {
        if (!(bar instanceof ViewGroup)) return null;
        ViewGroup group = (ViewGroup) bar;
        String pkg = bar.getContext().getPackageName();
        for (String id : HANDLE_IDS) {
            int res = bar.getResources().getIdentifier(id, "id", pkg);
            if (res != 0) {
                View v = group.findViewById(res);
                if (v != null) return v;
            }
        }
        // Fallback: the handle is the shallowest child with no text and a tiny height.
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child != null && child.getHeight() > 0 && child.getWidth() > 0
                    && child.getHeight() < dp(child, 40)) {
                return child;
            }
        }
        return null;
    }

    private static int dp(View v, int value) {
        return Math.round(value * v.getResources().getDisplayMetrics().density);
    }
}
