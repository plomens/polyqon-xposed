// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.res.Resources;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.view.View;

import java.util.Map;
import java.util.WeakHashMap;

import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Notification card appearance — the QuickStar / LockStar half of the palette.
 *
 * <p>Samsung draws every notification card through
 * {@code NotificationBackgroundView}: it owns the tint and the corner radii, and
 * re-applies both whenever the row rebinds (new notification, expansion, theme
 * change). Replacing the notification background resources does not survive
 * that, so the values are substituted at the view's own setters:
 * {@code setTint(int)} and {@code setRadius(float, float)}.
 *
 * <p>Keys (all optional, empty/0 = leave Samsung's value):
 * {@code notification_color} ({@code #RRGGBB}, also accepted as
 * {@code notif_color}), {@code notif_corner} (dp, 0-40).
 *
 * <p>Live: both values are read at call time, and every card seen so far is
 * re-tinted when the configuration changes ({@link Live}) — no SystemUI restart.
 */
final class NotificationAppearance {

    private static final String TAG = "notif_card";
    private static final String CLS_BG =
            "com.android.systemui.statusbar.notification.row.NotificationBackgroundView";

    /** Cards seen so far, so a settings change can repaint them. */
    private static final Map<View, Boolean> CARDS = new WeakHashMap<>();
    /** Drawable tinted for the duration of one onDraw (before -> after). */
    private static final ThreadLocal<Drawable> TINTED = new ThreadLocal<>();

    static String hook(ClassLoader classLoader) {
        final Class<?> background = Compat.findClass(classLoader, CLS_BG);
        if (background == null) return Compat.missingClasses(CLS_BG);

        boolean attached = Compat.attached(Xp.hookAllMethods(background, "setTint",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            remember(param.thisObject);
                            View card = (View) param.thisObject;
                            if (DrawableGradient.configured("notif_gradient_stops")) {
                                // Mutate the drawable Samsung already owns (inside its
                                // RippleDrawable): radius, ripple and swipe clipping stay intact.
                                boolean any = false;
                                if (card.getBackground() != null) {
                                    any = DrawableGradient.inject(card.getBackground(),
                                            "notif_gradient_stops",
                                            android.graphics.drawable.GradientDrawable.Orientation.TL_BR);
                                }
                                java.lang.reflect.Field bgField = Compat.fieldOrNull(
                                        card.getClass(), "mBackground");
                                if (bgField != null) {
                                    Object raw = bgField.get(card);
                                    if (raw instanceof Drawable) {
                                        any |= DrawableGradient.inject((Drawable) raw,
                                                "notif_gradient_stops",
                                                android.graphics.drawable.GradientDrawable.Orientation.TL_BR);
                                    }
                                }
                                if (any) {
                                    card.invalidate();
                                    param.setResult(null);
                                    return;
                                }
                            }
                            if (param.args.length < 1) return;
                            int colour = liveColour();
                            if (colour == 0) return;          // feature off
                            param.args[0] = colour;
                            XLog.once(TAG + ":tint", "[PolyQon] notification card tinted "
                                    + String.format("#%08X", colour));
                        } catch (Throwable t) {
                            XLog.error(TAG, "card tint err", t);
                        }
                    }
                }));

        attached |= Compat.attached(Xp.hookAllMethods(background, "setRadius",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            remember(param.thisObject);
                            float corner = liveCornerPx(param.thisObject);
                            if (corner <= 0f) return;         // feature off
                            for (int i = 0; i < param.args.length; i++) {
                                param.args[i] = corner;
                            }
                        } catch (Throwable t) {
                            XLog.error(TAG, "card radius err", t);
                        }
                    }
                }));

        // One UI 7 has neither setter. It does draw its card through a public
        // mBackground drawable in onDraw, so tint there with SRC_ATOP and clear it
        // again after the draw: the shape stays Samsung's, only the colour changes.
        //
        // OFF BY DEFAULT on One UI 7: the first build that shipped this
        // crashed a One UI 7 handset. Until it is reproduced and fixed on hardware,
        // only run it when notif_card_7_draw=true is set explicitly — the app then
        // greys the control instead of offering a button that can take the phone down.
        if (attached) {
            Live.onConfig("notif_card_live", new Runnable() {
                @Override
                public void run() {
                    java.util.List<View> views;
                    synchronized (CARDS) {
                        views = new java.util.ArrayList<>(CARDS.keySet());
                    }
                    for (View view : views) {
                        if (view == null) continue;
                        try {
                            if (!DrawableGradient.inject(view.getBackground(),
                                    "notif_gradient_stops",
                                    android.graphics.drawable.GradientDrawable.Orientation.TL_BR)) {
                                int colour = liveColour();
                                if (colour != 0 && view.getBackground() != null) {
                                    view.getBackground().setTint(colour);
                                }
                            }
                            view.invalidate();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        }

        final java.lang.reflect.Field field = Compat.fieldOrNull(background, "mBackground");
        boolean painted = Config.getBoolean("notif_card_7_draw", false) && field != null && Compat.attached(Xp.hookAllMethods(background, "onDraw",
                new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void beforeHookedMethod(HookParam param) {
                        try {
                            remember(param.thisObject);
                            int colour = liveColour();
                            if (colour == 0) return;
                            Object raw = field.get(param.thisObject);
                            if (!(raw instanceof Drawable)) return;
                            ((Drawable) raw).setColorFilter(colour, PorterDuff.Mode.SRC_ATOP);
                            TINTED.set((Drawable) raw);
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        Drawable raw = TINTED.get();
                        if (raw == null) return;
                        try {
                            raw.clearColorFilter();
                            TINTED.remove();
                        } catch (Throwable ignored) {
                        }
                    }
                }));

        // One UI 7 alternative that does not touch onDraw: swap the card's own
        // background drawable for a GradientDrawable we control, and put the
        // original back when the feature is turned off. No draw hooks, nothing
        // painted under Samsung's own code.
        boolean drawableFallback = false;
        if (!attached && !painted) {
            final java.util.Map<View, Drawable> ORIGINAL = new java.util.WeakHashMap<>();
            // Constructors are always declared on the class itself — hooking
            // onAttachedToWindow here was a no-op on One UI 7 because the
            // subclass does not override it.
            boolean hooked = Compat.attached(Xp.hookAllConstructors(background,
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                if (!(param.thisObject instanceof View)) return;
                                View v = (View) param.thisObject;
                                if (!ORIGINAL.containsKey(v)) ORIGINAL.put(v, v.getBackground());
                                restyleCard(v, ORIGINAL.get(v));
                            } catch (Throwable ignored) {
                            }
                        }
                    }));
            if (hooked) {
                Live.onConfig(TAG, new Runnable() {
                    @Override
                    public void run() {
                        java.util.List<View> cards;
                        synchronized (CARDS) {
                            cards = new java.util.ArrayList<>(CARDS.keySet());
                        }
                        for (View v : cards) {
                            try { restyleCard(v, ORIGINAL.get(v)); } catch (Throwable ignored) {}
                        }
                    }
                });
                drawableFallback = true;
            }
        }
        if (!attached && !painted && !drawableFallback) {
            return "no tint/radius setter on this UI version";
        }

        final boolean hasSetTint = Compat.declares(background, "setTint");
        final boolean hasSetRadius = Compat.declares(background, "setRadius");
        Live.onConfig(TAG, new Runnable() {
            @Override
            public void run() {
                java.util.List<View> cards;
                synchronized (CARDS) {
                    cards = new java.util.ArrayList<>(CARDS.keySet());
                }
                for (View card : cards) {
                    try {
                        if (card == null) continue;
                        int colour = liveColour();
                        if (colour != 0 && hasSetTint) Helpers.callMethod(card, "setTint", colour);
                        float corner = liveCornerPx(card);
                        if (corner > 0f && hasSetRadius) Helpers.callMethod(card, "setRadius", corner, corner);
                        card.invalidate();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });

        XLog.once(TAG, "[PolyQon] notification appearance installed (live)");
        return null;
    }

    private static void remember(Object card) {
        if (!(card instanceof View)) return;
        synchronized (CARDS) {
            CARDS.put((View) card, Boolean.TRUE);
        }
    }

    /** Configured card colour, or 0 when unset. */
    private static int liveColour() {
        try {
            // The app has always written notification_color; notif_color is
            // accepted as an alias so either name works.
            String value = Config.get("notification_color", "").trim();
            if (value.isEmpty()) value = Config.get("notif_color", "").trim();
            if (value.isEmpty()) return 0;
            String hex = value.startsWith("#") ? value.substring(1) : value;
            long parsed = Long.parseLong(hex, 16);
            if (hex.length() <= 6) parsed |= 0xFF000000L;
            return (int) parsed;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Configured corner radius in pixels, or 0 when unset. */
    private static float liveCornerPx(Object view) {
        try {
            int dp = Config.getInt("notif_corner", 0);
            if (dp <= 0 || dp > 40) return 0f;
            float density = 1f;
            if (view instanceof View) {
                Resources resources = ((View) view).getResources();
                if (resources != null) density = resources.getDisplayMetrics().density;
            }
            return dp * density;
        } catch (Throwable t) {
            return 0f;
        }
    }

    /** Replaces the card background with our own rounded drawable (safe path). */
    private static void restyleCard(View card, Drawable original) {
        int colour = liveColour();
        float corner = liveCornerPx(card);
        try {
            if (colour == 0 && corner <= 0f) {
                if (original != null) card.setBackground(original);
                return;
            }
            android.graphics.drawable.GradientDrawable gd =
                    new android.graphics.drawable.GradientDrawable();
            gd.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            if (corner > 0f) gd.setCornerRadius(corner);
            if (colour != 0) gd.setColor(colour);
            else if (original instanceof android.graphics.drawable.GradientDrawable
                    && ((android.graphics.drawable.GradientDrawable) original).getColor() != null) {
                gd.setColor(((android.graphics.drawable.GradientDrawable) original).getColor());
            }
            card.setBackground(gd);
        } catch (Throwable ignored) {
        }
    }

    private NotificationAppearance() {
    }
}
