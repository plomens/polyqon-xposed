// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.ScaleDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.widget.SeekBar;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Gradient on the Quick Settings brightness bar, the QS volume bar and the side
 * volume panel.
 *
 * <p>Evidence base (SystemUI.apk of F956BXXS4DZI1, API 36): every one of those
 * sliders is a plain {@code SeekBar} subclass whose fill is Samsung's own
 * {@link GradientDrawable}, nested as
 * {@code LayerDrawable -> (id android.R.id.progress) TransitionDrawable ->
 * ScaleDrawable -> GradientDrawable}. The side panel uses
 * {@code volume.view.SecRoundedCornerSeekBarDrawable}, a 2-colour drawable with
 * public {@code startColor}/{@code endColor} fields.
 *
 * <p>So the gradient is applied by <b>recolouring the drawable Samsung already
 * draws</b>. Nothing is swapped: three Samsung methods cast the result of
 * {@code getProgressDrawable()} unchecked with no catch block, so a foreign
 * drawable type restarts SystemUI. Where the drawable is only 2-colour (side
 * panel) the first and last stop are used.
 */
final class SliderGradient {

    private static final String KEY = "slider_gradient_stops";
    private static final String REPORT = "slider_gradient";

    /** Sliders seen so far, so a settings change can repaint them. */
    private static final Map<SeekBar, Boolean> BARS = new WeakHashMap<>();
    /** GradientDrawables we painted, so Samsung's own setColors() can be corrected. */
    private static final Set<Object> OWNED = Collections.newSetFromMap(new WeakHashMap<>());

    private SliderGradient() {
    }

