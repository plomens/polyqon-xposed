// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * ClockFace: the status-bar clock's format and seconds.
 *
 * <p>On One UI 7 the clock text is produced by {@code QSClockBellTower}, which
 * builds a date pattern in {@code getBestPatternFormat(boolean withSeconds)} — the
 * boolean is the ROM's own "show seconds" switch. So seconds are turned on by
 * asking for that form, and 12/24-hour by rewriting the pattern it returns (the
 * ROM decides 24-hour from a system setting, which the module must not change
 * globally).
 *
 * <p>Keys: {@code clock_show_seconds} ({@code true}) and {@code clock_format}
 * ({@code 12h} / {@code 24h}; empty = follow the phone).
 */
final class ClockFace {

    private static final String TAG = "clock_face";
    private static final String CLS_TOWER = "com.android.systemui.statusbar.policy.QSClockBellTower";

    static String hook(ClassLoader classLoader) {
        final Class<?> tower = Compat.findClass(classLoader, CLS_TOWER);
        if (tower == null) return Compat.missingClasses(CLS_TOWER);

        boolean attached = Compat.attached(Xp.hookAllMethods(tower, "getBestPatternFormat",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            if (param.args.length < 1) return;
                            boolean withSeconds = Boolean.TRUE.equals(param.args[0]);
                            if (!withSeconds && Config.getBoolean("clock_show_seconds", false)) {
                                param.args[0] = Boolean.TRUE;
                                XLog.once(TAG + ":sec", "[PolyQon] clock: seconds requested");
                            }
                        } catch (Throwable t) {
                            XLog.error(TAG, "seconds hook err", t);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            Object result = param.getResult();
                            if (!(result instanceof String)) return;
                            String pattern = (String) result;
                            String mode = Config.get("clock_format", "").trim();
                            if (mode.isEmpty()) return;
                            String adjusted = convert(pattern, mode);
                            if (!adjusted.equals(pattern)) {
                                param.setResult(adjusted);
                                XLog.once(TAG + ":fmt", "[PolyQon] clock: pattern "
                                        + pattern + " -> " + adjusted);
                            }
                        } catch (Throwable t) {
                            XLog.error(TAG, "format hook err", t);
                        }
                    }
                }));

        if (!attached) return "QSClockBellTower has no getBestPatternFormat";
        XLog.once(TAG, "[PolyQon] clock format hooks installed");
        return null;
    }

    /**
     * Rewrites a date pattern between 12- and 24-hour form. The pattern can carry
     * a day-period marker ("a") and quoted literals, so only bare h/H are touched.
     */
    static String convert(String pattern, String mode) {
        if (pattern == null || pattern.isEmpty()) return pattern;
        boolean want24 = "24h".equalsIgnoreCase(mode) || "24".equals(mode);
        boolean want12 = "12h".equalsIgnoreCase(mode) || "12".equals(mode);
        if (!want24 && !want12) return pattern;

        StringBuilder out = new StringBuilder(pattern.length() + 4);
        boolean quoted = false;
        boolean hasAmPm = false;

        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\'') {
                quoted = !quoted;
                out.append(c);
                continue;
            }
            if (quoted) {
                out.append(c);
                continue;
            }
            if (c == 'a') {
                hasAmPm = true;
                if (want24) continue;                 // drop the day-period marker
            }
            if (c == 'h' && want24) {
                out.append('H');
                continue;
            }
            if (c == 'H' && want12) {
                out.append('h');
                continue;
            }
            out.append(c);
        }

        String result = out.toString().replaceAll("\\s+$", "").trim();
        if (result.isEmpty()) return pattern;
        if (want12 && !hasAmPm) result = result + " a";
        return result;
    }

    private ClockFace() {
    }
}
