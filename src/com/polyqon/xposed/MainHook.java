// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import android.content.Context;
import com.polyqon.xposed.xp.LoadHook;
import com.polyqon.xposed.xp.MethodHook;
import com.polyqon.xposed.xp.HookParam;
import com.polyqon.xposed.xp.Xp;
import com.polyqon.xposed.xp.Helpers;
import com.polyqon.xposed.xp.LoadPackageParam;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Module entry point.
 *
 * <p>0.3.2 changes:
 * <ul>
 *   <li>every hook is a {@link HookSpec} with an explicit device / Android /
 *       One UI window and an "any of these classes must exist" gate,</li>
 *   <li>hooks return a reason instead of only logging, so the status file can
 *       say exactly why a hook did not run,</li>
 *   <li>{@code disabled_hooks=} in the config skips individual hooks,</li>
 *   <li>nothing in this class may throw: the whole load path is wrapped and
 *       each hook is isolated.</li>
 * </ul>
 */
public class MainHook implements LoadHook {

    // comes from VERSION via the generated Build class — never hand-maintained again
    static final String VERSION = Build.VERSION;
    static final int VERSION_CODE = Build.VERSION_CODE;

    private static final String SYSTEMUI = "com.android.systemui";
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private static final String CLS_PSBCM = "com.android.systemui.statusbar.phone.PhoneStatusBarClockManager";
    private static final String CLS_PSBVC = "com.android.systemui.statusbar.phone.PhoneStatusBarViewController";
    private static final String CLS_PSBV = "com.android.systemui.statusbar.phone.PhoneStatusBarView";
    private static final String CLS_CLOCK_LEGACY = "com.android.systemui.statusbar.policy.Clock";
    private static final String CLS_CLOCK_LEGACY_ALT = "com.android.systemui.statusbar.phone.Clock";
    private static final String CLS_KEYGUARD_CLOCK = "com.android.keyguard.KeyguardClockSwitch";
    private static final String CLS_KEYGUARD_STATUS = "com.android.keyguard.KeyguardStatusView";
    // One UI 8.5 / Android 16: both keyguard clock classes above are gone.
    private static final String CLS_KEYGUARD_CLOCK_NEW = "com.android.systemui.shared.clocks.AnimatableClockView";
    private static final String CLS_QSPANEL = "com.android.systemui.qs.QSPanel";
    private static final String CLS_SHADE = "com.android.systemui.shade.NotificationShadeWindowView";
    private static final String CLS_SHADE_OLD = "com.android.systemui.statusbar.phone.NotificationShadeWindowView";
    private static final String CLS_BATTERY = "com.android.systemui.battery.BatteryMeterView";
    private static final String CLS_MOBILE = "com.android.settingslib.mobile.MobileMappings$Config";
    private static final String CLS_RESOURCE_PICKER =
            "com.android.systemui.samsung.common.resources.ResourcePickerImpl";
    private static final String CLS_QS_ICON_VIEW = "com.android.systemui.qs.tileimpl.QSIconViewImpl";
    private static final String CLS_QS_TILE_VIEW = "com.android.systemui.qs.tileimpl.QSTileViewImpl";
    private static final String CLS_QS_TILE_7 = "com.android.systemui.qs.tileimpl.SecQSTileBaseView";
    private static final String CLS_QS_GRID_7 = "com.android.systemui.qs.SecTileChunkLayout";
    private static final String CLS_CLOCK_TOWER =
            "com.android.systemui.statusbar.policy.QSClockBellTower";
    private static final String CLS_NOTIF_COLLECTION =
            "com.android.systemui.statusbar.notification.collection.NotifCollection";
    private static final String CLS_QS_HEADER_CLOCK =
            "com.android.systemui.statusbar.policy.QSClockHeaderView";
    private static final String CLS_BRIGHTNESS_SLIDER =
            "com.android.systemui.settings.brightness.ToggleSeekBar";
    private static final String CLS_QS_TILE_COMMON =
            "com.android.systemui.qs.tileimpl.SecQSCommonTileView";
    // One UI 8.5 draws the QS grid in Compose; TileDefaults.getColorForState is
    // the only place the tile pill colours are built on that firmware.
    private static final String CLS_QS_TILE_COMPOSE =
            "com.android.systemui.qs.panels.ui.compose.infinitegrid.TileDefaults";
    private static final String CLS_VOLUME_DIALOG = "com.android.systemui.volume.VolumeDialogImpl";
    private static final String CLS_VOLUME_DIALOG_SEC = "com.android.systemui.volume.SecVolumeDialogImpl";
    private static final String CLS_ICON_CONTROLLER =
            "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl";
    private static final String CLS_ICON_MANAGER =
            "com.android.systemui.statusbar.phone.ui.IconManager";
    private static final String CLS_NOTIF_BG =
            "com.android.systemui.statusbar.notification.row.NotificationBackgroundView";

