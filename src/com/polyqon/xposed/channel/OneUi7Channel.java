// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.UserHandle;
import com.polyqon.xposed.Config;
import com.polyqon.xposed.Prefs;
import com.polyqon.xposed.XLog;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One UI 7 mode - the module side of the {@code oneui7} channel family.
 *
 * <p>The old pipeline (app.js 7518-7641) was a shell script: it merged sixteen
 * One UI 7 keys into {@code /data/local/tmp/polyqon-xposed.conf}, wrote a
 * SELinux rule into the boot module and patched it live with ksud, fabricated
 * and enabled three theme overlays plus every per-app overlay, edited the boot
 * module's service.sh and killed SystemUI. This class does the same job with
 * framework APIs only:
 * <ul>
 *   <li>the keys go through the configuration transport ({@link Prefs}, the
 *       framework remote store with the file fallback) - the hooks read them
 *       live, so no restart is needed;</li>
 *   <li>PolyQon overlays that already exist are enabled/disabled through
 *       {@code OverlayManager} (SystemUI holds CHANGE_OVERLAY_PACKAGES, see
 *       RroEngine); fabrication from staged XML stays in the theme/apply
 *       channel;</li>
 *   <li>no SELinux change, no boot-module write, no process kill: the remote
 *       preferences listener re-applies live and the module loads with
 *       SystemUI on every boot anyway.</li>
 * </ul>
 *
 * <p>Wire contract: {@code dispatch(action, argJson)} returns the JSON string
 * the provider puts under {@code Bundle} key {@code "json"}. It never throws.
 */
public final class OneUi7Channel {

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

    public static final String FAMILY = "oneui7";

    /**
     * The sixteen keys oneUi7Steady() inserts when missing (app.js 7532-7542).
     * Order and values are copied verbatim: the user's stored value always wins.
     */
    private static final String[][] DEFAULTS = {
            {"qs_columns_portrait", "5"}, {"qs_rows_portrait", "3"},
            {"qs_columns_landscape", "8"}, {"qs_rows_landscape", "2"},
            {"qs_tile_radius", "22"}, {"qs_alpha", "80"},
            {"qs_tile_color", "#232b3d"}, {"qs_tile_active_color", "#2f4fe0"},
            {"qs_icon_color", "#ffffff"}, {"qs_label_color", "#f2f5ff"},
            {"shade_color", "#141926"}, {"shade_alpha", "80"},
            {"brightness_color", "#2f4fe0"}, {"brightness_track_color", "#232b3d"},
            {"brightness_thumb_color", "#ffffff"},
            {"slider_gradient_stops", "#2f4fe0-#7b61ff"}
    };

    /** Stops.parse splits on "-" only, so a comma value is silently dropped (app.js 7568). */
    private static final String[] GRADIENT_KEYS = {
            "slider_gradient_stops", "clock_gradient_stops", "ls_clock_gradient_stops"
    };

    private static final String KEY_ON = "oneui7";
    private static final String KEY_NOTIF_CARD = "notif_card_7_draw";

    /** The two legacy artefacts the old state reader OR'ed together (app.js 10332-10336). */
    private static final String LEGACY_STEADY = "/data/local/tmp/polyqon-oneui7.sh";
    private static final String LEGACY_RULE = "/data/adb/modules/polyqon_bootanim/sepolicy.rule";

    /** How long a call may wait for the framework to hand the module its service. */
    private static final long BIND_WAIT_MS = 1500L;

    private static final Object STORE_LOCK = new Object();
    private static XposedService xposedService;
    private static boolean listenerRegistered;

    private OneUi7Channel() {
    }

    // ------------------------------------------------------------------ entry

