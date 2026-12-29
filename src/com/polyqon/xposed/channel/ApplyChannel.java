// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Module side of the {@code apply.*} wire family.
 *
 * <p><b>Wire contract (fixed).</b> {@code ConfigProvider.call(method, arg)} with
 * {@code method = "apply.<action>"} and {@code arg} a JSON object. The reply is a
 * {@link android.os.Bundle} whose {@code "json"} key carries
 * {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}. There is no
 * shell/exec action here and there never will be: every operation is a
 * framework call.
 *
 * <p><b>What this class replaces</b> (app.js, read-only source tree):
 * <ul>
 *   <li>the apply transaction: {@code recolorCmd} (app.js:3470-3550),
 *       {@code restartAndSettle} (664-748), {@code writePending}/{@code clearPending}
 *       (632-637), {@code startCrashWatch} (747);</li>
 *   <li>the preview timer: {@code previewOnPhone} (3416-3450);</li>
 *   <li>fabrication: {@code fabricate} (446-464), {@code fabricateOnly} (650-657),
 *       {@code enableStagedOverlay} (639-648);</li>
 *   <li>the tweak write/read: {@code tweaksRead} (6876-6896),
 *       {@code applyTweaksUnchecked} (7068-7173).</li>
 * </ul>
 *
 * <p><b>Why the overlay calls are reflective.</b> {@code android.content.om} is a
 * hidden API, so the class names are looked up at runtime exactly as the existing
 * module code already does in {@code RroEngine.resolve} (xposed-build/src/
 * com/polyqon/xposed/RroEngine.java:238-266). The module runs in SystemUI, which
 * holds {@code CHANGE_OVERLAY_PACKAGES} (RroEngine.java:14-16), so the calls are
 * permitted there; from any other process they are rejected and this class
 * reports the real exception instead of pretending.
 *
 * <p><b>No process is killed here.</b> A restart is <em>requested</em>: the flag
 * is recorded and the engine supervisor (root helper) performs the restart and
 * writes the intentional-restart marker {@code /data/local/tmp/
 * polyqon.intentional-restart} that {@code CrashGuard} checks
 * (CrashGuard.java:31-39, 133-139). SystemUI cannot write that file itself
 * (app.js:7154: "SystemUI cannot write /data/local/tmp").
 */
public final class ApplyChannel {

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

    private static final String TAG = "PolyQonApplyChannel";
    private static final String PREFIX = "apply.";
    private static final String STATE_STORE = "polyqon.apply";
    private static final String CONFIG_NAME = "polyqon-xposed.conf";

    private static final String K_PENDING = "pending";
    private static final String K_OUTCOME = "outcome";
    private static final String K_OUTCOME_AT = "outcome_at";
    private static final String K_LAST_APPLIED = "last_applied";
    private static final String K_PREVIEW = "preview";
    private static final String K_RESTART = "restart_requested";
    private static final String K_LOG = "log";

    private static final long DEFAULT_DEADLINE_MS = 90_000L;
    private static final int MAX_LOG = 40;

    /** SystemUI's own device-encrypted config copy; Config.PATHS[1] (Config.java:52). */
    private static final String SYSTEMUI_CONFIG =
            "/data/user_de/0/com.android.systemui/" + CONFIG_NAME;

    /** Mirrors Live.BEAT_PATHS (Live.java:43-53); newest readable file wins. */
    private static final String[] BEAT_PATHS = {
            "/data/local/tmp/polyqon-live.txt",
            "/data/user_de/0/com.android.systemui/polyqon-live.txt",
            "/data/adb/polyqon_state/polyqon-live.txt"
    };

    private static final Pattern ITEM = Pattern.compile(
            "<item\\s+target\\s*=\\s*\"([^\"]+)\"\\s+value\\s*=\\s*\"([^\"]*)\"\\s*/?>",
            Pattern.CASE_INSENSITIVE);

    private static volatile Context sContext;

    private ApplyChannel() {
    }

    // ------------------------------------------------------------------ entry

