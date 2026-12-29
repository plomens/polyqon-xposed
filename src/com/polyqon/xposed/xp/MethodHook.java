// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

import io.github.libxposed.api.XposedInterface;

/**
 * Before/after hook shape the module's ~150 call sites were written against,
 * implemented on top of the API 102 interceptor chain.
 *
 * <p>Semantics are exactly the legacy ones: {@code setResult} in
 * {@code before} skips the original, {@code setResult} in {@code after}
 * replaces its result, and an exception thrown by either callback is logged
 * and swallowed so the host call proceeds.
 */
public abstract class MethodHook implements XposedInterface.Hooker {

    private final int priority;

    protected MethodHook() {
        this(XposedInterface.PRIORITY_DEFAULT);
    }

    protected MethodHook(int priority) {
        this.priority = priority;
    }

    public final int priority() {
        return priority;
    }

    protected void beforeHookedMethod(HookParam param) throws Throwable {
    }

    protected void afterHookedMethod(HookParam param) throws Throwable {
    }

    @Override
    public final Object intercept(XposedInterface.Chain chain) throws Throwable {
        HookParam param = new HookParam(
                chain.getExecutable(), chain.getThisObject(), chain.getArgs().toArray());
        try {
            beforeHookedMethod(param);
        } catch (Throwable t) {
            Xp.log("before hook failed: " + chain.getExecutable(), t);
        }
        if (param.isResultSet()) {
            return param.getResult();
        }
        Object result = chain.proceed(param.getArgs());
        param.setResultInternal(result);
        try {
            afterHookedMethod(param);
        } catch (Throwable t) {
            Xp.log("after hook failed: " + chain.getExecutable(), t);
        }
        return param.getResult();
    }
}
