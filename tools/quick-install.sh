#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# Fast module install: APK + Vector db row + Vector daemon restart + SystemUI
# restart. No ksud stages, no zygote, no reboot — the stages are what kept
# dropping adb (they restart services under adb's feet).
#
# The daemon restart is mandatory: Vector 2.2 resolves the module APK path once
# and never refreshes it, so every `adb install -r` (new /data/app dir) leaves
# the recorded path stale. Symptom in the wild: SystemUI quietly loads the old
# APK and new code never runs; the lspd log says
#   VectorConfigCache  Failed to find path of com.polyqon.xposed
# while the module log still shows the previous build. Proven 2026-12-05.
#
#   ./quick-install.sh <serial> [apk]
set -euo pipefail

SERIAL="${1:?usage: quick-install.sh <adb-serial> [apk]}"
HERE=$(cd "$(dirname "$0")/.." && pwd)
APK="${2:-$(ls -t "$HERE"/polyqon-xposed-*.apk 2>/dev/null | head -1)}"
[ -n "${APK:-}" ] || { echo "no polyqon-xposed-*.apk in $HERE" >&2; exit 1; }
PKG=com.polyqon.xposed
DB=/data/adb/lspd/config/modules_config.db
TMP="${TMPDIR:-$HOME/.cache}/pq-quick.db"
mkdir -p "$(dirname "$TMP")"

adb -s "$SERIAL" install -r "$APK" | tail -1
P=$(adb -s "$SERIAL" shell pm path "$PKG" | tr -d '\r' | sed 's/^package://')
[ -n "$P" ] || { echo "cannot resolve $PKG path" >&2; exit 1; }

# Stop the daemon first: writing the db under a live sqlite connection just
# gets overwritten from its WAL on the next write.
adb -s "$SERIAL" shell "su -c 'pid=\$(pidof vectord); [ -n \"\$pid\" ] && kill \$pid; sleep 2; cp $DB /data/local/tmp/pq.db; chmod 644 /data/local/tmp/pq.db'" >/dev/null
adb -s "$SERIAL" pull /data/local/tmp/pq.db "$TMP" >/dev/null
sqlite3 "$TMP" "update modules set apk_path='$P' where module_pkg_name='$PKG';"
sqlite3 "$TMP" "update modules set enabled=1 where module_pkg_name='$PKG';"
sqlite3 "$TMP" "insert or ignore into scope(mid,app_pkg_name,user_id) select mid,'android',0 from modules where module_pkg_name='$PKG';"
sqlite3 "$TMP" "insert or ignore into scope(mid,app_pkg_name,user_id) select mid,'com.android.systemui',0 from modules where module_pkg_name='$PKG';"
adb -s "$SERIAL" push "$TMP" /data/local/tmp/pq.new >/dev/null
rm -f "$TMP"

adb -s "$SERIAL" shell "su -c 'cd /data/adb/lspd/config && rm -f modules_config.db-wal modules_config.db-shm modules_config.db-journal && cp /data/local/tmp/pq.new modules_config.db && chown root:root modules_config.db && chmod 660 modules_config.db && rm -f /data/local/tmp/pq.db /data/local/tmp/pq.new && rm -f /data/user_de/0/com.android.systemui/polyqon-hooks.state'" || true

# Bring the daemon back the same way the boot chain does. The PolyQon watchdog
# is not running on this phone, so nothing else would.
adb -s "$SERIAL" shell "su -c 'setsid sh /data/adb/modules/zygisk_vector/service.sh >/data/local/tmp/vector-start.log 2>&1 </dev/null &'"
for _ in $(seq 1 15); do
    [ -n "$(adb -s "$SERIAL" shell "su -c 'pidof vectord'" | tr -d '\r')" ] && break
    sleep 1
done
echo "vectord: $(adb -s "$SERIAL" shell "su -c 'pidof vectord'" | tr -d '\r')"

# SystemUI only — safe: root and system_server are untouched.
adb -s "$SERIAL" logcat -c
adb -s "$SERIAL" shell "su -c 'pkill -f com.android.systemui'" || true
sleep 12
adb -s "$SERIAL" shell "su -c 'grep -m1 summary= /data/local/tmp/polyqon-xposed-status.txt; pidof com.android.systemui'" | tr -d '\r'
echo "--- module load lines ---"
adb -s "$SERIAL" logcat -d -v time | grep -E "\[PolyQon[^]]*\] (module loaded|SliderGradient build)" | tail -3
