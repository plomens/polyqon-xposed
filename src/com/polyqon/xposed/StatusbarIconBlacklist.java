// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Status-bar icon blacklist.
 *
 * <p>Three routes, each optional: the {@code icon_blacklist} secure setting,
 * the SystemUI broadcast, and a constructor hook on the icon controller. Older
 * One UI builds only support one or two of them, which is why every step is
 * isolated and the status report says which route worked.
 */
public final class StatusbarIconBlacklist {

    private static final String ACTION_SET_ICON_BLACKLIST =
            "com.android.systemui.statusbar.phone.StatusBarIconController.SET_ICON_BLACKLIST";
    private static final String ICON_BLACKLIST = "icon_blacklist";
    private static final String TAG = "icon-bl";
    private static final String[] CONTROLLER_CLASSES = {
            "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl",
            "com.android.systemui.statusbar.phone.StatusBarIconControllerImpl",
            "com.android.systemui.statusbar.phone.SecStatusBarIconControllerImpl"
    };
    private static final String[][] KNOWN_ICONS = {
            {"volte", "volte"},
            {"nfc", "nfc"},
            {"alarm", "alarm_clock"},
            {"wificalling", "wifi_calling", "wificalling"},
            {"modes", "modes", "samsungmodes"},
            {"devicecare", "device_care", "devicecare"},
            {"bluetooth", "bluetooth"},
            {"rotate", "rotate"},
            {"location", "location"},
            {"dnd", "zen"}
    };

    private static final class Parsed {
        final Set<String> hide = new LinkedHashSet<>();
        final Set<String> show = new LinkedHashSet<>();
        int invalid;
        int unknown;
        boolean present;
    }

    public static String hook(ClassLoader classLoader, Context context) {
        try {
            Parsed parsed = parse();
            if (!parsed.present) {
                return "disabled (no icon_blacklist / icon_* keys)";
            }

            boolean settingsRoute = false;
            if (parsed.hide.isEmpty()) {
                XLog.once(TAG, "[PolyQon] icon-bl: invalid config (unknown=" + parsed.unknown
                        + ", invalid=" + parsed.invalid + ") — restoring default icon set");
                settingsRoute = restoreDefaults(context);
                boolean controller = hookController(classLoader, new ArrayList<String>(), new ArrayList<String>());
                return settingsRoute || controller ? null : "no settings context and no icon controller";
            }

            if (parsed.unknown > 0 || parsed.invalid > 0) {
                XLog.once(TAG, "[PolyQon] icon-bl: ignored " + parsed.unknown + " unknown / "
                        + parsed.invalid + " invalid entries — applying the valid ones");
            }

            settingsRoute = applyBlacklist(context, new ArrayList<>(parsed.hide), new ArrayList<>(parsed.show));
            boolean controller = hookController(classLoader,
                    new ArrayList<>(parsed.hide), new ArrayList<>(parsed.show));

            if (settingsRoute || controller) return null;
            return "no settings context and no icon controller";
        } catch (Throwable t) {
            XLog.error(TAG, "install failed", t);
            return "install failed: " + t;
        }
    }

