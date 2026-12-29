// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.XResources;
import com.polyqon.xposed.xp.ResourceHook;
import com.polyqon.xposed.xp.InitPackageResourcesParam;

/**
 * Status-bar padding / height offset (Samsung only).
 *
 * <p>Every dimension replacement is isolated so a renamed resource on a future
 * One UI build only drops that single tweak. The height offset is computed from
 * the current dimension, so it composes with One UI's own values instead of
 * replacing them blindly.
 */
public final class StatusbarLayout implements ResourceHook {

    private static final String SYSTEMUI = "com.android.systemui";
    private static final String TAG = "statusbar_layout";

    private static final class Counter {
        int configured;
        int applied;
        int missing;

        String summary() {
            // With the default config nothing is attempted at all — that is not a
            // resource mismatch, so say so instead of blaming the UI version.
            if (configured == 0) {
                return "no keys configured (sb_padding_start, sb_padding_end, sb_height_offset)";
            }
            if (applied == 0) return configured + " key(s) configured, none matched on this UI version";
            return applied + " replacement(s)" + (missing > 0 ? ", " + missing + " missing" : "");
        }
    }

    @Override
    public void handleInitPackageResources(InitPackageResourcesParam param) {
        try {
            if (param == null || !SYSTEMUI.equals(param.packageName) || param.res == null) return;

            if (Config.safeMode()) {
                StatusReport.record(TAG, StatusReport.DISABLED, "safe_mode=true");
                return;
            }
            if (!CrashGuard.peekHooks()) {
                StatusReport.record(TAG, StatusReport.DISABLED, "crash_guard");
                return;
            }
            if (Config.hookDisabled("statusbar_layout")) {
                StatusReport.record(TAG, StatusReport.DISABLED, "disabled_hooks");
                return;
            }
            if (!DeviceProfile.SAMSUNG) {
                XLog.once(TAG, "[PolyQon] sb-layout: non-Samsung device — skipped");
                StatusReport.record(TAG, StatusReport.SKIPPED, "non-Samsung device");
                return;
            }

            Counter counter = new Counter();
            applyPadding(param, counter);
            applyHeightOffset(param, counter);

            StatusReport.record(TAG, counter.applied > 0 ? StatusReport.INSTALLED : StatusReport.SKIPPED, counter.summary());
            XLog.once(TAG, "[PolyQon] sb-layout: " + counter.summary());
        } catch (Throwable t) {
            XLog.error(TAG, "sb-layout failed", t);
            StatusReport.record(TAG, StatusReport.FAILED, String.valueOf(t));
        }
    }

    private static void applyPadding(InitPackageResourcesParam param, Counter counter) {
        int start = clampPadding(Config.getInt("sb_padding_start", 0));
        int end = clampPadding(Config.getInt("sb_padding_end", 0));

        if (start > 0) {
            counter.configured++;
            set(counter, param, "status_bar_padding_start", start);
            set(counter, param, "status_bar_left_padding", start);
        }
        if (end > 0) {
            counter.configured++;
            set(counter, param, "status_bar_padding_end", end);
            set(counter, param, "status_bar_right_padding", end);
        }
    }

    private static void applyHeightOffset(InitPackageResourcesParam param, Counter counter) {
        int offset = clampOffset(Config.getInt("sb_height_offset", 0));
        if (offset == 0) return;
        counter.configured++;

        try {
            int id = param.res.getIdentifier("status_bar_height", "dimen", SYSTEMUI);
            if (id == 0) {
                counter.missing++;
                XLog.once("sb-layout:height", "[PolyQon] sb-layout: status_bar_height not found — offset skipped");
                return;
            }
            float density = param.res.getDisplayMetrics().density;
            float current = param.res.getDimension(id);
            float target = (offset * density) + current;
            param.res.setReplacement(SYSTEMUI, "dimen", "status_bar_height", new XResources.DimensionReplacement(target, 0));
            counter.applied++;
            XLog.once("sb-layout:height", "[PolyQon] sb-layout: status_bar_height "
                    + (current / density) + "dp -> " + (target / density) + "dp (offset " + offset + "dp)");
        } catch (Throwable t) {
            counter.missing++;
            XLog.error("sb-layout:height", "height offset err", t);
        }
    }

    private static void set(Counter counter, InitPackageResourcesParam param,
                            String name, int value) {
        try {
            param.res.setReplacement(SYSTEMUI, "dimen", name, new XResources.DimensionReplacement(value, 1));
            counter.applied++;
        } catch (Throwable t) {
            counter.missing++;
        }
    }

    private static int clampOffset(int value) {
        if (value == 0) return 0;
        if (value < -32) return -32;
        if (value > 64) return 64;
        return value;
    }

    private static int clampPadding(int value) {
        if (value <= 0) return 0;
        return Math.min(value, 96);
    }
}
