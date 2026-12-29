// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
package com.polyqon.xposed;

import android.graphics.drawable.GradientDrawable;
import android.view.View;

/**
 * The one gradient contract for every PolyQon surface (One UI 7-9 doctrine).
 *
 * <p>Order matters and is the whole point: Samsung re-tints a view after inflation, and a
 * tinted multi-stop drawable collapses to one colour. So the tint lists are cleared first,
 * then a dithered {@link GradientDrawable} is installed. Callers re-apply on every state
 * change (updateResources / handleStateChanged / onConfigurationChanged) because One UI
 * repaints its own background on each of those.
 */
final class GradientUtil {

    private GradientUtil() {
    }

    /** "#FF2D00-#00A0FF" -> two ARGB ints; null when unset or malformed. */
    static int[] stops(String key) {
        try {
            String value = Config.get(key, "").trim();
            if (value.isEmpty()) return null;
            String[] parts = value.split("-");
            if (parts.length < 2 || parts.length > 8) return null;
            int[] out = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                String hex = parts[i].trim();
                if (hex.startsWith("#")) hex = hex.substring(1);
                if (hex.length() != 6 && hex.length() != 8) return null;
                long v = Long.parseLong(hex, 16);
                out[i] = hex.length() == 6 ? (int) (v | 0xFF000000L) : (int) v;
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean configured(String key) {
        return stops(key) != null;
    }

    /**
     * Applies a gradient background to {@code view}. Returns true only when a drawable was
     * installed, so the caller can skip its tint path.
     */
    static boolean apply(View view, String key, float radiusDp) {
        int[] colors = stops(key);
        if (view == null || colors == null) return false;
        try {
            float density = view.getResources().getDisplayMetrics().density;
            GradientDrawable drawable = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR, colors);
            drawable.setShape(GradientDrawable.RECTANGLE);
            drawable.setCornerRadius((radiusDp > 0f ? radiusDp : 26f) * density);
            drawable.setDither(true);        // 10-bit OLED banding on One UI 7+
            view.setBackgroundTintList(null);
            view.setForegroundTintList(null);
            view.setBackground(drawable);
            XLog.once("gradient-" + key,
                    "[PolyQon] gradient applied " + key + " stops=" + colors.length);
            return true;
        } catch (Throwable t) {
            XLog.error("gradient", "apply " + key, t);
            return false;
        }
    }

    /** True when any surface gradient is on — used by the blur hook. */
    static boolean anyActive() {
        return configured("notif_gradient_stops") || configured("qs_gradient_stops")
                || configured("clock_gradient_stops") || configured("ls_clock_gradient_stops");
    }
}
