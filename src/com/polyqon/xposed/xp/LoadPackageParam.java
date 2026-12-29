// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

/** What {@code MainHook} needs from a package load, in the modern API's terms. */
public final class LoadPackageParam {

    public String packageName;
    public String processName;
    public ClassLoader classLoader;
    public android.content.pm.ApplicationInfo appInfo;
    public boolean isFirstPackage;
}
