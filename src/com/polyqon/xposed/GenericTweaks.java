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
 * Settings-based tweaks that do not need a UI hook: network traffic indicator,
 * heads-up toggle, heads-up timeout and screen timeout.
 *
 * <p>These are the only tweaks that talk to the Settings provider directly, and
 * they are also the only ones that can run before SystemUI has a Context. Two
 * things follow, and both used to be broken:
 * <ol>
 *   <li>The Context arrives after {@code handleLoadPackage}, so the hook waits
 *       for {@code Application.onCreate} / {@code Instrumentation
 *       .callApplicationOnCreate} and keeps it.</li>
 *   <li>Values change while the phone is running, so the writes are registered
 *       with {@link Live}: flipping one of these switches applies immediately,
 *       the same as every other PolyQon setting, with no reboot and no SystemUI
 *       restart. Applying only at boot is what made "network speed indicator"
 * look broken on a retail Fold 6.</li>
 * </ol>
 *
 * <p>Every write is idempotent (the current value is compared first), so the
 * watcher firing on an unrelated change does not rewrite anything.
 */
public final class GenericTweaks {

    private static final String CLS_HEADS_UP = "com.android.systemui.statusbar.policy.HeadsUpManager";

    private static volatile Context context;
    private static boolean timeoutHookInstalled;

    public static String hook(ClassLoader classLoader, Context ctx) {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            context = app != null ? app : ctx;
        }

        // Heads-up timeout is a field override on the manager instance, so the
        // constructor hook is installed once and reads the key when it fires.
        headsUpTimeout(classLoader);

        // Every later config write re-runs the four writers on the main thread.
        Live.onConfig("generic", new Runnable() {
            @Override
            public void run() {
                applyAll(context());
            }
        });

        Context now = context();
        if (now == null) return "no Context yet — deferred to the next config write";
        String applied = applyAll(now);
        return null;
    }

    /** The Context, however late it has to be found. */
    private static Context context() {
        Context c = context;
        if (c != null) return c;
        try {
            // ActivityThread is hidden from the public SDK: reflection, not an
            // import (the build jar has no android.app.ActivityThread).
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object app = thread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                context = (Context) app;
                return context;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Runs every configured writer; returns a short summary for the log. */
    private static String applyAll(Context ctx) {
        if (ctx == null) return "";
        StringBuilder applied = new StringBuilder();
        record(applied, networkTraffic(ctx), "network_traffic");
        record(applied, headsUpToggle(ctx), "heads_up");
        record(applied, screenTimeout(ctx), "screen_timeout");
        if (applied.length() > 0) {
            XLog.once("generic:applied", "[PolyQon] generic: applied " + applied);
        }
        return applied.toString();
    }

    private static boolean record(StringBuilder applied, boolean ok, String name) {
        if (ok) {
            if (applied.length() > 0) applied.append(',');
            applied.append(name);
        }
        return ok;
    }

    private static boolean networkTraffic(Context ctx) {
        try {
            String value = Config.get("network_traffic", "");
            if (value.isEmpty()) return false;

            int wanted = ("on".equalsIgnoreCase(value) || "true".equalsIgnoreCase(value) || "1".equals(value)) ? 1 : 0;
            int current = Settings.Secure.getInt(ctx.getContentResolver(), "network_traffic_state", -1);
            if (current == wanted) return false;
            boolean ok = Settings.Secure.putInt(ctx.getContentResolver(), "network_traffic_state", wanted);
            XLog.once("generic:traffic", "[PolyQon] generic: network_traffic_state " + current + " -> " + wanted + " (write " + ok + ")");
            return ok;
        } catch (Throwable t) {
            XLog.error("generic:traffic", "network traffic tweak failed", t);
            return false;
        }
    }

    private static boolean headsUpToggle(Context ctx) {
        try {
            String value = Config.get("hud_enabled", "");
            if (value.isEmpty()) return false;

            int wanted = ("false".equalsIgnoreCase(value) || "off".equalsIgnoreCase(value) || "0".equals(value)) ? 0 : 1;
            int current = Settings.Global.getInt(ctx.getContentResolver(), "heads_up_notifications_enabled", wanted);
            if (current == wanted) return false;
            boolean ok = Settings.Global.putInt(ctx.getContentResolver(), "heads_up_notifications_enabled", wanted);
            XLog.once("generic:hud", "[PolyQon] generic: heads_up_notifications_enabled " + current + " -> " + wanted + " (write " + ok + ")");
            return ok;
        } catch (Throwable t) {
            XLog.error("generic:hud", "heads-up toggle failed", t);
            return false;
        }
    }

    private static void headsUpTimeout(ClassLoader classLoader) {
        if (timeoutHookInstalled) return;
        timeoutHookInstalled = true;
        try {
            Class<?> manager = Compat.findClass(classLoader, CLS_HEADS_UP);
            if (manager == null) {
                XLog.once("generic:hud-timeout", "[PolyQon] generic: HeadsUpManager not found — timeout override skipped");
                return;
            }
            Compat.attached(Xp.hookAllConstructors(manager, new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        int timeout = Config.getInt("hud_timeout_ms", 0);
                        if (timeout <= 0) return;
                        String[] fields = {"mMinimumDisplayTime", "mAutoDismissNotificationDecay", "mSnoozeLengthMs", "mTouchAcceptanceDelay"};
                        boolean set = false;
                        for (String field : fields) {
                            try {
                                Helpers.setIntField(param.thisObject, field, timeout);
                                set = true;
                            } catch (Throwable ignored) {
                            }
                        }
                        if (set) {
                            XLog.once("generic:hud-timeout-ok", "[PolyQon] generic: heads-up timeout -> " + timeout + " ms");
                        }
                    } catch (Throwable t) {
                        XLog.error("generic:hud-timeout-err", "heads-up timeout err", t);
                    }
                }
            }));
        } catch (Throwable t) {
            XLog.error("generic:hud-timeout", "heads-up timeout install failed", t);
        }
    }

    private static boolean screenTimeout(Context ctx) {
        try {
            int timeout = Config.getInt("screen_timeout_ms", 0);
            if (timeout <= 0) return false;
            timeout = Math.max(5000, Math.min(1800000, timeout));

            int current = Settings.System.getInt(ctx.getContentResolver(), "screen_off_timeout", timeout);
            if (current == timeout) return false;
            boolean ok = Settings.System.putInt(ctx.getContentResolver(), "screen_off_timeout", timeout);
            XLog.once("generic:screen", "[PolyQon] generic: screen_off_timeout " + current + " -> " + timeout + " ms (write " + ok + ")");
            return ok;
        } catch (Throwable t) {
            XLog.error("generic:screen", "screen timeout tweak failed", t);
            return false;
        }
    }

    private GenericTweaks() {
    }
}
