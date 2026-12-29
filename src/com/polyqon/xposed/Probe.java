// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

/**
 * Class probe — the reason hooks can be written without guessing.
 *
 * <p>Every class the module knows how to hook is looked up once and recorded in
 * the status file as {@code cap: class.<name>=yes|no}. When a hook reports
 * "skipped", this list says whether the class was missing or the member was.
 * Nothing here touches the UI and nothing throws.
 */
public final class Probe {

    private static final String[] CANDIDATES = {
            // status bar / shade
            "com.android.systemui.statusbar.phone.PhoneStatusBarView",
            "com.android.systemui.statusbar.phone.PhoneStatusBarViewController",
            "com.android.systemui.statusbar.phone.StatusBarWindowView",
            "com.android.systemui.shade.NotificationShadeWindowView",
            // navigation
            "com.android.systemui.navigationbar.NavigationBarView",
            "com.android.systemui.navigationbar.views.NavigationBarView",
            "com.android.systemui.navigationbar.NavigationBar",
            "com.android.systemui.navigationbar.NavigationHandle",
            // keyguard / clock
            "com.android.keyguard.KeyguardStatusView",
            "com.android.keyguard.KeyguardClockSwitch",
            "com.android.systemui.shared.clocks.AnimatableClockView",
            "com.android.systemui.keyguard.ui.binder.KeyguardClockViewBinder",
            // quick settings
            "com.android.systemui.qs.QSPanel",
            "com.android.systemui.qs.SecTileChunkLayout",
            "com.android.systemui.qs.tileimpl.QSTileViewImpl",
            "com.android.systemui.qs.tileimpl.SecQSTileBaseView",
            // volume / notifications
            "com.android.systemui.volume.VolumeDialogImpl",
            "com.android.systemui.volume.SecVolumeDialogImpl",
            "com.android.systemui.statusbar.notification.row.NotificationBackgroundView"
    };

    private Probe() {
    }

    public static void run(ClassLoader cl) {
        for (String name : CANDIDATES) {
            boolean found;
            try {
                found = Compat.findClass(cl, name) != null;
            } catch (Throwable t) {
                found = false;
            }
            StatusReport.note("cap: class." + name + "=" + (found ? "yes" : "no"));
        }
    }
}
