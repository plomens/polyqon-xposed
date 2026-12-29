// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Lockscreen clock styling.
 *
 * <p>{@code KeyguardClockSwitch} covers Android 12+ (One UI 4+) and
 * {@code KeyguardStatusView} covers Android 8-11 (One UI 1-3.x). Both are
 * hooked when present; the restyle is idempotent, so running twice is safe.
 *
 * <p>One UI 8.5 / Android 16 removed both classes. The lockscreen clock is now
 * an {@code AnimatableClockView} (a {@code TextView}) inflated by
 * {@code KeyguardClockViewBinder}, so it is restyled directly.
 */
public final class LockscreenClock {

    private static final String CLS_CLOCK_SWITCH = "com.android.keyguard.KeyguardClockSwitch";
    private static final String CLS_STATUS_VIEW = "com.android.keyguard.KeyguardStatusView";
    // One UI 8.x / Android 16 removed both of the classes above. The clock lives
    // in the keyguard clock binder and these two views now.
    private static final String CLS_CLOCK_VIEW_BINDER = "com.android.systemui.keyguard.ui.binder.KeyguardClockViewBinder";
    private static final String CLS_ANIMATABLE_CLOCK = "com.android.systemui.shared.clocks.AnimatableClockView";

    /** Stock colour and size per clock, so clearing a key restores them. */
    private static final java.util.Map<TextView, float[]> ORIGINALS = new java.util.WeakHashMap<>();

    /** Clocks and containers seen so far, restyled when the config changes. */
    private static final java.util.Map<View, Boolean> SEEN = new java.util.WeakHashMap<>();

