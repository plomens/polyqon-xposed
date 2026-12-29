// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.content.res.Configuration;
import android.provider.Settings;
import android.view.View;
import com.polyqon.xposed.xp.ResourceHook;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;
import com.polyqon.xposed.xp.InitPackageResourcesParam;

/**
 * Quick Settings grid size.
 *
 * <p>Two independent halves:
 * <ul>
 *   <li>resource replacement of the {@code config_quickSettingsTile*} integers
 *       (works on every One UI generation that has the resource),</li>
 *   <li>reflection into {@code QSPanel} fields/methods plus the
 *       {@code Settings.System} keys One UI reads.</li>
 * </ul>
 * Each half fails on its own; a missing QSPanel never blocks the resource half.
 */
public final class QuickSettings implements ResourceHook {

    private static final String SYSTEMUI = "com.android.systemui";
    private static final String TAG = "qs-grid";
    private static final String CLS_QSPANEL = "com.android.systemui.qs.QSPanel";
    private static final String CLS_TILE_LAYOUT = "com.android.systemui.qs.TileLayout";

    private static int clamp(int value, int min, int max) {
        if (value <= 0) return 0;
        if (value < min) return min;
        return Math.min(value, max);
    }

    @Override
    public void handleInitPackageResources(InitPackageResourcesParam param) {
        try {
            if (param == null || !SYSTEMUI.equals(param.packageName) || param.res == null) return;
            if (Config.safeMode()) {
                XLog.once("res:safe", "[PolyQon] resource hooks skipped: safe_mode=true");
                StatusReport.record("qs_grid.resources", StatusReport.DISABLED, "safe_mode=true");
                return;
            }
            if (!CrashGuard.peekHooks()) {
                StatusReport.record(TAG, StatusReport.DISABLED, "crash_guard");
                return;
            }
            if (Config.hookDisabled("qs_grid")) {
                StatusReport.record("qs_grid.resources", StatusReport.DISABLED, "disabled_hooks");
                return;
            }

            int portrait = clamp(Config.getInt("qs_columns_portrait", 0), 3, 6);
            int landscape = clamp(Config.getInt("qs_columns_landscape", 0), 5, 8);
            int rowsPortrait = clamp(Config.getInt("qs_rows_portrait", 0), 1, 8);
            int rowsLandscape = clamp(Config.getInt("qs_rows_landscape", 0), 1, 8);

            if (portrait <= 0 && landscape <= 0 && rowsPortrait <= 0 && rowsLandscape <= 0) {
                StatusReport.record("qs_grid.resources", StatusReport.SKIPPED, "no qs_columns/qs_rows keys");
                return;
            }

            int applied = 0;
            if (portrait > 0) {
                applied += replaceInteger(param, new String[]{
                        "config_quickSettingsTileColumns", "quick_settings_num_columns",
                        "config_qs_tile_column", "qs_tile_column"}, portrait, "portrait columns");
            }
            if (landscape > 0) {
                applied += replaceInteger(param, new String[]{
                        "config_quickSettingsTileColumnsLandscape", "quick_settings_num_columns_landscape",
                        "config_qs_tile_column_landscape", "qs_tile_column_landscape"}, landscape, "landscape columns");
            }
            if (rowsPortrait > 0) {
                applied += replaceInteger(param, new String[]{
                        "config_quickSettingsTileRows", "quick_settings_num_rows",
                        "config_qs_tile_row", "qs_tile_row"}, rowsPortrait, "portrait rows");
            }
            if (rowsLandscape > 0) {
                applied += replaceInteger(param, new String[]{
                        "config_quickSettingsTileRowsLandscape", "quick_settings_num_rows_landscape",
                        "config_qs_tile_row_landscape", "qs_tile_row_landscape"}, rowsLandscape, "landscape rows");
            }

            StatusReport.record("qs_grid.resources",
                    applied > 0 ? StatusReport.INSTALLED : StatusReport.SKIPPED,
                    applied > 0 ? applied + " integer replacement(s)" : "no known integer resource on this UI version");
        } catch (Throwable t) {
            XLog.error("res:qs", "qs-grid resource half failed", t);
            StatusReport.record("qs_grid.resources", StatusReport.FAILED, String.valueOf(t));
        }
    }

