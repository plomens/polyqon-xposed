// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.Locale;
import org.json.JSONObject;

public final class QonnectChannel {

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

    private static final String TAG = "PolyQonQonnectChannel";
    private static final String PREFIX = "qonnect.";

    private QonnectChannel() {
    }

    private static String dispatchJson(String action, String argJson) {
        try {
            JSONObject args = parse(argJson);
            String a = normalize(action);
            if (a.equals("status")) return status(args);
            if (a.equals("adb-on") || a.equals("adbon") || a.equals("enable") || a.equals("on")) {
                return adbSet(true, args);
            }
            if (a.equals("adb-off") || a.equals("adboff") || a.equals("disable") || a.equals("off")) {
                return adbSet(false, args);
            }
            return error("unknown qonnect action: " + action);
        } catch (Throwable t) {
            Log.w(TAG, "dispatch " + action + " failed", t);
            return error(describe(t));
        }
    }

    private static String normalize(String action) {
        String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (a.startsWith(PREFIX)) a = a.substring(PREFIX.length());
        return a;
    }

    private static JSONObject parse(String json) {
        if (json == null || json.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(json);
        } catch (Throwable t) {
            Log.w(TAG, "argument is not a JSON object: " + json);
            return new JSONObject();
        }
    }

    private static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }

    private static String error(String message) {
        try {
            return new JSONObject().put("ok", false)
                    .put("error", message == null ? "unknown error" : message).toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"json failure\"}";
        }
    }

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

    private static Context context() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThread.getMethod("currentApplication");
            Object app = currentApplication.invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> appGlobals = Class.forName("android.app.AppGlobals");
            Method getInitialApplication = appGlobals.getMethod("getInitialApplication");
            Object app = getInitialApplication.invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static JSONObject statusJson(Context ctx) throws Exception {
        String address = null;
        try {
            WifiManager wifi = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiInfo info = wifi == null ? null : wifi.getConnectionInfo();
            int ip = info == null ? 0 : info.getIpAddress();
            if (ip != 0) {
                address = String.format(Locale.US, "%d.%d.%d.%d",
                        ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
            }
        } catch (Throwable ignored) {
        }
        String wireless = null;
        try {
            wireless = Settings.Global.getString(ctx.getContentResolver(), "adb_wifi_enabled");
        } catch (Throwable ignored) {
        }
        String adbEnabled = null;
        try {
            adbEnabled = Settings.Global.getString(ctx.getContentResolver(), "adb_enabled");
        } catch (Throwable ignored) {
        }
        String port = systemProperty("service.adb.tcp.port");
        JSONObject out = ok();
        out.put("wifiAddress", address == null ? JSONObject.NULL : address);
        out.put("wirelessAdb", wireless == null ? JSONObject.NULL : "1".equals(wireless));
        out.put("adbEnabled", adbEnabled == null ? JSONObject.NULL : "1".equals(adbEnabled));
        out.put("port", port == null || port.isEmpty() ? JSONObject.NULL : port);
        return out;
    }

    private static String status(JSONObject args) throws Exception {
        Context ctx = context();
        if (ctx == null) return error("no context");
        return statusJson(ctx).toString();
    }

    private static String adbSet(boolean on, JSONObject args) throws Exception {
        Context ctx = context();
        if (ctx == null) return error("no context");
        boolean globalOk = false;
        try {
            globalOk = Settings.Global.putInt(ctx.getContentResolver(), "adb_wifi_enabled", on ? 1 : 0);
        } catch (Throwable t) {
            return error(describe(t));
        }
        if (on) {
            try { systemPropertySet("service.adb.tcp.port", "5555"); } catch (Throwable ignored) {}
        }
        JSONObject out = statusJson(ctx);
        out.put("requested", on);
        out.put("applied", globalOk);
        return out.toString();
    }

    private static String systemProperty(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void systemPropertySet(String key, String value) throws Exception {
        Class<?> sp = Class.forName("android.os.SystemProperties");
        Method set = sp.getMethod("set", String.class, String.class);
        set.invoke(null, key, value);
    }
}
