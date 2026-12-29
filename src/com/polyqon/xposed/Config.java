// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.content.res.Configuration;
import android.view.View;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

/**
 * key=value configuration.
 *
 * <p><b>Transport (P2).</b> Values are read from the framework's remote
 * preferences store first ({@link Prefs}, group {@code polyqon}); the file is
 * the fallback for keys the store does not have. The file is kept for exactly
 * one release so a phone whose framework has not delivered the store still
 * works, and so a rollback needs no reinstall.
 *
 * <p>The fallback file, first readable path wins:
 * <ol>
 *   <li>{@code /data/local/tmp/polyqon-xposed.conf} (documented location),</li>
 *   <li>{@code /data/user_de/0/com.android.systemui/polyqon-xposed.conf}
 *       (survives without root on some setups),</li>
 *   <li>{@code /data/data/com.android.systemui/polyqon-xposed.conf}.</li>
 * </ol>
 *
 * <p>{@code safe_mode} is the one key read file-first: it is the recovery
 * switch the safety watchdog and the app's kill script write, and it must work
 * on a phone whose framework store is unreachable. Every other key is
 * remote-first.
 *
 * <p>Known keys (everything is optional): safe_mode, force, disabled_hooks,
 * clock_*, ls_clock_*, qs_*, sb_*, battery_*, icon_*, show_4g, network_traffic,
 * hud_*, screen_timeout_ms, volume_panel_expanded.
 *
 * <p>{@code disabled_hooks} is a comma separated list of hook names. Matching
 * ignores case and separators, so {@code statusbar_clock}, {@code StatusBarClock}
 * and {@code statusbar-clock} all refer to the same hook. {@code all} disables
 * every hook.
 */
public final class Config {

    private static final String[] PATHS = {
            "/data/local/tmp/polyqon-xposed.conf",
            "/data/user_de/0/com.android.systemui/polyqon-xposed.conf",
            "/data/data/com.android.systemui/polyqon-xposed.conf"
    };

    /**
     * Live configuration.
     *
     * <p>This used to be a one-shot snapshot taken at class load, which is why
     * every setting needed a SystemUI restart: the hooks had already read the
     * old file. It is now re-read whenever the file changes (stamp =
     * mtime + size, checked at most every {@link #REFRESH_MS}), so a hook that
     * reads a key at <em>use</em> time picks the new value up on its next call —
     * the way a Samsung plugin behaves, with no restart.
     */
    private static final long REFRESH_MS = 500L;

    private static volatile String raw = "";
    private static volatile String source = "";
    private static volatile long stamp = -1L;
    private static volatile long checkedAt = 0L;
    /** Bumped when the fallback file is (re)read; the remote store has its own. */
    private static volatile long fileGeneration = 0L;

    /** The {@code disabled_hooks} set, rebuilt only when a generation moves. */
    private static volatile Set<String> DISABLED = Collections.emptySet();
    private static volatile long disabledAt = -1L;

    /** Path the fallback configuration came from, or "" when there is none. */
    public static String source() {
        refresh();
        return source;
    }

    /**
     * Where the configuration in force comes from, for the status file:
     * {@code remote:polyqon}, the fallback file path, or "" for defaults.
     */
    public static String store() {
        try {
            String remote = Prefs.describe();
            if (!remote.isEmpty()) return remote;
        } catch (Throwable ignored) {
        }
        return source();
    }

    /** Bumped every time a new configuration arrives, from either backend. */
    public static long generation() {
        return fileGeneration + Prefs.generation();
    }

    /** Forces the throttle, so a watcher can notice a change promptly. */
    public static long pump() {
        refresh();
        return generation();
    }

