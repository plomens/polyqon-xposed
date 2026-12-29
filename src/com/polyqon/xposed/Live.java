// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Live settings — the difference between a plugin-style theme and "restart the
 * screen every time".
 *
 * <p>Two halves, both required:
 * <ol>
 *   <li>Hooks read their key at <em>use</em> time ({@link Config} re-reads the
 *       file when its stamp changes), so the next time SystemUI paints anything
 *       the new value is what it gets.</li>
 *   <li>Something has to make SystemUI paint again. That is this class: a small
 *       watcher bumps a generation counter when the file changes and re-runs the
 *       actions the hooks registered — repaint the shade, re-tint the status
 *       bar, restyle the clocks. No process start, no black screen.</li>
 * </ol>
 *
 * <p>Everything runs on the main thread (view work must) and every action is
 * wrapped: a broken action can never take SystemUI down.
 */
final class Live {

    private static final String TAG = "live";
    private static final long POLL_MS = 400L;

    /**
     * Where the watcher proves it ran. The app reads this after Apply: if the
     * timestamp did not move, the module did not see the change (framework not
     * loaded, or the file unreadable) and the app can say so instead of leaving
     * the user guessing.
     */
    private static final String[] BEAT_PATHS = {
            "/data/local/tmp/polyqon-live.txt",
            "/data/user_de/0/com.android.systemui/polyqon-live.txt",
            // The app's own root shell cannot see another app's device-encrypted
            // dir, so the confirmation line it reads was always empty and every
            // card said "the module did not confirm this change" (verified on a
            // retail Fold 6, 2026-11-19). /data/adb/polyqon_state is the one
            // place both SystemUI and the app can read.
            "/data/adb/polyqon_state/polyqon-live.txt"
    };

    private static final Map<String, Runnable> ACTIONS = new WeakHashMap<>();
    private static volatile boolean started;
    private static Handler main;

    private Live() {
    }

    /** Registers (or replaces, by name) a re-apply action. */
    static void onConfig(String name, Runnable action) {
        if (name == null || action == null) return;
        synchronized (ACTIONS) {
            ACTIONS.put(name, action);
        }
        start();
    }

    /** Runs every action now — used when a hook knows its view just appeared. */
    static void reapply() {
        dispatch();
    }

    /** Main-thread dispatch for callers on a Binder/background thread (remote prefs). */
    static void reapplyAsync() {
        try {
            Handler handler = main;
            if (handler == null) {
                start();
                handler = main;
            }
            if (handler == null) {
                dispatch();
                return;
            }
            handler.post(new Runnable() {
                @Override
                public void run() {
                    dispatch();
                }
            });
        } catch (Throwable t) {
            XLog.once(TAG + ":async", "[PolyQon] live async: " + t);
        }
    }

    private static void start() {
        if (started) return;
        synchronized (Live.class) {
            if (started) return;
            started = true;
        }
        try {
            main = new Handler(Looper.getMainLooper());
        } catch (Throwable t) {
            XLog.error(TAG, "no main looper", t);
            return;
        }
        Thread watcher = new Thread(new Runnable() {
            @Override
            public void run() {
                // A dead watcher is silent: settings stop applying and nothing
                // says why. So the loop cannot exit — every failure is caught and
                // the loop keeps polling.
                while (true) {
                    long seen;
                    try {
                        seen = Config.pump();
                    } catch (Throwable t) {
                        seen = Config.generation();
                    }
                    try {
                        Thread.sleep(POLL_MS);
                        long now = Config.pump();
                        if (now != seen) {
                            final Handler handler = main;
                            if (handler != null) {
                                handler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        dispatch();
                                    }
                                });
                            }
                        }
                    } catch (Throwable t) {
                        XLog.once(TAG + ":tick", "[PolyQon] live watcher: " + t);
                    }
                }
            }
        }, "PolyQon-live");
        watcher.setDaemon(true);
        watcher.setPriority(Thread.MIN_PRIORITY);
        try {
            watcher.start();
            XLog.once(TAG, "[PolyQon] live settings watcher started (no restart needed)");
        } catch (Throwable t) {
            XLog.error(TAG, "watcher failed to start", t);
        }
    }

    /** Writes the heartbeat; never throws. */
    private static void beat(long generation, int actions) {
        String line = "at=" + System.currentTimeMillis()
                + " generation=" + generation
                + " actions=" + actions
                + " pid=" + android.os.Process.myPid() + "\n";
        // Write EVERY readable path, not just the first that works: the app's
        // root shell cannot see SystemUI's device-encrypted dir, so stopping at
        // the first success left it reading a stale line.
        for (String path : BEAT_PATHS) {
            try {
                java.io.FileOutputStream out = new java.io.FileOutputStream(path, false);
                out.write(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void dispatch() {
        List<Map.Entry<String, Runnable>> snapshot;
        synchronized (ACTIONS) {
            snapshot = new ArrayList<>(ACTIONS.entrySet());
        }
        for (Map.Entry<String, Runnable> entry : snapshot) {
            try {
                entry.getValue().run();
            } catch (Throwable t) {
                XLog.once(TAG + ":fail:" + entry.getKey(),
                        "[PolyQon] live re-apply failed (" + entry.getKey() + "): " + t);
            }
        }
        beat(Config.generation(), snapshot.size());
    }
}
