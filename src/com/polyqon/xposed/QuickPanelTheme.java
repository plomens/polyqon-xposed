// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import com.polyqon.xposed.xp.ResourceHook;
import com.polyqon.xposed.xp.InitPackageResourcesParam;

/**
 * QS panel theming, scoped to the shade.
 *
 * <p>0.3.2 disabled this because the resource-based tint reached the lock
 * screen: the shade and the lock screen share the scrim resources. It now uses
 * {@link ShadeTint}'s view-level path, which paints only an open
 * {@code NotificationPanelView} and refuses while the keyguard is locked. Keys:
 * {@code qs_theme_color} ({@code #RRGGBB}) and {@code qs_theme_alpha} (20-100).
 */
public final class QuickPanelTheme implements ResourceHook {

    private static final String TAG = "qs_theme";

    @Override
    public void handleInitPackageResources(InitPackageResourcesParam param) {
        // The resource phase no longer replaces scrim resources (that is what
        // bled into the lockscreen). The class hook owns the scoped tint.
    }

    public static String hook(ClassLoader classLoader, Context context) {
        String reason = ShadeTint.tint(classLoader, TAG, "qs_theme_color", "qs_theme_alpha");
        XLog.once("qs-theme", reason == null
                ? "[PolyQon] qs-theme: scoped to the shade (qs_theme_color), lockscreen untouched"
                : "[PolyQon] qs-theme: " + reason);
        return reason;
    }
}
