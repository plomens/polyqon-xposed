#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# Installs the PolyQon device watchdog on the phone and hooks it into the
# f956b-chain.sh watchdog so it comes back after every root cycle.
#
#   ./install-watchdog.sh <serial>
#
# No reboots, no restarts: it only copies a script, edits the user's chain
# (with a timestamped backup) and starts the watchdog now.
set -euo pipefail

SERIAL="${1:?usage: install-watchdog.sh <adb-serial>}"
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/polyqon-watchdog.sh"
CHAIN=/data/local/tmp/f956b-chain.sh
MARK="# polyqon watchdog (added $(date '+%Y-%m-%d %H:%M'))"

[ -f "$SRC" ] || { echo "missing $SRC" >&2; exit 1; }

echo "[1/4] push watchdog"
adb -s "$SERIAL" push "$SRC" /data/local/tmp/polyqon-watchdog.sh >/dev/null
adb -s "$SERIAL" shell "su -c 'chmod 755 /data/local/tmp/polyqon-watchdog.sh'"

echo "[2/4] back up the chain"
adb -s "$SERIAL" shell "su -c 'cp $CHAIN ${CHAIN}.bak-\$(date +%Y%m%d-%H%M)'" >/dev/null
echo "      ${CHAIN}.bak-*"

echo "[3/4] add the watchdog hook (once)"
if adb -s "$SERIAL" shell "su -c 'grep -c \"polyqon watchdog\" $CHAIN'" | tr -d '\r' | grep -q '^0$'; then
  adb -s "$SERIAL" shell "su -c 'cat >> $CHAIN <<\"EOF\"

$MARK
if ! pidof polyqon-watchdog >/dev/null 2>&1; then
  setsid sh /data/local/tmp/polyqon-watchdog.sh >/dev/null 2>&1 < /dev/null &
fi
EOF'"
  echo "      hook appended"
else
  echo "      hook already present"
fi

echo "[4/4] start it now"
adb -s "$SERIAL" shell "su -c 'pidof polyqon-watchdog >/dev/null 2>&1 || setsid sh /data/local/tmp/polyqon-watchdog.sh >/dev/null 2>&1 < /dev/null &'"
sleep 3
adb -s "$SERIAL" shell "su -c 'pidof polyqon-watchdog; tail -3 /data/local/tmp/polyqon-watchdog.log 2>/dev/null'" | tr -d '\r'
echo "done"
