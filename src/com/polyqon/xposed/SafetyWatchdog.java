// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * The two safety nets beside {@link CrashGuard}: a 15 second dead-man's switch
 * and a 1-tap restore.
 *
 * <p>Why a dead-man's switch: a PolyQon apply can change something the user
 * cannot undo from a broken screen (a status-bar height that hides the shade
 * handle, a Settings key that kills the tiles). The app arms this watchdog right
 * before such a mutation; nobody confirms inside {@link #WINDOW_MS} — the phone
 * is unusable, or the user simply never tapped "Keep changes" — and the module
 * puts back the configuration it found when it was armed, using only files and
 * markers this module created itself.
 *
 * <p>State lives beside the crash guard, in the device-protected dir SystemUI
 * owns: {@code /data/user_de/0/com.android.systemui/polyqon-safety.state}, with
 * a copy in {@code /data/adb/polyqon_state/} because the app's root shell cannot
 * read another app's device-encrypted directory (the same reason
 * {@link Live} mirrors its heartbeat there).
 *
 * <p>Nothing in this class may throw into SystemUI: every public entry point is
 * wrapped, and a failure is a log line plus an honest state file, never a crash.
 *
 * <p>What it will never touch: Settings provider keys (we did not record their
 * previous values), the app's own data, or any path that is not in
 * {@link #MARKERS}, the config file it snapshotted, and its own state files.
 */
public final class SafetyWatchdog {

    private static final String TAG = "safety";

    /** How long an armed mutation may stay unconfirmed before it is reverted. */
    public static final long WINDOW_MS = 15 * 1000L;

    private static final long TICK_MS = 500L;

    /** State + mirror: SystemUI's device-encrypted dir, then the app-readable one. */
    private static final String STATE = "/data/user_de/0/com.android.systemui/polyqon-safety.state";
    private static final String MIRROR = "/data/adb/polyqon_state/polyqon-safety.state";

    /** The configuration as it was at arm time — the "last known good" state. */
    private static final String SNAPSHOT = "/data/user_de/0/com.android.systemui/polyqon-safety-rollback.conf";

    /**
     * Requests written by the app (root shell today, the IPC channel later) and
     * consumed once. {@code /data/local/tmp} is where the module already takes
     * orders from: see the intentional-restart marker in {@link CrashGuard}.
     */
    private static final String ARM_REQUEST = "/data/local/tmp/polyqon-safety-arm";
    private static final String CONFIRM_REQUEST = "/data/local/tmp/polyqon-safety-confirm";
    private static final String RESTORE_REQUEST = "/data/local/tmp/polyqon-safety-restore";

    /**
     * Every marker this module writes and may therefore remove again. The
     * crash-guard counter is added through {@link CrashGuard#statePath()}; the
     * overlays are ours by package name ({@link RroEngine#SUI_OVERLAY}).
     */
    private static final String[] MARKERS = {
            "/data/local/tmp/polyqon.intentional-restart",
            "/data/local/tmp/polyqon-rollback-request"
    };

    private static volatile boolean armed;
    private static volatile long armedAt;
    private static volatile long deadline;
    private static volatile String reason = "";
    private static volatile String snapshotPath = "";
    private static volatile boolean snapshotAvailable;
    private static volatile boolean serviceStarted;

    private SafetyWatchdog() {
    }

    // ---------------------------------------------------------------- arm/confirm

    /**
     * Starts (or extends) the 15 second countdown.
     *
     * <p>The snapshot is taken on the <em>first</em> arm of a window and kept: if
     * the app arms twice before confirming, the state to go back to is still the
     * one from before the first mutation, not the half-applied one.
     *
     * @return true when a configuration snapshot was captured; false means the
     *         countdown is running but expiry can only clear markers (the config
     *         was not readable, so there is nothing to put back).
     */
    public static boolean arm(String why) {
        try {
            boolean captured;
            synchronized (SafetyWatchdog.class) {
                if (armed) {
                    captured = snapshotAvailable;
                    XLog.info("[PolyQon] safety: re-armed (" + describe(why)
                            + "), window extended, keeping the original snapshot");
                } else {
                    reason = describe(why);
                    armedAt = System.currentTimeMillis();
                    snapshotAvailable = takeSnapshot();
                    captured = snapshotAvailable;
                    XLog.info("[PolyQon] safety: armed for " + (WINDOW_MS / 1000) + "s ("
                            + reason + "), snapshot="
                            + (snapshotAvailable ? snapshotPath : "(none — markers only)"));
                }
                deadline = System.currentTimeMillis() + WINDOW_MS;
                armed = true;
            }
            writeState("armed", "");
            StatusReport.note("safety=armed " + (WINDOW_MS / 1000) + "s reason=" + reason
                    + " snapshot=" + (captured ? "yes" : "no"));
            startService();
            return captured;
        } catch (Throwable t) {
            XLog.error(TAG + ":arm", "could not arm the dead-man's switch", t);
            return false;
        }
    }

    /** "Keep changes": drops the countdown and the snapshot it would have used. */
    public static void confirm() {
        try {
            boolean was;
            synchronized (SafetyWatchdog.class) {
                was = armed;
                armed = false;
                deadline = 0L;
            }
            if (!was) return;                       // already confirmed: idempotent
            // State first, snapshot second: if only one write can happen, the
            // next process must see "confirmed" and leave the config alone.
            writeState("confirmed", "");
            delete(SNAPSHOT);
            snapshotAvailable = false;
            XLog.info("[PolyQon] safety: changes confirmed, countdown cancelled");
            StatusReport.note("safety=confirmed");
        } catch (Throwable t) {
            XLog.error(TAG + ":confirm", "could not confirm", t);
        }
    }

    /** True while an unconfirmed mutation is counting down. */
    public static boolean armed() {
        return armed;
    }

    /** Milliseconds left on the countdown, 0 when nothing is armed. */
    public static long remainingMs() {
        try {
            return armed ? Math.max(0L, deadline - System.currentTimeMillis()) : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    // -------------------------------------------------------------------- restore

    /**
     * The 1-tap restore. Idempotent, safe to call at any time, and safe to call
     * when nothing was ever armed.
     *
     * <p>Order is reverse of the dependency chain the module builds: the
     * fabricated overlays come off first, then this module's own markers, then
     * the configuration keys — so nothing re-applies a value whose overlay or
     * marker is already gone.
     *
     * @return true when every step that had work to do succeeded.
     */
    public static boolean restoreAll() {
        StringBuilder did = new StringBuilder();
        boolean ok = true;
        try {
            ok &= overlaysOff(did);

            int markers = clearMarkers();
            did.append(did.length() > 0 ? ", " : "").append("markers=").append(markers);

            boolean reverted = false;
            if (snapshotAvailable && !snapshotPath.isEmpty()) {
                reverted = restoreSnapshot();
            }
            did.append(", snapshot=").append(reverted ? "reverted" : (snapshotAvailable ? "failed" : "none"));

            // Last, so it also wins over a snapshot that had safe_mode=true.
            boolean safe = clearSafeModeKey();
            did.append(", safe_mode=").append(safe ? "false" : "unset");
            ok &= safe;

            synchronized (SafetyWatchdog.class) {
                armed = false;
                deadline = 0L;
                snapshotAvailable = false;
            }
            delete(SNAPSHOT);
            writeState("restored", "ok=" + ok + "\nrestored=" + did);
            XLog.info("[PolyQon] safety: restore-all " + (ok ? "done" : "partial") + " (" + did + ")");
            StatusReport.note("safety=restore-all " + (ok ? "done" : "partial") + " " + did);
            flushReport();
            return ok;
        } catch (Throwable t) {
            XLog.error(TAG + ":restore", "restore-all failed", t);
            return false;
        }
    }

    // --------------------------------------------------------------------- wiring

    /**
     * Called once per SystemUI process at load. Starts the countdown thread and
     * picks up a deadline left behind by a process that died while armed — that
     * is the case the switch exists for: SystemUI crashed on the mutation, the
     * new process must still revert it.
     */
    public static void resume() {
        try {
            startService();
            String text = readText(STATE);
            if (text == null || text.isEmpty()) text = readText(MIRROR);
            if (text == null || text.isEmpty()) return;
            if (!"armed".equals(value(text, "state"))) return;

            long when = parseLong(value(text, "deadline"), 0L);
            String path = value(text, "snapshot_path");
            String why = value(text, "reason");
            synchronized (SafetyWatchdog.class) {
                armed = true;
                armedAt = parseLong(value(text, "armed_at"), 0L);
                deadline = when;
                reason = why;
                snapshotPath = path;
                snapshotAvailable = !path.isEmpty() && new File(SNAPSHOT).isFile();
            }
            XLog.info("[PolyQon] safety: resumed a pending countdown ("
                    + Math.max(0L, when - System.currentTimeMillis()) / 1000L + "s left, " + why + ")");
            // An already-expired deadline is fired by the next tick, not here:
            // the caller may not have installed its hooks yet.
        } catch (Throwable t) {
            XLog.error(TAG + ":resume", "could not resume the dead-man's switch", t);
        }
    }

    /** One pass of the switch: consume requests, then fire an expired deadline. */
    static void tick() {
        try {
            handleRequests();
            if (!armed) return;
            if (System.currentTimeMillis() < deadline) return;
            expire();
        } catch (Throwable t) {
            XLog.once(TAG + ":tick", "[PolyQon] safety tick: " + t);
        }
    }

    private static void expire() {
        StringBuilder did = new StringBuilder();
        boolean reverted = false;
        try {
            reverted = restoreSnapshot();
            int markers = clearMarkers();
            String overlays = disableOverlays();
            did.append("snapshot=").append(reverted ? "reverted" : (snapshotAvailable ? "failed" : "none"))
                    .append(" markers=").append(markers)
                    .append(" overlays=").append(overlays);
            synchronized (SafetyWatchdog.class) {
                armed = false;
                deadline = 0L;
                snapshotAvailable = false;
            }
            writeState("expired", "restored=" + did);
            // Keep the snapshot when the revert failed: it is the only copy of
            // the state the phone has to go back to.
            if (reverted) delete(SNAPSHOT);
            XLog.info("[PolyQon] safety: " + (WINDOW_MS / 1000) + "s without confirmation (" + reason
                    + ") — reverted the last known-good state (" + did + ")");
            StatusReport.note("safety=expired reverted " + did);
            flushReport();
        } catch (Throwable t) {
            XLog.error(TAG + ":expire", "dead-man's switch could not revert", t);
        }
    }

    private static void handleRequests() {
        File arm = new File(ARM_REQUEST);
        if (arm.isFile()) {
            String why = firstLine(readText(ARM_REQUEST));
            delete(ARM_REQUEST);
            arm("app: " + why);
        }
        File confirm = new File(CONFIRM_REQUEST);
        if (confirm.isFile()) {
            delete(CONFIRM_REQUEST);
            confirm();
        }
        File restore = new File(RESTORE_REQUEST);
        if (restore.isFile()) {
            delete(RESTORE_REQUEST);
            restoreAll();
        }
    }

    private static void startService() {
        if (serviceStarted) return;
        synchronized (SafetyWatchdog.class) {
            if (serviceStarted) return;
            serviceStarted = true;
        }
        Thread watch = new Thread(new Runnable() {
            @Override
            public void run() {
                // A dead watchdog is silent, and silence here means "the phone
                // stayed broken". The loop cannot exit; each pass is wrapped.
                while (true) {
                    try {
                        tick();
                    } catch (Throwable t) {
                        XLog.once(TAG + ":loop", "[PolyQon] safety loop: " + t);
                    }
                    try {
                        Thread.sleep(TICK_MS);
                    } catch (Throwable interrupted) {
                        return;
                    }
                }
            }
        }, "PolyQon-safety");
        watch.setDaemon(true);
        watch.setPriority(Thread.MIN_PRIORITY);
        try {
            watch.start();
            XLog.once(TAG + ":start", "[PolyQon] safety: dead-man's switch ready ("
                    + (WINDOW_MS / 1000) + "s window, 1-tap restore)");
        } catch (Throwable t) {
            serviceStarted = false;
            XLog.error(TAG + ":start", "could not start the safety thread", t);
        }
    }

    // --------------------------------------------------------------------- pieces

    /** Copies the configuration in force to {@link #SNAPSHOT}; never throws. */
    private static boolean takeSnapshot() {
        try {
            String path = Config.source();
            if (path == null || path.isEmpty()) {
                XLog.once(TAG + ":nosource", "[PolyQon] safety: no config file in force — "
                        + "expiry will clear markers only");
                snapshotPath = "";
                return false;
            }
            byte[] body = Files.readAllBytes(Paths.get(path));
            if (body.length == 0) {
                snapshotPath = "";
                return false;
            }
            try (FileOutputStream out = new FileOutputStream(SNAPSHOT, false)) {
                out.write(body);
                out.flush();
            }
            snapshotPath = path;
            return true;
        } catch (Throwable t) {
            XLog.error(TAG + ":snapshot", "could not snapshot the config", t);
            return false;
        }
    }

    /** Puts the arm-time configuration back where it came from. */
    private static boolean restoreSnapshot() {
        try {
            if (snapshotPath.isEmpty()) return false;
            File snapshot = new File(SNAPSHOT);
            if (!snapshot.isFile()) return false;
            byte[] body = Files.readAllBytes(Paths.get(SNAPSHOT));
            if (!writeAtomic(snapshotPath, body)) {
                XLog.once(TAG + ":revert", "[PolyQon] safety: could not write back " + snapshotPath);
                return false;
            }
            Config.pump();                       // let every hook read the old values now
            return true;
        } catch (Throwable t) {
            XLog.error(TAG + ":revert", "could not revert the config", t);
            return false;
        }
    }

    /** Removes this module's own markers; returns how many files it removed. */
    private static int clearMarkers() {
        int removed = 0;
        for (String path : MARKERS) {
            if (delete(path)) {
                removed++;
                XLog.info("[PolyQon] safety: cleared " + path);
            }
        }
        // The crash guard's counter: while it exists past its limit the hooks stay
        // disabled, which is the opposite of "the phone works again".
        try {
            String counter = CrashGuard.statePath();
            if (!counter.isEmpty() && delete(counter)) {
                removed++;
                XLog.info("[PolyQon] safety: cleared " + counter + " (hooks re-armed)");
            }
        } catch (Throwable ignored) {
        }
        return removed;
    }

    private static boolean overlaysOff(StringBuilder did) {
        did.append("overlays=").append(disableOverlays());
        return true;
    }

    /**
     * Turns off the two fabricated overlays this module owns
     * ({@link RroEngine#SUI_OVERLAY}, {@link RroEngine#FW_OVERLAY}). Anything not
     * ours is left exactly as it is — the call is name-scoped.
     *
     * @return {@code off} when the request was made, {@code no-context} when this
     *         process has no Context yet (the overlays are not ours to touch then).
     */
    private static String disableOverlays() {
        try {
            Context context = context();
            if (context == null) return "no-context";
            RroEngine.disableAll(context);
            return "off";
        } catch (Throwable t) {
            XLog.error(TAG + ":overlays", "could not disable the overlays", t);
            return "failed";
        }
    }

    /**
     * Resets {@code safe_mode} in the file the module is actually reading, and
     * leaves every other line byte for byte. No file in force means the default
     * (off) already applies, which is success, not failure.
     */
    private static boolean clearSafeModeKey() {
        try {
            String path = Config.source();
            if (path == null || path.isEmpty()) return true;
            String text = readText(path);
            if (text == null) return false;

            String[] lines = text.split("\n", -1);
            boolean present = false;
            boolean rewritten = false;
            for (int i = 0; i < lines.length; i++) {
                int equals = lines[i].indexOf('=');
                if (equals <= 0) continue;
                if (!"safe_mode".equals(lines[i].substring(0, equals).trim())) continue;
                present = true;
                if ("false".equalsIgnoreCase(lines[i].substring(equals + 1).trim())) break;
                lines[i] = "safe_mode=false";
                rewritten = true;
                break;
            }
            if (!present) return true;                 // nothing of ours to clear
            if (!rewritten) return true;               // already false

            StringBuilder body = new StringBuilder(text.length() + 16);
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) body.append('\n');
                body.append(lines[i]);
            }
            return writeAtomic(path, body.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            XLog.error(TAG + ":safemode", "could not clear safe_mode", t);
            return false;
        }
    }

    /** The process Context, however late the class is first used. */
    private static Context context() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object app = thread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return ((Context) app).getApplicationContext();
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ----------------------------------------------------------------- file I/O

    private static void flushReport() {
        try {
            StatusReport.flush(context(), "safety");
        } catch (Throwable ignored) {
        }
    }

    private static void writeState(String state, String detailLines) {
        try {
            long now = System.currentTimeMillis();
            StringBuilder sb = new StringBuilder(384);
            sb.append("state=").append(state).append('\n');
            sb.append("reason=").append(reason).append('\n');
            sb.append("armed_at=").append(armedAt).append('\n');
            sb.append("deadline=").append(deadline).append('\n');
            sb.append("window_ms=").append(WINDOW_MS).append('\n');
            sb.append("snapshot_path=").append(snapshotPath).append('\n');
            sb.append("snapshot=").append(snapshotAvailable ? SNAPSHOT : "(none)").append('\n');
            sb.append("module=").append(MainHook.VERSION).append('\n');
            sb.append("pid=").append(android.os.Process.myPid()).append('\n');
            sb.append("at=").append(now).append('\n');
            if (detailLines != null && !detailLines.isEmpty()) sb.append(detailLines).append('\n');
            String text = sb.toString();
            writeText(STATE, text);
            writeText(MIRROR, text);
        } catch (Throwable t) {
            XLog.error(TAG + ":state", "could not write the safety state", t);
        }
    }

    private static void writeText(String path, String text) {
        try {
            File file = new File(path);
            File parent = file.getParentFile();
            if (parent == null) return;
            if (!parent.exists() && !parent.mkdirs()) return;
            try (FileOutputStream out = new FileOutputStream(file, false)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            // Same reason as the status file: the app reads these, SystemUI
            // creates them 0600, and hook state is not a secret.
            try {
                file.setReadable(true, false);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Writes next to the target and renames, so a reader never sees half a file.
     * The app writes with {@code mv} for the same reason (see {@link Config}).
     */
    private static boolean writeAtomic(String path, byte[] body) {
        try {
            File target = new File(path);
            File parent = target.getParentFile();
            if (parent == null) return false;
            File temp = new File(parent, target.getName() + ".polyqon-new");
            try (FileOutputStream out = new FileOutputStream(temp, false)) {
                out.write(body);
                out.flush();
            }
            if (temp.renameTo(target)) return true;
            delete(temp.getAbsolutePath());
            XLog.once(TAG + ":rename", "[PolyQon] safety: could not rename over " + path);
            return false;
        } catch (Throwable t) {
            XLog.error(TAG + ":write", "could not write " + path, t);
            return false;
        }
    }

    private static String readText(String path) {
        try (FileInputStream in = new FileInputStream(path)) {
            byte[] buffer = new byte[(int) Math.min(new File(path).length(), 64 * 1024L)];
            int read = in.read(buffer);
            if (read <= 0) return "";
            return new String(buffer, 0, read, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean delete(String path) {
        try {
            File file = new File(path);
            return file.isFile() && file.delete();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Value of one key in a {@code key=value} state file, "" when absent. */
    private static String value(String text, String key) {
        try {
            if (text == null) return "";
            for (String line : text.split("\n")) {
                int equals = line.indexOf('=');
                if (equals > 0 && line.substring(0, equals).trim().equals(key)) {
                    return line.substring(equals + 1).trim();
                }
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

    private static String describe(String why) {
        try {
            String text = why == null ? "" : why.trim();
            if (text.isEmpty()) return "no reason given";
            if (text.length() > 120) text = text.substring(0, 120);
            // The reason is written into a key=value state file: a newline would
            // split it into lines that are not keys.
            StringBuilder clean = new StringBuilder(text.length());
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                clean.append(c < 0x20 || c == 0x7f ? ' ' : c);
            }
            return clean.toString().trim();
        } catch (Throwable t) {
            return "no reason given";
        }
    }

    private static String firstLine(String text) {
        try {
            if (text == null) return "";
            int newline = text.indexOf('\n');
            return describe(newline < 0 ? text : text.substring(0, newline));
        } catch (Throwable t) {
            return "";
        }
    }
}
