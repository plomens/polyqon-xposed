// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.xp;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;

/** The per-call state the hook classes read: {@code thisObject}, {@code args}, result. */
public final class HookParam {

    private final Executable executable;
    /** Legacy-compatible public fields: the hook classes read these directly. */
    public final Object thisObject;
    public final java.lang.reflect.Method method;
    public Object[] args;
    private Object result;
    private boolean resultSet;
    private Throwable throwable;

    HookParam(Executable executable, Object thisObject, Object[] args) {
        this.executable = executable;
        this.thisObject = thisObject;
        this.method = executable instanceof Method ? (Method) executable : null;
        this.args = args == null ? new Object[0] : args;
    }

    public Executable getExecutable() {
        return executable;
    }

    /** Null for constructors, as in the legacy API. */
    public Method getMethod() {
        return executable instanceof Method ? (Method) executable : null;
    }

    public Object getThisObject() {
        return thisObject;
    }

    public Object[] getArgs() {
        return args;
    }

    public Object getResult() {
        return result;
    }

    public void setResult(Object value) {
        this.result = value;
        this.resultSet = true;
    }

    /** Set by the adapter after the original ran; not "overridden". */
    void setResultInternal(Object value) {
        this.result = value;
        this.resultSet = true;
    }

    public boolean isResultSet() {
        return resultSet;
    }

    public Throwable getThrowable() {
        return throwable;
    }

    public boolean hasThrowable() {
        return throwable != null;
    }

    public void setThrowable(Throwable value) {
        this.throwable = value;
    }
}