    private static int replaceInteger(InitPackageResourcesParam param,
                                      String[] candidates, int value, String label) {
        for (String name : candidates) {
            try {
                param.res.setReplacement(SYSTEMUI, "integer", name, value);
                XLog.once("qs-res:" + name, "[PolyQon] qs-grid: " + label + " -> " + value + " (" + name + ")");
                return 1;
            } catch (Throwable ignored) {
            }
        }
        XLog.once("qs-res:" + label, "[PolyQon] qs-grid: " + label + ": no known integer resource on this UI version");
        return 0;
    }

    public static String hook(ClassLoader classLoader, Context context) {
        final int portrait = clamp(Config.getInt("qs_columns_portrait", 0), 3, 6);
        final int landscape = clamp(Config.getInt("qs_columns_landscape", 0), 5, 8);
        final int rowsPortrait = clamp(Config.getInt("qs_rows_portrait", 0), 1, 8);
        final int rowsLandscape = clamp(Config.getInt("qs_rows_landscape", 0), 1, 8);

        boolean settingsWritten = false;
        if (context != null) {
            settingsWritten |= putInt(context, "qs_tile_column", portrait);
            settingsWritten |= putInt(context, "qs_tile_column_landscape", landscape);
            settingsWritten |= putInt(context, "qs_tile_row", rowsPortrait);
            settingsWritten |= putInt(context, "qs_tile_row_landscape", rowsLandscape);
        }

        // One UI 7 keeps the real column count on each TileLayout page, not
        // on QSPanel. Hook the pages as well as the panel.
        Class<?> tileLayout = Compat.findClass(classLoader, CLS_TILE_LAYOUT);
        boolean tileHook = false;
        if (tileLayout != null) {
            MethodHook tileHookCb = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        rememberTile(param.thisObject);
                        applyTileColumns(param.thisObject, livePortrait(), liveLandscape());
                    } catch (Throwable t) {
                        XLog.error("qs-tile", "tile layout patch err", t);
                    }
                }
            };
            tileHook = Compat.attached(Xp.hookAllConstructors(tileLayout, tileHookCb));
            tileHook |= Compat.attached(Xp.hookAllMethods(tileLayout, "updateResources", tileHookCb));
        }

        Class<?> panel = Compat.findClass(classLoader, CLS_QSPANEL);
        if (panel == null) {
            if (tileHook) {
                XLog.once(TAG, "[PolyQon] qs-grid: TileLayout hook installed (portrait " + portrait + ", landscape " + landscape + ")");
                return null;
            }
            return settingsWritten
                    ? "settings keys only — QSPanel not found"
                    : "QSPanel not found and no settings written";
        }

        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (param.thisObject instanceof View) {
                        rememberPanel((View) param.thisObject);
                        applyColumns((View) param.thisObject, livePortrait(), liveLandscape());
                    }
                } catch (Throwable t) {
                    XLog.error("qs-panel", "panel patch err", t);
                }
            }
        };

        boolean attached = Compat.attached(Xp.hookAllConstructors(panel, hook));
        // QSPanel declares onFinishInflate(), not updateResources() — hooking the
        // latter on this class found nothing. onConfigurationChanged() is declared.
        attached |= Compat.attached(Xp.hookAllMethods(panel, "onFinishInflate", hook));
        attached |= Compat.attached(Xp.hookAllMethods(panel, "onConfigurationChanged", hook));

        if (!attached) {
            return settingsWritten ? "settings keys only — QSPanel has no hookable members" : "QSPanel has no hookable members";
        }
        Live.onConfig("qs_grid", new Runnable() {
            @Override
            public void run() {
                // Live: the grid is re-applied to the views already on screen,
                // so changing columns/rows needs no SystemUI restart.
                synchronized (PANELS) {
                    for (View panel : new java.util.ArrayList<>(PANELS.keySet())) {
                        try {
                            if (panel != null) applyColumns(panel, livePortrait(), liveLandscape());
                        } catch (Throwable ignored) {
                        }
                    }
                }
                synchronized (TILES) {
                    for (Object tile : new java.util.ArrayList<>(TILES.keySet())) {
                        try {
                            applyTileColumns(tile, livePortrait(), liveLandscape());
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        });
        XLog.once(TAG, "[PolyQon] qs-grid: QSPanel hook installed (live)");
        return null;
    }

    private static final java.util.Map<View, Boolean> PANELS = new java.util.WeakHashMap<>();
    private static final java.util.Map<Object, Boolean> TILES = new java.util.WeakHashMap<>();

    private static void rememberPanel(View panel) {
        if (panel == null) return;
        synchronized (PANELS) {
            PANELS.put(panel, Boolean.TRUE);
        }
    }

    private static void rememberTile(Object tile) {
        if (tile == null) return;
        synchronized (TILES) {
            TILES.put(tile, Boolean.TRUE);
        }
    }

    private static int livePortrait() {
        return clamp(Config.getInt("qs_columns_portrait", 0), 3, 6);
    }

    private static int liveLandscape() {
        return clamp(Config.getInt("qs_columns_landscape", 0), 5, 8);
    }

    private static boolean putInt(Context context, String key, int value) {
        if (value <= 0) return false;
        try {
            Settings.System.putInt(context.getContentResolver(), key, value);
            XLog.once("qs-key:" + key, "[PolyQon] qs-grid: " + key + " = " + value);
            return true;
        } catch (Throwable t) {
            XLog.error("qs-key:" + key, "qs-grid settings write failed", t);
            return false;
        }
    }

    private static void applyColumns(View view, int portrait, int landscape) {
        if (view == null) return;

        int columns = portrait;
        try {
            if (view.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
                columns = landscape;
            }
        } catch (Throwable ignored) {
        }
        if (columns <= 0) return;

        // One UI 7: QSPanel.mTileLayout is a PagedTileLayout with mPages of
        // TileLayout. Setting QSPanel.mColumns does nothing.
        try {
            Object paged = Helpers.getObjectField(view, "mTileLayout");
            if (paged != null) {
                Object pages = null;
                try {
                    pages = Helpers.getObjectField(paged, "mPages");
                } catch (Throwable ignored) {
                }
                if (pages instanceof java.util.List) {
                    for (Object page : (java.util.List<?>) pages) {
                        applyTileColumns(page, portrait, landscape);
                    }
                } else {
                    applyTileColumns(paged, portrait, landscape);
                }
                return;
            }
        } catch (Throwable ignored) {
        }

        String[] fields = {"mColumns", "mColumnCount", "mNumColumns", "mQSTileColumn", "mQsColumns"};
        for (String field : fields) {
            try {
                Helpers.setIntField(view, field, columns);
                XLog.once("qs-col:" + field, "[PolyQon] qs-grid: set " + field + " = " + columns);
                return;
            } catch (Throwable ignored) {
            }
        }

        String[] methods = {"setColumnCount", "setColumns", "setNumColumns", "updateColumnCount", "updateColumns"};
        for (String method : methods) {
            try {
                Helpers.callMethod(view, method, columns);
                XLog.once("qs-col:" + method, "[PolyQon] qs-grid: called " + method + "(" + columns + ")");
                return;
            } catch (Throwable ignored) {
            }
        }
        XLog.once("qs-col-none", "[PolyQon] qs-grid: no known QSPanel column field/method — resource path still applies");
    }

    private static void applyTileColumns(Object tile, int portrait, int landscape) {
        if (!(tile instanceof View)) return;
        int columns = portrait;
        try {
            if (((View) tile).getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
                columns = landscape;
            }
        } catch (Throwable ignored) {
        }
        if (columns <= 0) return;
        boolean changed = false;
        try {
            Helpers.setIntField(tile, "mResourceColumns", columns);
            changed = true;
        } catch (Throwable ignored) {
        }
        try {
            Helpers.setIntField(tile, "mColumns", columns);
            changed = true;
        } catch (Throwable ignored) {
        }
        if (changed) {
            try { ((View) tile).requestLayout(); } catch (Throwable ignored) {
            }
            XLog.once("qs-tile-cols", "[PolyQon] qs-grid: TileLayout columns = " + columns);
        }
    }
}
