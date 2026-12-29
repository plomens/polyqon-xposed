#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# One-shot: module 0.8.0 + APK 0.9.127 on every connected phone.
# No ksud stages, no zygote, no reboot — SystemUI restart only (root untouched).
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
MOD="$HERE/../polyqon-xposed-0.8.0.apk"
APP="$HOME/polyqon-web/polyqon-app-0.9.127-webview.apk"
for S in $(adb devices | awk '/\tdevice$/ {print $1}' | grep -v emulator); do
  echo "=== $S ==="
  adb -s "$S" install -r "$APP" | tail -1
  "$HERE/quick-install.sh" "$S" "$MOD" | tail -6
done
