// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import android.content.SharedPreferences;
import com.polyqon.xposed.xp.Xp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Version-agnostic target resolution.
 *
 * <p>Every hook used to name one fully-qualified class per firmware
 * ({@code ...policy.QSClock}, {@code ...battery.BatteryMeterView}, ...). A
 * monthly patch that renames or moves a class silently killed the feature and
 * the status file only said "class not found". This class resolves the same
 * objects from their <em>structure</em> instead of their name, in this order:
 *
 * <ol>
 *   <li><b>rank 1</b> — today's fixed candidate list. It is checked first so a
 *       firmware the module already works on cannot regress,</li>
 *   <li><b>rank 2</b> — the answer cached for this exact {@code FINGERPRINT},
 *       re-validated against the live class loader before it is trusted,</li>
 *   <li><b>rank 3</b> — DexKit matchers, strict anchors first, then relaxed
 *       ({@link DexKitEngine});</li>
 *   <li><b>rank 4</b> — a plain {@code dalvik.system.DexFile} scan scored with
 *       the same anchors ({@link DexScan}); this is what runs when the DexKit
 *       native library cannot be loaded inside SystemUI,</li>
 *   <li><b>rank 5</b> — nothing matched: the caller keeps its old behaviour and
 *       the status file gets one precise SKIPPED line. Nothing is thrown.</li>
 * </ol>
 *
 * <p>Anchors are verified against the real One UI 8.5 SystemUI dex (Android 16,
 * 59 399 classes): each target below is satisfied by exactly one class there,
 * and that class is the intended one.
 *
 * <p>Members are matched by name only where the name is stable across R8 builds
 * ({@code setIconColor}, {@code updateColors}, {@code getLeftContainer}). No
 * obfuscated member name is ever reflected into a hook.
 */
public final class Targets {

    // ---- target keys (stable: they are the cache keys) ---------------------

    /** Abstract status-bar clock view; {@code QSClock} on One UI 8.5. */
    public static final String CLOCK_VIEW = "clock_view";
    /** The indicator clock view ({@code QSClockIndicatorView}). */
    public static final String CLOCK_INDICATOR = "clock_indicator";
    /** The One UI 8.5 clock manager ({@code PhoneStatusBarClockManager}). */
    public static final String CLOCK_MANAGER = "clock_manager";
    /** Status-bar icon view ({@code StatusBarIconView}). */
    public static final String ICON_VIEW = "status_bar_icon_view";
    /** Battery view ({@code BatteryMeterView}). */
    public static final String BATTERY_VIEW = "battery_meter_view";
    /** Quick-settings tile, One UI 8.5 shape ({@code QSTileViewImpl}). */
    public static final String TILE_VIEW = "qs_tile_view";
    /** Quick-settings tile, One UI 7 shape ({@code SecQSTileView}). */
    public static final String TILE_VIEW_ONE_UI_7 = "qs_tile_view_oneui7";
    /** The view controller that owns the left/right/centre status-bar containers. */
    public static final String STATUS_BAR_CONTROLLER = "status_bar_view_controller";
    /**
     * The volume dialog host. AOSP/One UI 6-7 call it {@code VolumeDialogImpl} /
     * {@code SecVolumeDialogImpl}; One UI 8.5 calls it {@code SamsungVolumeDialogImpl}
     * and implements {@code com.android.systemui.plugins.VolumeDialog} over a plain
     * Object, so the anchors are its surviving members, not a superclass.
     */
    public static final String VOLUME_DIALOG = "volume_dialog";
    /** The volume panel's own FrameLayout; its {@code blurView} paints the card. */
    public static final String VOLUME_PANEL_VIEW = "volume_panel_view";

    private static final String PREFS = "polyqon_targets";
    private static final String KEY_PREFIX = "t:";
    /** One resolve may not cost more than this; DexKit over a 90 MB APK is not free. */
    private static final long RESOLVE_BUDGET_MS = 4000L;
    /** Upper bound on classes loaded by the DexFile scan, so a scan cannot stall boot. */
    private static final int MAX_SCAN_LOADS = 4000;

