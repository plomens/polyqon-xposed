// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
package com.polyqon.xposed;

import android.graphics.Color;

import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.Xp;

/**
 * Stops Samsung's live blur from painting over a PolyQon gradient.
 *
 * <p>One UI 7-9 attach {@code android.view.SemBlurInfo} to the QS panel, notification cards
 * and the volume panel. Its background colour is opaque by default, so a gradient underneath
 * is invisible. When any gradient is configured this hook makes that filter transparent,
 * leaving the native blur (and therefore the wallpaper) showing through the ramp.
 */
final class SemBlur {

    private static final String TAG = "sem_blur";
    private static final String CLS = "android.view.SemBlurInfo$Builder";

    static String hook(ClassLoader classLoader) {
        final Class<?> builder = Compat.findClass(classLoader, CLS);
        if (builder == null) return Compat.missingClasses(CLS);
        boolean attached = Compat.attached(Xp.hookAllMethods(builder, "setBackgroundColor",
                new MethodHook() {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            if (!GradientUtil.anyActive()) return;
                            if (param.args == null || param.args.length < 1) return;
                            param.args[0] = Color.TRANSPARENT;
                        } catch (Throwable t) {
                            XLog.error(TAG, "setBackgroundColor", t);
                        }
                    }
                }));
        if (attached) {
            XLog.once(TAG + ":on", "[PolyQon] blur background cleared for gradients");
            return null;                       // null = installed (MainHook convention)
        }
        return "no setBackgroundColor on this build";
    }

    private SemBlur() {
    }
}