    /**
     * @param action  {@code "apply.<name>"} or just {@code "<name>"}
     * @param argJson JSON object, may be null/empty
     * @return JSON string, never null, never throws
     */
    private static String dispatchJson(String action, String argJson) {
        try {
            String name = action == null ? "" : action.trim();
            if (name.startsWith(PREFIX)) name = name.substring(PREFIX.length());
            JSONObject arg = parse(argJson);
            Context context = context();
            if ("begin".equals(name)) return begin(context, arg);
            if ("clear".equals(name)) return clear(context);
            if ("run".equals(name) || "theme".equals(name)) return theme(context, arg);
            if ("result".equals(name)) return result(context);
            if ("confirm".equals(name)) return confirm(context, arg);
            if ("rollback".equals(name)) return rollback(context);
            if ("status".equals(name)) return status(context);
            if ("fabricate".equals(name)) return fabricate(context, arg);
            if ("enable".equals(name) || "mark-enabled".equals(name)) return overlayOp(context, arg, true);
            if ("disable".equals(name)) return overlayOp(context, arg, false);
            if ("preview".equals(name)) return preview(context, arg);
            if ("tweaks".equals(name)) return tweaks(context, arg);
            if ("tweaks-read".equals(name)) return tweaksRead(context, arg);
            if ("heartbeat".equals(name)) return heartbeat();
            if ("restart-request".equals(name)) return restartRequest(context, arg);
            if ("reconcile".equals(name)) return reconcile(context);
            return err("unknown apply action: " + name);
        } catch (Throwable t) {
            Log.w(TAG, "dispatch failed", t);
            return err(String.valueOf(cause(t)));
        }
    }

