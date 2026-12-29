// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.provider.Settings;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Expanded volume panel.
 *
 * <p>One UI exposes {@code sound_panel_expand_state} / {@code expand_volume_panel}
 * settings keys; AOSP and older One UI builds need the dialog class to be
 * patched. Both routes are attempted, each isolated. A build with neither is
 * reported as skipped (the settings keys may still have been written).
 */
public final class ExpandedVolume {

    private static final String TAG = "volume";
    private static final String CLS_SEC = "com.android.systemui.volume.SecVolumeDialogImpl";
    private static final String CLS_AOSP = "com.android.systemui.volume.VolumeDialogImpl";

    public static String hook(ClassLoader classLoader, Context context) {
        if (!Config.getBoolean("volume_panel_expanded", false)) {
            return "disabled (volume_panel_expanded=false)";
        }

        boolean settingsWritten = false;
        if (context != null) {
            settingsWritten = putInt(context, "sound_panel_expand_state", 1)
                    | putInt(context, "expand_volume_panel", 1);
        }

        Class<?> dialog = Targets.resolve(classLoader, Targets.VOLUME_DIALOG);
        if (dialog == null) dialog = Compat.firstClass(classLoader, CLS_SEC, CLS_AOSP);
        if (dialog == null) {
            return settingsWritten
                    ? "settings keys only — volume dialog class not found"
                    : "volume dialog class not found";
        }

        boolean attached = Compat.attached(Xp.hookAllConstructors(dialog, new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    expand(param.thisObject);
                } catch (Throwable t) {
                    XLog.error("volume-expand", "expand err", t);
                }
            }
        }));

        if (!attached) return "class found but no constructors";

        XLog.once(TAG, "[PolyQon] volume: hook installed on " + Compat.simpleName(dialog));
        return null;
    }

    private static boolean putInt(Context context, String key, int value) {
        try {
            Settings.System.putInt(context.getContentResolver(), key, value);
            XLog.once("volume-key:" + key, "[PolyQon] volume: " + key + " = " + value);
            return true;
        } catch (Throwable t) {
            XLog.error("volume-key:" + key, "volume settings write failed", t);
            return false;
        }
    }

    private static void expand(Object dialog) {
        String[] booleans = {"mExpandRows", "mExpanded", "mIsFullyExpanded", "mFullyExpanded", "mShowAll", "mAlwaysExpanded"};
        for (String field : booleans) {
            try {
                Helpers.setBooleanField(dialog, field, true);
                XLog.once("volume-field:" + field, "[PolyQon] volume: set " + field + " = true");
                return;
            } catch (Throwable ignored) {
            }
        }

        try {
            Helpers.setIntField(dialog, "mExpandState", 1);
            XLog.once("volume-expandstate", "[PolyQon] volume: set mExpandState = 1");
            return;
        } catch (Throwable ignored) {
        }

        String[] methods = {"setExpanded", "setFullyExpanded", "setExpandAll", "expand"};
        for (String method : methods) {
            try {
                Helpers.callMethod(dialog, method, true);
                XLog.once("volume-method:" + method, "[PolyQon] volume: called " + method + "(true)");
                return;
            } catch (Throwable ignored) {
            }
        }

        try {
            Helpers.callMethod(dialog, "expandAll", new Object[0]);
            XLog.once("volume-expandall", "[PolyQon] volume: called expandAll()");
        } catch (Throwable ignored) {
            XLog.once("volume-none", "[PolyQon] volume: no known expand field/method — settings keys still apply");
        }
    }

    private ExpandedVolume() {
    }
}
