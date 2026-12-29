#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# Builds the module's base APK (manifest + resources + assets) that build.sh
# replaces the dex inside. aapt2 assigns the resource ids; the module's R.java
# pins the same numbers, so keep the resource set unchanged.
#
#   ./build-base.sh 0.9.46 146
set -euo pipefail

VERSION="${1:-0.9.46}"
CODE="${2:-146}"
SDK="${ANDROID_HOME:-/usr/lib/android-sdk}"
BT="$SDK/build-tools/37.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"
RES="${POLYQON_XPOSED_RES:-$HOME/polyqon-xposed-src/resources}"

cd "$(dirname "$0")"

# aapt2 takes versionCode/versionName from the manifest when present; --version-* is
# ignored in that case. Stamp a generated copy so a bump can never ship an old version.
sed -e "s/android:versionCode=\"[0-9]*\"/android:versionCode=\"$CODE\"/" \
    -e "s/android:versionName=\"[^\"]*\"/android:versionName=\"$VERSION\"/" \
    AndroidManifest.xml > .manifest.build.xml

rm -rf compiled res-src
cp -r "$RES/res" res-src
# public.xml is an id list, not a resource file: aapt2 rejects it as input.
rm -f res-src/values/public.xml
mkdir -p compiled

"$BT/aapt2" compile --dir res-src -o compiled/res.zip
# Assets are staged so the legacy entry list (assets/xposed_init) cannot ship:
# it points at classes that no longer implement the legacy interfaces, and a
# framework that reads it would fail the load.
rm -rf assets-build
mkdir -p assets-build
if [ -d "$RES/assets" ]; then
  cp -r "$RES/assets/." assets-build/ 2>/dev/null || true
fi
rm -f assets-build/xposed_init

"$BT/aapt2" link -o "../polyqon-xposed-base-${VERSION}.apk" \
  -I "$PLATFORM" \
  --manifest .manifest.build.xml \
  --version-code "$CODE" --version-name "$VERSION" \
  -A assets-build \
  compiled/res.zip

# Modern API registration lives in META-INF/xposed/*, which aapt2 cannot place.
# Missing any of the three is the modern equivalent of the old stale apk_path:
# the module silently never loads, so the build fails here instead.
for f in meta/META-INF/xposed/module.prop meta/META-INF/xposed/java_init.list meta/META-INF/xposed/scope.list; do
  [ -s "$f" ] || { echo "ERROR: missing $f" >&2; exit 1; }
done
(cd meta && zip -q "../../polyqon-xposed-base-${VERSION}.apk" \
  META-INF/xposed/module.prop META-INF/xposed/java_init.list META-INF/xposed/scope.list)

"$BT/aapt2" dump badging "../polyqon-xposed-base-${VERSION}.apk" | head -1
