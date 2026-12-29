// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import com.polyqon.xposed.xp.Helpers;

/**
 * Resource overlays through the platform API, not a compiled APK.
 *
 * <p>Why this works: the module runs inside SystemUI, which holds
 * {@code CHANGE_OVERLAY_PACKAGES} (verified on the device:
 * {@code dumpsys package com.android.systemui} → granted=true). AOSP's own
 * {@code ThemeOverlayController} uses exactly these classes for Monet, so a
 * dimen or integer can be replaced without aapt2, signing or a JVM — the shell
 * {@code cmd overlay fabricate} cannot do this (its TYPE_MAP has only
 * colour/string/drawable).
 *
 * <p>Every call is reflective and cached; any refusal is reported as SKIPPED
 * with the real error. Nothing here may throw into SystemUI.
 */
final class RroEngine {

    private static final String TAG = "rro_engine";

    static final String SYSTEMUI = "com.android.systemui";
    static final String ANDROID = "android";
    static final String OURS = "com.polyqon.xposed";
    static final String SUI_OVERLAY = "polyqon.res.systemui";
    static final String FW_OVERLAY = "polyqon.res.android";

    private static Method newTransaction;
    private static Constructor<?> txBuilderCtor;
    private static Method txRegister;
    private static Method txSetEnabled;
    private static Method txBuild;
    private static Method getIdentifier;
    private static Method registerFabricated;
    private static Method commit;
    private static Method setEnabled;
    private static Constructor<?> builderCtor;
    private static Method setResourceValueInt;
    private static Method setResourceValueString;
    private static Method build;

    static String hook(Context context, ClassLoader classLoader) {
        if (!Config.getBoolean("rro_engine", false)) {
            StatusReport.record(TAG, StatusReport.SKIPPED, "disabled (rro_engine=false)");
            return "disabled (rro_engine=false)";
        }
        try {
            if (!resolve(classLoader)) {
                StatusReport.record(TAG, StatusReport.SKIPPED, "overlay API not on this build");
                return "overlay API not on this build";
            }
            Object overlayManager = context.getSystemService(Context.OVERLAY_SERVICE);
            if (overlayManager == null) {
                StatusReport.record(TAG, StatusReport.SKIPPED, "no OverlayManager service");
                return "no OverlayManager service";
            }
            int applied = 0;
            applied += applySystemUi(overlayManager);
            applied += applyFramework(overlayManager);
            StatusReport.record(TAG, applied > 0 ? StatusReport.INSTALLED : StatusReport.SKIPPED,
                    applied + " value(s) committed");
            XLog.once(TAG, "[PolyQon] resource overlays: " + applied + " value(s) committed");
        } catch (Throwable t) {
            XLog.error(TAG, "resource overlay failed", t);
            StatusReport.record(TAG, StatusReport.FAILED, String.valueOf(t));
        }
        return null;
    }

