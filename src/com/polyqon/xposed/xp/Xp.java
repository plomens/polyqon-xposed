// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The module's only door to the framework.
 *
 * <p>PolyQon is on the modern libxposed API (102) and therefore has no
 * {@code de.robv.android.xposed.*} anywhere: this class owns the interface the
 * framework hands us in {@code onModuleLoaded}, plus the small legacy-shaped
 * helpers the existing hook classes were written against. Every hook goes
 * through {@link #hook(Executable, MethodHook)} so three rules are enforced in
 * one place:
 * <ul>
 *   <li>{@code deoptimize()} runs before the hook (ART inlines getters on 15/16),</li>
 *   <li>exceptions are PROTECTIVE — a broken hook falls through to the original
 *       instead of taking SystemUI down,</li>
 *   <li>every handle is tracked, so a hot reload can unhook everything and
 *       re-install without killing the process.</li>
 * </ul>
 */
public final class Xp {

    private static final CopyOnWriteArrayList<XposedInterface.HookHandle> HANDLES =
            new CopyOnWriteArrayList<>();
    private static volatile XposedInterface api;

    /** Called from {@code onModuleLoaded}; the interface is the module object. */
    public static void install(XposedInterface instance) {
        api = instance;
    }

    public static XposedInterface api() {
        return api;
    }

    public static boolean ready() {
        return api != null;
    }

    public static void log(String message) {
        if (message == null) return;
        XposedInterface a = api;
        if (a != null) {
            try {
                a.log(android.util.Log.INFO, "PolyQon", message);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            android.util.Log.i("PolyQon", message);
        } catch (Throwable ignored) {
        }
    }

    public static void log(String message, Throwable error) {
        XposedInterface a = api;
        if (a != null && error != null) {
            try {
                a.log(android.util.Log.WARN, "PolyQon", message, error);
                return;
            } catch (Throwable ignored) {
            }
        }
        log(message + (error == null ? "" : ": " + error));
    }

    /** Declared methods with this exact name (same member set the legacy API saw). */
    public static Set<XposedInterface.HookHandle> hookAllMethods(
            Class<?> type, String name, MethodHook hook) {
        Set<XposedInterface.HookHandle> installed = new LinkedHashSet<>();
        if (type == null || name == null || hook == null) return installed;
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(name)) continue;
            XposedInterface.HookHandle handle = hook(method, hook);
            if (handle != null) installed.add(handle);
        }
        return installed;
    }

    /** Declared constructors; the legacy name is kept because call sites use it. */
    public static Set<XposedInterface.HookHandle> hookAllConstructors(
            Class<?> type, MethodHook hook) {
        Set<XposedInterface.HookHandle> installed = new LinkedHashSet<>();
        if (type == null || hook == null) return installed;
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            XposedInterface.HookHandle handle = hook(constructor, hook);
            if (handle != null) installed.add(handle);
        }
        return installed;
    }

    public static XposedInterface.HookHandle hook(Executable executable, MethodHook hook) {
        XposedInterface a = api;
        if (a == null || executable == null || hook == null) return null;
        try {
            // Mandatory on One UI 7/8: ART inlines most removed methods.
            try {
                a.deoptimize(executable);
            } catch (Throwable ignored) {
            }
            XposedInterface.HookHandle handle = a.hook(executable)
                    .setPriority(hook.priority())
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(hook);
            HANDLES.add(handle);
            return handle;
        } catch (Throwable t) {
            log("hook failed: " + executable, t);
            return null;
        }
    }

    /** Number of live handles — the status screen quotes it. */
    public static int count() {
        return HANDLES.size();
    }

    /** Hot reload: the framework keeps the old handles, we drop them ourselves. */
    public static void unhookAll() {
        for (XposedInterface.HookHandle handle : HANDLES) {
            try {
                handle.unhook();
            } catch (Throwable ignored) {
            }
        }
        HANDLES.clear();
    }
}