    public static String hook(ClassLoader classLoader) {

        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (!(param.thisObject instanceof ViewGroup)) return;
                    final ViewGroup group = (ViewGroup) param.thisObject;
                    remember(group);
                    restyle(group);
                    if (group.getChildCount() == 0) {
                        // Constructed before its children are inflated: re-apply
                        // once the view is attached and laid out.
                        group.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    restyle(group);
                                } catch (Throwable t) {
                                    XLog.error("ls-clock-post", "ls clock post err", t);
                                }
                            }
                        });
                    }
                    XLog.once("ls-clock", "[PolyQon] lockscreen clock restyled");
                } catch (Throwable t) {
                    XLog.error("ls-clock", "ls clock err", t);
                }
            }
        };

        boolean attached = false;
        Class<?> clockSwitch = Compat.findClass(classLoader, CLS_CLOCK_SWITCH);
        if (clockSwitch != null) {
            attached |= Compat.attached(Xp.hookAllConstructors(clockSwitch, hook));
            attached |= Compat.attached(Xp.hookAllMethods(clockSwitch, "onFinishInflate", hook));
            attached |= Compat.attached(Xp.hookAllMethods(clockSwitch, "onAttachedToWindow", hook));
        }

        Class<?> statusView = Compat.findClass(classLoader, CLS_STATUS_VIEW);
        if (statusView != null) {
            attached |= Compat.attached(Xp.hookAllConstructors(statusView, hook));
            attached |= Compat.attached(Xp.hookAllMethods(statusView, "onFinishInflate", hook));
            attached |= Compat.attached(Xp.hookAllMethods(statusView, "onAttachedToWindow", hook));
        }

        // One UI 8.5 / Android 16: both classes above are gone; the keyguard
        // clock binder inflates an AnimatableClockView instead.
        Class<?> animatable = Compat.findClass(classLoader, CLS_ANIMATABLE_CLOCK);
        if (animatable != null) {
            attached |= hookAnimatable(animatable);
        }

        if (attached) {
            Live.onConfig("ls_clock", new Runnable() {
                @Override
                public void run() {
                    repaintAll();
                }
            });
            XLog.once("ls-clock", "[PolyQon] lockscreen clock hook installed (live)");
            return null;
        }
        if (clockSwitch == null && statusView == null && animatable == null) {
            return Compat.missingClasses(CLS_CLOCK_SWITCH, CLS_STATUS_VIEW, CLS_ANIMATABLE_CLOCK);
        }
        return "class found but no hookable members";
    }

    /**
     * One UI 8.5 / Android 16: {@code AnimatableClockView} (a TextView) is the
     * rendered lockscreen clock. It has no {@code setTextColor} /
     * {@code setTextSize} override, so the styling runs after its constructor
     * and again once it is attached and the time format is refreshed.
     */
    private static void remember(View view) {
        if (view == null) return;
        synchronized (SEEN) {
            SEEN.put(view, Boolean.TRUE);
        }
    }

    private static void repaintAll() {
        java.util.List<View> views;
        synchronized (SEEN) {
            views = new java.util.ArrayList<>(SEEN.keySet());
        }
        for (View view : views) {
            try {
                if (view instanceof TextView) restyleClockView((TextView) view);
                else if (view instanceof ViewGroup) restyle((ViewGroup) view);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean hookAnimatable(Class<?> type) {
        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (!(param.thisObject instanceof TextView)) return;
                    remember((TextView) param.thisObject);
                    restyleClockView((TextView) param.thisObject);
                    XLog.once("ls-clock-animatable",
                            "[PolyQon] lockscreen clock restyled (AnimatableClockView)");
                } catch (Throwable t) {
                    XLog.error("ls-clock-animatable", "ls clock err", t);
                }
            }
        };

        boolean attached = Compat.attached(Xp.hookAllConstructors(type, hook));
        attached |= Compat.attached(Xp.hookAllMethods(type, "onAttachedToWindow", hook));
        attached |= Compat.attached(Xp.hookAllMethods(type, "refreshFormat", hook));
        return attached;
    }

    /** Puts the clock's stock text size back when clock_size is cleared. */
    private static void restoreStockSize(TextView clock) {
        try {
            float[] original;
            synchronized (ORIGINALS) {
                original = ORIGINALS.get(clock);
            }
            if (original != null) {
                clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, original[1]);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void restyleClockView(TextView clock) {
        if (clock == null) return;
        if (!Config.targetMatches(clock)) return;

        // Live: every key is read here, so a change needs no reload.
        int size = Config.getInt("ls_clock_size", 0);
        String color = Config.get("ls_clock_color", "");
        boolean hide = Config.getBoolean("ls_clock_hide", false);

        if (hide) {
            clock.setVisibility(View.GONE);
            return;
        }
        if (clock.getVisibility() == View.GONE) clock.setVisibility(View.VISIBLE);

        if (size <= 0) restoreStockSize(clock);
        float spacing = Config.getInt("ls_clock_space", 0) / 100f;
        if (spacing > 0f) {
            clock.setLetterSpacing(spacing);
        } else {
            clock.setLetterSpacing(0f);
        }

        if (size > 0) {
            clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
            // AnimatableClockView.onMeasure() re-applies this field (in pixels)
            // over the text size, so the configured size has to be written there
            // too or the next measure pass undoes setTextSize().
            try {
                float px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size,
                        clock.getResources().getDisplayMetrics());
                clock.getClass().getField("lastUnconstrainedTextSize").setFloat(clock, px);
            } catch (Throwable ignored) {
            }
        }

        synchronized (ORIGINALS) {
            if (!ORIGINALS.containsKey(clock)) {
                ORIGINALS.put(clock, new float[]{clock.getCurrentTextColor(), clock.getTextSize()});
            }
        }
        float[] original;
        synchronized (ORIGINALS) {
            original = ORIGINALS.get(clock);
        }

        int parsed = parseColor(color);
        if (parsed == -1 && original != null) {
            // Key cleared: put Samsung's own colour and size back.
            clock.setTextColor((int) original[0]);
            restoreStockSize(clock);
        }
        if (parsed != -1) {
            clock.setTextColor(parsed);
            // animateDoze() / animateFoldAppear() repaint from these fields, so
            // they carry the configured colour as well.
            try {
                Helpers.setIntField(clock, "lockScreenColor", parsed);
            } catch (Throwable ignored) {
            }
            try {
                Helpers.setIntField(clock, "dozingColor", parsed);
            } catch (Throwable ignored) {
            }
        }

        // LockStar-style placement: the clock keeps its stock size/colour and can
        // be moved up/down (ls_clock_y) and left/centre/right (ls_clock_align)
        // without touching anything else on the screen.
        int offsetDp = Config.getInt("ls_clock_y", 0);
        clock.setTranslationY(offsetDp * clock.getResources().getDisplayMetrics().density);

        String align = Config.get("ls_clock_align", "center").trim().toLowerCase();
        float dx = 0f;
        try {
            View parent = (clock.getParent() instanceof View) ? (View) clock.getParent() : null;
            if (parent != null && parent.getWidth() > 0 && clock.getWidth() > 0) {
                float slack = (parent.getWidth() - clock.getWidth()) / 2f;
                if ("left".equals(align)) dx = -slack;
                else if ("right".equals(align)) dx = slack;
            }
        } catch (Throwable ignored) {
        }
        clock.setTranslationX(dx);

        // A gradient wins over the flat colour; an unusable key falls back to it.
        ClockGradient.apply(clock, "ls_clock");
    }

    private static int parseColor(String value) {
        if (value == null || value.isEmpty()) return -1;
        try {
            return (int) (Long.parseLong(value.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** A date line reads like "Mon, 16 Nov" or "16 November" — the clock never does. */
    private static boolean looksLikeDate(CharSequence cs) {
        if (cs == null) return false;
        String s = cs.toString();
        if (s.length() < 4 || s.length() > 40) return false;
        return s.matches(".*\\b(Mon|Tue|Wed|Thu|Fri|Sat|Sun|Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\\b.*");
    }

    private static void restyle(ViewGroup group) {
        if (group == null) return;
        if (!Config.targetMatches(group)) return;
        int size = Config.getInt("ls_clock_size", 0);
        String color = Config.get("ls_clock_color", "");
        boolean hide = Config.getBoolean("ls_clock_hide", false);
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof TextView) {
                TextView text = (TextView) child;
                if (hide) text.setVisibility(View.GONE);
                else if (text.getVisibility() == View.GONE) text.setVisibility(View.VISIBLE);
                if (Config.getBoolean("ls_date_hide", false) && looksLikeDate(text.getText())) {
                    text.setVisibility(View.GONE);
                    continue;
                }
                if (size > 0) text.setTextSize(size);
                text.setTranslationY(Config.getInt("ls_clock_y", 0)
                        * text.getResources().getDisplayMetrics().density);
                if (!color.isEmpty()) {
                    try {
                        text.setTextColor((int) (Long.parseLong(color.replace("#", ""), 16) | 0xFF000000L));
                    } catch (Throwable ignored) {
                    }
                }
                ClockGradient.apply(text, "ls_clock");
            } else if (child instanceof ViewGroup) {
                restyle((ViewGroup) child);
            }
        }
    }

    private LockscreenClock() {
    }
}
