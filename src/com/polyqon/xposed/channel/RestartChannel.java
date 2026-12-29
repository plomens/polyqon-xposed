// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.

package com.polyqon.xposed.channel;

import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Module side of the {@code restart} and {@code wallpaper} channel families.
 *
 * <p>Runs inside the SystemUI process. The caller is
 * {@code ConfigProvider.call(method, argJson)}; {@link #dispatch(String, String)}
 * returns the JSON string the provider puts in the Bundle's {@code json} key:
 * {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}.
 *
 * <p>No shell, no {@code Runtime.exec}, no {@code ProcessBuilder}: a restart is
 * the SystemUI process ending itself the same way the old shell command did, and the
 * wallpaper palette comes from {@link WallpaperManager}.
 */
public final class RestartChannel {

    /**
     * The one entry point the shared registrar calls: the family reply wrapped
     * in a Bundle under {@code "json"} (PROTOCOL.md section 4.2).
     */
    public static Bundle dispatch(String method, String argJson) {
        String json;
        try {
            json = dispatchJson(method, argJson);
        } catch (Throwable t) {
            try {
                json = new JSONObject().put("ok", false).put("error", "internal: " + t).toString();
            } catch (Throwable ignored) {
                json = "{\"ok\":false,\"error\":\"internal\"}";
            }
        }
        if (json == null) json = "{\"ok\":false,\"error\":\"no reply\"}";
        Bundle out = new Bundle();
        out.putString("json", json);
        return out;
    }

    /** Family prefixes routed to this class. */
    public static final String FAMILY_RESTART = "restart";
    public static final String FAMILY_WALLPAPER = "wallpaper";

    /** Crash guard marker the old app touched before killing SystemUI. */
    private static final String MARKER = "/data/local/tmp/polyqon.intentional-restart";
    /** Crash guard start counter (SystemUI's own device-encrypted dir). */
    private static final String GUARD_STATE = "/data/user_de/0/com.android.systemui/polyqon-hooks.state";

    private static final int DEFAULT_DELAY_MS = 1500;
    private static final int MIN_DELAY_MS = 500;
    private static final int MAX_DELAY_MS = 15000;

    /** One scheduled restart per process: a second request must not double-kill. */
    private static final AtomicBoolean ARMED = new AtomicBoolean(false);

    private RestartChannel() {
    }

    /**
     * @param action  the part after the family, e.g. {@code systemui},
     *                {@code reload}, {@code colors}; a full
     *                {@code restart.systemui} is accepted too.
     * @param argJson JSON object string, may be null or empty.
     * @return JSON string, never null and never a thrown exception.
     */
    private static String dispatchJson(String action, String argJson) {
        try {
            JSONObject args = parseArgs(argJson);
            String a = normalize(action);
            if ("colors".equals(a) || "palette".equals(a) || "wallpaper".equals(a)) {
                return wallpaperColors(args);
            }
            if ("reload".equals(a)) {
                return restart(args, "reload");
            }
            if ("systemui".equals(a) || "restart".equals(a) || a.isEmpty()) {
                return restart(args, "systemui");
            }
            return error("unknown restart/wallpaper action: " + action);
        } catch (Throwable t) {
            return error(describe(t));
        }
    }

    // ---- restart -----------------------------------------------------------

    private static String restart(JSONObject args, String op) {
        if (!ARMED.compareAndSet(false, true)) {
            JSONObject busy = ok();
            put(busy, "op", op);
            put(busy, "scheduled", false);
            put(busy, "reason", "a SystemUI restart is already scheduled");
            return busy.toString();
        }

        int delay = args.optInt("delayMs", DEFAULT_DELAY_MS);
        delay = Math.max(MIN_DELAY_MS, Math.min(MAX_DELAY_MS, delay));

        // The crash guard allows a start without counting it when this marker is
        // fresh (CrashGuard.java:10-11, 110-114). /data/local/tmp is shell-owned,
        // so arming is best effort; if it cannot be armed the start counter is
        // reset instead so three intentional restarts cannot put the hooks in
        // safe mode.
        boolean marker = armMarker();
        boolean guardReset = false;
        if (!marker) guardReset = resetGuardState();

        final int pid = Process.myPid();
        final int wait = delay;
        Thread killer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ignored) {
                    // fall through and restart now
                }
                Process.killProcess(pid);
            }
        }, "polyqon-restart");
        killer.setDaemon(true);
        killer.start();

        JSONObject r = ok();
        put(r, "op", op);
        put(r, "scheduled", true);
        put(r, "pid", pid);
        put(r, "delayMs", delay);
        put(r, "marker", marker ? "armed" : "unavailable");
        put(r, "guardState", guardReset ? "reset" : "kept");
        return r.toString();
    }

    private static boolean armMarker() {
        try {
            File f = new File(MARKER);
            if (!f.exists()) {
                if (!f.createNewFile()) return false;
            }
            return f.setLastModified(System.currentTimeMillis());
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean resetGuardState() {
        try {
            File f = new File(GUARD_STATE);
            return f.exists() && f.delete();
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- wallpaper ---------------------------------------------------------

    private static String wallpaperColors(JSONObject args) {
        Context ctx = appContext();
        if (ctx == null) return error("no application context in this process");

        String which = args.optString("which", "both");
        int[] flags;
        if ("system".equals(which)) {
            flags = new int[]{WallpaperManager.FLAG_SYSTEM};
        } else if ("lock".equals(which)) {
            flags = new int[]{WallpaperManager.FLAG_LOCK};
        } else {
            flags = new int[]{WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK};
        }

        WallpaperManager wm = WallpaperManager.getInstance(ctx);
        List<String> colors = new ArrayList<String>();
        JSONArray detail = new JSONArray();
        for (int flag : flags) {
            try {
                WallpaperColors wc = wm.getWallpaperColors(flag);
                if (wc == null) continue;
                JSONObject d = new JSONObject();
                put(d, "which", flag == WallpaperManager.FLAG_LOCK ? "lock" : "system");
                addColor(colors, d, "primary", wc.getPrimaryColor());
                addColor(colors, d, "secondary", wc.getSecondaryColor());
                addColor(colors, d, "tertiary", wc.getTertiaryColor());
                detail.put(d);
            } catch (Throwable ignored) {
                // One wallpaper (e.g. the lock screen) may be absent or denied;
                // the other still answers.
            }
        }
        if (colors.isEmpty()) {
            return error("no wallpaper colours available from WallpaperManager");
        }

        JSONObject r = ok();
        put(r, "op", "colors");
        put(r, "source", "WallpaperManager");
        try {
            r.put("colors", new JSONArray(colors));
            r.put("detail", detail);
            r.put("count", colors.size());
        } catch (Throwable t) {
            return error(describe(t));
        }
        return r.toString();
    }

    private static void addColor(List<String> out, JSONObject detail, String key, Color c) {
        if (c == null) return;
        String hex = String.format(Locale.US, "#%06x", c.toArgb() & 0xFFFFFF);
        put(detail, key, hex);
        if (!out.contains(hex)) out.add(hex);
    }

    // ---- helpers -----------------------------------------------------------

    private static Context appContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThread.getMethod("currentApplication");
            Object app = currentApplication.invoke(null);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject parseArgs(String argJson) throws Exception {
        if (argJson == null || argJson.trim().isEmpty()) return new JSONObject();
        JSONObject o = new JSONObject(argJson);
        // Protocol v1 wraps the fields in {"args":{...}}; a flat object is
        // accepted too, which is the family brief's wire contract.
        JSONObject inner = o.optJSONObject("args");
        return inner != null ? inner : o;
    }

    private static String normalize(String action) {
        String a = action == null ? "" : action.trim();
        int dot = a.lastIndexOf('.');
        if (dot >= 0) a = a.substring(dot + 1);
        return a;
    }

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        return o;
    }

    private static String error(String message) {
        JSONObject o = new JSONObject();
        put(o, "ok", false);
        put(o, "error", message == null ? "unknown error" : message);
        return o.toString();
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
            // org.json refuses a few value types; a missing field is not fatal.
        }
    }

    private static String describe(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }
}
