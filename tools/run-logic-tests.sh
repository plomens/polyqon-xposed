#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# Compiles the module's pure logic against the same sources the APK uses and runs
# tools/LogicTest.java on the desktop JVM. No device needed.
set -euo pipefail
cd "$(dirname "$0")/.."
SDK="${ANDROID_HOME:-/usr/lib/android-sdk}"
PLATFORM="$SDK/platforms/android-34/android.jar"
OUT="${HOME}/.cache/polyqon-tmp/logic"
rm -rf "$OUT" && mkdir -p "$OUT"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
LIBS="$HERE/libs/api-102.0.0.jar:$HERE/libs/service-102.0.0.jar"
# The structural resolver (P3) is compiled against DexKit and its two runtime
# dependencies even when the APK ships without them (WITH_DEXKIT=0), so the same
# classpath build.sh uses is used here.
COMPAT_LIBS="$LIBS:$HERE/libs/dexkit-2.0.2-classes.jar:$HERE/libs/kotlin-stdlib-1.5.0.jar:$HERE/libs/flatbuffers-java-23.5.26.jar"
javac --release 17 -Xlint:-options -cp "$PLATFORM:$COMPAT_LIBS" -d "$OUT" \
  $(find src stubs -name '*.java') tools/LogicTest.java
java -cp "$OUT:$PLATFORM:$COMPAT_LIBS" com.polyqon.xposed.LogicTest