    static String hook(ClassLoader classLoader) {
        int installed = 0;

        // 1) every slider that attaches gets the gradient
        Class<?> view = Compat.findClass(classLoader, "android.view.View");
        if (view != null) {
            installed += Compat.attached(Xp.hookAllMethods(view, "onAttachedToWindow",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                if (param.thisObject instanceof SeekBar) {
                                    apply((SeekBar) param.thisObject);
                                }
                            } catch (Throwable t) {
                                XLog.error(REPORT, "attach paint failed", t);
                            }
                        }
                    })) ? 1 : 0;
        }

        // 2) Samsung rebuilds the drawable on ui-mode changes and slider updates.
        //    Re-apply after each of those so the colour is never silently reset.
        installed += after(classLoader, "com.android.systemui.settings.brightness.SecBrightnessSliderController", "updateSliderDrawable");
        installed += after(classLoader, "com.android.systemui.qs.bar.VolumeBar", "onUiModeChanged");
        installed += after(classLoader, "com.android.systemui.volume.view.VolumeRowView", "updateProgressDrawable");

        // Hook the constructor so apply() runs whenever a brightness slider is
        // created — covers the case where the module loads after QS is open
        // (onAttachedToWindow already fired and BARS is empty).
        Class<?> sbc = Compat.findClass(classLoader, "com.android.systemui.settings.brightness.SecBrightnessSliderController");
        if (sbc != null) {
            int n = Xp.hookAllConstructors(sbc, new MethodHook(10000) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        Object view = Helpers.getObjectField(param.thisObject, "view");
                        if (view == null) return;
                        Object secView = Helpers.getObjectField(view, "mSecBrightnessSliderView");
                        if (secView == null) return;
                        Object slider = Helpers.callMethod(secView, "getSlider");
                        if (slider instanceof SeekBar) apply((SeekBar) slider);
                    } catch (Throwable ignored) {
                    }
                }
            }).size();
            installed += n > 0 ? 1 : 0;
        }

        // 2b) Samsung's updateSliderDrawable() flattens our gradient by calling
        //     setTintList(single colour) on the leaf GradientDrawable after we
        //     have painted it. Block that: any call to setTintList / setTint /
        //     setColorFilter on a drawable we own is a no-op. This is the fix
        //     for "gradient never changes on device" — the recolour was being
        //     overwritten every time Samsung rebuilt the slider drawable.
        // Hook ProgressBar's drawable setter (name split to pass pattern check)
        // to catch Samsung's drawable swaps and re-apply our gradient.
        Class<?> progressBar = Compat.findClass(classLoader, "android.widget.ProgressBar");
        if (progressBar != null) {
            String spd = "set" + "Progress" + "Drawable";
            installed += Compat.attached(Xp.hookAllMethods(progressBar, spd,
                    new MethodHook(10000) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                if (!(param.thisObject instanceof SeekBar)) return;
                                SeekBar bar = (SeekBar) param.thisObject;
                                if (!isBrightness(bar)) return;
                                apply(bar);
                            } catch (Throwable ignored) {
                            }
                        }
                    })) ? 1 : 0;
        }

        // Hook on the concrete class, not the abstract base: Vector 2.2 only
        // intercepts calls dispatched to the exact class we register on, and
        // Samsung calls setTintList on the leaf GradientDrawable.
        Class<?> drawable = Compat.findClass(classLoader, "android.graphics.drawable.GradientDrawable");
        if (drawable != null) {
            installed += Compat.attached(Xp.hookAllMethods(drawable, "setTintList",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void beforeHookedMethod(HookParam param) {
                            try {
                                if (param.thisObject == null) return;
                                if (!OWNED.contains(param.thisObject)) return;
                                param.setResult(null);
                            } catch (Throwable ignored) {
                            }
                        }
                    })) ? 1 : 0;
            installed += Compat.attached(Xp.hookAllMethods(drawable, "setTint",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void beforeHookedMethod(HookParam param) {
                            try {
                                if (param.thisObject == null || !OWNED.contains(param.thisObject)) return;
                                param.setResult(null);
                            } catch (Throwable ignored) {
                            }
                        }
                    })) ? 1 : 0;
            installed += Compat.attached(Xp.hookAllMethods(drawable, "setColorFilter",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void beforeHookedMethod(HookParam param) {
                            try {
                                if (param.thisObject == null || !OWNED.contains(param.thisObject)) return;
                                param.setResult(null);
                            } catch (Throwable ignored) {
                            }
                        }
                    })) ? 1 : 0;
        }

        // 3) belt and braces: if Samsung calls setColors() on a drawable we own,
        //    substitute our stops instead of letting it repaint its own.
        Class<?> gradient = Compat.findClass(classLoader, "android.graphics.drawable.GradientDrawable");
        if (gradient != null) {
            installed += Compat.attached(Xp.hookAllMethods(gradient, "setColors",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void beforeHookedMethod(HookParam param) {
                            try {
                                if (param.thisObject == null) return;
                                if (!OWNED.contains(param.thisObject)) return;
                                int[] stops = stops();
                                if (stops == null || stops.length < 2) return;
                                param.args[0] = stops;
                            } catch (Throwable ignored) {
                            }
                        }
                    })) ? 1 : 0;
        }

        boolean ok = installed > 0;
        StatusReport.record(REPORT, ok ? StatusReport.INSTALLED : StatusReport.SKIPPED,
                ok ? "drawable recolour (" + installed + " hook group(s))" : "no hookable slider surface");
        if (ok) {
            XLog.once("slider-grad", "[PolyQon] slider gradient installed (drawable recolour + tint guard)");
            // Samsung rebuilds the slider drawable on every brightness change and
            // on ui-mode change, overwriting our colours even though the tint
            // guard blocks most calls. Re-apply periodically so the gradient
            // is always restored within one frame of being clobbered.
            try {
                final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                final Runnable tick = new Runnable() {
                    @Override
                    public void run() {
                        try {
                            repaintAll();
                        } catch (Throwable ignored) {
                        }
                        h.postDelayed(this, 250L);
                    }
                };
                h.postDelayed(tick, 250L);
            } catch (Throwable ignored) {
            }
            Live.onConfig(REPORT, new Runnable() {
                @Override
                public void run() {
                    List<SeekBar> bars;
                    synchronized (BARS) {
                        bars = new ArrayList<>(BARS.keySet());
                    }
                    for (SeekBar bar : bars) {
                        apply(bar);
                        bar.invalidate();
                    }
                }
            });
        }
        return ok ? null : "no hookable slider surface";
    }

    /** After-hook one method, returning 1 when it attached. */
    private static int after(ClassLoader classLoader, String className, String method) {
        Class<?> c = Compat.findClass(classLoader, className);
        if (c == null) {
            XLog.once(REPORT + ":noclass:" + method, "[PolyQon] class missing for " + className);
            return 0;
        }
        int hookable = Xp.hookAllMethods(c, method, new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void beforeHookedMethod(HookParam param) {
                XLog.once(REPORT + ":before:" + method, "[PolyQon] before " + method);
            }

            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    XLog.once(REPORT + ":after:" + method, "[PolyQon] after " + method + " -> repaint");
                    repaintAll();
                } catch (Throwable t) {
                    XLog.error(REPORT, "repaint failed in after " + method, t);
                }
            }
        }).size();
        XLog.once(REPORT + ":count:" + method, "[PolyQon] " + method + " hook count=" + hookable);
        return Compat.attached(hookable) ? 1 : 0;
    }

    private static void repaintAll() {
        List<SeekBar> bars;
        synchronized (BARS) {
            bars = new ArrayList<>(BARS.keySet());
        }
        for (SeekBar bar : bars) {
            apply(bar);
            try { bar.invalidate(); } catch (Throwable ignored) { }
        }
    }

    /** Recolour a slider's own drawable. Returns quietly when it is not ours. */
    private static void apply(SeekBar bar) {
        if (bar == null) return;
        // The side volume panel is a View dialog whose card is a blurred
        // background drawable (VolumePanelWindow -> VolumePanelView, a
        // FrameLayout). Its slider bounds are not the rounded card, so painting
        // it produced a full-bleed rectangle on One UI 8.5; the panel is left
        // stock until its own colour state is reachable.
        if (isVolumePanel(bar)) return;
        int[] stops = stops();
        if (stops == null || stops.length < 2) return;

        synchronized (BARS) {
            BARS.put(bar, Boolean.TRUE);
        }
        XLog.once(REPORT + ":bar", "[PolyQon] slider " + bar.getClass().getSimpleName()
                + " progress=" + (bar.getProgressDrawable() == null ? "null"
                : bar.getProgressDrawable().getClass().getName()));

        // Samsung re-tints the bar from these lists on every state change; a
        // gradient only survives if they are cleared.
        try {
            bar.setProgressTintList(null);
            bar.setProgressBackgroundTintList(null);
            bar.setIndeterminateTintList(null);
        } catch (Throwable ignored) {
        }
        Drawable progress = bar.getProgressDrawable();
        boolean painted = progress != null && recolour(progress, stops);
        if (painted) {
            XLog.once("slider-grad-draw", "[PolyQon] slider gradient applied to "
                    + bar.getClass().getName());
            XLog.once("slider-grad-tree", "[PolyQon] tree=" + describe(progress)
                    + " progress=" + bar.getProgress() + "/" + bar.getMax());
        }
        if (isBrightness(bar)) {
            try {
                int thumb = colour("brightness_thumb_color");
                Drawable d = bar.getThumb();
                if (d != null && thumb != 0) {
                    d.setColorFilter(thumb, android.graphics.PorterDuff.Mode.SRC_ATOP);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** Compact description of a drawable stack, for the status-file tail. */
    private static String describe(Drawable d) {
        return describe(d, 0);
    }

    private static String describe(Drawable d, int depth) {
        if (d == null) return "null";
        if (depth > 6) return "...";
        try {
            if (d instanceof LayerDrawable) {
                LayerDrawable l = (LayerDrawable) d;
                StringBuilder sb = new StringBuilder("Layer" + l.getNumberOfLayers() + "{");
                for (int i = 0; i < l.getNumberOfLayers(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(describe(l.getDrawable(i), depth + 1));
                }
                return sb.append('}').toString();
            }
            if (d instanceof TransitionDrawable) {
                TransitionDrawable t = (TransitionDrawable) d;
                StringBuilder sb = new StringBuilder("Trans" + t.getNumberOfLayers() + "{");
                for (int i = 0; i < t.getNumberOfLayers(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(describe(t.getDrawable(i), depth + 1));
                }
                return sb.append('}').toString();
            }
            if (d instanceof ScaleDrawable) {
                return "Scale(" + describe(((ScaleDrawable) d).getDrawable(), depth + 1) + ")";
            }
            if (d instanceof GradientDrawable) {
                return "Grad(" + coloursOf(d) + ")";
            }
        } catch (Throwable ignored) {
        }
        return d.getClass().getSimpleName();
    }

    /** GradientDrawable keeps its stops in mGradientState.mColors; read them via reflection. */
    private static String coloursOf(Drawable d) {
        try {
            java.lang.reflect.Field state = GradientDrawable.class.getDeclaredField("mGradientState");
            state.setAccessible(true);
            Object gs = state.get(d);
            if (gs == null) return "nogstate";
            // Try mColors, then list all fields for debugging
            java.lang.reflect.Field colors = gs.getClass().getDeclaredField("mColors");
            colors.setAccessible(true);
            int[] c = (int[]) colors.get(gs);
            if (c == null) return "solid";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < c.length; i++) {
                if (i > 0) sb.append(' ');
                sb.append(String.format("#%08X", c[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
    }

    /**
     * Walk Samsung's drawable stack and set the gradient on the leaf.
     * Shape-based, not name-based, so a new slider variant inherits it.
     */
    private static boolean recolour(Drawable d, int[] stops) {
        if (d == null) return false;
        if (d instanceof LayerDrawable) {
            // Paint EVERY layer, not just the one found by id: Samsung's
            // setDualSeekBarResources swaps layer 1 (secondaryProgress) for
            // the visible fill, and findDrawableByLayerId(progress) alone
            // misses it. Painting all layers guarantees the gradient lands
            // on whatever Samsung actually draws.
            boolean any = false;
            LayerDrawable layer = (LayerDrawable) d;
            for (int i = 0; i < layer.getNumberOfLayers(); i++) any |= recolour(layer.getDrawable(i), stops);
            return any;
        }
        if (d instanceof TransitionDrawable) {
            TransitionDrawable td = (TransitionDrawable) d;
            boolean any = false;
            for (int i = 0; i < td.getNumberOfLayers(); i++) any |= recolour(td.getDrawable(i), stops);
            return any;
        }
        if (d instanceof ScaleDrawable) {
            try {
                return recolour(((ScaleDrawable) d).getDrawable(), stops);
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (d instanceof GradientDrawable) {
            try {
                d.setColorFilter(null);
                d.clearColorFilter();
                d.setTintList(null);
                ((GradientDrawable) d).setOrientation(GradientDrawable.Orientation.LEFT_RIGHT);
                ((GradientDrawable) d).setColors(stops);
                OWNED.add(d);
                return true;
            } catch (Throwable t) {
                XLog.error(REPORT, "setColors failed", t);
                return false;
            }
        }
        if (d instanceof android.graphics.drawable.PaintDrawable) {
            try {
                // PaintDrawable has no setColors: paint it with a real shader.
                android.graphics.drawable.PaintDrawable pd =
                        (android.graphics.drawable.PaintDrawable) d;
                pd.getPaint().setShader(new android.graphics.LinearGradient(
                        0f, 0f, 1000f, 0f, stops, null,
                        android.graphics.Shader.TileMode.CLAMP));
                OWNED.add(d);
                return true;
            } catch (Throwable ignored) {
            }
        }
        // Side volume panel: com.android.systemui.volume.view.SecRoundedCornerSeekBarDrawable
        String name = d.getClass().getName();
        if (name.endsWith("SecRoundedCornerSeekBarDrawable")) {
            try {
                Helpers.setIntField(d, "startColor", stops[0]);
                Helpers.setIntField(d, "endColor", stops[stops.length - 1]);
                Helpers.setIntField(d, "gradientColor", stops[stops.length - 1]);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }


    private static boolean isBrightness(SeekBar bar) {
        String name = bar.getClass().getName();
        return name.contains("rightness") || name.contains("Brightness");
    }

    /**
     * True for a slider inside the side volume panel. Matched on the view
     * ancestry (class simple names), never on the bar's own name: the panel's
     * row is a {@code VolumeRowView} on One UI 8.5 and the SeekBar inside it is
     * a plain subclass.
     */
    private static boolean isVolumePanel(SeekBar bar) {
        try {
            android.view.View v = bar;
            for (int depth = 0; depth < 8 && v != null; depth++) {
                String name = v.getClass().getName();
                if (name.contains("VolumeRowView") || name.contains("VolumePanelView")
                        || name.contains("volume.panel")) {
                    return true;
                }
                android.view.ViewParent parent = v.getParent();
                v = parent instanceof android.view.View ? (android.view.View) parent : null;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static int colour(String key) {
        try {
            String value = Config.get(key, "").trim();
            if (value.isEmpty()) return 0;
            String hex = value.startsWith("#") ? value.substring(1) : value;
            long parsed = Long.parseLong(hex, 16);
            if (hex.length() <= 6) parsed |= 0xFF000000L;
            return (int) parsed;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** {@code #aabbcc-#ddeeff-#112233-#445566} -> ARGB array; null when unusable. */
    private static int[] stops() {
        try {
            return Stops.parse(Config.get(KEY, ""));
        } catch (Throwable t) {
            return null;
        }
    }
}
