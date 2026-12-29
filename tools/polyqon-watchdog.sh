#!/system/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# PolyQon device watchdog — keeps the tweaks engine alive and stops a bad hook
# from turning into a restart loop. Started by the user's root chain (or by
# hand); runs as root, logs to /data/local/tmp/polyqon-watchdog.log.
#
# 1. If vectord (Vector daemon) is gone, start it again.
# 2. Watch system_server: if it dies 2+ times inside 10 minutes, disable the
#    experimental framework hooks (nice_catch, registar, foreground) so the
#    module cannot keep taking the framework down.
# 3. If it keeps dying after that (4+ times), disable the framework hooks and
#    leave a marker the app can read; never touch the phone's own reboot state.
#
# It does not reboot, restart, or kill anything by itself.

LOG=/data/local/tmp/polyqon-watchdog.log
CFG=/data/local/tmp/polyqon-xposed.conf
STATE=/data/local/tmp/polyqon-watchdog.state
RISKY=nice_catch,registar,foreground

log() { echo "$(date '+%H:%M:%S') $*" >> "$LOG"; }

save_critical() {
  touch "$CFG"
  grep -v '^disabled_hooks=' "$CFG" > "$CFG.wd.tmp" 2>/dev/null
  echo "disabled_hooks=$1" >> "$CFG.wd.tmp"
  mv "$CFG.wd.tmp" "$CFG"
  chmod 644 "$CFG"
  log "disabled_hooks set to: $1"
}

start_daemon() {
  if [ -z "$(pidof vectord)" ]; then
    log "vectord missing — starting service.sh"
    setsid sh /data/adb/modules/zygisk_vector/service.sh >/dev/null 2>&1 < /dev/null &
    sleep 8
    log "vectord now: $(pidof vectord)"
  fi
}

deaths=0
last_pid=""
window_start=$(date +%s)

log "watchdog start (pid $$)"
while true; do
  start_daemon

  pid=$(pidof system_server)
  now=$(date +%s)
  if [ -n "$last_pid" ] && [ "$pid" != "$last_pid" ]; then
    deaths=$((deaths + 1))
    log "system_server changed $last_pid -> $pid (death $deaths)"
  fi
  last_pid="$pid"

  if [ $((now - window_start)) -gt 600 ]; then
    window_start=$now
    deaths=0
  fi

  if [ "$deaths" -ge 2 ]; then
    save_critical "$RISKY"
    echo "risky-disabled $(date +%s)" > "$STATE"
  fi
  if [ "$deaths" -ge 4 ]; then
    save_critical "$RISKY,statusbar_clock,battery,notif_card,qs_theme,qs_icon_tint,qs_grid"
    echo "module-soft-off $(date +%s)" > "$STATE"
    log "repeated framework deaths — module hooks reduced"
  fi

  sleep 30
done