    /**
     * @param action  {@code get}, {@code set} (alias {@code apply}); when empty,
     *                the {@code op} field of {@code argJson} is used
     * @param argJson JSON object, e.g. {@code {"on":true}} for set
     * @return JSON reply, {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}
     */
    private static String dispatchJson(String action, String argJson) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            JSONObject args = parse(argJson);
            String name = action == null ? "" : action.trim();
            if (name.isEmpty()) name = args.optString("op", "").trim();
            if ("get".equals(name)) return get(out);
            // The plan names the op "set" (2.3, G27); the family brief shows
            // "oneui7.apply" as the example method. Both spellings arrive here.
            if ("set".equals(name) || "apply".equals(name)) return set(out, args);
            return error(out, "unknown action: " + name);
        } catch (Throwable t) {
            return error(out, String.valueOf(unwrap(t)));
        }
    }

    // -------------------------------------------------------------------- get

    /**
     * Replaces the three shell readers (app.js 208-227, 10331-10342 and the
     * inline read at 10408-10414). One truth: the {@code oneui7} key in the
     * configuration transport. An explicit value - true or false - wins; the
     * legacy script/rule check only runs when the key was never written, so a
     * deliberate off cannot be overridden by leftovers from an old install.
     */
    private static String get(JSONObject out) throws Exception {
        String flag = readKey(KEY_ON);
        boolean steady = exists(LEGACY_STEADY);
        boolean rule = exists(LEGACY_RULE);
        boolean on = flag == null ? (steady || rule) : isTrue(flag);
        int present = 0;
        for (String[] pair : DEFAULTS) {
            String value = readKey(pair[0]);
            if (value != null && !value.isEmpty()) present++;
        }
        out.put("ok", true);
        out.put("family", FAMILY);
        out.put("action", "get");
        out.put("on", on);
        out.put("source", source());
        out.put("legacySteadyScript", steady);
        out.put("legacySepolicyRule", rule);
        out.put("keysPresent", present);
        out.put("keysTotal", DEFAULTS.length);
        out.put("notifCard7Draw", isTrue(readKey(KEY_NOTIF_CARD)));
        return out.toString();
    }

    // -------------------------------------------------------------------- set

    /**
     * The whole on/off pipeline of oneUi7Script() + oneUi7Steady()
     * (app.js 7549-7641) rebuilt on the module side.
     */
    private static String set(JSONObject out, JSONObject args) throws Exception {
        Boolean requested = boolArg(args, "on", "enabled");
        if (requested == null) return error(out, "missing boolean 'on'");
        boolean enable = requested;
        int written = 0;
        int gradients = 0;
        int removed = 0;

        if (enable) {
            // 1. the One UI 7 keys - only where missing, so the user's values win
            for (String[] pair : DEFAULTS) {
                String current = readKey(pair[0]);
                if (current != null && !current.isEmpty()) continue;
                if (writeKey(pair[0], pair[1])) written++;
            }
            // 2. One UI 7 draws notification cards itself: opt in explicitly
            if (!isTrue(readKey(KEY_NOTIF_CARD)) && writeKey(KEY_NOTIF_CARD, "true")) written++;
            // 3. gradients: the module parses only "-", so a comma value is dropped
            for (String key : GRADIENT_KEYS) {
                String current = readKey(key);
                if (current == null || current.indexOf(',') < 0) continue;
                if (writeKey(key, current.replace(',', '-'))) gradients++;
            }
            // 4. the mode marker
            if (!isTrue(readKey(KEY_ON)) && writeKey(KEY_ON, "true")) written++;
        } else {
            // Written false instead of deleted: with the key gone the legacy
            // script/rule check above would report the mode back as on.
            if (isTrue(readKey(KEY_ON)) && writeKey(KEY_ON, "false")) written++;
            if (readKey(KEY_NOTIF_CARD) != null && writeKey(KEY_NOTIF_CARD, null)) removed++;
        }

        out.put("ok", true);
        out.put("family", FAMILY);
        out.put("action", "set");
        out.put("on", enable);
        out.put("keysWritten", written);
        out.put("gradientsNormalised", gradients);
        out.put("keysRemoved", removed);
        out.put("overlays", overlays(enable));
        out.put("restartRequired", false);
        out.put("notes", notes(enable));
        return out.toString();
    }

    /** Steps the shell did that the Play module deliberately does not do, and why. */
    private static JSONArray notes(boolean enable) {
        JSONArray notes = new JSONArray();
        if (enable) {
            notes.put("selinux: the sepolicy.rule write and the four ksud sepolicy patches are root-only and belong to the engine install; the remote store needs no SELinux rule (there is no world-readable config file).");
            notes.put("boot re-attach: not written - the module loads with SystemUI on every boot.");
            notes.put("restart: not requested - the remote prefs listener re-applies live, no SystemUI kill.");
            notes.put("overlay fabrication: the theme/apply channel fabricates from staged XML; this channel only enables/disables existing PolyQon overlays.");
        } else {
            notes.put("oneui7 is written false, not deleted: the legacy file checks would otherwise report the mode back as on.");
            notes.put("engine files (/data/local/tmp scripts, sepolicy.rule, service.sh line) are engine-owned; nothing is deleted from here.");
            notes.put("restart: not requested - the remote prefs listener re-applies live.");
        }
        return notes;
    }

    // --------------------------------------------------------------- overlays

    /**
     * The overlay half of oneUi7Steady()/oneUi7Script(false) (app.js 7575-7588,
     * 7598-7601): enable or disable every PolyQon overlay that is registered,
     * including the per-app ones (pq_app_*). Uses the same hidden
     * OverlayManagerTransaction path as RroEngine, because that is the one
     * verified to work from SystemUI.
     */
    private static JSONObject overlays(boolean enable) {
        JSONObject out = new JSONObject();
        int seen = 0;
        int changed = 0;
        int failed = 0;
        String lastError = "";
        try {
            Context context = hostContext();
            if (context == null) {
                out.put("error", "no host context");
                return out;
            }
            Object manager = context.getSystemService(Context.OVERLAY_SERVICE);
            if (manager == null) {
                out.put("error", "no OverlayManager service");
                return out;
            }
            Class<?> managerClass = Class.forName("android.content.om.OverlayManager");
            Class<?> infoClass = Class.forName("android.content.om.OverlayInfo");
            Class<?> identifierClass = Class.forName("android.content.om.OverlayIdentifier");
            Class<?> transactionClass = Class.forName("android.content.om.OverlayManagerTransaction");
            Class<?> builderClass = Class.forName("android.content.om.OverlayManagerTransaction$Builder");

            Method getAll;
            try {
                getAll = managerClass.getMethod("getAllOverlays", int.class);
            } catch (Throwable noArgForm) {
                getAll = managerClass.getMethod("getAllOverlays");
            }
            Method getIdentifier = infoClass.getMethod("getOverlayIdentifier");
            Method getTarget = infoClass.getMethod("getTargetPackageName");
            Method getOverlayName = infoClass.getMethod("getOverlayName");
            Constructor<?> builderCtor = builderClass.getConstructor();
            Method txSetEnabled = builderClass.getMethod("setEnabled",
                    identifierClass, boolean.class, int.class);
            Method txBuild = builderClass.getMethod("build");
            Method commit = managerClass.getMethod("commit", transactionClass);

            List<?> all = getAll.getParameterCount() == 0
                    ? (List<?>) getAll.invoke(manager)
                    : (List<?>) getAll.invoke(manager, 0);
            if (all != null) {
                for (Object info : all) {
                    if (info == null || !ours(info, getIdentifier, getTarget, getOverlayName)) continue;
                    seen++;
                    try {
                        Object identifier = getIdentifier.invoke(info);
                        Object builder = builderCtor.newInstance();
                        txSetEnabled.invoke(builder, identifier, enable, 0);
                        commit.invoke(manager, txBuild.invoke(builder));
                        changed++;
                    } catch (Throwable t) {
                        failed++;
                        lastError = String.valueOf(unwrap(t));
                    }
                }
            }
        } catch (Throwable t) {
            lastError = String.valueOf(unwrap(t));
        }
        try {
            out.put("seen", seen);
            out.put(enable ? "enabled" : "disabled", changed);
            out.put("failed", failed);
            if (!lastError.isEmpty()) out.put("error", lastError);
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** True for an overlay this module owns: PolyQon names or a per-app pq_app_* overlay. */
    private static boolean ours(Object info, Method getIdentifier, Method getTarget, Method getOverlayName) {
        try {
            String haystack = getIdentifier.invoke(info) + " " + getTarget.invoke(info) + " " + getOverlayName.invoke(info);
            String lower = haystack.toLowerCase(Locale.US);
            return lower.contains("polyqon") || lower.contains("pq_app_");
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------- config access

    /**
     * Reads one key exactly the way the hooks do: {@link Config#get} (file
     * first, then the remote store in a hooked process), then the framework
     * store directly when this call runs in the module app process.
     */
    private static String readKey(String key) {
        try {
            String value = Config.get(key, null);
            if (value != null) return value;
        } catch (Throwable ignored) {
        }
        try {
            SharedPreferences store = remoteStore();
            if (store != null) return store.getString(key, null);
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Writes one key into the configuration transport. In a hooked process
     * {@link Prefs#put} updates the live store (a null value removes the key);
     * in the module app process the same framework store is reached through
     * the IXposedService binder, exactly like ConfigProvider does.
     */
    private static boolean writeKey(String key, String value) {
        try {
            if (Prefs.put(key, value)) return true;
        } catch (Throwable ignored) {
        }
        try {
            SharedPreferences store = remoteStore();
            if (store == null) return false;
            SharedPreferences.Editor editor = store.edit();
            if (value == null) editor.remove(key);
            else editor.putString(key, value);
            return editor.commit();
        } catch (Throwable t) {
            XLog.once("oneui7:write:" + key, "[PolyQon] oneui7 write " + key + ": " + t);
            return false;
        }
    }

    /** The framework store for the module app process; null in a hooked process (Prefs is used there). */
    private static SharedPreferences remoteStore() {
        if (Prefs.available()) return null;
        XposedService service = awaitService();
        if (service == null) return null;
        try {
            return service.getRemotePreferences(Prefs.STORE);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Bounded wait for the framework binder, same contract as ConfigProvider.awaitService(). */
    private static XposedService awaitService() {
        synchronized (STORE_LOCK) {
            if (!listenerRegistered) {
                listenerRegistered = true;
                try {
                    XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                        @Override
                        public void onServiceBind(XposedService service) {
                            synchronized (STORE_LOCK) {
                                xposedService = service;
                                STORE_LOCK.notifyAll();
                            }
                        }

                        @Override
                        public void onServiceDied(XposedService dead) {
                            synchronized (STORE_LOCK) {
                                if (xposedService == dead) xposedService = null;
                                STORE_LOCK.notifyAll();
                            }
                        }
                    });
                } catch (Throwable t) {
                    XLog.once("oneui7:service", "[PolyQon] oneui7 service listener: " + t);
                }
            }
            if (xposedService != null) return xposedService;
            long deadline = System.currentTimeMillis() + BIND_WAIT_MS;
            while (xposedService == null) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    STORE_LOCK.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return xposedService;
        }
    }

    /** Where the value in force comes from, for the state reply. */
    private static String source() {
        try {
            if (Prefs.available() || xposedService != null) return "remote:" + Prefs.STORE;
            String file = Config.source();
            if (file != null && !file.isEmpty()) return file;
        } catch (Throwable ignored) {
        }
        return "defaults";
    }

    /**
     * The running application context. In the hooked process that is SystemUI
     * (which holds CHANGE_OVERLAY_PACKAGES); in the module app process it is the
     * module's own application. Reflective so this file needs no hidden-class
     * import.
     */
    private static Context hostContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object application = activityThread.getMethod("currentApplication").invoke(null);
            if (application instanceof Context) return (Context) application;
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---------------------------------------------------------------- helpers

    private static JSONObject parse(String argJson) {
        if (argJson == null || argJson.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(argJson);
        } catch (Throwable t) {
            throw new IllegalArgumentException("bad arg JSON: " + t);
        }
    }

    private static Boolean boolArg(JSONObject args, String... names) {
        for (String name : names) {
            if (!args.has(name)) continue;
            Object value = args.opt(name);
            if (value instanceof Boolean) return (Boolean) value;
            if (value instanceof Number) return ((Number) value).intValue() != 0;
            if (value instanceof String) {
                String text = ((String) value).trim();
                if ("true".equalsIgnoreCase(text) || "1".equals(text) || "on".equalsIgnoreCase(text)) return Boolean.TRUE;
                if ("false".equalsIgnoreCase(text) || "0".equals(text) || "off".equalsIgnoreCase(text)) return Boolean.FALSE;
            }
        }
        return null;
    }

    /** Same value set as Config.getBoolean. */
    private static boolean isTrue(String value) {
        if (value == null) return false;
        String text = value.trim();
        return "true".equalsIgnoreCase(text) || "1".equals(text)
                || "yes".equalsIgnoreCase(text) || "on".equalsIgnoreCase(text);
    }

    private static boolean exists(String path) {
        try {
            return new java.io.File(path).exists();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String error(JSONObject out, String message) {
        try {
            out.put("ok", false);
            out.put("family", FAMILY);
            out.put("error", message == null ? "unknown error" : message);
        } catch (Throwable ignored) {
        }
        return out.toString();
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return cause;
    }
}
