// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.app.Notification;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * Notification history — the NotiStar half of the suite.
 *
 * <p>Every notification SystemUI is handed passes through
 * {@code NotifCollection.postNotification}. The hook records package, app label,
 * title, text and time to one line of JSON so the app can show a history that
 * survives dismissing or swiping a notification away.
 *
 * <p>Key: {@code notif_history} ({@code true} to record). The log is capped both
 * by line count and by bytes: a history that grows forever is a battery and
 * storage problem, and this runs inside SystemUI.
 */
final class NotifHistory {

    private static final String TAG = "notif_history";
    private static final String FILE = "/data/user_de/0/com.android.systemui/polyqon-notif.jsonl";
    /** Default cap; the app can raise or lower it with notif_history_max. */
    private static final int MAX_LINES = 300;
    private static final long MAX_BYTES = 192 * 1024L;

    /**
     * Last recorded (time, title) per notification key. A notification that
     * updates in place (charging percentage, media progress) would otherwise fill
     * the whole 300-line history with copies of itself.
     */
    private static final Map<String, long[]> RECENT = new LinkedHashMap<String, long[]>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
            return size() > 200;
        }
    };

    /**
     * Repeat window. The key is package + title + text, not the notification id:
     * an in-place update (charging percentage, media progress) arrives under a new
     * id but identical content, and that is what filled the history with copies.
     * Different messages of the same chat have different text, so they still get
     * their own entries.
     */
    private static final long DEDUPE_MS = 60 * 1000L;

    /** Package -> label, so the list reads like Samsung's own. */
    private static final Map<String, String> LABELS = new LinkedHashMap<>();

    static String hook(ClassLoader classLoader) {
        final Class<?> collection = Compat.findClass(classLoader,
                "com.android.systemui.statusbar.notification.collection.NotifCollection");
        if (collection == null) return Compat.missingClasses("NotifCollection");

        boolean attached = Compat.attached(Xp.hookAllMethods(collection, "postNotification",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            if (!Config.getBoolean("notif_history", false)) return;
                            StatusBarNotification sbn = null;
                            for (Object arg : param.args) {
                                if (arg instanceof StatusBarNotification) {
                                    sbn = (StatusBarNotification) arg;
                                    break;
                                }
                            }
                            if (sbn == null) return;
                            record(sbn, param.thisObject);
                        } catch (Throwable t) {
                            XLog.once(TAG + ":err", "[PolyQon] notif history: " + t);
                        }
                    }
                }));

        if (!attached) return "NotifCollection has no postNotification";
        XLog.once(TAG, "[PolyQon] notification history hook installed");
        return null;
    }

    /** True when this package is on the ignore list. */
    private static boolean ignored(String pkg) {
        try {
            String list = Config.get("notif_history_ignore", "");
            if (list.isEmpty()) return false;
            for (String part : list.split(",")) {
                if (part.trim().equalsIgnoreCase(pkg)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static synchronized void record(StatusBarNotification sbn, Object host) {
        try {
            if (ignored(String.valueOf(sbn.getPackageName()))) return;
            Notification n = sbn.getNotification();
            if (n == null) return;
            Bundle extras = n.extras;
            String title = text(extras, Notification.EXTRA_TITLE);
            String body = text(extras, Notification.EXTRA_TEXT);
            if (title.isEmpty() && body.isEmpty()) return;      // nothing worth storing

            long time = sbn.getPostTime() > 0 ? sbn.getPostTime() : System.currentTimeMillis();
            String pkg = String.valueOf(sbn.getPackageName());

            // Same notification, same title, within the window: it is an update,
            // not a new notification.
            String key = pkg + "|" + hash(title) + "|" + hash(body);
            synchronized (RECENT) {
                long[] last = RECENT.get(key);
                if (last != null && System.currentTimeMillis() - last[0] < DEDUPE_MS) {
                    return;                                  // same content, just an update
                }
                RECENT.put(key, new long[]{System.currentTimeMillis(), 0L});
            }

            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"t\":").append(time)
              .append(",\"pkg\":\"").append(esc(pkg)).append('"')
              .append(",\"app\":\"").append(esc(label(pkg, host))).append('"')
              .append(",\"title\":\"").append(esc(title)).append('"')
              .append(",\"text\":\"").append(esc(body)).append("\"}\n");

            append(sb.toString());
            XLog.once(TAG + ":rec", "[PolyQon] notif history: recorded " + pkg);
        } catch (Throwable t) {
            XLog.once(TAG + ":rec-err", "[PolyQon] notif history record failed: " + t);
        }
    }

    /** Appends one line, then trims the file back to its caps. */
    private static void append(String line) {
        try (RandomAccessFile file = new RandomAccessFile(FILE, "rw")) {
            file.seek(file.length());
            file.write(line.getBytes(StandardCharsets.UTF_8));
            long length = file.length();
            int limit = maxLines();
            long bytes = Math.min(MAX_BYTES, limit * 640L);   // ~640 bytes a line
            if (length > bytes || countLines(file) > limit) {
                trim(file, limit);
            }
        } catch (Throwable t) {
            XLog.once(TAG + ":io", "[PolyQon] notif history write failed: " + t);
        }
    }

    /** Configured retention, clamped so a typo cannot unbound the file. */
    private static int maxLines() {
        try {
            int value = Config.getInt("notif_history_max", MAX_LINES);
            return Math.max(50, Math.min(1000, value));
        } catch (Throwable t) {
            return MAX_LINES;
        }
    }

    private static int countLines(RandomAccessFile file) throws Exception {
        long length = file.length();
        long start = Math.max(0, length - 64 * 1024L);
        file.seek(start);
        byte[] buffer = new byte[(int) (length - start)];
        file.readFully(buffer);
        int count = 0;
        for (byte b : buffer) {
            if (b == '\n') count++;
        }
        return count;                                   // approximate, by design
    }

    /** Keeps the newest MAX_LINES lines and rewrites the file in place. */
    private static void trim(RandomAccessFile file, int limit) throws Exception {
        long length = file.length();
        long start = Math.max(0, length - 128 * 1024L);
        file.seek(start);
        byte[] buffer = new byte[(int) (length - start)];
        file.readFully(buffer);
        String text = new String(buffer, StandardCharsets.UTF_8);
        int index = text.indexOf('\n');
        if (index >= 0 && start > 0) text = text.substring(index + 1);   // drop partial first line

        String[] lines = text.split("\n");
        int from = Math.max(0, lines.length - limit);
        StringBuilder out = new StringBuilder();
        for (int i = from; i < lines.length; i++) {
            if (lines[i].isEmpty()) continue;
            out.append(lines[i]).append('\n');
        }
        byte[] bytes = out.toString().getBytes(StandardCharsets.UTF_8);
        file.seek(0);
        file.setLength(0);
        file.write(bytes);
        XLog.once(TAG + ":trim", "[PolyQon] notif history trimmed to " + (lines.length - from) + " lines");
    }

    /** Cheap content hash for the dedupe window (length + first/last char). */
    private static long hash(String value) {
        if (value == null) return 0L;
        int len = value.length();
        if (len == 0) return 0L;
        return ((long) len << 32) | ((long) value.charAt(0) << 16) | value.charAt(len - 1);
    }

    private static String text(Bundle extras, String key) {
        if (extras == null) return "";
        try {
            CharSequence value = extras.getCharSequence(key);
            if (value == null) return "";
            String out = value.toString().replace('\n', ' ').trim();
            return out.length() > 300 ? out.substring(0, 300) : out;
        } catch (Throwable t) {
            return "";
        }
    }

    /** App label, resolved once per package. */
    private static String label(String pkg, Object host) {
        try {
            String cached = LABELS.get(pkg);
            if (cached != null) return cached;
            android.content.Context context = null;
            if (host instanceof android.content.Context) {
                context = (android.content.Context) host;
            }
            if (context == null) {
                // NotifCollection is not a Context; fall back to the process's own
                // Application so app labels still resolve instead of package names.
                try {
                    // Hidden API: reached by reflection so the module still compiles
                    // against the public SDK.
                    Class<?> activityThread = Class.forName("android.app.ActivityThread");
                    Object app = activityThread.getMethod("currentApplication").invoke(null);
                    if (app instanceof android.content.Context) {
                        context = (android.content.Context) app;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (context == null) return pkg;
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            String label = String.valueOf(pm.getApplicationLabel(info));
            if (LABELS.size() > 200) LABELS.clear();
            LABELS.put(pkg, label);
            return label;
        } catch (Throwable t) {
            return pkg;
        }
    }

    private static String esc(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append(' '); break;
                case '\r': break;
                case '\t': sb.append(' '); break;
                default:
                    if (c < 0x20) sb.append(' ');
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    private NotifHistory() {
    }
}
