// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * "window" family of the module command channel.
 *
 * <p>Wire contract (fixed): {@code ConfigProvider.call(method, argJson)} with
 * {@code method = "window.<action>"}; every reply is the JSON string the shared
 * registrar puts under the Bundle key {@code "json"}:
 * {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}. No method here
 * runs a shell - every operation is an Android framework API call.
 *
 * <p>Actions:
 * <ul>
 *   <li>{@code window.navbar} - read/write {@code Settings.Secure
 *       navigationbar_key_order} (NavStar button order).</li>
 *   <li>{@code window.multistar} - start a package in split/freeform windowing
 *       mode (MultiStar).</li>
 *   <li>{@code window.edge} - read/write the Edge Lighting settings keys.</li>
 *   <li>{@code window.lockscreen} - read/write the lockscreen shortcut keys.</li>
 * </ul>
 *
 * <p>Settings writes need a process that holds {@code WRITE_SECURE_SETTINGS}
 * for secure keys (SystemUI does; the module app process does not), so the
 * registrar is expected to run this dispatch inside the hooked SystemUI
 * process. The caller is never trusted for values: every argument is clamped
 * or rejected here.
 */
public final class WindowChannel {

    /**
     * The one entry point the shared registrar calls: the family reply wrapped
     * in a Bundle under {@code "json"} (PROTOCOL.md section 4.2). The family
     * prefix is re-added when the router passes only the action.
     */
    public static Bundle dispatch(String method, String argJson) {
        String full = method != null && method.startsWith("window.") ? method : "window." + method;
        String json;
        try {
            json = dispatchJson(full, argJson);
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

    // NavStar button order (secure).
    private static final String KEY_NAV_ORDER = "navigationbar_key_order";
    private static final Pattern NAV_ORDER = Pattern.compile("[A-Za-z0-9_,:\\-]{1,64}");

    // Edge Lighting: system keys plus one secure key (exact One UI names).
    private static final String[] EDGE_SYSTEM_KEYS = {
            "edge_lighting",
            "edge_lighting_style_type_str",
            "edge_lighting_color_type",
            "edge_lighting_color",
            "edge_lighting_basic_color_index",
            "edge_lighting_thickness",
            "edge_lighting_duration"
    };
    private static final String KEY_EDGE_APPS = "edge_lighting_recommend_app_list"; // secure

    // Lockscreen shortcuts (system).
    private static final String KEY_LS_SHORTCUT = "lock_application_shortcut";
    private static final String KEY_LS_SHOW = "lockscreen_show_shortcut";

    private static final Pattern STYLE = Pattern.compile("[a-z]{1,32}");
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+");
    private static final Pattern COMPONENT = Pattern.compile("[A-Za-z0-9._]+/[A-Za-z0-9._]+");
    private static final Pattern HEX6 = Pattern.compile("#[0-9a-fA-F]{6}");

    private WindowChannel() {
    }

    /**
     * Entry point used by the shared registrar.
     *
     * @param action  full method name, {@code window.<action>}
     * @param argJson JSON object with the arguments (may be null or empty)
     * @return JSON reply string, never null
     */
    private static String dispatchJson(String action, String argJson) {
        JSONObject arg;
        try {
            arg = (argJson == null || argJson.trim().isEmpty()) ? new JSONObject() : new JSONObject(argJson);
        } catch (Throwable t) {
            return reply(false, "bad arg json: " + t.getMessage());
        }
        try {
            if (action == null) return reply(false, "no action");
            switch (action) {
                case "window.navbar":
                    return navbar(arg);
                case "window.multistar":
                    return multistar(arg);
                case "window.edge":
                    return edge(arg);
                case "window.lockscreen":
                    return lockscreen(arg);
                default:
                    return reply(false, "unknown window action: " + action);
            }
        } catch (Throwable t) {
            return reply(false, String.valueOf(t));
        }
    }

    // ------------------------------------------------------------- navbar

    private static String navbar(JSONObject arg) throws Exception {
        Context context = context();
        if (context == null) return reply(false, "no application context");
        String op = arg.optString("op", "");
        JSONObject out = new JSONObject().put("ok", true).put("op", op);
        if ("get".equals(op)) {
            String value = Settings.Secure.getString(context.getContentResolver(), KEY_NAV_ORDER);
            out.put("value", value == null ? "" : value);
            return out.toString();
        }
        if ("put".equals(op)) {
            String order = arg.optString("order", "").trim();
            if (!NAV_ORDER.matcher(order).matches()) return reply(false, "invalid button order");
            boolean ok = Settings.Secure.putString(context.getContentResolver(), KEY_NAV_ORDER, order);
            out.put("ok", ok).put("value", order);
            if (!ok) out.put("error", "settings write refused");
            return out.toString();
        }
        return reply(false, "unknown window.navbar op: " + op);
    }

    // ---------------------------------------------------------- multistar

    private static String multistar(JSONObject arg) throws Exception {
        Context context = context();
        if (context == null) return reply(false, "no application context");
        String op = arg.optString("op", "");
        if (!"start".equals(op)) return reply(false, "unknown window.multistar op: " + op);
        String pkg = arg.optString("pkg", "").trim();
        if (!PACKAGE.matcher(pkg).matches()) return reply(false, "invalid package name");
        String mode = arg.optString("mode", "split");
        // Same mapping as `am start --windowingMode`: 3 = split primary, 5 = freeform.
        int windowing = "split".equals(mode) ? 3 : "freeform".equals(mode) ? 5 : 0;
        if (windowing == 0) return reply(false, "invalid mode: " + mode);

        PackageManager pm = context.getPackageManager();
        Intent intent = pm.getLaunchIntentForPackage(pkg);
        if (intent == null) return reply(false, "no launch intent for " + pkg);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        boolean launchedInMode = false;
        String warning = "";
        try {
            ActivityOptions options = ActivityOptions.makeBasic();
            try {
                // Hidden framework API, same one `am --windowingMode` uses.
                Method set = ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class);
                set.invoke(options, windowing);
            } catch (Throwable ignored) {
                // Older/newer framework without it: plain launch below.
            }
            context.startActivity(intent, options.toBundle());
            launchedInMode = true;
        } catch (Throwable t) {
            warning = "windowing launch failed, started plain: " + t.getMessage();
            try {
                context.startActivity(intent);
            } catch (Throwable t2) {
                return reply(false, "start failed: " + t2);
            }
        }
        JSONObject out = new JSONObject().put("ok", true).put("op", "start")
                .put("pkg", pkg).put("mode", mode).put("windowing", launchedInMode);
        if (!warning.isEmpty()) out.put("warning", warning);
        return out.toString();
    }

    // --------------------------------------------------------------- edge

    private static String edge(JSONObject arg) throws Exception {
        Context context = context();
        if (context == null) return reply(false, "no application context");
        String op = arg.optString("op", "");
        if ("read".equals(op)) {
            JSONObject values = readEdge(context);
            return new JSONObject().put("ok", true).put("op", "read").put("values", values).toString();
        }
        if (!"apply".equals(op)) return reply(false, "unknown window.edge op: " + op);

        boolean enabled = arg.optBoolean("enabled", false);
        String style = arg.optString("style", "basic");
        if (!STYLE.matcher(style).matches()) style = "basic";
        int colorType = intArg(arg, "colorType", 0, 2, 2);
        int color = hexToArgb(arg.optString("color", "#4ade80"));
        int colorIndex = intArg(arg, "colorIndex", 0, 99, 99);
        int thickness = intArg(arg, "thickness", 1, 10, 4);
        int duration = intArg(arg, "duration", 1, 10, 2);
        String apps = sanitizeApps(arg.optJSONArray("apps"));

        String[] values = {
                enabled ? "1" : "0",
                "preload/" + style,
                String.valueOf(colorType),
                String.valueOf(color),
                String.valueOf(colorIndex),
                String.valueOf(thickness),
                String.valueOf(duration)
        };
        int written = 0;
        JSONArray failed = new JSONArray();
        for (int i = 0; i < EDGE_SYSTEM_KEYS.length; i++) {
            if (Settings.System.putString(context.getContentResolver(), EDGE_SYSTEM_KEYS[i], values[i])) written++;
            else failed.put(EDGE_SYSTEM_KEYS[i]);
        }
        if (Settings.Secure.putString(context.getContentResolver(), KEY_EDGE_APPS, apps)) written++;
        else failed.put(KEY_EDGE_APPS);

        JSONObject out = new JSONObject().put("ok", failed.length() == 0).put("op", "apply")
                .put("written", written).put("readback", readEdge(context));
        if (failed.length() > 0) out.put("error", "settings write refused").put("failed", failed);
        return out.toString();
    }

    private static JSONObject readEdge(Context context) throws Exception {
        JSONObject values = new JSONObject();
        for (String key : EDGE_SYSTEM_KEYS) {
            values.put(key, nullToEmpty(Settings.System.getString(context.getContentResolver(), key)));
        }
        values.put(KEY_EDGE_APPS, nullToEmpty(Settings.Secure.getString(context.getContentResolver(), KEY_EDGE_APPS)));
        return values;
    }

    /** #RRGGBB -> signed 32-bit ARGB int string, exactly like the old JS helper. */
    private static int hexToArgb(String hex) {
        if (hex == null || !HEX6.matcher(hex).matches()) hex = "#4ade80";
        int r = Integer.parseInt(hex.substring(1, 3), 16);
        int g = Integer.parseInt(hex.substring(3, 5), 16);
        int b = Integer.parseInt(hex.substring(5, 7), 16);
        return (int) (0xFF000000L | ((long) r << 16) | ((long) g << 8) | b);
    }

    private static String sanitizeApps(JSONArray apps) {
        Set<String> out = new LinkedHashSet<>();
        if (apps != null) {
            for (int i = 0; i < apps.length(); i++) {
                String pkg = apps.optString(i, "").trim();
                if (PACKAGE.matcher(pkg).matches()) out.add(pkg);
            }
        }
        StringBuilder joined = new StringBuilder();
        for (String pkg : out) {
            if (joined.length() > 0) joined.append(',');
            joined.append(pkg);
        }
        return joined.toString();
    }

    // --------------------------------------------------------- lockscreen

    private static String lockscreen(JSONObject arg) throws Exception {
        Context context = context();
        if (context == null) return reply(false, "no application context");
        String op = arg.optString("op", "");
        if ("read".equals(op)) {
            String shortcut = nullToEmpty(Settings.System.getString(context.getContentResolver(), KEY_LS_SHORTCUT));
            String show = Settings.System.getString(context.getContentResolver(), KEY_LS_SHOW);
            JSONObject out = new JSONObject().put("ok", true).put("op", "read")
                    .put("shortcut", shortcut).put("show", "1".equals(show));
            JSONObject parsed = parseObject(shortcut);
            out.put("parsed", parsed == null ? JSONObject.NULL : parsed);
            return out.toString();
        }
        if (!"apply".equals(op)) return reply(false, "unknown window.lockscreen op: " + op);

        boolean show = arg.optBoolean("show", false);
        String left = arg.optString("leftComponent", "").trim();
        String right = arg.optString("rightComponent", "").trim();
        if (!left.isEmpty() && !COMPONENT.matcher(left).matches()) return reply(false, "invalid left component");
        if (!right.isEmpty() && !COMPONENT.matcher(right).matches()) return reply(false, "invalid right component");

        JSONObject current = parseObject(Settings.System.getString(context.getContentResolver(), KEY_LS_SHORTCUT));
        JSONObject obj = new JSONObject();
        obj.put("leftShortcut", shortcut(current, "leftShortcut", left,
                arg.optBoolean("leftEnable", false)));
        obj.put("rightShortcut", shortcut(current, "rightShortcut", right,
                arg.optBoolean("rightEnable", false)));
        obj.put("version", "1.0");

        boolean showOk = Settings.System.putString(context.getContentResolver(), KEY_LS_SHOW, show ? "1" : "0");
        boolean shortcutOk = Settings.System.putString(context.getContentResolver(), KEY_LS_SHORTCUT, obj.toString());
        JSONObject out = new JSONObject().put("ok", showOk && shortcutOk).put("op", "apply")
                .put("show", show).put("shortcut", obj);
        if (!(showOk && shortcutOk)) out.put("error", "settings write refused");
        return out.toString();
    }

    /** Merge rule of the old JS build(): a side that was not sent keeps its stored value. */
    private static JSONObject shortcut(JSONObject current, String name, String component, boolean enable)
            throws Exception {
        if (!component.isEmpty()) {
            return new JSONObject().put("component", component).put("enable", enable);
        }
        JSONObject stored = current == null ? null : current.optJSONObject(name);
        if (stored != null) return stored;
        return new JSONObject().put("component", "").put("enable", false);
    }

    private static JSONObject parseObject(String json) {
        try {
            if (json == null || json.trim().isEmpty()) return null;
            Object parsed = new JSONObject(json);
            return parsed instanceof JSONObject ? (JSONObject) parsed : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // -------------------------------------------------------------- shared

    /** The application object of the process this runs in (SystemUI when hooked there). */
    private static Context context() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method current = activityThread.getMethod("currentApplication");
            Object application = current.invoke(null);
            if (application instanceof Context) return (Context) application;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Same rule as the old JS clampInt: a missing or non-numeric value takes
     * the default, a numeric one is clamped into [min, max].
     */
    private static int intArg(JSONObject arg, String key, int min, int max, int dflt) {
        Object raw = arg.opt(key);
        if (raw == null || raw == JSONObject.NULL) return dflt;
        int value;
        if (raw instanceof Number) {
            value = ((Number) raw).intValue();
        } else {
            try {
                value = Integer.parseInt(String.valueOf(raw).trim());
            } catch (Throwable ignored) {
                return dflt;
            }
        }
        return Math.max(min, Math.min(max, value));
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String reply(boolean ok, String error) {
        try {
            JSONObject out = new JSONObject().put("ok", ok);
            if (!ok) out.put("error", error == null ? "unknown error" : error);
            return out.toString();
        } catch (Throwable t) {
            return ok ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"reply failed\"}";
        }
    }
}