    private static void refresh() {
        long now = System.currentTimeMillis();
        if (now - checkedAt < REFRESH_MS) return;
        checkedAt = now;
        for (String path : PATHS) {
            try {
                File file = new File(path);
                if (!file.isFile() || !file.canRead()) continue;
                // mtime+size is not enough: the app writes with `mv`, and two
                // applies of the same length inside the same second produce an
                // identical marker, so the change was silently ignored. The inode
                // is part of the stamp, and every `mv` creates a new one.
                long marker = file.lastModified() * 31L + file.length() * 7L + inode(path);
                if (marker == stamp) return;             // same file, same content
                String text = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
                raw = text;
                source = path;
                stamp = marker;
                fileGeneration++;                        // a live watcher acts on this
                return;
            } catch (Throwable ignored) {
            }
        }
        // No readable file: behave as if it were empty.
        if (raw.isEmpty() && stamp == -1L) return;
        raw = "";
        source = "";
        stamp = -1L;
        fileGeneration++;
    }

    /** inode of the file, or 0 when it cannot be read (falls back to mtime+size). */
    private static long inode(String path) {
        try {
            Object value = Files.getAttribute(Paths.get(path), "unix:ino");
            return value instanceof Number ? ((Number) value).longValue() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static String[] load() {
        for (String path : PATHS) {
            try {
                File file = new File(path);
                if (!file.isFile() || !file.canRead()) continue;
                String text = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
                return new String[]{text, path};
            } catch (Throwable ignored) {
            }
        }
        return new String[]{"", ""};
    }

    /**
     * Remote-first, then the fallback file.
     *
     * <p>{@code safe_mode} is deliberately file-first: it is the recovery switch
     * written by the safety watchdog and the app's kill script, and a phone
     * whose framework store is unreachable must still be able to start safe.
     */
    /** Test switch: when this marker exists the file is authoritative. */
    private static final String FILE_ONLY_MARKER = "/data/local/tmp/polyqon-conf-file-only";
    private static Boolean fileOnly;
    private static long fileOnlyCheckedAt;

    private static boolean fileOnlyMode() {
        // Re-stat every 2 s. The marker is toggled at runtime (harnesses, recovery);
        // caching the first answer forever meant a marker created after boot was
        // ignored and the remote store silently won — the "no colour at all" cause
        // measured 2026-11-27.
        long now = android.os.SystemClock.elapsedRealtime();
        if (fileOnly == null || now - fileOnlyCheckedAt > 2000L) {
            try {
                fileOnly = new java.io.File(FILE_ONLY_MARKER).exists();
            } catch (Throwable t) {
                fileOnly = false;
            }
            fileOnlyCheckedAt = now;
        }
        return fileOnly;
    }

    /** Re-reads the marker, so the harness can toggle it without a restart. */
    public static void invalidateTransport() {
        fileOnly = null;
    }

    public static String get(String key, String fallback) {
        // The APK and the desktop both write /data/local/tmp/polyqon-xposed.conf
        // (app.js "merge key=value pairs into the module config"), so the file is the
        // shared transport. Read it FIRST; the remote store is the fallback. This ends
        // the class of bug where a stale remote value shadowed the file and the UI said
        // "applied" while nothing changed.
        try {
            refresh();
            for (String line : raw.split("\n")) {
                int equals = line.indexOf('=');
                if (equals > 0 && line.substring(0, equals).trim().equals(key)) {
                    String value = line.substring(equals + 1).trim();
                    if (!value.isEmpty()) return value;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (!"safe_mode".equals(key)) {
                String remote = Prefs.get(key);
                if (remote != null) return remote;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    public static int getInt(String key, int fallback) {
        try {
            return Integer.parseInt(get(key, String.valueOf(fallback)).trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    public static boolean getBoolean(String key, boolean fallback) {
        String value = get(key, String.valueOf(fallback)).trim();
        return "true".equalsIgnoreCase(value) || "1".equals(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
    }

    /** both (default), cover, or inner. */
    public static String displayTarget() {
        return get("display_target", "both").trim().toLowerCase();
    }

    /**
     * True when the current screen should receive the configured tweaks.
     * The Fold 6 cover is ~369dp wide and the inner screen ~707dp; 520dp
     * separates them without hard-coding a model.
     */
    public static boolean targetMatches(int widthDp) {
        String target = displayTarget();
        if ("cover".equals(target)) return widthDp <= 0 || widthDp < 520;
        if ("inner".equals(target)) return widthDp <= 0 || widthDp >= 520;
        return true;
    }

    public static boolean targetMatches(Context context) {
        try {
            Configuration c = context.getResources().getConfiguration();
            return targetMatches(c.screenWidthDp);
        } catch (Throwable t) {
            return true;
        }
    }

    public static boolean targetMatches(View view) {
        return view == null || targetMatches(view.getContext());
    }

    public static boolean safeMode() {
        return getBoolean("safe_mode", false);
    }

    public static boolean force() {
        return getBoolean("force", false);
    }

    /** True when the hook was disabled through {@code disabled_hooks=...}. */
    public static boolean hookDisabled(String hook) {
        try {
            if (hook == null) return false;
            Set<String> disabled = disabled();
            if (disabled.contains("all")) return true;
            return disabled.contains(normalize(hook));
        } catch (Throwable t) {
            return false;
        }
    }

    /** Human readable form of the disabled set for the status file. */
    public static String disabledList() {
        try {
            Set<String> disabled = disabled();
            if (disabled.isEmpty()) return "(none)";
            StringBuilder sb = new StringBuilder();
            for (String name : new TreeSet<>(disabled)) {
                if (sb.length() > 0) sb.append(',');
                sb.append(name);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "(unknown)";
        }
    }

    /**
     * The {@code disabled_hooks} set for the configuration in force.
     *
     * <p>Rebuilt only when a generation moves, so a per-hook call on a hot path
     * is a field read; and it now reads through {@link #get}, so a remote value
     * applies exactly like a file value (and a live remote change re-parses).
     */
    private static synchronized Set<String> disabled() {
        long now = generation();
        if (now == disabledAt) return DISABLED;
        // Union of the remote list and the shipped/safety file list. A key that
        // disables a hook must never be silently dropped because the framework
        // store still holds an older value: the file is the recovery surface.
        Set<String> parsed = new HashSet<>(parseDisabled(get("disabled_hooks", "")));
        parsed.addAll(parseDisabled(fileValue("disabled_hooks")));
        parsed.addAll(parseDisabled(readSafetyFile()));
        DISABLED = Collections.unmodifiableSet(parsed);
        disabledAt = now;
        return DISABLED;
    }

    /**
     * A recovery list the app never rewrites: one hook name per line (or comma
     * separated) at {@code /data/local/tmp/polyqon-xposed.disabled}. It exists so
     * a hook that must stay off can be switched off without fighting the app's
     * config mirror, and so a bad hook is recoverable from adb alone.
     */
    private static String readSafetyFile() {
        try {
            File file = new File("/data/local/tmp/polyqon-xposed.disabled");
            if (!file.isFile() || !file.canRead()) return "";
            byte[] bytes = Files.readAllBytes(file.toPath());
            return new String(bytes, StandardCharsets.UTF_8).replace('\n', ',');
        } catch (Throwable t) {
            return "";
        }
    }

    /** The fallback file's own value for a key, ignoring the remote store. */
    private static String fileValue(String key) {
        try {
            refresh();
            for (String line : raw.split("\\n")) {
                int equals = line.indexOf('=');
                if (equals > 0 && line.substring(0, equals).trim().equals(key)) {
                    return line.substring(equals + 1).trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static Set<String> parseDisabled(String value) {
        Set<String> result = new HashSet<>();
        try {
            if (value != null) {
                for (String part : value.split(",")) {
                    String name = normalize(part);
                    if (!name.isEmpty()) result.add(name);
                }
            }
        } catch (Throwable ignored) {
        }
        return Collections.unmodifiableSet(result);
    }

    private static String normalize(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = Character.toLowerCase(value.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) sb.append(c);
        }
        return sb.toString();
    }

    private Config() {
    }
}
