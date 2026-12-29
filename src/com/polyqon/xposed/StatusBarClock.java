// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextClock;
import android.widget.TextView;
import java.util.concurrent.atomic.AtomicBoolean;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Status-bar clock styling.
 *
 * <p>Three paths, tried independently and each isolated:
 * <ul>
 *   <li>One UI 7: {@code PhoneStatusBarClockManager} (field {@code mClockView}),</li>
 *   <li>One UI 8.5 position: {@code PhoneStatusBarClockManager.addClockView},
 *       which re-parents the clock between {@code mLeftContainer},
 *       {@code mMiddleContainer} and {@code mRightContainer},</li>
 *   <li>One UI 8.5: {@code PhoneStatusBarViewController} ({@code clock} /
 *       {@code mClockView} / {@code mLeftClock}),</li>
 *   <li>One UI 1-4.x / Android 8-12L: the legacy {@code policy.Clock}
 *       TextView subclass.</li>
 * </ul>
 * A build that matches none of them is reported as skipped, not as an error.
 */
public final class StatusBarClock {

    private static final String TAG = "clock";
    /** 40 x 500 ms: a cold SystemUI start can take ~20 s to build the clock manager. */
    private static final int MAX_ATTEMPTS = 40;

    private static final String CLS_ONE_UI_7 = "com.android.systemui.statusbar.phone.PhoneStatusBarClockManager";
    private static final String CLS_ONE_UI_85 = "com.android.systemui.statusbar.phone.PhoneStatusBarViewController";
    private static final String CLS_CLOCK_VIEW = "com.android.systemui.statusbar.policy.QSClockIndicatorView";
    private static final String CLS_POSITION_ENUM =
            "com.android.systemui.statusbar.phone.PhoneStatusBarClockManager$POSITION";
    private static final String CLS_LEGACY = "com.android.systemui.statusbar.policy.Clock";
    private static final String CLS_LEGACY_ALT = "com.android.systemui.statusbar.phone.Clock";

    // Containers the One UI 8.5 clock manager moves the clock between
    // (PhoneStatusBarClockManager.updateResources -> addClockView(container)).
    private static final String F_LEFT = "mLeftContainer";
    private static final String F_MIDDLE = "mMiddleContainer";
    private static final String F_RIGHT = "mRightContainer";

    private static boolean secondsWarned;
    /** The report is only written at load, so the runtime outcome is flushed once. */
    private static final AtomicBoolean POSITION_FLUSHED = new AtomicBoolean(false);
    /** Captured in the PhoneStatusBarClockManager constructor; the boot trigger reads it. */
    private static volatile Object clockManager;
    /** Samsung calls addClockView from inside updateResources; keeps that reentry out. */
    private static final AtomicBoolean APPLYING = new AtomicBoolean(false);

    public static String hook(ClassLoader classLoader) {
        int installed = 0;
        boolean found = false;

        Class<?> oneUi7 = Compat.findClass(classLoader, CLS_ONE_UI_7);
        if (oneUi7 != null) {
            found = true;
            if (Config.getBoolean("clock_tint_hook", false)) hookClockTint(oneUi7);
            if (hookOneUi7(oneUi7)) installed++;
            if (hookClockPosition(oneUi7)) installed++;
        }

        Class<?> oneUi85 = Compat.findClass(classLoader, CLS_ONE_UI_85);
        if (oneUi85 != null) {
            found = true;
            if (Config.getBoolean("clock_tint_hook", false)) hookClockTint(oneUi85);
            if (hookOneUi85(oneUi85)) installed++;
        }

        if (Config.getBoolean("clock_debug", false)) hookClockDraw(classLoader);

        Class<?> legacy = Compat.firstClass(classLoader, CLS_LEGACY, CLS_LEGACY_ALT);
        if (legacy != null) {
            found = true;
            if (hookLegacy(legacy)) installed++;
        }

        if (installed > 0) {
            Live.onConfig("clock", new Runnable() {
                @Override
                public void run() {
                    repaintAll();
                }
            });
            XLog.once(TAG, "[PolyQon] status-bar clock: " + installed + " hook path(s) active (live)");
            return null;
        }
        if (!found) return Compat.missingClasses(CLS_ONE_UI_7, CLS_ONE_UI_85, CLS_LEGACY);
        return "clock class found but no hookable members";
    }