    private static final String P_SB = "com.android.systemui.statusbar";
    private static final String P_QS = "com.android.systemui.qs";

    // ---- matcher anchors ---------------------------------------------------

    /** One resolvable object. */
    private static final class Target {
        final String key;
        /** Runtime family gate: a hit must be a subclass of this, never this itself. */
        final Class<?> base;
        /** Direct superclass descriptor for the DexKit query. */
        final String superDescriptor;
        /** Methods that must all be declared on the class itself. */
        final String[] methods;
        /** Fields, at least one of which must be declared on the class itself. */
        final String[] fields;
        /** String constants that would rank a hit higher (DexKit only). */
        final String[] strings;
        /** Fixed names, tried first (rank 1). */
        final String[] roots;
        /** Package the class must live under. */
        final String pkg;
        /** Simple-name substring used to trim the DexFile scan. */
        final String nameHint;

        Target(String key, Class<?> base, String superDescriptor, String[] methods,
               String[] fields, String[] strings, String[] roots, String pkg, String nameHint) {
            this.key = key;
            this.base = base;
            this.superDescriptor = superDescriptor;
            this.methods = methods == null ? new String[0] : methods;
            this.fields = fields == null ? new String[0] : fields;
            this.strings = strings == null ? new String[0] : strings;
            this.roots = roots == null ? new String[0] : roots;
            this.pkg = pkg == null ? "" : pkg;
            this.nameHint = nameHint == null ? "" : nameHint;
        }

        /** True when {@code type} has the family, the members and the package. */
        boolean accepts(Class<?> type) {
            try {
                if (type == null || type == base) return false;
                if (!base.isAssignableFrom(type)) return false;
                String name = type.getName();
                if (name.indexOf("$$ExternalSyntheticLambda") >= 0) return false;
                if (!pkg.isEmpty() && !name.startsWith(pkg)) return false;
                for (String method : methods) {
                    if (!declaresMethod(type, method)) return false;
                }
                if (fields.length > 0) {
                    boolean any = false;
                    for (String field : fields) {
                        if (Compat.fieldOrNull(type, field) != null) {
                            any = true;
                            break;
                        }
                    }
                    if (!any) return false;
                }
                return true;
            } catch (Throwable t) {
                // A class that cannot be inspected is not a match.
                return false;
            }
        }

        /** 0..3: how well the anchors line up; kept for diagnostics only. */
        int anchorHits(Class<?> type) {
            int score = 0;
            try {
                for (String method : methods) {
                    if (declaresMethod(type, method)) score++;
                }
                for (String field : fields) {
                    if (Compat.fieldOrNull(type, field) != null) score++;
                }
            } catch (Throwable ignored) {
            }
            return score;
        }
    }

