#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# Reproduces the clock-gradient test end to end on a connected handset:
#   read config → set a known 2-stop horizontal gradient → force a repaint →
#   screenshot → pixel-sample left vs right of the clock → restore the config.
# Usage: ./tools/clock-gradient-check.sh <serial>
set -euo pipefail
S="${1:?usage: clock-gradient-check.sh <adb-serial>}"
OUT="${TMPDIR:-/tmp}/clock-gradient-check"
mkdir -p "$OUT"
A=(adb -s "$S")

echo "== config before =="
"${A[@]}" shell "su -c 'grep -E \"^clock_(gradient_stops|gradient_kind|gradient_angle|color|size)=|^disabled_hooks=\" /data/local/tmp/polyqon-xposed.conf'"
"${A[@]}" shell su -c 'cp /data/local/tmp/polyqon-xposed.conf /data/local/tmp/conf.cgcheck.bak' || true
"${A[@]}" pull /data/local/tmp/polyqon-xposed.conf "$OUT/conf.bak" >/dev/null 2>&1 || true

echo "== applying test gradient =="
cat > "$OUT/set.sh" <<'EOS'
f=/data/local/tmp/polyqon-xposed.conf
sed -e 's|^clock_gradient_stops=.*|clock_gradient_stops=#FF2D00-#00A0FF|' -e 's|^clock_gradient_kind=.*|clock_gradient_kind=linear|' -e 's|^clock_gradient_angle=.*|clock_gradient_angle=90|' "$f" > "$f.cg" && cat "$f.cg" > "$f" && rm -f "$f.cg"
grep -q '^clock_gradient_stops=' "$f" || echo 'clock_gradient_stops=#FF2D00-#00A0FF' >> "$f"
grep -q '^clock_gradient_kind=' "$f" || echo 'clock_gradient_kind=linear' >> "$f"
grep -q '^clock_gradient_angle=' "$f" || echo 'clock_gradient_angle=90' >> "$f"
grep clock_gradient "$f"
EOS
"${A[@]}" push "$OUT/set.sh" /data/local/tmp/cg-set.sh >/dev/null
"${A[@]}" shell su -c 'sh /data/local/tmp/cg-set.sh'

# repaint: the tint hook re-applies on the next icon-tint event
"${A[@]}" shell input keyevent KEYCODE_HOME
"${A[@]}" shell cmd statusbar expand-notifications
sleep 1
"${A[@]}" shell cmd statusbar collapse
sleep 2

"${A[@]}" shell screencap -p /data/local/tmp/cg.png
"${A[@]}" pull /data/local/tmp/cg.png "$OUT/shot.png" >/dev/null

python3 - "$OUT/shot.png" <<'PY'
import sys
from PIL import Image
im = Image.open(sys.argv[1]).convert('RGB')
xs, ys = [], []
for y in range(20, 100):
    for x in range(300, 700):
        r, g, b = im.getpixel((x, y))
        if max(r, g, b) > 110:
            xs.append(x); ys.append(y)
if not xs:
    print("RESULT: no clock ink found in the status bar"); raise SystemExit(2)
# isolate the clock: start at the first ink column and extend while the gap to
# the next inked column is <= 14 px (glyph gaps); icons further right are excluded
cols = sorted(set(xs))
x0 = cols[0]; x1 = x0
for x in cols[1:]:
    if x - x1 <= 14: x1 = x
    else: break
y0, y1 = min(ys), max(ys)
def avg(px): return tuple(sum(c[i] for c in px)//len(px) for i in range(3))
L = [im.getpixel((x, y)) for x in range(x0, x0+12) for y in range(y0, y1+1) if max(im.getpixel((x, y))) > 110]
R = [im.getpixel((x, y)) for x in range(x1-11, x1+1) for y in range(y0, y1+1) if max(im.getpixel((x, y))) > 110]
print("clock bbox", x0, y0, x1, y1)
print("left  ", avg(L))
print("right ", avg(R))
ramp = (avg(L)[0] - avg(R)[0]) > 60
print("RESULT:", "RAMP OK (red on the left, blue on the right)" if ramp
      else "NOT RAMPING — same colour, gradient not applied")
raise SystemExit(0 if ramp else 1)
PY

echo "== logcat evidence =="
"${A[@]}" shell "su -c 'logcat -d | grep -E \"clock gradient|clock origin\" | tail -6'" || true

echo "== restoring your config =="
"${A[@]}" shell su -c 'cp /data/local/tmp/conf.cgcheck.bak /data/local/tmp/polyqon-xposed.conf' && \
  echo "config restored" || echo "restore failed — backup at /data/local/tmp/conf.cgcheck.bak"
