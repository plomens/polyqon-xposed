#!/bin/bash
# build-theme-overlay.sh — build ONE persistent PolyQon theme overlay APK.
#
#   ./build-theme-overlay.sh <slug> <primary> <secondary> [surface] [on-surface]
#   e.g. ./build-theme-overlay.sh midnight "#6f8cff" "#b083ff" "#0a0c14" "#f2f5ff"
#
# Why this exists: overlays created with `cmd overlay
# fabricate` are deleted on reboot, so the theme vanished after every restart.
# An *installed* overlay package survives — that is exactly why
# com.android.systemui:polyqon.res.systemui was still listed after a reboot
# while the fabricated pq_cap_* ones were gone.
set -euo pipefail

SLUG="${1:?usage: build-theme-overlay.sh <slug> <primary> <secondary> [surface] [on-surface]}"
PRIMARY="${2:?primary colour}"
SECONDARY="${3:?secondary colour}"
SURFACE="${4:-#0a0c14}"
ON_SURFACE="${5:-#f2f5ff}"

BT="${BUILD_TOOLS:-/usr/lib/android-sdk/build-tools/34.0.0}"
PLATFORM="${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-37/android.jar}"
KS="${POLYQON_KEYSTORE:-keystore.properties}"
PASS_FILE="${POLYQON_KS_PASS_FILE:-$HOME/.config/polyqon/keystore.pass}"
ALIAS="${POLYQON_KS_ALIAS:-polyqon}"
OUTDIR="${OUTDIR:-$HOME/polyqon-themes}"

PASS="${POLYQON_KS_PASS:-$(cat "$PASS_FILE" 2>/dev/null || true)}"
[ -n "$PASS" ] || { echo "missing keystore password (POLYQON_KS_PASS or $PASS_FILE)" >&2; exit 1; }
[ -f "$KS" ] || { echo "missing keystore: $KS" >&2; exit 1; }
for b in aapt2 zipalign apksigner; do [ -x "$BT/$b" ] || { echo "missing $BT/$b" >&2; exit 1; }; done

WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
PKG="com.polyqon.theme.${SLUG//[^a-z0-9]/}"
mkdir -p "$WORK/res/values" "$WORK/out"

cat > "$WORK/AndroidManifest.xml" <<M
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
          package="${PKG}">
  <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="37" />
  <overlay android:targetPackage="com.android.systemui"
           android:targetName=""
           android:priority="1"
           android:isStatic="false" />
  <application android:hasCode="false" android:label="PolyQon ${SLUG}" />
</manifest>
M

cat > "$WORK/res/values/colors.xml" <<C
<?xml version="1.0" encoding="utf-8"?>
<resources>
  <color name="pq_primary">${PRIMARY}</color>
  <color name="pq_secondary">${SECONDARY}</color>
  <color name="pq_surface">${SURFACE}</color>
  <color name="pq_on_surface">${ON_SURFACE}</color>
  <!-- Real SystemUI slots PolyQon already drives live via fabricate (probe set). -->
  <color name="qs_tile_round_background_on">${PRIMARY}</color>
  <color name="sesl_primary_color_light">${PRIMARY}</color>
  <color name="sesl_primary_color_dark">${PRIMARY}</color>
  <color name="open_theme_noti_header_color">${SECONDARY}</color>
  <color name="tw_progress_color_control_activated">${PRIMARY}</color>
  <color name="volume_seekbar_progress_color">${PRIMARY}</color>
</resources>
C

"$BT/aapt2" compile --dir "$WORK/res" -o "$WORK/compiled.zip"
"$BT/aapt2" link -o "$WORK/unaligned.apk" -I "$PLATFORM" \
  --manifest "$WORK/AndroidManifest.xml" "$WORK/compiled.zip"
"$BT/zipalign" -f -p 4 "$WORK/unaligned.apk" "$WORK/aligned.apk"
mkdir -p "$OUTDIR"
OUT="$OUTDIR/${PKG}.apk"
"$BT/apksigner" sign --ks "$KS" --ks-key-alias "$ALIAS" --ks-pass "pass:$PASS" \
  --out "$OUT" "$WORK/aligned.apk"
"$BT/apksigner" verify --print-certs "$OUT" | head -3
sha256sum "$OUT"
echo "built: $OUT"
echo "install: pm install -r '$OUT'  →  cmd overlay enable ${PKG}"