    private static final Target[] TARGETS = {
            new Target(CLOCK_VIEW, android.widget.TextView.class, "android.widget.TextView",
                    new String[]{"notifyTimeChanged", "calculateVisibility"},
                    new String[]{"mClockVisibleByPolicy"},
                    new String[]{"QSClock"},
                    new String[]{
                            P_SB + ".policy.QSClock",
                            P_SB + ".policy.Clock"},
                    P_SB, "Clock"),

            new Target(CLOCK_INDICATOR, android.widget.TextView.class, "android.widget.TextView",
                    new String[]{"notifyTimeChanged", "calculateVisibility", "setDependencies"},
                    new String[0],
                    new String[]{"QSClockIndicatorView"},
                    new String[]{P_SB + ".policy.QSClockIndicatorView"},
                    P_SB, "Clock"),

            new Target(CLOCK_MANAGER, Object.class, "java.lang.Object",
                    new String[]{"addClockView", "updateResources"},
                    new String[0],
                    new String[]{"[QuickStar]PhoneStatusBarClockManager"},
                    new String[]{P_SB + ".phone.PhoneStatusBarClockManager"},
                    P_SB, "ClockManager"),

            new Target(ICON_VIEW, android.widget.ImageView.class, "android.widget.ImageView",
                    new String[]{"setIconColor", "setDecorColor"},
                    new String[0],
                    new String[]{"StatusBarIconView"},
                    new String[]{P_SB + ".StatusBarIconView"},
                    P_SB, "StatusBarIconView"),

            new Target(BATTERY_VIEW, android.widget.LinearLayout.class, "android.widget.LinearLayout",
                    new String[]{"updateColors"},
                    new String[]{"mBatteryIconView", "mSamsungDrawable"},
                    new String[]{"  BatteryMeterView:"},
                    new String[]{"com.android.systemui.battery.BatteryMeterView"},
                    "com.android.systemui", "BatteryMeterView"),

            new Target(TILE_VIEW, android.view.View.class, "android.view.View",
                    new String[]{"getBackgroundColorForState"},
                    new String[0],
                    new String[]{"QSTileViewImpl"},
                    new String[]{
                            P_QS + ".tileimpl.QSTileViewImpl",
                            // AOSP calls the same tile view QSTileView; the
                            // colour anchors above decide whether it is usable,
                            // never the name.
                            P_QS + ".tileimpl.QSTileView"},
                    P_QS, "QSTileView"),

            new Target(TILE_VIEW_ONE_UI_7, android.view.View.class, "android.view.View",
                    new String[]{"handleStateChanged"},
                    new String[]{"mSecLabelColor", "mLabelContainer"},
                    new String[0],
                    new String[]{
                            P_QS + ".tileimpl.SecQSTileView",
                            P_QS + ".tileimpl.SecQSTileBaseView"},
                    P_QS, "QSTileView"),

            new Target(VOLUME_PANEL_VIEW, android.widget.FrameLayout.class,
                    "android.widget.FrameLayout",
                    new String[]{"addVolumeRows", "initViewVisibility"},
                    new String[]{"blurView", "rowContainer"},
                    new String[]{"VolumePanelView"},
                    new String[]{"com.android.systemui.volume.view.standard.VolumePanelView"},
                    "com.android.systemui.volume", "VolumePanelView"),

            new Target(VOLUME_DIALOG, Object.class, "java.lang.Object",
                    new String[]{"init", "destroy"},
                    new String[]{"volumePanel", "volumeController", "callbacks"},
                    new String[]{"SamsungVolumeDialogImpl"},
                    new String[]{
                            "com.android.systemui.volume.SamsungVolumeDialogImpl",
                            "com.android.systemui.volume.SecVolumeDialogImpl",
                            "com.android.systemui.volume.VolumeDialogImpl"},
                    "com.android.systemui.volume", "VolumeDialog"),

            new Target(STATUS_BAR_CONTROLLER, Object.class, "java.lang.Object",
                    new String[]{"getLeftContainer", "getRightContainer", "getCenterContainer"},
                    new String[]{"leftContainer", "rightContainer"},
                    new String[]{"PhoneStatusBarViewControllerExt"},
                    new String[]{P_SB + ".phone.PhoneStatusBarViewController"},
                    P_SB, "StatusBarViewController"),
    };

    // ---- state -------------------------------------------------------------

    private static final ConcurrentHashMap<String, String> MEMORY = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> MISSES = new ConcurrentHashMap<>();
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();
    private static volatile SharedPreferences prefs;
    private static volatile String fingerprintKey = "";
    private static volatile Context context;
    private static volatile boolean prefsPruned;

    private Targets() {
    }

    /**
     * Called once per process from {@code MainHook}. Hands the resolver the
     * SystemUI context (for the dex path of {@link DexScan}) and the module's
     * remote preferences (the cache). Both are optional: a null context only
     * costs the scan path, never a throw.
     */
    public static void attach(Context systemUiContext) {
        try {
            if (systemUiContext != null) context = systemUiContext;
            String key = fingerprintKey();
            if (prefs == null) {
                try {
                    if (Xp.api() != null) prefs = Xp.api().getRemotePreferences(PREFS);
                } catch (Throwable t) {
                    prefs = null;
                }
            }
            if (prefs != null && !prefsPruned) {
                prefsPruned = true;
                pruneStale(prefs, key);
            }
            if (!key.equals(fingerprintKey)) {
                // A new fingerprint invalidates every in-memory answer, including
                // the recorded failures.
                if (!fingerprintKey.isEmpty()) {
                    MEMORY.clear();
                    MISSES.clear();
                }
                fingerprintKey = key;
            }
        } catch (Throwable t) {
            XLog.once("targets:attach", "[PolyQon] targets: attach failed — " + t);
        }
    }

