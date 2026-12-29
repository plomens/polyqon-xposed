// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.content.res.Resources;
import android.view.View;
import android.view.ViewTreeObserver;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Hides status-bar icons by slot name.
 *
 * <p>Resource-id lookups never matched on One UI 7 because the status-bar
 * views are created by the icon controller, not inflated with stable ids.
 * The controller keeps an {@code mIconHideList} of slots; adding to it before
 * the icon groups are created hides the icon through Samsung's own code path.
 * The legacy id-based route is kept as a fallback.
 */
public final class StatusBarIcons {

    private static final String CLS_PSBVC = "com.android.systemui.statusbar.phone.PhoneStatusBarViewController";
    private static final String CLS_PSBV = "com.android.systemui.statusbar.phone.PhoneStatusBarView";
    private static final String CLS_ICON_CONTROLLER =
            "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl";
    private static final String CLS_ICON_MANAGER =
            "com.android.systemui.statusbar.phone.ui.IconManager";
    private static final String TAG = "icons";
    /** Icons we hid, with the slot that governs them, so they can come back. */
    private static final java.util.WeakHashMap<View, String> HIDDEN =
            new java.util.WeakHashMap<>();

    public static String hook(ClassLoader classLoader, Context context) {
        // Installed unconditionally; the list is read at use time so icons can
        // be hidden and restored without reloading the module.
        final Set<String> slots = liveSlots();

        final boolean perScreen = !"both".equals(Config.displayTarget());
        if (perScreen) {
            // The controller hide list is global. For a per-screen target only
            // hide the views that belong to the selected display.
            if (hookIconManager(classLoader, slots, TAG)) {
                XLog.once(TAG, "[PolyQon] status-bar icon hide installed (per-screen): "
                        + Compat.join(slots.toArray(new String[0]), ","));
                return null;
            }
        }

        Class<?> controller = Compat.findClass(classLoader, CLS_ICON_CONTROLLER);
        if (!perScreen && controller != null) {
            boolean attached = Compat.attached(Xp.hookAllConstructors(controller,
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                applyController(param.thisObject, slots);
                            } catch (Throwable t) {
                                XLog.error(TAG + ":controller", "controller hide err", t);
                            }
                        }
                    }));

            attached |= Compat.attached(Xp.hookAllMethods(controller, "onTuningChanged",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                applyController(param.thisObject, slots);
                            } catch (Throwable t) {
                                XLog.error(TAG + ":tuning", "controller hide err", t);
                            }
                        }
                    }));

            if (attached) {
                hookIconManager(classLoader, slots, TAG);
                Live.onConfig(TAG, new Runnable() {
                    @Override
                    public void run() {
                        liveSwitch();
                    }
                });
                XLog.once(TAG, "[PolyQon] status-bar icon hide installed (controller, live)");
                return null;
            }
        }

        // Legacy id-based route for older One UI builds.
        Class<?> psbvc = Compat.findClass(classLoader, CLS_PSBVC);
        if (psbvc != null) {
            boolean attached = Compat.attached(Xp.hookAllMethods(psbvc, "onViewAttached",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                Object view = Helpers.getObjectField(param.thisObject, "mView");
                                if (view instanceof View) hideIcons((View) view, liveIds());
                            } catch (Throwable t) {
                                XLog.error(TAG + ":view", "icon hook error", t);
                            }
                        }
                    }));
            if (attached) {
                XLog.once(TAG + ":view", "[PolyQon] status-bar icon hide installed (PhoneStatusBarViewController)");
                return null;
            }
        }

        Class<?> statusBarView = Compat.findClass(classLoader, CLS_PSBV);
        if (statusBarView != null) {
            boolean attached = Compat.attached(Xp.hookAllMethods(statusBarView, "onFinishInflate",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                if (param.thisObject instanceof View) {
                                    hideIcons((View) param.thisObject, liveIds());
                                }
                            } catch (Throwable t) {
                                XLog.error(TAG + ":legacy", "legacy icon hook error", t);
                            }
                        }
                    }));
            if (attached) {
                XLog.once(TAG + ":legacy", "[PolyQon] status-bar icon hide installed (PhoneStatusBarView)");
                return null;
            }
        }

        return "class not found: " + CLS_ICON_CONTROLLER + " / " + CLS_PSBVC;
    }

    /**
     * Adds the slots to the controller's own hide list and refreshes the icon
     * groups. The list is consulted again when each group is added.
     */
    /** The configured hide list, resolved to controller slot names, right now. */
    static Set<String> liveSlots() {
        Set<String> slots = new LinkedHashSet<>();
        for (String raw : liveIds()) {
            String slot = slotFor(raw);
            if (slot != null && !slot.isEmpty()) slots.add(slot);
        }
        return slots;
    }

    /** Raw names from {@code statusbar_hide_icons}, right now. */
    private static String[] liveIds() {
        String configured = Config.get("statusbar_hide_icons", "");
        if (configured == null || configured.trim().isEmpty()) return new String[0];
        return configured.split(",");
    }

    /** Controllers seen, with the slots we put into their hide list. */
    private static final java.util.Map<Object, Set<String>> CONTROLLERS =
            new java.util.WeakHashMap<>();

    /** Live switch: hide or restore icons with no SystemUI restart. */
    private static void liveSwitch() {
        Set<String> desired = liveSlots();

        // Icons hidden by the IconManager route are not in any hide list: put
        // them back here as soon as their slot is no longer configured.
        java.util.List<View> views;
        synchronized (HIDDEN) {
            views = new java.util.ArrayList<>(HIDDEN.keySet());
        }
        for (View view : views) {
            try {
                String slot;
                synchronized (HIDDEN) {
                    slot = HIDDEN.get(view);
                }
                if (view == null || (slot != null && desired.contains(slot))) continue;
                view.setVisibility(View.VISIBLE);
                view.setAlpha(1f);
                view.requestLayout();
                XLog.once(TAG + ":show", "[PolyQon] restored icon " + slot);
            } catch (Throwable ignored) {
            }
        }
        java.util.List<Object> controllers;
        synchronized (CONTROLLERS) {
            controllers = new java.util.ArrayList<>(CONTROLLERS.keySet());
        }
        for (Object controller : controllers) {
            try {
                Set<String> mine;
                synchronized (CONTROLLERS) {
                    mine = CONTROLLERS.get(controller);
                }
                if (mine == null) continue;
                Set<String> remove = new LinkedHashSet<>(mine);
                remove.removeAll(desired);
                if (!remove.isEmpty()) {
                    try {
                        Object raw = Helpers.getObjectField(controller, "mIconHideList");
                        if (raw instanceof Collection) {
                            @SuppressWarnings("unchecked")
                            Collection<String> hidden = (Collection<String>) raw;
                            hidden.removeAll(remove);
                            XLog.once(TAG + ":restore", "[PolyQon] restored icons " + remove);
                        }
                    } catch (Throwable ignored) {
                    }
                    mine.removeAll(remove);
                }
                applyController(controller, desired);
                try {
                    Helpers.callMethod(controller, "refreshIconGroups", new Object[0]);
                } catch (Throwable ignored) {
                }
            } catch (Throwable t) {
                XLog.once(TAG + ":live", "live icon switch failed: " + t);
            }
        }
    }

    private static void applyController(Object controller, Set<String> slots) {
        if (controller == null) return;
        synchronized (CONTROLLERS) {
            Set<String> mine = CONTROLLERS.get(controller);
            if (mine == null) {
                mine = new LinkedHashSet<>();
                CONTROLLERS.put(controller, mine);
            }
            mine.addAll(slots);
        }
        try {
            Object raw = Helpers.getObjectField(controller, "mIconHideList");
            if (!(raw instanceof Collection)) return;
            @SuppressWarnings("unchecked")
            Collection<String> hidden = (Collection<String>) raw;
            boolean changed = false;
            for (String slot : slots) {
                if (hidden.add(slot)) {
                    changed = true;
                    XLog.once(TAG + ":slot:" + slot, "[PolyQon] hid icon " + slot);
                }
            }
            if (!changed) return;
            try {
                Helpers.callMethod(controller, "refreshIconGroups", new Object[0]);
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            XLog.error(TAG + ":apply", "controller hide list unavailable", t);
        }
    }

    /**
     * Modern Wi-Fi and mobile icons are created by {@code IconManager} without
     * consulting {@code mIconHideList}, so hide the returned view directly.
     */
    public static boolean hookIconManager(ClassLoader classLoader, final Set<String> slots,
                                          final String tag) {
        Class<?> manager = Compat.findClass(classLoader, CLS_ICON_MANAGER);
        if (manager == null) return false;

        MethodHook hideAdded = new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
            @Override
            protected void afterHookedMethod(HookParam param) {
                try {
                    if (param.args.length < 2 || !(param.args[1] instanceof String)) return;
                    String slot = (String) param.args[1];
                    if (slot == null || !liveSlots().contains(slot)) return;
                    Object result = param.getResult();
                    if (result instanceof View) {
                        View view = (View) result;
                        if (!Config.targetMatches(view)) return;
                        // The modern Wi-Fi/mobile view flips itself back to
                        // VISIBLE from its coroutine binder, so enforce the
                        // hidden state every frame as well.
                        view.setVisibility(View.GONE);
                        view.setAlpha(0f);
                        keepHidden(view, slot);
                        XLog.once(tag + ":icm:" + slot, "[PolyQon] hid icon (manager) " + slot
                                + " -> " + view.getClass().getSimpleName());
                    }
                } catch (Throwable t) {
                    XLog.error(tag + ":icm", "icon manager hide err", t);
                }
            }
        };

        // IconManager declares addHolder(int, String, boolean, StatusBarIconHolder)
        // and no addIcon(); the old addIcon() hook returned an empty set and was
        // a silent no-op. addHolder gets the same slot/holder arguments.
        return Compat.attached(Xp.hookAllMethods(manager, "addHolder", hideAdded));
    }

    /**
     * Keeps an icon hidden while its slot is in the configured hide list — and
     * <b>puts it back</b> once the slot leaves the list. The first version only
     * enforced "hidden" every frame, so unticking an icon could never restore it.
     */
    private static void keepHidden(final View view, final String slot) {
        if (view == null) return;
        synchronized (HIDDEN) {
            if (HIDDEN.put(view, slot) != null) return;
        }
        try {
            view.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    try {
                        boolean hide = slot != null && liveSlots().contains(slot);
                        if (hide) {
                            if (view.getVisibility() != View.GONE) view.setVisibility(View.GONE);
                            if (view.getAlpha() != 0f) view.setAlpha(0f);
                        } else {
                            if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
                            if (view.getAlpha() != 1f) view.setAlpha(1f);
                        }
                    } catch (Throwable ignored) {
                    }
                    return true;
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static String slotFor(String raw) {
        if (raw == null) return null;
        String name = raw.trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) return null;
        if ("alarm".equals(name)) return "alarm_clock";
        if ("dnd".equals(name)) return "zen";
        if ("wificalling".equals(name) || "wifi_calling".equals(name)) return "wifi_calling";
        if ("devicecare".equals(name) || "device_care".equals(name)) return "device_care";
        if ("samsungmodes".equals(name)) return "modes";
        if ("mobile".equals(name) || "cellular".equals(name)) return "mobile";
        return name;
    }

    private static void hideIcons(View root, String[] ids) {
        if (root == null) return;
        Context context = root.getContext();
        if (context == null) return;

        Resources resources = context.getResources();
        if (resources == null) return;

        for (String raw : ids) {
            if (raw == null) continue;
            String id = raw.trim();
            if (id.isEmpty()) continue;
            try {
                int resourceId = resources.getIdentifier(id, "id", context.getPackageName());
                if (resourceId == 0) resourceId = resources.getIdentifier(id, "id", "com.android.systemui");
                if (resourceId == 0) continue;

                View view = root.findViewById(resourceId);
                if (view != null && Config.targetMatches(root) && view.getVisibility() != View.GONE) {
                    view.setVisibility(View.GONE);
                    XLog.once("icons:" + id, "[PolyQon] hid icon " + id);
                }
            } catch (Throwable t) {
                XLog.error("icons:" + id, "hide icon failed", t);
            }
        }
    }

    private StatusBarIcons() {
    }
}
