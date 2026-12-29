#!/usr/bin/env bash
# Applies and clears every gradient control in one pass each, so SystemUI is
# restarted twice total rather than once per control (the module's crash guard
# trips after repeated restarts).
#
#   ./tools/gradient-controls-check.sh <serial>
set -uo pipefail
S="${1:?usage: gradient-controls-check.sh <adb-serial>}"
T=/data/local/tmp/pq-gradcheck.sh
A=(adb -s "$S")

cat > /tmp/pq-gradcheck-device.sh <<'EOS'
set -u
CONF=/data/local/tmp/polyqon-xposed.conf
MARK=/data/local/tmp/polyqon-conf-file-only
STATUS=/data/user_de/0/com.android.systemui/polyqon-xposed-status.txt
MODE="$1"

# Clear any crash-guard latch so this test is not blocked by it.
rm -f /data/local/tmp/polyqon-crash-count /data/local/tmp/polyqon-crash-guard 2>/dev/null || true
sed -e 's/^safe_mode=.*/safe_mode=false/' "$CONF" > /tmp/pq.c && cat /tmp/pq.c > "$CONF" || true

setkey() {
  k="$1"; v="$2"
  sed -e "s|^$k=.*|$k=$v|" "$CONF" > /tmp/pq.c
  grep -q "^$k=" /tmp/pq.c || echo "$k=$v" >> /tmp/pq.c
  cat /tmp/pq.c > "$CONF"
}

if [ "$MODE" = "apply" ]; then
  touch "$MARK"
  for k in clock ls_clock slider; do
    setkey "${k}_gradient_stops" '#FF2D00-#00A0FF'
    setkey "${k}_gradient_kind" linear
    setkey "${k}_gradient_angle" 90
  done
else
  touch "$MARK"
  for k in clock ls_clock slider; do
    setkey "${k}_gradient_stops" ''
  done
fi

pkill -f com.android.systemui 2>/dev/null || true
sleep 2
am startservice -n com.android.systemui/.SystemUIService >/dev/null 2>&1 || true
sleep 12

echo "--- config ---"
grep -E '^(clock|ls_clock|slider)_gradient_stops=' "$CONF" | head -6
echo "--- status ---"
grep -iE 'clock gradient|lock.*gradient|slider gradient|gradient (applied|cleared|off)' "$STATUS" 2>/dev/null | tail -12
EOS

"${A[@]}" push /tmp/pq-gradcheck-device.sh "$T" >/dev/null
"${A[@]}" shell "su -c 'cp /data/local/tmp/polyqon-xposed.conf /data/local/tmp/polyqon.conf.gradcheck.bak'"

echo "== APPLY =="
"${A[@]}" shell "su -c 'sh $T apply'"
echo "== CLEAR =="
"${A[@]}" shell "su -c 'sh $T clear'"

"${A[@]}" shell "su -c 'cp /data/local/tmp/polyqon.conf.gradcheck.bak /data/local/tmp/polyqon-xposed.conf; rm -f /data/local/tmp/polyqon-conf-file-only'"
echo "restored"
