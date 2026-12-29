// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.SharedPreferences;
import io.github.libxposed.api.XposedInterface;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Configuration transport.
 *
 * <p>Two backends, always in the same priority order:
 * <ol>
 *   <li><b>remote</b> — the framework's remote preferences store
 *       ({@code XposedInterface.getRemotePreferences("polyqon")}). The store is
 *       owned by Vector/LSPosed in its daemon database, so it is not a file this
 *       module's target processes (or anything else) can read off the disk: no
 *       {@code /data/local/tmp} file, no SELinux rule, no world-readable
 *       configuration.</li>
 *   <li><b>file</b> — the shipped {@code key=value} files (see {@link Config}),
 *       kept for exactly one release as the fallback for a phone whose framework
 *       has not delivered the store yet.</li>
 * </ol>
 *
 * <p>Read order is <em>per key</em>: a value present in the remote store wins;
 * a key the store does not have falls through to the file. That keeps a
 * half-migrated phone working — the old file still answers for keys the app has
 * not pushed yet.
 *
 * <p><b>No per-frame Binder calls.</b> {@link #attach} performs exactly one
 * {@code getAll()} call and then a change listener keeps a local
 * {@link ConcurrentHashMap} in step; every {@link #get} is a map lookup. A live
 * edit in the app therefore lands in the SystemUI process as a change callback,
 * bumps {@link #generation()}, and the hook that reads the key at use time picks
 * the new value up without a restart.
 */
public final class Prefs {

    /** Remote preference group, i.e. the store name. Also the app's group. */
    public static final String STORE = "polyqon";

    /** Remote values, flattened to strings: the schema is key -> string. */
    private static final ConcurrentHashMap<String, String> CACHE = new ConcurrentHashMap<>();

    private static final AtomicLong GENERATION = new AtomicLong();

    /** The framework store, or null while only the file backend is available. */
    private static volatile SharedPreferences store;

    /** Set once {@link #attach} has seen a framework interface (for diagnostics). */
    private static volatile boolean attempted;

    private Prefs() {
    }

    /**
     * Binds the framework store to this process. Called once from
     * {@code onModuleLoaded} and again from {@code onHotReloaded}: a hot reload
     * hands over a new interface and the previous generation's preferences are
     * frozen, so the binding is replaced rather than kept.
     *
     * <p>Every framework call is guarded: a framework without remote capability
     * throws, returns null, or has a dead binder — in all three cases the module
     * keeps working on the file backend.
     */
    public static synchronized void attach(XposedInterface api) {
        if (api == null) return;
        attempted = true;
        try {
            SharedPreferences fresh = api.getRemotePreferences(STORE);
            if (fresh == null) return;                       // file backend only
            Map<String, ?> all = fresh.getAll();             // one Binder call, here
            CACHE.clear();
            if (all != null) {
                for (Map.Entry<String, ?> entry : all.entrySet()) {
                    String key = entry.getKey();
                    Object value = entry.getValue();
                    if (key != null && value != null) CACHE.put(key, String.valueOf(value));
                }
            }
            fresh.registerOnSharedPreferenceChangeListener(LISTENER);
            store = fresh;
            GENERATION.incrementAndGet();
        } catch (Throwable ignored) {
            // No remote store in this framework/process: Config stays on the file.
        }
    }

    /** True when the remote store is bound to this process. */
    public static boolean available() {
        return store != null;
    }

    /** True once a framework interface was offered, even if it had no store. */
    public static boolean attempted() {
        return attempted;
    }

    /** Cached remote value, or null when the store has no such key. */
    public static String get(String key) {
        if (key == null) return null;
        try {
            return CACHE.get(key);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Bumped on every remote change, so a live watcher can act on it. */
    public static long generation() {
        return GENERATION.get();
    }

    /** "remote:polyqon" when the store is in force, "" otherwise. */
    public static String describe() {
        return store == null ? "" : "remote:" + STORE;
    }

    /**
     * Writes one key into the remote store. Used by nothing inside the hooked
     * processes (the app owns writes); exposed so the module can record its own
     * state if it ever has to. Returns false when no store is bound.
     */
    public static boolean put(String key, String value) {
        SharedPreferences current = store;
        if (current == null || key == null) return false;
        try {
            boolean ok = current.edit().putString(key, value).commit();
            if (ok) {
                if (value == null) CACHE.remove(key);
                else CACHE.put(key, value);
                GENERATION.incrementAndGet();
            }
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The framework pushes each changed key here. Updating the local map and
     * the generation is the whole job — no Binder call, no I/O, safe on the
     * calling (framework) thread.
     */
    private static final SharedPreferences.OnSharedPreferenceChangeListener LISTENER =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
                    try {
                        if (key == null) {
                            // clear() sends a null key; rebuild from the store.
                            CACHE.clear();
                            Map<String, ?> all = prefs.getAll();
                            if (all != null) {
                                for (Map.Entry<String, ?> entry : all.entrySet()) {
                                    Object value = entry.getValue();
                                    if (entry.getKey() != null && value != null) {
                                        CACHE.put(entry.getKey(), String.valueOf(value));
                                    }
                                }
                            }
                        } else {
                            String value = prefs.getString(key, null);
                            if (value == null) CACHE.remove(key);
                            else CACHE.put(key, value);
                        }
                        GENERATION.incrementAndGet();
                        // A remote write is the app's Apply/slider path: repaint the tracked
                        // views immediately (Good Lock-style) instead of waiting for the poll.
                        Live.reapplyAsync();
                    } catch (Throwable ignored) {
                    }
                }
            };
}
