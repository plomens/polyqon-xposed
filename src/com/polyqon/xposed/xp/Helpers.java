// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached reflection replacing {@code XposedHelpers}.
 *
 * <p>Hooks run on hot paths (layout inflation, QS updates, battery callbacks),
 * so every field and method lookup is resolved once and cached by
 * {@code Class#name(+signature)}. Nothing here throws into the host: an
 * unresolvable member returns null / the passed default.
 */
public final class Helpers {

    private static final ConcurrentHashMap<String, Field> FIELDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Method> METHODS = new ConcurrentHashMap<>();
    private static final Map<Object, Map<String, Object>> EXTRAS =
            Collections.synchronizedMap(new WeakHashMap<>());

    public static Class<?> findClass(String name, ClassLoader loader) throws ClassNotFoundException {
        ClassLoader cl = loader != null ? loader : Helpers.class.getClassLoader();
        return Class.forName(name, false, cl);
    }

    public static Field findField(Class<?> type, String name) {
        if (type == null || name == null) return null;
        String key = type.getName() + "#" + name;
        Field cached = FIELDS.get(key);
        if (cached != null) return cached;
        Class<?> cursor = type;
        while (cursor != null && cursor != Object.class) {
            try {
                Field field = cursor.getDeclaredField(name);
                field.setAccessible(true);
                FIELDS.put(key, field);
                return field;
            } catch (NoSuchFieldException ignored) {
                cursor = cursor.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    public static Object getObjectField(Object target, String name) {
        if (target == null) return null;
        try {
            Field field = findField(target.getClass(), name);
            return field == null ? null : field.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    public static void setObjectField(Object target, String name, Object value) {
        if (target == null) return;
        try {
            Field field = findField(target.getClass(), name);
            if (field != null) field.set(target, value);
        } catch (Throwable ignored) {
        }
    }

    public static int getIntField(Object target, String name) {
        if (target == null) return 0;
        try {
            Field field = findField(target.getClass(), name);
            return field == null ? 0 : field.getInt(target);
        } catch (Throwable t) {
            return 0;
        }
    }

    public static void setIntField(Object target, String name, int value) {
        if (target == null) return;
        try {
            Field field = findField(target.getClass(), name);
            if (field != null) field.setInt(target, value);
        } catch (Throwable ignored) {
        }
    }

    public static boolean getBooleanField(Object target, String name) {
        if (target == null) return false;
        try {
            Field field = findField(target.getClass(), name);
            return field != null && field.getBoolean(target);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setBooleanField(Object target, String name, boolean value) {
        if (target == null) return;
        try {
            Field field = findField(target.getClass(), name);
            if (field != null) field.setBoolean(target, value);
        } catch (Throwable ignored) {
        }
    }

    public static Object callMethod(Object target, String name, Object... args) {
        if (target == null) return null;
        try {
            Method method = findMethod(target.getClass(), name, args);
            return method == null ? null : method.invoke(target, args);
        } catch (Throwable t) {
            return null;
        }
    }

    public static Object callStaticMethod(Class<?> type, String name, Object... args) {
        if (type == null) return null;
        try {
            Method method = findMethod(type, name, args);
            return method == null ? null : method.invoke(null, args);
        } catch (Throwable t) {
            return null;
        }
    }

    public static Method findMethod(Class<?> type, String name, Object... args) {
        if (type == null || name == null) return null;
        StringBuilder key = new StringBuilder(type.getName()).append('#').append(name).append('(');
        if (args != null) {
            for (Object arg : args) {
                key.append(arg == null ? "?" : arg.getClass().getName()).append(',');
            }
        }
        key.append(')');
        Method cached = METHODS.get(key.toString());
        if (cached != null) return cached;

        int wanted = args == null ? 0 : args.length;
        Class<?> cursor = type;
        while (cursor != null && cursor != Object.class) {
            for (Method candidate : cursor.getDeclaredMethods()) {
                if (!candidate.getName().equals(name)) continue;
                Class<?>[] params = candidate.getParameterTypes();
                if (params.length != wanted) continue;
                if (!compatible(params, args)) continue;
                try {
                    candidate.setAccessible(true);
                } catch (Throwable ignored) {
                }
                METHODS.put(key.toString(), candidate);
                return candidate;
            }
            cursor = cursor.getSuperclass();
        }
        return null;
    }

    private static boolean compatible(Class<?>[] params, Object[] args) {
        for (int i = 0; i < params.length; i++) {
            Object arg = args == null || i >= args.length ? null : args[i];
            Class<?> p = params[i];
            if (arg == null) {
                if (p.isPrimitive()) return false;
                continue;
            }
            Class<?> a = arg.getClass();
            if (p.isPrimitive()) {
                if (p == int.class && (a == Integer.class)) continue;
                if (p == long.class && (a == Long.class)) continue;
                if (p == boolean.class && (a == Boolean.class)) continue;
                if (p == float.class && (a == Float.class)) continue;
                if (p == double.class && (a == Double.class)) continue;
                if (p == short.class && (a == Short.class)) continue;
                if (p == byte.class && (a == Byte.class)) continue;
                if (p == char.class && (a == Character.class)) continue;
                return false;
            }
            if (!p.isAssignableFrom(a)) return false;
        }
        return true;
    }

    public static Object getAdditionalInstanceField(Object target, String key) {
        if (target == null) return null;
        Map<String, Object> map = EXTRAS.get(target);
        return map == null ? null : map.get(key);
    }

    public static Object setAdditionalInstanceField(Object target, String key, Object value) {
        if (target == null) return null;
        Map<String, Object> map;
        synchronized (EXTRAS) {
            map = EXTRAS.get(target);
            if (map == null) {
                map = new ConcurrentHashMap<>();
                EXTRAS.put(target, map);
            }
        }
        return map.put(key, value);
    }

    private Helpers() {
    }
}
