// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

/**
 * Regression tests for the module's pure logic. Runs on a desktop JVM against the
 * same sources the APK is built from, so a change to a pattern or a parser cannot
 * silently break the phone.
 */
public final class LogicTest {

    private static int failures = 0;

    public static void main(String[] args) {
        // ClockFace: hour-cycle rewriting must keep minutes, seconds and the
        // day-period marker correct, and must never invent a marker.
        check("24h keeps minutes", ClockFace.convert("h:mm a", "24h"), "H:mm");
        check("24h keeps seconds", ClockFace.convert("h:mm:ss a", "24h"), "H:mm:ss");
        check("12h adds marker", ClockFace.convert("H:mm", "12h"), "h:mm a");
        check("12h keeps existing marker", ClockFace.convert("H:mm a", "12h"), "h:mm a");
        check("empty mode is a no-op", ClockFace.convert("h:mm a", ""), "h:mm a");
        check("unknown mode is a no-op", ClockFace.convert("h:mm a", "banana"), "h:mm a");
        check("quoted literal untouched", ClockFace.convert("'H'h:mm", "24h"), "'H'H:mm");

        // SliderGradient: gradient stop parsing.
        check("two stops ok", arr(Stops.parse("#ff0000-#00ff00")), "ffff0000,ff00ff00");
        check("one stop rejected", arr(Stops.parse("#ff0000")), "null");
        check("bad hex rejected", arr(Stops.parse("#zzz-#fff")), "null");
        check("empty rejected", arr(Stops.parse("")), "null");

        System.out.println(failures == 0
                ? "all module logic checks passed"
                : failures + " check(s) FAILED");
        if (failures > 0) System.exit(1);
    }

    private static String arr(int[] values) {
        if (values == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format("%08x", values[i]));
        }
        return sb.toString();
    }

    private static void check(String name, String actual, String expected) {
        if (expected.equals(actual)) {
            System.out.println("ok   " + name);
        } else {
            failures++;
            System.out.println("FAIL " + name + ": expected <" + expected + "> got <" + actual + ">");
        }
    }

    private LogicTest() {
    }
}
