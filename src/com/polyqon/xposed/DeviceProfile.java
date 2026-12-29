// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.os.Build;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Never-throwing snapshot of the platform the module is loaded into.
 *
 * <p>Every probe is individually wrapped: a missing Build field, a blocked
 * hidden API or an odd Samsung property must never make this class fail to
 * initialise (a static initialiser that throws poisons the whole module).
 *
 * <p>One UI is encoded as {@code major * 10000 + minor * 100 + patch}, so
 * One UI 1.0 = 10000, One UI 7.0 = 70000 and One UI 8.5 = 80500. When the
 * Samsung property is missing the value is estimated from the SDK level and
 * flagged as estimated; when even that is impossible the value is 0 and every
 * version gate treats it as "unknown" (class presence decides instead).
 */
public final class DeviceProfile {

    /** Lowest Android this build is expected to run on (Android 8.0). */
    public static final int MIN_SDK = 26;
    /** Highest Android this build was written against (Android 17). */
    public static final int MAX_SDK = 37;
    /** One UI 1.0. */
    public static final int MIN_ONE_UI = 10000;
    /** One UI 8.5. */
    public static final int MAX_ONE_UI = 80500;

    private static final class Probe {
        int sdk;
        String release = "unknown";
        String manufacturer = "unknown";
        String model = "unknown";
        String device = "unknown";
        int oneUi;
        String oneUiSource = "";
        String semPlatform = "";
    }

    private static final Probe P = probe();

    public static final int SDK = P.sdk;
    public static final String RELEASE = P.release;
    public static final String MANUFACTURER = P.manufacturer;
    public static final String MODEL = P.model;
    public static final String DEVICE = P.device;
    public static final boolean SAMSUNG = containsSamsung(P.manufacturer);
    public static final int ONE_UI = P.oneUi;
    public static final String ONE_UI_LABEL = label(P.oneUi);
    public static final String ONE_UI_SOURCE = P.oneUiSource;
    public static final String SEM_PLATFORM = P.semPlatform;

