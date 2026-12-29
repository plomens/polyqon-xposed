// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

/** Package-load entry, shaped like the legacy interface the hook code uses. */
public interface LoadHook {
    void handleLoadPackage(LoadPackageParam param);
}
