// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.media.AudioManager;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Foreground-app features: per-app refresh-rate lock (Display Assistant) and
 * per-app volume offset (Sound Assistant).
 *
 * <p>Both need to know which package is in front, so this hooks the activity
 * task manager's resumed-activity path and reacts on change. Everything is
 * class-gated: if the member is not where it is on AOSP, the hook reports itself
 * skipped and nothing else in the module is affected.
 *
 * <p>Keys:
 * <ul>
 *   <li>{@code refresh_lock_pkgs} = comma separated packages</li>
 *   <li>{@code refresh_lock_hz} = 60 / 90 / 120 (0 = off)</li>
 *   <li>{@code perapp_volume_pkgs} / {@code perapp_volume_level} = stream index</li>
 * </ul>
 */
public final class Foreground {

    private static String lastPackage = "";
    private static Context appContext;

    private Foreground() {
    }

    public static String hook(ClassLoader cl, Context ctx) {
        appContext = ctx;
        String[] candidates = {
                "com.android.server.wm.ActivityTaskManagerService",
                "com.android.server.am.ActivityTaskManagerService",
                "com.android.server.wm.ActivityTaskSupervisor"
        };
        Class<?> type = null;
        for (String c : candidates) {
            type = Compat.findClass(cl, c);
            if (type != null) break;
        }
        if (type == null) return Compat.missingClasses(candidates);

        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    String pkg = packageFrom(param.args);
                    if (pkg != null && !pkg.equals(lastPackage)) {
                        lastPackage = pkg;
                        apply(pkg);
                    }
                } catch (Throwable t) {
                    XLog.error("foreground", "apply failed", t);
                }
            }
        };

        boolean ok = Compat.attached(Xp.hookAllMethods(type, "setResumedActivity", hook));
        ok |= Compat.attached(Xp.hookAllMethods(type, "onActivityResumed", hook));
        ok |= Compat.attached(Xp.hookAllMethods(type, "setFocusedTask", hook));
        return ok ? null : "activity task manager found but no resumed-activity member";
    }

    private static String packageFrom(Object[] args) {
        if (args == null) return null;
        for (Object a : args) {
            if (a instanceof String) {
                String s = (String) a;
                if (s.indexOf('.') > 0 && s.indexOf(' ') < 0) return s;
            } else if (a != null) {
                try {
                    Object comp = Helpers.getObjectField(a, "packageName");
                    if (comp instanceof String) return (String) comp;
                } catch (Throwable ignored) {
                }
                try {
                    Object info = Helpers.getObjectField(a, "info");
                    if (info != null) {
                        Object p = Helpers.getObjectField(info, "packageName");
                        if (p instanceof String) return (String) p;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static void apply(String pkg) {
        if (appContext == null) return;
        int hz = Config.getInt("refresh_lock_hz", 0);
        String list = Config.get("refresh_lock_pkgs", "");
        if (hz > 0 && inList(list, pkg)) {
            try {
                android.provider.Settings.System.putFloat(appContext.getContentResolver(),
                        "peak_refresh_rate", hz);
                android.provider.Settings.System.putFloat(appContext.getContentResolver(),
                        "min_refresh_rate", hz);
            } catch (Throwable t) {
                XLog.error("foreground", "refresh lock failed", t);
            }
        }

        int level = Config.getInt("perapp_volume_level", -1);
        String vlist = Config.get("perapp_volume_pkgs", "");
        if (level >= 0 && inList(vlist, pkg)) {
            try {
                AudioManager am = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0);
                }
            } catch (Throwable t) {
                XLog.error("foreground", "per-app volume failed", t);
            }
        }
    }

    private static boolean inList(String csv, String pkg) {
        if (csv == null || csv.isEmpty() || pkg == null) return false;
        for (String part : csv.split(",")) {
            if (part.trim().equals(pkg)) return true;
        }
        return false;
    }
}