    /** The process Context, however late the class is first used (SafetyWatchdog.java:484-492). */
    private static Context context() {
        Context cached = sContext;
        if (cached != null) return cached;
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object app = thread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                cached = ((Context) app).getApplicationContext();
                sContext = cached;
                return cached;
            }
        } catch (Throwable t) {
            Log.w(TAG, "no process context yet", t);
        }
        return null;
    }

    // ------------------------------------------------------------ transaction

    /**
     * {@code apply.begin} - the pending marker the old app wrote to
     * {@code /data/adb/polyqon/PENDING} (app.js:632-634). Nothing is enabled.
     * arg: {@code {"layers":["pkg:name"],"note":"..."}} (all optional).
     */
    private static String begin(Context context, JSONObject arg) throws Exception {
        if (context == null) return err("no process context");
        JSONObject pending = new JSONObject();
        pending.put("layers", arg.optJSONArray("layers") == null ? new JSONArray() : arg.optJSONArray("layers"));
        pending.put("at", System.currentTimeMillis());
        pending.put("deadline", System.currentTimeMillis() + arg.optLong("deadlineMs", DEFAULT_DEADLINE_MS));
        pending.put("final", arg.optBoolean("final", false));
        pending.put("note", arg.optString("note", ""));
        state(context).edit().putString(K_PENDING, pending.toString()).commit();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("state", "pending");
        out.put("pending", pending);
        return out.toString();
    }

    /** {@code apply.clear} - old {@code clearPending} ({@code rm -f PENDING}, app.js:635-637). */
    private static String clear(Context context) throws Exception {
        if (context == null) return err("no process context");
        state(context).edit().remove(K_PENDING).commit();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("cleared", true);
        return out.toString();
    }

    /**
     * {@code apply.run} / {@code apply.theme} - enables staged layers and records
     * the transaction. The old code restarted SystemUI and watched it from a
     * detached script (recolorCmd app.js:3496-3521, restartAndSettle 664-748);
     * the restart itself is {@code restart.*} / the engine supervisor, and the
     * settle decision comes back through {@link #result}.
     *
     * arg: {@code {"layers":["pkg:name" | {"target":"pkg","name":"n"}],
     * "final":true,"deadlineMs":90000}}
     */
    private static String theme(Context context, JSONObject arg) throws Exception {
        if (context == null) return err("no process context");
        JSONArray layers = arg.optJSONArray("layers");
        if (layers == null || layers.length() == 0) return err("layers[] required");
        JSONArray enabled = new JSONArray();
        JSONArray failed = new JSONArray();
        for (int i = 0; i < layers.length(); i++) {
            String id = identifier(layers.opt(i));
            if (id == null) {
                failed.put("bad layer at " + i);
                continue;
            }
            try {
                setEnabled(context, id, true);
                enabled.put(id);
            } catch (Throwable t) {
                failed.put(id + ": " + cause(t));
            }
        }
        if (enabled.length() == 0) return err("no layer could be enabled: " + failed);
        JSONObject pending = new JSONObject();
        pending.put("layers", enabled);
        pending.put("at", System.currentTimeMillis());
        pending.put("deadline", System.currentTimeMillis() + arg.optLong("deadlineMs", DEFAULT_DEADLINE_MS));
        pending.put("final", arg.optBoolean("final", false));
        SharedPreferences.Editor editor = state(context).edit();
        editor.putString(K_PENDING, pending.toString());
        editor.putLong(K_RESTART, System.currentTimeMillis());
        editor.commit();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("state", failed.length() == 0 ? "pending" : "partial");
        out.put("enabled", enabled);
        out.put("failed", failed);
        out.put("deadline", pending.getLong("deadline"));
        out.put("restartRequested", true);
        return out.toString();
    }

    /**
     * {@code apply.result} - old {@code restartAndSettle.poll} reading
     * {@code /data/local/tmp/polyqon-apply.result} (app.js:710). Pending and not
     * expired = pending; pending and expired = the layers are disabled again
     * (rollback), exactly the old onFail branch (app.js:671-677).
     */
    private static String result(Context context) throws Exception {
        if (context == null) return err("no process context");
        SharedPreferences sp = state(context);
        String raw = sp.getString(K_PENDING, null);
        if (raw == null) return outcome(sp);
        JSONObject pending = new JSONObject(raw);
        if (System.currentTimeMillis() < pending.optLong("deadline", 0)) {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("state", "pending");
            out.put("pending", pending);
            return out.toString();
        }
        JSONArray disabled = disableLayers(context, pending.optJSONArray("layers"));
        log(sp, "deadline passed - rolled back " + disabled);
        sp.edit().remove(K_PENDING).putString(K_OUTCOME, "rolledback")
                .putLong(K_OUTCOME_AT, System.currentTimeMillis()).commit();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("state", "rolledback");
        out.put("disabled", disabled);
        return out.toString();
    }

    /**
     * {@code apply.confirm} - the app (or the next engine start) records how the
     * transaction ended: {@code ok|partial|pending|rolledback}. A rolledback
     * confirm disables the layers it had enabled.
     */
    private static String confirm(Context context, JSONObject arg) throws Exception {
        if (context == null) return err("no process context");
        String st = arg.optString("state", "ok");
        if (!("ok".equals(st) || "partial".equals(st) || "pending".equals(st) || "rolledback".equals(st))) {
            return err("state must be ok|partial|pending|rolledback");
        }
        SharedPreferences sp = state(context);
        JSONArray disabled = new JSONArray();
        if ("rolledback".equals(st)) {
            String raw = sp.getString(K_PENDING, null);
            if (raw != null) disabled = disableLayers(context, new JSONObject(raw).optJSONArray("layers"));
        }
        sp.edit().remove(K_PENDING).putString(K_OUTCOME, st)
                .putLong(K_OUTCOME_AT, System.currentTimeMillis()).commit();
        log(sp, "confirmed " + st);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("state", st);
        out.put("disabled", disabled);
        return out.toString();
    }

    /** {@code apply.rollback} - disable whatever the pending transaction enabled, now. */
    private static String rollback(Context context) throws Exception {
        if (context == null) return err("no process context");
        SharedPreferences sp = state(context);
        JSONArray disabled = new JSONArray();
        String raw = sp.getString(K_PENDING, null);
        if (raw != null) disabled = disableLayers(context, new JSONObject(raw).optJSONArray("layers"));
        sp.edit().remove(K_PENDING).putString(K_OUTCOME, "rolledback")
                .putLong(K_OUTCOME_AT, System.currentTimeMillis()).commit();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("state", "rolledback");
        out.put("disabled", disabled);
        return out.toString();
    }

    /** {@code apply.status} - engine-side truth for the pending-changes bar. */
    private static String status(Context context) throws Exception {
        if (context == null) return err("no process context");
        SharedPreferences sp = state(context);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        String pending = sp.getString(K_PENDING, null);
        out.put("pending", pending == null ? JSONObject.NULL : new JSONObject(pending));
        out.put("outcome", sp.getString(K_OUTCOME, "none"));
        out.put("outcomeAt", sp.getLong(K_OUTCOME_AT, 0));
        out.put("lastApplied", sp.getString(K_LAST_APPLIED, ""));
        out.put("restartRequested", sp.getLong(K_RESTART, 0));
        out.put("log", new JSONArray(sp.getString(K_LOG, "[]")));
        return out.toString();
    }

    // ------------------------------------------------------------ fabrication

    /**
     * {@code apply.fabricate} - the framework equivalent of
     * {@code cmd overlay fabricate --target T --name N --file X} (app.js:446-464,
     * 650-657). The XML is the one frameworkOverlay/systemuiOverlay already
     * generate (app.js:3186-3206, 3364-3410): {@code <overlay><item target=...
     * value=.../></overlay>}.
     *
     * arg: {@code {"target":"com.android.systemui","name":"PolyQonPreview",
     * "xml":"<overlay>...","enable":true}}
     */
    private static String fabricate(Context context, JSONObject arg) {
        if (context == null) return err("no process context");
        String target = arg.optString("target", "");
        String name = arg.optString("name", "");
        String xml = arg.optString("xml", "");
        if (target.isEmpty() || name.isEmpty() || xml.isEmpty()) {
            return err("target, name and xml are required");
        }
        if (xml.indexOf("<overlay") < 0) return err("xml has no <overlay> root");
        try {
            Object om = context.getSystemService("overlay");
            if (om == null) return err("no OverlayManager service");
            if (!Overlay.resolve(context.getClassLoader())) return err("overlay API not on this build");
            Object builder = Overlay.builderCtor.newInstance(context.getPackageName(), name, target);
            int items = fill(builder, target, xml);
            if (items == 0) return err("no usable <item> entries in the xml");
            Object overlay = Overlay.build.invoke(builder);
            boolean enable = arg.optBoolean("enable", true);
            Object txBuilder = Overlay.txBuilderCtor.newInstance();
            Overlay.txRegister.invoke(txBuilder, overlay);
            Object id = Overlay.getIdentifier.invoke(overlay);
            if (enable) Overlay.txSetEnabled.invoke(txBuilder, id, true, 0);
            Overlay.commit.invoke(om, Overlay.txBuild.invoke(txBuilder));
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("identifier", String.valueOf(id));
            out.put("items", items);
            out.put("enabled", enable);
            return out.toString();
        } catch (Throwable t) {
            return err("fabricate failed: " + cause(t));
        }
    }

    /**
     * {@code apply.enable|disable|mark-enabled} - old
     * {@code cmd overlay enable --user 0 ...} (app.js:642), {@code disableOverlay}
     * (app.js:247) and {@code echo 1 > .../enabled} (app.js:3527).
     *
     * arg: {@code {"identifier":"pkg:name"}} or {@code {"owner":"pkg","name":"n"}}.
     */
    private static String overlayOp(Context context, JSONObject arg, boolean enable) {
        if (context == null) return err("no process context");
        String id = identifier(arg);
        if (id == null) return err("identifier (pkg:name) required");
        try {
            setEnabled(context, id, enable);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("identifier", id);
            out.put("enabled", enable);
            return out.toString();
        } catch (Throwable t) {
            return err("overlay " + (enable ? "enable" : "disable") + " failed: " + cause(t));
        }
    }

    /**
     * {@code apply.preview} - old previewOnPhone (app.js:3416-3450): fabricate,
     * enable, and put it back on a timer. The timer is an in-process Handler
     * instead of the detached {@code nohup sh polyqon-preview.sh} script; a
     * preview that outlives the process is disabled by {@link #reconcile}.
     *
     * arg: {@code {"target":"com.android.systemui","name":"PolyQonPreview",
     * "xml":"<overlay>...","seconds":10}}
     */
    private static String preview(Context context, JSONObject arg) throws Exception {
        if (context == null) return err("no process context");
        JSONObject fabArg = new JSONObject();
        fabArg.put("target", arg.optString("target", "com.android.systemui"));
        fabArg.put("name", arg.optString("name", "PolyQonPreview"));
        fabArg.put("xml", arg.optString("xml", ""));
        JSONObject fab = new JSONObject(fabricate(context, fabArg));
        if (!fab.optBoolean("ok")) return fab.toString();
        final String id = fab.optString("identifier");
        int seconds = Math.max(3, Math.min(60, arg.optInt("seconds", 10)));
        final Context app = context;
        SharedPreferences sp = state(context);
        sp.edit().putString(K_PREVIEW, new JSONObject()
                .put("identifier", id)
                .put("until", System.currentTimeMillis() + seconds * 1000L)
                .toString()).commit();
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    setEnabled(app, id, false);
                } catch (Throwable t) {
                    Log.w(TAG, "preview revert failed for " + id, t);
                }
                try {
                    SharedPreferences sp = state(app);
                    JSONObject cur = new JSONObject(sp.getString(K_PREVIEW, "{}"));
                    if (id.equals(cur.optString("identifier"))) sp.edit().remove(K_PREVIEW).commit();
                } catch (Throwable ignored) {
                }
            }
        }, seconds * 1000L);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("identifier", id);
        out.put("seconds", seconds);
        out.put("revertsAt", System.currentTimeMillis() + seconds * 1000L);
        return out.toString();
    }

    // ----------------------------------------------------------------- tweaks

    /**
     * {@code apply.tweaks} - old applyTweaksUnchecked write half (app.js:7099-7172):
     * merge into the config, write it atomically, write the four settings keys.
     * The module's live watcher re-applies without a restart (app.js:7093-7096),
     * so no restart is requested here.
     *
     * arg: {@code {"values":{"clock_color":"#fff"},"settings":{"secure:qs_tile_column":"5"}}}
     */
    private static String tweaks(Context context, JSONObject arg) throws Exception {
        if (context == null) return err("no process context");
        JSONObject values = arg.optJSONObject("values");
        JSONObject settings = arg.optJSONObject("settings");
        if (values == null && settings == null) return err("values and/or settings required");

        JSONObject out = new JSONObject();
        out.put("ok", true);
        int written = 0;
        String configPath = "";
        boolean live = false;
        if (values != null && values.length() > 0) {
            File config = configFile(context);
            configPath = config.getAbsolutePath();
            live = "com.android.systemui".equals(context.getPackageName());
            Map<String, String> merged = readConfig(config);
            Iterator<String> keys = values.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String value = values.optString(key, "");
                if (!key.matches("[A-Za-z0-9_]+")) continue;
                merged.put(key, value);
                written++;
            }
            writeConfig(config, merged);
            // Best effort: the framework remote store, when this process has it.
            Iterator<String> again = values.keys();
            while (again.hasNext()) {
                String key = again.next();
                putRemote(key, values.optString(key, ""));
            }
            state(context).edit().putString(K_LAST_APPLIED, values.toString()).commit();
        }
        out.put("written", written);
        out.put("config", configPath);
        out.put("configLive", live);
        if (settings != null) {
            JSONArray results = new JSONArray();
            Iterator<String> keys = settings.keys();
            while (keys.hasNext()) {
                String compound = keys.next();           // "secure:key" | "system:key" | "global:key"
                String value = settings.optString(compound, "");
                int colon = compound.indexOf(':');
                if (colon <= 0) {
                    results.put(compound + ": bad key (ns:key)");
                    continue;
                }
                String ns = compound.substring(0, colon);
                String key = compound.substring(colon + 1);
                try {
                    putSetting(context, ns, key, value);
                    results.put(compound + "=" + value);
                } catch (Throwable t) {
                    results.put(compound + ": " + cause(t));
                }
            }
            out.put("settings", results);
        }
        return out.toString();
    }

    /**
     * {@code apply.tweaks-read} - old tweaksRead (app.js:6876-6896): the module
     * config plus the battery-percent setting. Reads SystemUI's own config copy
     * (Config.PATHS[1], Config.java:52) so no root is involved.
     *
     * arg: {@code {"keys":["clock_color"]}} (optional; all when absent).
     */
    private static String tweaksRead(Context context, JSONObject arg) throws Exception {
        if (context == null) return err("no process context");
        File config = configFile(context);
        Map<String, String> all = readConfig(config);
        JSONObject values = new JSONObject();
        JSONArray only = arg.optJSONArray("keys");
        if (only == null) {
            for (Map.Entry<String, String> e : all.entrySet()) values.put(e.getKey(), e.getValue());
        } else {
            for (int i = 0; i < only.length(); i++) {
                String key = only.optString(i, "");
                if (all.containsKey(key)) values.put(key, all.get(key));
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("values", values);
        out.put("source", config.getAbsolutePath());
        try {
            int percent = Settings.System.getInt(context.getContentResolver(),
                    "status_bar_show_battery_percent", -1);
            out.put("batteryPercent", percent);
        } catch (Throwable t) {
            out.put("batteryPercent", JSONObject.NULL);
        }
        return out.toString();
    }

    /**
     * {@code apply.heartbeat} - old heartbeat read (app.js:7156): newest of the
     * three paths Live.BEAT_PATHS writes (Live.java:43-53).
     */
    private static String heartbeat() throws Exception {
        String newest = null;
        String source = "";
        long at = -1;
        for (String path : BEAT_PATHS) {
            try {
                File file = new File(path);
                if (!file.isFile() || !file.canRead()) continue;
                if (file.lastModified() <= at) continue;
                String line = lastLine(readText(file));
                if (line.isEmpty()) continue;
                newest = line;
                source = path;
                at = file.lastModified();
            } catch (Throwable ignored) {
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("heartbeat", newest == null ? JSONObject.NULL : newest);
        out.put("source", source);
        return out.toString();
    }

    /** {@code apply.restart-request} - see the class comment: the supervisor restarts, not us. */
    private static String restartRequest(Context context, JSONObject arg) throws Exception {
        if (context == null) return err("no process context");
        long now = System.currentTimeMillis();
        state(context).edit().putLong(K_RESTART, now).commit();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("requested", now);
        out.put("reason", arg.optString("reason", ""));
        out.put("note", "the engine supervisor performs the restart and writes the CrashGuard marker");
        return out.toString();
    }

    /** {@code apply.reconcile} - expire a preview/marker left by a dead process. */
    private static String reconcile(Context context) throws Exception {
        if (context == null) return err("no process context");
        SharedPreferences sp = state(context);
        JSONArray actions = new JSONArray();
        long now = System.currentTimeMillis();
        try {
            String raw = sp.getString(K_PREVIEW, null);
            if (raw != null) {
                JSONObject preview = new JSONObject(raw);
                if (preview.optLong("until", 0) <= now) {
                    String id = preview.optString("identifier", "");
                    if (!id.isEmpty()) {
                        try {
                            setEnabled(context, id, false);
                        } catch (Throwable t) {
                            actions.put(id + ": " + cause(t));
                        }
                    }
                    sp.edit().remove(K_PREVIEW).commit();
                    actions.put("preview expired: " + id);
                }
            }
        } catch (Throwable t) {
            actions.put("preview: " + cause(t));
        }
        String pendingRaw = sp.getString(K_PENDING, null);
        if (pendingRaw != null) {
            JSONObject pending = new JSONObject(pendingRaw);
            if (pending.optLong("deadline", 0) <= now) {
                JSONArray disabled = disableLayers(context, pending.optJSONArray("layers"));
                sp.edit().remove(K_PENDING).putString(K_OUTCOME, "rolledback")
                        .putLong(K_OUTCOME_AT, now).commit();
                actions.put("pending rolled back: " + disabled);
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("actions", actions);
        return out.toString();
    }

    // -------------------------------------------------------------- overlays

    private static void setEnabled(Context context, String identifier, boolean enabled) throws Exception {
        Object om = context.getSystemService("overlay");
        if (om == null) throw new IllegalStateException("no OverlayManager service");
        if (!Overlay.resolve(context.getClassLoader())) throw new IllegalStateException("overlay API not on this build");
        UserHandle user = Process.myUserHandle();
        Overlay.setEnabled.invoke(om, identifier, enabled, user);
    }

    private static JSONArray disableLayers(Context context, JSONArray layers) {
        JSONArray disabled = new JSONArray();
        if (layers == null) return disabled;
        for (int i = 0; i < layers.length(); i++) {
            String id = layers.optString(i, "");
            if (id.isEmpty()) continue;
            try {
                setEnabled(context, id, false);
                disabled.put(id);
            } catch (Throwable t) {
                Log.w(TAG, "rollback failed for " + id, t);
            }
        }
        return disabled;
    }

    /** {@code "pkg:name"} from a string or from {identifier} / {owner,name} / {target,name}. */
    private static String identifier(Object layer) {
        if (layer instanceof String) {
            String s = ((String) layer).trim();
            return s.indexOf(':') > 0 ? s : null;
        }
        if (layer instanceof JSONObject) {
            JSONObject o = (JSONObject) layer;
            String id = o.optString("identifier", "");
            if (id.indexOf(':') > 0) return id;
            String name = o.optString("name", o.optString("overlay", ""));
            String owner = o.optString("owner", o.optString("target", ""));
            if (!name.isEmpty() && !owner.isEmpty()) return owner + ":" + name;
        }
        return null;
    }

    /** Registers every XML item on the FabricatedOverlay.Builder. */
    private static int fill(Object builder, String target, String xml) throws Exception {
        Matcher matcher = ITEM.matcher(xml);
        int count = 0;
        while (matcher.find()) {
            String resource = matcher.group(1).trim();
            String value = matcher.group(2).trim();
            if (resource.indexOf(':') < 0) resource = target + ":" + resource;
            int slash = resource.indexOf('/');
            int colon = resource.indexOf(':');
            if (slash < 0 || colon < 0 || slash < colon) {
                throw new IllegalArgumentException("bad resource: " + resource);
            }
            String type = resource.substring(colon + 1, slash);
            if ("color".equals(type)) {
                Overlay.setResourceValueInt.invoke(builder, resource,
                        TypedValue.TYPE_INT_COLOR_ARGB8, (int) Long.parseLong(argb(value), 16));
            } else if ("dimen".equals(type)) {
                float dp = Float.parseFloat(number(value));
                Overlay.setResourceValueInt.invoke(builder, resource,
                        TypedValue.TYPE_DIMENSION, ((int) dp << 8) | 0x01);
            } else if ("integer".equals(type)) {
                Overlay.setResourceValueInt.invoke(builder, resource,
                        TypedValue.TYPE_INT_DEC, Integer.parseInt(number(value)));
            } else if ("bool".equals(type)) {
                int b = "true".equalsIgnoreCase(value) || "1".equals(value) ? 1 : 0;
                Overlay.setResourceValueInt.invoke(builder, resource, TypedValue.TYPE_INT_BOOLEAN, b);
            } else if ("string".equals(type)) {
                Overlay.setResourceValueString.invoke(builder, resource, TypedValue.TYPE_STRING, value);
            } else {
                throw new IllegalArgumentException("unsupported resource type: " + resource);
            }
            count++;
        }
        return count;
    }

    /** {@code "#rrggbb" | "#aarrggbb" | "0xaarrggbb"} -> eight hex digits. */
    private static String argb(String value) {
        String s = value.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        if (s.startsWith("#")) s = s.substring(1);
        if (s.length() == 6) s = "ff" + s;
        if (s.length() != 8) throw new IllegalArgumentException("bad colour: " + value);
        return s;
    }

    private static String number(String value) {
        String s = value.trim().toLowerCase();
        for (String unit : new String[]{"dip", "dp", "px", "sp"}) {
            if (s.endsWith(unit)) return s.substring(0, s.length() - unit.length()).trim();
        }
        return s;
    }

    /**
     * The hidden overlay API, resolved exactly as RroEngine.resolve does
     * (xposed-build/src/com/polyqon/xposed/RroEngine.java:238-266).
     */
    private static final class Overlay {
        static Constructor<?> builderCtor;
        static Method build;
        static Method setResourceValueInt;
        static Method setResourceValueString;
        static Constructor<?> txBuilderCtor;
        static Method txRegister;
        static Method txSetEnabled;
        static Method txBuild;
        static Method getIdentifier;
        static Method commit;
        static Method setEnabled;

        static synchronized boolean resolve(ClassLoader cl) {
            if (commit != null) return true;
            if (cl == null) cl = ApplyChannel.class.getClassLoader();
            try {
                Class<?> overlay = Class.forName("android.content.om.FabricatedOverlay", false, cl);
                Class<?> builder = Class.forName("android.content.om.FabricatedOverlay$Builder", false, cl);
                Class<?> transaction = Class.forName("android.content.om.OverlayManagerTransaction", false, cl);
                Class<?> manager = Class.forName("android.content.om.OverlayManager", false, cl);
                Class<?> txBuilder = Class.forName("android.content.om.OverlayManagerTransaction$Builder", false, cl);
                Class<?> identifier = Class.forName("android.content.om.OverlayIdentifier", false, cl);
                builderCtor = builder.getConstructor(String.class, String.class, String.class);
                build = builder.getMethod("build");
                setResourceValueInt = builder.getMethod("setResourceValue", String.class, int.class, int.class);
                setResourceValueString = builder.getMethod("setResourceValue", String.class, int.class, String.class);
                txBuilderCtor = txBuilder.getConstructor();
                txRegister = txBuilder.getMethod("registerFabricatedOverlay", overlay);
                txSetEnabled = txBuilder.getMethod("setEnabled", identifier, boolean.class, int.class);
                txBuild = txBuilder.getMethod("build");
                getIdentifier = overlay.getMethod("getIdentifier");
                commit = manager.getMethod("commit", transaction);
                setEnabled = manager.getMethod("setEnabled", String.class, boolean.class, UserHandle.class);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "overlay API unavailable", t);
                return false;
            }
        }
    }

    // ----------------------------------------------------------------- files

    private static SharedPreferences state(Context context) {
        return context.getSharedPreferences(STATE_STORE, Context.MODE_PRIVATE);
    }

    private static void log(SharedPreferences sp, String line) {
        try {
            JSONArray log = new JSONArray(sp.getString(K_LOG, "[]"));
            log.put(System.currentTimeMillis() + " " + line);
            while (log.length() > MAX_LOG) log.remove(0);
            sp.edit().putString(K_LOG, log.toString()).commit();
        } catch (Throwable ignored) {
        }
    }

    /** SystemUI's own device-encrypted copy when it is the caller, else our files dir. */
    private static File configFile(Context context) {
        if ("com.android.systemui".equals(context.getPackageName())) {
            return new File(SYSTEMUI_CONFIG);
        }
        return new File(context.getFilesDir(), CONFIG_NAME);
    }

    private static Map<String, String> readConfig(File file) {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            if (!file.isFile()) return map;
            for (String line : readText(file).split("\n")) {
                int eq = line.indexOf('=');
                if (eq > 0) map.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        } catch (Throwable t) {
            Log.w(TAG, "read " + file, t);
        }
        return map;
    }

    private static void writeConfig(File file, Map<String, String> values) throws Exception {
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, String> e : values.entrySet()) {
            text.append(e.getKey()).append('=').append(e.getValue() == null ? "" : e.getValue()).append('\n');
        }
        File tmp = new File(file.getAbsolutePath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(file)) {
            // renameTo refuses across a failed replacement; write in place once.
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(text.toString().getBytes(StandardCharsets.UTF_8));
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static String readText(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String lastLine(String text) {
        String[] lines = text.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.isEmpty()) return line;
        }
        return "";
    }

    // --------------------------------------------------------------- helper

    private static void putSetting(Context context, String ns, String key, String value) {
        if ("secure".equals(ns)) {
            Settings.Secure.putString(context.getContentResolver(), key, value);
        } else if ("global".equals(ns)) {
            Settings.Global.putString(context.getContentResolver(), key, value);
        } else if ("system".equals(ns)) {
            Settings.System.putString(context.getContentResolver(), key, value);
        } else {
            throw new IllegalArgumentException("namespace must be secure|system|global: " + ns);
        }
    }

    /** Best effort remote-store write: Prefs.put exists only in the module runtime. */
    private static void putRemote(String key, String value) {
        try {
            Class<?> prefs = Class.forName("com.polyqon.xposed.Prefs");
            Method put = prefs.getMethod("put", String.class, String.class);
            put.invoke(null, key, value);
        } catch (Throwable ignored) {
        }
    }

    private static String outcome(SharedPreferences sp) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("state", sp.getString(K_OUTCOME, "none"));
        out.put("outcomeAt", sp.getLong(K_OUTCOME_AT, 0));
        return out.toString();
    }

    private static JSONObject parse(String json) {
        if (json == null || json.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(json);
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    private static Throwable cause(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return cause;
    }

    private static String err(String message) {
        try {
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("error", message == null ? "" : message);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"internal\"}";
        }
    }
}
