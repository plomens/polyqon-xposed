// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;

import java.util.Map;
import java.util.WeakHashMap;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;

/**
 * The clock in the Quick Settings header — QuickStar's header clock.
 *
 * <p>One UI 8.5 inflates {@code QSClockHeaderView}, an abstract {@code QSClock}
 * that is itself a {@code TextView}, and repaints it whenever the minute ticks
 * ({@code notifyTimeChanged}) or the resource set changes. Styling is therefore
 * applied on attach <em>and</em> after each time change, which is what keeps it
 * from reverting.
 *
 * <p>Keys (all optional): {@code qs_header_clock_color} ({@code #RRGGBB}),
 * {@code qs_header_clock_size} (sp, 0 = stock), {@code qs_header_clock_hide}
 * ({@code true} hides it). Live: re-applied when the configuration changes.
 */
final class QSHeaderClock {

    private static final String TAG = "qs_header_clock";
    private static final String CLS_HEADER_CLOCK =
            "com.android.systemui.statusbar.policy.QSClockHeaderView";

    private static final Map<TextView, Boolean> CLOCKS = new WeakHashMap<>();
    /** Stock colour and size per clock, so clearing the keys restores them. */
    private static final Map<TextView, int[]> ORIGINAL = new WeakHashMap<>();

    static String hook(ClassLoader classLoader) {
        final Class<?> headerClock = Compat.findClass(classLoader, CLS_HEADER_CLOCK);
        if (headerClock == null) return Compat.missingClasses(CLS_HEADER_CLOCK);

        MethodHook apply = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (param.thisObject instanceof TextView) {
                        restyle((TextView) param.thisObject);
                    }
                } catch (Throwable t) {
                    XLog.error(TAG, "header clock err", t);
                }
            }
        };

        boolean attached = Compat.attached(Xp.hookAllConstructors(headerClock, apply));
        attached |= Compat.attached(Xp.hookAllMethods(headerClock,
                "notifyTimeChanged", apply));
        // onAttachedToWindow is View's, so filter explicitly.
        attached |= Compat.attached(Xp.hookAllMethods(View.class, "onAttachedToWindow",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            if (headerClock.isInstance(param.thisObject)) {
                                restyle((TextView) param.thisObject);
                            }
                        } catch (Throwable t) {
                            XLog.error(TAG, "header clock attach err", t);
                        }
                    }
                }));

        if (!attached) return "QSClockHeaderView has no hookable member";

        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                java.util.List<TextView> clocks;
                synchronized (CLOCKS) {
                    clocks = new java.util.ArrayList<>(CLOCKS.keySet());
                }
                for (TextView clock : clocks) {
                    if (clock != null) restyle(clock);
                }
            }
        });

        XLog.once(TAG, "[PolyQon] QS header clock installed (live)");
        return null;
    }

    private static void restyle(TextView clock) {
        if (clock == null) return;
        synchronized (CLOCKS) {
            CLOCKS.put(clock, Boolean.TRUE);
        }

        if (Config.getBoolean("qs_header_clock_hide", false)) {
            clock.setVisibility(View.GONE);
            return;
        }
        if (clock.getVisibility() == View.GONE) clock.setVisibility(View.VISIBLE);

        synchronized (ORIGINAL) {
            if (!ORIGINAL.containsKey(clock)) {
                ORIGINAL.put(clock, new int[]{clock.getCurrentTextColor(),
                        Math.round(clock.getTextSize())});
            }
        }
        int[] original;
        synchronized (ORIGINAL) {
            original = ORIGINAL.get(clock);
        }

        int colour = parse(Config.get("qs_header_clock_color", "").trim());
        clock.setTextColor(colour != 0 ? colour
                : (original != null ? original[0] : clock.getCurrentTextColor()));

        int size = Config.getInt("qs_header_clock_size", 0);
        if (size > 0 && size <= 60) {
            clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        } else if (original != null) {
            clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, original[1]);
        }
    }

    private static int parse(String value) {
        if (value.isEmpty()) return 0;
        try {
            String hex = value.startsWith("#") ? value.substring(1) : value;
            long parsed = Long.parseLong(hex, 16);
            if (hex.length() <= 6) parsed |= 0xFF000000L;
            return (int) parsed;
        } catch (Throwable t) {
            return 0;
        }
    }

    private QSHeaderClock() {
    }
}
