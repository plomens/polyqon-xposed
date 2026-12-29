// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Module side of the {@code get} and {@code state} families of the ConfigProvider
 * channel.
 *
 * <p>These two families replace every shell read the PolyQon app used to make
 * through {@code su -c}: the current tweak values ({@code cat polyqon-xposed.conf}),
 * the module presence/status probes ({@code pm list packages}, the status file),
 * the capability probe and the heartbeat read. Only framework APIs are used
 * (files, {@code Build}, the Xposed framework service); there is deliberately no
 * {@code Runtime.exec}, {@code ProcessBuilder} or {@code su} anywhere in this
 * class.
 *
 * <p><b>Wire contract.</b> The app calls
 * {@code window.PolyQonConfig.call("<method>", <argJson>)}; the shared registrar
 * routes {@code get.*} and {@code state.*} methods here and wraps the returned
 * string into the reply Bundle under key {@code "json"}. Actions and their
 * arguments:
 *
 * <pre>
 * get.keys            {"keys":["a","b"]} or {"keys":"all"} (absent = all)
 *                     -&gt; {"ok":true,"values":{...},"missing":[...],"store":"...","remote":true}
 * state.capabilities  {} -&gt; {"ok":true,"protocol":1,"families":{...},"engine":{...},
 *                             "features":[...],"caps":{...},"limits":{...}}
 * state.get           {"what":["engine","hooks","caps","heartbeat","oneui7",
 *                              "selinux","boot","overlays"]} (absent = all)
 *                     -&gt; {"ok":true,"&lt;topic&gt;":{...},...}
 * state.engine        {} -&gt; {"ok":true,"installed":true,"running":true|null,...}
 * state.hooks         {} -&gt; {"ok":true,"path":"...","hooks":{...},"summary":{...},...}
 * state.heartbeat     {} -&gt; {"ok":true,"newest":{...}|null,"sources":[...]}
 * state.oneui7        {} -&gt; {"ok":true,"on":true,"from":["config"]}
 * state.selinux       {} -&gt; {"ok":true,"enforcing":true,"state":"enforcing"}
 * state.boot          {} -&gt; {"ok":true,"installed":true|null,"readable":true,...}
 * state.overlays      {} -&gt; {"ok":true,"enabled":[{"package":...,"target":...}]}
 * </pre>
 *
 * <p><b>Status file protocol.</b> The module writes
 * {@code polyqon-xposed-status.txt} on every SystemUI start
 * ({@code StatusReport.flush}): a header ({@code written=<ISO-Z> phase=<p> pid=<n>},
 * {@code device=}, {@code android=}, {@code one_ui=}, {@code config=}),
 * a {@code hooks:} section ({@code "  <name>  INSTALLED|SKIPPED|FAILED|DISABLED  <why>"}),
 * a {@code summary=} line, a {@code notes:} section (the {@code cap: feature.*=yes|no}
 * and {@code cap: class.*=yes|no} lines) and a {@code log_tail:} section. The app
 * greps it at app.js:6617, 7003, 3324; this class parses it once into JSON.
 *
 * <p><b>Where it reads.</b> Nothing here assumes a process: the status file is
 * tried at every path the module writes, the config at every path the module
 * reads, and a read that SELinux denies is reported as {@code readable:false}
 * instead of being painted as "not running". The remote store rides the
 * framework's {@code XposedService}, which {@code ConfigProvider} already holds
 * for the module app process.
 */
public final class StateChannel {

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

    /** Family prefix for config reads ({@code get.<action>}). */
    public static final String GET_FAMILY = "get";
    /** Family prefix for state reads ({@code state.<action>}). */
    public static final String STATE_FAMILY = "state";

