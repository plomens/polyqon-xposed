// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Module side of the {@code settings.*} family of the ConfigProvider channel.
 *
 * <p>Replaces every {@code settings get|put|list|delete} shell call the PolyQon
 * app used to make through {@code su -c}. Only framework APIs are used
 * ({@link Settings.System}, {@link Settings.Secure}, {@link Settings.Global});
 * there is deliberately no {@code Runtime.exec}, {@code ProcessBuilder} or
 * {@code su} anywhere in this class.
 *
 * <p><b>Wire contract.</b> The app calls
 * {@code window.PolyQonConfig.call("<action>", <argJson>)}; the shared registrar
 * routes {@code settings.*} methods here and wraps the returned string into the
 * reply Bundle under key {@code "json"}. Actions and their arguments:
 *
 * <pre>
 * settings.get    {"ns":"system|secure|global","key":"..."} or {"ns":...,"keys":["a","b"]}
 *                 -&gt; {"ok":true,"ns":...,"values":{"a":"1","b":null}}
 * settings.put    {"ns":...,"key":"...","value":"..."} or {"ns":...,"pairs":{"k":"v",...}}
 *                 -&gt; {"ok":true,"count":n} | {"ok":false,"error":...,"failed":["ns:key",...]}
 * settings.delete {"ns":...,"key":"..."} or {"ns":...,"keys":["a","b"]}
 *                 -&gt; {"ok":true,"count":n} | {"ok":false,"error":...,"failed":[...]}
 * settings.list   {"ns":...} -&gt; {"ok":true,"ns":...,"values":{"k":"v",...}}
 * </pre>
 *
 * <p>Pair keys inside {@code pairs} may carry their own namespace prefix
 * ({@code "secure:icon_blacklist"}), which the Good Lock batch writers need
 * because one batch mixes system and secure keys. A {@code null} value deletes
 * the key, matching {@code Settings.putString(cr, key, null)}.
 *
 * <p>Aliases: {@code read} = {@code get}, {@code write} = {@code put}; the plan
 * uses {@code get}/{@code put} and the app-side docs use {@code read}/{@code write}.
 *
 * <p><b>Context.</b> The provider hands its context in once through
 * {@link #setContext(Context)}; when it has not, dispatch resolves the running
 * application the same way {@code MainHook.currentApplication} does
 * ({@code ActivityThread.currentApplication}) so a call from the SystemUI
 * process works too. Writes need WRITE_SECURE_SETTINGS / WRITE_SETTINGS from
 * whichever process executes them; a rejection is reported as
 * {@code {"ok":false}} with the failed keys, never thrown at the app.
 */
public final class SettingsChannel {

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

    /** Family prefix used on the wire ({@code settings.<action>}). */
    public static final String FAMILY = "settings";

    private static final String NS_SYSTEM = "system";
    private static final String NS_SECURE = "secure";
    private static final String NS_GLOBAL = "global";

    /** Provider context, set once by the registrar; null falls back to the app. */
    private static volatile Context context;

    private SettingsChannel() {
    }

    /** Lets the provider hand in its own context; dispatch falls back to the running app. */
    public static void setContext(Context c) {
        context = c;
    }

    /**
     * Executes one {@code settings.*} command.
     *
     * @param action  {@code get}|{@code read}, {@code put}|{@code write},
     *                {@code delete} or {@code list}; a {@code settings.} prefix is accepted
     * @param argJson JSON object with the arguments (may be null or empty)
     * @return JSON reply, {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}
     */
    private static String dispatchJson(String action, String argJson) {
        try {
            String act = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
            if (act.startsWith(FAMILY + ".")) act = act.substring(FAMILY.length() + 1);
            JSONObject arg = parse(argJson);
            if ("get".equals(act) || "read".equals(act)) return get(arg);
            if ("put".equals(act) || "write".equals(act)) return put(arg);
            if ("delete".equals(act)) return delete(arg);
            if ("list".equals(act)) return list(arg);
            return error("unknown settings action: " + action);
        } catch (Throwable t) {
            return error(String.valueOf(t));
        }
    }

    // ------------------------------------------------------------------ actions

    /** Reads one key or a key set from one namespace. Missing keys answer as JSON null. */
    private static String get(JSONObject arg) throws Exception {
        ContentResolver cr = resolver();
        if (cr == null) return error("no context");
        String ns = ns(arg, NS_SYSTEM);
        if (!validNs(ns)) return error("unknown namespace: " + ns);
        JSONObject values = new JSONObject();
        if (arg.has("keys") && !arg.isNull("keys")) {
            JSONArray keys = arg.getJSONArray("keys");
            for (int i = 0; i < keys.length(); i++) {
                String key = keys.optString(i, null);
                if (key == null || key.isEmpty()) continue;
                putNullable(values, key, getString(cr, ns, key));
            }
        } else {
            String key = arg.optString("key", null);
            if (key == null || key.isEmpty()) return error("no key");
            putNullable(values, key, getString(cr, ns, key));
        }
        JSONObject out = ok();
        out.put("ns", ns);
        out.put("values", values);
        return out.toString();
    }

    /** Writes one key, or a batch of pairs (each pair may carry its own namespace). */
    private static String put(JSONObject arg) throws Exception {
        ContentResolver cr = resolver();
        if (cr == null) return error("no context");
        String dflt = ns(arg, NS_SYSTEM);
        Map<String, String> targets = new LinkedHashMap<>();
        if (arg.has("pairs") && !arg.isNull("pairs")) {
            JSONObject pairs = arg.getJSONObject("pairs");
            for (Iterator<String> it = pairs.keys(); it.hasNext(); ) {
                String raw = it.next();
                String ns = dflt;
                String key = raw;
                int colon = raw.indexOf(':');
                if (colon > 0) {
                    ns = raw.substring(0, colon);
                    key = raw.substring(colon + 1);
                }
                if (key.isEmpty()) continue;
                Object v = pairs.opt(raw);
                targets.put(ns + ":" + key, v == null || v == JSONObject.NULL ? null : String.valueOf(v));
            }
        } else {
            String key = arg.optString("key", null);
            if (key == null || key.isEmpty()) return error("no key");
            Object v = arg.opt("value");
            targets.put(dflt + ":" + key, v == null || v == JSONObject.NULL ? null : String.valueOf(v));
        }
        if (targets.isEmpty()) return error("nothing to write");
        return writeAll(cr, targets);
    }

    /** Deletes one key or a key set (Settings.putString with a null value). */
    private static String delete(JSONObject arg) throws Exception {
        ContentResolver cr = resolver();
        if (cr == null) return error("no context");
        String ns = ns(arg, NS_SYSTEM);
        if (!validNs(ns)) return error("unknown namespace: " + ns);
        Map<String, String> targets = new LinkedHashMap<>();
        if (arg.has("keys") && !arg.isNull("keys")) {
            JSONArray keys = arg.getJSONArray("keys");
            for (int i = 0; i < keys.length(); i++) {
                String key = keys.optString(i, null);
                if (key != null && !key.isEmpty()) targets.put(ns + ":" + key, null);
            }
        } else {
            String key = arg.optString("key", null);
            if (key == null || key.isEmpty()) return error("no key");
            targets.put(ns + ":" + key, null);
        }
        if (targets.isEmpty()) return error("nothing to delete");
        return writeAll(cr, targets);
    }

    /** Dumps one namespace as key -&gt; value. Equivalent to the shell's {@code settings list}. */
    private static String list(JSONObject arg) throws Exception {
        ContentResolver cr = resolver();
        if (cr == null) return error("no context");
        String ns = ns(arg, NS_SYSTEM);
        if (!validNs(ns)) return error("unknown namespace: " + ns);
        JSONObject values = new JSONObject();
        Cursor c = null;
        try {
            c = cr.query(uri(ns),
                    new String[]{Settings.NameValueTable.NAME, Settings.NameValueTable.VALUE},
                    null, null, null);
            if (c == null) return error("settings provider returned no cursor");
            while (c.moveToNext()) {
                String key = c.getString(0);
                if (key == null) continue;
                putNullable(values, key, c.getString(1));
            }
        } finally {
            if (c != null) c.close();
        }
        JSONObject out = ok();
        out.put("ns", ns);
        out.put("values", values);
        return out.toString();
    }

    // ------------------------------------------------------------------ helpers

    /** Applies a batch of "ns:key" -&gt; value writes and reports per-key rejections. */
    private static String writeAll(ContentResolver cr, Map<String, String> targets) throws Exception {
        JSONArray failed = new JSONArray();
        int count = 0;
        for (Map.Entry<String, String> e : targets.entrySet()) {
            String qualified = e.getKey();
            int colon = qualified.indexOf(':');
            String ns = qualified.substring(0, colon);
            String key = qualified.substring(colon + 1);
            if (!validNs(ns) || !putString(cr, ns, key, e.getValue())) {
                failed.put(qualified);
            } else {
                count++;
            }
        }
        JSONObject out = ok();
        out.put("count", count);
        if (failed.length() > 0) {
            out.put("ok", false);
            out.put("failed", failed);
            out.put("error", "write rejected for " + failed.length() + " key(s)");
        }
        return out.toString();
    }

    private static ContentResolver resolver() {
        Context ctx = context();
        return ctx == null ? null : ctx.getContentResolver();
    }

    /** The injected provider context, else the running application (SystemUI or the module). */
    private static Context context() {
        Context c = context;
        if (c != null) return c;
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object app = thread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
            // No application in this process; the caller gets {"ok":false,"error":"no context"}.
        }
        return null;
    }

    private static JSONObject parse(String json) throws Exception {
        if (json == null) return new JSONObject();
        String text = json.trim();
        return text.isEmpty() ? new JSONObject() : new JSONObject(text);
    }

    private static String ns(JSONObject arg, String dflt) {
        String ns = arg.optString("ns", dflt);
        ns = ns == null ? dflt : ns.trim().toLowerCase(Locale.ROOT);
        return ns.isEmpty() ? dflt : ns;
    }

    private static boolean validNs(String ns) {
        return NS_SYSTEM.equals(ns) || NS_SECURE.equals(ns) || NS_GLOBAL.equals(ns);
    }

    private static Uri uri(String ns) {
        if (NS_SECURE.equals(ns)) return Settings.Secure.CONTENT_URI;
        if (NS_GLOBAL.equals(ns)) return Settings.Global.CONTENT_URI;
        return Settings.System.CONTENT_URI;
    }

    private static String getString(ContentResolver cr, String ns, String key) {
        if (NS_SECURE.equals(ns)) return Settings.Secure.getString(cr, key);
        if (NS_GLOBAL.equals(ns)) return Settings.Global.getString(cr, key);
        return Settings.System.getString(cr, key);
    }

    private static boolean putString(ContentResolver cr, String ns, String key, String value) {
        if (NS_SECURE.equals(ns)) return Settings.Secure.putString(cr, key, value);
        if (NS_GLOBAL.equals(ns)) return Settings.Global.putString(cr, key, value);
        return Settings.System.putString(cr, key, value);
    }

    private static void putNullable(JSONObject out, String key, String value) throws Exception {
        out.put(key, value == null ? JSONObject.NULL : value);
    }

    private static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }

    private static String error(String message) {
        try {
            return new JSONObject().put("ok", false)
                    .put("error", message == null ? "" : message).toString();
        } catch (Throwable ignored) {
            return "{\"ok\":false,\"error\":\"unprintable\"}";
        }
    }
}
