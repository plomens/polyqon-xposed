#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# Installs the module APK, repairs Vector's module row and restarts the framework
# — without rebooting the phone.
#
# Why each step exists (all measured on SM-F956B / DZI1):
#  * `adb install -r` puts the APK in a new /data/app/<hash>/ directory, but
#    Vector keeps the OLD path in /data/adb/lspd/config/modules_config.db. With a
#    stale path the module silently disappears from `vector-cli modules ls` and
#    is never loaded — no error anywhere.
#  * KernelSU Next on this phone is missing its init hooks (no `ksu` action in
#    init.rc), so `post-fs-data`/`services` never fire at boot. They have to be
#    triggered by hand, which is what starts Zygisk Next and the Vector daemon.
#  * Vector's injector needs `execmem` for system_server; the policy patch lives
#    only in memory, so it is re-applied here.
#  * The crash guard counts SystemUI starts; a run of restarts during testing
#    makes it disable every hook, so its state file is cleared.
#
#   ./install-on-device.sh <serial> [apk]
set -euo pipefail

SERIAL="${1:?usage: install-on-device.sh <adb-serial> [apk]}"
APK="${2:-$(dirname "$0")/polyqon-xposed-0.3.9.apk}"
PKG=com.polyqon.xposed
DB=/data/adb/lspd/config/modules_config.db
TMP="${TMPDIR:-$HOME/.cache}/polyqon-modules.db"
KSUD=/data/adb/ksu/bin/ksud
VEC=/data/adb/modules/zygisk_vector

[ -f "$APK" ] || { echo "missing apk: $APK" >&2; exit 1; }
mkdir -p "$(dirname "$TMP")"

echo "[1/6] install $APK"
adb -s "$SERIAL" install -r "$APK" | tail -1

echo "[2/6] resolve the new install path"
P=$(adb -s "$SERIAL" shell pm path "$PKG" | tr -d '\r' | sed 's/^package://')
[ -n "$P" ] || { echo "cannot resolve $PKG path" >&2; exit 1; }
echo "      $P"

echo "[3/6] rewrite the Vector module row"
adb -s "$SERIAL" shell "su -c 'kill \$(pidof vectord)'" >/dev/null 2>&1 || true
sleep 2
adb -s "$SERIAL" shell "su -c 'cp $DB /data/local/tmp/pq.db; chmod 644 /data/local/tmp/pq.db'"
adb -s "$SERIAL" pull /data/local/tmp/pq.db "$TMP" >/dev/null
sqlite3 "$TMP" "update modules set apk_path='$P' where module_pkg_name='$PKG';"
# Nice Catch / RegiStar run in system_server, so the module needs that scope too.
sqlite3 "$TMP" "insert or ignore into scope(mid,app_pkg_name,user_id) select mid,'android',0 from modules where module_pkg_name='$PKG';"
sqlite3 "$TMP" "insert or ignore into scope(mid,app_pkg_name,user_id) select mid,'com.android.systemui',0 from modules where module_pkg_name='$PKG';"
sqlite3 "$TMP" "select mid,module_pkg_name,enabled from modules where module_pkg_name='$PKG';"
adb -s "$SERIAL" push "$TMP" /data/local/tmp/pq.new >/dev/null
rm -f "$TMP"

echo "[4/6] replace the db, clear the crash guard"
adb -s "$SERIAL" shell "su -c 'cd /data/adb/lspd/config && rm -f modules_config.db-wal modules_config.db-shm && cp /data/local/tmp/pq.new modules_config.db && chown root:root modules_config.db && chmod 660 modules_config.db && rm -f /data/local/tmp/pq.db /data/local/tmp/pq.new && rm -f /data/user_de/0/com.android.systemui/polyqon-hooks.state'"

echo "[5/6] execmem policy + start the framework"
adb -s "$SERIAL" shell "su -c '$KSUD sepolicy patch \"allow system_server self process execmem\" >/dev/null 2>&1; $KSUD post-fs-data >/dev/null 2>&1; $KSUD services >/dev/null 2>&1; sleep 10'"
if ! adb -s "$SERIAL" shell "su -c 'pidof vectord'" | grep -q .; then
  echo "      stages did not start the daemon — running the module script"
  adb -s "$SERIAL" shell "su -c 'setsid sh $VEC/service.sh >/dev/null 2>&1 < /dev/null & sleep 12'"
fi
adb -s "$SERIAL" shell "su -c 'pidof vectord'" | sed 's/^/      vectord: /'

echo "[6/6] restart SystemUI so the hooks load"
adb -s "$SERIAL" shell "su -c 'touch /data/local/tmp/polyqon.intentional-restart; kill \$(pidof com.android.systemui)'" || true
sleep 25
adb -s "$SERIAL" shell "su -c 'grep -E \"summary|failed\" /data/local/tmp/polyqon-xposed-status.txt | head -3'"
echo "done"
