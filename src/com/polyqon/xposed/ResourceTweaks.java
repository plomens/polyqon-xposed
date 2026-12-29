// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.XResources;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import com.polyqon.xposed.xp.ResourceHook;
import com.polyqon.xposed.xp.InitPackageResourcesParam;

/**
 * Resource replacements (status bar size, notification limits, colours, QS tile
 * shape, navigation bar / corner radius).
 *
 * <p>0.3.2 isolates every single replacement: on an One UI build where one
 * resource was renamed, only that one is skipped. Previously the first missing
 * resource aborted the whole block.
 */
public final class ResourceTweaks implements ResourceHook {

    private static final String FRAMEWORK = "android";
    private static final String SYSTEMUI = "com.android.systemui";
    private static final String TAG = "resource_tweaks";

    private static final class Counter {
        int configured;
        int applied;
        int missing;

        String summary() {
            // Nothing configured means nothing was attempted: keep it distinct
            // from "configured but the names no longer resolve".
            if (configured == 0) return "no keys configured";
            if (applied == 0) return configured + " key(s) configured, none matched on this UI version";
            return applied + " replacement(s)" + (missing > 0 ? ", " + missing + " missing" : "");
        }
    }

    @Override
    public void handleInitPackageResources(InitPackageResourcesParam param) {
        try {
            if (param == null || param.packageName == null || param.res == null) return;
            // SystemUI sub-processes (:edgelighting, :volume, ...) inflate the same
            // package's resources. Replacing them there changes nothing visible and
            // used to clobber the status report written by the main process.
            if (SYSTEMUI.equals(param.packageName) && StatusReport.subProcess()) return;

            if (Config.safeMode()) {
                XLog.once("res:safe", "[PolyQon] resource hooks skipped: safe_mode=true");
                StatusReport.record(TAG, StatusReport.DISABLED, "safe_mode=true");
                return;
            }
            if (!CrashGuard.peekHooks()) {
                StatusReport.record(TAG, StatusReport.DISABLED, "crash_guard");
                return;
            }
            if (Config.hookDisabled("resource_tweaks")) {
                XLog.once("res:disabled", "[PolyQon] resource_tweaks: disabled by disabled_hooks");
                StatusReport.record(TAG, StatusReport.DISABLED, "disabled_hooks");
                return;
            }

            if (SYSTEMUI.equals(param.packageName)) {
                Counter counter = new Counter();
                applySystemUi(param, counter);
                StatusReport.record(TAG + ".systemui",
                        counter.applied > 0 ? StatusReport.INSTALLED : StatusReport.SKIPPED,
                        counter.summary());
                XLog.once("res:systemui", "[PolyQon] resource_tweaks (SystemUI): " + counter.summary());
            } else if (FRAMEWORK.equals(param.packageName)) {
                Counter counter = new Counter();
                applyFramework(param, counter);
                StatusReport.record(TAG + ".android",
                        counter.applied > 0 ? StatusReport.INSTALLED : StatusReport.SKIPPED,
                        counter.summary());
                XLog.once("res:android", "[PolyQon] resource_tweaks (framework): " + counter.summary());
            }
        } catch (Throwable t) {
            XLog.error("res", "ResourceTweaks error", t);
            StatusReport.record(TAG, StatusReport.FAILED, String.valueOf(t));
        } finally {
            // Resource init runs before the load hook: leave a partial report so
            // there is evidence even if SystemUI dies before MainHook runs.
            try {
                StatusReport.flush(null, "resources");
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applySystemUi(InitPackageResourcesParam param, Counter counter) {
        int height = Config.getInt("sb_height", 0);
        if (height > 0) {
            counter.configured++;
            set(counter, param, "dimen", "status_bar_height", dimen(height));
        }

        int iconSize = Config.getInt("sb_icon_size", 0);
        if (iconSize > 0) {
            counter.configured++;
            // Icons only. This used to set sec_status_bar_clock_size too, which
            // shrank the status-bar clock until it clipped ("12:" instead of
            // "12:53") — a size control for icons must not resize the clock.
            set(counter, param, "dimen", "status_bar_icon_drawing_size", dimen(iconSize));
        }

        int notifLimit = Config.getInt("notif_icons_limit", 0);
        if (notifLimit > 0) {
            counter.configured++;
            set(counter, param, "integer", "max_notif_static_icons", notifLimit);
            set(counter, param, "integer", "max_notif_icons_on_lockscreen", notifLimit);
        }

        String qsIconColor = Config.get("qs_icon_color", "");
        if (!qsIconColor.isEmpty()) {
            counter.configured++;
            int color = parseColor(qsIconColor);
            String[] slots = {
                    "qs_tile_icon_on_dim_tint_color", "qs_tile_icon_off_tint_color",
                    "subscreen_qs_tile_icon_on_color", "subscreen_qs_tile_icon_off_color"
            };
            for (String slot : slots) set(counter, param, "color", slot, color);
        }

        String tileOffColor = Config.get("qs_tile_color", "");
        if (!tileOffColor.isEmpty()) {
            counter.configured++;
            int color = parseColor(tileOffColor);
            // Only names that exist on every supported SystemUI (One UI 7 and
            // 8.5 both resolve this one; qs_tile_inactive_color /
            // qs_tile_background_color resolve on neither and were dropped).
            set(counter, param, "color", "qs_tile_round_background_off", color);
        }

        String tileOnColor = Config.get("qs_tile_active_color", "");
        if (!tileOnColor.isEmpty()) {
            counter.configured++;
            int color = parseColor(tileOnColor);
            set(counter, param, "color", "qs_tile_round_background_on", color);
        }

        String labelColor = Config.get("qs_label_color", "");
        if (!labelColor.isEmpty()) {
            counter.configured++;
            int color = parseColor(labelColor);
            set(counter, param, "color", "qs_tile_label", color);
        }

        String notificationColor = Config.get("notification_color", "");
        if (!notificationColor.isEmpty()) {
            counter.configured++;
            int color = parseColor(notificationColor);
            String[] slots = {
                    "open_theme_notification_bg_color", "open_theme_noti_header_color",
                    "subscreen_notification_main_background_color"
            };
            for (String slot : slots) set(counter, param, "color", slot, color);
        }

        String lsClockColor = Config.get("ls_clock_color", "");
        if (!lsClockColor.isEmpty()) {
            counter.configured++;
            int color = parseColor(lsClockColor);
            String[] slots = {"theme_textclock_color", "theme_textclock_color_black", "origin_textclock_color"};
            for (String slot : slots) set(counter, param, "color", slot, color);
        }

        if (Config.getBoolean("ls_clock_hide", false)) {
            counter.configured++;
            set(counter, param, "dimen", "clock_text_size", dimen(0));
        } else {
            int lsClockSize = Config.getInt("ls_clock_size", 0);
            if (lsClockSize > 0) {
                counter.configured++;
                set(counter, param, "dimen", "clock_text_size", dimen(lsClockSize));
            }
        }

        String batteryColor = Config.get("battery_color", "");
        if (!batteryColor.isEmpty()) {
            counter.configured++;
            int color = parseColor(batteryColor);
            String[] slots = {
                    "status_bar_battery_frame_dark_color", "status_bar_battery_frame_light_color",
                    "status_bar_battery_level_background_dark_color", "status_bar_battery_level_background_light_color",
                    "status_bar_battery_level_outer_dark_color", "status_bar_battery_level_outer_light_color",
                    "status_bar_battery_lightning_bolt_dark_color", "status_bar_battery_lightning_bolt_light_color",
                    "status_bar_battery_fixed_level_color"
            };
            for (String slot : slots) set(counter, param, "color", slot, color);
        }

        final String tileShape = Config.get("qs_tile_shape", "");
        if ("squircle".equals(tileShape) || "square".equals(tileShape) || "rounded".equals(tileShape)) {
            counter.configured++;
            try {
                param.res.setReplacement(SYSTEMUI, "drawable", "ic_qs_circle", new XResources.DrawableLoader() {
                    @Override
                    public Drawable newDrawable(XResources resources, int id) {
                        GradientDrawable drawable = new GradientDrawable();
                        drawable.setShape(GradientDrawable.RECTANGLE);
                        float corner;
                        if ("squircle".equals(tileShape)) corner = 0.5f;
                        else if ("rounded".equals(tileShape)) corner = 0.25f;
                        else corner = 0.05f;
                        drawable.setCornerRadius(corner * 100.0f);
                        drawable.setColor(0xFFFFFFFF);
                        return drawable;
                    }
                });
                counter.applied++;
            } catch (Throwable t) {
                counter.missing++;
            }
        }
    }

    private static void applyFramework(InitPackageResourcesParam param, Counter counter) {
        int navbarHeight = Config.getInt("navbar_height", 0);
        if (navbarHeight > 0) {
            counter.configured++;
            String[] slots = {
                    "navigation_bar_height", "navigation_bar_frame_height",
                    "navigation_bar_height_portrait", "navigation_bar_height_landscape"
            };
            for (String slot : slots) set(counter, param, FRAMEWORK, "dimen", slot, dimen(navbarHeight));
        }

        int cornerRadius = Config.getInt("corner_radius", 0);
        if (cornerRadius > 0) {
            counter.configured++;
            String[] slots = {"rounded_corner_radius", "rounded_corner_radius_top", "rounded_corner_radius_bottom"};
            for (String slot : slots) set(counter, param, FRAMEWORK, "dimen", slot, dimen(cornerRadius));
        }
    }

    private static void set(Counter counter, InitPackageResourcesParam param,
                            String type, String name, Object value) {
        set(counter, param, SYSTEMUI, type, name, value);
    }

    private static void set(Counter counter, InitPackageResourcesParam param,
                            String pkg, String type, String name, Object value) {
        try {
            param.res.setReplacement(pkg, type, name, value);
            counter.applied++;
        } catch (Throwable t) {
            counter.missing++;
        }
    }

    private static Object dimen(int value) {
        return new XResources.DimensionReplacement(value, 1);
    }

    private static int parseColor(String value) {
        try {
            return (int) (Long.parseLong(value.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable t) {
            return -11870592;
        }
    }
}
