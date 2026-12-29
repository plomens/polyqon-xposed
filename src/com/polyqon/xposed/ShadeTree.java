// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;

/**
 * Diagnostic only (key {@code debug_qs}): prints the shade's view tree with each
 * view's resource id, background drawable and alpha.
 *
 * <p>Written after the One UI 8.5 measurement on 2026-11-20: the quick panel is
 * drawn by a {@code ComposeView} covering the whole card, the QS tile hooks see
 * zero tiles, and the shade's own background (painted by {@link ShadeTint}) only
 * covers the area outside the card. Guessing which view paints the card wasted
 * the afternoon, so this prints the answer instead.
 *
 * <p>Nothing here may throw into SystemUI; the whole walk is bounded in depth and
 * in the number of lines it emits.
 */
final class ShadeTree {

    private static final String TAG = "shade_tree";
    private static final int MAX_DEPTH = 14;
    private static final int MAX_LINES = 90;

    /** Logs the tree rooted at {@code root}, once per call site key. */
    static void dump(View root, String key) {
        try {
            if (root == null) return;
            if (!Config.getBoolean("debug_qs", false)) return;
            StringBuilder sb = new StringBuilder();
            walk(root, 0, sb, new int[]{0});
            XLog.once(TAG + ":" + key, "[PolyQon] shade tree: " + sb);
        } catch (Throwable t) {
            XLog.error(TAG, "tree dump failed", t);
        }
    }

    private static void walk(View v, int depth, StringBuilder sb, int[] lines) {
        if (v == null || depth > MAX_DEPTH || lines[0] >= MAX_LINES) return;
        lines[0]++;
        sb.append('\n').append(indent(depth)).append(name(v));
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), depth + 1, sb, lines);
        }
    }

    private static String indent(int depth) {
        StringBuilder s = new StringBuilder(depth * 2);
        for (int i = 0; i < depth; i++) s.append("  ");
        return s.toString();
    }

    private static String name(View v) {
        String cls = v.getClass().getName();
        int dot = cls.lastIndexOf('.');
        String shortCls = dot >= 0 ? cls.substring(dot + 1) : cls;
        String id = idName(v);
        Drawable bg = v.getBackground();
        String bgName = bg == null ? "-" : bg.getClass().getSimpleName();
        int idInt = v.getId();
        return shortCls
                + (idInt == View.NO_ID ? "" : "#" + id)
                + " bg=" + bgName
                + " a=" + String.format(java.util.Locale.US, "%.2f", v.getAlpha())
                + (v.getVisibility() == View.VISIBLE ? "" : " vis=" + v.getVisibility())
                + " " + v.getWidth() + "x" + v.getHeight();
    }

    private static String idName(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID) return "no-id";
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            return "id:" + Integer.toHexString(v.getId());
        }
    }

    private ShadeTree() {
    }
}
