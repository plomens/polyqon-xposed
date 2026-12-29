// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * "4G" instead of "LTE" in the status bar.
 *
 * <p>Only touches {@code MobileMappings$Config.show4gForLte}, which exists on
 * Android 10+ / One UI 2+. The class is loaded from the SystemUI class loader
 * (SettingsLib is bundled into SystemUI), so the same hook works without
 * scoping the Settings app.
 */
public final class NetworkTweaks {

    private static final String CLS_MOBILE = "com.android.settingslib.mobile.MobileMappings$Config";

    public static String hook(ClassLoader classLoader) {
        Class<?> config = Compat.findClass(classLoader, CLS_MOBILE);
        if (config == null) return Compat.missingClasses(CLS_MOBILE);

        boolean attached = Compat.attached(Xp.hookAllMethods(config, "readConfig", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    Object result = param.getResult();
                    if (result == null) return;
                    // Live: the swap follows the key, no reload needed.
                    if (!Config.getBoolean("show_4g", false)) return;
                    Helpers.setObjectField(result, "show4gForLte", true);
                    XLog.once("network", "[PolyQon] 4G-instead-of-LTE applied");
                } catch (Throwable t) {
                    XLog.error("network", "4G swap err", t);
                }
            }
        }));

        if (!attached) return "class found but no readConfig method";

        XLog.once("network", "[PolyQon] 4G/LTE swap hook installed");
        return null;
    }

    private NetworkTweaks() {
    }
}
