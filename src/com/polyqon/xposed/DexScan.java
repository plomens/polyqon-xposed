// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import dalvik.system.DexFile;
import java.io.File;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Native-free structural scan, the tier that runs when
 * {@link DexKitEngine} cannot load its library inside SystemUI.
 *
 * <p>{@code dalvik.system.DexFile(File)} + {@code entries()} are public API and
 * need no native library, no extra permission and no reflection on SystemUI's
 * own members: the APK is opened read-only, only class <em>names</em> are
 * enumerated, and each plausible name is then loaded with
 * {@code Class.forName(name, false, loader)} (no static initialiser) and checked
 * by {@link Targets} with plain reflection.
 *
 * <p>The scan is bounded twice: by a name filter (package + simple-name hint,
 * widened once) and by {@link Targets}' class-load budget, so a firmware with an
 * unusual dex layout cannot stall SystemUI's startup.
 */
@SuppressWarnings("deprecation")
final class DexScan {

    private static final String TAG = "targets:dexscan";
    /** Where SystemUI lives on the Android 16 retail image; used only when no Context exists. */
    private static final String[] FALLBACK_PATHS = {
            "/system/priv-app/SystemUI/SystemUI.apk",
            "/system_ext/priv-app/SystemUI/SystemUI.apk",
            "/product/priv-app/SystemUI/SystemUI.apk",
    };
    /** Never hand more than this many names back, each costs a Class.forName. */
    private static final int MAX_NAMES = 400;

    private static volatile String lastReason = "";

    private DexScan() {
    }

    /** True when at least one readable dex source was found. */
    static boolean available(Context context) {
        return source(context) != null;
    }

    /** Last failure reason, for the status line. */
    static String reason() {
        return lastReason;
    }

    /**
     * @return candidate class names under {@code pkg}, preferring names that
     *         contain {@code hint}; empty when the dex cannot be read
     */
    static List<String> find(ClassLoader loader, String pkg, String hint, Context context,
                             long deadline, int maxNames) {
        List<String> names = new ArrayList<>();
        File source = source(context);
        if (source == null) {
            lastReason = "no readable SystemUI dex";
            return names;
        }
        DexFile dex = null;
        try {
            dex = new DexFile(source);
            List<String> all = new ArrayList<>();
            Enumeration<String> entries = dex.entries();
            while (entries.hasMoreElements()) {
                if (android.os.SystemClock.uptimeMillis() > deadline) {
                    lastReason = "budget exhausted while enumerating " + source;
                    break;
                }
                String name = normalise(entries.nextElement());
                if (name.isEmpty() || !name.startsWith(pkg)) continue;
                if (name.indexOf("$$ExternalSyntheticLambda") >= 0) continue;
                all.add(name);
            }
            // Pass 1: the simple name still carries the old hint (QSClock, *BatteryMeterView*).
            for (String name : all) {
                if (hint.isEmpty() || simpleName(name).contains(hint)) names.add(name);
                if (names.size() >= Math.min(MAX_NAMES, maxNames)) break;
            }
            // Pass 2: the hint is gone too. Widen to the whole package, still bounded.
            if (names.isEmpty()) {
                for (String name : all) {
                    names.add(name);
                    if (names.size() >= Math.min(MAX_NAMES, maxNames)) break;
                }
            }
            if (names.isEmpty()) {
                lastReason = "no class under " + pkg + " in " + source.getName();
            }
        } catch (Throwable t) {
            lastReason = "DexFile scan failed for " + source + ": " + t;
            XLog.once(TAG, "[PolyQon] resolve: " + lastReason);
        } finally {
            try {
                if (dex != null) dex.close();
            } catch (Throwable ignored) {
            }
        }
        return names;
    }

    /** SystemUI's own APK from its Context, else the known retail paths. */
    private static File source(Context context) {
        try {
            if (context != null && context.getApplicationInfo() != null) {
                String dir = context.getApplicationInfo().sourceDir;
                if (dir != null) {
                    File file = new File(dir);
                    if (file.isFile() && file.canRead()) return file;
                }
            }
        } catch (Throwable ignored) {
        }
        for (String path : FALLBACK_PATHS) {
            try {
                File file = new File(path);
                if (file.isFile() && file.canRead()) return file;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** {@code entries()} yields dotted names on ART; accept descriptors too. */
    private static String normalise(String entry) {
        if (entry == null) return "";
        String name = entry;
        if (name.startsWith("L") && name.endsWith(";")) {
            name = name.substring(1, name.length() - 1).replace('/', '.');
        }
        return name;
    }

    private static String simpleName(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }
}