    /**
     * One-shot draw diagnostics (`clock_debug=true`). A shader can be on the
     * paint and still paint one flat colour if the canvas reaches the glyphs
     * through a transform the shader does not expect, so this logs the exact
     * canvas and shader matrices plus the text metrics at the moment of draw.
     * Once per tracked view per process; costs nothing when the key is off.
     */
    private static void hookClockDraw(ClassLoader cl) {
        try {
            Class<?> tv = Class.forName("android.widget.TextView", false, cl);
            Xp.hookAllMethods(tv, "onDraw", new MethodHook() {
                @Override
                protected void beforeHookedMethod(HookParam param) {
                    try {
                        if (!(param.thisObject instanceof TextView)) return;
                        TextView v = (TextView) param.thisObject;
                        boolean tracked;
                        synchronized (CLOCKS) {
                            tracked = CLOCKS.containsKey(v);
                        }
                        if (!tracked) return;
                        android.graphics.Canvas c = (android.graphics.Canvas) param.args[0];
                        float[] cm = new float[9];
                        c.getMatrix().getValues(cm);
                        android.graphics.Shader s = v.getPaint().getShader();
                        float[] sm = new float[9];
                        String smx = "none";
                        if (s != null) {
                            android.graphics.Matrix lm = new android.graphics.Matrix();
                            if (s.getLocalMatrix(lm)) {
                                lm.getValues(sm);
                                smx = sm[0] + "," + sm[2] + "," + sm[4] + "," + sm[5];
                            } else {
                                smx = "identity";
                            }
                        }
                        CharSequence text = v.getText();
                        XLog.once("clock-draw-" + System.identityHashCode(v),
                                "[PolyQon] clock draw view=" + v.getWidth() + "x" + v.getHeight()
                                        + " scrollX=" + v.getScrollX()
                                        + " pad=" + v.getCompoundPaddingLeft() + "/" + v.getCompoundPaddingRight()
                                        + " gravity=" + v.getGravity()
                                        + " textSize=" + v.getTextSize()
                                        + " textW=" + (int) Math.ceil(v.getPaint().measureText(String.valueOf(text)))
                                        + " shader=" + (s != null)
                                        + " canvas=" + cm[0] + "," + cm[2] + "," + cm[4] + "," + cm[5]
                                        + " shaderM=" + smx);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XLog.once("clock-draw-hook", "[PolyQon] clock draw diagnostics installed (clock_debug)");
        } catch (Throwable t) {
            XLog.error("clock-draw-hook", "clock draw hook failed", t);
        }
    }

    private static boolean hookOneUi85(Class<?> type) {
        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    TextView clock = (TextView) getField(param.thisObject, "clock", "mClockView", "mLeftClock");
                    if (clock == null) return;
                    restyleClock(clock);
                    XLog.once("clock-restyle-85", "[PolyQon] clock restyled (One UI 8.5)");
                } catch (Throwable t) {
                    XLog.error("clock-85", "clock hook error", t);
                }
            }
        };

        // PhoneStatusBarViewController is a ViewController, not a View: it does
        // not declare onFinishInflate(), so hooking that name here returned an
        // empty set and did nothing. onViewAttached() is the real trigger.
        boolean attached = Compat.attached(Xp.hookAllMethods(type, "onViewAttached", hook));
        return attached;
    }

    /**
     * One UI 7 phones name the status-bar clock differently from 8.5 (and some
     * builds keep it in the view hierarchy instead of a named field). Prefer
     * the known names, then fall back to any TextView holding a clock-looking
     * value. This keeps one restyle path working across both versions.
     */
    private static TextView findClockView(Object host) {
        try {
            String[] names = {"mClockView", "mClock", "mTextView", "clock", "mLeftClock",
                    "mRightClock", "mCenterClock"};
            for (String name : names) {
                Object v = getField(host, name);
                if (v instanceof TextView) return (TextView) v;
            }
            Class<?> c = host.getClass();
            while (c != null && c != Object.class) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (!TextView.class.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    Object v = f.get(host);
                    if (!(v instanceof TextView)) continue;
                    CharSequence t = ((TextView) v).getText();
                    if (t != null && t.length() >= 4 && t.toString().indexOf(':') > 0) {
                        return (TextView) v;
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean hookOneUi7(Class<?> type) {
        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    TextView clock = findClockView(param.thisObject);
                    if (clock == null) return;
                    restyleClock(clock);
                    XLog.once("clock-restyle-7", "[PolyQon] clock restyled (One UI 7)");
                } catch (Throwable t) {
                    XLog.error("clock-7", "clock7 err", t);
                }
            }
        };

        boolean attached = Compat.attached(Xp.hookAllConstructors(type, hook));
        attached |= Compat.attached(Xp.hookAllMethods(type, "updateResources", hook));
        attached |= Compat.attached(Xp.hookAllMethods(type, "updateQuickStarStyle", hook));
        return attached;
    }

    /**
     * One UI 8.5 clock <em>position</em>.
     *
     * <p>Samsung no longer honours the clock view's own layout gravity. The
     * QuickStar position is applied in
     * {@code PhoneStatusBarClockManager.updateResources()}, which removes
     * {@code mClockView} from all three containers and calls
     * {@code addClockView(ViewGroup)} on the container for
     * {@code mClockPosition}. That method starts with
     *
     * <pre>
     * if (mGrandParentView == null || mClockView == null || !mIsChangedClockPosition) return;
     * </pre>
     *
     * and {@code mIsChangedClockPosition} is only ever set by
     * {@code updateQuickStarStyle()} — i.e. when the user changes the position
     * in QuickStar. On boot the method is called once from
     * {@code PhoneStatusBarViewController.onViewAttached()} with the flag still
     * {@code false}, so it returns immediately and the clock stays wherever the
     * status-bar layout inflated it. Hooking {@code addClockView} alone could
     * therefore never fire.
     *
     * <p>Fix: set {@code mClockPosition} and {@code mIsChangedClockPosition}
     * <em>before</em> Samsung's call so its own container/garden code runs, and
     * re-run that pass once the clock view is attached to the window.
     */
    private static boolean hookClockPosition(Class<?> type) {
        // The manager owns the clock view and the three containers; keeping the
        // instance lets the boot trigger re-run Samsung's own layout pass.
        MethodHook capture = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                clockManager = param.thisObject;
            }
        };
        boolean attached = Compat.attached(Xp.hookAllConstructors(type, capture));

        MethodHook force = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void beforeHookedMethod(HookParam param) {
                forceClockFields(param.thisObject, Config.get("clock_gravity", "left"));
            }

            @Override
            protected void afterHookedMethod(HookParam param) {
                reportApplied(param.thisObject);
            }
        };
        boolean resources = Compat.attached(Xp.hookAllMethods(type, "updateResources", force));
        attached |= resources;