    /** The SystemUI context captured by {@link #attach(Context)}, or null. */
    static Context context() {
        return context;
    }

    /**
     * Resolves one target to a live class.
     *
     * @return the class, or null when nothing matched; the caller must then keep
     *         its previous behaviour
     */
    public static Class<?> resolve(ClassLoader loader, String key) {
        try {
            if (loader == null || key == null) return null;
            Target target = find(key);
            if (target == null) return null;
            String memo = memoKey(loader, key);
            if (MISSES.containsKey(memo)) return null;

            String known = MEMORY.get(memo);
            if (known != null) {
                Class<?> live = loadValidated(loader, target, known);
                if (live != null) return live;
                MEMORY.remove(memo);
            }

            long deadline = android.os.SystemClock.uptimeMillis() + RESOLVE_BUDGET_MS;

            // rank 1: today's fixed list.
            for (String name : target.roots) {
                Class<?> type = loadValidated(loader, target, name);
                if (type != null) {
                    remember(loader, target, name, 1, "candidate");
                    return type;
                }
            }

            // rank 2: the answer written down for this exact firmware.
            String persisted = readPersisted(target);
            if (persisted != null) {
                Class<?> type = loadValidated(loader, target, persisted);
                if (type != null) {
                    remember(loader, target, persisted, 2, "cache");
                    return type;
                }
                removePersisted(target);
                XLog.once("targets:stale:" + key, "[PolyQon] resolve: target " + key + " — cached "
                        + persisted + " is gone on " + DeviceProfile.ONE_UI_LABEL
                        + " (OTA?) — resolving again");
            }

            // rank 3: DexKit matchers, strict anchors first.
            if (DexKitEngine.available(context)) {
                Class<?> hit = firstAccepted(loader, target,
                        DexKitEngine.find(loader, target.key, deadline, true));
                if (hit == null) {
                    hit = firstAccepted(loader, target,
                            DexKitEngine.find(loader, target.key, deadline, false));
                }
                if (hit != null) {
                    remember(loader, target, hit.getName(), 3, "dexkit");
                    return hit;
                }
            } else {
                // Not a verdict on the target: rank 4 may still resolve it.
                inform(key, "DexKit tier off — " + DexKitEngine.reason());
            }

            // rank 4: plain DexFile scan, same anchors, no native code.
            if (android.os.SystemClock.uptimeMillis() < deadline) {
                Class<?> hit = firstAccepted(loader, target,
                        DexScan.find(loader, target.pkg, target.nameHint, context, deadline, MAX_SCAN_LOADS));
                if (hit != null) {
                    remember(loader, target, hit.getName(), 4, "dexfile");
                    return hit;
                }
            } else {
                inform(key, "resolve budget of " + RESOLVE_BUDGET_MS + " ms exhausted before the dex scan");
            }

            // rank 5: nothing matched. One precise line, then old behaviour.
            skipOnce(key, "no structural match (candidates " + target.roots.length
                    + ", dexkit=" + (DexKitEngine.available(context) ? "yes" : "no")
                    + ", dexscan=" + (DexScan.available(context) ? "yes" : "no") + ")");
            // Only remember the failure once a context existed: before SystemUI's
            // Application is available the scan path is blind, and that is not a
            // verdict on this firmware.
            if (context != null) MISSES.put(memo, "unresolved");
            return null;
        } catch (Throwable t) {
            // A resolver fault is never allowed to reach a hook.
            XLog.once("targets:resolve:" + key, "[PolyQon] resolve: target " + key + " failed — " + t);
            return null;
        }
    }

