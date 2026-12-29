// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;

/**
 * Resource-hook placeholder. libxposed API 102 has no resource-replacement
 * callback (the legacy {@code XResources} path was removed), so these calls
 * fail loudly instead of silently doing nothing: the caller records a skip and
 * the status screen says the value has to come from the RRO engine.
 *
 * <p>Colours, dimens and drawables now belong to the aapt2/fabricated-overlay
 * path (`research/universal-rro-overlayfs-ipc.md`), which is the only route
 * that survives One UI 7/8 resource caching.
 */
public class XResources {

    public static final class DimensionReplacement {
        public final float value;
        public final int unit;

        public DimensionReplacement(float value, int unit) {
            this.value = value;
            this.unit = unit;
        }
    }

    public static class DrawableLoader {
        public Drawable newDrawable(XResources resources, int id) {
            return null;
        }
    }

    public void setReplacement(String packageName, String type, String name, Object value) {
        throw new UnsupportedOperationException(
                "resource hooks are not part of libxposed API 102; use the RRO engine");
    }

    public void setReplacement(int id, Object value) {
        throw new UnsupportedOperationException(
                "resource hooks are not part of libxposed API 102; use the RRO engine");
    }

    public int getIdentifier(String name, String type, String packageName) {
        return 0;
    }

    public float getDimension(int id) {
        return 0f;
    }

    public DisplayMetrics getDisplayMetrics() {
        return new DisplayMetrics();
    }
}
