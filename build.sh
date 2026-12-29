#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

set -euo pipefail

# PolyQon Xposed build:
#   javac -> d8 -> replace classes.dex -> zipalign -> apksigner -> verify
#
# Version comes from the VERSION file next to this script. Requires Android SDK
# build-tools 37.0.0 and platform android-34.
# Provide POLYQON_KEYSTORE (path to the signing keystore); the certificate
# SHA-256 must be a8b70790893db34e0088d623d533ee97cda141733c5323d22bb5f2908359ce88.

SDK="${ANDROID_HOME:-/usr/lib/android-sdk}"
ROOT="$(cd "$(dirname "$0")" && pwd)"
BT="$SDK/build-tools/37.0.0"
PLATFORM="$SDK/platforms/android-37/android.jar"
KS="${POLYQON_KEYSTORE:-keystore.properties}"
[ -f "$KS" ] || { echo "missing keystore: set POLYQON_KEYSTORE or provide keystore.properties" >&2; exit 1; }
KS_PASS="${POLYQON_KS_PASS:-}"
if [ -z "$KS_PASS" ] && [ -f "$HOME/.config/polyqon/keystore.pass" ]; then
  KS_PASS="$(cat "$HOME/.config/polyqon/keystore.pass")"
fi
[ -n "$KS_PASS" ] || { echo "missing signing password: set POLYQON_KS_PASS or ~/.config/polyqon/keystore.pass" >&2; exit 1; }
KEY_ALIAS="polyqon"
CERT_SHA256="a8b70790893db34e0088d623d533ee97cda141733c5323d22bb5f2908359ce88"

VERSION_FILE="$(dirname "$0")/VERSION"
VERSION="$(sed -n '1p' "$VERSION_FILE")"
VERSION_CODE="$(sed -n '2p' "$VERSION_FILE")"
[ -n "$VERSION" ] && [ -n "$VERSION_CODE" ] || {
  echo "no version: put name and code on two lines in $VERSION_FILE" >&2; exit 1; }
MIN_SDK="26"
# Compile-time only: the libxposed API is provided by the framework at runtime.
API_JAR="libs/api-102.0.0.jar"
# Compile-time AND runtime: the module APK hosts its own ConfigProvider, which
# speaks the IXposedService binder protocol, so the service classes must ship
# inside classes.dex (they are ours to bundle; the framework does not provide
# them). Hashes are in libs/CHECKSUMS.
SERVICE_JAR="libs/service-102.0.0.jar"
# The libxposed service classes the module app process needs at runtime (it is not a
# hooked process, so the framework's copy is not on its classpath). Extracted once from
# the framework dex installed on the phone (vector.dex) with baksmali/smali; see
# libs/CHECKSUMS for the provenance line and hash.
SERVICE_RUNTIME_DEX="libs/libxposed-service-runtime.dex"
LIBS="$API_JAR:$SERVICE_JAR"
# P3 structural resolver. DexKit parses SystemUI's dex with libdexkit.so to match
# classes by superclass + surviving members, i.e. without a fixed class name.
#   * the jar is kotlin+flatbuffers code: its POM declares kotlin-stdlib:1.5.0 and
#     flatbuffers-java:23.5.26 as runtime dependencies, and classes.jar ships
#     neither, so both travel with the module;
#   * the native library ships per ABI. Only arm64-v8a is packaged: the retail
#     Fold 6 (q6q) and every current Samsung flagship is 64-bit only, and the
#     module checks Process.is64Bit() before loading.
# WITH_DEXKIT=0 builds without the dex inputs and without lib/ — the resolver then
# uses its native-free DexFile tier only, and the module is still loadable.
DEXKIT_JAR="libs/dexkit-2.0.2-classes.jar"
DEXKIT_DEPS="libs/kotlin-stdlib-1.5.0.jar:libs/flatbuffers-java-23.5.26.jar"
DEXKIT_SO="libs/arm64-v8a/libdexkit.so"
WITH_DEXKIT="${WITH_DEXKIT:-1}"
# Compile-time only for these two: the resolver's code is compiled against the
# jar even when WITH_DEXKIT=0, and is only *reached* when the native library and
# the runtime jars are packaged.
COMPAT_LIBS="$LIBS:$DEXKIT_JAR:$DEXKIT_DEPS"
# The base is the manifest/resources shell for this exact version; deriving it from
# VERSION means a bump can never ship an old manifest (it failed with "versionCode is
# not 147" on 2026-11-20). The base is rebuilt on demand if missing.
BASE_APK="polyqon-xposed-base-${VERSION}.apk"
OUT_APK="polyqon-xposed-${VERSION}.apk"