    private interface HookBody {
        /** @return null when the hook is installed, otherwise a short skip reason. */
        String install() throws Throwable;
    }

    private static final class HookSpec {
        final String name;
        final HookBody body;
        String[] anyClasses = new String[0];
        boolean samsungOnly;
        int minSdk;
        int maxSdk;
        int minOneUi;
        int maxOneUi;

        HookSpec(String name, HookBody body) {
            this.name = name;
            this.body = body;
        }

        HookSpec classes(String... names) {
            this.anyClasses = names == null ? new String[0] : names;
            return this;
        }

        HookSpec samsung() {
            this.samsungOnly = true;
            return this;
        }

        HookSpec sdk(int min, int max) {
            this.minSdk = min;
            this.maxSdk = max;
            return this;
        }

        HookSpec oneUi(int min, int max) {
            this.minOneUi = min;
            this.maxOneUi = max;
            return this;
        }
    }

    /** Every package this process has been loaded into, for the hot-reload pass. */
    private static final java.util.Map<String, LoadPackageParam> LOADED =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public void handleLoadPackage(LoadPackageParam loadPackageParam) {
        try {
            if (loadPackageParam != null && loadPackageParam.packageName != null) {
                LOADED.put(loadPackageParam.packageName, loadPackageParam);
            }
            handleLoadPackageInner(loadPackageParam);
        } catch (Throwable t) {
            XLog.error("main", "load failed (isolated)", t);
        }
    }

    /**
     * State that can legally cross a hot-reload generation boundary: every field
     * here is a JDK/Android boot type, never one of this module's classes (each
     * generation gets its own classloader, so our own types are not castable).
     */
    static Object[] snapshotLoads() {
        java.util.List<Object> out = new java.util.ArrayList<>();
        for (LoadPackageParam p : LOADED.values()) {
            out.add(new Object[]{p.packageName, p.processName, p.classLoader, p.appInfo});
        }
        return out.toArray();
    }

    /** How many packages this generation can re-install into. */
    static int loadCount() {
        return LOADED.size();
    }

