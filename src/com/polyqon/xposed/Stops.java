// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

/**
 * Gradient stop parsing, deliberately free of Android types so it can be tested on
 * a desktop JVM (see tools/LogicTest.java). {@code #aabbcc-#ddeeff}, 2-8 stops.
 */
final class Stops {

    static int[] parse(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return null;
        String[] parts = trimmed.split("-");
        if (parts.length < 2 || parts.length > 8) return null;
        int[] colours = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String hex = parts[i].trim();
            if (hex.startsWith("#")) hex = hex.substring(1);
            if (hex.length() != 6 && hex.length() != 8) return null;
            try {
                long raw = Long.parseLong(hex, 16);
                colours[i] = (int) (hex.length() == 6 ? (0xFF000000L | raw) : raw);
            } catch (Throwable t) {
                return null;
            }
        }
        return colours;
    }

    private Stops() {
    }
}
