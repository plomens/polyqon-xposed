// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import com.polyqon.xposed.xp.Xp;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * DexKit matcher tier of {@link Targets}.
 *
 * <p>DexKit parses SystemUI's own dex with its native library
 * ({@code libdexkit.so}) and answers "which class has this superclass and these
 * members", which is exactly what a firmware-proof lookup needs.
 *
 * <p>Two facts drive the shape of this class, both checked against
 * {@code org.luckypray:dexkit:2.0.2}:
 * <ul>
 *   <li>the AAR ships {@code jni/{arm64-v8a,armeabi-v7a,x86,x86_64}/libdexkit.so};
 *       {@code libdexkit.so} needs only {@code libc/libm/libdl/liblog/libz}
 *       (statically linked, no {@code libc++_shared}), so the arm64 build is
 *       self-contained;</li>
 *   <li>{@code classes.jar} contains <b>no</b> Kotlin runtime (only
 *       {@code org.luckypray.*}), while the POM lists
 *       {@code kotlin-stdlib:1.5.0} and {@code flatbuffers-java:23.5.26} as
 *       runtime dependencies.</li>
 * </ul>
 *
 * <p>Therefore the tier is <b>optional by construction</b>: the native library
 * is located and loaded here, every failure is caught and turned into a reason
 * string, and {@link Targets} simply falls through to {@link DexScan}. The
 * module never references a DexKit type in a field or a method signature, so a
 * build without the jar (or a SystemUI that refuses the library) still loads.
 */
final class DexKitEngine {

    private static final String TAG = "targets:dexkit";
    private static final String LIB = "dexkit";
    private static final String ABI = "arm64-v8a";
    private static final String LIB_ENTRY = "lib/" + ABI + "/lib" + LIB + ".so";
    private static final Object LOCK = new Object();

    private static volatile boolean libTried;
    private static volatile boolean libOk;
    private static volatile String reason = "not initialised yet";

    /** DexKitBridge, kept as Object so this class loads without the jar present. */
    private static volatile Object bridge;
    private static volatile ClassLoader bridgeLoader;

    private DexKitEngine() {
    }

    /**
     * True when the native library could be loaded. Cheap after the first call;
     * never throws, and never attempts a second load in the same process.
     */
    static boolean available(Context context) {
        if (libTried) return libOk;
        if (context == null) {
            // The library has to be extracted into SystemUI's code cache, and before
            // SystemUI's Application exists there is no such directory. That is not a
            // verdict on this firmware, so it is not remembered as one.
            reason = "no SystemUI context yet (no extraction directory)";
            return false;
        }
        synchronized (LOCK) {
            if (libTried) return libOk;
            libTried = true;
            try {
                libOk = loadNative(context);
            } catch (Throwable t) {
                libOk = false;
                reason = "native load failed: " + t;
            }
            if (!libOk) {
                XLog.once(TAG, "[PolyQon] resolve: DexKit tier disabled — " + reason);
            }
            return libOk;
        }
    }

    /** Why the DexKit tier is unavailable; "" when it is available. */
    static String reason() {
        return reason;
    }

    /**
     * One DexKit query for a target.
     *
     * @param strict true to also require the field/string anchors (rank 3), false
     *               to require only the superclass and the method anchors (rank 4)
     * @return candidate class names, best-effort: empty on any failure
     */
    static List<String> find(ClassLoader loader, String key, long deadline, boolean strict) {
        List<String> names = new ArrayList<>();
        try {
            if (loader == null || !available(Targets.context())) return names;

            Object handle = bridge(loader);
            if (handle == null) return names;

            String superDescriptor = Targets.superDescriptor(key);
            if (superDescriptor == null || superDescriptor.isEmpty()) return names;

            org.luckypray.dexkit.query.matchers.ClassMatcher matcher =
                    new org.luckypray.dexkit.query.matchers.ClassMatcher()
                            .superClass(superDescriptor.replace('.', '/'));
            for (String method : Targets.anchors(key, false)) {
                matcher.addMethod(new org.luckypray.dexkit.query.matchers.MethodMatcher(method));
            }
            if (strict) {
                String[] fields = Targets.anchors(key, true);
                if (fields.length > 0) matcher.addFieldForName(fields[0]);
                String[] strings = Targets.strings(key);
                if (strings.length > 0) matcher.usingStrings(strings);
            }

            org.luckypray.dexkit.query.FindClass query = org.luckypray.dexkit.query.FindClass.create();
            query.matcher(matcher);

            Object result = ((org.luckypray.dexkit.DexKitBridge) handle).findClass(query);
            if (result instanceof Iterable) {
                for (Object item : (Iterable<?>) result) {
                    String name = nameOf(item);
                    if (name != null && !name.isEmpty()) names.add(name);
                }
            }
            if (android.os.SystemClock.uptimeMillis() > deadline) {
                long over = android.os.SystemClock.uptimeMillis() - deadline;
                XLog.once(TAG + ":slow:" + key, "[PolyQon] resolve: DexKit query for " + key
                        + " took " + over + " ms past its budget");
            }
        } catch (Throwable t) {
            // Includes NoClassDefFoundError (Kotlin runtime absent) and any native fault.
            reason = "query failed: " + t;
            XLog.once(TAG + ":query", "[PolyQon] resolve: DexKit query failed — " + t);
        }
        return names;
    }

