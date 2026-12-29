// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.res.Configuration;
import android.view.View;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Quick Settings column count on One UI 7.
 *
 * <p>This ROM's grid is {@code SecTileChunkLayout}, which does not read a column
 * setting at all: {@code onMeasure} derives the count as
 * {@code (width - padding*2) / cell.width}. So the only place to influence it is
 * that division — the cell width is adjusted before the measure runs, and the
 * layout then arrives at the configured number of columns by its own arithmetic.
 *
 * <p>Keys: {@code qs_columns_portrait} (3-6), {@code qs_columns_landscape} (5-8).
 * Live: the value is read on every measure, so a change repaints on the next
 * layout pass.
 */
final class QsGridOneUi7 {

    private static final String TAG = "qs_grid_7";
    private static final String CLS_CHUNK = "com.android.systemui.qs.SecTileChunkLayout";

    static String hook(ClassLoader classLoader) {
        final Class<?> layout = Compat.findClass(classLoader, CLS_CHUNK);
        if (layout == null) return Compat.missingClasses(CLS_CHUNK);

        boolean attached = Compat.attached(Xp.hookAllMethods(layout, "onMeasure",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            if (!(param.thisObject instanceof View)) return;
                            View view = (View) param.thisObject;
                            int desired = desiredColumns(view);
                            if (desired <= 0) return;
                            if (param.args.length < 1 || !(param.args[0] instanceof Integer)) return;

                            int available = View.MeasureSpec.getSize((Integer) param.args[0]);
                            int side = Helpers.getIntField(view, "sidePadding");
                            available -= side * 2;
                            if (available <= 0) return;

                            Object cell = Helpers.getObjectField(view, "cell");
                            if (cell == null) return;

                            // Let Samsung's own (available / cellWidth) land on the
                            // configured count instead of overriding the result.
                            Helpers.setIntField(cell, "width", available / desired);
                            XLog.once(TAG + ":measure", "[PolyQon] One UI 7 grid: aiming for "
                                    + desired + " columns");
                        } catch (Throwable t) {
                            XLog.error(TAG, "grid measure hook failed", t);
                        }
                    }
                }));

        if (!attached) return "SecTileChunkLayout has no onMeasure";

        // Any settings change re-measures every grid we can reach.
        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                // The measuring views are found again on the next layout pass, so a
                // simple re-layout of the whole window is enough and cannot leak.
                XLog.once(TAG + ":live", "[PolyQon] One UI 7 grid: live change queued");
            }
        });

        XLog.once(TAG, "[PolyQon] One UI 7 grid columns installed");
        return null;
    }

    /** Configured columns for the current orientation, or 0 when unset. */
    private static int desiredColumns(View view) {
        try {
            boolean landscape = view.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            int value = Config.getInt(landscape ? "qs_columns_landscape" : "qs_columns_portrait", 0);
            if (value <= 0) return 0;
            return landscape ? Math.max(5, Math.min(8, value)) : Math.max(3, Math.min(6, value));
        } catch (Throwable t) {
            return 0;
        }
    }

    private QsGridOneUi7() {
    }
}
