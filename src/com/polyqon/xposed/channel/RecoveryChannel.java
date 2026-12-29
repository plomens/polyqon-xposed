// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.Context;
import android.content.om.OverlayInfo;
import android.content.om.OverlayManager;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONObject;

/**
 * Recovery family of the module channel: crash guard state, the recovery tab,
 * overlay shutdown after a crash, PENDING markers and legacy guard cleanup.
 *
 * <p><b>Wire contract.</b> {@code ConfigProvider.call(method, arg)} with
 * {@code method = "recovery.<action>"} and {@code arg} a JSON object; the reply
 * Bundle carries {@code json} = this class's return value,
 * {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}. The shared
 * registrar is not part of this file; the exact line it needs is in
 * {@code Google Play/PolyQon Play/channel-notes/recovery.md}.
 *
 * <p><b>What this file may do.</b> Framework APIs only (OverlayManager,
 * Settings, File, Process, ActivityThread reflection) - never
 * Runtime/ProcessBuilder/su. Everything a normal process cannot reach is
 * reported as an honest per-step result instead of being faked: {@code /data/adb}
 * is root-owned, so the engine root helper (or SystemUI's own device-protected
 * directory) owns those writes.
 *
 * <p>Nothing here throws: every entry is wrapped and a failure is a JSON reply.
 */
public final class RecoveryChannel {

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

    /** Provider method prefix; {@code recovery.status}, {@code recovery.panic}, ... */
    public static final String FAMILY = "recovery";

    private static final String TAG = "PolyQonRecovery";

    // ---- paths, each mirrored from the code that defined it -----------------
    /** Pending-change marker: app.js:439. */
    private static final String PENDING = "/data/adb/polyqon/PENDING";
    /** Stale overlay marker: app.js:628. */
    private static final String PENDING_OVERLAY = "/data/local/tmp/polyqon-pending-overlay";
    /** Saved-theme dir/files: app.js:520-521, 5538. */
    private static final String THEME_DIR = "/data/local/tmp/polyqon-theme";
    private static final String THEME_ENABLED = THEME_DIR + "/enabled";
    /** Fallback config file: Config.java:12. */
    private static final String CONFIG_FILE = "/data/local/tmp/polyqon-xposed.conf";
    /** Legacy guard module: app.js:523, 536, 628. */
    private static final String GUARD_MODULE = "/data/adb/modules/polyqon_guard";
    /** Crash-guard state and the boot-guard rollback request: CrashGuard.java:30, 38. */
    private static final String CRASH_STATE = "/data/user_de/0/com.android.systemui/polyqon-hooks.state";
    private static final String ROLLBACK_REQUEST = "/data/local/tmp/polyqon-rollback-request";
    /** Safety watchdog state: SafetyWatchdog.java:49. */
    private static final String SAFETY_STATE = "/data/user_de/0/com.android.systemui/polyqon-safety.state";

    /**
     * PENDING marker the engine can actually write: SystemUI owns its
     * device-protected directory (the same one CrashGuard and SafetyWatchdog
     * already use), while {@code /data/adb/polyqon} stays the canonical path for
     * the root helper. The Play engine writes this one and reads both.
     */
    private static final String PENDING_FALLBACK = "/data/user_de/0/com.android.systemui/polyqon-pending";

    /**
     * Overlay identifiers to switch off. The first two are the engine's current
     * overlays (RroEngine.java:32-33, owner com.android.systemui); the last
     * three are the legacy shell-owned ones from app.js:469.
     */
    private static final String[] OVERLAYS = {
            "com.android.systemui:polyqon.res.systemui",
            "com.android.systemui:polyqon.res.android",
            "com.android.shell:PolyQonSystem",
            "com.android.shell:PolyQonSystemUI",
            "com.android.shell:PolyQonGradient"
    };

    // Mirrors of CrashGuard.java:46-48. The channel is in a different package, so
    // the guard's private constants cannot be imported; keep these in step.
    private static final long GUARD_WINDOW_MS = 10 * 60 * 1000L;
    private static final int GUARD_MAX_STARTS = 4;

