// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Stops SystemUI from bootlooping if a PolyQon hook is incompatible with this
 * One UI build.
 *
 * <p>Every SystemUI process start records a timestamp in
 * {@code /data/user_de/0/com.android.systemui/polyqon-hooks.state} (SystemUI
 * runs as uid system and can write there). If SystemUI starts more than
 * {@link #MAX_STARTS} times inside {@link #WINDOW_MS} the hooks are skipped for
 * this process. The file is left in place so the phone keeps booting; delete it
 * as root to re-arm the module.
 *
 * <p>Manual overrides in {@code /data/local/tmp/polyqon-xposed.conf}:
 * <ul>
 *   <li>{@code safe_mode=true} — skip all hooks</li>
 *   <li>{@code force=true} — ignore this guard</li>
 * </ul>
 */
public final class CrashGuard {

    private static final String STATE = "/data/user_de/0/com.android.systemui/polyqon-hooks.state";
    /** Written by the PolyQon app immediately before it restarts SystemUI. */
    private static final String INTENT = "/data/local/tmp/polyqon.intentional-restart";
    /**
     * Left for the boot guard module: SystemUI kept dying with the PolyQon
     * overlays enabled, so they must come off at the next boot instead of
     * waiting for a user to notice a bootloop.
     */
    private static final String ROLLBACK_REQUEST = "/data/local/tmp/polyqon-rollback-request";
    private static final long INTENT_WINDOW_MS = 30 * 1000L;
    /**
     * A crash loop means starts seconds apart, over and over. A person testing
     * reboots the phone a few times in an hour, which is not a loop — the old
     * 3-starts-in-10-minutes rule turned every testing session into "none of the
     * tweaks do anything", because after the third start every hook was disabled.
     */
    private static final long WINDOW_MS = 10 * 60 * 1000L;
    private static final long LOOP_GAP_MS = 90 * 1000L;
    private static final int MAX_STARTS = 4;
    /** A start this soon after boot is the boot itself, never a crash. */
    private static final long BOOT_GRACE_MS = 4 * 60 * 1000L;

    /** Result of one guard evaluation, reported in the status file. */
    public static final class Decision {
        public final boolean allow;
        public final String reason;
        public final int start;

        Decision(boolean allow, String reason, int start) {
            this.allow = allow;
            this.reason = reason;
            this.start = start;
        }

        public String describe() {
            if (allow) {
                return "allow (" + reason + (start > 0 ? ", start " + start + "/" + MAX_STARTS : "") + ")";
            }
            return "block (" + reason + ")";
        }
    }

    public static boolean allowHooks() {
        return evaluate().allow;
    }

    /**
     * The guard's own counter file. {@link SafetyWatchdog}'s restore is allowed
     * to remove this and nothing else of the guard's — the path is exposed here
     * so it has exactly one definition.
     */
    static String statePath() {
        return STATE;
    }

    /**
     * Read-only guard check for resource hooks. Resource init runs before
     * handleLoadPackage and may run for several packages, so it must never
     * increment the SystemUI start counter — only MainHook records a start.
     */
    public static boolean peekHooks() {
        try {
            if (Config.force()) return true;
            if (Config.safeMode()) return false;
            File file = new File(STATE);
            if (!file.exists()) return true;
            byte[] buffer = new byte[(int) Math.min(file.length(), 256L)];
            try (FileInputStream in = new FileInputStream(file)) {
                int read = in.read(buffer);
                if (read <= 0) return true;
                String[] parts = new String(buffer, 0, read, StandardCharsets.UTF_8).trim().split("\\s+");
                if (parts.length < 2) return true;
                long last = Long.parseLong(parts[0]);
                int count = Integer.parseInt(parts[1]);
                if (System.currentTimeMillis() - last > WINDOW_MS) return true;
                return count <= MAX_STARTS;
            }
        } catch (Throwable t) {
            XLog.error("guard", "crash guard peek failed open", t);
            return true;
        }
    }

    public static Decision evaluate() {
        try {
            if (Config.force()) {
                XLog.info("[PolyQon] crash guard overridden by force=true");
                return new Decision(true, "force=true", 0);
            }
            if (Config.safeMode()) {
                XLog.info("[PolyQon] safe_mode=true — hooks skipped");
                return new Decision(false, "safe_mode=true", 0);
            }

            long now = System.currentTimeMillis();

            // Fresh boot: SystemUI starting is the system booting, not a loop.
            long uptime = android.os.SystemClock.elapsedRealtime();
            if (uptime < BOOT_GRACE_MS) {
                write(now, 1);
                return new Decision(true, "boot (" + (uptime / 1000) + "s uptime)", 1);
            }

            // The app writes this marker before every apply-time restart, so a
            // normal theme change can never trip the bootloop guard.
            File intent = new File(INTENT);
            if (intent.exists() && now - intent.lastModified() <= INTENT_WINDOW_MS) {
                XLog.info("[PolyQon] intentional SystemUI restart — not counted");
                return new Decision(true, "intentional restart", 0);
            }

            long last = 0L;
            int count = 0;

            File file = new File(STATE);
            if (file.exists()) {
                byte[] buffer = new byte[(int) Math.min(file.length(), 256L)];
                try (FileInputStream in = new FileInputStream(file)) {
                    int read = in.read(buffer);
                    if (read > 0) {
                        String[] parts = new String(buffer, 0, read, StandardCharsets.UTF_8).trim().split("\\s+");
                        if (parts.length >= 2) {
                            last = Long.parseLong(parts[0]);
                            count = Integer.parseInt(parts[1]);
                        }
                    }
                }
            }

            // Only rapid successive starts count: if the previous start was
            // longer ago than LOOP_GAP_MS the counter starts again.
            if (now - last > LOOP_GAP_MS) count = 0;
            count++;
            write(now, count);

            if (count > MAX_STARTS) {
                requestRollback();
                XLog.info("[PolyQon] SystemUI restarted " + count + " times in a row (seconds apart) — hooks disabled (safe mode). "
                        + "Delete " + STATE + " as root to re-arm.");
                return new Decision(false, "SystemUI restarted " + count + " times in a row", count);
            }
            XLog.once("guard", "[PolyQon] crash guard: SystemUI start " + count + "/" + MAX_STARTS);
            return new Decision(true, "start " + count + "/" + MAX_STARTS + " in 10 min", count);
        } catch (Throwable t) {
            // Never block the module because the guard itself failed.
            XLog.error("guard", "crash guard failed open", t);
            return new Decision(true, "guard error (fail open)", 0);
        }
    }

    /** Asks the boot guard module to drop the overlays; never throws. */
    private static void requestRollback() {
        try {
            File request = new File(ROLLBACK_REQUEST);
            try (FileOutputStream out = new FileOutputStream(request, false)) {
                out.write(("systemui restarted past the guard limit\n").getBytes(StandardCharsets.UTF_8));
            }
            request.setReadable(true, false);
            request.setWritable(true, false);
        } catch (Throwable ignored) {
        }
    }

    private static void write(long timestamp, int count) throws Exception {
        try (FileOutputStream out = new FileOutputStream(STATE, false)) {
            out.write((timestamp + " " + count).getBytes(StandardCharsets.UTF_8));
        }
    }

    private CrashGuard() {
    }
}
