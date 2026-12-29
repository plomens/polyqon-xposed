// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed;

import com.polyqon.xposed.xp.Helpers;
import com.polyqon.xposed.xp.LoadPackageParam;
import com.polyqon.xposed.xp.Xp;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * The module's entry point on libxposed API 102.
 *
 * <p>Registration is resource-based ({@code META-INF/xposed/java_init.list} +
 * {@code module.prop}), not manifest meta-data, and there is no
 * {@code de.robv.android.xposed.*} class anywhere in the APK. The hook bodies
 * live in {@link MainHook} unchanged; this class supplies the interface, the
 * per-package call and the hot-reload path.
 *
 * <p>Hot reload is what makes iterating safe on a phone in use: the framework
 * loads the new code, we unhook every old handle and re-run the same install
 * pass in the live process, so a hook change no longer needs a full
 * SystemUI restart.
 */
public final class PolyQonModule extends XposedModule {


    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        try {
            // Bind the configuration transport before any hook can read a key:
            // the remote store is the source, the file is the one-release
            // fallback. See Prefs.
            Prefs.attach(this);
            // The SystemUI process hosts the engine executor: it is the only
            // process whose privileges (overlay API, secure settings, its own
            // data dir) the provider cannot get for itself on Android 16.
            Xp.install(this);
            XLog.info("[PolyQon " + MainHook.VERSION + "] module loaded (lib API "
                    + getApiVersion() + ", framework " + getFrameworkName() + " "
                    + getFrameworkVersion() + ") in " + param.getProcessName()
                    + ", config=" + (Config.store().isEmpty() ? "(defaults)" : Config.store()));
        } catch (Throwable t) {
            XLog.error("module-loaded", "onModuleLoaded failed", t);
        }
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        try {
            LoadPackageParam load = new LoadPackageParam();
            load.packageName = param.getPackageName();
            load.classLoader = param.getDefaultClassLoader();
            load.appInfo = param.getApplicationInfo();
            load.isFirstPackage = param.isFirstPackage();
            load.processName = currentProcessName();
            new MainHook().handleLoadPackage(load);
        } catch (Throwable t) {
            XLog.error("package-loaded", "onPackageLoaded failed", t);
        }
    }

    @Override
    public boolean onHotReloading(XposedModuleInterface.HotReloadingParam param) {
        try {
            // Only boot types survive the generation swap, so the module's load
            // map is flattened to {packageName, processName, classLoader, appInfo}.
            java.util.HashMap<String, Object> state = new java.util.HashMap<>();
            state.put("loads", MainHook.snapshotLoads());
            param.setSavedInstanceState(state);
            XLog.info("[PolyQon] hot reload starting (api " + getApiVersion()
                    + ", " + Xp.count() + " handle(s) in this generation)");
        } catch (Throwable t) {
            XLog.error("hot-reloading", "could not save state", t);
        }
        return true;
    }

    @Override
    public void onHotReloaded(XposedModuleInterface.HotReloadedParam param) {
        try {
            // The interface is attached to this generation; the previous one is
            // frozen, so its handles must be released explicitly before we
            // install the new code, or both generations would stay hooked.
            // The preferences binding goes with it: the old generation's store
            // is frozen too, so re-attach before anything reads a key.
            Prefs.attach(this);
            Xp.install(this);
            Object saved = param.getSavedInstanceState();
            if (saved instanceof java.util.Map) {
                MainHook.restoreLoads(((java.util.Map<?, ?>) saved).get("loads"));
            }
            if (MainHook.loadCount() == 0) {
                // Never trade working old hooks for nothing: if the previous
                // generation never saw a package load there is no classloader to
                // re-hook with, so keep it alive and say so.
                XLog.info("[PolyQon] hot reload: no classloader to re-install with — "
                        + "previous generation kept, restart SystemUI for the new code");
                return;
            }
            int dropped = 0;
            for (Object handle : param.getOldHookHandles()) {
                try {
                    ((io.github.libxposed.api.XposedInterface.HookHandle) handle).unhook();
                    dropped++;
                } catch (Throwable ignored) {
                }
            }
            MainHook.reinstall();
            XLog.info("[PolyQon] hot reload done: " + dropped + " old handle(s) released, "
                    + Xp.count() + " handle(s) live");
        } catch (Throwable t) {
            XLog.error("hot-reloaded", "hot reload failed", t);
        }
    }

    /**
     * API 102 does not pass the process name, and MainHook must not hook
     * SystemUI's {@code :faceservice}/{@code :volume} sub-processes. Read it the
     * way the framework does; a null answer simply skips the sub-process filter.
     */
    private static String currentProcessName() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object name = Helpers.callStaticMethod(activityThread, "currentProcessName");
            return name instanceof String ? (String) name : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
