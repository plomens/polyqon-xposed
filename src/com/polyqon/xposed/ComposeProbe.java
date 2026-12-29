// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * Diagnostic only (key {@code debug_qs}): records whether this process creates
 * Compose views at all. One UI 7 can draw the shade in classic Views or in
 * Compose depending on the device; guessing between the two wasted a day, so the
 * module now states which one is in front of it.
 */
final class ComposeProbe {

    private static final String TAG = "compose_probe";

    static String hook(ClassLoader classLoader) {
        if (!Config.getBoolean("debug_qs", false)) return "disabled (debug_qs off)";
        dumpPanelTree(classLoader);
        Class<?> view = Compat.findClass(classLoader, "androidx.compose.ui.platform.ComposeView");
        if (view == null) {
            XLog.info("[PolyQon] debug_qs: ComposeView class not present");
            return "ComposeView not found";
        }
        boolean attached = Compat.attached(Xp.hookAllConstructors(view,
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            android.view.View v = (android.view.View) param.thisObject;
                            XLog.info("[PolyQon] debug_qs ComposeView created"
                                    + " parent=" + (v.getParent() == null ? "none" : v.getParent().getClass().getName()));
                        } catch (Throwable ignored) {
                        }
                    }
                }));
        XLog.info("[PolyQon] debug_qs: ComposeView probe " + (attached ? "installed" : "not attached"));
        return attached ? null : "ComposeView has no constructor";
    }

    /**
     * When the quick panel is inflated, log what its tile views actually are.
     * Two days of guessing whether this ROM draws tiles with View classes or
     * Compose ended the moment the answer was printed instead.
     */
    private static void dumpPanelTree(ClassLoader classLoader) {
        final String[] names = {
                "com.android.systemui.qs.SecQSPanel",
                "com.android.systemui.qs.QSPanel",
                "com.android.systemui.qs.SecQuickQSPanel",
                "com.android.systemui.qs.QuickQSPanel"
        };
        for (String name : names) {
            final Class<?> panel = Compat.findClass(classLoader, name);
            if (panel == null) continue;
            hookPanel(panel, name);
        }
    }

    private static void hookPanel(final Class<?> panel, final String name) {
        MethodHook dump = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (!(param.thisObject instanceof android.view.View)) return;
                    final android.view.View root = (android.view.View) param.thisObject;
                    root.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            StringBuilder sb = new StringBuilder();
                            walk(root, 0, sb);
                            XLog.info("[PolyQon] debug_qs panel tree: " + sb);
                        }
                    }, 1500);
                } catch (Throwable ignored) {
                }
            }
        };
        // Constructors are not inherited, so each concrete panel class has to be
        // hooked by name — hooking QSPanel alone never fires for SecQSPanel.
        boolean ok = Compat.attached(Xp.hookAllConstructors(panel, dump));
        ok |= Compat.attached(Xp.hookAllMethods(panel, "onFinishInflate", dump));
        XLog.info("[PolyQon] debug_qs: panel probe on " + name + " = " + ok);
    }

    private static void walk(android.view.View v, int depth, StringBuilder sb) {
        if (v == null || depth > 4 || sb.length() > 1800) return;
        sb.append(v.getClass().getSimpleName());
        if (v instanceof android.view.ViewGroup) {
            sb.append('[');
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < Math.min(g.getChildCount(), 8); i++) {
                walk(g.getChildAt(i), depth + 1, sb);
                if (i < Math.min(g.getChildCount(), 8) - 1) sb.append(',');
            }
            sb.append(']');
        }
        sb.append(' ');
    }

    private ComposeProbe() {
    }
}
