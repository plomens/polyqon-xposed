// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import com.polyqon.xposed.channel.ApplyChannel;
import com.polyqon.xposed.channel.AutomationChannel;
import com.polyqon.xposed.channel.BootChannel;
import com.polyqon.xposed.channel.DisplayChannel;
import com.polyqon.xposed.channel.MediaChannel;
import com.polyqon.xposed.channel.NotifChannel;
import com.polyqon.xposed.channel.OneUi7Channel;
import com.polyqon.xposed.channel.OverlayChannel;
import com.polyqon.xposed.channel.QonnectChannel;
import com.polyqon.xposed.channel.RecoveryChannel;
import com.polyqon.xposed.channel.RestartChannel;
import com.polyqon.xposed.channel.SettingsChannel;
import com.polyqon.xposed.channel.StateChannel;
import com.polyqon.xposed.channel.ThemeChannel;
import com.polyqon.xposed.channel.WindowChannel;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.security.MessageDigest;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Write end of the configuration transport.
 *
 * <p><b>Why this lives in the module APK and not in the PolyQon app.</b> A
 * remote-preferences store is owned by the Xposed framework and namespaced by
 * the <em>module's</em> package: Vector's daemon resolves the caller's uid to a
 * registered module and keys the rows by that module's package name
 * ({@code ModuleAppService.requestRemotePreferences} →
 * {@code PreferenceStore.getModulePrefs(module.packageName, …)}). It also only
 * delivers the {@code IXposedService} binder to a process whose package is an
 * enabled module, through a provider at {@code <package>.XposedService}. A
 * separate app package therefore cannot write {@code com.polyqon.xposed}'s
 * group — it would get no binder, and even with one would write its own
 * namespace. So the writer runs here, in the module's own app process, and the
 * PolyQon app calls it over this provider.
 *
 * <p><b>Auth without a new permission.</b> The provider is exported (the app is
 * a different package), but every call is checked against this APK's own signing
 * certificate; both PolyQon APKs ship from the same key, so only PolyQon can
 * write. No {@code <permission>} is declared and no {@code uses-permission} is
 * added.
 *
 * <p><b>Protocol.</b> All calls are {@link ContentResolver#call} on
 * {@code content://com.polyqon.xposed.prefs/config}: {@code put} (arg = JSON
 * object of key → string), {@code delete} (arg = JSON array of keys),
 * {@code status} (returns what is bound). Values stay strings, exactly as they
 * are in the file schema, so no key or type changes.
 */
public final class ConfigProvider extends ContentProvider {

    public static final String AUTHORITY = "com.polyqon.xposed.prefs";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY + "/config");

    /** Provider method names; the app mirrors these in ConfigBridge. */
    public static final String METHOD_PUT = "put";
    public static final String METHOD_DELETE = "delete";
    public static final String METHOD_CLEAR = "clear";
    public static final String METHOD_STATUS = "status";

    private static final String TAG = "PolyQonConfigProvider";

    /** How long a call may wait for the framework to hand over its service. */
    private static final long BIND_WAIT_MS = 1500L;

    private static final Object LOCK = new Object();
    private static volatile XposedService service;
    private static volatile String bindState = "not registered";

    /**
     * Builds the full family table advertised by {@code state.capabilities}
     * (PROTOCOL.md section 5): all 17 family prefixes mapped to the action
     * lists their channel classes actually handle. media/qonnect have no
     * channel class in this build, so they carry empty lists.
     */
    private static JSONObject advertisedFamilies() {
        JSONObject families = new JSONObject();
        try {
            families.put("get", new JSONArray(Arrays.asList("keys")));
            families.put("state", new JSONArray(Arrays.asList("capabilities", "engine", "hooks", "heartbeat", "oneui7", "selinux", "boot", "overlays", "get")));
            families.put("overlay", new JSONArray(Arrays.asList("list", "lookup", "fabricate", "enable", "disable", "disable-all", "probe")));
            families.put("theme", new JSONArray(Arrays.asList("get", "set", "stage", "persist", "preview", "gradient", "app-apply", "app-preview", "app-remove", "mark-enabled", "clean", "clear-files", "wallpaper", "qonnect-status")));
            families.put("apply", new JSONArray(Arrays.asList("begin", "clear", "run", "theme", "result", "confirm", "rollback", "status", "fabricate", "enable", "mark-enabled", "disable", "preview", "tweaks", "tweaks-read", "heartbeat", "restart-request", "reconcile")));
            families.put("recovery", new JSONArray(Arrays.asList("status", "panic", "disarm", "cleanup-legacy", "pending", "guard")));
            families.put("settings", new JSONArray(Arrays.asList("get", "read", "put", "write", "delete", "list")));
            families.put("boot", new JSONArray(Arrays.asList("status", "verify", "install", "restore", "remove")));
            families.put("automation", new JSONArray(Arrays.asList("watch", "start", "stop", "status", "notif-history", "notif-clear", "catch", "catch-clear", "app-tokens", "app-apply", "app-preview", "app-remove")));
            families.put("media", new JSONArray());
            families.put("display", new JSONArray(Arrays.asList("get", "brightness-get", "brightness-set")));
            families.put("notif", new JSONArray(Arrays.asList("history", "history-clear", "catch", "catch-clear")));
            families.put("window", new JSONArray(Arrays.asList("navbar", "multistar", "edge", "lockscreen")));
            families.put("oneui7", new JSONArray(Arrays.asList("get", "set", "apply")));
            families.put("restart", new JSONArray(Arrays.asList("systemui", "restart", "reload")));
            families.put("wallpaper", new JSONArray(Arrays.asList("colors", "palette", "wallpaper")));
            families.put("qonnect", new JSONArray());
        } catch (Throwable t) {
            // ignore; partial table still advertised
        }
        return families;
    }

    @Override
    public boolean onCreate() {
        // Hand the module app's context to the channel families that need one,
        // exactly once. ContentProvider#getContext() is the application context,
        // never an activity, so nothing here can leak one.
        Context context = getContext();
        if (context != null) {
            SettingsChannel.setContext(context);
            StateChannel.setContext(context);
            AutomationChannel.attach(context);
            StateChannel.setFamilies(advertisedFamilies());
        }
        try {
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(XposedService bound) {
                    synchronized (LOCK) {
                        service = bound;
                        bindState = "bound";
                        LOCK.notifyAll();
                    }
                    Log.d(TAG, "service bound");
                }

                @Override
                public void onServiceDied(XposedService dead) {
                    synchronized (LOCK) {
                        if (service == dead) {
                            service = null;
                            bindState = "died";
                        }
                        LOCK.notifyAll();
                    }
                    Log.w(TAG, "service died");
                }
            });
            bindState = "registered";
        } catch (Throwable t) {
            bindState = "register failed: " + t;
            Log.w(TAG, "could not register the service listener", t);
        }
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        try {
            if (!callerTrusted()) {
                Log.w(TAG, "rejected call from uid " + Binder.getCallingUid());
                return reply(false, "untrusted caller", 0);
            }
            // Dotted methods are channel calls (PROTOCOL.md section 2): route
            // them before the framework-service wait, because the families work
            // in this process and do not need the Xposed service binder.
            int dot = method == null ? -1 : method.indexOf('.');
            if (dot > 0) {
                Bundle channel = channel(method.substring(0, dot), method.substring(dot + 1), arg);
                if (channel != null) return channel;
                return reply(false, "unknown method: " + method, 0);
            }
            if (METHOD_STATUS.equals(method)) {
                Bundle out = reply(service != null, bindState, 0);
                out.putBoolean("remote", service != null);
                out.putString("store", Prefs.STORE);
                return out;
            }
            XposedService bound = awaitService();
            if (bound == null) {
                // Fallback contract: the app keeps writing the file, the module
                // keeps reading it. Never throw at the app.
                return reply(false, "service unavailable: " + bindState, 0);
            }
            SharedPreferences prefs = bound.getRemotePreferences(Prefs.STORE);
            if (prefs == null) return reply(false, "framework returned no store", 0);
            if (METHOD_PUT.equals(method)) return put(prefs, arg);
            if (METHOD_DELETE.equals(method)) return delete(prefs, arg);
            if (METHOD_CLEAR.equals(method)) return clear(prefs);
            return reply(false, "unknown method: " + method, 0);
        } catch (Throwable t) {
            Log.w(TAG, "call " + method + " failed", t);
            return reply(false, String.valueOf(t), 0);
        }
    }

    /** One editor commit for the whole batch: a half-applied config is not a state. */
    private static Bundle put(SharedPreferences prefs, String json) {
        try {
            if (json == null) return reply(false, "no payload", 0);
            JSONObject object = new JSONObject(json);
            SharedPreferences.Editor editor = prefs.edit();
            int count = 0;
            for (java.util.Iterator<String> it = object.keys(); it.hasNext(); ) {
                String key = it.next();
                Object value = object.opt(key);
                if (key == null || key.isEmpty() || value == null) continue;
                editor.putString(key, String.valueOf(value));
                count++;
            }
            if (count == 0) return reply(true, "nothing to write", 0);
            boolean ok = editor.commit();
            return reply(ok, ok ? "written" : "commit failed", count);
        } catch (Throwable t) {
            Log.w(TAG, "put failed", t);
            return reply(false, String.valueOf(t), 0);
        }
    }

    private static Bundle delete(SharedPreferences prefs, String json) {
        try {
            if (json == null) return reply(false, "no payload", 0);
            org.json.JSONArray array = new org.json.JSONArray(json);
            SharedPreferences.Editor editor = prefs.edit();
            int count = 0;
            for (int i = 0; i < array.length(); i++) {
                String key = array.optString(i, null);
                if (key == null || key.isEmpty()) continue;
                editor.remove(key);
                count++;
            }
            if (count == 0) return reply(true, "nothing to delete", 0);
            boolean ok = editor.commit();
            return reply(ok, ok ? "deleted" : "commit failed", count);
        } catch (Throwable t) {
            Log.w(TAG, "delete failed", t);
            return reply(false, String.valueOf(t), 0);
        }
    }

    /** Empties the store. The framework turns this into a group delete. */
    private static Bundle clear(SharedPreferences prefs) {
        try {
            boolean ok = prefs.edit().clear().commit();
            return reply(ok, ok ? "cleared" : "commit failed", 0);
        } catch (Throwable t) {
            Log.w(TAG, "clear failed", t);
            return reply(false, String.valueOf(t), 0);
        }
    }

    /** Waits (bounded) for the framework's binder, which arrives asynchronously. */
    private static XposedService awaitService() {
        XposedService current = service;
        if (current != null) return current;
        long deadline = System.currentTimeMillis() + BIND_WAIT_MS;
        synchronized (LOCK) {
            while (service == null) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    LOCK.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return service;
        }
    }

    private static Bundle reply(boolean ok, String reason, int count) {
        Bundle out = new Bundle();
        out.putBoolean("ok", ok);
        out.putString("reason", reason == null ? "" : reason);
        out.putInt("count", count);
        return out;
    }

    // ---------------------------------------------------------------- channels

    /**
     * Routes one dotted method to its family (PROTOCOL.md section 8). Returns
     * null when the family is not one of the 17 protocol families, so the
     * caller keeps the legacy "unknown method" reply.
     */
    private static Bundle channel(String family, String action, String arg) {
        String args = argsOf(arg);
        switch (family) {
            case "get":
            case "state":
                return StateChannel.dispatch(action, args);
            case "overlay":
                return OverlayChannel.dispatch(action, args);
            case "theme":
                return ThemeChannel.dispatch(action, args);
            case "apply":
                return ApplyChannel.dispatch(action, args);
            case "recovery":
                return RecoveryChannel.dispatch(action, args);
            case "settings":
                return SettingsChannel.dispatch(action, args);
            case "boot":
                return BootChannel.dispatch(action, args);
            case "automation":
                return AutomationChannel.dispatch(action, args);
            case "display":
                return DisplayChannel.dispatch(action, args);
            case "notif":
                return NotifChannel.dispatch(action, args);
            case "window":
                return WindowChannel.dispatch(action, args);
            case "oneui7":
                return OneUi7Channel.dispatch(action, args);
            case "restart":
            case "wallpaper":
                return RestartChannel.dispatch(action, args);
            case "media":
                return MediaChannel.dispatch(action, args);
            case "qonnect":
                return QonnectChannel.dispatch(action, args);
            default:
                return null;
        }
    }

    /**
     * The channel envelope is {@code {"args":{...}}} (PROTOCOL.md section 3).
     * A flat object is passed through unchanged for callers that predate it;
     * a malformed payload is passed through so the family reports the parse
     * error in its own envelope.
     */
    private static String argsOf(String arg) {
        if (arg == null) return null;
        try {
            JSONObject object = new JSONObject(arg);
            JSONObject args = object.optJSONObject("args");
            return args == null ? arg : args.toString();
        } catch (Throwable t) {
            return arg;
        }
    }

    /**
     * A protocol family with no channel class in this build answers with the
     * fixed error envelope instead of pretending to work.
     */
    private static Bundle notShipped(String family, String action) {
        Bundle out = new Bundle();
        try {
            JSONObject json = new JSONObject();
            json.put("ok", false);
            json.put("error", "E_UNSUPPORTED");
            json.put("message", family + "." + action + " is not shipped in this module build");
            out.putString("json", json.toString());
        } catch (Throwable t) {
            out.putString("json", "{\"ok\":false,\"error\":\"E_UNSUPPORTED\"}");
        }
        return out;
    }

    // ------------------------------------------------------------------ caller

    /**
     * True when the caller is this APK (the wired processes do not call) or a
     * package signed with the same certificate. No permission is involved.
     */
    private boolean callerTrusted() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid()) return true;
        try {
            Context context = getContext();
            if (context == null) return false;
            String[] packages = context.getPackageManager().getPackagesForUid(uid);
            if (packages == null || packages.length == 0) return false;
            byte[] mine = digest(context, context.getPackageName());
            if (mine == null) return false;
            for (String name : packages) {
                byte[] theirs = digest(context, name);
                if (theirs != null && Arrays.equals(mine, theirs)) return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "signature check failed", t);
        }
        return false;
    }

    private static byte[] digest(Context context, String packageName) {
        try {
            PackageManager pm = context.getPackageManager();
            Signature[] signatures;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageInfo info = pm.getPackageInfo(packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo signing = info == null ? null : info.signingInfo;
                if (signing == null) return null;
                signatures = signing.hasMultipleSigners()
                        ? signing.getApkContentsSigners()
                        : signing.getSigningCertificateHistory();
            } else {
                PackageInfo info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
                signatures = info == null ? null : info.signatures;
            }
            if (signatures == null || signatures.length == 0) return null;
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return sha.digest(signatures[0].toByteArray());
        } catch (Throwable t) {
            return null;
        }
    }

    // --------------------------------------------------------------- unused API

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