    /** Turns the feature off everywhere — used by the crash guard and the app's kill switch. */
    static void disableAll(Context context) {
        try {
            Object om = context.getSystemService(Context.OVERLAY_SERVICE);
            if (om == null || !resolve(context.getClassLoader())) return;
            for (String name : new String[]{SYSTEMUI + ":" + SUI_OVERLAY, SYSTEMUI + ":" + FW_OVERLAY}) {
                try {
                    setEnabled.invoke(om, name, false, android.os.Process.myUserHandle());
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static int applySystemUi(Object overlayManager) {
        Object builder = newBuilder(SYSTEMUI, SUI_OVERLAY, SYSTEMUI);
        if (builder == null) return 0;
        int n = 0;
        int height = Config.getInt("sb_height", 0);
        if (height > 0) n += addDimen(builder, SYSTEMUI + ":dimen/status_bar_height", height);
        int icon = Config.getInt("sb_icon_size", 0);
        if (icon > 0) n += addDimen(builder, SYSTEMUI + ":dimen/status_bar_icon_drawing_size", icon);
        int limit = Config.getInt("notif_icons_limit", 0);
        if (limit > 0) {
            n += addInt(builder, SYSTEMUI + ":integer/max_notif_static_icons", limit);
            n += addInt(builder, SYSTEMUI + ":integer/max_notif_icons_on_lockscreen", limit);
        }
        if (Config.getBoolean("rro_probe_colour", false)) {
            // Isolating probe: a colour entry in OUR overlay on the same target.
            // If this maps and the dimens do not, the defect is the entry type;
            // if it does not map, it is the overlay's owner/name construction.
            n += addColour(builder, SYSTEMUI + ":color/qs_tile_round_background_on", 0xFFFF0000);
        }
        int start = Config.getInt("sb_padding_start", 0);
        if (start > 0) {
            n += addDimen(builder, SYSTEMUI + ":dimen/status_bar_padding_start", start);
            n += addDimen(builder, SYSTEMUI + ":dimen/status_bar_left_padding", start);
        }
        int end = Config.getInt("sb_padding_end", 0);
        if (end > 0) {
            n += addDimen(builder, SYSTEMUI + ":dimen/status_bar_padding_end", end);
            n += addDimen(builder, SYSTEMUI + ":dimen/status_bar_right_padding", end);
        }
        return n > 0 && commit(overlayManager, builder) ? n : 0;
    }

    private static int applyFramework(Object overlayManager) {
        Object builder = newBuilder(SYSTEMUI, FW_OVERLAY, ANDROID);
        if (builder == null) return 0;
        int n = 0;
        int nav = Config.getInt("navbar_height", 0);
        if (nav > 0) {
            for (String slot : new String[]{"navigation_bar_height", "navigation_bar_frame_height",
                    "navigation_bar_height_portrait", "navigation_bar_height_landscape"}) {
                n += addDimen(builder, ANDROID + ":dimen/" + slot, nav);
            }
        }
        int corner = Config.getInt("corner_radius", 0);
        if (corner > 0) {
            for (String slot : new String[]{"rounded_corner_radius", "rounded_corner_radius_top",
                    "rounded_corner_radius_bottom"}) {
                n += addDimen(builder, ANDROID + ":dimen/" + slot, corner);
            }
        }
        return n > 0 && commit(overlayManager, builder) ? n : 0;
    }

    private static Object newBuilder(String owner, String name, String target) {
        try {
            return builderCtor.newInstance;
        } catch (Throwable t) {
            XLog.error(TAG, "builder " + name, t);
            return null;
        }
    }

    /** A dp value is a complex dimension: unit DIP in the high byte, float mantissa below. */
    private static int addDimen(Object builder, String resource, int dp) {
        try {
            // TYPE_DIMENSION is not a string-like type (the string overload
            // rejects it with "Unsupported data type 5"), so the value must be
            // the platform's complex encoding. Prefer the framework's own
            // helper so the bits are never guessed; fall back to the documented
            // layout (mantissa << 8 | radix 0 << 4 | unit DIP).
            int data;
            try {
                Method create = android.util.TypedValue.class
                        .getMethod("createComplexDimension", float.class, int.class);
                data = (Integer) create.invoke(null, (float) dp, 0x01 /* COMPLEX_UNIT_DIP */);
            } catch (Throwable t) {
                data = (dp << 8) | 0x01;
            }
            setResourceValueInt.invoke(builder, resource, android.util.TypedValue.TYPE_DIMENSION, data);
            return 1;
        } catch (Throwable t) {
            XLog.once(TAG + ":dimen:" + resource, "[PolyQon] overlay dimen " + resource + ": " + t);
            return 0;
        }
    }

    private static int addColour(Object builder, String resource, int argb) {
        try {
            setResourceValueInt.invoke(builder, resource,
                    android.util.TypedValue.TYPE_INT_COLOR_ARGB8, argb);
            return 1;
        } catch (Throwable t) {
            XLog.once(TAG + ":colour:" + resource, "[PolyQon] overlay colour " + resource + ": " + t);
            return 0;
        }
    }

    private static int addInt(Object builder, String resource, int value) {
        try {
            setResourceValueInt.invoke(builder, resource, android.util.TypedValue.TYPE_INT_DEC, value);
            return 1;
        } catch (Throwable t) {
            XLog.once(TAG + ":int:" + resource, "[PolyQon] overlay int " + resource + ": " + t);
            return 0;
        }
    }

    private static boolean commit(Object overlayManager, Object builder) {
        try {
            Object overlay = build.invoke(builder);
            XLog.info("[PolyQon] rro: built " + overlayName(builder) + " -> " + overlay);
            // Register and enable in ONE transaction: a registration alone left
            // the overlay absent from OMS (measured 0.9.40), and the transaction
            // has no setEnabled of its own — only its Builder does.
            Object txBuilder = txBuilderCtor.newInstance();
            txRegister.invoke(txBuilder, overlay);
            Object identifier = getIdentifier.invoke(overlay);
            txSetEnabled.invoke(txBuilder, identifier, true, 0 /* user 0 */);
            Object transaction = txBuild.invoke(txBuilder);
            XLog.info("[PolyQon] rro: enabling " + identifier + " in " + transaction);
            Object res = commit.invoke(overlayManager, transaction);
            XLog.info("[PolyQon] rro: commit returned " + res + " on " + overlayManager);
            try {
                setEnabled.invoke(overlayManager, SYSTEMUI + ":" + overlayName(builder), true, android.os.Process.myUserHandle());
            } catch (Throwable ignored) {
                // Fabricated overlays are enabled by their registration on some builds.
            }
            return true;
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            XLog.info("[PolyQon] rro: commit failed -> " + cause);
            XLog.error(TAG, "commit", cause);
            return false;
        }
    }

    private static String overlayName(Object builder) {
        try {
            Object name = Helpers.getObjectField(builder, "mName");
            return name instanceof String ? (String) name : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean resolve(ClassLoader cl) {
        if (commit != null) return true;
        try {
            Class<?> overlay = Class.forName("android.content.om.FabricatedOverlay", false, cl);
            Class<?> builder = Class.forName("android.content.om.FabricatedOverlay$Builder", false, cl);
            Class<?> transaction = Class.forName("android.content.om.OverlayManagerTransaction", false, cl);
            Class<?> manager = Class.forName("android.content.om.OverlayManager", false, cl);

            builderCtor = builder.getConstructor(String.class, String.class, String.class);
            build = builder.getMethod("build");
            setResourceValueInt = builder.getMethod("setResourceValue", String.class, int.class, int.class);
            setResourceValueString = builder.getMethod("setResourceValue", String.class, int.class, String.class);
            newTransaction = transaction.getMethod("newInstance");
            Class<?> txBuilder = Class.forName("android.content.om.OverlayManagerTransaction$Builder", false, cl);
            Class<?> identifier = Class.forName("android.content.om.OverlayIdentifier", false, cl);
            txBuilderCtor = txBuilder.getConstructor();
            txRegister = txBuilder.getMethod("registerFabricatedOverlay", overlay);
            txSetEnabled = txBuilder.getMethod("setEnabled", identifier, boolean.class, int.class);
            txBuild = txBuilder.getMethod("build");
            getIdentifier = overlay.getMethod("getIdentifier");
            registerFabricated = transaction.getMethod("registerFabricatedOverlay", overlay);
            commit = manager.getMethod("commit", transaction);
            setEnabled = manager.getMethod("setEnabled", String.class, boolean.class, android.os.UserHandle.class);
            return true;
        } catch (Throwable t) {
            XLog.error(TAG, "overlay API resolve", t);
            return false;
        }
    }

    private RroEngine() {
    }
}
