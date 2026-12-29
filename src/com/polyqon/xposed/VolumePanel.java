// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Volume panel theming — Theme Park's volume panel, without the panel being
 * replaced.
 *
 * <p>Keys (all optional, empty = Samsung's own colour):
 * <ul>
 *   <li>{@code volume_panel_color} — the panel's background tint;</li>
 *   <li>{@code volume_icon_color} — the stream icons (media, ring, alarm…).</li>
 * </ul>
 *
 * <p>Everything here is feature-detected and reversible: the dialog is located
 * by class name ({@code SecVolumeDialogImpl} on One UI, {@code VolumeDialogImpl}
 * on AOSP), the root view by the usual field names, then the icons by walking
 * the view tree. A build with none of those is reported as skipped instead of
 * throwing into SystemUI. The slider colours are a separate feature
 * ({@link SliderGradient}) and are not touched here.
 */
public final class VolumePanel {

    private static final String TAG = "volume_theme";
    private static final String CLS_SEC = "com.android.systemui.volume.SecVolumeDialogImpl";
    private static final String CLS_AOSP = "com.android.systemui.volume.VolumeDialogImpl";
    private static final String KEY_PANEL = "volume_panel_color";
    /** The app's newer name for the same value; read as a fallback. */
    private static final String KEY_PANEL_ALT = "volume_theme_color";
    private static final String KEY_ICON = "volume_icon_color";

    /** Dialog objects seen so far, so a live colour change can repaint them. */
    private static final Map<Object, Boolean> DIALOGS = new WeakHashMap<>();
    /** The blurred card ImageView on One UI 8.5, per panel view. */
    private static final Map<android.widget.ImageView, Boolean> CARDS = new WeakHashMap<>();

    public static String hook(final ClassLoader classLoader, Context context) {
        Class<?> dialog;
        try {
            // Structural first (DexKit / DexFile): One UI 8.5 renamed the dialog to
            // SamsungVolumeDialogImpl, so the old fixed names are only a fallback.
            dialog = Targets.resolve(classLoader, Targets.VOLUME_DIALOG);
            if (dialog == null) dialog = Compat.firstClass(classLoader, CLS_SEC, CLS_AOSP);
        } catch (Throwable t) {
            return "volume dialog class lookup failed";
        }
        if (dialog == null) return "volume dialog class not found";

        boolean attached = false;
        try {
            attached = Compat.attached(Xp.hookAllConstructors(dialog, new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        remember(param.thisObject);
                        apply(param.thisObject);
                    } catch (Throwable t) {
                        XLog.error(TAG, "volume theme (construct) err", t);
                    }
                }
            }));
        } catch (Throwable t) {
            XLog.error(TAG, "constructor hook failed", t);
        }

        /* The dialog is built once and shown many times; re-applying on show
           covers a dialog that was constructed before the config was read. */
        for (String method : new String[]{"showH", "show", "onAttachedToWindow"}) {
            try {
                if (!Compat.declares(dialog, method)) continue;
                attached |= Compat.attached(Xp.hookAllMethods(dialog, method,
                        new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                            @Override
                            protected void afterHookedMethod(HookParam param) {
                                try {
                                    apply(param.thisObject);
                                } catch (Throwable t) {
                                    XLog.error(TAG, "volume theme (show) err", t);
                                }
                            }
                        }));
            } catch (Throwable ignored) {
            }
        }

        if (!attached) return "class found but nothing hooked";

        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                repaint();
            }
        });
        return null;
    }

    private static void remember(Object dialog) {
        if (dialog == null) return;
        synchronized (DIALOGS) {
            DIALOGS.put(dialog, Boolean.TRUE);
        }
    }

    private static void repaint() {
        java.util.List<Object> snapshot;
        synchronized (DIALOGS) {
            snapshot = new java.util.ArrayList<>(DIALOGS.keySet());
        }
        for (Object dialog : snapshot) {
            try {
                apply(dialog);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Paints one dialog with the current configuration. */
    private static void apply(Object dialog) {
        int panel = colour(KEY_PANEL);
        if (panel == 0) panel = colour(KEY_PANEL_ALT);
        int icon = colour(KEY_ICON);

        View root = rootOf(dialog);
        if (root == null) {
            if (panel != 0 || icon != 0) {
                XLog.once(TAG + ":noroot", "[PolyQon] volume panel: dialog view not found");
            }
            return;
        }

        // One UI 8.5 paints the card with VolumePanelView.blurView (a blurred
        // wallpaper ImageView), not a View background. Tint that image so the
        // change is actually visible; clearing the key removes the filter.
        android.widget.ImageView card = cardOf(root);
        if (card != null) {
            try {
                if (panel == 0) {
                    card.clearColorFilter();
                } else {
                    card.setColorFilter(withAlpha(panel, 0xB4), PorterDuff.Mode.SRC_ATOP);
                    synchronized (CARDS) {
                        CARDS.put(card, Boolean.TRUE);
                    }
                    XLog.once(TAG + ":card",
                            "[PolyQon] volume panel card tinted #" + String.format("%08X", panel));
                }
            } catch (Throwable t) {
                XLog.error(TAG + ":card", "card tint err", t);
            }
        }

        if (panel == 0 && icon == 0) return;

        if (panel != 0) {
            /* Only ever tint a drawable that already exists. Painting a flat
               colour on a view that has no background draws a plain rectangle
               across the whole dialog — the exact bug this used to have. */
            View target = firstWithBackground(root, 0);
            if (target != null) {
                try {
                    Drawable background = target.getBackground();
                    if (background != null) {
                        // mutate() so the tint cannot leak into another widget
                        // that shares the same drawable constant.
                        background.mutate().setTint(panel);
                        XLog.once(TAG + ":panel",
                                "[PolyQon] volume panel background tinted #" + String.format("%08X", panel));
                    }
                } catch (Throwable t) {
                    XLog.error(TAG + ":panel", "volume panel background err", t);
                }
            } else {
                XLog.once(TAG + ":nopanel",
                        "[PolyQon] volume panel: no view with a background to tint — left stock");
            }
        }

        if (icon != 0) {
            int painted = tintIcons(root, icon);
            if (painted > 0) {
                XLog.once(TAG + ":icons",
                        "[PolyQon] volume panel icons tinted #" + String.format("%08X", icon)
                                + " (" + painted + ")");
            } else {
                XLog.once(TAG + ":noicons", "[PolyQon] volume panel: no icon views found");
            }
        }
    }

    /** The blurred card ImageView on the panel view, or null on older builds. */
    private static android.widget.ImageView cardOf(View root) {
        if (root instanceof android.widget.ImageView) return (android.widget.ImageView) root;
        try {
            Object blur = Helpers.getObjectField(root, "blurView");
            if (blur instanceof android.widget.ImageView) return (android.widget.ImageView) blur;
        } catch (Throwable ignored) {
        }
        // Fallback: the card is the panel's largest ImageView (the blurred
        // wallpaper). Avoids depending on an R8 field name surviving the build.
        android.widget.ImageView[] best = new android.widget.ImageView[1];
        long[] bestArea = new long[]{0};
        findLargestImage(root, best, bestArea);
        return bestArea[0] > 0 ? best[0] : null;
    }

    private static void findLargestImage(View view, android.widget.ImageView[] best, long[] area) {
        if (view instanceof android.widget.ImageView) {
            long a = (long) view.getWidth() * view.getHeight();
            if (a > area[0]) {
                area[0] = a;
                best[0] = (android.widget.ImageView) view;
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                findLargestImage(group.getChildAt(i), best, area);
            }
        }
    }

    private static int withAlpha(int colour, int alpha) {
        return (colour & 0x00FFFFFF) | (Math.max(0, Math.min(255, alpha)) << 24);
    }

    /** The dialog's root view, whichever field this build keeps it in. */
    private static View rootOf(Object dialog) {
        if (dialog instanceof View) return (View) dialog;
        if (dialog instanceof android.app.Dialog) {
            android.view.Window w = ((android.app.Dialog) dialog).getWindow();
            if (w != null && w.getDecorView() != null) return w.getDecorView();
        }
        // One UI 8.5: the dialog is a host object, not a Dialog. It owns
        // volumePanel (VolumePanelImpl), which owns window (VolumePanelWindow,
        // a Dialog) with the real panelView.
        try {
            Object panel = Helpers.getObjectField(dialog, "volumePanel");
            Object window = panel == null ? null : Helpers.getObjectField(panel, "window");
            // panelView is the rounded card itself; the decor view above it is a
            // transparent shell whose first background belongs to a child slider.
            Object view = window == null ? null : Helpers.getObjectField(window, "panelView");
            if (view instanceof View) return (View) view;
            if (window instanceof android.app.Dialog) {
                android.view.Window w = ((android.app.Dialog) window).getWindow();
                if (w != null && w.getDecorView() != null) return w.getDecorView();
            }
        } catch (Throwable ignored) {
        }
        for (String name : new String[]{"mDialog", "mDialogView", "mWindow", "mView", "mContainer"}) {
            try {
                Object value = Helpers.getObjectField(dialog, name);
                if (value instanceof View) {
                    View view = (View) value;
                    // A window root without children is not paintable yet.
                    return view;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * The shallowest view that owns a background drawable. The dialog's root is
     * usually a transparent FrameLayout, and the rounded panel is one or two
     * levels down, so depth is capped to keep it on the panel.
     */
    private static View firstWithBackground(View view, int depth) {
        if (view == null || depth > 3) return null;
        if (view.getBackground() != null) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = firstWithBackground(group.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Tints every ImageView below (and including) the given view. */
    private static int tintIcons(View view, int colour) {
        if (view == null) return 0;
        int painted = 0;
        if (view instanceof ImageView) {
            try {
                ((ImageView) view).setColorFilter(colour, PorterDuff.Mode.SRC_ATOP);
                painted++;
            } catch (Throwable ignored) {
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                try {
                    painted += tintIcons(group.getChildAt(i), colour);
                } catch (Throwable ignored) {
                }
            }
        }
        return painted;
    }

    /** Parses one #RRGGBB / #AARRGGBB config value, 0 when unset. */
    private static int colour(String key) {
        try {
            String value = Config.get(key, "").trim();
            if (value.isEmpty()) return 0;
            String hex = value.startsWith("#") ? value.substring(1) : value;
            long parsed = Long.parseLong(hex, 16);
            if (hex.length() <= 6) parsed |= 0xFF000000L;
            return (int) parsed;
        } catch (Throwable t) {
            return 0;
        }
    }

    private VolumePanel() {
    }
}
