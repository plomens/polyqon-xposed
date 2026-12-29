// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * Volume step count — Sound Assistant's step count, without the app.
 *
 * <p>Android keeps the number of volume steps in AudioService (a resource
 * array, {@code config_volume_steps}): there is no setting to change it at
 * runtime, so the two calls that expose the maximum are hooked and asked for
 * the configured number instead. Key: {@code volume_steps} (0 = leave alone;
 * useful values 5…50).
 *
 * <p>Both the per-stream and the per-attributes entry points are covered,
 * because One UI routes some panels through each. Everything is optional: a
 * build without the class, or without either method, is reported as skipped.
 */
public final class VolumeSteps {

    private static final String TAG = "volume_steps";
    private static final String KEY = "volume_steps";
    private static final String CLS_AUDIO = "com.android.server.audio.AudioService";

    public static String hook(final ClassLoader classLoader) {
        Class<?> audioService;
        try {
            audioService = Compat.findClass(classLoader, CLS_AUDIO);
        } catch (Throwable t) {
            return "AudioService lookup failed";
        }
        if (audioService == null) return Compat.missingClasses(CLS_AUDIO);

        final int steps = Config.getInt(KEY, 0);
        if (steps <= 0) return "disabled (volume_steps unset)";

        boolean attached = false;
        /* Returning the same number for every stream keeps the slider and the
           index in step; a per-stream override would let media and ring drift. */
        for (String method : new String[]{"getStreamMaxVolume", "getMaxVolumeIndexForAttributes"}) {
            try {
                if (!Compat.declares(audioService, method)) continue;
                attached |= Compat.attached(Xp.hookAllMethods(audioService, method,
                        new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                            @Override
                            protected void beforeHookedMethod(HookParam param) {
                                try {
                                    int want = Config.getInt(KEY, steps);
                                    if (want <= 0) return;
                                    param.setResult(want);
                                    XLog.once(TAG + ":set", "[PolyQon] volume steps: " + want);
                                } catch (Throwable t) {
                                    XLog.error(TAG, "volume steps err", t);
                                }
                            }
                        }));
            } catch (Throwable t) {
                XLog.error(TAG, "hook " + method + " failed", t);
            }
        }

        if (!attached) return "AudioService found but no volume method to hook";
        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                XLog.info("[PolyQon] volume steps: " + Config.getInt(KEY, 0));
            }
        });
        return null;
    }

    private VolumeSteps() {
    }
}
