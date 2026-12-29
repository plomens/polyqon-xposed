// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.Context;
import android.media.AudioManager;
import android.os.Bundle;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.Locale;
import org.json.JSONObject;

public final class MediaChannel {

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

    private static final String TAG = "PolyQonMediaChannel";
    private static final String PREFIX = "media.";

    private MediaChannel() {
    }

    private static String dispatchJson(String action, String argJson) {
        try {
            JSONObject args = parse(argJson);
            String a = normalize(action);
            if (a.equals("volume-get") || a.equals("volume_get") || a.equals("get") || a.equals("status")) {
                return volumeGet(args);
            }
            if (a.equals("volume-set") || a.equals("volume_set") || a.equals("set") || a.equals("volume")) {
                return volumeSet(args);
            }
            return error("unknown media action: " + action);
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
            java.lang.reflect.Method currentApplication = activityThread.getMethod("currentApplication");
            Object app = currentApplication.invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> appGlobals = Class.forName("android.app.AppGlobals");
            java.lang.reflect.Method getInitialApplication = appGlobals.getMethod("getInitialApplication");
            Object app = getInitialApplication.invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int streamOf(JSONObject args) {
        if (args == null) return AudioManager.STREAM_MUSIC;
        if (args.has("stream")) {
            Object v = args.opt("stream");
            if (v instanceof Number) return ((Number) v).intValue();
            String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
            try { return Integer.parseInt(s); } catch (Throwable ignored) {}
            if (s.equals("voice") || s.equals("voice_call") || s.equals("call")) return AudioManager.STREAM_VOICE_CALL;
            if (s.equals("system")) return AudioManager.STREAM_SYSTEM;
            if (s.equals("ring") || s.equals("ringtone")) return AudioManager.STREAM_RING;
            if (s.equals("music") || s.equals("media")) return AudioManager.STREAM_MUSIC;
            if (s.equals("alarm")) return AudioManager.STREAM_ALARM;
            if (s.equals("notification") || s.equals("notif")) return AudioManager.STREAM_NOTIFICATION;
            if (s.equals("dtmf")) return AudioManager.STREAM_DTMF;
        }
        return AudioManager.STREAM_MUSIC;
    }

    private static String volumeGet(JSONObject args) throws Exception {
        Context ctx = context();
        if (ctx == null) return error("no context");
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return error("no AudioManager");
        int stream = streamOf(args);
        int index = am.getStreamVolume(stream);
        int max = am.getStreamMaxVolume(stream);
        JSONObject out = ok();
        out.put("stream", stream);
        out.put("index", index);
        out.put("max", max);
        double percent = (max > 0) ? (index * 100.0 / max) : 0.0;
        out.put("percent", Math.round(percent * 10.0) / 10.0);
        out.put("muted", am.isStreamMute(stream));
        return out.toString();
    }

    private static String volumeSet(JSONObject args) throws Exception {
        Context ctx = context();
        if (ctx == null) return error("no context");
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return error("no AudioManager");
        int stream = streamOf(args);
        int max = am.getStreamMaxVolume(stream);
        int flags = 0;
        if (args != null && args.has("flags")) {
            try { flags = args.getInt("flags"); } catch (Throwable ignored) {}
        }
        if (args != null && args.has("mute")) {
            boolean mute = args.optBoolean("mute", false);
            if (mute) am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, flags);
            else am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, flags);
            return volumeGet(args);
        }
        int target;
        if (args != null && args.has("percent")) {
            double p = args.optDouble("percent", 0.0);
            if (p < 0) p = 0; if (p > 100) p = 100;
            target = (int) Math.round(p / 100.0 * max);
        } else if (args != null && (args.has("level") || args.has("volume") || args.has("index") || args.has("value"))) {
            int raw = 0;
            if (args.has("level")) raw = args.optInt("level", 0);
            else if (args.has("volume")) raw = args.optInt("volume", 0);
            else if (args.has("index")) raw = args.optInt("index", 0);
            else if (args.has("value")) raw = args.optInt("value", 0);
            target = raw;
        } else {
            return error("E_BAD_ARGS: missing level or percent");
        }
        if (target < 0) target = 0;
        if (target > max) target = max;
        am.setStreamVolume(stream, target, flags);
        return volumeGet(args);
    }
}
