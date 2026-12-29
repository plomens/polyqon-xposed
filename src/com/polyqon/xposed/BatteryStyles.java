// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.view.View;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;

/**
 * Custom battery drawable (circle / portrait / landscape / capsule / dot).
 *
 * <p>The drawable is stored in an Xposed additional instance field, so no
 * SystemUI field is required for it to survive. Only {@code mSamsungDrawable}
 * is written, and a missing field is tolerated.
 */
public final class BatteryStyles {

    private static final String KEY_DRAWABLE = "polyqon_battery_drawable";
    private static final String CLS_BATTERY = "com.android.systemui.battery.BatteryMeterView";
    private static final String CLS_SAMSUNG_DRAWABLE =
            "com.android.systemui.battery.SamsungBatteryMeterDrawable";

    public static String hook(ClassLoader classLoader) {
        final String style = Config.get("battery_style", "").trim().toLowerCase();
        if (style.isEmpty() || "default".equals(style) || "hidden".equals(style)) {
            return "disabled (battery_style=default)";
        }

        /*
         * One UI 7 draws the icon from SamsungBatteryMeterDrawable.draw().
         * Replacing BatteryMeterView.mSamsungDrawable was never visible: the
         * ImageView keeps a reference to the original drawable. Draw the
         * chosen style in place of Samsung's draw() instead. This also keeps
         * every layout/percent method working because the field itself is
         * left untouched.
         */
        Class<?> samsung = Compat.findClass(classLoader, CLS_SAMSUNG_DRAWABLE);
        if (samsung != null) {
            boolean attached = Compat.attached(Xp.hookAllMethods(samsung, "draw",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void beforeHookedMethod(HookParam param) {
                            try {
                                drawStyle(param, style);
                            } catch (Throwable t) {
                                XLog.error("battery-style-draw", "battery style draw err", t);
                            }
                        }
                    }));
            if (!attached) return "class found but no hookable members";
            XLog.once("battery-style", "[PolyQon] battery style hook installed (" + style + ")");
            return null;
        }

        // Legacy path for builds without SamsungBatteryMeterDrawable.
        Class<?> battery = Compat.findClass(classLoader, CLS_BATTERY);
        if (battery == null) return Compat.missingClasses(CLS_SAMSUNG_DRAWABLE, CLS_BATTERY);

