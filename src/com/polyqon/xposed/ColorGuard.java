// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

/**
 * Keeps Samsung's own colours legible.
 *
 * <p>Some One UI themes resolve a themed colour to pure black — the Quick
 * Settings tile background, the status-bar clock, a glyph — and on a dark panel
 * that is invisible text on an invisible tile. Seen on a retail Fold 6
 *: mobile data and Do Not Disturb tiles drew black-on-black until a
 * tile colour was forced.
 *
 * <p>This class is the safety net, applied inside the hooks after Samsung has
 * produced its colour: a colour that is effectively black where it must be
 * visible is replaced with a legible default. It never overrides a deliberate
 * colour — only values dark enough to be unreadable on a dark surface.
 */
final class ColorGuard {

    /** Below this luminance a colour reads as black on any dark surface. */
    private static final float BLACK_LUMA = 0.045f;

    /** Legible fall-backs: icon/text ink, and a neutral tile fill. */
    private static final int INK = 0xFFFFFFFF;
    private static final int TILE = 0xFF232B3D;

    private ColorGuard() {
    }

    /** Relative luminance of the RGB part of an ARGB colour, 0..1. */
    static float luma(int color) {
        float r = ((color >> 16) & 0xFF) / 255f;
        float g = ((color >> 8) & 0xFF) / 255f;
        float b = (color & 0xFF) / 255f;
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    /** A glyph or text colour that must be visible: black becomes white. */
    static int ink(int color) {
        if ((color >>> 24) == 0) return color;            // transparent stays transparent
        return luma(color) < BLACK_LUMA ? INK : color;
    }

    /** A surface fill that must be readable: black becomes the neutral tile. */
    static int surface(int color) {
        if ((color >>> 24) == 0) return color;
        return luma(color) < BLACK_LUMA ? TILE : color;
    }
}