        // Boot trigger that does not depend on Samsung calling updateResources
        // with the flag set: the clock view is attached to the status bar
        // window once, after the manager exists.
        Class<?> clockView = Compat.findClass(type.getClassLoader(), CLS_CLOCK_VIEW);
        boolean attachHook = false;
        if (clockView != null) {
            attachHook = Compat.attached(Xp.hookAllMethods(clockView, "onAttachedToWindow",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            if (!(param.thisObject instanceof TextView)) return;
                            final TextView clock = (TextView) param.thisObject;
                            scheduleApply(clock);
                            // Samsung sets the status-bar clock colour from its
                            // own theme pass *after* the view is attached, which
                            // silently overwrote clock_color. Re-apply once the
                            // bar has settled, twice, so the configured colour
                            // is the one left on screen.
                            restyleSoon(clock, 800);
                            restyleSoon(clock, 2400);
                        }
                    }));
        }
        attached |= attachHook;

        StatusReport.record("clock_position",
                attached ? StatusReport.INSTALLED : StatusReport.SKIPPED,
                attached ? "updateResources" + (attachHook ? " + clock.onAttachedToWindow" : "")
                        : "updateResources not found");
        if (attached) {
            XLog.once("clock-position", "[PolyQon] clock position hook installed (One UI 8.5):"
                    + " updateResources=" + resources + " attach=" + attachHook);
        }
        return attached;
    }

    /** One bounded re-apply, so a later Samsung theme pass cannot keep its colour. */
    private static void restyleSoon(final TextView clock, long delayMs) {
        try {
            clock.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        restyleClock(clock);
                    } catch (Throwable t) {
                        XLog.error("clock-color", "delayed restyle failed", t);
                    }
                }
            }, delayMs);
        } catch (Throwable ignored) {
        }
    }

    /**
     * The containers are filled in by
     * {@code PhoneStatusBarViewController.onViewAttached()}, which can run after
     * the clock view is attached to its window. Retry a bounded number of times
     * until the requested container exists and holds the clock.
     */
    private static void scheduleApply(final TextView clock) {
        applyAttempt(clock, 0);
    }

    private static void applyAttempt(final TextView clock, final int attempt) {
        if (clock == null) return;
        clock.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    Object manager = clockManager;
                    if (manager == null) {
                        XLog.once("clock-position-nomanager", "[PolyQon] clock position: manager not captured yet");
                        // A cold SystemUI start can take seconds before the
                        // manager is constructed; keep trying instead of
                        // giving up on the first 300 ms tick.
                        if (attempt < MAX_ATTEMPTS) applyAttempt(clock, attempt + 1);
                        return;
                    }
                    boolean applied = applyPosition(manager, clock);
                    if (!applied && attempt < MAX_ATTEMPTS) applyAttempt(clock, attempt + 1);
                } catch (Throwable t) {
                    XLog.error("clock-position", "clock position err (posted)", t);
                }
            }
        }, attempt == 0 ? 300 : 500);
    }

    /** Applies the configured position; returns false while the container is not ready. */
    private static boolean applyPosition(Object manager, TextView clock) {
        if (manager == null || clock == null) return false;
        if (!Config.targetMatches(clock)) return false;

        String gravity = Config.get("clock_gravity", "left");
        String field = containerField(gravity);
        Object value = getField(manager, field);
        if (!(value instanceof ViewGroup)) {
            StatusReport.record("clock_position", StatusReport.SKIPPED, field + " not found");
            return false;
        }
        ViewGroup target = (ViewGroup) value;

        // 1. Let Samsung's own pass do the move (container/garden bookkeeping).
        if (forceClockFields(manager, gravity)) {
            try {
                Helpers.callMethod(manager, "updateResources");
            } catch (Throwable t) {
                XLog.error("clock-position-call", "updateResources() unavailable", t);
            }
        }

        // 2. Samsung's pass is a no-op if its containers were not ready yet, so
        //    verify the result and reparent directly when it did not take.
        if (!APPLYING.compareAndSet(false, true)) return clock.getParent() == target;
        try {
            if (clock.getParent() != target) {
                ViewGroup parent = clock.getParent() instanceof ViewGroup ? (ViewGroup) clock.getParent() : null;
                if (parent != null) parent.removeView(clock);
                // ViewGroup.addView() normalises foreign LayoutParams itself.
                target.addView(clock);
            }
            target.setVisibility(View.VISIBLE);
            hideEmptyContainers(manager, target);
        } finally {
            APPLYING.set(false);
        }

        restyleClock(clock);

        StatusReport.record("clock_position", StatusReport.INSTALLED, "gravity=" + gravity + " -> " + field);
        XLog.once("clock-position-applied-" + gravity,
                "[PolyQon] clock position applied: " + gravity + " (" + field + ")");
        flushPositionReport(clock);
        return true;
    }

    /**
     * Points the manager at the configured QuickStar position and clears the
     * early-return guard, so the next {@code updateResources()} really runs.
     */
    private static boolean forceClockFields(Object manager, String gravity) {
        if (manager == null) return false;
        try {
            Class<?> enumType = Class.forName(CLS_POSITION_ENUM, false, manager.getClass().getClassLoader());
            String name;
            if ("left".equals(gravity) || "start".equals(gravity)) name = "LEFT";
            else if ("right".equals(gravity) || "end".equals(gravity)) name = "RIGHT";
            else name = "MIDDLE";
            Object position = enumType.getField(name).get(null);
            Helpers.setObjectField(manager, "mClockPosition", position);
            Helpers.setBooleanField(manager, "mIsChangedClockPosition", true);
            return true;
        } catch (Throwable t) {
            XLog.error("clock-position-force", "cannot set clock position fields", t);
            return false;
        }
    }

    /** Runs after Samsung's own updateResources() so the status file shows the result. */
    private static void reportApplied(Object manager) {
        try {
            if (manager == null) return;
            TextView clock = (TextView) getField(manager, "mClockView", "mClock", "mTextView");
            if (clock == null) return;
            String field = containerField(Config.get("clock_gravity", "left"));
            Object target = getField(manager, field);
            boolean inTarget = target instanceof ViewGroup && clock.getParent() == target;
            StatusReport.record("clock_position",
                    inTarget ? StatusReport.INSTALLED : StatusReport.SKIPPED,
                    "updateResources -> " + (inTarget ? "clock in " + field : "clock NOT in " + field));
            XLog.once("clock-position-resources", "[PolyQon] clock position: updateResources ran, in "
                    + field + "=" + inTarget);
            flushPositionReport(clock);
        } catch (Throwable t) {
            XLog.error("clock-position-report", "clock position report err", t);
        }
    }

    /**
     * The status file is written once at load, so the runtime position result is
     * flushed here — once per process, off the hook call itself.
     */
    private static void flushPositionReport(View clock) {
        if (!POSITION_FLUSHED.compareAndSet(false, true)) return;
        try {
            final Context context = clock.getContext();
            clock.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        StatusReport.flush(context, "clock-position");
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** The container field matching the {@code clock_gravity} config value. */
    private static String containerField(String gravity) {
        if ("left".equals(gravity) || "start".equals(gravity)) return F_LEFT;
        if ("right".equals(gravity) || "end".equals(gravity)) return F_RIGHT;
        return F_MIDDLE;
    }

    /** An unused clock container is hidden by Samsung too, so match that. */
    private static void hideEmptyContainers(Object manager, ViewGroup keep) {
        for (String name : new String[]{F_LEFT, F_MIDDLE, F_RIGHT}) {
            Object value = getField(manager, name);
            if (!(value instanceof ViewGroup)) continue;
            ViewGroup container = (ViewGroup) value;
            if (container == keep || container.getChildCount() > 0) continue;
            container.setVisibility(View.GONE);
        }
    }

    /** Android 8-12L / One UI 1-4.x: the clock view itself is a TextView. */
    private static boolean hookLegacy(Class<?> type) {
        MethodHook hook = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (!(param.thisObject instanceof TextView)) return;
                    restyleClock((TextView) param.thisObject);
                    XLog.once("clock-restyle-legacy", "[PolyQon] clock restyled (legacy TextView path)");
                } catch (Throwable t) {
                    XLog.error("clock-legacy", "legacy clock err", t);
                }
            }
        };

        boolean attached = Compat.attached(Xp.hookAllConstructors(type, hook));
        // policy.Clock does not declare onFinishInflate() (that is View's, and an
        // inherited-method hook here found nothing); it does declare
        // onAttachedToWindow(), which is the lifecycle point we want anyway.
        if (Compat.declares(type, "onAttachedToWindow")) {
            attached |= Compat.attached(Xp.hookAllMethods(type, "onAttachedToWindow", hook));
        }
        return attached;
    }

    /** Stock colour and text size per clock, so clearing a key restores them. */
    private static final java.util.Map<TextView, float[]> ORIGINALS = new java.util.WeakHashMap<>();

    /** Clock views seen so far, so a settings change can restyle them at once. */
    private static final java.util.Map<TextView, Boolean> CLOCKS = new java.util.WeakHashMap<>();

    private static void repaintAll() {
        java.util.List<TextView> clocks;
        synchronized (CLOCKS) {
            clocks = new java.util.ArrayList<>(CLOCKS.keySet());
        }
        for (TextView clock : clocks) {
            try {
                if (clock != null) restyleClock(clock);
            } catch (Throwable ignored) {
            }
        }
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
                clock.requestLayout();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Set while the gradient paints, so our own setTextColor cannot recurse. */
    static final ThreadLocal<Boolean> GRADIENT_PAINTING = new ThreadLocal<>();

    /**
     * Samsung's DarkIconDispatcher calls setTextColor on the clock every time the
     * app behind the bar switches light/dark, which wipes a Paint shader within a
     * second. Re-apply right after that call.
     */
    private static void hookClockTint(Class<?> clockClass) {
        if (clockClass == null) return;
        try {
            Xp.hookAllMethods(clockClass, "setTextColor", new MethodHook() {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        if (Boolean.TRUE.equals(GRADIENT_PAINTING.get())) return;
                        if (!(param.thisObject instanceof TextView)) return;
                        TextView tv = (TextView) param.thisObject;
                        boolean tracked;
                        synchronized (CLOCKS) {
                            tracked = CLOCKS.containsKey(tv);
                        }
                        if (!tracked) return;
                        GRADIENT_PAINTING.set(Boolean.TRUE);
                        try {
                            ClockGradient.apply(tv, "clock");
                        } finally {
                            GRADIENT_PAINTING.remove();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XLog.once("clock-tint-hook", "[PolyQon] clock tint hook installed");
        } catch (Throwable t) {
            XLog.error("clock-tint-hook", "clock tint hook failed", t);
        }
    }

    private static void restyleClock(TextView clock) {
        if (clock == null) return;
        if (!Config.targetMatches(clock)) return;
        synchronized (CLOCKS) {
            CLOCKS.put(clock, Boolean.TRUE);
        }

        if (Config.getBoolean("clock_hide", false)) {
            clock.setVisibility(View.GONE);
            return;
        }

        setClockGravity(clock, parseGravity(Config.get("clock_gravity", "left")));

        synchronized (ORIGINALS) {
            if (!ORIGINALS.containsKey(clock)) {
                ORIGINALS.put(clock, new float[]{clock.getCurrentTextColor(), clock.getTextSize()});
            }
        }
        float[] original;
        synchronized (ORIGINALS) {
            original = ORIGINALS.get(clock);
        }

        int color = parseColor(Config.get("clock_color", ""));
        if (color != -1) {
            clock.setTextColor(ColorGuard.ink(color));
        } else if (original != null) {
            // The "original" can itself be a themed black (seen on a retail
            // Fold 6, 2026-11-19): restoring it made the clock invisible.
            clock.setTextColor(ColorGuard.ink((int) original[0]));
        }
        // Size first, then the gradient: the shader width is measured from the
        // text with the paint's current size, so measuring before the size is
        // applied made the ramp narrower than the drawn text and clamped it to
        // the last stop.
        int size = Config.getInt("clock_size", 0);
        if (size > 0) {
            // Samsung keeps a fixed-width container for the clock. A size that
            // makes the text wider than that box is drawn clipped ("3:4" for
            // "3:40"), so the requested size is clamped to what actually fits.
            float applied = size;
            try {
                CharSequence t = clock.getText();
                int box = clock.getWidth() - clock.getCompoundPaddingLeft()
                        - clock.getCompoundPaddingRight();
                if (t != null && t.length() > 0 && box > 0) {
                    clock.setTextSize(applied);
                    float want = android.text.Layout.getDesiredWidth(t, clock.getPaint());
                    if (want > box) {
                        applied = Math.max(8f, applied * box / want);
                        XLog.once("clock-size-clamp", "[PolyQon] clock size " + size
                                + " clamped to " + applied + " (box=" + box + " want=" + want + ")");
                    }
                }
            } catch (Throwable ignored) {
            }
            clock.setTextSize(applied);
            // Samsung's clock container keeps the width it measured for the stock
            // text, so a later text ("3:40") can be wider than the view and the
            // last glyph is cut off ("3:4"). Ask for the width the current text
            // actually needs at the applied size, then re-measure.
            try {
                CharSequence text = clock.getText();
                if (text != null && text.length() > 0) {
                    float desired = android.text.Layout.getDesiredWidth(text, clock.getPaint());
                    int pad = clock.getCompoundPaddingLeft() + clock.getCompoundPaddingRight();
                    int need = (int) Math.ceil(desired) + pad + 2;
                    if (clock.getWidth() > 0 && need > clock.getWidth()) {
                        clock.setMinWidth(need);
                    }
                }
            } catch (Throwable ignored) {
            }
            clock.requestLayout();
            clock.invalidate();
        } else {
            restoreStockSize(clock);
        }
        // A gradient wins over the flat colour; an unusable key falls back to it.
        ClockGradient.apply(clock, "clock");

        String weight = Config.get("clock_font_weight", "");
        String family = Config.get("clock_font_family", "");
        if (!weight.isEmpty() || !family.isEmpty()) {
            int style;
            if ("bold".equals(weight)) style = Typeface.BOLD;
            else if ("italic".equals(weight)) style = Typeface.ITALIC;
            else style = Typeface.NORMAL;

            Typeface typeface;
            if ("monospace".equals(family)) typeface = Typeface.create(Typeface.MONOSPACE, style);
            else if ("serif".equals(family)) typeface = Typeface.create(Typeface.SERIF, style);
            else if ("light".equals(weight)) typeface = Typeface.create("sans-serif-light", Typeface.NORMAL);
            else typeface = Typeface.create(Typeface.DEFAULT, style);
            clock.setTypeface(typeface);
        }

        if (!(clock instanceof TextClock)) {
            // One UI's status-bar clock is its own TextView, not a TextClock, so
            // the format setters below never reached it. Drive the text from a
            // one-second ticker instead; Samsung repaints once a minute, so our
            // writes win between its updates.
            startSecondsTicker(clock);
            return;
        }

        TextClock textClock = (TextClock) clock;
        String format = Config.get("clock_format", "");
        boolean showDate = Config.getBoolean("clock_date", false);
        boolean showSeconds = Config.getBoolean("clock_show_seconds", false);

        if (showDate) {
            textClock.setFormat12Hour(showSeconds ? "EEE d MMM h:mm:ss" : "EEE d MMM h:mm");
            textClock.setFormat24Hour(showSeconds ? "EEE d MMM HH:mm:ss" : "EEE d MMM HH:mm");
        } else if ("12h".equals(format)) {
            textClock.setFormat12Hour(showSeconds ? "h:mm:ss" : "h:mm");
        } else if ("24h".equals(format)) {
            textClock.setFormat24Hour(showSeconds ? "HH:mm:ss" : "HH:mm");
        } else if (showSeconds) {
            textClock.setFormat12Hour("h:mm:ss");
            textClock.setFormat24Hour("HH:mm:ss");
        }
    }

    /** Live tickers, one per clock view, so re-styling cannot stack them. */
    private static final java.util.Map<TextView, Runnable> TICKERS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Writes HH:mm:ss (or h:mm:ss / with date) into a clock view every second.
     * Turning clock_show_seconds off stops the ticker and lets the system paint
     * the clock again on its own.
     */
    private static void startSecondsTicker(TextView clock) {
        Runnable previous;
        synchronized (TICKERS) {
            previous = TICKERS.remove(clock);
        }
        if (previous != null) {
            clock.removeCallbacks(previous);
        }
        if (!Config.getBoolean("clock_show_seconds", false)) {
            return;
        }
        final Runnable[] self = new Runnable[1];
        self[0] = new Runnable() {
            @Override
            public void run() {
                try {
                    String format = Config.get("clock_format", "");
                    boolean is24 = "24h".equals(format) || (!"12h".equals(format)
                            && android.text.format.DateFormat.is24HourFormat(clock.getContext()));
                    boolean withDate = Config.getBoolean("clock_date", false);
                    String pattern = (withDate ? "EEE d MMM " : "") + (is24 ? "HH:mm:ss" : "h:mm:ss");
                    clock.setText(new java.text.SimpleDateFormat(pattern,
                            java.util.Locale.getDefault()).format(new java.util.Date()));
                } catch (Throwable ignored) {
                }
                if (self[0] != null) {
                    long delay = 1000L - (System.currentTimeMillis() % 1000L);
                    clock.postDelayed(self[0], Math.max(120L, delay));
                }
            }
        };
        synchronized (TICKERS) {
            TICKERS.put(clock, self[0]);
        }
        clock.post(self[0]);
        if (!secondsWarned) {
            secondsWarned = true;
            XLog.once("clock-seconds", "[PolyQon] clock_show_seconds: ticking the One UI clock view");
        }
    }

    private static int parseGravity(String value) {
        if ("left".equals(value) || "start".equals(value)) return 19;
        if ("right".equals(value) || "end".equals(value)) return 21;
        return 17;
    }

    private static int parseColor(String value) {
        try {
            return (int) (Long.parseLong(value.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static Object getField(Object target, String... names) {
        for (String name : names) {
            try {
                return Helpers.getObjectField(target, name);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void setClockGravity(View view, int gravity) {
        if (view == null) return;
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params == null) return;

        if (params instanceof LinearLayout.LayoutParams) {
            ((LinearLayout.LayoutParams) params).gravity = gravity;
        } else if (params instanceof FrameLayout.LayoutParams) {
            ((FrameLayout.LayoutParams) params).gravity = gravity;
        } else if (params instanceof RelativeLayout.LayoutParams) {
            RelativeLayout.LayoutParams relative = (RelativeLayout.LayoutParams) params;
            if (gravity == 19) {
                relative.addRule(RelativeLayout.CENTER_VERTICAL);
                relative.addRule(RelativeLayout.ALIGN_PARENT_START);
            } else if (gravity == 17) {
                relative.addRule(RelativeLayout.CENTER_IN_PARENT);
            } else if (gravity == 21) {
                relative.addRule(RelativeLayout.CENTER_VERTICAL);
                relative.addRule(RelativeLayout.ALIGN_PARENT_END);
            }
        }

        params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        view.setLayoutParams(params);
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            text.setIncludeFontPadding(false);
            text.setGravity(17);
        }
        view.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        view.requestLayout();
    }

    private StatusBarClock() {
    }
}
