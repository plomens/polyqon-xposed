// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

/**
 * Resource-hook parameter, kept so the four resource classes still compile
 * while their feature moves to the RRO engine. API 102 never calls them.
 */
public final class InitPackageResourcesParam {

    public final XResources res = new XResources();
    public String packageName;
}
