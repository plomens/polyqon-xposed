// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import java.lang.reflect.Method;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Module side of the {@code display} channel family.
 *
 * <p>Wire contract (fixed): the app calls
 * {@code ConfigProvider.call("<family>.<action>", argJson)} and receives a
 * {@code Bundle} whose {@code json} key holds {@code {"ok":true,...}} or
 * {@code {"ok":false,"error":"..."}}. {@link #dispatch(String, String)} is the
 * whole module side of that contract for this family: it parses the JSON,
 * performs the framework call and returns the reply string. The shared
 * registrar in {@code ConfigProvider} only routes {@code display.*} here; it is
 * not edited by this file.
 *
 * <p>Nothing in this class shells out - there is no process spawn at all.
 * Every privileged effect goes through a framework API, and each one is
 * permission-checked and fails with an honest error instead of throwing.
 *
 * <p><b>Actions.</b>
 * <ul>
 *   <li>{@code display.get} - read-only snapshot: every display (id, name,
 *       state, rotation, active and supported modes, size, density), the
 *       global density/rotation/refresh state, brightness, auto-rotate,
 *       refresh-rate settings, screen-off timeout and the per-display config
 *       ({@code display_target}, {@code cover_screen}).</li>
 *   <li>{@code display.brightness-get} - current brightness as raw 0..255 and
 *       percent, plus the auto/manual mode.</li>
 *   <li>{@code display.brightness-set} - {@code {"percent":1..100}} (or
 *       {@code {"level":0..255}}): {@link DisplayManager#setBrightness} when the
 *       process holds the display power permission, otherwise
 *       {@link Settings.System} when the app has been granted
 *       {@code WRITE_SETTINGS}. Never silently pretends it worked.</li>
 * </ul>
 *
 * <p>Actions are accepted with or without the {@code display.} prefix, so the
 * registrar may pass either the full method name or the bare action.
 */
public final class DisplayChannel {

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

    private static final String TAG = "PolyQonDisplayChannel";
    private static final String PREFIX = "display.";

    /** Config keys owned by the app's Screens card, mirrored for diagnostics. */
    private static final String KEY_DISPLAY_TARGET = "display_target";
    private static final String KEY_COVER_SCREEN = "cover_screen";

    private DisplayChannel() {
    }

    /**
     * Entry point called by the shared {@code ConfigProvider} registrar.
     *
     * @param action  {@code "display.<action>"} or just {@code "<action>"}
     * @param argJson JSON object argument, may be null/empty
     * @return the JSON reply the provider puts under the {@code json} key
     */
    private static String dispatchJson(String action, String argJson) {
        String act = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (act.startsWith(PREFIX)) act = act.substring(PREFIX.length());
        JSONObject arg = parse(argJson);
        try {
            switch (act) {
                case "get":
                    return get(arg);
                case "brightness-get":
                    return brightnessGet();
                case "brightness-set":
                    return brightnessSet(arg);
                default:
                    return error("unknown display action: " + action);
            }
        } catch (Throwable t) {
            Log.w(TAG, "dispatch " + action + " failed", t);
            return error(String.valueOf(t));
        }
    }

    // ------------------------------------------------------------------- get

    private static String get(JSONObject arg) throws Exception {
        JSONObject out = ok();

        JSONObject device = new JSONObject();
        device.put("manufacturer", safe(Build.MANUFACTURER));
        device.put("brand", safe(Build.BRAND));
        device.put("model", safe(Build.MODEL));
        device.put("device", safe(Build.DEVICE));
        device.put("sdk", Build.VERSION.SDK_INT);
        device.put("release", safe(Build.VERSION.RELEASE));
        device.put("samsung", isSamsung());
        device.put("oneui", oneUiRaw());
        out.put("device", device);

        Context ctx = context();
        if (ctx == null) {
            // Read-only metrics still answer without a context; nothing that
            // needs a ContentResolver or DisplayManager does.
            DisplayMetrics metrics = Resources.getSystem().getDisplayMetrics();
            out.put("densityDpi", metrics.densityDpi);
            out.put("density", number(metrics.density));
            out.put("widthPx", metrics.widthPixels);
            out.put("heightPx", metrics.heightPixels);
            out.put("displays", new JSONArray());
            return out.toString();
        }

        Configuration config = ctx.getResources().getConfiguration();
        out.put("densityDpi", config.densityDpi);
        out.put("screenWidthDp", config.screenWidthDp);
        out.put("screenHeightDp", config.screenHeightDp);

        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        JSONArray displays = new JSONArray();
        if (dm != null) {
            Display[] all = dm.getDisplays();
            if (all != null) {
                for (Display display : all) displays.put(displayJson(display));
            }
            Display def = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (def != null) {
                out.put("rotation", def.getRotation());
                out.put("rotationDegrees", def.getRotation() * 90);
                out.put("refreshRate", number(def.getRefreshRate()));
                Display.Mode mode = def.getMode();
                if (mode != null) {
                    out.put("widthPx", mode.getPhysicalWidth());
                    out.put("heightPx", mode.getPhysicalHeight());
                }
            }
        }
        out.put("displays", displays);

        JSONObject brightness = brightnessJson(ctx);
        if (brightness != null) out.put("brightness", brightness);

        ContentResolver cr = ctx.getContentResolver();
        out.put("autoRotate", Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, -1));
        out.put("userRotation", Settings.System.getInt(cr, Settings.System.USER_ROTATION, -1));
        out.put("screenOffTimeoutMs", Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, -1));
        out.put("peakRefreshRate", settingFloat(cr, "peak_refresh_rate"));
        out.put("minRefreshRate", settingFloat(cr, "min_refresh_rate"));

        // The per-display routing the module applies hooks with (Config.java:
        // displayTarget()/targetMatches()). Read from the same two keys the
        // app writes through `put`, so the note can prove the round trip.
        out.put("displayTarget", configValue(KEY_DISPLAY_TARGET, "both"));
        out.put("coverScreen", configValue(KEY_COVER_SCREEN, ""));
        return out.toString();
    }

    // ------------------------------------------------------------- brightness

    private static String brightnessGet() throws Exception {
        Context ctx = context();
        if (ctx == null) return error("no context in this process");
        JSONObject out = ok();
        JSONObject brightness = brightnessJson(ctx);
        if (brightness != null) {
            for (java.util.Iterator<String> it = brightness.keys(); it.hasNext(); ) {
                String key = it.next();
                out.put(key, brightness.get(key));
            }
        }
        return out.toString();
    }

    /**
     * Sets the screen brightness. Two framework paths, in this order:
     * <ol>
     *   <li>{@code DisplayManager.setBrightness(displayId, 0..1)} - the API
     *       behind {@code cmd display set-brightness}; needs the system's
     *       display-power permission, so it only answers in a privileged
     *       process.</li>
     *   <li>{@code Settings.System.SCREEN_BRIGHTNESS} (0..255) - needs the
     *       user-granted {@code WRITE_SETTINGS} app-op. Auto-brightness is
     *       switched to manual first so the value actually sticks, exactly the
     *       way the platform does it.</li>
     * </ol>
     */
    private static String brightnessSet(JSONObject arg) throws Exception {
        Context ctx = context();
        if (ctx == null) return error("no context in this process");

        int percent;
        try {
            if (arg.has("percent")) {
                percent = (int) Math.round(arg.getDouble("percent"));
            } else if (arg.has("level")) {
                int level = Math.max(0, Math.min(255, arg.getInt("level")));
                percent = (int) Math.round(level * 100.0 / 255.0);
            } else {
                return error("missing percent (1..100) or level (0..255)");
            }
        } catch (Throwable t) {
            return error("bad brightness argument: " + t);
        }
        percent = Math.max(1, Math.min(100, percent));
        int raw = Math.max(1, Math.min(255, Math.round(percent * 255f / 100f)));

        String path = null;
        if (setBrightnessViaDisplayManager(ctx, percent / 100f)) path = "displaymanager";
        if (path == null && Settings.System.canWrite(ctx)) {
            ContentResolver cr = ctx.getContentResolver();
            try {
                if (Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                        == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                }
                if (Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, raw)) {
                    path = "settings";
                }
            } catch (Throwable t) {
                Log.w(TAG, "settings brightness write failed", t);
            }
        }
        if (path == null) {
            return error("brightness not writable here: grant WRITE_SETTINGS to the PolyQon app"
                    + " or run the engine in SystemUI");
        }
        JSONObject out = ok();
        out.put("percent", percent);
        out.put("raw", raw);
        out.put("path", path);
        return out.toString();
    }

    private static boolean setBrightnessViaDisplayManager(Context ctx, float fraction) {
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return false;
            Method set = DisplayManager.class.getMethod("setBrightness", int.class, float.class);
            set.invoke(dm, Display.DEFAULT_DISPLAY, fraction);
            return true;
        } catch (Throwable t) {
            // SecurityException is the normal answer for an unprivileged caller.
            return false;
        }
    }

    /**
     * Reads the live brightness level (0..1) when the framework exposes it.
     * {@code DisplayManager.getBrightness(int)} is a system API, so the call
     * is reflective and a failure simply means "not available".
     */
    private static Double displayManagerBrightness(Context ctx) {
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return null;
            Method get = DisplayManager.class.getMethod("getBrightness", int.class);
            Object value = get.invoke(dm, Display.DEFAULT_DISPLAY);
            if (value instanceof Float) {
                float f = (Float) value;
                if (!Float.isNaN(f) && !Float.isInfinite(f) && f >= 0f) return (double) f;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static JSONObject brightnessJson(Context ctx) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        int raw = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1);
        int mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0);
        JSONObject out = new JSONObject();
        out.put("raw", raw);
        out.put("percent", raw < 0 ? -1 : Math.round(Math.max(0, Math.min(255, raw)) * 100f / 255f));
        out.put("mode", mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                ? "automatic" : "manual");
        Double level = displayManagerBrightness(ctx);
        if (level != null) out.put("level", number(level));
        return out;
    }

    // ---------------------------------------------------------------- helpers

    private static JSONObject displayJson(Display display) throws Exception {
        JSONObject out = new JSONObject();
        out.put("id", display.getDisplayId());
        out.put("name", safe(display.getName()));
        out.put("state", stateName(display.getState()));
        out.put("rotation", display.getRotation());
        out.put("rotationDegrees", display.getRotation() * 90);
        out.put("refreshRate", number(display.getRefreshRate()));
        Display.Mode mode = display.getMode();
        if (mode != null) out.put("mode", modeJson(mode));
        JSONArray modes = new JSONArray();
        Display.Mode[] supported = display.getSupportedModes();
        if (supported != null) {
            for (Display.Mode m : supported) modes.put(modeJson(m));
        }
        out.put("modes", modes);
        try {
            DisplayMetrics metrics = new DisplayMetrics();
            display.getRealMetrics(metrics);
            out.put("widthPx", metrics.widthPixels);
            out.put("heightPx", metrics.heightPixels);
            out.put("densityDpi", metrics.densityDpi);
            out.put("density", number(metrics.density));
            out.put("widthDp", metrics.density > 0
                    ? Math.round(metrics.widthPixels / metrics.density) : -1);
        } catch (Throwable t) {
            // getRealMetrics is deprecated but present on every supported API.
        }
        return out;
    }

    private static JSONObject modeJson(Display.Mode mode) throws Exception {
        JSONObject out = new JSONObject();
        out.put("id", mode.getModeId());
        out.put("width", mode.getPhysicalWidth());
        out.put("height", mode.getPhysicalHeight());
        out.put("refreshRate", number(mode.getRefreshRate()));
        return out;
    }

    private static String stateName(int state) {
        switch (state) {
            case Display.STATE_OFF: return "off";
            case Display.STATE_ON: return "on";
            case Display.STATE_DOZE: return "doze";
            case Display.STATE_DOZE_SUSPEND: return "doze-suspend";
            case Display.STATE_VR: return "vr";
            case Display.STATE_ON_SUSPEND: return "on-suspend";
            default: return state == Display.STATE_UNKNOWN ? "unknown" : String.valueOf(state);
        }
    }

    /**
     * The provider's process context. The registrar has no Context parameter in
     * the fixed dispatch signature, so it is resolved from the process itself;
     * both lookups are hidden API and both are guarded.
     */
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

    private static double number(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return 0d;
        return Math.round(value * 1000d) / 1000d;
    }

    private static double settingFloat(ContentResolver cr, String key) {
        try {
            return number(Settings.System.getFloat(cr, key, -1f));
        } catch (Throwable t) {
            return -1d;
        }
    }

    private static boolean isSamsung() {
        String manufacturer = Build.MANUFACTURER;
        return manufacturer != null
                && manufacturer.toLowerCase(Locale.ROOT).contains("samsung");
    }

    /** {@code ro.build.version.oneui} as shipped ("80500" or "8.5"), "" if absent. */
    private static String oneUiRaw() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Method get = systemProperties.getMethod("get", String.class);
            Object value = get.invoke(null, "ro.build.version.oneui");
            return value instanceof String ? (String) value : "";
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Reads one key from the framework's remote store the module already reads
     * in its hooked processes ({@code Prefs.STORE = "polyqon"}). Returns the
     * fallback when the store or the key is absent.
     */
    private static String configValue(String key, String fallback) {
        try {
            Class<?> prefs = Class.forName("com.polyqon.xposed.Prefs");
            Method get = prefs.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            if (value instanceof String && !((String) value).isEmpty()) return (String) value;
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
