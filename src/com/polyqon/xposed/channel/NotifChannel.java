// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.os.Bundle;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.json.JSONObject;

/**
 * Notification family of the module channel: history, NotiStar export data and
 * Nice Catch records.
 *
 * <p><b>Where this runs.</b> Inside the SystemUI process, the process that owns
 * these files. {@code NotifHistory} writes the history and {@code NiceCatch}
 * writes the toast/vibration records, both into SystemUI's own device-encrypted
 * data directory; this class reads and clears those same files with plain
 * {@code java.io}. No shell, no root, no {@code Runtime.exec}.
 *
 * <p><b>Wire contract.</b> The shared registrar calls
 * {@link #dispatch(String, String)} for method names of the form
 * {@code notif.<action>}; the reply is the JSON placed in the provider's
 * {@code json} bundle key: {@code {"ok":true,...}} or
 * {@code {"ok":false,"error":"..."}}.
 *
 * <p><b>Actions</b> (all optional args are one JSON object):
 * <ul>
 *   <li>{@code history} {@code {"limit":300}} → {@code {"ok":true,"count":N,"text":"..."}}
 *       (the lines the app already parses; replaces {@code cat ... | tail -300});</li>
 *   <li>{@code history-clear} → {@code {"ok":true,"cleared":true}} (replaces {@code rm -f});</li>
 *   <li>{@code catch} {@code {"limit":40}} → {@code {"ok":true,"count":N,"text":"..."}}
 *       (replaces {@code cat ... | tail -40});</li>
 *   <li>{@code catch-clear} → {@code {"ok":true,"cleared":true}} (replaces {@code : > file}).</li>
 * </ul>
 *
 * <p>The notification tweaks themselves (ignore list, per-app mute) need no
 * channel op: the hooks read them from the configuration store
 * ({@code notif_history_ignore}, {@code notif_mute_pkgs}) and the app writes
 * them through the provider's existing {@code put}/{@code get} methods.
 */
public final class NotifChannel {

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

    /** Family prefix used on the wire ({@code notif.<action>}). */
    public static final String FAMILY = "notif";

    /** NotifHistory's log: one JSON object per recorded notification. */
    private static final String HISTORY_FILE =
            "/data/user_de/0/com.android.systemui/polyqon-notif.jsonl";

    /** NiceCatch's log: toast/vibration records, one JSON object per line. */
    private static final String CATCH_FILE =
            "/data/user_de/0/com.android.systemui/polyqon-catch.jsonl";

    /** app.js used {@code cat ... | tail -300} for history and the NotiStar export. */
    private static final int HISTORY_LIMIT = 300;

    /** app.js used {@code cat ... | tail -40} for the Nice Catch viewer. */
    private static final int CATCH_LIMIT = 40;

    /** Upper bounds so a caller cannot ask for an unbounded reply. */
    private static final int HISTORY_MAX = 1000;
    private static final int CATCH_MAX = 200;

    /**
     * Hard read cap: a corrupt or hostile file must never pull gigabytes into
     * SystemUI's heap. The writers cap their files well below this
     * (NotifHistory: 192 KiB, NiceCatch: max * 512 bytes).
     */
    private static final long MAX_READ_BYTES = 1024 * 1024L;

    private NotifChannel() {
    }

    /**
     * Runs one notification action.
     *
     * @param action  {@code history}, {@code history-clear}, {@code catch} or
     *                {@code catch-clear}; a leading {@code notif.} is accepted
     *                and stripped so both registrar split styles work
     * @param argJson JSON object, optional key {@code limit} (int)
     * @return the wire reply, never {@code null}, never a thrown exception
     */
    private static String dispatchJson(String action, String argJson) {
        try {
            String name = action == null ? "" : action.trim();
            if (name.startsWith(FAMILY + ".")) {
                name = name.substring(FAMILY.length() + 1);
            }
            JSONObject args;
            if (argJson == null || argJson.trim().isEmpty()) {
                args = new JSONObject();
            } else {
                args = new JSONObject(argJson);
            }
            if ("history".equals(name)) {
                return read(HISTORY_FILE, limit(args, HISTORY_LIMIT, HISTORY_MAX));
            }
            if ("history-clear".equals(name)) {
                return clear(HISTORY_FILE, true);
            }
            if ("catch".equals(name)) {
                return read(CATCH_FILE, limit(args, CATCH_LIMIT, CATCH_MAX));
            }
            if ("catch-clear".equals(name)) {
                return clear(CATCH_FILE, false);
            }
            return error("unknown action: " + name);
        } catch (Throwable t) {
            return error(String.valueOf(t));
        }
    }

    // ------------------------------------------------------------------ ops

    /**
     * Returns the newest {@code limit} non-empty lines of {@code path} as text,
     * exactly what {@code tail -n} piped to the app used to produce, so the
     * app-side parsing does not change.
     */
    private static String read(String path, int limit) {
        try {
            File file = new File(path);
            if (!file.isFile()) {
                // No history yet is a normal state, not an error.
                return "{\"ok\":true,\"count\":0,\"text\":\"\"}";
            }
            byte[] data;
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                long length = raf.length();
                long start = Math.max(0, length - MAX_READ_BYTES);
                raf.seek(start);
                data = new byte[(int) (length - start)];
                raf.readFully(data);
                if (start > 0) {
                    // Started mid-file: drop the partial first line.
                    int newline = indexOf(data, (byte) '\n');
                    data = newline >= 0 ? Arrays.copyOfRange(data, newline + 1, data.length) : new byte[0];
                }
            }
            String[] lines = new String(data, StandardCharsets.UTF_8).split("\n");
            int from = Math.max(0, lines.length - limit);
            StringBuilder out = new StringBuilder();
            int count = 0;
            for (int i = from; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) {
                    continue;
                }
                out.append(line).append('\n');
                count++;
            }
            return "{\"ok\":true,\"count\":" + count + ",\"text\":" + JSONObject.quote(out.toString()) + "}";
        } catch (Throwable t) {
            return error("read " + path + ": " + t);
        }
    }

    /**
     * Empties the log. {@code history-clear} deletes the file ({@code rm -f}`);
     * {@code catch-clear} truncates it in place ({@code : > file}) so the
     * existing file mode and owner survive.
     */
    private static String clear(String path, boolean delete) {
        try {
            File file = new File(path);
            if (delete && file.exists()) {
                if (!file.delete()) {
                    // Same fallback the app gets from a failed rm: truncate.
                    truncate(file);
                }
            } else if (!file.exists()) {
                // `: > file` creates the file; do the same for catch-clear.
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.flush();
                }
            } else {
                truncate(file);
            }
            return "{\"ok\":true,\"cleared\":true}";
        } catch (Throwable t) {
            return error("clear " + path + ": " + t);
        }
    }

    private static void truncate(File file) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(0);
        }
    }

    // --------------------------------------------------------------- helpers

    /** Requested line limit, clamped; a missing or non-positive value uses the old default. */
    private static int limit(JSONObject args, int fallback, int max) {
        int value = args.optInt("limit", fallback);
        if (value <= 0) {
            return fallback;
        }
        return Math.min(value, max);
    }

    private static int indexOf(byte[] data, byte needle) {
        for (int i = 0; i < data.length; i++) {
            if (data[i] == needle) {
                return i;
            }
        }
        return -1;
    }

    private static String error(String message) {
        return "{\"ok\":false,\"error\":" + JSONObject.quote(message == null ? "unknown" : message) + "}";
    }
}