    /** Actions of the {@code get} family. */
    public static final Set<String> GET_ACTIONS =
            Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList("keys")));

    /** Actions of the {@code state} family (protocol 1, additive only). */
    public static final Set<String> STATE_ACTIONS =
            Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
                    "capabilities", "engine", "hooks", "heartbeat", "oneui7",
                    "selinux", "boot", "overlays", "get")));

    /** Protocol version this class implements. */
    public static final int PROTOCOL = 1;

    /** Remote preference group; same value as {@code Prefs.STORE}. */
    private static final String STORE = "polyqon";

    /** The module package; it is the process that hosts this provider. */
    private static final String MODULE_PACKAGE = "com.polyqon.xposed";

    /** Config fallback files, in the order {@code Config} reads them. */
    private static final String[] CONFIG_PATHS = {
            "/data/local/tmp/polyqon-xposed.conf",
            "/data/user_de/0/com.android.systemui/polyqon-xposed.conf",
            "/data/data/com.android.systemui/polyqon-xposed.conf"
    };

    /** Status report paths the module writes (StatusReport.TARGETS order + the app dir). */
    private static final String[] STATUS_PATHS = {
            "/data/user_de/0/com.android.systemui/polyqon-xposed-status.txt",
            "/data/data/com.android.systemui/polyqon-xposed-status.txt",
            "/data/adb/polyqon_state/polyqon-xposed-status.txt",
            "/data/local/tmp/polyqon-xposed-status.txt"
    };

    /** Heartbeat paths written by {@code Live.beat}. */
    private static final String[] BEAT_PATHS = {
            "/data/local/tmp/polyqon-live.txt",
            "/data/user_de/0/com.android.systemui/polyqon-live.txt",
            "/data/adb/polyqon_state/polyqon-live.txt"
    };

    /** Boot animation module directory. */
    private static final String BOOT_MODULE = "/data/adb/modules/polyqon_bootanim";

    /** Same 10 minute freshness window app.js uses when pidof is unavailable. */
    private static final long FRESH_MS = 10 * 60 * 1000L;

    private static final int MAX_STATUS_BYTES = 256 * 1024;
    private static final int MAX_CONFIG_BYTES = 512 * 1024;
    private static final int MAX_BEAT_BYTES = 64 * 1024;

    // Limits advertised by state.capabilities (PROTOCOL.md section 3.1).
    private static final int MAX_REQUEST_BYTES = 262144;
    private static final int MAX_RESPONSE_BYTES = 262144;
    private static final int MAX_CHUNK_BYTES = 245760;
    private static final int MAX_CHUNKS = 64;
    private static final long DEADLINE_MS = 8000L;

    /** The hook line grammar, identical to the app's preflight regex. */
    private static final Pattern HOOK_LINE =
            Pattern.compile("^\\s{2,}([a-z0-9_.]+)\\s+(INSTALLED|SKIPPED|FAILED|DISABLED)\\b(.*)$");

    /** The capability note grammar ({@code cap: feature.x=yes}, {@code cap: class.y=no}). */
    private static final Pattern CAP_LINE =
            Pattern.compile("^\\s*cap: ([A-Za-z0-9_.]+)=(yes|no|error)\\s*$");

    /** Provider context, set once by the registrar; null falls back to the app. */
    private static volatile Context context;

    /**
     * Family table injected by the registrar for {@code state.capabilities}.
     * Null until the shared router hands its own table in; this class always
     * advertises its two families itself.
     */
    private static volatile JSONObject advertisedFamilies;

    private StateChannel() {
    }

    /** Lets the provider hand in its own context; dispatch falls back to the running app. */
    public static void setContext(Context c) {
        context = c;
    }

    /** Lets the shared registrar publish the full family table for state.capabilities. */
    public static void setFamilies(JSONObject families) {
        advertisedFamilies = families;
    }

    /**
     * Executes one {@code get.*} or {@code state.*} command.
     *
     * @param action  {@code get.keys} or one of {@code state.capabilities|engine|hooks|
     *                heartbeat|oneui7|selinux|boot|overlays|get}; a bare action name is
     *                accepted too
     * @param argJson JSON object with the arguments (may be null or empty)
     * @return JSON reply, {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}
     */
    private static String dispatchJson(String action, String argJson) {
        try {
            String act = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
            JSONObject arg = parse(argJson);
            if (act.startsWith(GET_FAMILY + ".")) return get(act.substring(GET_FAMILY.length() + 1), arg);
            if (act.startsWith(STATE_FAMILY + ".")) return state(act.substring(STATE_FAMILY.length() + 1), arg);
            if (GET_ACTIONS.contains(act)) return get(act, arg);
            if (STATE_ACTIONS.contains(act)) return state(act, arg);
            return error("unknown method: " + action);
        } catch (Throwable t) {
            return error(String.valueOf(t));
        }
    }

    // ------------------------------------------------------------------ get

    /** {@code get.keys}: the current tweak values the module would read. */
    private static String get(String act, JSONObject arg) throws Exception {
        if (!"keys".equals(act)) return error("unknown get action: " + act);
        SharedPreferences remote = remotePrefs();
        String[] file = readConfigFile();
        Map<String, String> effective = effective(file == null ? null : parseConfig(file[1]),
                remote == null ? null : remote.getAll());
        if (remote == null && file == null) return error("no config store reachable");

        JSONObject values = new JSONObject();
        JSONArray missing = new JSONArray();
        Object keys = arg.opt("keys");
        if (keys == null || keys == JSONObject.NULL || "all".equals(keys)) {
            for (Map.Entry<String, String> entry : effective.entrySet()) {
                values.put(entry.getKey(), entry.getValue());
            }
        } else if (keys instanceof JSONArray) {
            JSONArray list = (JSONArray) keys;
            for (int i = 0; i < list.length(); i++) {
                String key = list.optString(i, null);
                if (key == null || key.isEmpty()) continue;
                String value = effective.get(key);
                if (value == null) missing.put(key);
                else values.put(key, value);
            }
        } else {
            return error("keys must be an array or \"all\"");
        }

        JSONObject out = ok();
        out.put("values", values);
        if (missing.length() > 0) out.put("missing", missing);
        out.put("count", values.length());
        out.put("remote", remote != null);
        out.put("store", remote != null ? "remote:" + STORE : (file == null ? "" : file[0]));
        return out.toString();
    }

    /**
     * Merges the fallback file and the remote store the way {@code Config.get}
     * reads: a non-empty file value wins, otherwise the remote value answers.
     * ({@code Config.get} treats {@code safe_mode} as file-only; here the file
     * still wins for it whenever the file has the key.)
     */
    private static Map<String, String> effective(Map<String, String> file, Map<String, ?> remote) {
        Map<String, String> out = new LinkedHashMap<>();
        if (remote != null) {
            for (Map.Entry<String, ?> entry : remote.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    out.put(entry.getKey(), String.valueOf(entry.getValue()));
                }
            }
        }
        if (file != null) {
            for (Map.Entry<String, String> entry : file.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) out.put(entry.getKey(), value);
            }
        }
        return out;
    }

    /** First readable config file as {path, text}, or null. */
    private static String[] readConfigFile() {
        for (String path : CONFIG_PATHS) {
            String text = readText(path, MAX_CONFIG_BYTES);
            if (text != null) return new String[]{path, text};
        }
        return null;
    }

    private static Map<String, String> parseConfig(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            int equals = line.indexOf('=');
            if (equals <= 0) continue;
            String key = line.substring(0, equals).trim();
            String value = line.substring(equals + 1).trim();
            String previous = out.get(key);
            // Config.get returns the first non-empty value; an empty value never shadows one.
            if (previous == null || previous.isEmpty()) out.put(key, value);
        }
        return out;
    }

    /**
     * The framework's remote preference store, through the service
     * {@code ConfigProvider} already bound in this process. The provider owns
     * that listener; this class reads the same instance instead of registering
     * a second one (registering would replace the provider's listener).
     */
    private static SharedPreferences remotePrefs() {
        try {
            Class<?> provider = Class.forName("com.polyqon.xposed.ConfigProvider");
            Field field = provider.getDeclaredField("service");
            field.setAccessible(true);
            Object service = field.get(null);
            if (service == null) return null;
            Method get = service.getClass().getMethod("getRemotePreferences", String.class);
            Object prefs = get.invoke(service, STORE);
            return prefs instanceof SharedPreferences ? (SharedPreferences) prefs : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ state

    private static String state(String act, JSONObject arg) {
        switch (act) {
            case "capabilities": return capabilities().toString();
            case "engine": return engineTopic().toString();
            case "hooks": return hooksTopic().toString();
            case "heartbeat": return heartbeatTopic().toString();
            case "oneui7": return oneui7Topic().toString();
            case "selinux": return selinuxTopic().toString();
            case "boot": return bootTopic().toString();
            case "overlays": return overlaysTopic(arg).toString();
            case "get": return stateUmbrella(arg).toString();
            default: return error("unknown state action: " + act);
        }
    }

    /** The plan's umbrella shape: {@code {"what":[...]}} answered topic by topic. */
    private static JSONObject stateUmbrella(JSONObject arg) {
        JSONObject out = ok();
        JSONArray what = arg.optJSONArray("what");
        List<String> topics = new ArrayList<>();
        if (what == null) {
            topics.addAll(STATE_ACTIONS);
            topics.remove("capabilities");
            topics.remove("get");
        } else {
            for (int i = 0; i < what.length(); i++) {
                String topic = what.optString(i, "");
                if (!topic.isEmpty()) topics.add(topic);
            }
        }
        for (String topic : topics) {
            try {
                switch (topic) {
                    case "engine": out.put(topic, engineTopic()); break;
                    case "hooks": out.put(topic, hooksTopic()); break;
                    case "caps": out.put(topic, capsOf(newestReport())); break;
                    case "heartbeat": out.put(topic, heartbeatTopic()); break;
                    case "oneui7": out.put(topic, oneui7Topic()); break;
                    case "selinux": out.put(topic, selinuxTopic()); break;
                    case "boot": out.put(topic, bootTopic()); break;
                    case "overlays": out.put(topic, overlaysTopic(new JSONObject())); break;
                    default: out.put(topic, fail("unknown topic"));
                }
            } catch (Throwable t) {
                try {
                    out.put(topic, fail(String.valueOf(t)));
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    /** {@code state.capabilities}: the handshake of PROTOCOL.md section 5. */
    private static JSONObject capabilities() {
        JSONObject out = ok();
        try {
            out.put("protocol", PROTOCOL);
            JSONObject families = new JSONObject();
            families.put(GET_FAMILY, new JSONArray(GET_ACTIONS));
            families.put(STATE_FAMILY, new JSONArray(STATE_ACTIONS));
            JSONObject injected = advertisedFamilies;
            if (injected != null) {
                for (java.util.Iterator<String> it = injected.keys(); it.hasNext(); ) {
                    String family = it.next();
                    families.put(family, injected.opt(family));
                }
            }
            out.put("families", families);

            JSONObject engine = new JSONObject();
            engine.put("available", remotePrefs() != null);
            engine.put("package", MODULE_PACKAGE);
            JSONObject info = packageInfo(MODULE_PACKAGE);
            if (info != null) engine.put("version", info.optString("versionName", ""));
            out.put("engine", engine);

            JSONObject caps = capsOf(newestReport());
            JSONArray features = new JSONArray();
            JSONObject featureFlags = caps.optJSONObject("feature");
            if (featureFlags != null) {
                for (java.util.Iterator<String> it = featureFlags.keys(); it.hasNext(); ) {
                    String name = it.next();
                    if (featureFlags.optBoolean(name, false)) features.put("feature." + name);
                }
            }
            features.put("protocol." + PROTOCOL);
            out.put("features", features);
            out.put("caps", caps.optJSONObject("feature") == null ? new JSONObject() : caps.optJSONObject("feature"));

            JSONObject limits = new JSONObject();
            limits.put("requestBytes", MAX_REQUEST_BYTES);
            limits.put("responseBytes", MAX_RESPONSE_BYTES);
            limits.put("chunkBytes", MAX_CHUNK_BYTES);
            limits.put("maxChunks", MAX_CHUNKS);
            limits.put("deadlineMs", DEADLINE_MS);
            out.put("limits", limits);
        } catch (Throwable t) {
            return fail(String.valueOf(t));
        }
        return out;
    }

    /** {@code state.engine}: is the module installed and loaded in the live SystemUI. */
    private static JSONObject engineTopic() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            JSONObject info = packageInfo(MODULE_PACKAGE);
            out.put("installed", info != null);
            if (info != null) {
                out.put("version", info.optString("versionName", ""));
                out.put("versionCode", info.optLong("versionCode", 0));
            }
            out.put("process", processName());
            out.put("pid", android.os.Process.myPid());
            out.put("device", deviceInfo());

            JSONObject framework = frameworkInfo();
            out.put("framework", framework == null ? JSONObject.NULL : framework);

            Scan scan = scanStatus();
            out.put("sources", scan.sources);
            Report newest = scan.newest;
            if (newest == null) {
                out.put("running", JSONObject.NULL);
                out.put("report", JSONObject.NULL);
                out.put("reason", "no status file readable from this process");
                return out;
            }
            boolean fresh = newest.writtenAt > 0 && System.currentTimeMillis() - newest.writtenAt < FRESH_MS;
            JSONObject report = new JSONObject();
            report.put("path", newest.path);
            report.put("written", newest.written == null ? JSONObject.NULL : newest.written);
            report.put("phase", newest.phase == null ? JSONObject.NULL : newest.phase);
            report.put("pid", newest.pid == null ? JSONObject.NULL : newest.pid);
            report.put("fresh", fresh);
            out.put("report", report);
            // app.js checkModule without pidof: running = pidFile && fresh.
            out.put("running", fresh && newest.pid != null ? Boolean.TRUE : JSONObject.NULL);
        } catch (Throwable t) {
            return fail(String.valueOf(t));
        }
        return out;
    }

    /** {@code state.hooks}: the hook report parsed (the data preflightRead consumes). */
    private static JSONObject hooksTopic() {
        JSONObject out = new JSONObject();
        try {
            Scan scan = scanStatus();
            out.put("sources", scan.sources);
            Report report = scan.newest;
            if (report == null) return fail("no status file readable from this process");
            out.put("ok", true);
            out.put("path", report.path);
            out.put("written", report.written == null ? JSONObject.NULL : report.written);
            out.put("phase", report.phase == null ? JSONObject.NULL : report.phase);
            out.put("pid", report.pid == null ? JSONObject.NULL : report.pid);
            out.put("fresh", report.writtenAt > 0 && System.currentTimeMillis() - report.writtenAt < FRESH_MS);

            JSONObject hooks = new JSONObject();
            JSONObject summary = new JSONObject();
            JSONObject config = new JSONObject();
            String module = "";
            String built = "";
            boolean inHooks = false;
            for (String line : report.raw.split("\n")) {
                String trimmed = line.trim();
                if ("hooks:".equals(trimmed)) { inHooks = true; continue; }
                if (inHooks) {
                    if (trimmed.startsWith("summary=")) {
                        for (String part : trimmed.substring("summary=".length()).trim().split("\\s+")) {
                            int equals = part.indexOf('=');
                            if (equals > 0) summary.put(part.substring(0, equals), parseInt(part.substring(equals + 1)));
                        }
                        inHooks = false;
                        continue;
                    }
                    Matcher m = HOOK_LINE.matcher(line);
                    if (m.matches()) {
                        JSONObject hook = new JSONObject();
                        hook.put("state", m.group(2));
                        hook.put("why", m.group(3).trim());
                        hooks.put(m.group(1), hook);
                    }
                    continue;
                }
                if (line.startsWith("config=")) {
                    for (String part : trimmed.substring("config=".length()).split("\\s+")) {
                        int equals = part.indexOf('=');
                        if (equals > 0) config.put(part.substring(0, equals), part.substring(equals + 1));
                    }
                } else if (trimmed.startsWith("module=")) {
                    module = trimmed.substring("module=".length()).trim();
                } else if (trimmed.startsWith("built=")) {
                    built = trimmed.substring("built=".length()).trim();
                }
            }
            out.put("hooks", hooks);
            out.put("summary", summary);
            out.put("config", config);
            if (!module.isEmpty()) out.put("module", module);
            if (!built.isEmpty()) out.put("built", built);
        } catch (Throwable t) {
            return fail(String.valueOf(t));
        }
        return out;
    }

    /** {@code state.heartbeat}: the last live re-apply the module recorded. */
    private static JSONObject heartbeatTopic() {
        JSONObject out = new JSONObject();
        try {
            JSONArray sources = new JSONArray();
            JSONObject newest = null;
            long newestAt = -1;
            for (String path : BEAT_PATHS) {
                JSONObject source = new JSONObject();
                source.put("path", path);
                String text = readText(path, MAX_BEAT_BYTES);
                if (text == null) {
                    source.put("readable", false);
                    sources.put(source);
                    continue;
                }
                source.put("readable", true);
                String line = lastLine(text);
                long at = number(line, "at");
                source.put("line", line);
                if (at >= 0) source.put("at", at);
                sources.put(source);
                if (at > newestAt) {
                    newestAt = at;
                    newest = new JSONObject();
                    newest.put("path", path);
                    newest.put("at", at);
                    newest.put("ageMs", System.currentTimeMillis() - at);
                    newest.put("generation", number(line, "generation"));
                    newest.put("actions", number(line, "actions"));
                    newest.put("pid", number(line, "pid"));
                }
            }
            out.put("ok", true);
            out.put("newest", newest == null ? JSONObject.NULL : newest);
            out.put("sources", sources);
        } catch (Throwable t) {
            return fail(String.valueOf(t));
        }
        return out;
    }

    /** {@code state.oneui7}: the marker read pqReadOneUi7 used to shell out for. */
    private static JSONObject oneui7Topic() {
        JSONObject out = new JSONObject();
        try {
            SharedPreferences remote = remotePrefs();
            String[] file = readConfigFile();
            Map<String, String> effective = effective(file == null ? null : parseConfig(file[1]),
                    remote == null ? null : remote.getAll());
            String config = effective.get("oneui7");
            boolean onConfig = config != null && "true".equalsIgnoreCase(config.trim());
            boolean marker = new File("/data/local/tmp/polyqon-oneui7.sh").exists();
            boolean rule = new File(BOOT_MODULE + "/sepolicy.rule").exists();
            JSONArray from = new JSONArray();
            if (onConfig) from.put("config");
            if (marker) from.put("marker");
            if (rule) from.put("rule");
            out.put("ok", true);
            out.put("on", onConfig || marker || rule);
            out.put("config", config == null ? "" : config);
            out.put("from", from);
        } catch (Throwable t) {
            return fail(String.valueOf(t));
        }
        return out;
    }

    /** {@code state.selinux}: display only - the Play app never changes SELinux. */
    private static JSONObject selinuxTopic() {
        JSONObject out = new JSONObject();
        try {
            Class<?> selinux = Class.forName("android.os.SELinux");
            boolean enforcing = Boolean.TRUE.equals(selinux.getMethod("isSELinuxEnforced").invoke(null));
            out.put("ok", true);
            out.put("enforcing", enforcing);
            out.put("state", enforcing ? "enforcing" : "permissive");
        } catch (Throwable t) {
            return fail("SELinux state unavailable: " + t);
        }
        return out;
    }

    /** {@code state.boot}: read-only summary of the boot animation module. */
    private static JSONObject bootTopic() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("path", BOOT_MODULE);
            File adb = new File("/data/adb");
            boolean readable = adb.isDirectory() && adb.canRead();
            out.put("readable", readable);
            if (!readable) {
                out.put("installed", JSONObject.NULL);
                out.put("reason", "this process cannot read /data/adb; the engine's privileged helper must answer");
                return out;
            }
            File module = new File(BOOT_MODULE);
            out.put("installed", module.isDirectory());
            if (!module.isDirectory()) return out;
            out.put("disabled", new File(module, "disable").exists());
            out.put("removed", new File(module, "remove").exists());
            out.put("sepolicyRule", new File(module, "sepolicy.rule").exists());
            out.put("module", readProp(new File(module, "module.prop")));
            File pack = new File(module, "system/media/bootanimation.zip");
            JSONObject animation = new JSONObject();
            animation.put("path", pack.getAbsolutePath());
            animation.put("exists", pack.isFile());
            if (pack.isFile()) animation.put("bytes", pack.length());
            out.put("pack", animation);
        } catch (Throwable t) {
            return fail(String.valueOf(t));
        }
        return out;
    }

    /** {@code state.overlays}: enabled overlays through the framework's overlay service. */
    private static JSONObject overlaysTopic(JSONObject arg) {
        JSONObject out = new JSONObject();
        try {
            Object manager = overlayManager();
            if (manager == null) return fail("overlay service not reachable");
            int user = currentUserId();
            List<?> infos = null;
            Throwable denied = null;
            try {
                Method all = findMethod(manager, "getAllOverlays", 1);
                if (all == null) all = findMethod(manager, "getAllOverlays", 0);
                if (all != null) {
                    Class<?>[] params = all.getParameterTypes();
                    Object raw = params.length == 0 ? all.invoke(manager)
                            : all.invoke(manager, userArgument(params[0], user));
                    if (raw instanceof List) infos = (List<?>) raw;
                }
            } catch (Throwable t) {
                denied = t;
            }
            if (infos == null) {
                String target = arg.optString("target", "com.android.systemui");
                Method byTarget = findMethod(manager, "getOverlayInfosForTarget", 2);
                if (byTarget == null) byTarget = findMethod(manager, "getOverlayInfosForTarget", 1);
                if (byTarget == null) return fail(denied == null ? "no overlay query available" : describe(denied));
                Class<?>[] params = byTarget.getParameterTypes();
                Object raw = params.length == 1 ? byTarget.invoke(manager, target)
                        : byTarget.invoke(manager, target, userArgument(params[1], user));
                if (raw instanceof List) infos = (List<?>) raw;
            }
            if (infos == null) return fail(denied == null ? "overlay service returned nothing" : describe(denied));

            JSONArray enabled = new JSONArray();
            int on = 0;
            for (Object info : infos) {
                String name = stringMember(info, "packageName");
                String target = stringMember(info, "targetPackageName");
                boolean isEnabled = booleanMember(info, "isEnabled");
                if (!isEnabled) continue;
                on++;
                JSONObject row = new JSONObject();
                row.put("package", name);
                row.put("target", target);
                enabled.put(row);
            }
            out.put("ok", true);
            out.put("userId", user);
            out.put("count", infos.size());
            out.put("enabledCount", on);
            out.put("enabled", enabled);
        } catch (Throwable t) {
            return fail(String.valueOf(t));
        }
        return out;
    }

    /**
     * The framework's user parameter has been an int, a UserHandle and (once)
     * a boolean across releases; pass whichever this build declares.
     */
    private static Object userArgument(Class<?> type, int user) {
        if (type == int.class) return user;
        if (type == boolean.class) return false;
        try {
            Class<?> handle = Class.forName("android.os.UserHandle");
            if (type == handle) return handle.getMethod("of", int.class).invoke(null, user);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object overlayManager() {
 // The public service handle first: ServiceManager is a hidden API and is
        // refused in an untrusted app process on Android 16.
        try {
            Context ctx = context();
            if (ctx != null) {
                Object publicManager = ctx.getSystemService(Context.OVERLAY_SERVICE);
                if (publicManager != null) return publicManager;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> manager = Class.forName("android.os.ServiceManager");
            Object binder = manager.getMethod("getService", String.class).invoke(null, "overlay");
            if (!(binder instanceof IBinder)) return null;
            Class<?> stub = Class.forName("android.content.om.IOverlayManager$Stub");
            return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int currentUserId() {
        try {
            // UserHandle.getUserId(int) is a framework API but not in the public SDK jar.
            Class<?> handle = Class.forName("android.os.UserHandle");
            Object id = handle.getMethod("getUserId", int.class).invoke(null, android.os.Process.myUid());
            return id instanceof Number ? ((Number) id).intValue() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ status file

    /** One parsed status report. */
    private static final class Report {
        String path;
        String raw;
        String written;
        String phase;
        String pid;
        long writtenAt = -1;
    }

    /** Newest readable report plus the readability of every candidate path. */
    private static final class Scan {
        Report newest;
        final JSONArray sources = new JSONArray();
    }

    private static Scan scanStatus() {
        Scan scan = new Scan();
        List<String> paths = new ArrayList<>(Arrays.asList(STATUS_PATHS));
        Context ctx = context();
        if (ctx != null) {
            try {
                File dir = ctx.getFilesDir();
                if (dir != null) paths.add(new File(dir, "polyqon-xposed-status.txt").getAbsolutePath());
            } catch (Throwable ignored) {
            }
        }
        for (String path : paths) {
            JSONObject source = new JSONObject();
            try {
                source.put("path", path);
                String text = readText(path, MAX_STATUS_BYTES);
                if (text == null) {
                    source.put("readable", false);
                    scan.sources.put(source);
                    continue;
                }
                source.put("readable", true);
                Report report = parseReport(path, text);
                source.put("written", report.written == null ? JSONObject.NULL : report.written);
                scan.sources.put(source);
                if (scan.newest == null || report.writtenAt > scan.newest.writtenAt) scan.newest = report;
            } catch (Throwable t) {
                try {
                    source.put("error", String.valueOf(t));
                    scan.sources.put(source);
                } catch (Throwable ignored) {
                }
            }
        }
        return scan;
    }

    private static Report newestReport() {
        try {
            return scanStatus().newest;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Report parseReport(String path, String text) {
        Report report = new Report();
        report.path = path;
        report.raw = text;
        for (String line : text.split("\n")) {
            if (!line.startsWith("written=")) continue;
            for (String part : line.trim().split("\\s+")) {
                int equals = part.indexOf('=');
                if (equals <= 0) continue;
                String key = part.substring(0, equals);
                String value = part.substring(equals + 1);
                if ("written".equals(key) && report.written == null) {
                    report.written = value;
                    report.writtenAt = parseIso(value);
                } else if ("phase".equals(key) && report.phase == null) {
                    report.phase = value;
                } else if ("pid".equals(key) && report.pid == null) {
                    report.pid = value;
                }
            }
            break;
        }
        return report;
    }

    /** Parses {@code yyyy-MM-dd'T'HH:mm:ss'Z'} (the module's UTC format) to millis, or -1. */
    private static long parseIso(String value) {
        try {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date date = format.parse(value);
            return date == null ? -1 : date.getTime();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** The cap: lines of one report, split into feature flags and class probes. */
    private static JSONObject capsOf(Report report) {
        JSONObject out = new JSONObject();
        JSONObject feature = new JSONObject();
        JSONObject classes = new JSONObject();
        JSONObject raw = new JSONObject();
        if (report == null) {
            try {
                return fail("no status file readable from this process");
            } catch (Throwable t) {
                return out;
            }
        }
        try {
            for (String line : report.raw.split("\n")) {
                Matcher m = CAP_LINE.matcher(line);
                if (!m.matches()) continue;
                String name = m.group(1);
                String value = m.group(2);
                raw.put(name, value);
                if (name.startsWith("feature.")) {
                    feature.put(name.substring("feature.".length()), "yes".equals(value));
                } else if (name.startsWith("class.")) {
                    classes.put(name.substring("class.".length()), value);
                }
            }
            out.put("ok", true);
            out.put("path", report.path);
            out.put("written", report.written == null ? JSONObject.NULL : report.written);
            out.put("feature", feature);
            out.put("class", classes);
            out.put("raw", raw);
        } catch (Throwable t) {
            return fail(String.valueOf(t));
        }
        return out;
    }

    // ------------------------------------------------------------------ engine bits

    private static JSONObject frameworkInfo() {
        try {
            Class<?> provider = Class.forName("com.polyqon.xposed.ConfigProvider");
            Field field = provider.getDeclaredField("service");
            field.setAccessible(true);
            Object service = field.get(null);
            if (service == null) return null;
            JSONObject out = new JSONObject();
            out.put("name", callString(service, "getFrameworkName"));
            out.put("version", callString(service, "getFrameworkVersion"));
            out.put("api", callInt(service, "getApiVersion"));
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String callString(Object target, String method) {
        try {
            Object value = target.getClass().getMethod(method).invoke(target);
            return value == null ? "" : String.valueOf(value);
        } catch (Throwable t) {
            return "";
        }
    }

    private static int callInt(Object target, String method) {
        try {
            Object value = target.getClass().getMethod(method).invoke(target);
            return value instanceof Number ? ((Number) value).intValue() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static JSONObject deviceInfo() throws Exception {
        JSONObject out = new JSONObject();
        out.put("samsung", "samsung".equalsIgnoreCase(Build.MANUFACTURER));
        out.put("manufacturer", Build.MANUFACTURER);
        out.put("model", Build.MODEL);
        out.put("device", Build.DEVICE);
        out.put("release", Build.VERSION.RELEASE);
        out.put("sdk", Build.VERSION.SDK_INT);
        String oneui = systemProperty("ro.build.version.oneui");
        if (oneui != null && !oneui.isEmpty()) out.put("oneui", oneui);
        String fingerprint = systemProperty("ro.build.fingerprint");
        if (fingerprint != null && !fingerprint.isEmpty()) out.put("fingerprint", fingerprint);
        return out;
    }

    private static String systemProperty(String key) {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Object value = properties.getMethod("get", String.class).invoke(null, key);
            return value == null ? null : String.valueOf(value);
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject packageInfo(String name) {
        Context ctx = context();
        if (ctx == null) return null;
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(name, 0);
            if (info == null) return null;
            JSONObject out = new JSONObject();
            out.put("versionName", info.versionName == null ? "" : info.versionName);
            out.put("versionCode", Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : (long) info.versionCode);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String processName() {
        try {
            if (Build.VERSION.SDK_INT >= 28) return android.app.Application.getProcessName();
        } catch (Throwable ignored) {
        }
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object name = thread.getMethod("currentProcessName").invoke(null);
            return name == null ? "" : String.valueOf(name);
        } catch (Throwable t) {
            return "";
        }
    }

    private static Context context() {
        Context c = context;
        if (c != null) return c;
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object app = thread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
            // No application in this process; callers report their own error.
        }
        return null;
    }

    // ------------------------------------------------------------------ reflection helpers

    private static Method findMethod(Object target, String name, int params) {
        if (target == null) return null;
        for (Method method : target.getClass().getMethods()) {
            if (method.getName().equals(name) && method.getParameterTypes().length == params) return method;
        }
        return null;
    }

    private static String stringMember(Object target, String name) {
        Object value = member(target, name);
        return value == null ? "" : String.valueOf(value);
    }

    private static Object member(Object target, String name) {
        if (target == null || name == null) return null;
        try {
            String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
            Method method = target.getClass().getMethod(getter);
            return method.invoke(target);
        } catch (Throwable ignored) {
        }
        try {
            Field field = target.getClass().getField(name);
            return field.get(target);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean booleanMember(Object target, String name) {
        if (target == null || name == null) return false;
        try {
            Object value = target.getClass().getMethod(name).invoke(target);
            return value instanceof Boolean && (Boolean) value;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ small helpers

    private static JSONObject readProp(File file) {
        JSONObject out = new JSONObject();
        String text = readText(file.getAbsolutePath(), 16 * 1024);
        if (text == null) return out;
        for (String line : text.split("\n")) {
            int equals = line.indexOf('=');
            if (equals <= 0) continue;
            try {
                out.put(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String lastLine(String text) {
        String out = "";
        for (String line : text.split("\n")) {
            if (!line.trim().isEmpty()) out = line.trim();
        }
        return out;
    }

    private static long number(String line, String key) {
        try {
            Matcher m = Pattern.compile("(^|\\s)" + key + "=(-?\\d+)").matcher(line);
            return m.find() ? Long.parseLong(m.group(2)) : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Reads at most {@code max} bytes as UTF-8; null when the path cannot be read. */
    private static String readText(String path, int max) {
        if (path == null) return null;
        FileInputStream in = null;
        try {
            in = new FileInputStream(path);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 8192));
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                if (total + read > max) {
                    out.write(buffer, 0, max - total);
                    break;
                }
                out.write(buffer, 0, read);
                total += read;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static JSONObject parse(String json) throws Exception {
        if (json == null) return new JSONObject();
        String text = json.trim();
        return text.isEmpty() ? new JSONObject() : new JSONObject(text);
    }

    private static JSONObject ok() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static JSONObject fail(String message) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", message == null ? "" : message);
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** Unwraps reflection wrappers so a denied framework call names its real cause. */
    private static String describe(Throwable t) {
        Throwable cause = t;
        while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    private static String error(String message) {
        return fail(message).toString();
    }
}
