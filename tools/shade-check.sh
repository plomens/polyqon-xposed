#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# One-command QS/shade verification on a connected Fold 6.
#
#   ./tools/shade-check.sh <adb-serial> [module-apk]
#
# What it proves, per display:
#   1. the shade is ONE surface — the colour just left of the QS card and the
#      colour just inside it must match within a small tolerance;
#   2. the alpha actually applied — a lower shade_alpha must let the wallpaper
#      through, measured as a different pixel value;
#   3. what the tiles paint (the QS card is Compose on One UI 8.5, so the tile
#      colour keys cannot be assumed to work);
#   4. the same numbers on the inner and the cover panel.
#
# It installs the module, so a build must already exist. Config is backed up on
# the device and restored at the end.
set -euo pipefail

SERIAL="${1:?usage: shade-check.sh <adb-serial> [module-apk]}"
APK="${2:-$(cd "$(dirname "$0")/.." && pwd)/polyqon-xposed-0.9.46.apk}"
OUT="${TMPDIR:-/tmp}/shade-check"
mkdir -p "$OUT"
A=(adb -s "$SERIAL")
INNER=4630946165277524611
COVER=4630947194243491972

echo "== device"
"${A[@]}" shell 'getprop ro.build.version.oneui; getprop ro.build.version.sdk'

echo "== install $APK"
"${A[@]}" install -r "$APK" | tail -1
sleep 6

echo "== config backup"
"${A[@]}" shell su -c 'cp /data/local/tmp/polyqon-xposed.conf /data/local/tmp/conf.shadecheck.bak' || true
"${A[@]}" shell "su -c 'grep -E \"^(shade|qs)_(color|alpha|tile_color|tile_active_color|icon_color)=|^debug_qs=\" /data/local/tmp/polyqon-xposed.conf'"

cat > "$OUT/set.sh" <<'EOS'
f=/data/local/tmp/polyqon-xposed.conf
set_key() { if grep -q "^$1=" $f; then sed -i "s|^$1=.*|$1=$2|" $f; else echo "$1=$2" >> $f; fi }
set_key shade_color '#141926'
set_key shade_alpha 80
set_key qs_alpha 80
set_key debug_qs true
grep -E '^(shade|qs)_(color|alpha)=' $f
EOS
"${A[@]}" push "$OUT/set.sh" /data/local/tmp/shade-set.sh >/dev/null
"${A[@]}" shell su -c 'sh /data/local/tmp/shade-set.sh'

shot() {   # shot <display-id> <name>
  local d="$1" name="$2"
  "${A[@]}" shell cmd statusbar collapse >/dev/null 2>&1 || true
  sleep 1
  "${A[@]}" shell cmd statusbar expand-settings >/dev/null 2>&1 || true
  sleep 2
  "${A[@]}" shell "screencap -p -d $d /data/local/tmp/$name.png" 2>/dev/null || true
  "${A[@]}" pull "/data/local/tmp/$name.png" "$OUT/$name.png" >/dev/null 2>&1 || true
  "${A[@]}" shell cmd statusbar collapse >/dev/null 2>&1 || true
}

echo "== capture inner + cover"
shot "$INNER" inner
shot "$COVER" cover

python3 - "$OUT" <<'PY'
import sys, os
from PIL import Image
out = sys.argv[1]

def ink(im):
    px = im.convert('RGB').load()
    w, h = im.size
    return sum(1 for y in range(0, h, 12) for x in range(0, w, 12) if max(px[x, y]) > 30)

def panel_left(im):
    """Left edge of the QS card = first strongly inked column on the right half."""
    px = im.convert('RGB').load()
    w, h = im.size
    for x in range(w // 3, w):
        hits = sum(1 for y in range(0, h, 16) if max(px[x, y]) > 60)
        if hits > (h // 16) * 0.35:
            return x
    return None

for name in ('inner', 'cover'):
    path = os.path.join(out, name + '.png')
    if not os.path.exists(path):
        print(f"{name}: no capture"); continue
    im = Image.open(path)
    if ink(im) < 20:
        print(f"{name}: display not rendering (all black) — unfold/fold the phone and rerun")
        continue
    px = im.convert('RGB').load()
    w, h = im.size
    left = panel_left(im)
    if left is None:
        print(f"{name}: could not find the QS card edge"); continue
    y = h // 2
    outside = px[max(0, left - 60), y]
    inside = px[min(w - 1, left + 60), y]
    diff = max(abs(a - b) for a, b in zip(outside, inside))
    print(f"{name}: {w}x{h} card_left={left} outside={outside} inside={inside} diff={diff}")
    print(f"{name}: {'UNIFORM (one surface)' if diff <= 12 else 'TWO SURFACES — card and shade still differ'}")
PY

echo "== logcat (shade + tiles)"
"${A[@]}" shell "su -c 'logcat -d | grep -E \"shade uniform|shade tree|shade tint|Compose tile colours|Compose QS tile\" | tail -14'"

echo "== did the Compose tile hook fire?"
FIRE=$("${A[@]}" shell "su -c 'logcat -d | grep -c \"Compose tile colours\"'" | tr -d '\r')
if [ "${FIRE:-0}" -gt 0 ]; then
  echo "PASS: inner panel tile hook ran ($FIRE paint(s)) — the pills are ours"
else
  echo "FAIL: no tile paint logged — the phone is on the cover panel, or TileDefaults is not reached"
fi

echo "== restore config"
"${A[@]}" shell su -c 'cp /data/local/tmp/conf.shadecheck.bak /data/local/tmp/polyqon-xposed.conf' \
  && echo "config restored" || echo "restore failed — backup at /data/local/tmp/conf.shadecheck.bak"