    // ---- bridge ------------------------------------------------------------

    private static Object bridge(ClassLoader loader) {
        try {
            Object current = bridge;
            if (current != null && bridgeLoader == loader) return current;
            synchronized (LOCK) {
                if (bridge != null && bridgeLoader == loader) return bridge;
                closeQuietly(bridge);
                bridge = null;
                // true = parse from the class loader's own dex (SystemUI's), not from
                // a path: the path differs per firmware and per split install.
                bridge = org.luckypray.dexkit.DexKitBridge.create(loader, true);
                bridgeLoader = loader;
                reason = "";
                XLog.once(TAG + ":bridge", "[PolyQon] resolve: DexKit bridge ready ("
                        + ((org.luckypray.dexkit.DexKitBridge) bridge).getDexNum() + " dex)");
                return bridge;
            }
        } catch (Throwable t) {
            reason = "bridge unavailable: " + t;
            XLog.once(TAG + ":bridge:fail", "[PolyQon] resolve: DexKit bridge unavailable — " + t);
            return null;
        }
    }

    private static void closeQuietly(Object handle) {
        try {
            if (handle instanceof java.io.Closeable) ((java.io.Closeable) handle).close();
        } catch (Throwable ignored) {
        }
    }

    // ---- native library ----------------------------------------------------

    private static boolean loadNative(Context context) {
        // 1. A library already on SystemUI's native search path (some frameworks
        //    preload module libraries; then there is nothing to extract).
        try {
            System.loadLibrary(LIB);
            reason = "";
            return true;
        } catch (Throwable direct) {
            // Expected: a module APK's lib/ is not on SystemUI's search path.
        }

        // 2. Extract the packaged arm64 build from our own APK and load it by path.
        File apk = moduleApk();
        if (apk == null) {
            reason = "no module apk path (ApplicationInfo.sourceDir unavailable)";
            return false;
        }
        if (!android.os.Process.is64Bit()) {
            // Only arm64-v8a is packaged; a 32-bit SystemUI would need armeabi-v7a.
            reason = "SystemUI process is 32-bit; only " + ABI + " is packaged";
            return false;
        }
        File out = extractOnce(context, apk);
        if (out == null) {
            reason = LIB_ENTRY + " is not inside the module apk";
            return false;
        }
        try {
            System.load(out.getAbsolutePath());
            reason = "";
            return true;
        } catch (Throwable t) {
            reason = "dlopen refused for " + out.getAbsolutePath() + ": " + t;
            return false;
        }
    }

    /** The module's own APK, from the framework, not from a hardcoded path. */
    private static File moduleApk() {
        try {
            if (Xp.api() == null) return null;
            ApplicationInfo info = Xp.api().getModuleApplicationInfo();
            if (info == null || info.sourceDir == null) return null;
            File file = new File(info.sourceDir);
            return file.isFile() ? file : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Extracts lib/arm64-v8a/libdexkit.so into a directory we can execute from. */
    private static File extractOnce(Context context, File apk) {
        try {
            File dir = context != null ? context.getCodeCacheDir() : null;
            if (dir == null) return null;
            if (!dir.exists() && !dir.mkdirs()) return null;

            File out = new File(dir, "lib" + LIB + "-" + ABI + ".so");
            long apkStamp = apk.lastModified();
            if (out.isFile() && out.length() > 0 && out.lastModified() >= apkStamp) return out;

            ZipFile zip = null;
            InputStream in = null;
            OutputStream stream = null;
            try {
                zip = new ZipFile(apk);
                ZipEntry entry = zip.getEntry(LIB_ENTRY);
                if (entry == null) return null;
                in = zip.getInputStream(entry);
                File temp = new File(dir, out.getName() + ".tmp");
                stream = new FileOutputStream(temp);
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) stream.write(buffer, 0, read);
                stream.flush();
                ((FileOutputStream) stream).getFD().sync();
                stream.close();
                stream = null;
                if (!temp.renameTo(out)) {
                    // A rename across a live file fails when the previous copy is
                    // still mapped; keep the temp name and load that instead.
                    return temp;
                }
                if (!out.setLastModified(apkStamp)) {
                    XLog.once(TAG + ":stamp", "[PolyQon] resolve: cannot stamp extracted libdexkit.so");
                }
                return out;
            } finally {
                closeQuietly(in);
                closeQuietly(stream);
                closeQuietly(zip);
            }
        } catch (Throwable t) {
            reason = "extract failed: " + t;
            XLog.once(TAG + ":extract", "[PolyQon] resolve: cannot extract libdexkit.so — " + t);
            return null;
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            if (closeable != null) closeable.close();
        } catch (Throwable ignored) {
        }
    }

    /** DexKit's ClassData#getName is dotted; accept both shapes. */
    private static String nameOf(Object item) {
        try {
            Object value = item.getClass().getMethod("getName").invoke(item);
            if (!(value instanceof String)) return null;
            String name = (String) value;
            if (name.startsWith("L") && name.endsWith(";")) {
                name = name.substring(1, name.length() - 1).replace('/', '.');
            }
            return name;
        } catch (Throwable t) {
            return null;
        }
    }
}
