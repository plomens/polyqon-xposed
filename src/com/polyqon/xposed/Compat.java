// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import java.util.Set;

/**
 * Small, never-throwing helpers shared by every hook.
 *
 * <p>Class lookups use {@code Class.forName(name, false, loader)} so a missing
 * class costs nothing (no static initialiser of the target runs) and never
 * escapes as a {@link NoClassDefFoundError}.
 *
 * <p>Since P3 the literal name is only the first attempt: when a name from a
 * hook's fixed list is gone (a monthly patch moved the class), {@link Targets}
 * resolves the same logical object from its structure — DexKit matchers first,
 * a native-free dex scan second — and hands the class back here. When nothing
 * matches, the old null is returned, so a failed resolve degrades to exactly
 * today's behaviour.
 */
public final class Compat {

    public static Class<?> findClass(ClassLoader loader, String name) {
        Class<?> direct = literal(loader, name);
        if (direct != null) return direct;
        return Targets.classForLiteral(loader, name);
    }

    /** The plain {@code Class.forName} attempt, without the structural fallback. */
    static Class<?> literal(ClassLoader loader, String name) {
        try {
            if (loader == null || name == null || name.isEmpty()) return null;
            return Class.forName(name, false, loader);
        } catch (Throwable t) {
            return null;
        }
    }

    public static Class<?> firstClass(ClassLoader loader, String... names) {
        if (names == null) return null;
        for (String name : names) {
            Class<?> found = findClass(loader, name);
            if (found != null) return found;
        }
        return null;
    }

    public static String firstClassName(ClassLoader loader, String... names) {
        if (names == null) return "";
        for (String name : names) {
            if (findClass(loader, name) != null) return name;
        }
        return "";
    }

    public static String missingClasses(String... names) {
        return "class not found: " + join(names, " / ");
    }

    /**
     * Xposed returns the set of hooked members; an empty set means the class
     * exists but no matching member did. Unknown/null sets count as attached so
     * a fork that returns nothing is not reported as broken.
     */
    public static boolean attached(Object hookSet) {
        try {
            if (hookSet instanceof Set) return !((Set<?>) hookSet).isEmpty();
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * True when {@code type} itself declares a method with this name.
     *
     * <p>{@code hookAllMethods} only sees declared members, so an inherited
     * {@code onFinishInflate} / {@code onAttachedToWindow} hook returns an empty
     * set and the feature silently does nothing. Call sites that keep a
     * cross-version fallback use this to install the hook only where the
     * method really exists, instead of registering a no-op.
     */
    public static boolean declares(Class<?> type, String method) {
        try {
            if (type == null || method == null) return false;
            for (java.lang.reflect.Method candidate : type.getDeclaredMethods()) {
                if (method.equals(candidate.getName())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static String join(String[] parts, String separator) {
        StringBuilder sb = new StringBuilder();
        if (parts != null) {
            for (String part : parts) {
                if (sb.length() > 0) sb.append(separator);
                sb.append(part);
            }
        }
        return sb.toString();
    }

    public static String simpleName(Class<?> type) {
        try {
            return type == null ? "?" : type.getSimpleName();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** A field by name, or null when this ROM does not have it. */
    static java.lang.reflect.Field fieldOrNull(Class<?> type, String name) {
        try {
            java.lang.reflect.Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (Throwable t) {
            return null;
        }
    }

    private Compat() {
    }
}
