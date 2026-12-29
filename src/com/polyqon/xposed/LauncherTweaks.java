// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;
import com.polyqon.xposed.xp.LoadPackageParam;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Optional launcher integration.
 *
 * <p>The module remains fully standalone: if no Unbolt Home launcher package is
 * present this class is never called. When the launcher is present, only its
 * public bridge API is used ({@code com.unbolt.home.polyqon.PolyQonLauncherApi});
 * no launcher internals are touched. A launcher without the bridge is reported
 * as skipped ("standalone mode") instead of failing.
 */
public final class LauncherTweaks {

    private static final Set<String> LAUNCHER_PACKAGES = new HashSet<>(Arrays.asList(
            "com.unbolt.home",
            "com.unbolt.home.debug"
    ));

    private static final String API_CLASS = "com.unbolt.home.polyqon.PolyQonLauncherApi";
    private static final String LAUNCHER_CLASS = "com.unbolt.home.UnboltHomeLauncher";

    public static boolean isLauncher(String packageName) {
        try {
            return packageName != null && LAUNCHER_PACKAGES.contains(packageName);
        } catch (Throwable t) {
            return false;
        }
    }

    public static String hook(LoadPackageParam param, Context context) {
        try {
            final Class<?> api = Compat.findClass(param.classLoader, API_CLASS);
            if (api == null) {
                XLog.once("launcher:bridge", "[PolyQon] launcher: no bridge in " + param.packageName + " (standalone mode)");
                return "standalone mode (no PolyQon bridge in " + param.packageName + ")";
            }

            int version = -1;
            try {
                Object value = Helpers.callStaticMethod(api, "version");
                if (value instanceof Integer) version = (Integer) value;
            } catch (Throwable t) {
                XLog.error("launcher:version", "launcher bridge version failed", t);
            }
            XLog.once("launcher:bridge-ok", "[PolyQon] launcher: bridge v" + version + " in " + param.packageName);

            boolean attached = false;
            Class<?> launcher = Compat.findClass(param.classLoader, LAUNCHER_CLASS);
            if (launcher != null) {
                attached = Compat.attached(Xp.hookAllMethods(launcher, "onResume", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam methodParam) {
                        try {
                            Helpers.callStaticMethod(api, "refresh", methodParam.thisObject);
                            XLog.once("launcher:refresh", "[PolyQon] launcher: theme refreshed on resume");
                        } catch (Throwable t) {
                            XLog.error("launcher:refresh", "launcher refresh failed", t);
                        }
                    }
                }));
                if (attached) {
                    XLog.once("launcher:hook", "[PolyQon] launcher: onResume refresh hook installed");
                }
            }

            if (context != null) {
                try {
                    Helpers.callStaticMethod(api, "refresh", context);
                    XLog.once("launcher:initial", "[PolyQon] launcher: initial refresh sent");
                } catch (Throwable t) {
                    XLog.error("launcher:initial", "launcher: initial refresh failed", t);
                }
            }

            if (attached) return null;
            if (launcher == null) return "bridge present but UnboltHomeLauncher not found";
            return "bridge present but onResume not hookable";
        } catch (Throwable t) {
            XLog.error("launcher", "launcher hook failed (isolated)", t);
            return "launcher hook failed: " + t;
        }
    }

    private LauncherTweaks() {
    }
}