    /** Resolved class name for the target, or "" when unresolved. */
    public static String name(ClassLoader loader, String key) {
        try {
            Class<?> type = resolve(loader, key);
            return type == null ? "" : type.getName();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Bridge used by {@link Compat#findClass}: when a literal name from a hook's
     * fixed list is missing, hand back the structurally resolved class for the
     * same logical target. Unknown names are left alone, and the decision is
     * memoised so a hot call site cannot repeat it.
     */
    static Class<?> classForLiteral(ClassLoader loader, String literal) {
        try {
            if (loader == null || literal == null) return null;
            String memo = memoKey(loader, "lit:" + literal);
            if (MISSES.containsKey(memo)) return null;
            Target owner = ownerOf(literal);
            if {
                MISSES.put(memo, "unknown");
                return null;
            }
            Class<?> type = resolve(loader, owner.key);
            if (type == null) MISSES.put(memo, "unresolved");
            return type;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * The status-bar containers, resolved from the class that declares them.
     *
     * <p>One UI 8.5 moved the containers off the clock manager (which now
     * declares a single {@code DEBUG} field) onto the view controller as
     * {@code leftContainer} / {@code rightContainer} with
     * {@code getLeftContainer()} / {@code getRightContainer()} accessors, so a
     * lookup of {@code mLeftContainer} on the manager can only ever fail.
     */
    static final class Containers {
        final Class<?> holder;
        final String leftAccessor;
        final String rightAccessor;
        final String centerAccessor;
        final String leftField;
        final String rightField;
        final String centerField;
        /** True when the holder declares the fields itself (not only the accessors). */
        final boolean fieldsOnHolder;

        Containers(Class<?> holder, String l, String r, String c,
                   String lf, String rf, String cf, boolean onHolder) {
            this.holder = holder;
            this.leftAccessor = l;
            this.rightAccessor = r;
            this.centerAccessor = c;
            this.leftField = lf;
            this.rightField = rf;
            this.centerField = cf;
            this.fieldsOnHolder = onHolder;
        }

        /** Accessor name for a gravity value: {@code getLeftContainer} etc, or "". */
        String accessor(String gravity) {
            if ("left".equals(gravity) || "start".equals(gravity)) return leftAccessor;
            if ("right".equals(gravity) || "end".equals(gravity)) return rightAccessor;
            return centerAccessor;
        }

        /** Field name for a gravity value: {@code leftContainer} etc. */
        String field(String gravity) {
            if ("left".equals(gravity) || "start".equals(gravity)) return leftField;
            if ("right".equals(gravity) || "end".equals(gravity)) return rightField;
            return centerField;
        }

        @Override
        public String toString() {
            return "holder=" + (holder == null ? "?" : holder.getName())
                    + " accessors=" + leftAccessor + "/" + rightAccessor + "/" + centerAccessor
                    + " fields=" + leftField + "/" + rightField + "/" + centerField
                    + " fieldsOnHolder=" + fieldsOnHolder;
        }
    }

    /** Resolves the container holder, or null when this ROM has no such class. */
    static Containers containers(ClassLoader loader) {
        try {
            Class<?> holder = resolve(loader, STATUS_BAR_CONTROLLER);
            if (holder == null) return null;
            String leftAccessor = declaresMethod(holder, "getLeftContainer") ? "getLeftContainer" : "";
            String rightAccessor = declaresMethod(holder, "getRightContainer") ? "getRightContainer" : "";
            String centerAccessor = declaresMethod(holder, "getCenterContainer") ? "getCenterContainer" : "";
            String leftField = Compat.fieldOrNull(holder, "leftContainer") != null
                    ? "leftContainer" : "mLeftContainer";
            String rightField = Compat.fieldOrNull(holder, "rightContainer") != null
                    ? "rightContainer" : "mRightContainer";
            String centerField = Compat.fieldOrNull(holder, "centerContainer") != null
                    ? "centerContainer" : "mCenterContainer";
            boolean onHolder = Compat.fieldOrNull(holder, leftField) != null;
            return new Containers(holder, leftAccessor, rightAccessor, centerAccessor,
                    leftField, rightField, centerField, onHolder);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- validation and ranking -------------------------------------------

    private static Class<?> firstAccepted(ClassLoader loader, Target target, List<String> names) {
        try {
            if (names == null || names.isEmpty()) return null;
            List<Class<?>> accepted = new ArrayList<>();
            for (String name : names) {
                Class<?> type = loadValidated(loader, target, name);
                if (type != null) accepted.add(type);
            }
            if (accepted.isEmpty()) return null;
            if (accepted.size() == 1) return accepted.get(0);
            // Several structural hits: prefer the most general class (the one the
            // others extend), then the highest anchor score, then the shortest name
            // so the answer is deterministic across boots.
            Class<?> best = null;
            for (Class<?> candidate : accepted) {
                if (best == null) {
                    best = candidate;
                    continue;
                }
                int order = moreGeneral(candidate, best);
                if (order < 0) {
                    best = candidate;
                } else if (order == 0 && target.anchorHits(candidate) > target.anchorHits(best)) {
                    best = candidate;
                }
            }
            return best;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Negative when {@code a} must be ranked before {@code b}. */
    private static int moreGeneral(Class<?> a, Class<?> b) {
        try {
            if (a == b) return 0;
            // Rank before the class that the other one extends: a base class sees
            // every subclass's instances, a subclass does not.
            if (a.isAssignableFrom(b)) return -1;
            if (b.isAssignableFrom(a)) return 1;
            int byName = a.getName().length() - b.getName().length();
            return byName != 0 ? byName : a.getName().compareTo(b.getName());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean declaresMethod(Class<?> type, String name) {
        try {
            for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
                if (name.equals(method.getName())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** Loads and validates one name; a class that cannot be loaded is not an answer. */
    private static Class<?> loadValidated(ClassLoader loader, Target target, String name) {
        try {
            if (name == null || name.isEmpty()) return null;
            Class<?> type = Class.forName(name, false, loader);
            return target.accepts(type) ? type : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- cache -------------------------------------------------------------

    private static void remember(ClassLoader loader, Target target, String name, int rank, String source) {
        try {
            MEMORY.put(memoKey(loader, target.key), name);
            SharedPreferences p = prefs;
            if (p != null) {
                p.edit().putString(entryKey(target.key), name + "|" + rank + "|" + source).apply();
            }
            report(target.key, name, rank, source);
        } catch (Throwable ignored) {
        }
    }

    private static String readPersisted(Target target) {
        try {
            SharedPreferences p = prefs;
            if (p == null) return null;
            String raw = p.getString(entryKey(target.key), null);
            if (raw == null || raw.isEmpty()) return null;
            int bar = raw.indexOf('|');
            String name = bar < 0 ? raw : raw.substring(0, bar);
            return name.isEmpty() ? null : name;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void removePersisted(Target target) {
        try {
            SharedPreferences p = prefs;
            if (p != null) p.edit().remove(entryKey(target.key)).apply();
        } catch (Throwable ignored) {
        }
    }

    /** Drops entries written by another firmware, so an OTA cannot accumulate junk. */
    private static void pruneStale(SharedPreferences p, String key) {
        try {
            String keep = KEY_PREFIX + key + ":";
            SharedPreferences.Editor edit = null;
            for (String existing : new ArrayList<>(p.getAll().keySet())) {
                if (!existing.startsWith(KEY_PREFIX) || existing.startsWith(keep)) continue;
                if (edit == null) edit = p.edit();
                edit.remove(existing);
            }
            if (edit != null) edit.apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * {@code Build.FINGERPRINT} hash — the cache key. Deliberately the full
     * fingerprint (not the SDK level): two monthly patches share the SDK level
     * and still move classes around.
     */
    static String fingerprintKey() {
        try {
            String fingerprint = android.os.Build.FINGERPRINT;
            if (fingerprint == null) fingerprint = "unknown";
            return Integer.toHexString(fingerprint.hashCode());
        } catch (Throwable t) {
            return "0";
        }
    }

    private static String entryKey(String target) {
        return KEY_PREFIX + fingerprintKey() + ":" + target;
    }

    private static String memoKey(ClassLoader loader, String key) {
        return System.identityHashCode(loader) + "/" + key;
    }

    // ---- reporting ---------------------------------------------------------

    private static void report(String key, String name, int rank, String source) {
        try {
            if (!REPORTED.add(key)) return;
            StatusReport.note("target: " + key + "=" + name + " rank=" + rank + " src=" + source);
            XLog.once("target:" + key, "[PolyQon] resolve: " + key + " -> " + name
                    + " (rank " + rank + ", " + source + ")");
        } catch (Throwable ignored) {
        }
    }

    private static void skipOnce(String key, String reason) {
        try {
            StatusReport.record("target:" + key, StatusReport.SKIPPED, reason);
            XLog.once("target:skip:" + key, "[PolyQon] resolve: " + key + " SKIPPED — " + reason);
        } catch (Throwable ignored) {
        }
    }

    /** Not a verdict: a tier was skipped but the target may still resolve. */
    private static void inform(String key, String detail) {
        try {
            StatusReport.note("target: " + key + " tier-skipped: " + detail);
            XLog.once("target:tier:" + key, "[PolyQon] resolve: " + key + " — " + detail);
        } catch (Throwable ignored) {
        }
    }

    // ---- helpers -----------------------------------------------------------

    private static Target find(String key) {
        for (Target target : TARGETS) {
            if (target.key.equals(key)) return target;
        }
        return null;
    }

    private static Target ownerOf(String literal) {
        for (Target target : TARGETS) {
            for (String root : target.roots) {
                if (root.equals(literal)) return target;
            }
        }
        return null;
    }

    /** Every anchor line, for support diagnostics. */
    public static List<String> describe() {
        List<String> lines = new ArrayList<>();
        for (Target target : TARGETS) {
            StringBuilder sb = new StringBuilder();
            sb.append(target.key).append(": base=").append(target.base.getName());
            if (!target.superDescriptor.isEmpty()) sb.append(" super=").append(target.superDescriptor);
            if (target.methods.length > 0) sb.append(" methods=").append(String.join(",", target.methods));
            if (target.fields.length > 0) sb.append(" fields=").append(String.join(",", target.fields));
            if (target.strings.length > 0) sb.append(" strings=").append(String.join(",", target.strings));
            if (target.roots.length > 0) sb.append(" candidates=").append(String.join(",", target.roots));
            lines.add(sb.toString());
        }
        return Collections.unmodifiableList(lines);
    }

    /** Literal names this resolver knows about (used by diagnostics and tests). */
    static Set<String> knownLiterals() {
        Set<String> names = new LinkedHashSet<>();
        for (Target target : TARGETS) names.addAll(Arrays.asList(target.roots));
        return names;
    }

    /** One line per target: resolved name or "?" — for the status file. */
    static String describeMissing(ClassLoader loader) {
        try {
            StringBuilder sb = new StringBuilder();
            for (Target target : TARGETS) {
                String name = name(loader, target.key);
                sb.append(target.key).append('=').append(name.isEmpty() ? "?" : name).append(' ');
            }
            return sb.toString().trim();
        } catch (Throwable t) {
            return "targets unavailable";
        }
    }

    /** Exposed for the DexKit query builder: the direct superclass descriptor. */
    static String superDescriptor(String key) {
        Target target = find(key);
        return target == null ? "" : target.superDescriptor;
    }

    /** Exposed for the DexKit query builder: anchor arrays of one target. */
    static String[] anchors(String key, boolean fields) {
        Target target = find(key);
        if (target == null) return new String[0];
        return fields ? target.fields.clone() : target.methods.clone();
    }

    /** Exposed for the DexKit query builder: the package filter. */
    static String packageOf(String key) {
        Target target = find(key);
        return target == null ? "" : target.pkg;
    }

    /** Exposed for the DexKit query builder: surviving string constants. */
    static String[] strings(String key) {
        Target target = find(key);
        return target == null ? new String[0] : target.strings.clone();
    }

    /** Exposed for the DexFile scan: accepted? */
    static boolean accepts(String key, Class<?> type) {
        Target target = find(key);
        return target != null && target.accepts(type);
    }
}
