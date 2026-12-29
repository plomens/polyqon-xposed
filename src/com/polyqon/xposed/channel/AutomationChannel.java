// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Module side of the "automation" family: app-side automation, the Nice Catch
 * viewer, per-app colours and the notification history.
 *
 * <p>Wire contract: {@code ConfigProvider.call("automation.<action>", argJson)}
 * returns a Bundle whose {@code json} key is {@code {"ok":true,...}} or
 * {@code {"ok":false,"error":"..."}}. This class produces that JSON string;
 * {@link #dispatch(String, String)} never throws and never runs a shell.
 *
 * <p>Data files are the ones the module already owns:
 * {@code /data/user_de/0/com.android.systemui/polyqon-notif.jsonl}
 * ({@code NotifHistory.java}) and ...{@code polyqon-catch.jsonl}
 * ({@code app.js:6365}).
 *
 * <p><b>Process matters.</b> These actions are executed by whichever process
 * serves the provider. Reads of SystemUI's own files and writes to system
 * settings only succeed when dispatch runs inside SystemUI (or its root
 * helper); a failure is returned verbatim instead of being hidden.
 */
public final class AutomationChannel {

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

    /** Every method of this family starts with this prefix. */
    public static final String PREFIX = "automation.";

    private static final String TAG = "PolyQonAutomation";

    /** Written by NotifHistory.java:36 in the SystemUI process. */
    private static final String NOTIF_FILE = "/data/user_de/0/com.android.systemui/polyqon-notif.jsonl";
    /** Read by app.js:6365 (Nice Catch). */
    private static final String CATCH_FILE = "/data/user_de/0/com.android.systemui/polyqon-catch.jsonl";

    /** The token list the app probes, mirrored from app.js:3630-3637. */
    private static final String[] DEFAULT_TOKENS = {
            "color/m3_sys_color_light_primary", "color/m3_sys_color_light_secondary",
            "color/m3_sys_color_light_tertiary", "color/m3_sys_color_light_primary_container",
            "color/m3_sys_color_dark_primary", "color/m3_sys_color_dark_secondary",
            "color/m3_sys_color_dark_tertiary", "color/m3_sys_color_dark_primary_container",
            "color/system_accent1_500", "color/system_accent1_200", "color/system_accent1_100",
            "color/system_accent2_500", "color/system_accent3_500", "color/system_neutral1_500"
    };

    /** Owner of the fabricated overlays this channel creates. */
    private static final String OVERLAY_OWNER = "com.polyqon.xposed";

    private static final Object LOCK = new Object();
    private static final ArrayDeque<String> EVENTS = new ArrayDeque<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile Context appContext;
    private static volatile Handler handler;
    private static volatile Runnable tick;
    private static volatile boolean watching;
    private static volatile long startedAt;
    private static volatile String lastForeground = "";
    private static volatile String foregroundSource = "";
    private static volatile String foregroundError = "";
    private static volatile String lastEvent = "";
    private static volatile int refreshHz;
    private static volatile int volLevel = -1;
    private static volatile List<String> refreshPkgs = new ArrayList<>();
    private static volatile List<String> volPkgs = new ArrayList<>();

    private AutomationChannel() {
    }

    /**
     * The registrar hands over the process context once. Optional: when it is
     * not called, {@link #dispatch} resolves the Application through
     * {@code ActivityThread.currentApplication()} (the same route MainHook uses).
     */
    public static void attach(Context context) {
        appContext = context == null ? null : context.getApplicationContext();
    }

    /**
     * Entry point. {@code action} is the full method name ("automation.watch",
     * or the bare "watch") and {@code argJson} is the JSON argument or null.
     * Returns the wire JSON; never throws.
     */
    private static String dispatchJson(String action, String argJson) {
        try {
            JSONObject arg = argJson == null || argJson.trim().isEmpty()
                    ? new JSONObject() : new JSONObject(argJson);
            String name = action == null ? "" : action;
            if (name.startsWith(PREFIX)) name = name.substring(PREFIX.length());
            switch (name) {
                case "watch":
                case "start":
                    return watch(arg);
                case "stop":
                    return stop();
                case "status":
                    return status();
                case "notif-history":
                    return notifHistory(arg);
                case "notif-clear":
                    return notifClear();
                case "catch":
                    return catchRead(arg);
                case "catch-clear":
                    return catchClear();
                case "app-tokens":
                    return appTokens(arg);
                case "app-apply":
                    return appApply(arg, false);
                case "app-preview":
                    return appApply(arg, true);
                case "app-remove":
                    return appRemove(arg);
                default:
                    return error("unknown automation action: " + action);
            }
        } catch (Throwable t) {
            return error(describe(t));
        }
    }

    // ------------------------------------------------------------------ reply

    private static JSONObject put(JSONObject object, String key, Object value) {
        try {
            object.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException("json key " + key, e);
        }
        return object;
    }

    private static String ok(JSONObject body) {
        JSONObject out = body == null ? new JSONObject() : body;
        put(out, "ok", true);
        return out.toString();
    }

    private static String error(String message) {
        JSONObject out = new JSONObject();
        put(out, "ok", false);
        put(out, "error", message == null ? "unknown error" : message);
        return out.toString();
    }

    /** Unwraps reflection exceptions so the wire carries the real cause. */
    private static String describe(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause != cause.getCause()
                && (cause instanceof java.lang.reflect.InvocationTargetException
                || cause.getClass().getName().startsWith("java.lang.reflect."))) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    // ---------------------------------------------------------------- context

    private static Context context() {
        Context current = appContext;
        if (current != null) return current;
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object app = thread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                appContext = (Context) app;
                return appContext;
            }
        } catch (Throwable t) {
            Log.w(TAG, "no context: " + describe(t));
        }
        return null;
    }

    // ------------------------------------------------------- notification log

    /** Last {@code limit} non-empty lines of a file, or null when unreadable. */
    private static List<String> readTail(File file, int limit) {
        ArrayDeque<String> ring = new ArrayDeque<>();
        if (!file.isFile()) return new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                ring.addLast(line);
                while (ring.size() > limit) ring.removeFirst();
            }
        } catch (Throwable t) {
            Log.w(TAG, "read " + file + " failed: " + describe(t));
            return null;
        }
        return new ArrayList<>(ring);
    }

    private static String notifHistory(JSONObject arg) {
        int limit = clamp(arg.optInt("limit", 300), 1, 1000);
        List<String> lines = readTail(new File(NOTIF_FILE), limit);
        if (lines == null) return error("cannot read " + NOTIF_FILE);
        JSONArray entries = new JSONArray();
        int skipped = 0;
        for (String line : lines) {
            try {
                entries.put(new JSONObject(line));
            } catch (JSONException bad) {
                skipped++;
            }
        }
        JSONObject out = new JSONObject();
        put(out, "file", NOTIF_FILE);
        put(out, "count", entries.length());
        put(out, "skipped", skipped);
        put(out, "entries", entries);
        return ok(out);
    }

    private static String notifClear() {
        return truncate(new File(NOTIF_FILE));
    }

    private static String catchRead(JSONObject arg) {
        int limit = clamp(arg.optInt("limit", 40), 1, 1000);
        List<String> lines = readTail(new File(CATCH_FILE), limit);
        if (lines == null) return error("cannot read " + CATCH_FILE);
        JSONArray entries = new JSONArray();
        int skipped = 0;
        for (String line : lines) {
            if (line.trim().charAt(0) != '{') {          // app.js:6372 filters the same way
                skipped++;
                continue;
            }
            try {
                entries.put(new JSONObject(line));
            } catch (JSONException bad) {
                skipped++;
            }
        }
        JSONObject out = new JSONObject();
        put(out, "file", CATCH_FILE);
        put(out, "count", entries.length());
        put(out, "skipped", skipped);
        put(out, "entries", entries);
        return ok(out);
    }

    private static String catchClear() {
        return truncate(new File(CATCH_FILE));
    }

    private static String truncate(File file) {
        try {
            if (file.isFile()) {
                try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                    raf.setLength(0);
                }
            }
        } catch (Throwable t) {
            return error("clear " + file + " failed: " + describe(t));
        }
        JSONObject out = new JSONObject();
        put(out, "cleared", file.getAbsolutePath());
        return ok(out);
    }

    // ------------------------------------------------------------- automation

    private static String watch(JSONObject arg) {
        Context ctx = context();
        if (ctx == null) return error("no context");
        refreshPkgs = strings(arg.optJSONArray("refreshPkgs"));
        volPkgs = strings(arg.optJSONArray("volPkgs"));
        refreshHz = Math.max(0, arg.optInt("refreshHz", 0));
        volLevel = arg.has("volLevel") ? arg.optInt("volLevel", -1) : -1;
        if (!watching) start();
        return status();
    }

    private static void start() {
        startedAt = System.currentTimeMillis();
        lastForeground = "";
        watching = true;
        handler = MAIN;
        tick = new Runnable() {
            @Override
            public void run() {
                if (!watching) return;
                try {
                    Context ctx = context();
                    if (ctx != null) {
                        String pkg = foregroundPackage(ctx);
                        if (pkg != null) applyRules(ctx, pkg);
                    }
                } catch (Throwable t) {
                    event("poll failed: " + describe(t));
                }
                Handler h = handler;
                if (h != null && watching) h.postDelayed(this, 4000L);   // app.js used 4 s
            }
        };
        MAIN.post(tick);
    }

    private static String stop() {
        watching = false;
        Handler h = handler;
        Runnable r = tick;
        if (h != null && r != null) h.removeCallbacks(r);
        tick = null;
        event("stopped");
        return status();
    }

    /**
     * Foreground change pushed by a hook (the module already hooks the activity
     * task manager in Foreground.java). Optional - the poll below is the
     * fallback when nothing calls it.
     */
    public static void notifyForeground(String pkg) {
        try {
            Context ctx = context();
            if (ctx != null && pkg != null && !pkg.isEmpty()) applyRules(ctx, pkg);
        } catch (Throwable t) {
            event("foreground hook failed: " + describe(t));
        }
    }

    private static String foregroundPackage(Context ctx) {
        try {
            Object service = Class.forName("android.app.ActivityTaskManager")
                    .getMethod("getService").invoke(null);
            if (service != null) {
                for (Method m : service.getClass().getMethods()) {
                    if (!"getTasks".equals(m.getName())) continue;
                    Class<?>[] types = m.getParameterTypes();
                    Object[] args = new Object[types.length];
                    boolean firstInt = true;
                    for (int i = 0; i < types.length; i++) {
                        if (types[i] == int.class) {
                            args[i] = firstInt ? Integer.valueOf(1) : Integer.valueOf(0);
                            firstInt = false;
                        } else if (types[i] == boolean.class) {
                            args[i] = Boolean.FALSE;
                        } else {
                            args[i] = null;
                        }
                    }
                    Object result = m.invoke(service, args);
                    if (result instanceof List) {
                        String pkg = topPackage((List<?>) result);
                        if (pkg != null) {
                            foregroundSource = "ActivityTaskManager.getTasks";
                            foregroundError = "";
                            return pkg;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            foregroundError = "ActivityTaskManager: " + describe(t);
        }
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            @SuppressWarnings("deprecation")
            List<ActivityManager.RunningTaskInfo> tasks = am == null ? null : am.getRunningTasks(1);
            if (tasks != null && !tasks.isEmpty() && tasks.get(0).topActivity != null) {
                foregroundSource = "ActivityManager.getRunningTasks";
                foregroundError = "";
                return tasks.get(0).topActivity.getPackageName();
            }
        } catch (Throwable t) {
            String extra = "ActivityManager: " + describe(t);
            foregroundError = foregroundError.isEmpty() ? extra : foregroundError + "; " + extra;
        }
        return null;
    }

    private static String topPackage(List<?> tasks) {
        if (tasks.isEmpty() || tasks.get(0) == null) return null;
        Object task = tasks.get(0);
        try {
            java.lang.reflect.Field field = task.getClass().getField("topActivity");
            Object value = field.get(task);
            if (value instanceof ComponentName) return ((ComponentName) value).getPackageName();
            if (value != null) {
                Object name = value.getClass().getField("mPackage").get(value);
                if (name instanceof String) return (String) name;
            }
        } catch (Throwable t) {
            foregroundError = "topActivity: " + describe(t);
        }
        return null;
    }

    private static void applyRules(Context ctx, String pkg) {
        if (pkg.equals(lastForeground)) return;
        lastForeground = pkg;
        event("foreground " + pkg);
        int hz = refreshHz;
        if (hz > 0 && refreshPkgs.contains(pkg)) {
            try {
                boolean peak = Settings.System.putFloat(ctx.getContentResolver(), "peak_refresh_rate", hz);
                boolean min = Settings.System.putFloat(ctx.getContentResolver(), "min_refresh_rate", hz);
                event("refresh " + hz + "Hz for " + pkg + ": " + (peak && min ? "ok" : "rejected"));
            } catch (Throwable t) {
                event("refresh failed for " + pkg + ": " + describe(t));
            }
        }
        int level = volLevel;
        if (level >= 0 && volPkgs.contains(pkg)) {
            try {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) {
                    event("volume failed for " + pkg + ": no AudioManager");
                } else {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0);
                    event("volume " + level + " for " + pkg);
                }
            } catch (Throwable t) {
                event("volume failed for " + pkg + ": " + describe(t));
            }
        }
    }

    private static void event(String message) {
        String line = System.currentTimeMillis() + " " + message;
        lastEvent = message;
        synchronized (LOCK) {
            EVENTS.addLast(line);
            while (EVENTS.size() > 50) EVENTS.removeFirst();
        }
    }

    private static String status() {
        JSONObject out = new JSONObject();
        put(out, "watching", watching);
        put(out, "since", startedAt);
        put(out, "foreground", lastForeground);
        put(out, "foregroundSource", foregroundSource);
        put(out, "foregroundError", foregroundError);
        put(out, "refreshHz", refreshHz);
        put(out, "refreshPkgs", new JSONArray(refreshPkgs));
        put(out, "volLevel", volLevel);
        put(out, "volPkgs", new JSONArray(volPkgs));
        put(out, "lastEvent", lastEvent);
        JSONArray events = new JSONArray();
        synchronized (LOCK) {
            for (String line : EVENTS) events.put(line);
        }
        put(out, "events", events);
        return ok(out);
    }

    private static List<String> strings(JSONArray array) {
        List<String> out = new ArrayList<>();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "").trim();
            if (!value.isEmpty()) out.add(value);
        }
        return out;
    }

    // ----------------------------------------------------------- app colours

    private static String appTokens(JSONObject arg) {
        Context ctx = context();
        if (ctx == null) return error("no context");
        String pkg = arg.optString("pkg", "");
        if (pkg.isEmpty()) return error("pkg required");
        String[] tokens = tokenList(arg);
        try {
            Resources res = ctx.getPackageManager().getResourcesForApplication(pkg);
            JSONArray found = new JSONArray();
            JSONObject values = new JSONObject();
            for (String token : tokens) {
                TypedValue value = new TypedValue();
                try {
                    res.getValue(pkg + ":" + token, value, true);
                } catch (Resources.NotFoundException missing) {
                    continue;                          // this app does not publish that token
                }
                found.put(token);
                CharSequence text = value.coerceToString();
                put(values, token, text == null ? "" : text.toString());
            }
            JSONObject out = new JSONObject();
            put(out, "pkg", pkg);
            put(out, "tokens", found);
            put(out, "values", values);
            return ok(out);
        } catch (Throwable t) {
            return error("resources unavailable for " + pkg + ": " + describe(t));
        }
    }

    private static String appApply(JSONObject arg, boolean preview) {
        Context ctx = context();
        if (ctx == null) return error("no context");
        String pkg = arg.optString("pkg", "");
        if (pkg.isEmpty()) return error("pkg required");
        String hex = arg.optString("colour", "").trim().toLowerCase();
        if (!hex.matches("#[0-9a-f]{6}")) return error("colour must be #rrggbb");
        int argb = 0xff000000 | Integer.parseInt(hex.substring(1), 16);
        int seconds = preview ? clamp(arg.optInt("seconds", 10), 3, 60) : 0;
        String name = overlayName(preview ? "pq_prev_" : "pq_app_", pkg, preview ? 30 : 40);
        JSONArray tokens = probeTokens(ctx, pkg, tokenList(arg));
        if (tokens.length() == 0) {
            return error("no Material colour tokens found in " + pkg
                    + " - this app cannot be recoloured by overlay");
        }
        try {
            Object manager = overlayManager();
            JSONObject colours = new JSONObject();
            for (int i = 0; i < tokens.length(); i++) {
                put(colours, tokens.getString(i), argb);
            }
            fabricate(manager, pkg, name, colours);
            setEnabled(manager, OVERLAY_OWNER, name, true);
            String readBack = readToken(ctx, pkg, tokens.getString(0));
            if (preview) scheduleDisable(name, seconds);
            JSONObject out = new JSONObject();
            put(out, "pkg", pkg);
            put(out, "colour", hex);
            put(out, "overlay", OVERLAY_OWNER + ":" + name);
            put(out, "tokens", tokens);
            put(out, "readBack", readBack);
            if (preview) put(out, "seconds", seconds);
            return ok(out);
        } catch (Throwable t) {
            return error(describe(t));
        }
    }

    private static String appRemove(JSONObject arg) {
        String pkg = arg.optString("pkg", "");
        if (pkg.isEmpty()) return error("pkg required");
        String name = overlayName("pq_app_", pkg, 40);
        JSONArray disabled = new JSONArray();
        JSONArray failed = new JSONArray();
        try {
            Object manager = overlayManager();
            // The old shell overlays were owned by com.android.shell; ours are ours.
            for (String owner : new String[]{OVERLAY_OWNER, "com.android.shell"}) {
                try {
                    setEnabled(manager, owner, name, false);
                    disabled.put;
                } catch (Throwable t) {
                    failed.put);
                }
            }
        } catch (Throwable t) {
            return error(describe(t));
        }
        JSONObject out = new JSONObject();
        put(out, "pkg", pkg);
        put(out, "disabled", disabled);
        put(out, "failed", failed);
        return ok(out);
    }

    private static String[] tokenList(JSONObject arg) {
        JSONArray array = arg.optJSONArray("tokens");
        if (array == null || array.length() == 0) return DEFAULT_TOKENS.clone();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            String token = array.optString(i, "").trim();
            if (!token.isEmpty()) out.add(token);
        }
        return out.isEmpty() ? DEFAULT_TOKENS.clone() : out.toArray(new String[0]);
    }

    private static JSONArray probeTokens(Context ctx, String pkg, String[] tokens) {
        JSONArray found = new JSONArray();
        try {
            Resources res = ctx.getPackageManager().getResourcesForApplication(pkg);
            for (String token : tokens) {
                TypedValue value = new TypedValue();
                try {
                    res.getValue(pkg + ":" + token, value, true);
                    found.put(token);
                } catch (Resources.NotFoundException missing) {
                    // not published by this package
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "probe " + pkg + " failed: " + describe(t));
        }
        return found;
    }

    private static String readToken(Context ctx, String pkg, String token) {
        try {
            Resources res = ctx.getPackageManager().getResourcesForApplication(pkg);
            TypedValue value = new TypedValue();
            res.getValue(pkg + ":" + token, value, true);
            CharSequence text = value.coerceToString();
            return text == null ? "" : text.toString();
        } catch (Throwable t) {
            return "unreadable: " + describe(t);
        }
    }

    /** app.js:3645 kept pkg chars and cut the package part to 40 (preview: 30). */
    private static String overlayName(String prefix, String pkg, int max) {
        String safe = pkg.replaceAll("[^a-zA-Z0-9]", "_");
        return prefix + (safe.length() > max ? safe.substring(0, max) : safe);
    }

    // ------------------------------------------------------- overlay manager
    // IOverlayManager, OverlayManagerTransaction and FabricatedOverlay are
    // hidden APIs, so everything below is by name through reflection and the
    // module still compiles against the public SDK.

    private static Object overlayManager() throws Exception {
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        Object binder = serviceManager.getMethod("getService", String.class).invoke(null, "overlay");
        if (binder == null) throw new IllegalStateException("overlay service not found");
        Class<?> stub = Class.forName("android.content.om.IOverlayManager$Stub");
        return stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
    }

    private static void fabricate(Object manager, String target, String name,
                                  JSONObject colours) throws Exception {
        Class<?> overlayClass = Class.forName("android.content.om.FabricatedOverlay");
        Class<?> builderClass = Class.forName("android.content.om.FabricatedOverlay$Builder");
        Constructor<?> ctor = builderClass.getConstructor(String.class, String.class, String.class);
        Object builder = ctor.newInstance(OVERLAY_OWNER, name, target);

        Method setValue = null;
        for (Method m : builderClass.getMethods()) {
            if ("setResourceValue".equals(m.getName()) && m.getParameterTypes().length == 3) {
                setValue = m;
                break;
            }
        }
        if (setValue == null) {
            throw new IllegalStateException("FabricatedOverlay.Builder.setResourceValue missing");
        }
        Iterator<String> keys = colours.keys();
        while (keys.hasNext()) {
            String token = keys.next();
            // 0x1c = TYPE_INT_COLOR_ARGB8, the encoded type the shell uses
            // (OverlayManagerShellCommand: "android:color/lighter_gray 0x1c 0xffeeeeee").
            setValue.invoke(builder, target + ":" + token, 0x1c, colours.getInt(token));
        }
        Object overlay = builderClass.getMethod("build").invoke(builder);

        Class<?> transactionClass = Class.forName("android.content.om.OverlayManagerTransaction");
        Class<?> txBuilder = Class.forName("android.content.om.OverlayManagerTransaction$Builder");
        Object tx = txBuilder.getConstructor().newInstance();
        txBuilder.getMethod("registerFabricatedOverlay", overlayClass).invoke(tx, overlay);
        Object transaction = txBuilder.getMethod("build").invoke(tx);
        Class.forName("android.content.om.IOverlayManager")
                .getMethod("commit", transactionClass).invoke(manager, transaction);
    }

    private static void setEnabled(Object manager, String owner, String name, boolean enabled)
            throws Exception {
        Class<?> identifierClass = Class.forName("android.content.om.OverlayIdentifier");
        Object identifier = identifierClass.getMethod("fromString", String.class)
                .invoke(null, owner + ":" + name);
        Class<?> transactionClass = Class.forName("android.content.om.OverlayManagerTransaction");
        Class<?> txBuilder = Class.forName("android.content.om.OverlayManagerTransaction$Builder");
        Object tx = txBuilder.getConstructor().newInstance();
        txBuilder.getMethod("setEnabled", identifierClass, boolean.class, int.class)
                .invoke(tx, identifier, enabled, 0);
        Object transaction = txBuilder.getMethod("build").invoke(tx);
        Class.forName("android.content.om.IOverlayManager")
                .getMethod("commit", transactionClass).invoke(manager, transaction);
    }

    private static void scheduleDisable(final String name, int seconds) {
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    setEnabled(overlayManager(), OVERLAY_OWNER, name, false);
                    event("preview reverted: " + name);
                } catch (Throwable t) {
                    event("preview revert failed: " + describe(t));
                }
            }
        }, seconds * 1000L);
    }

    // ------------------------------------------------------------------ misc

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
