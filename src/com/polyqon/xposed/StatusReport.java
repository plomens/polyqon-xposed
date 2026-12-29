// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Builds the support status file.
 *
 * <p>Every hook records INSTALLED / SKIPPED / FAILED / DISABLED plus a short
 * reason. The report is written to the first writable of:
 * <ol>
 *   <li>{@code /data/local/tmp/polyqon-xposed-status.txt} (root/adb friendly,
 *       only writable when the directory was chmod'ed for SystemUI),</li>
 *   <li>{@code /data/user_de/0/com.android.systemui/polyqon-xposed-status.txt}
 *       (SystemUI's own device-encrypted dir — the normal location),</li>
 *   <li>{@code /data/data/com.android.systemui/polyqon-xposed-status.txt},</li>
 *   <li>{@code <process files dir>/polyqon-xposed-status.txt} (launcher).</li>
 * </ol>
 *
 * <p>Nothing here may throw: a broken status file must never break SystemUI.
 */
public final class StatusReport {

    public static final String INSTALLED = "INSTALLED";
    public static final String SKIPPED = "SKIPPED";
    public static final String FAILED = "FAILED";
    public static final String DISABLED = "DISABLED";

    private static final String FILE_NAME = "polyqon-xposed-status.txt";

    private static final String[] TARGETS = {
            "/data/local/tmp/" + FILE_NAME,
            "/data/user_de/0/com.android.systemui/" + FILE_NAME,
            "/data/data/com.android.systemui/" + FILE_NAME,
            // Readable from the app's own root shell, which cannot see other
            // apps' credential-encrypted data dirs.
            "/data/adb/polyqon_state/" + FILE_NAME
    };

    private static final Map<String, String[]> ENTRIES = new LinkedHashMap<>();
    private static final List<String> NOTES = new ArrayList<>();
    private static volatile String lastPath = "";

    /**
     * True in a SystemUI sub-process ({@code com.android.systemui:edgelighting},
     * {@code :volume}, ...). Resource hooks run there too, and a report written
     * from one of them used to overwrite the real report from the main process
     * with a four-line fragment — so "Read module report" showed almost nothing
     * while the hooks were all live.
     */
    public static boolean subProcess() {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/cmdline");
            byte[] buffer = new byte[256];
            int read = in.read(buffer);
            in.close();
            if (read <= 0) return false;
            String name = new String(buffer, 0, read, StandardCharsets.UTF_8);
            int zero = name.indexOf('\0');
            if (zero >= 0) name = name.substring(0, zero);
            return name.indexOf(':') >= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    public static synchronized void record(String hook, String state, String reason) {
        try {
            if (hook == null || hook.isEmpty()) return;
            ENTRIES.put(hook, new String[]{
                    state == null || state.isEmpty() ? SKIPPED : state,
                    reason == null ? "" : reason
            });
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void note(String line) {
        try {
            if (line == null || line.isEmpty()) return;
            // 14 capability lines + 16 feature lines + module/build/process/crash-guard
            // lines. The old cap of 20 silently dropped every feature line, which made
            // the app's gating look unsupported instead of unreported.
            if (NOTES.size() < 64) NOTES.add(line);
        } catch (Throwable ignored) {
        }
    }

    public static String lastPath() {
        return lastPath;
    }

    /** Writes the report to every writable target; returns the primary path or "". */
    public static synchronized String flush(Context context, String phase) {
        if (subProcess()) return lastPath;
        String body;
        try {
            body = build(phase);
        } catch (Throwable t) {
            return "";
        }

        String primary = "";
        for (String target : TARGETS) {
            if (write(target, body) && primary.isEmpty()) primary = target;
        }

        if (context != null) {
            try {
                File dir = context.getFilesDir();
                if (dir != null) {
                    File file = new File(dir, FILE_NAME);
                    if (write(file.getAbsolutePath(), body) && primary.isEmpty()) {
                        primary = file.getAbsolutePath();
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (!primary.isEmpty()) lastPath = primary;
        return primary;
    }

    private static boolean write(String path, String body) {
        try {
            File file = new File(path);
            File parent = file.getParentFile();
            if (parent == null) return false;
            if (!parent.exists() && !parent.mkdirs()) return false;
            try (FileOutputStream out = new FileOutputStream(file, false)) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            // The PolyQon app reads this report to show engine state. SystemUI
            // creates it 0600 and an app-side root shell can be denied the
            // systemui_data_file label, so the probe silently fell back to the
            // stale /data/adb mirror and reported "not running" on a live
            // module. World-readable is safe here: hook names, no secrets.
            try {
                file.setReadable(true, false);
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String build(String phase) {
        StringBuilder sb = new StringBuilder(2048);

        sb.append("# PolyQon Xposed ").append(MainHook.VERSION)
                .append(" (").append(MainHook.VERSION_CODE).append(") hook status\n");
        sb.append("written=").append(now())
                .append(" phase=").append(phase)
                .append(" pid=").append(pid()).append('\n');
        sb.append("device=").append(DeviceProfile.MANUFACTURER).append(' ')
                .append(DeviceProfile.MODEL).append(" (").append(DeviceProfile.DEVICE).append(")\n");
        sb.append("android=").append(DeviceProfile.RELEASE)
                .append(" (sdk ").append(DeviceProfile.SDK).append(")\n");
        sb.append("one_ui=").append(DeviceProfile.ONE_UI_LABEL)
                .append(" [").append(DeviceProfile.ONE_UI_SOURCE).append("]\n");
        if (!DeviceProfile.SEM_PLATFORM.isEmpty()) {
            sb.append("sem_platform=").append(DeviceProfile.SEM_PLATFORM).append('\n');
        }
        sb.append("profile=").append(DeviceProfile.profileKnown() ? "known" : "unknown")
                .append(" (supported Android 8-17 / One UI 1-8.5)\n");
        sb.append("config=safe_mode=").append(Config.safeMode())
                .append(" force=").append(Config.force())
                .append(" disabled_hooks=").append(Config.disabledList())
                .append(" conf=").append(Config.store().isEmpty() ? "(defaults)" : Config.store())
                .append('\n');

        int installed = 0;
        int skipped = 0;
        int failed = 0;
        int disabled = 0;

        sb.append("hooks:\n");
        for (Map.Entry<String, String[]> entry : ENTRIES.entrySet()) {
            String state = entry.getValue()[0];
            String reason = entry.getValue()[1];
            if (INSTALLED.equals(state)) installed++;
            else if (FAILED.equals(state)) failed++;
            else if (DISABLED.equals(state)) disabled++;
            else skipped++;

            sb.append("  ").append(pad(entry.getKey(), 24)).append(state);
            if (!reason.isEmpty()) sb.append("  ").append(reason);
            sb.append('\n');
        }
        sb.append("summary=installed=").append(installed)
                .append(" skipped=").append(skipped)
                .append(" failed=").append(failed)
                .append(" disabled=").append(disabled)
                .append(" total=").append(ENTRIES.size()).append('\n');

        if (!NOTES.isEmpty()) {
            sb.append("notes:\n");
            for (String note : NOTES) sb.append("  ").append(note).append('\n');
        }

        List<String> tail = XLog.tail();
        if (!tail.isEmpty()) {
            sb.append("log_tail:\n");
            for (String line : tail) sb.append("  ").append(line).append('\n');
        }
        return sb.toString();
    }

    private static String pad(String value, int width) {
        StringBuilder sb = new StringBuilder(value == null ? "" : value);
        while (sb.length() < width) sb.append(' ');
        return sb.toString();
    }

    private static String now() {
        try {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            return format.format(new Date());
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static int pid() {
        try {
            return android.os.Process.myPid();
        } catch (Throwable t) {
            return -1;
        }
    }

    private StatusReport() {
    }
}
