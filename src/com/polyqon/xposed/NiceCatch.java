// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * Nice Catch — a small history of toasts and vibrations.
 *
 * <p>Both happen in system_server, so this only runs when the module is scoped
 * to {@code android} as well as SystemUI (the installer adds it). The records go
 * to the same JSONL file the app already reads for notification history, one
 * object per line with a {@code kind} field.
 *
 * <p>Keys: {@code nice_catch} (on/off), {@code nice_catch_max} (default 200).
 */
public final class NiceCatch {

    private static final String FILE = "/data/user_de/0/com.android.systemui/polyqon-catch.jsonl";

    private NiceCatch() {
    }

    public static String hook(ClassLoader cl) {
        boolean any = false;
        any |= hookToasts(cl);
        any |= hookVibrations(cl);
        any |= hookMute(cl);
        return any ? null : "no toast/vibration member found";
    }

    private static boolean hookToasts(ClassLoader cl) {
        Class<?> nms = Compat.findClass(cl, "com.android.server.notification.NotificationManagerService");
        if (nms == null) return false;
        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    // enqueueToast(pkg, ...) — the package is the useful part.
                    if (param.args.length > 0 && param.args[0] instanceof String) {
                        append("toast", (String) param.args[0], "");
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        boolean ok = Compat.attached(Xp.hookAllMethods(nms, "enqueueToast", hook));
        ok |= Compat.attached(Xp.hookAllMethods(nms, "enqueueToastForAccessibility", hook));
        return ok;
    }

    private static boolean hookVibrations(ClassLoader cl) {
        Class<?> vs = Compat.findClass(cl, "com.android.server.vibrator.VibratorManagerService");
        if (vs == null) vs = Compat.findClass(cl, "com.android.server.VibratorService");
        if (vs == null) return false;
        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    append("buzz", String.valueOf(param.args.length > 0 ? param.args[0] : ""), "");
                } catch (Throwable ignored) {
                }
            }
        };
        return Compat.attached(Xp.hookAllMethods(vs, "vibrate", hook));
    }

    /** NotiStar per-app mute: drop notifications from the listed packages. */
    private static boolean hookMute(ClassLoader cl) {
        Class<?> nms = Compat.findClass(cl, "com.android.server.notification.NotificationManagerService");
        if (nms == null) return false;
        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void beforeHookedMethod(HookParam param) {
                try {
                    String list = Config.get("notif_mute_pkgs", "");
                    if (list == null || list.isEmpty()) return;
                    String pkg = null;
                    for (Object a : param.args) {
                        if (a instanceof String && ((String) a).indexOf('.') > 0) { pkg = (String) a; break; }
                    }
                    if (pkg == null) return;
                    for (String part : list.split(",")) {
                        if (part.trim().equals(pkg)) { param.setResult(null); return; }
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        boolean ok = Compat.attached(Xp.hookAllMethods(nms, "enqueueNotificationInternal", hook));
        ok |= Compat.attached(Xp.hookAllMethods(nms, "enqueueNotification", hook));
        return ok;
    }

    private static void append(String kind, String who, String extra) {
        if (!Config.getBoolean("nice_catch", true)) return;
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("kind", kind);
            o.put("who", who == null ? "" : who);
            o.put("extra", extra == null ? "" : extra);
            o.put("t", System.currentTimeMillis());
            java.io.File f = new java.io.File(FILE);
            int max = Config.getInt("nice_catch_max", 200);
            if (f.exists() && f.length() > Math.max(64, max) * 512L) {
                f.delete();
            }
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            try {
                w.write(o.toString());
                w.write("\n");
            } finally {
                w.close();
            }
            f.setReadable(true, false);
        } catch (Throwable ignored) {
        }
    }
}
