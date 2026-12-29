// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.KeyEvent;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * RegiStar — a side-key action.
 *
 * <p>One gesture only, because that is the one that can be intercepted reliably
 * from the policy layer: a **long press of the power key**. The action list is
 * deliberately small and safe (nothing destructive, nothing hidden):
 * flashlight, screenshot, Quick Settings, Camera, or off.
 *
 * <p>Keys: {@code side_key_action} = off | torch | screenshot | qs | camera.
 */
public final class RegiStar {

    private static final long LONG_PRESS_MS = 550;

    private static long downAt = 0;
    private static long lastUpAt = 0;
    private static boolean torchOn = false;
    private static boolean fired = false;

    private RegiStar() {
    }

    public static String hook(ClassLoader cl) {
        Class<?> pwm = Compat.findClass(cl, "com.android.server.policy.PhoneWindowManager");
        if (pwm == null) return Compat.missingClasses("com.android.server.policy.PhoneWindowManager");

        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void beforeHookedMethod(HookParam param) {
                try {
                    KeyEvent event = null;
                    for (Object a : param.args) {
                        if (a instanceof KeyEvent) {
                            event = (KeyEvent) a;
                            break;
                        }
                    }
                    if (event == null || event.getKeyCode() != KeyEvent.KEYCODE_POWER) return;
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        downAt = SystemClock.uptimeMillis();
                        fired = false;
                    } else if (event.getAction() == KeyEvent.ACTION_UP) {
                        long now = SystemClock.uptimeMillis();
                        long held = now - downAt;
                        String action = Config.get("side_key_action", "off").trim().toLowerCase();
                        if (!"off".equals(action) && !fired && held >= LONG_PRESS_MS) {
                            fired = true;
                            run(action, param.thisObject);
                        } else if (!fired && lastUpAt > 0 && (now - lastUpAt) <= 400) {
                            String dbl = Config.get("side_key_double_action", "off").trim().toLowerCase();
                            if (!"off".equals(dbl)) run(dbl, param.thisObject);
                            lastUpAt = 0;
                            downAt = 0;
                            return;
                        }
                        lastUpAt = now;
                        downAt = 0;
                    }
                } catch (Throwable t) {
                    XLog.error("registar", "key handling failed", t);
                }
            }
        };

        boolean ok = Compat.attached(Xp.hookAllMethods(pwm, "interceptKeyBeforeQueueing", hook));
        ok |= Compat.attached(Xp.hookAllMethods(pwm, "interceptKeyBeforeDispatching", hook));
        return ok ? null : "power key member not found";
    }

    private static void run(String action, Object pwm) {
        Context ctx = contextOf(pwm);
        if (ctx == null) return;
        try {
            switch (action) {
                case "torch":
                    toggleTorch(ctx);
                    break;
                case "camera":
                    launch(ctx, new Intent("android.media.action.STILL_IMAGE_CAMERA"));
                    break;
                case "polyqon":
                    launch(ctx, ctx.getPackageManager().getLaunchIntentForPackage("com.polyqon.app"));
                    break;
                case "settings":
                    launch(ctx, new Intent("android.settings.SETTINGS"));
                    break;
                default:
                    break;
            }
            XLog.once("registar", "[PolyQon] side-key action: " + action);
        } catch (Throwable t) {
            XLog.error("registar", "action failed: " + action, t);
        }
    }

    private static void launch(Context ctx, Intent intent) {
        if (intent == null) return;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(intent);
    }

    /** Torch through CameraManager — no app has to be running for this one. */
    private static void toggleTorch(Context ctx) {
        try {
            android.hardware.camera2.CameraManager cm =
                    (android.hardware.camera2.CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return;
            for (String id : cm.getCameraIdList()) {
                android.hardware.camera2.CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Boolean flash = cc.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = cc.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING);
                if (flash != null && flash && facing != null
                        && facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK) {
                    boolean on = !torchOn;
                    cm.setTorchMode(id, on);
                    torchOn = on;
                    return;
                }
            }
        } catch (Throwable t) {
            XLog.error("registar", "torch failed", t);
        }
    }

    private static Context contextOf(Object pwm) {
        try {
            Object ctx = Helpers.getObjectField(pwm, "mContext");
            return (ctx instanceof Context) ? (Context) ctx : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
