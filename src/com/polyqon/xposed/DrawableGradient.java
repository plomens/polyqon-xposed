// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
package com.polyqon.xposed;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;

/**
 * Injects a multi-stop gradient into a drawable Samsung already owns.
 *
 * <p>Replacing a notification card's background breaks One UI's corner radius, ripple and
 * swipe clipping; mutating the existing {@link GradientDrawable} inside the
 * {@link RippleDrawable}/{@link LayerDrawable} keeps all of it. Always strip the tint and
 * colour filter first — Samsung re-tints these drawables and a tinted multi-stop gradient
 * collapses to one flat colour.
 */
final class DrawableGradient {

    private DrawableGradient() {
    }

    static boolean configured(String key) {
        return GradientUtil.stops(key) != null;
    }

    /** Recursively sets the gradient; returns true when at least one layer took it. */
    static boolean inject(Drawable drawable, String key, GradientDrawable.Orientation orientation) {
        int[] colors = GradientUtil.stops(key);
        if (drawable == null || colors == null) return false;
        return inject(drawable, colors, orientation);
    }

    private static boolean inject(Drawable drawable, int[] colors,
                                  GradientDrawable.Orientation orientation) {
        if (drawable == null) return false;
        try {
            drawable.setTintList(null);
            drawable.clearColorFilter();
        } catch (Throwable ignored) {
        }
        try {
            if (drawable instanceof GradientDrawable) {
                GradientDrawable gradient = (GradientDrawable) drawable;
                gradient.setOrientation(orientation);
                gradient.setColors(colors);
                gradient.setDither(true);
                return true;
            }
            if (drawable instanceof android.graphics.drawable.InsetDrawable) {
                return inject(((android.graphics.drawable.InsetDrawable) drawable).getDrawable(),
                        colors, orientation);
            }
            if (drawable instanceof android.graphics.drawable.ScaleDrawable) {
                return inject(((android.graphics.drawable.ScaleDrawable) drawable).getDrawable(),
                        colors, orientation);
            }
            if (drawable instanceof RippleDrawable) {
                RippleDrawable ripple = (RippleDrawable) drawable;
                boolean any = false;
                for (int i = 0; i < ripple.getNumberOfLayers(); i++) {
                    any |= inject(ripple.getDrawable(i), colors, orientation);
                }
                return any;
            }
            if (drawable instanceof LayerDrawable) {
                LayerDrawable layer = (LayerDrawable) drawable;
                boolean any = false;
                for (int i = 0; i < layer.getNumberOfLayers(); i++) {
                    any |= inject(layer.getDrawable(i), colors, orientation);
                }
                return any;
            }
        } catch (Throwable t) {
            XLog.error("drawable-gradient", "inject", t);
        }
        return false;
    }
}
