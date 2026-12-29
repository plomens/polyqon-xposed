// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.Xp;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Logging helper.
 *
 * <p>Hooks run on hot paths (layout inflation, battery callbacks, QS updates),
 * so a single broken build must not flood logcat with the same stack trace.
 * Every key is logged at most {@link #MAX_PER_KEY} times per process, then a
 * single "suppressed" line is emitted. The last {@link #TAIL} lines are kept in
 * memory so the status file can include a short, support-friendly tail.
 */
public final class XLog {

    private static final int MAX_PER_KEY = 3;
    private static final int TAIL = 30;

    private static final ConcurrentHashMap<String, AtomicInteger> SEEN = new ConcurrentHashMap<>();
    private static final ArrayDeque<String> TAIL_LINES = new ArrayDeque<>();

    public static void info(String message) {
        write(message);
    }

    /** Logs the first few occurrences of a key; later ones are counted, not printed. */
    public static void once(String key, String message) {
        try {
            AtomicInteger counter = SEEN.get(key);
            if (counter == null) {
                AtomicInteger created = new AtomicInteger();
                AtomicInteger previous = SEEN.putIfAbsent(key, created);
                counter = previous != null ? previous : created;
            }
            int seen = counter.incrementAndGet();
            if (seen <= MAX_PER_KEY) {
                write(seen == 1 ? message : message + " (repeat " + seen + ")");
            } else if (seen == MAX_PER_KEY + 1) {
                write("[PolyQon] further '" + key + "' messages suppressed");
            }
        } catch (Throwable ignored) {
        }
    }

    public static void error(String key, String what, Throwable error) {
        once(key, "[PolyQon] " + what + ": " + (error == null ? "unknown error" : error.toString()));
    }

    /** Copy of the in-memory tail, oldest first. */
    public static List<String> tail() {
        try {
            synchronized (TAIL_LINES) {
                return new ArrayList<>(TAIL_LINES);
            }
        } catch (Throwable t) {
            return new ArrayList<>();
        }
    }

    private static void write(String message) {
        if (message == null) return;
        try {
            Xp.log(message);
        } catch (Throwable ignored) {
        }
        try {
            synchronized (TAIL_LINES) {
                TAIL_LINES.addLast(message.length() > 300 ? message.substring(0, 300) + "..." : message);
                while (TAIL_LINES.size() > TAIL) TAIL_LINES.removeFirst();
            }
        } catch (Throwable ignored) {
        }
    }

    private XLog() {
    }
}