    private static Parsed parse() {
        Parsed parsed = new Parsed();

        String blacklist = Config.get(ICON_BLACKLIST, "").trim();
        if (!blacklist.isEmpty()) {
            parsed.present = true;
            for (String entry : blacklist.split(",")) {
                String name = entry.trim().toLowerCase(Locale.ROOT);
                if (name.isEmpty()) continue;
                String slot = slotFor(name);
                if (slot == null) parsed.unknown++;
                else parsed.hide.add(slot);
            }
        }

        for (String[] icon : KNOWN_ICONS) {
            String value = Config.get("icon_" + icon[0], "").trim();
            if (value.isEmpty()) continue;
            parsed.present = true;
            if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
                parsed.hide.add(icon[1]);
            } else if ("false".equalsIgnoreCase(value) || "0".equals(value)) {
                parsed.hide.remove(icon[1]);
                parsed.show.add(icon[1]);
            } else {
                parsed.invalid++;
            }
        }
        return parsed;
    }

    private static String slotFor(String name) {
        for (String[] icon : KNOWN_ICONS) {
            for (String alias : icon) {
                if (alias.equals(name)) return icon[1];
            }
        }
        return null;
    }

    private static boolean applyBlacklist(Context context, List<String> hide, List<String> show) {
        if (context == null) {
            XLog.once(TAG + ":ctx", "[PolyQon] icon-bl: no SystemUI context — settings/broadcast skipped (hook only)");
            return false;
        }
        boolean written = false;
        try {
            String value = join(hide);
            Settings.Secure.putString(context.getContentResolver(), ICON_BLACKLIST, value);
            XLog.once(TAG + ":settings", "[PolyQon] icon-bl: Settings.Secure icon_blacklist -> " + value);
            written = true;
        } catch (Throwable t) {
            XLog.error(TAG + ":settings", "icon-bl: settings write failed", t);
        }
        try {
            Intent intent = new Intent(ACTION_SET_ICON_BLACKLIST);
            intent.setPackage("com.android.systemui");
            intent.putStringArrayListExtra(ICON_BLACKLIST, new ArrayList<>(hide));
            context.sendBroadcast(intent);
            XLog.once(TAG + ":broadcast", "[PolyQon] icon-bl: broadcast sent (" + hide.size() + " icon(s) hidden)");
            written = true;
        } catch (Throwable t) {
            XLog.error(TAG + ":broadcast", "icon-bl: broadcast failed", t);
        }
        return written;
    }

    private static boolean restoreDefaults(Context context) {
        if (context == null) return false;
        boolean done = false;
        try {
            Settings.Secure.putString(context.getContentResolver(), ICON_BLACKLIST, "");
            done = true;
        } catch (Throwable t) {
            XLog.error(TAG + ":restore", "icon-bl: restore settings write failed", t);
        }
        try {
            Intent intent = new Intent(ACTION_SET_ICON_BLACKLIST);
            intent.setPackage("com.android.systemui");
            intent.putStringArrayListExtra(ICON_BLACKLIST, new ArrayList<String>());
            context.sendBroadcast(intent);
            XLog.once(TAG + ":restore-bc", "[PolyQon] icon-bl: restore broadcast sent (empty blacklist)");
            done = true;
        } catch (Throwable t) {
            XLog.error(TAG + ":restore-bc", "icon-bl: restore broadcast failed", t);
        }
        return done;
    }

    private static boolean hookController(ClassLoader classLoader, final List<String> hide, final List<String> show) {
        for (String name : CONTROLLER_CLASSES) {
            Class<?> controller = Compat.findClass(classLoader, name);
            if (controller == null) continue;
            try {
                boolean attached = Compat.attached(Xp.hookAllConstructors(controller, new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                    @Override
                    protected void afterHookedMethod(HookParam param) {
                        try {
                            applyToController(param.thisObject, hide, show);
                        } catch (Throwable t) {
                            XLog.error(TAG + ":apply", "controller apply err", t);
                        }
                    }
                }));
                if (attached) {
                    LinkedHashSet<String> hidden = new LinkedHashSet<>(hide);
                    hidden.removeAll(show);
                    StatusBarIcons.hookIconManager(classLoader, hidden, TAG + ":mgr");
                    XLog.once(TAG + ":controller", "[PolyQon] icon-bl: controller hook installed on "
                            + Compat.simpleName(controller));
                    return true;
                }
            } catch (Throwable t) {
                XLog.error(TAG + ":hook", "controller hook failed", t);
            }
        }
        XLog.once(TAG + ":none", "[PolyQon] icon-bl: no StatusBarIconController impl found — settings + broadcast routes only");
        return false;
    }

    private static void applyToController(Object controller, List<String> hide, List<String> show) {
        // One UI 7's controller exposes mIconHideList; this is the same list
        // its own icon_blacklist tuning writes, so populating it directly is
        // the most reliable route.
        try {
            Object raw = Helpers.getObjectField(controller, "mIconHideList");
            if (raw instanceof Collection) {
                @SuppressWarnings("unchecked")
                Collection<String> hidden = (Collection<String>) raw;
                hidden.addAll(hide);
                hidden.removeAll(show);
                try {
                    Helpers.callMethod(controller, "refreshIconGroups", new Object[0]);
                } catch (Throwable ignored) {
                }
                XLog.once(TAG + ":applied", "[PolyQon] icon-bl: controller blacklist applied ("
                        + hidden.size() + " icon(s) hidden)");
                return;
            }
        } catch (Throwable ignored) {
        }

        LinkedHashSet<String> merged = new LinkedHashSet<>();
        try {
            Object current = Helpers.callMethod(controller, "getIconBlacklist", new Object[0]);
            if (current instanceof Collection) {
                for (Object item : (Collection<?>) current) {
                    if (item != null) merged.add(String.valueOf(item));
                }
            }
        } catch (Throwable ignored) {
        }
        merged.addAll(hide);
        merged.removeAll(show);

        try {
            Helpers.callMethod(controller, "setIconBlacklist", new Object[]{new ArrayList<>(merged)});
            XLog.once(TAG + ":applied", "[PolyQon] icon-bl: controller blacklist applied ("
                    + merged.size() + " icon(s) hidden)");
            return;
        } catch (Throwable ignored) {
        }

        try {
            Helpers.callMethod(controller, "setIconBlacklist", new Object[]{merged});
            XLog.once(TAG + ":applied", "[PolyQon] icon-bl: controller blacklist applied ("
                    + merged.size() + " icon(s) hidden)");
            return;
        } catch (Throwable ignored) {
        }

        String[] fields = {"mBlacklist", "mBlackList"};
        for (String field : fields) {
            try {
                Helpers.setObjectField(controller, field, new ArrayList<>(merged));
                XLog.once(TAG + ":applied", "[PolyQon] icon-bl: controller blacklist applied ("
                        + merged.size() + " icon(s) hidden)");
                return;
            } catch (Throwable ignored) {
            }
        }

        XLog.once(TAG + ":nopath", "[PolyQon] icon-bl: no setIconBlacklist path on this UI version — settings + broadcast only");
    }

    private static String join(List<String> values) {
        StringBuilder sb = new StringBuilder();
        for (String value : values) {
            if (sb.length() > 0) sb.append(',');
            sb.append(value);
        }
        return sb.toString();
    }

    private StatusbarIconBlacklist() {
    }
}
