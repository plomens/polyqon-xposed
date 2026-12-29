#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026, Unbolt Inc.

# Guards the lessons that cost real failures. Each pattern below caused a bug on a
# real phone:
#   setProgressDrawable      -> Samsung casts that drawable to LayerDrawable and
#                              SystemUI dies on the next ui-mode change
#   PorterDuff.Mode.SRC_IN   -> flattened the slider thumb into a solid square
#   killall com.android…     -> crashes system_server and rescue-reboots the phone
#   Typeface.create(...)     -> not banned, listed here only as a reminder
set -uo pipefail
cd "$(dirname "$0")/.."
fail=0

scan() {
  local needle="$1" why="$2"
  if grep -rn --include=*.java -- "$needle" src >/dev/null 2>&1; then
    echo "FAIL pattern '$needle' — $why" >&2
    grep -rn --include=*.java -- "$needle" src | head -5 >&2
    fail=1
  fi
}

scan "setProgressDrawable" "never replace a drawable the ROM casts"
scan "Mode.SRC_IN" "SRC_IN flattens the slider thumb; use SRC_ATOP"
scan "killall" "the module must never kill SystemUI"

if grep -q 'killall com.android.systemui' src/com/polyqon/xposed/*.java 2>/dev/null; then
  fail=1
fi

if [ "$fail" -eq 0 ]; then
  echo "pattern checks passed"
fi
exit "$fail"
