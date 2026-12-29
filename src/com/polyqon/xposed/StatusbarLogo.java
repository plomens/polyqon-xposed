// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Map;
import java.util.WeakHashMap;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * Optional status-bar text logo.
 *
 * <p>Only touches {@code PhoneStatusBarView} (One UI 1-8.5). The logo is tagged
 * so repeated inflation cannot add duplicates.
 *
 * <p>Live: text, size, colour and side are read each time the logo is applied,
 * and the containers we have seen are updated when the configuration changes
 * ({@link Live}) — so editing the logo in the app is visible at once. Empty
 * {@code sb_logo} removes it.
 */
public final class StatusbarLogo {

    private static final String CLS_PSBV = "com.android.systemui.statusbar.phone.PhoneStatusBarView";
    private static final String TAG_LOGO = "polyqon_logo";

    private static final Map<ViewGroup, Boolean> ROOTS = new WeakHashMap<>();

    public static String hook(ClassLoader classLoader) {
        Class<?> statusBarView = Compat.findClass(classLoader, CLS_PSBV);
        if (statusBarView == null) return Compat.missingClasses(CLS_PSBV);

        boolean attached = Compat.attached(Xp.hookAllMethods(statusBarView, "onFinishInflate",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            if (!(param.thisObject instanceof ViewGroup)) return;
                            ViewGroup root = (ViewGroup) param.thisObject;
                            synchronized (ROOTS) {
                                ROOTS.put(root, Boolean.TRUE);
                            }
                            apply(root);
                        } catch (Throwable t) {
                            XLog.error("logo", "logo err", t);
                        }
                    }
                }));

        if (!attached) return "class found but no onFinishInflate";

        Live.onConfig("sb_logo", new Runnable() {
            @Override
            public void run() {
                java.util.List<ViewGroup> roots;
                synchronized (ROOTS) {
                    roots = new java.util.ArrayList<>(ROOTS.keySet());
                }
                for (ViewGroup root : roots) {
                    if (root != null) apply(root);
                }
            }
        });

        XLog.once("logo", "[PolyQon] status-bar logo hook installed (live)");
        return null;
    }

    /** Adds, updates or removes the logo according to the current settings. */
    private static void apply(ViewGroup root) {
        String text = Config.get("sb_logo", "").trim();
        String position = Config.get("sb_logo_position", "left");
        int size = Config.getInt("sb_logo_size", 12);
        int color = parseColor(Config.get("sb_logo_color", "#ffffff"));

        boolean right = "right".equals(position);
        int id = root.getContext() == null ? 0 : root.getContext().getResources().getIdentifier(
                right ? "status_bar_end_side_content" : "status_bar_start_side_except_heads_up",
                "id", root.getContext().getPackageName());
        if (id == 0) {
            XLog.once("logo-container", "[PolyQon] logo container not found");
            return;
        }
        ViewGroup container = (ViewGroup) root.findViewById(id);
        if (container == null) {
            XLog.once("logo-container", "[PolyQon] logo container not found");
            return;
        }

        TextView logo = null;
        for (int i = 0; i < container.getChildCount(); i++) {
            if (TAG_LOGO.equals(container.getChildAt(i).getTag())) {
                logo = (TextView) container.getChildAt(i);
                break;
            }
        }

        if (text.isEmpty()) {
            if (logo != null) container.removeView(logo);
            return;
        }

        if (logo == null) {
            Context context = root.getContext();
            if (context == null) return;
            logo = new TextView(context);
            logo.setTag(TAG_LOGO);
            logo.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            container.addView(logo, right ? container.getChildCount() : 0);
            XLog.once("logo-added", "[PolyQon] status-bar logo added (" + position + ")");
        }
        logo.setText(text);
        logo.setTextSize(size);
        logo.setTextColor(color);
    }

    private static int parseColor(String value) {
        try {
            return (int) (Long.parseLong(value.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable t) {
            return -1;
        }
    }

    private StatusbarLogo() {
    }
}
