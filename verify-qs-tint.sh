#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# One-pass check for the Quick Settings glyph tint hook (QsIconTint).
#
#   ./verify-qs-tint.sh <serial> [colour]
#
# Needs root. Installs the current module APK (which also repairs Vector's
# module row), restarts SystemUI, then proves the tint from three sides:
#   1. the module status file reports qs_icon_tint INSTALLED
#   2. logcat shows the compose/view tint being applied
#   3. a screenshot of the open QS panel, for the human eye
set -uo pipefail

SERIAL="${1:?usage: verify-qs-tint.sh <adb-serial> [colour]}"
COLOUR="${2:-#FF00FF00}"
HERE="$(cd "$(dirname "$0")" && pwd)"
A="adb -s $SERIAL"
CONF=/data/local/tmp/polyqon-xposed.conf
STATUS=/data/local/tmp/polyqon-xposed-status.txt
SHOT=/tmp/polyqon-qs-tint.png

say() { printf '\n== %s\n' "$*"; }

say "root"
$A shell "su -c id" | head -1 || { echo "no root — stop"; exit 1; }

say "vector daemon"
if ! $A shell "su -c 'pidof vectord'" | grep -q .; then
  echo "vectord is NOT running — the module cannot load."
  echo "run: adb -s $SERIAL shell \"su -c 'ksud module install /data/local/tmp/vector.zip'\" then reboot"
  exit 1
fi
$A shell "su -c 'pidof vectord'"

say "install module (repairs Vector's module row, reboots)"
"$HERE/install-on-device.sh" "$SERIAL" || exit 1

echo "waiting for the phone…"
for i in $(seq 1 60); do
  sleep 5
  [ "$($A shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] &&
    $A shell "su -c id" >/dev/null 2>&1 && break
done

say "module listed by the framework"
$A shell "su -c '/data/adb/lspd/cli modules ls'" | grep -i polyqon || echo "MISSING — Vector did not pick the module up"

say "set $COLOUR and restart SystemUI"
$A shell "su -c 'sed -i s/^qs_icon_color=.*/qs_icon_color=$COLOUR/ $CONF; grep qs_icon_color $CONF'"
$A shell "su -c 'rm -f /data/user_de/0/com.android.systemui/polyqon-hooks.state; touch /data/local/tmp/polyqon.intentional-restart; kill \$(pidof com.android.systemui)'"
sleep 30

say "status file"
$A shell "su -c 'grep -E \"qs_icon_tint|summary\" $STATUS'"

say "logcat"
$A shell "logcat -d" | grep -i "qs glyph" | tail -4

say "screenshot of the QS panel"
$A shell input keyevent KEYCODE_WAKEUP
$A shell input keyevent KEYCODE_HOME
sleep 1
$A shell "cmd statusbar expand-settings"
sleep 3
$A shell screencap -p /data/local/tmp/qs.png
$A pull /data/local/tmp/qs.png "$SHOT" >/dev/null 2>&1 && echo "saved $SHOT"

echo
echo "Expected: 'qs_icon_tint ... INSTALLED' in the status file, 'QS glyph (compose) tinted $COLOUR'"
echo "in logcat, and tile glyphs in $COLOUR (unavailable tiles at half alpha)."
