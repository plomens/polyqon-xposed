#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# Host-side PolyQon watchdog. Runs on the PC while the phone is on USB and does
# the two things the phone can't do for itself with temporary root:
#   1. restart the Vector daemon if it dies (this is what left PolyQon dead
#      after the last crash — `Socket Failure: Connection refused`);
#   2. watch system_server and disable the experimental framework hooks if it
#      starts dying, so the module can never loop the framework.
#
# It never reboots, restarts or kills anything on the phone.
#
#   ./host-watchdog.sh <serial> [/path/to/log]
set -uo pipefail

SERIAL="${1:?usage: host-watchdog.sh <adb-serial> [log]}"
LOG="${2:-$HOME/polyqon-host-watchdog.log}"
RISKY=nice_catch,registar,foreground
INTERVAL=20

say() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*" | tee -a "$LOG"; }

last_pid=""
deaths=0
window_start=$(date +%s)
say "host watchdog start for $SERIAL"

while true; do
  if ! timeout 8 adb -s "$SERIAL" get-state >/dev/null 2>&1; then
    sleep "$INTERVAL"
    continue
  fi

  # daemon
  vec=$(timeout 10 adb -s "$SERIAL" shell "su -c 'pidof vectord'" 2>/dev/null | tr -d '\r')
  if [ -z "$vec" ]; then
    say "vectord down — starting service.sh"
    timeout 40 adb -s "$SERIAL" shell "su -c 'setsid sh /data/adb/modules/zygisk_vector/service.sh >/dev/null 2>&1 </dev/null &'" >/dev/null 2>&1
    sleep 8
    say "vectord now: $(timeout 10 adb -s "$SERIAL" shell "su -c 'pidof vectord'" 2>/dev/null | tr -d '\r')"
  fi

  # framework health
  pid=$(timeout 10 adb -s "$SERIAL" shell "pidof system_server" 2>/dev/null | tr -d '\r')
  now=$(date +%s)
  if [ -n "$last_pid" ] && [ -n "$pid" ] && [ "$pid" != "$last_pid" ]; then
    deaths=$((deaths + 1))
    say "system_server changed $last_pid -> $pid (death $deaths)"
  fi
  last_pid="$pid"

  if [ $((now - window_start)) -gt 600 ]; then
    window_start=$now
    deaths=0
  fi

  if [ "$deaths" -ge 2 ]; then
    say "disabling experimental framework hooks"
    timeout 20 adb -s "$SERIAL" shell "su -c 'cfg=/data/local/tmp/polyqon-xposed.conf; grep -v \"^disabled_hooks=\" \$cfg > \$cfg.hw; echo disabled_hooks=$RISKY >> \$cfg.hw; mv \$cfg.hw \$cfg; chmod 644 \$cfg'" >/dev/null 2>&1
    deaths=0
    window_start=$now
  fi

  sleep "$INTERVAL"
done