    private RecoveryChannel() {
    }

    // ------------------------------------------------------------------ entry

    /**
     * One recovery request. {@code action} is the provider method
     * ({@code "recovery.status"}); a bare {@code "status"} is accepted too.
     *
     * @return {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}.
     */
    private static String dispatchJson(String action, String argJson) {
        try {
            JSONObject arg = parse(argJson);
            if (arg == null) return error("arg is not a JSON object: " + argJson).toString();

            String name = action == null ? "" : action.trim();
            int dot = name.indexOf('.');
            if (dot >= 0 && FAMILY.equals(name.substring(0, dot))) name = name.substring(dot + 1);

            if ("status".equals(name)) return status(arg).toString();
            if ("panic".equals(name)) return panic(arg).toString();
            if ("disarm".equals(name)) return disarm(arg).toString();
            if ("cleanup-legacy".equals(name)) return cleanupLegacy(arg).toString();
            if ("pending".equals(name)) return pending(arg).toString();
            if ("guard".equals(name)) return guard(arg).toString();
            return error("unknown recovery action: " + action).toString();
        } catch (Throwable t) {
            return error(cause(t)).toString();
        }
    }

    // ---------------------------------------------------------------- actions

    /**
     * Read-only recovery state (app.js:5528-5564). Never changes anything.
     */
    private static JSONObject status(JSONObject arg) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        File guard = new File(GUARD_MODULE);
        out.put("guard_module", guard.isDirectory());
        out.put("guard_module_path", GUARD_MODULE);
        out.put("crash_guard", crashGuard());
        out.put("safety", safety());
        JSONObject pending = new JSONObject();
        pending.put("canonical", markerState(PENDING));
        pending.put("fallback", markerState(PENDING_FALLBACK));
        out.put("pending", pending);
        out.put("saved_theme", new File(THEME_ENABLED).isFile());
        out.put("systemui", systemUi());
        out.put("selinux", selinux());
        out.put("safe_mode", configValue("safe_mode", "false"));
        out.put("force", configValue("force", "false"));
        return out;
    }

    /**
     * The panic path (app.js:5565-5577, writePanicScript at 465-478): overlays
     * off, pending marker cleared. SELinux is only reported, never written (the
     * Play build is not allowed to change it), and the restart is left to the
     * app's {@code restart.systemui} request because a process cannot restart
     * itself in the middle of a provider call.
     */
    private static JSONObject panic(JSONObject arg) throws Exception {
        JSONObject out = new JSONObject();
        JSONObject overlays = disableOverlays();
        out.put("overlays", overlays);
        JSONObject pending = clearPendingMarkers();
        out.put("pending", pending);
        out.put("selinux", selinux());
        out.put("restart", "needed");
        boolean ok = overlays.optBoolean("ok", false) && pending.optBoolean("ok", false);
        out.put("ok", ok);
        if (!ok) out.put("error", "panic ran partially: see overlays/pending");
        return out;
    }

    /**
     * The emergency kill (app.js:509-533 writeKillScript, 597-616 emergencyKill):
     * overlays off, safe_mode=true, theme files and markers removed. Paths under
     * /data/adb are listed for the engine root helper instead of pretending a
     * non-root process removed them.
     */
    private static JSONObject disarm(JSONObject arg) throws Exception {
        JSONObject out = new JSONObject();
        JSONObject overlays = disableOverlays();
        out.put("overlays", overlays);

        JSONObject config = writeConfigKey("safe_mode", "true");
        out.put("safe_mode", config);

        out.put("pending", clearPendingMarkers());

        JSONObject theme = new JSONObject();
        theme.put("enabled", deletePath(THEME_ENABLED));
        int removed = 0;
        File dir = new File(THEME_DIR);
        String[] names = dir.list();
        if (names != null) {
            for (String name : names) {
                if (!name.endsWith(".xml") && !name.endsWith(".png")) continue;
                if (deletePath(new File(dir, name).getAbsolutePath()).optBoolean("ok", false)) removed++;
            }
        }
        theme.put("removed_files", removed);
        out.put("theme", theme);

        out.put("guard_module", deletePath(GUARD_MODULE));

        JSONObject rootHelper = new JSONObject();
        rootHelper.put("/data/adb/modules/polyqon_bootanim", "engine root helper");
        rootHelper.put("/data/adb/polyqon_bootanim", "engine root helper");
        rootHelper.put("/data/adb/polyqon", "engine root helper");
        out.put("root_helper", rootHelper);

        out.put("selinux", selinux());   // read-only: the Play build never changes it
        out.put("restart", "needed");
        boolean ok = overlays.optBoolean("ok", false) && config.optBoolean("ok", false);
        out.put("ok", ok);
        if (!ok) out.put("error", "disarm ran partially: see overlays/safe_mode");
        return out;
    }

    /**
     * Legacy guard cleanup (app.js:624-629 installGuard, called from the
     * recovery tab at 5587-5598). There is no guard module any more; this only
     * removes what an older build left behind.
     */
    private static JSONObject cleanupLegacy(JSONObject arg) throws Exception {
        JSONObject out = new JSONObject();
        JSONObject guard = deletePath(GUARD_MODULE);
        out.put("guard_module", guard);
        JSONObject stale = deletePath(PENDING_OVERLAY);
        out.put("pending_overlay", stale);
        out.put("ok", guard.optBoolean("ok", false) && stale.optBoolean("ok", false));
        if (!out.optBoolean("ok", false)) out.put("error", "legacy leftovers could not all be removed from this process");
        return out;
    }

    /**
     * PENDING marker (app.js:632-637 writePending/clearPending). {@code op}:
     * {@code status}, {@code begin} (alias {@code set}), {@code clear}.
     */
    private static JSONObject pending(JSONObject arg) throws Exception {
        String op = arg.optString("op", "status");
        if ("status".equals(op)) {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("canonical", markerState(PENDING));
            out.put("fallback", markerState(PENDING_FALLBACK));
            return out;
        }
        if ("begin".equals(op) || "set".equals(op)) {
            JSONObject out = new JSONObject();
            JSONObject canonical = writeMarker(PENDING);
            out.put("canonical", canonical);
            if (canonical.optBoolean("ok", false)) {
                out.put("ok", true);
                out.put("marker", PENDING);
                return out;
            }
            JSONObject fallback = writeMarker(PENDING_FALLBACK);
            out.put("fallback", fallback);
            boolean ok = fallback.optBoolean("ok", false);
            out.put("ok", ok);
            out.put("marker", ok ? PENDING_FALLBACK : "");
            if (!ok) out.put("error", "no writable marker path from this process");
            return out;
        }
        if ("clear".equals(op)) {
            JSONObject out = clearPendingMarkers();
            if (!out.optBoolean("ok", false)) out.put("error", "a marker could not be removed from this process");
            return out;
        }
        return error("unknown pending op: " + op);
    }

    /**
     * Crash guard surface. {@code op}: {@code status} (read), {@code rearm}
     * (delete the start counter, CrashGuard.java:24-25), {@code recover}
     * (overlays off, theme key cleared, markers removed - the crash-watch
     * actions from app.js:726-748 that do not need a detached shell).
     */
    private static JSONObject guard(JSONObject arg) throws Exception {
        String op = arg.optString("op", "status");
        if ("status".equals(op)) {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("crash_guard", crashGuard());
            out.put("safety", safety());
            out.put("overlays", overlayInfos());
            return out;
        }
        if ("rearm".equals(op)) {
            JSONObject out = new JSONObject();
            JSONObject crash = deletePath(CRASH_STATE);
            out.put("crash_state", crash);
            out.put("ok", crash.optBoolean("ok", false));
            if (!out.optBoolean("ok", false)) out.put("error", "crash guard counter is not removable from this process");
            return out;
        }
        if ("recover".equals(op)) {
            JSONObject out = new JSONObject();
            JSONObject overlays = disableOverlays();
            out.put("overlays", overlays);
            out.put("theme_key", clearThemeCustomizationKey());
            out.put("pending", clearPendingMarkers());
            out.put("restart", "needed");
            boolean ok = overlays.optBoolean("ok", false);
            out.put("ok", ok);
            if (!ok) out.put("error", "overlays could not all be disabled: see overlays");
            return out;
        }
        return error("unknown guard op: " + op);
    }

    // ----------------------------------------------------------- overlay work

    /**
     * Disables every PolyQon overlay by name through OverlayManager. SystemUI
     * holds CHANGE_OVERLAY_PACKAGES (RroEngine.java:12-20); from any other
     * process each refusal is reported per overlay.
     */
    private static JSONObject disableOverlays() {
        JSONObject out = new JSONObject();
        try {
            Context context = context();
            if (context == null) return error("no context");
            OverlayManager manager = context.getSystemService(OverlayManager.class);
            if (manager == null) return error("no OverlayManager service");

            Method setEnabled = manager.getClass()
                    .getMethod("setEnabled", String.class, boolean.class, UserHandle.class);
            JSONObject per = new JSONObject();
            int disabled = 0;
            int failed = 0;
            for (String name : OVERLAYS) {
                try {
                    setEnabled.invoke(manager, name, false, Process.myUserHandle());
                    per.put(name, "off");
                    disabled++;
                } catch (Throwable t) {
                    per.put(name, cause(t));
                    failed++;
                }
            }
            out.put("disabled", disabled);
            out.put("failed", failed);
            out.put("overlays", per);
            out.put("ok", failed == 0);
            if (failed > 0) out.put("error", failed + " overlay(s) refused");
        } catch (Throwable t) {
            return error(cause(t));
        }
        return out;
    }

    /** Enabled state of the PolyQon overlays, read through the public OverlayManager list. */
    private static JSONObject overlayInfos() {
        JSONObject out = new JSONObject();
        try {
            Context context = context();
            if (context == null) return error("no context");
            OverlayManager manager = context.getSystemService(OverlayManager.class);
            if (manager == null) return error("no OverlayManager service");
            JSONObject targets = new JSONObject();
            for (String target : new String[]{"com.android.systemui", "android"}) {
                JSONObject entries = new JSONObject();
                List<OverlayInfo> infos = manager.getOverlayInfosForTarget(target);
                if (infos != null) {
                    for (OverlayInfo info : infos) {
                        if (info == null) continue;
                        String name = info.getOverlayName();
                        if (name == null) continue;
                        if (!name.startsWith("polyqon.") && !name.startsWith("PolyQon")) continue;
                        entries.put(name, enabled(info));
                    }
                }
                targets.put(target, entries);
            }
            out.put("targets", targets);
            out.put("ok", true);
        } catch (Throwable t) {
            return error(cause(t));
        }
        return out;
    }

    /** OverlayInfo.isEnabled is hidden from the SDK; null when reflection is refused. */
    private static Object enabled(OverlayInfo info) {
        try {
            Method method = info.getClass().getMethod("isEnabled");
            Object value = method.invoke(info);
            if (value instanceof Boolean) return value;
        } catch (Throwable ignored) {
        }
        return JSONObject.NULL;
    }

    /**
     * {@code settings delete secure theme_customization_overlay_packages}
     * (app.js:738) through the public Settings API; SystemUI holds
     * WRITE_SECURE_SETTINGS.
     */
    private static JSONObject clearThemeCustomizationKey() throws Exception {
        JSONObject out = new JSONObject();
        out.put("key", "theme_customization_overlay_packages");
        try {
            Context context = context();
            if (context == null) return error("no context");
            boolean done = Settings.Secure.putString(context.getContentResolver(),
                    "theme_customization_overlay_packages", null);
            out.put("ok", done);
            if (!done) out.put("error", "Settings refused the delete");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", cause(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    // ------------------------------------------------------------ marker work

    private static JSONObject clearPendingMarkers() throws Exception {
        JSONObject out = new JSONObject();
        JSONObject canonical = deletePath(PENDING);
        JSONObject fallback = deletePath(PENDING_FALLBACK);
        out.put("canonical", canonical);
        out.put("fallback", fallback);
        out.put("ok", canonical.optBoolean("ok", false) && fallback.optBoolean("ok", false));
        return out;
    }

    private static JSONObject markerState(String path) {
        JSONObject out = new JSONObject();
        try {
            File file = new File(path);
            out.put("path", path);
            boolean present = file.isFile();
            out.put("present", present);
            if (present) {
                out.put("stamp", readText(path));
            }
            File parent = file.getParentFile();
            out.put("parent_reachable", parent != null && parent.canExecute());
        } catch (Throwable t) {
            try {
                out.put("error", cause(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static JSONObject writeMarker(String path) {
        JSONObject out = new JSONObject();
        try {
            out.put("path", path);
            File file = new File(path);
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                out.put("ok", false);
                out.put("error", "cannot create " + parent);
                return out;
            }
            String stamp = String.valueOf(System.currentTimeMillis() / 1000L);
            try (FileOutputStream stream = new FileOutputStream(file, false)) {
                stream.write(stamp.getBytes(StandardCharsets.UTF_8));
            }
            out.put("ok", true);
            out.put("stamp", stamp);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", cause(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /**
     * Deletes one path and says exactly what happened. When the parent directory
     * is not traversable a missing file is <em>unknown</em>, not removed, so
     * {@code ok} stays false instead of claiming a stale marker is gone.
     */
    private static JSONObject deletePath(String path) {
        JSONObject out = new JSONObject();
        try {
            out.put("path", path);
            File file = new File(path);
            if (!file.exists()) {
                File parent = file.getParentFile();
                boolean reachable = parent == null || parent.canExecute();
                out.put("removed", false);
                out.put("ok", reachable);
                if (!reachable) out.put("error", "parent not accessible: cannot tell whether the file exists");
                return out;
            }
            boolean removed = file.delete();
            out.put("removed", removed);
            out.put("ok", removed || !file.exists());
            if (!removed) out.put("error", "delete refused");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", cause(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    // -------------------------------------------------------------- state read

    private static JSONObject crashGuard() {
        JSONObject out = new JSONObject();
        try {
            String text = readText(CRASH_STATE);
            out.put("path", CRASH_STATE);
            out.put("readable", text != null);
            if (text != null) {
                String[] parts = text.trim().split("\\s+");
                long last = parts.length > 0 ? parseLong(parts[0], 0L) : 0L;
                int starts = parts.length > 1 ? (int) parseLong(parts[1], 0L) : 0;
                out.put("last_start_ms", last);
                out.put("starts", starts);
                out.put("window_ms", GUARD_WINDOW_MS);
                out.put("max_starts", GUARD_MAX_STARTS);
                out.put("blocked", starts > GUARD_MAX_STARTS
                        && System.currentTimeMillis() - last <= GUARD_WINDOW_MS);
            }
        } catch (Throwable t) {
            try {
                out.put("error", cause(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static JSONObject safety() {
        JSONObject out = new JSONObject();
        try {
            String text = readText(SAFETY_STATE);
            out.put("path", SAFETY_STATE);
            out.put("readable", text != null);
            if (text != null) {
                long deadline = parseLong(value(text, "deadline"), 0L);
                out.put("state", value(text, "state"));
                out.put("reason", value(text, "reason"));
                out.put("deadline_ms", deadline);
                out.put("remaining_ms", Math.max(0L, deadline - System.currentTimeMillis()));
            }
        } catch (Throwable t) {
            try {
                out.put("error", cause(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static JSONObject systemUi() {
        JSONObject out = new JSONObject();
        try {
            Context context = context();
            String pkg = context == null ? "" : context.getPackageName();
            out.put("process", pkg);
            boolean self = "com.android.systemui".equals(pkg);
            out.put("from_systemui", self);
            if (self) {
                out.put("pid", Process.myPid());
                out.put("running", true);
            } else {
                // From another process SystemUI's liveness is not knowable without
                // a privileged query; say so rather than guess.
                out.put("pid", JSONObject.NULL);
                out.put("running", JSONObject.NULL);
            }
        } catch (Throwable t) {
            try {
                out.put("error", cause(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** Enforcing/Permissive, read-only: reflection on android.os.SELinux, then the sysfs file. */
    private static Object selinux() {
        try {
            Class<?> selinux = Class.forName("android.os.SELinux");
            Method enforced = selinux.getMethod("isSELinuxEnforced");
            Object value = enforced.invoke(null);
            if (value instanceof Boolean) return ((Boolean) value) ? "Enforcing" : "Permissive";
        } catch (Throwable ignored) {
        }
        String text = readText("/sys/fs/selinux/enforce");
        if (text != null) return "1".equals(text.trim()) ? "Enforcing" : "Permissive";
        return "unknown";
    }

    // -------------------------------------------------------------- file work

    private static String configValue(String key, String fallback) {
        try {
            String text = readText(CONFIG_FILE);
            if (text == null) return fallback;
            for (String line : text.split("\n")) {
                int eq = line.indexOf('=');
                if (eq > 0 && line.substring(0, eq).trim().equals(key)) return line.substring(eq + 1).trim();
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static JSONObject writeConfigKey(String key, String value) {
        JSONObject out = new JSONObject();
        try {
            out.put("key", key);
            out.put("value", value);
            String text = readText(CONFIG_FILE);
            if (text == null) {
                out.put("ok", false);
                out.put("error", "config not readable");
                return out;
            }
            StringBuilder body = new StringBuilder(text.length() + 32);
            boolean replaced = false;
            for (String line : text.split("\n")) {
                int eq = line.indexOf('=');
                if (eq > 0 && line.substring(0, eq).trim().equals(key)) {
                    if (!replaced) {
                        body.append(key).append('=').append(value).append('\n');
                        replaced = true;
                    }
                    continue;
                }
                body.append(line).append('\n');
            }
            if (!replaced) body.append(key).append('=').append(value).append('\n');
            boolean ok = writeAtomic(CONFIG_FILE, body.toString());
            out.put("ok", ok);
            if (!ok) out.put("error", "could not write " + CONFIG_FILE);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", cause(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static boolean writeAtomic(String path, String text) throws Exception {
        File target = new File(path);
        File parent = target.getParentFile();
        if (parent == null) return false;
        if (!parent.isDirectory() && !parent.mkdirs()) return false;
        File temp = new File(parent, target.getName() + ".polyqon-new");
        try (FileOutputStream out = new FileOutputStream(temp, false)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        if (!temp.renameTo(target)) {
            temp.delete();
            return false;
        }
        // The app is a different uid and has always read this file
        // (app.js:525 chmods it world-readable after the kill script writes it).
        target.setReadable(true, false);
        return true;
    }

    private static String readText(String path) {
        try (FileInputStream in = new FileInputStream(path)) {
            long length = new File(path).length();
            byte[] buffer = new byte[(int) Math.min(length, 64 * 1024L)];
            int read = in.read(buffer);
            if (read <= 0) return "";
            return new String(buffer, 0, read, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ utils

    /** The process Context, however late the class is first used (SafetyWatchdog.java:482-491). */
    private static Context context() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object app = thread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return ((Context) app).getApplicationContext();
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static JSONObject parse(String json) {
        if (json == null || json.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(json);
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject error(String message) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", message == null ? "" : message);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String cause(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    private static String value(String text, String key) {
        try {
            if (text == null) return "";
            for (String line : text.split("\n")) {
                int eq = line.indexOf('=');
                if (eq > 0 && line.substring(0, eq).trim().equals(key)) return line.substring(eq + 1).trim();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }
}