    /** Rebuilds the load map in a new generation from {@link #snapshotLoads()}. */
    static void restoreLoads(Object saved) {
        if (!(saved instanceof Object[])) return;
        for (Object row : (Object[]) saved) {
            if (!(row instanceof Object[])) continue;
            Object[] r = (Object[]) row;
            try {
                LoadPackageParam p = new LoadPackageParam();
                p.packageName = (String) r[0];
                p.processName = (String) r[1];
                p.classLoader = (ClassLoader) r[2];
                p.appInfo = (android.content.pm.ApplicationInfo) r[3];
                if (p.packageName != null) LOADED.put(p.packageName, p);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Hot reload: every old hook handle has been dropped by the module, so the
     * same install pass runs again in the live process with the classloaders we
     * kept. This is what removes the SystemUI restart from the loop.
     */
    public static void reinstall() {
        INSTALLED.set(false);
        for (LoadPackageParam param : LOADED.values()) {
            try {
                handleLoadPackageInner(param);
            } catch (Throwable t) {
                XLog.error("hot-reload", "reinstall failed for " + param.packageName, t);
            }
        }
    }

    private static void handleLoadPackageInner(LoadPackageParam loadPackageParam) {
        if (loadPackageParam == null) return;

        String packageName = loadPackageParam.packageName;
        if (LauncherTweaks.isLauncher(packageName)) {
            handleLauncher(loadPackageParam);
            return;
        }
        if ("android".equals(packageName)) {
            handleSystemServer(loadPackageParam);
            return;
        }
        if (!SYSTEMUI.equals(packageName)) return;

        String processName = loadPackageParam.processName;
        if (processName != null && processName.indexOf(':') >= 0) {
            // SystemUI sub-processes (:samsung.faceservice, :volume, ...) do not
            // host the views we hook; running there only adds risk.
            return;
        }
        if (!INSTALLED.compareAndSet(false, true)) return;

        final ClassLoader classLoader = loadPackageParam.classLoader;
        final Context context = currentApplication(classLoader);
        // P3: give the structural resolver its context (dex path + cache) before
        // anything is looked up, so a moved class can be found from structure.
        Targets.attach(context);

        XLog.info("[PolyQon " + VERSION + "] SystemUI (" + processName + ") | " + DeviceProfile.describe());
        if (DeviceProfile.conservative()) {
            XLog.info("[PolyQon] profile outside Android 8-17 / One UI 1-8.5 — conservative mode "
                    + "(only class-gated hooks run)");
        }
        if (context == null) {
            XLog.once("context", "[PolyQon] no SystemUI context yet — settings tweaks deferred to Application.onCreate");
            deferGenericTweaks(classLoader);
        }

        List<HookSpec> specs = buildSpecs(classLoader, context);

        try { Probe.run(loadPackageParam.classLoader); } catch (Throwable ignored) {}
        StatusReport.note("module=" + VERSION + " (" + VERSION_CODE + ")");
        StatusReport.note("built=" + Build.STAMP);
        StatusReport.note("process=" + processName);

        CrashGuard.Decision guard = CrashGuard.evaluate();
        StatusReport.note("crash_guard=" + guard.describe());

        // Second safety net: pick up a 15 s countdown (and any app request) left
        // behind by a previous SystemUI process. Never throws.
        SafetyWatchdog.resume();

        if (!guard.allow) {
            XLog.info("[PolyQon] hooks skipped: " + guard.reason);
            for (HookSpec spec : specs) {
                StatusReport.record(spec.name, StatusReport.DISABLED, "crash guard: " + guard.reason);
            }
            flush(context, "load");
            return;
        }

        for (HookSpec spec : specs) {
            install(spec, classLoader);
        }
        reportCapabilities(classLoader, context);
        flush(context, "load");
    }

    /**
     * At handleLoadPackage time SystemUI's Application does not exist yet, so there
     * is no Context for the Settings writes behind HUD / network traffic / screen
     * timeout. Wait for the first Application.onCreate in this process and apply
     * them there instead of skipping the feature for the whole boot.
     */
    private static void deferGenericTweaks(final ClassLoader classLoader) {
        try {
            Xp.hookAllMethods(android.app.Application.class, "onCreate",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            try {
                                if (!(param.thisObject instanceof Context)) return;
                                Context late = (Context) param.thisObject;
                                String result = GenericTweaks.hook(classLoader, late);
                                StatusReport.record("generic",
                                        result == null ? StatusReport.INSTALLED : StatusReport.DISABLED,
                                        result == null ? "applied on Application.onCreate" : result);
                                // Last line wins in the app's parser.
                                StatusReport.note("cap: feature.generic=" + (result == null ? "yes" : "no"));
                                flush(late, "generic");
                            } catch (Throwable t) {
                                XLog.error("generic:late", "deferred generic tweaks failed", t);
                            }
                        }
                    });
            // Application.onCreate is only hooked on the base class, so an app
            // that overrides it (SystemUI does) never triggers it. Every process
            // goes through Instrumentation.callApplicationOnCreate, which hands
            // us the real Application — that is the reliable place to get a
            // Context after handleLoadPackage. (verified on a retail Fold 6,
            // 2026-11-19: generic was SKIPPED "no SystemUI context" for a whole
            // boot because of this.)
            Xp.hookAllMethods(android.app.Instrumentation.class, "callApplicationOnCreate",
                    new MethodHook(10000 /* XCallback.PRIORITY_HIGHEST */) {
                        private boolean done;

                        @Override
                        protected void afterHookedMethod(HookParam param) {
                            if (done) return;
                            try {
                                if (param.args.length < 1 || !(param.args[0] instanceof android.content.Context)) return;
                                done = true;
                                android.content.Context late = (android.content.Context) param.args[0];
                                // P3: a late context lets the resolver use SystemUI's own
                                // APK path instead of the known /system locations.
                                Targets.attach(late);
                                String result = GenericTweaks.hook(classLoader, late);
                                StatusReport.record("generic",
                                        result == null ? StatusReport.INSTALLED : StatusReport.DISABLED,
                                        result == null ? "applied on Instrumentation.callApplicationOnCreate" : result);
                                StatusReport.note("cap: feature.generic=" + (result == null ? "yes" : "no"));
                                flush(late, "generic");
                            } catch (Throwable t) {
                                XLog.error("generic:late2", "deferred generic tweaks failed", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XLog.error("generic:defer", "could not defer generic tweaks", t);
        }
    }

    private static void handleLauncher(LoadPackageParam loadPackageParam) {
        final Context context = currentApplication(loadPackageParam.classLoader);
        XLog.info("[PolyQon] launcher package detected: " + loadPackageParam.packageName);

        if (Config.hookDisabled("launcher")) {
            XLog.once("hook:launcher", "[PolyQon] launcher: disabled by disabled_hooks");
            return;
        }

        String reason;
        try {
            reason = LauncherTweaks.hook(loadPackageParam, context);
        } catch (Throwable t) {
            reason = "install failed: " + t;
            XLog.error("hook:launcher", "launcher hook failed", t);
        }

        try { Probe.run(loadPackageParam.classLoader); } catch (Throwable ignored) {}
        StatusReport.note("module=" + VERSION + " (" + VERSION_CODE + ")");
        // Build identity: the version string is reused across test builds, so the
        // installed APK's own timestamp is what tells testers which build is loaded.
        try {
            android.content.Context apkContext = context;
            if (apkContext == null) {
                // context is not always available this early; the process's own
                // Application still knows where its APK lives.
                Class<?> activityThread = Class.forName("android.app.ActivityThread");
                Object app = activityThread.getMethod("currentApplication").invoke(null);
                if (app instanceof android.content.Context) apkContext = (android.content.Context) app;
            }
            java.io.File apk = new java.io.File(apkContext.getPackageCodePath());
            StatusReport.note("apk_built=" + new java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(new java.util.Date(apk.lastModified())));
        } catch (Throwable ignored) {
        }
        StatusReport.note("process=" + loadPackageParam.processName);
        StatusReport.record("launcher", reason == null ? StatusReport.INSTALLED : StatusReport.SKIPPED, reason);
        flush(context, "launcher");
    }

    /**
     * system_server scope: Nice Catch (toasts/buzzes) and RegiStar (side key).
     * This only runs when the installer has added the module to the "android"
     * scope; otherwise the app's status file simply reports them skipped.
     */
    private static void handleSystemServer(LoadPackageParam lp) {
        final ClassLoader cl = lp.classLoader;
        java.util.List<HookSpec> specs = new java.util.ArrayList<>();
        specs.add(new HookSpec("nice_catch", new HookBody() {
            @Override
            public String install() {
                return NiceCatch.hook(cl);
            }
        }).classes("com.android.server.notification.NotificationManagerService"));
        specs.add(new HookSpec("foreground", new HookBody() {
            @Override
            public String install() {
                return Foreground.hook(cl, null);
            }
        }).classes("com.android.server.wm.ActivityTaskManagerService",
                "com.android.server.am.ActivityTaskManagerService"));
        specs.add(new HookSpec("registar", new HookBody() {
            @Override
            public String install() {
                return RegiStar.hook(cl);
            }
        }).classes("com.android.server.policy.PhoneWindowManager"));

        for (HookSpec spec : specs) install(spec, cl);
        StatusReport.note("process=" + lp.processName);
        flush(null, "system");
    }

    private static void flush(Context context, String phase) {
        try {
            String path = StatusReport.flush(context, phase);
            if (!path.isEmpty()) {
                XLog.info("[PolyQon] status file: " + path);
            } else {
                XLog.info("[PolyQon] status file not writable (tried /data/local/tmp and the SystemUI data dir)");
            }
        } catch (Throwable t) {
            XLog.error("status", "status file failed", t);
        }
    }

    private static List<HookSpec> buildSpecs(final ClassLoader classLoader, final Context context) {
        List<HookSpec> specs = new ArrayList<>();

        specs.add(new HookSpec("statusbar_clock", new HookBody() {
            @Override
            public String install() {
                return StatusBarClock.hook(classLoader);
            }
        }).samsung().classes(CLS_PSBCM, CLS_PSBVC, CLS_CLOCK_LEGACY, CLS_CLOCK_LEGACY_ALT));

        specs.add(new HookSpec("slider_gradient", new HookBody() {
            @Override
            public String install() {
                return SliderGradient.hook(classLoader);
            }
        }).samsung().classes("android.widget.SeekBar"));

        specs.add(new HookSpec("statusbar_icons", new HookBody() {
            @Override
            public String install() {
                return StatusBarIcons.hook(classLoader, context);
            }
        }).samsung().classes(CLS_PSBVC, CLS_PSBV));

        specs.add(new HookSpec("rro_engine", new HookBody() {
            @Override
            public String install() {
                return RroEngine.hook(context, classLoader);
            }
        }).samsung().classes(CLS_PSBVC, CLS_PSBV));

        specs.add(new HookSpec("lockscreen_clock", new HookBody() {
            @Override
            public String install() {
                return LockscreenClock.hook(classLoader);
            }
        }).samsung().classes(CLS_KEYGUARD_CLOCK, CLS_KEYGUARD_STATUS, CLS_KEYGUARD_CLOCK_NEW));

        specs.add(new HookSpec("transparency", new HookBody() {
            @Override
            public String install() {
                return Transparency.hook(classLoader);
            }
        }).classes(CLS_QSPANEL, CLS_SHADE, CLS_SHADE_OLD));

        specs.add(new HookSpec("sem_blur", new HookBody() {
            @Override
            public String install() {
                return SemBlur.hook(classLoader);
            }
        }).classes("android.view.SemBlurInfo$Builder"));

        specs.add(new HookSpec("battery", new HookBody() {
            @Override
            public String install() {
                return Battery.hook(classLoader);
            }
        }).samsung().classes(CLS_BATTERY));

        specs.add(new HookSpec("battery_style", new HookBody() {
            @Override
            public String install() {
                return BatteryStyles.hook(classLoader);
            }
        }).samsung().classes(CLS_BATTERY));

        specs.add(new HookSpec("statusbar_logo", new HookBody() {
            @Override
            public String install() {
                return StatusbarLogo.hook(classLoader);
            }
        }).samsung().classes(CLS_PSBV));

        specs.add(new HookSpec("qs_grid", new HookBody() {
            @Override
            public String install() {
                return QuickSettings.hook(classLoader, context);
            }
        }).samsung());

        specs.add(new HookSpec("volume_panel", new HookBody() {
            @Override
            public String install() {
                return ExpandedVolume.hook(classLoader, context);
            }
        }).samsung());

        specs.add(new HookSpec("volume_theme", new HookBody() {
            @Override
            public String install() {
                return VolumePanel.hook(classLoader, context);
            }
        }).samsung());

        specs.add(new HookSpec("sb_icon_pack", new HookBody() {
            @Override
            public String install() {
                return StatusBarIconPacks.hook(classLoader);
            }
        }).samsung());

        specs.add(new HookSpec("sb_icon_tint", new HookBody() {
            @Override
            public String install() {
                return StatusBarIconTint.hook(classLoader);
            }
        }).samsung());

        specs.add(new HookSpec("shade_tint", new HookBody() {
            @Override
            public String install() {
                return ShadeTint.hook(classLoader);
            }
        }).samsung());

        specs.add(new HookSpec("qs_theme", new HookBody() {
            @Override
            public String install() {
                return QuickPanelTheme.hook(classLoader, context);
            }
        }).samsung());

        specs.add(new HookSpec("qs_icon_tint", new HookBody() {
            @Override
            public String install() {
                return QsIconTint.hook(classLoader, context);
            }
        }).samsung().classes(CLS_RESOURCE_PICKER, CLS_QS_ICON_VIEW));

        specs.add(new HookSpec("qs_header_clock", new HookBody() {
            @Override
            public String install() {
                return QSHeaderClock.hook(classLoader);
            }
        }).classes(CLS_QS_HEADER_CLOCK).samsung());

        specs.add(new HookSpec("brightness_slider", new HookBody() {
            @Override
            public String install() {
                return BrightnessSlider.hook(classLoader);
            }
        }).classes(CLS_BRIGHTNESS_SLIDER).samsung());

        specs.add(new HookSpec("clock_face", new HookBody() {
            @Override
            public String install() {
                return ClockFace.hook(classLoader);
            }
        }).classes(CLS_CLOCK_TOWER).samsung());

        specs.add(new HookSpec("notif_history", new HookBody() {
            @Override
            public String install() {
                return NotifHistory.hook(classLoader);
            }
        }).classes(CLS_NOTIF_COLLECTION).samsung());

        specs.add(new HookSpec("notif_card", new HookBody() {
            @Override
            public String install() {
                return NotificationAppearance.hook(classLoader);
            }
        }).classes(CLS_NOTIF_BG));

        specs.add(new HookSpec("qs_tiles", new HookBody() {
            @Override
            public String install() {
                return QsTiles.hook(classLoader);
            }
        }).classes(CLS_QS_TILE_VIEW));

        // One UI 8.5: the grid is Compose, so the View-based hooks above see no
        // tiles at all. This is the path that actually recolours the pills there.
        specs.add(new HookSpec("qs_tiles_compose", new HookBody() {
            @Override
            public String install() {
                return QsComposeTiles.hook(classLoader);
            }
        }).classes(CLS_QS_TILE_COMPOSE).samsung());

        // One UI 7's grid has no column setting: it divides the panel width by a
        // cell width, so the count is steered there.
        specs.add(new HookSpec("qs_grid_7", new HookBody() {
            @Override
            public String install() {
                return QsGridOneUi7.hook(classLoader);
            }
        }).classes(CLS_QS_GRID_7).samsung());

        // One UI 7 and older: tiles are SecQSTileView/SecQSTileBaseView.
        specs.add(new HookSpec("compose_probe", new HookBody() {
            @Override
            public String install() {
                return ComposeProbe.hook(classLoader);
            }
        }));

        specs.add(new HookSpec("qs_tiles_7", new HookBody() {
            @Override
            public String install() {
                return QsTilesOneUi7.hook(classLoader);
            }
        }).classes(CLS_QS_TILE_7).samsung());

        specs.add(new HookSpec("icon_blacklist", new HookBody() {
            @Override
            public String install() {
                return StatusbarIconBlacklist.hook(classLoader, context);
            }
        }).samsung());

        specs.add(new HookSpec("network_4g", new HookBody() {
            @Override
            public String install() {
                return NetworkTweaks.hook(classLoader);
            }
        }).classes(CLS_MOBILE));

        specs.add(new HookSpec("generic", new HookBody() {
            @Override
            public String install() {
                return GenericTweaks.hook(classLoader, context);
            }
        }));

        // Live settings: the watcher that makes every other hook follow the
        // config file at once, the way a Samsung plugin behaves — no restart.
        specs.add(new HookSpec("clockface", new HookBody() {
            @Override
            public String install() {
                return AnalogueClock.hook(classLoader);
            }
        }).classes("com.android.systemui.shared.clocks.AnimatableClockView"));
        specs.add(new HookSpec("edgeguard", new HookBody() {
            @Override
            public String install() {
                return EdgeGuard.hook(classLoader);
            }
        }).classes("com.android.systemui.navigationbar.NavigationBarView",
                "com.android.systemui.navigationbar.views.NavigationBarView",
                "com.android.systemui.navigationbar.NavigationBar"));
        specs.add(new HookSpec("quickpull", new HookBody() {
            @Override
            public String install() {
                return QuickPull.hook(classLoader);
            }
        }).classes("com.android.systemui.statusbar.phone.PhoneStatusBarView",
                "com.android.systemui.statusbar.phone.PhoneStatusBarViewController",
                "com.android.systemui.statusbar.phone.StatusBarWindowView"));
        specs.add(new HookSpec("navstar", new HookBody() {
            @Override
            public String install() {
                return NavStar.hook(classLoader);
            }
        }).classes("com.android.systemui.navigationbar.NavigationBarView",
                "com.android.systemui.navigationbar.views.NavigationBarView",
                "com.android.systemui.navigationbar.NavigationBar"));
        specs.add(new HookSpec("live_settings", new HookBody() {
            @Override
            public String install() {
                Live.onConfig("startup", new Runnable() {
                    @Override
                    public void run() {
                        XLog.once("live:applied", "[PolyQon] settings applied live (no restart)");
                    }
                });
                return null;
            }
        }));

        return specs;
    }

    /**
     * Records which optional SystemUI surfaces exist on this build. The hook list
     * already says what ran; this says what the ROM actually offers, so a
     * "skipped" line can be told apart from "this build cannot do it at all".
     */
    private static void reportCapabilities(ClassLoader classLoader, Context context) {
        cap(classLoader, "clock.oneui7", CLS_PSBCM);
        cap(classLoader, "clock.oneui85", CLS_PSBVC);
        cap(classLoader, "clock.legacy", CLS_CLOCK_LEGACY);
        cap(classLoader, "keyguard.animatable", CLS_KEYGUARD_CLOCK_NEW);
        cap(classLoader, "qs.picker", CLS_RESOURCE_PICKER);
        cap(classLoader, "qs.tileview", CLS_QS_TILE_VIEW);
        cap(classLoader, "qs.tileview.bg", CLS_QS_TILE_VIEW, "getBackgroundColorForState");
        cap(classLoader, "qs.tileview.label", CLS_QS_TILE_VIEW, "getLabelColorForState");
        cap(classLoader, "qs.tilecompose", CLS_QS_TILE_COMPOSE);
        cap(classLoader, "qs.tilecompose.colors", CLS_QS_TILE_COMPOSE, "getColorForState");
        cap(classLoader, "qs.headerclock", CLS_QS_HEADER_CLOCK);
        cap(classLoader, "brightness.slider", CLS_BRIGHTNESS_SLIDER);
        cap(classLoader, "notif.background", CLS_NOTIF_BG);
        cap(classLoader, "notif.setTint", CLS_NOTIF_BG, "setTint");
        cap(classLoader, "notif.setRadius", CLS_NOTIF_BG, "setRadius");
        cap(classLoader, "notif.setCustomBackground", CLS_NOTIF_BG, "setCustomBackground");
        reportFeatures(classLoader, context);
    }

    /**
     * Feature-level capability, one line per group of controls in the app.
     *
     * <p>A hook being skipped because its key is empty means "off"; a feature being
     * absent means "this ROM cannot do it". The app hides the controls of the
     * second kind instead of offering a button that does nothing, which is the
     * difference between a missing feature and a dead one.
     */
    private static void reportFeatures(ClassLoader classLoader, Context context) {
        // The platform flag the app hides Samsung-only controls with
        // (DeviceProfile is the one platform truth in this process).
        StatusReport.note("cap: feature.samsung=" + (DeviceProfile.SAMSUNG ? "yes" : "no"));
        feature(classLoader, "clock", CLS_PSBCM, CLS_PSBVC, CLS_CLOCK_LEGACY, CLS_CLOCK_LEGACY_ALT);
        feature(classLoader, "clock_face", CLS_CLOCK_TOWER);
        feature(classLoader, "battery", CLS_BATTERY);
        feature(classLoader, "lockscreen_clock",
                CLS_KEYGUARD_CLOCK, CLS_KEYGUARD_STATUS, CLS_KEYGUARD_CLOCK_NEW);
        feature(classLoader, "qs_tiles", CLS_QS_TILE_VIEW, CLS_QS_TILE_7, CLS_QS_TILE_COMMON);
        feature(classLoader, "qs_grid", CLS_QSPANEL);
        feature(classLoader, "qs_header_clock", CLS_QS_HEADER_CLOCK);
        feature(classLoader, "brightness", CLS_BRIGHTNESS_SLIDER);
        feature(classLoader, "shade", CLS_SHADE, CLS_SHADE_OLD);
        feature(classLoader, "notif_history", CLS_NOTIF_COLLECTION);
        // Colour is only offered when the ROM has a setter, or when the experimental
        // One UI 7 draw path was explicitly enabled.
        featureMethod(classLoader, "notif_card_color", CLS_NOTIF_BG, "setTint");
        featureMethod(classLoader, "notif_card_radius", CLS_NOTIF_BG, "setRadius");
        featureResolved(classLoader, "volume_panel", Targets.VOLUME_DIALOG,
                CLS_VOLUME_DIALOG, CLS_VOLUME_DIALOG_SEC);
        feature(classLoader, "network_4g", CLS_MOBILE);
        feature(classLoader, "statusbar_icons", CLS_ICON_CONTROLLER, CLS_ICON_MANAGER);
        feature(classLoader, "statusbar_logo", CLS_PSBV, CLS_PSBVC);
        // API 102 has no resource hooks, and AOSP 16 shell fabricate accepts only
        // colour/string/drawable (OverlayManagerShellCommand TYPE_MAP), so the dimen
        // and integer family needs a compiled RRO APK. Report it honestly instead of
        // leaving controls that silently do nothing.
        StatusReport.note("cap: feature.resources=no");
        StatusReport.note("cap: feature.generic=" + (context != null ? "yes" : "no"));
    }

    /** yes only when the class exists AND declares that method. */
    private static void featureMethod(ClassLoader classLoader, String name, String className, String method) {
        boolean present = false;
        try {
            Class<?> type = Compat.findClass(classLoader, className);
            present = type != null && Compat.declares(type, method);
        } catch (Throwable ignored) {
        }
        StatusReport.note("cap: feature." + name + "=" + (present ? "yes" : "no"));
    }

    /** yes when the structural target resolves or a fixed class exists. */
    private static void featureResolved(ClassLoader classLoader, String name, String target,
                                        String... classNames) {
        boolean present = false;
        try {
            present = Targets.resolve(classLoader, target) != null;
        } catch (Throwable ignored) {
        }
        if (!present) {
            for (String className : classNames) {
                try {
                    if (Compat.findClass(classLoader, className) != null) {
                        present = true;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        StatusReport.note("cap: feature." + name + "=" + (present ? "yes" : "no"));
    }

    /** yes when any of the classes exists — a feature usually has per-ROM variants. */
    private static void feature(ClassLoader classLoader, String name, String... classNames) {
        boolean present = false;
        String found = "";
        for (String className : classNames) {
            try {
                if (Compat.findClass(classLoader, className) != null) {
                    present = true;
                    found = className;
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        StatusReport.note("cap: feature." + name + "=" + (present ? "yes" : "no")
                + (present && found.isEmpty() ? "" : ""));
    }

    private static void cap(ClassLoader classLoader, String name, String className) {
        try {
            boolean present = Compat.findClass(classLoader, className) != null;
            StatusReport.note("cap: " + name + "=" + (present ? "yes" : "no"));
        } catch (Throwable t) {
            StatusReport.note("cap: " + name + "=error");
        }
    }

    private static void cap(ClassLoader classLoader, String name, String className, String method) {
        try {
            Class<?> type = Compat.findClass(classLoader, className);
            boolean present = type != null && Compat.declares(type, method);
            StatusReport.note("cap: " + name + "=" + (present ? "yes" : "no"));
        } catch (Throwable t) {
            StatusReport.note("cap: " + name + "=error");
        }
    }

    private static void install(HookSpec spec, ClassLoader classLoader) {
        String key = "hook:" + spec.name;

        if (Config.hookDisabled(spec.name)) {
            StatusReport.record(spec.name, StatusReport.DISABLED, "disabled_hooks");
            XLog.once(key, "[PolyQon] " + spec.name + ": disabled by disabled_hooks");
            return;
        }

        String gate = gate(spec, classLoader);
        if (gate != null) {
            StatusReport.record(spec.name, StatusReport.SKIPPED, gate);
            XLog.once(key, "[PolyQon] " + spec.name + ": skipped — " + gate);
            return;
        }

        try {
            String reason = spec.body.install();
            if (reason == null) {
                StatusReport.record(spec.name, StatusReport.INSTALLED, "");
                XLog.once(key, "[PolyQon] " + spec.name + ": installed");
            } else {
                StatusReport.record(spec.name, StatusReport.SKIPPED, reason);
                XLog.once(key, "[PolyQon] " + spec.name + ": skipped — " + reason);
            }
        } catch (Throwable t) {
            StatusReport.record(spec.name, StatusReport.FAILED, String.valueOf(t));
            XLog.error(key, spec.name + " install failed", t);
        }
    }

    /** @return null when the hook may run, otherwise the reason it is skipped. */
    private static String gate(HookSpec spec, ClassLoader classLoader) {
        try {
            if (spec.samsungOnly && !DeviceProfile.SAMSUNG) {
                return "non-Samsung device";
            }
            if (spec.minSdk > 0 && DeviceProfile.SDK > 0 && DeviceProfile.SDK < spec.minSdk) {
                return "needs Android SDK >= " + spec.minSdk + " (device sdk " + DeviceProfile.SDK + ")";
            }
            if (spec.maxSdk > 0 && DeviceProfile.SDK > spec.maxSdk) {
                return "Android " + DeviceProfile.RELEASE + " (sdk " + DeviceProfile.SDK
                        + ") newer than supported (<= " + spec.maxSdk + ")";
            }
            if (spec.minOneUi > 0 && DeviceProfile.ONE_UI > 0 && DeviceProfile.ONE_UI < spec.minOneUi) {
                return "needs One UI >= " + DeviceProfile.label(spec.minOneUi)
                        + " (device " + DeviceProfile.ONE_UI_LABEL + ")";
            }
            if (spec.maxOneUi > 0 && DeviceProfile.ONE_UI > 0 && DeviceProfile.ONE_UI > spec.maxOneUi) {
                return "One UI " + DeviceProfile.ONE_UI_LABEL
                        + " newer than supported (<= " + DeviceProfile.label(spec.maxOneUi) + ")";
            }
            if (spec.anyClasses.length > 0 && Compat.firstClass(classLoader, spec.anyClasses) == null) {
                return Compat.missingClasses(spec.anyClasses);
            }
            return null;
        } catch (Throwable t) {
            // A broken gate must never disable a hook: let the hook's own
            // class checks decide.
            XLog.error("gate:" + spec.name, "gate check failed (fail open)", t);
            return null;
        }
    }

    private static Context currentApplication(ClassLoader classLoader) {
        try {
            Class<?> activityThread = Helpers.findClass("android.app.ActivityThread", classLoader);
            Object application = Helpers.callStaticMethod(activityThread, "currentApplication", new Object[0]);
            return application instanceof Context ? (Context) application : null;
        } catch (Throwable t) {
            XLog.error("context", "currentApplication failed", t);
            return null;
        }
    }
}
