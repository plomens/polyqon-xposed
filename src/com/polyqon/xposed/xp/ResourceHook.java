// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

/**
 * Resource-hook entry, kept for the four classes that used to implement the
 * legacy callback. API 102 has no resource phase, so nothing calls these until
 * the RRO engine replaces them.
 */
public interface ResourceHook {
    void handleInitPackageResources(InitPackageResourcesParam param);
}