        boolean attached = Compat.attached(Xp.hookAllConstructors(battery, new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    applyStyle(param.thisObject, style);
                } catch (Throwable t) {
                    XLog.error("battery-style", "battery style apply err", t);
                }
            }
        }));

        // BatteryMeterView (One UI 8.5) declares no onBatteryLevelChanged(); the
        // level callback lives on SamsungBatteryMeterDrawable, which the primary
        // path above already hooks. Hooking the missing method here returned an
        // empty set, so it is installed only on legacy builds that declare it.
        if (Compat.declares(battery, "onBatteryLevelChanged")) {
            attached |= Compat.attached(Xp.hookAllMethods(battery, "onBatteryLevelChanged", new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                @Override
                protected void afterHookedMethod(HookParam param) {
                    try {
                        syncLevel(param.thisObject);
                    } catch (Throwable t) {
                        XLog.error("battery-style-sync", "battery style sync err", t);
                    }
                }
            }));
        } else {
            XLog.once("battery-style-legacy",
                    "[PolyQon] battery style: no onBatteryLevelChanged on BatteryMeterView — constructor apply only");
        }

        if (!attached) return "class found but no hookable members";

        XLog.once("battery-style", "[PolyQon] battery style hook installed (" + style + ")");
        return null;
    }

    private static void drawStyle(HookParam param, String style) {
        if (param.args.length == 0 || !(param.args[0] instanceof Canvas)) return;
        Object target = param.thisObject;
        if (!(target instanceof Drawable)) return;
        try {
            Object context = Helpers.getObjectField(target, "context");
            if (context instanceof Context && !Config.targetMatches((Context) context)) return;
        } catch (Throwable ignored) {
        }

        Rect bounds = ((Drawable) target).getBounds();
        if (bounds == null || bounds.isEmpty()) return;

        BatteryDrawable custom = (BatteryDrawable) Helpers.getAdditionalInstanceField(target, KEY_DRAWABLE);
        if (custom == null) {
            custom = createStyle(style);
            Helpers.setAdditionalInstanceField(target, KEY_DRAWABLE, custom);
        }

        int level = 100;
        boolean charging = false;
        try {
            Object state = Helpers.getObjectField(target, "batteryState");
            level = Helpers.getIntField(state, "level");
            Object chargingValue = Helpers.getObjectField(state, "charging");
            charging = chargingValue instanceof Boolean && (Boolean) chargingValue;
        } catch (Throwable ignored) {
        }

        // Assign fields directly: the public setters call invalidateSelf(),
        // which would schedule another draw from inside draw().
        custom.level = Math.max(0, Math.min(100, level));
        custom.charging = charging;
        custom.updateColor();
        if (!bounds.equals(custom.getBounds())) custom.setBounds(bounds);
        custom.draw((Canvas) param.args[0]);
        param.setResult(null);
    }

    private static void applyStyle(Object target, String style) {
        if (!(target instanceof View)) return;
        try {
            BatteryDrawable drawable = (BatteryDrawable) Helpers.getAdditionalInstanceField(target, KEY_DRAWABLE);
            if (drawable == null) {
                drawable = createStyle(style);
                Helpers.setAdditionalInstanceField(target, KEY_DRAWABLE, drawable);
            }
            try {
                Object icon = Helpers.getObjectField(target, "mBatteryIconView");
                if (icon instanceof android.widget.ImageView) {
                    ((android.widget.ImageView) icon).setImageDrawable(drawable);
                }
            } catch (Throwable ignored) {
            }
            ((View) target).invalidate();
        } catch (Throwable t) {
            XLog.error("battery-style-apply", "battery style apply err", t);
        }
    }

    private static void syncLevel(Object target) {
        if (!(target instanceof View)) return;
        try {
            BatteryDrawable drawable = (BatteryDrawable) Helpers.getAdditionalInstanceField(target, KEY_DRAWABLE);
            if (drawable == null) return;

            try {
                drawable.setBatteryLevel(Helpers.getIntField(target, "mLevel"));
            } catch (Throwable ignored) {
                try {
                    Object level = Helpers.getObjectField(target, "mLevel");
                    if (level instanceof Integer) drawable.setBatteryLevel((Integer) level);
                } catch (Throwable ignored2) {
                }
            }

            try {
                Object charging = Helpers.callMethod(target, "isCharging", new Object[0]);
                if (charging instanceof Boolean) drawable.setCharging((Boolean) charging);
            } catch (Throwable ignored) {
            }
            ((View) target).invalidate();
        } catch (Throwable t) {
            XLog.error("battery-style-sync2", "battery style sync err", t);
        }
    }

    private static BatteryDrawable createStyle(String style) {
        int color = parseColor(Config.get("battery_color", "#4ade80"));
        boolean showPercent = Config.getBoolean("battery_show_percent", false);

        if ("portrait".equals(style)) return new PortraitBattery(color, showPercent);
        if ("landscape".equals(style)) return new LandscapeBattery(color, showPercent);
        if ("capsule".equals(style)) return new CapsuleBattery(color, showPercent);
        if ("dot".equals(style)) return new DotBattery(color, showPercent);
        return new CircleBattery(color, showPercent);
    }

    private static int parseColor(String value) {
        try {
            return (int) (Long.parseLong(value.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable t) {
            return -11870592;
        }
    }

    private BatteryStyles() {
    }

    abstract static class BatteryDrawable extends Drawable {
        boolean charging;
        int color;
        final int normalColor;
        boolean showPercent;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        int level = 100;
        final int lowColor = BatteryStyles.parseColor(Config.get("battery_low_color", "#ff453a"));
        final int chargingColor;
        final int lowThreshold = Config.getInt("battery_low_threshold", 20);

        BatteryDrawable(int normalColor, boolean showPercent) {
            this.normalColor = normalColor;
            this.color = normalColor;
            this.showPercent = showPercent;
            String configured = Config.get("battery_charging_color", "");
            this.chargingColor = configured.isEmpty()
                    ? normalColor : BatteryStyles.parseColor(configured);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }

        void updateColor() {
            if (this.charging) this.color = this.chargingColor;
            else if (this.level <= this.lowThreshold) this.color = this.lowColor;
            else this.color = this.normalColor;
        }

        void setBatteryLevel(int level) {
            this.level = Math.max(0, Math.min(100, level));
            updateColor();
            invalidateSelf();
        }

        void setCharging(boolean charging) {
            this.charging = charging;
            updateColor();
            invalidateSelf();
        }

        @Override
        public void setAlpha(int alpha) {
            this.paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter filter) {
            this.paint.setColorFilter(filter);
        }

        void drawPercent(Canvas canvas, Rect bounds) {
            // Read the key every draw: the toggle used to be captured when the
            // drawable was first created, so turning it on did nothing until a
            // SystemUI restart. A cached drawable must follow the setting.
            this.showPercent = Config.getBoolean("battery_show_percent", false);
            if (!this.showPercent) return;
            // The level is what the user wants to read. It used to be replaced by a
            // lightning glyph while charging, which is why the percentage "never
            // showed" on a phone that is plugged in most of the time.
            String text = String.valueOf(this.level);
            // Luminance of the fill decides the ink, so the number stays legible on
            // the bright custom colours the user picks (white was invisible on
            // light fills, and 0.42 of a 20 dp icon was too small to read).
            int r = (this.color >> 16) & 0xFF, g = (this.color >> 8) & 0xFF, b = this.color & 0xFF;
            double lum = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0;
            this.paint.setColor(lum > 0.6 ? 0xFF10131C : 0xFFFFFFFF);
            this.paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            this.paint.setTextAlign(Paint.Align.CENTER);
            this.paint.setTextSize(Math.max(9.0f, bounds.height() * 0.52f));
            Paint.FontMetrics metrics = this.paint.getFontMetrics();
            canvas.drawText(text, bounds.centerX(),
                    bounds.centerY() - ((metrics.ascent + metrics.descent) / 2.0f), this.paint);

            if (this.charging) {
                float bolt = Math.max(7.0f, bounds.height() * 0.34f);
                this.paint.setTextSize(bolt);
                this.paint.setTextAlign(Paint.Align.LEFT);
                this.paint.setColor(0xFFFFFFFF);
                canvas.drawText("\u26a1", bounds.left + bounds.width() * 0.10f,
                        bounds.top + bolt * 0.95f, this.paint);
            }
        }
    }

    static final class CircleBattery extends BatteryDrawable {
        CircleBattery(int color, boolean showPercent) {
            super(color, showPercent);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;
            float stroke = Math.max(1.0f, bounds.width() * 0.08f);
            float inset = (stroke / 2.0f) + 1.0f;
            RectF rect = new RectF(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset);
            this.paint.setStyle(Paint.Style.STROKE);
            this.paint.setStrokeWidth(stroke);
            this.paint.setColor(this.color);
            canvas.drawArc(rect, -90.0f, 360.0f, false, this.paint);
            this.paint.setStyle(Paint.Style.FILL);
            canvas.drawArc(rect, -90.0f, (this.level / 100.0f) * 360.0f, true, this.paint);
            drawPercent(canvas, bounds);
        }
    }

    static final class PortraitBattery extends BatteryDrawable {
        PortraitBattery(int color, boolean showPercent) {
            super(color, showPercent);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;
            float stroke = Math.max(1.0f, bounds.width() * 0.12f);
            float inset = stroke / 2.0f;
            RectF rect = new RectF(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset);
            this.paint.setStyle(Paint.Style.STROKE);
            this.paint.setStrokeWidth(stroke);
            this.paint.setColor(this.color);
            canvas.drawRoundRect(rect, bounds.width() * 0.2f, bounds.width() * 0.2f, this.paint);
            float top = (bounds.bottom - inset) - ((bounds.height() - (2.0f * inset)) * (this.level / 100.0f));
            this.paint.setStyle(Paint.Style.FILL);
            canvas.drawRect(bounds.left + stroke, top, bounds.right - stroke, bounds.bottom - inset, this.paint);
            drawPercent(canvas, bounds);
        }
    }

    static final class LandscapeBattery extends BatteryDrawable {
        LandscapeBattery(int color, boolean showPercent) {
            super(color, showPercent);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;
            float stroke = Math.max(1.0f, bounds.height() * 0.12f);
            float inset = stroke / 2.0f;
            RectF rect = new RectF(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset);
            this.paint.setStyle(Paint.Style.STROKE);
            this.paint.setStrokeWidth(stroke);
            this.paint.setColor(this.color);
            canvas.drawRoundRect(rect, bounds.height() * 0.2f, bounds.height() * 0.2f, this.paint);
            float right = bounds.left + stroke + ((bounds.width() - (2.0f * stroke)) * (this.level / 100.0f));
            this.paint.setStyle(Paint.Style.FILL);
            canvas.drawRect(bounds.left + stroke, bounds.top + stroke, right, bounds.bottom - stroke, this.paint);
            drawPercent(canvas, bounds);
        }
    }

    static final class CapsuleBattery extends BatteryDrawable {
        CapsuleBattery(int color, boolean showPercent) {
            super(color, showPercent);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;
            float inset = Math.max(1.0f, bounds.height() * 0.1f);
            RectF rect = new RectF(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset);
            float radius = rect.height() / 2.0f;
            this.paint.setStyle(Paint.Style.FILL);
            this.paint.setColor(0x33FFFFFF);
            canvas.drawRoundRect(rect, radius, radius, this.paint);
            this.paint.setColor(this.color);
            float right = rect.left + (rect.width() * (this.level / 100.0f));
            if (right > rect.left + (0.5f * radius)) {
                canvas.drawRoundRect(new RectF(rect.left, rect.top, right, rect.bottom), radius, radius, this.paint);
            }
            if (this.showPercent) {
                this.paint.setColor(0xFFFFFFFF);
                this.paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
                this.paint.setTextAlign(Paint.Align.CENTER);
                this.paint.setTextSize(rect.height() * (this.charging ? 0.44f : 0.6f));
                String label = (this.charging ? "\u26a1" : "") + this.level;
                Paint.FontMetrics metrics = this.paint.getFontMetrics();
                canvas.drawText(label, rect.centerX(),
                        rect.centerY() - ((metrics.ascent + metrics.descent) / 2.0f), this.paint);
            }
        }
    }

    static final class DotBattery extends BatteryDrawable {
        DotBattery(int color, boolean showPercent) {
            super(color, showPercent);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;
            float radius = Math.min(bounds.width(), bounds.height()) * 0.34f;
            this.paint.setStyle(Paint.Style.FILL);
            this.paint.setColor(this.color);
            this.paint.setAlpha(this.level < 20 ? 90 : 255);
            canvas.drawCircle(bounds.centerX(), bounds.centerY(), radius, this.paint);
        }
    }
}