cd "$(dirname "$0")"

for tool in javac "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$BT/aapt2" "$BT/dexdump"; do
  command -v "$tool" >/dev/null 2>&1 || { echo "missing tool: $tool" >&2; exit 1; }
done
if [ ! -f "$BASE_APK" ] || [ "$BASE_APK" -ot base/AndroidManifest.xml ] || [ "$BASE_APK" -ot base/build-base.sh ]; then
  echo "[0/7] base apk for $VERSION missing or older than its manifest — building it"
  bash "$(dirname "$0")/base/build-base.sh" "$VERSION" "$VERSION_CODE" >/dev/null || {
    echo "failed to build base apk for $VERSION" >&2; exit 1; }
fi
[ -f "$API_JAR" ] || { echo "missing libxposed api jar: $API_JAR" >&2; exit 1; }
[ -f "$SERVICE_JAR" ] || { echo "missing libxposed service jar: $SERVICE_JAR" >&2; exit 1; }
[ -f "$DEXKIT_JAR" ] || { echo "missing dexkit jar: $DEXKIT_JAR (see libs/CHECKSUMS)" >&2; exit 1; }
if [ "$WITH_DEXKIT" = "1" ]; then
  for dep in ${DEXKIT_DEPS//:/ }; do
    [ -f "$dep" ] || { echo "missing DexKit runtime dependency: $dep (see libs/CHECKSUMS)" >&2; exit 1; }
  done
  [ -f "$DEXKIT_SO" ] || { echo "missing $DEXKIT_SO — DexKit cannot parse on arm64 without it" >&2; exit 1; }
  # The packaged .so must be aarch64; a wrong artefact would only fail on the phone.
  if command -v readelf >/dev/null 2>&1; then
    readelf -h "$DEXKIT_SO" | grep -q 'AArch64' || {
      echo "ERROR: $DEXKIT_SO is not an AArch64 shared object" >&2
      readelf -h "$DEXKIT_SO" | grep -E 'Class|Machine' >&2
      exit 1; }
  fi
fi
[ "${SKIP_SIGN:-0}" = "1" ] || [ -f "$KS" ] || { echo "missing keystore: $KS" >&2; exit 1; }

rm -rf classes dex
mkdir -p classes dex

# Build identity, generated here so the installed module can say exactly which
# build it is: the version string is deliberately stable between test builds, so
# without this two different test APKs both report 0.3.9.
# Reproducible identity: the stamp comes from SOURCE_DATE_EPOCH (or an explicit
# POLYQON_BUILD_STAMP) so the same sources produce the same APK. A wall-clock
# stamp made three different binaries out of one 0.9.78.
if [ -n "${POLYQON_BUILD_STAMP:-}" ]; then
  BUILD_STAMP="$POLYQON_BUILD_STAMP"
elif [ -n "${SOURCE_DATE_EPOCH:-}" ]; then
  BUILD_STAMP="$(date -u -d "@$SOURCE_DATE_EPOCH" +%Y-%m-%dT%H:%M:%SZ)"
else
  BUILD_STAMP="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
fi

cat > src/com/polyqon/xposed/Build.java <<JAVA
// SPDX-License-Identifier: GPL-3.0-or-later
// Produced by the build — do not edit.
package com.polyqon.xposed;

final class Build {
    static final String STAMP = "$BUILD_STAMP";
    static final String VERSION = "$VERSION";
    static final int VERSION_CODE = $VERSION_CODE;

    private Build() {
    }
}
JAVA

# Pure-logic regression tests first: they run in ~2 s and catch a broken pattern
# or parser before an APK is produced.
if [ -x tools/run-logic-tests.sh ] && [ "${SKIP_LOGIC_TESTS:-0}" != "1" ]; then
  echo "[0/7] logic tests"
  ./tools/run-logic-tests.sh >/dev/null || { echo "ERROR: logic tests failed" >&2; exit 1; }
  ./tools/check-patterns.sh >/dev/null || { echo "ERROR: pattern checks failed" >&2; exit 1; }
fi

echo "[1/7] javac (release 17, platform android-35)"
javac --release 17 -Xlint:-options -cp "$PLATFORM:$COMPAT_LIBS" -d classes \
  $(find src stubs -name '*.java')

# Never package the Xposed API: Vector/LSPosed reject modules that compile
# de.robv.android.xposed.* into the APK, and android.content.res.XResources is
# part of the same framework API (the real class lives in the boot classpath).
rm -rf classes/de/robv classes/android/content/res

# DexKit is instantiated in-process, so its classes (and its two runtime
# dependencies) must be *defined* in classes.dex, not merely referenced on the
# compile classpath. WITH_DEXKIT=0 leaves this empty and ships no lib/.
DEXKIT_INPUTS=""
if [ "$WITH_DEXKIT" = "1" ]; then
  DEXKIT_INPUTS="$DEXKIT_JAR $(echo "$DEXKIT_DEPS" | tr ':' ' ')"
fi

echo "[2/7] d8 (min-api $MIN_SDK)"
# The service jar is a dex *input*: javac never emits classes it only reads from
# a classpath jar, so without this the provider would be shipped without
# XposedProvider/XposedService and fail with NoClassDefFoundError at first call.
# The api jar is never an input — the framework provides those classes.
"$BT/d8" --min-api "$MIN_SDK" --lib "$PLATFORM" --lib "$API_JAR" --output dex \
  "$SERVICE_JAR" "$SERVICE_RUNTIME_DEX" $DEXKIT_INPUTS $(find classes -name '*.class')

echo "[3/7] package (replace classes.dex in $BASE_APK)"
# Pin the dex timestamp so two builds of the same sources produce the same APK
# bytes (and therefore the same SHA256 in the release notes).
touch -t 202601010000.00 dex/classes.dex
cp "$BASE_APK" polyqon-xposed-unsigned.apk
APK_ABS="$PWD/polyqon-xposed-unsigned.apk"
TZ=UTC zip -q -j polyqon-xposed-unsigned.apk dex/classes.dex
# GPL-3.0 requires the licence to travel with the binary.
TZ=UTC touch -t 202601010000.00 LICENSE
TZ=UTC zip -q -j polyqon-xposed-unsigned.apk LICENSE

# Native library for the DexKit tier. A module APK's lib/ is never on SystemUI's
# native search path: the platform extracts libs only for the app process that
# owns the APK, so android:extractNativeLibs is irrelevant to the hook process.
# The module therefore extracts libdexkit.so from its own APK into SystemUI's code
# cache at runtime and System.load()s it by absolute path (DexKitEngine). Kept
# compressed on purpose: it is read back through ZipFile, not mmap'd from the APK.
if [ "$WITH_DEXKIT" = "1" ]; then
  mkdir -p dex/lib/arm64-v8a
  cp "$DEXKIT_SO" dex/lib/arm64-v8a/libdexkit.so
  # Same pin as the dex: a copied .so keeps its own mtime and would re-stamp the zip.
  TZ=UTC touch -t 202601010000.00 dex/lib/arm64-v8a/libdexkit.so
  ( cd dex && TZ=UTC zip -q -X "$APK_ABS" lib/arm64-v8a/libdexkit.so )
fi

echo "[4/7] align"
"$BT/zipalign" -f 4 polyqon-xposed-unsigned.apk polyqon-xposed-aligned.apk

if [ "${SKIP_SIGN:-0}" = "1" ]; then
  cp polyqon-xposed-aligned.apk "$OUT_APK"
  echo "[5/7] sign skipped (SKIP_SIGN=1)"
else
echo "[5/7] sign"
"$BT/apksigner" sign \
  --ks "$KS" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --out "$OUT_APK" \
  polyqon-xposed-aligned.apk
fi

if [ "${SKIP_SIGN:-0}" = "1" ]; then
  echo "[6/7] signature check skipped (unsigned build)"
else
echo "[6/7] verify signature"
"$BT/apksigner" verify --print-certs "$OUT_APK" > dex/signature.txt 2>/dev/null
grep -q "$CERT_SHA256" dex/signature.txt || {
  echo "ERROR: APK is not signed with the PolyQon certificate" >&2
  cat dex/signature.txt >&2
  exit 1
}
grep -E 'Signer|SHA-256' dex/signature.txt | head -4
fi

echo "[7/7] verify manifest + dex"
"$BT/aapt2" dump badging "$OUT_APK" > dex/badging.txt
grep -q "versionCode='$VERSION_CODE'" dex/badging.txt || { echo "ERROR: versionCode is not $VERSION_CODE" >&2; exit 1; }
grep -q "versionName='$VERSION'" dex/badging.txt || { echo "ERROR: versionName is not $VERSION" >&2; exit 1; }
grep -q "minSdkVersion:'$MIN_SDK'" dex/badging.txt || { echo "ERROR: minSdkVersion is not $MIN_SDK" >&2; exit 1; }

# Config transport (P2): the module APK must carry both providers, or the remote
# store can neither be written (ConfigProvider) nor bound (XposedProvider).
# Checked here because the base APK is a build input: a stale base would ship
# without them and the failure would only appear on the phone as "service
# unavailable" plus a silent fall back to the file.
"$BT/aapt2" dump xmltree "$OUT_APK" --file AndroidManifest.xml > dex/manifest.txt
for authority in com.polyqon.xposed.XposedService com.polyqon.xposed.prefs; do
  grep -Fq "$authority" dex/manifest.txt || {
    echo "ERROR: provider authority $authority missing from the APK — stale base apk, delete $BASE_APK and rebuild" >&2
    exit 1; }
done

# Modern API registration: META-INF/xposed/{module.prop,java_init.list,scope.list}
# is what makes Vector/LSPosed load the APK. Missing any of them is the modern
# equivalent of a stale apk_path: the module silently never loads.
#
# The listing is captured once and matched with a here-string: `unzip -l | grep -q`
# looks equivalent but is not — grep -q exits on the first match, unzip then dies
# with SIGPIPE, and `set -o pipefail` turns that into a failed build. That race
# stopped 0.9.44 at [7/7] on 2026-11-20 while module.prop was in the APK all along.
ENTRIES="$(unzip -Z1 "$OUT_APK")"
for required in META-INF/xposed/module.prop META-INF/xposed/java_init.list META-INF/xposed/scope.list; do
  grep -Fxq "$required" <<< "$ENTRIES" || { echo "ERROR: $required missing from APK" >&2; exit 1; }
done
# P3: the DexKit tier must ship its arm64 library when enabled, and must not ship
# a lib/ directory at all when it is disabled (nothing would load it).
if [ "$WITH_DEXKIT" = "1" ]; then
  grep -Fxq "lib/arm64-v8a/libdexkit.so" <<< "$ENTRIES" || {
    echo "ERROR: lib/arm64-v8a/libdexkit.so missing from APK" >&2; exit 1; }
  echo "lib: $(grep -c '^lib/' <<< "$ENTRIES") native entr(y/ies), arm64-v8a/libdexkit.so $(unzip -p "$OUT_APK" lib/arm64-v8a/libdexkit.so | wc -c) bytes"
elif grep -q '^lib/' <<< "$ENTRIES"; then
  echo "ERROR: a lib/ directory shipped with WITH_DEXKIT=0" >&2; exit 1
fi
if grep -Fxq "assets/xposed_init" <<< "$ENTRIES"; then
  echo "ERROR: legacy assets/xposed_init is still packaged" >&2
  exit 1
fi
"$BT/dexdump" -f dex/classes.dex > dex/dexdump.txt
unzip -p "$OUT_APK" META-INF/xposed/java_init.list > dex/java_init.txt
while read -r entry; do
  [ -z "$entry" ] && continue
  descriptor="L${entry//.//};"
  grep -q "$descriptor" dex/dexdump.txt || {
    echo "ERROR: java_init entry $entry missing from classes.dex" >&2
    exit 1
  }
done < dex/java_init.txt
echo "registration: META-INF/xposed present, $(wc -l < dex/java_init.txt) entry point(s) in dex"

# The Xposed API must be provided by the framework at runtime, never bundled.
# dexdump references to de/robv are expected (every hook extends XC_MethodHook);
# what must be zero is class *definitions* of the framework API in classes.dex.
# io.github.libxposed.service is the deliberate exception: it is the module-side
# half of the remote-preferences protocol, the framework does not provide it, and
# the module APK's own ConfigProvider/XposedProvider need it in the APK.
"$BT/dexdump" -f dex/classes.dex > dex/dexdump.txt
STUB_DEFS=$(grep -cE "^[[:space:]]*Class descriptor[[:space:]]*: 'L(de/robv/android/xposed|android/content/res/XResources|io/github/libxposed/api)" dex/dexdump.txt || true)
if [ "$STUB_DEFS" -ne 0 ]; then
  echo "ERROR: $STUB_DEFS Xposed API class definitions were packaged into classes.dex" >&2
  grep -E "^[[:space:]]*Class descriptor[[:space:]]*: 'L(de/robv/android/xposed|android/content/res/XResources|io/github/libxposed/api)" dex/dexdump.txt | head -5 >&2
  exit 1
fi
echo "dexdump: framework API class definitions (de.robv.* / XResources / io.github.libxposed.api) = $STUB_DEFS"

# ...and the transport half must be there: a missing service class would only
# show up on the phone as "service unavailable" and a silent file fallback.
SERVICE_DEFS=$(grep -cE "Class descriptor[[:space:]]*: 'Lio/github/libxposed/service/" dex/dexdump.txt || true)
for required in XposedServiceHelper XposedProvider RemotePreferences; do
  grep -q "Lio/github/libxposed/service/$required;" dex/dexdump.txt || {
    echo "ERROR: $required missing from classes.dex — the config transport cannot bind" >&2
    exit 1; }
done
echo "dexdump: io.github.libxposed.service classes packaged = $SERVICE_DEFS"

# The legacy entry list must not ship: it points at classes that no longer
# implement the legacy interfaces, and a framework reading it would fail.
echo "legacy: assets/xposed_init absent"

echo
echo "built: $OUT_APK"
"$BT/apksigner" verify --print-certs "$OUT_APK" 2>/dev/null | grep -E 'Signer #1 certificate (DN|SHA-256)' || true
ls -lh "$OUT_APK"
sha256sum "$OUT_APK"

# Optional local staging helper; upstream builds simply skip staging.
STAGE="${POLYQON_STAGE_HELPER:-$ROOT/tools/stage-build.sh}"
[ -x "$STAGE" ] && "$STAGE" "$OUT_APK" polyqon-xposed || echo "WARNING: not staged into Vol.5" >&2