    /** True when the device is inside the ranges this build was tested for. */
    public static boolean profileKnown() {
        try {
            if (SDK < MIN_SDK || SDK > MAX_SDK) return false;
            return ONE_UI == 0 || (ONE_UI >= MIN_ONE_UI && ONE_UI <= MAX_ONE_UI);
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when the platform is outside the known matrix: gates must be extra careful. */
    public static boolean conservative() {
        return !profileKnown();
    }

    public static boolean atLeastSdk(int sdk) {
        return SDK == 0 || SDK >= sdk;
    }

    public static boolean atMostSdk(int sdk) {
        return SDK == 0 || SDK <= sdk;
    }

    /** Unknown One UI never blocks a hook: the per-hook class check decides. */
    public static boolean atLeastOneUi(int version) {
        return ONE_UI == 0 || ONE_UI >= version;
    }

    public static boolean atMostOneUi(int version) {
        return ONE_UI == 0 || ONE_UI <= version;
    }

    public static String label(int version) {
        if (version <= 0) return "unknown";
        int major = version / 10000;
        int minor = (version % 10000) / 100;
        int patch = version % 100;
        StringBuilder sb = new StringBuilder().append(major).append('.').append(minor);
        if (patch > 0) sb.append('.').append(patch);
        return sb.toString();
    }

    public static String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append(MANUFACTURER).append(' ').append(MODEL).append(" (").append(DEVICE).append(')');
        sb.append(" | Android ").append(RELEASE).append(" (sdk ").append(SDK).append(')');
        sb.append(" | One UI ").append(ONE_UI_LABEL);
        if (!ONE_UI_SOURCE.isEmpty()) sb.append(" [").append(ONE_UI_SOURCE).append(']');
        sb.append(" | profile ").append(profileKnown() ? "known" : "unknown");
        return sb.toString();
    }

    private static Probe probe() {
        Probe p = new Probe();
        try {
            p.sdk = Build.VERSION.SDK_INT;
        } catch (Throwable ignored) {
        }
        p.release = safeString(Build.VERSION.RELEASE, "unknown");
        p.manufacturer = safeString(Build.MANUFACTURER, "unknown");
        p.model = safeString(Build.MODEL, "unknown");
        p.device = safeString(Build.DEVICE, "unknown");
        p.semPlatform = semPlatformInt();

        String outOfRange = "";
        try {
            String raw = prop("ro.build.version.oneui");
            int parsed = parseOneUi(raw);
            if (parsed > 0 && parsed <= MAX_ONE_UI) {
                p.oneUi = parsed;
                p.oneUiSource = "ro.build.version.oneui=" + raw;
            } else if (parsed > MAX_ONE_UI) {
                outOfRange = " (ro.build.version.oneui=" + raw + " ignored: out of range)";
            }
        } catch (Throwable ignored) {
        }

        // A non-Samsung device has no One UI: never estimate it there
        //. Unknown stays 0 and every
        // version gate treats it as "unknown" - class presence decides instead.
        if (p.oneUi == 0 && containsSamsung(p.manufacturer)) {
            try {
                int estimated = estimateOneUi(p.sdk);
                if (estimated > 0) {
                    p.oneUi = estimated;
                    p.oneUiSource = "estimated from sdk " + p.sdk + outOfRange;
                } else if (!outOfRange.isEmpty()) {
                    p.oneUiSource = outOfRange.trim();
                }
            } catch (Throwable ignored) {
            }
        }
        return p;
    }

    private static String safeString(String value, String fallback) {
        try {
            return value == null || value.trim().isEmpty() ? fallback : value.trim();
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static boolean containsSamsung(String manufacturer) {
        try {
            return manufacturer != null && manufacturer.toLowerCase(Locale.ROOT).contains("samsung");
        } catch (Throwable t) {
            return false;
        }
    }

    /** android.os.SystemProperties.get(key) via reflection; null when unavailable. */
    private static String prop(String key) {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Method get = systemProperties.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String semPlatformInt() {
        try {
            Field field = Build.VERSION.class.getField("SEM_PLATFORM_INT");
            Object value = field.get(null);
            return value == null ? "" : String.valueOf(value);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Accepts "80500", "8.5" or "8.5.0". Returns the encoded value or 0 when
     * the string is not a plausible One UI version.
     */
    static int parseOneUi(String raw) {
        if (raw == null) return 0;
        String text = raw.trim();
        if (text.isEmpty()) return 0;
        try {
            if (text.indexOf('.') >= 0) {
                String[] parts = text.split("\\.");
                int major = Integer.parseInt(parts[0].trim());
                int minor = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
                int patch = parts.length > 2 ? Integer.parseInt(parts[2].trim()) : 0;
                return encode(major, minor, patch);
            }
            long value = Long.parseLong(text);
            if (value >= 10000L) {
                return encode((int) (value / 10000L), (int) ((value % 10000L) / 100L), (int) (value % 100L));
            }
            if (value >= 100L) return encode((int) (value / 100L), (int) (value % 100L), 0);
            return encode((int) value, 0, 0);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int encode(int major, int minor, int patch) {
        if (major < 1 || major > 20) return 0;
        if (minor < 0 || minor > 99) return 0;
        if (patch < 0 || patch > 99) return 0;
        return (major * 10000) + (minor * 100) + patch;
    }

    /**
     * Conservative SDK -> One UI map used only when the Samsung property is
     * missing. Android 8.x is Samsung Experience, not One UI, so it maps to 0.
     */
    private static int estimateOneUi(int sdk) {
        switch (sdk) {
            case 26:
            case 27:
                return 0;
            case 28:
                return 10000;
            case 29:
                return 20000;
            case 30:
                return 30000;
            case 31:
                return 40000;
            case 32:
                return 40100;
            case 33:
                return 50000;
            case 34:
                return 60000;
            case 35:
                return 70000;
            case 36:
                return 80000;
            case 37:
                return 80500;
            default:
                return 0;
        }
    }

    private DeviceProfile() {
    }
}
