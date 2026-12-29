// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.res.ColorStateList;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.widget.ProgressBar;

import java.util.Map;
import java.util.WeakHashMap;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Brightness slider colours — QuickStar's slider section.
 *
 * <p>The quick-panel brightness control is a {@code ToggleSeekBar} (a
 * {@code SeekBar}); the progress fill, the track behind it and the thumb are
 * three separate tint lists that Samsung re-applies whenever it refreshes the
 * slider. The tints are set after inflation and again on every settings change
 * ({@link Live}), which is what makes them stick.
 *
 * <p>Keys (all optional, empty = Samsung's colour): {@code brightness_color}
 * (fill), {@code brightness_track_color}, {@code brightness_thumb_color}.
 */
final class BrightnessSlider {

    private static final String TAG = "brightness_slider";
    private static final String CLS_TOGGLE = "com.android.systemui.settings.brightness.ToggleSeekBar";
    private static final String CLS_SLIDER = "com.android.systemui.settings.brightness.SecBrightnessSliderView";

    private static final Map<ProgressBar, Boolean> SLIDERS = new WeakHashMap<>();

    static String hook(ClassLoader classLoader) {
        final Class<?> toggle = Compat.findClass(classLoader, CLS_TOGGLE);
        if (toggle == null) return Compat.missingClasses(CLS_TOGGLE);

        MethodHook apply = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (param.thisObject instanceof ProgressBar) {
                        restyle((ProgressBar) param.thisObject);
                    }
                } catch (Throwable t) {
                    XLog.error(TAG, "slider restyle err", t);
                }
            }
        };

        boolean attached = Compat.attached(Xp.hookAllMethods(toggle,
                "onFinishInflate", apply));
        Class<?> progressBarForDraw = Compat.findClass(classLoader, "android.widget.ProgressBar");

        // Samsung re-applies its own tint lists whenever brightness or theme
        // state changes, so setting them once is not enough. Substitute the
        // colour at the setters themselves: whatever Samsung writes, the bar
        // ends up with the configured colour.
        Class<?> progressBar = Compat.findClass(classLoader, "android.widget.ProgressBar");
        Class<?> absSeekBar = Compat.findClass(classLoader, "android.widget.AbsSeekBar");

        if (progressBar != null) {
            attached |= Compat.attached(Xp.hookAllMethods(progressBar,
                    "setProgressTintList", new TintHook("brightness_color")));
            attached |= Compat.attached(Xp.hookAllMethods(progressBar,
                    "setProgressBackgroundTintList", new TintHook("brightness_track_color")));
        }
        if (absSeekBar != null) {
            attached |= Compat.attached(Xp.hookAllMethods(absSeekBar,
                    "setThumbTintList", new TintHook("brightness_thumb_color")));
        }

        // SecBrightnessSliderView.updateSliderResources() re-themes the slider;
        // re-apply afterwards so the refresh cannot undo our colours.
        Class<?> slider = Compat.findClass(classLoader, CLS_SLIDER);
        if (slider != null) {
            attached |= Compat.attached(Xp.hookAllMethods(slider,
                    "updateSliderResources", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                Object bar = Helpers.callMethod(param.thisObject, "getSlider");
                                if (bar instanceof ProgressBar) restyle((ProgressBar) bar);
                            } catch (Throwable ignored) {
                            }
                        }
                    }));
        }

        // Last line of defence: tint the drawable layers on the way into every
        // draw. Samsung sets its own tints at unpredictable times, so a colour
        // applied once can vanish; applying it here each frame cannot.
        if (progressBarForDraw != null) {
            attached |= Compat.attached(Xp.hookAllMethods(progressBarForDraw, "onDraw",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void beforeHookedMethod(HookParam param) {
                            try {
                                if (!(param.thisObject instanceof android.widget.SeekBar)) return;
                                enforce((android.widget.SeekBar) param.thisObject);
                            } catch (Throwable ignored) {
                            }
                        }
                    }));
        }

        if (!attached) return "ToggleSeekBar has no onFinishInflate";

        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                java.util.List<ProgressBar> bars;
                synchronized (SLIDERS) {
                    bars = new java.util.ArrayList<>(SLIDERS.keySet());
                }
                for (ProgressBar bar : bars) {
                    if (bar != null) restyle(bar);
                }
            }
        });

        XLog.once(TAG, "[PolyQon] brightness slider colours installed (live)");
        return null;
    }

    /** Replaces a tint list with the configured colour, for SeekBars only. */
    private static final class TintHook extends MethodHook {
        private final String key;

        TintHook(String key) {
            this.key = key;
        }

        @Override
        protected void beforeHookedMethod(HookParam param) {
            try {
                // Only sliders: every ProgressBar in SystemUI passes through here.
                if (!(param.thisObject instanceof android.widget.SeekBar)) return;
                int colour = colour(key);
                if (colour == 0) return;                       // feature off
                if (param.args.length >= 1) {
                    param.args[0] = ColorStateList.valueOf(colour);
                }
                XLog.once(TAG + ":set:" + key, "[PolyQon] " + key + " enforced at the setter");
            } catch (Throwable t) {
                XLog.error(TAG, "tint setter hook err", t);
            }
        }
    }

    /** Tints the stock drawable layers in place, right before Samsung draws them. */
    private static void enforce(android.widget.SeekBar bar) {
        int fill = colour("brightness_color");
        int track = colour("brightness_track_color");
        int thumb = colour("brightness_thumb_color");
        if (fill != 0 || track != 0) {
            Drawable progress = bar.getProgressDrawable();
            if (progress instanceof LayerDrawable) {
                LayerDrawable layers = (LayerDrawable) progress;
                for (int i = 0; i < layers.getNumberOfLayers(); i++) {
                    Drawable layer = layers.getDrawable(i);
                    if (layer == null) continue;
                    int colour = i == 0 ? track : fill;
                    if (colour != 0) layer.setColorFilter(colour, PorterDuff.Mode.SRC_ATOP);
                }
            } else if (progress != null && fill != 0) {
                progress.setColorFilter(fill, PorterDuff.Mode.SRC_ATOP);
            }
        }
        // The thumb is deliberately not tinted here: SliderGradient owns it and
        // applies SRC_ATOP before Samsung draws, which keeps its shape.
    }

    private static void restyle(ProgressBar bar) {
        if (bar == null) return;
        synchronized (SLIDERS) {
            SLIDERS.put(bar, Boolean.TRUE);
        }
        int fill = colour("brightness_color");
        if (fill != 0) {
            bar.setProgressTintList(ColorStateList.valueOf(fill));
            XLog.once(TAG + ":fill", "[PolyQon] brightness fill "
                    + String.format("#%08X", fill));
        }
        int track = colour("brightness_track_color");
        if (track != 0) bar.setProgressBackgroundTintList(ColorStateList.valueOf(track));
        int thumb = colour("brightness_thumb_color");
        if (thumb != 0 && bar instanceof android.widget.AbsSeekBar) {
            // setThumbTintList lives on AbsSeekBar, not on ProgressBar.
            ((android.widget.AbsSeekBar) bar).setThumbTintList(ColorStateList.valueOf(thumb));
        }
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

    private BrightnessSlider() {
    }
}
