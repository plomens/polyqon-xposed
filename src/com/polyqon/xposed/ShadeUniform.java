// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.view.View;
import android.view.ViewGroup;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Makes the whole shade one surface instead of two.
 *
 * <p>Measured on the user's Fold 6: the QS card is a
 * stack of blurred-wallpaper ImageViews ({@code qs_new_blur_view},
 * {@code qs_new_blur}, {@code qs_blur_gradient}, {@code qs_gradation_view}) that
 * covers only the right-hand panel, while the notification side is the
 * {@code NotificationPanelView} that {@link ShadeTint} paints. The result is a
 * bright translucent card next to a flat opaque slab — the "same transparency
 * the whole screen" complaint.
 *
 * <p>So when a shade colour is set, the blur/gradient layers are faded out and
 * the panel's own colour shows through the card as well: one colour, one alpha,
 * whole screen. Turning the feature off puts every layer's original alpha back.
 *
 * <p>Only views found by these resource ids are touched, and anything missing is
 * simply skipped — Samsung renames ids between releases.
 */
final class ShadeUniform {

    private static final String TAG = "shade_uniform";

    /** Background layers that make the card differ from the panel. */
    private static final String[] CARD_LAYERS = {
            "qs_new_blur_view",
            "qs_new_blur",
            "qs_blur_gradient",
            "qs_gradation_view"
    };

    /** Views seen so far, with the alpha they had before we touched them. */
    private static final Map<View, Float> ORIGINAL_ALPHA = new WeakHashMap<>();

    /** Fades every card layer inside {@code root} to transparent. */
    static void uniform(View root) {
        if (root == null) return;
        apply(root, true);
    }

    /** Puts every layer we changed back the way we found it. */
    static void restore(View root) {
        if (root == null) return;
        apply(root, false);
    }

    private static void apply(View root, boolean uniform) {
        try {
            int touched = walk(root, uniform, 0);
            XLog.once(TAG + (uniform ? ":on" : ":off"),
                    "[PolyQon] shade uniform " + (uniform ? "applied to " : "restored for ")
                            + touched + " card layer(s)");
        } catch (Throwable t) {
            XLog.error(TAG, "uniform pass failed", t);
        }
    }

    private static int walk(View v, boolean uniform, int touched) {
        if (v == null || touched > 12) return touched;
        if (isCardLayer(v)) {
            if (uniform) {
                synchronized (ORIGINAL_ALPHA) {
                    if (!ORIGINAL_ALPHA.containsKey(v)) ORIGINAL_ALPHA.put(v, v.getAlpha());
                }
                v.setAlpha(0f);
            } else {
                Float original;
                synchronized (ORIGINAL_ALPHA) {
                    original = ORIGINAL_ALPHA.remove(v);
                }
                v.setAlpha(original == null ? 1f : original);
            }
            touched++;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                touched = walk(g.getChildAt(i), uniform, touched);
            }
        }
        return touched;
    }

    private static boolean isCardLayer(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID) return false;
            String name = v.getResources().getResourceEntryName(id);
            for (String layer : CARD_LAYERS) {
                if (layer.equals(name)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private ShadeUniform() {
    }
}
