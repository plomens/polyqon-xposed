# PolyQon Xposed

SystemUI and One UI theming module for LSPosed, with an optional Unbolt Home launcher hook.

- **versionName** `0.9.80` · **versionCode** `180`
- **minSdk** 26 (Android 8.0) · **targetSdk** 37
- Signed with the PolyQon certificate (`CN=PolyQon`, SHA-256 `a8b70790893db34e0088d623d533ee97cda141733c5323d22bb5f2908359ce88`)
- Output: `polyqon-xposed-0.9.80.apk`
- Each build stamps `built=<UTC>` into the status file so two test builds are distinguishable.

## Features

- Live settings: hooks read configuration when they run, and a watcher re-runs their
  apply actions when the file changes. No SystemUI restart is required for a config change.
- One UI 7+ quick-settings grid, tiles, brightness bar and clock hooks.
- Notification history (NotiStar): stores time, package, label, title and text, capped at
  300 entries / 192 KB, deduplicated within 60 seconds per package/title/text, with a
  per-package ignore list.
- 12/24-hour and seconds modes for the status-bar clock via `QSClockBellTower`.
- Unapplying restores stock values for tile tint, tile labels, header clock, both clocks
  and battery.
- Crash guard counts rapid SystemUI restart loops rather than boots; `safe_mode` and
  `force` overrides are available.

## Compatibility

| Layer | Rule |
|---|---|
| Device | Samsung-only hooks are skipped on other manufacturers (`non-Samsung device`) |
| Android | `SDK 26…37` known; outside this range runs in conservative mode |
| One UI | `1.0…8.5` known; an unknown version does not block hooks (class presence decides) |
| Classes | Every hook requires at least one known target class; missing → `class not found: …` |
| Runtime | Every callback is wrapped in `try/catch`; failures are logged once and not rethrown |

A hook is reported `FAILED` only when its installer throws. A hook whose class exists but
has no hookable member is reported `SKIPPED` with `class found but no hookable members`.

## Hook names

Use these names in `disabled_hooks=` and in the status file.

| Name | What it does | Target classes |
|---|---|---|
| `statusbar_clock` | clock size/colour/format/gravity/seconds | `PhoneStatusBarClockManager`, `PhoneStatusBarViewController`, `policy.Clock` |
| `statusbar_icons` | hide status-bar icons by slot/controller | `StatusBarIconControllerImpl`, `IconManager`, `PhoneStatusBarViewController` |
| `lockscreen_clock` | lockscreen clock size/colour/hide | `KeyguardClockSwitch`, `KeyguardStatusView` |
| `transparency` | QS panel / shade background alpha | `QSPanel`, `shade.NotificationShadeWindowView` |
| `battery` | battery icon hide/tint | `BatteryMeterView` |
| `battery_style` | custom battery drawable | `BatteryMeterView` |
| `statusbar_logo` | text logo in the status bar | `PhoneStatusBarView` |
| `qs_grid` | QS columns/rows (resources + panel + settings) | `QSPanel` |
| `volume_panel` | expanded volume panel | `SecVolumeDialogImpl`, `VolumeDialogImpl` |
| `qs_theme` | QS panel tint — disabled (lockscreen bleed) | — |
| `icon_blacklist` | hide status-bar icons via settings/broadcast/controller and icon-manager view hiding | `statusbar.phone.ui.StatusBarIconControllerImpl`, `IconManager` |
| `network_4g` | show 4G instead of LTE | `MobileMappings$Config` |
| `generic` | traffic indicator, heads-up, timeouts | — |
| `launcher` | optional launcher bridge refresh | `com.unbolt.home.polyqon.PolyQonLauncherApi` |

Resource-phase entries (`qs_grid.resources`, `statusbar_layout`,
`resource_tweaks.systemui`, `resource_tweaks.android`, `qs_theme.resources`) appear in
the same report.

## Configuration

The module reads the Xposed framework's remote preferences store (group `polyqon`, module
package `com.polyqon.xposed`) first. It falls back to a file per key; the first readable
path wins:

1. `/data/local/tmp/polyqon-xposed.conf`
2. `/data/user_de/0/com.android.systemui/polyqon-xposed.conf`
3. `/data/data/com.android.systemui/polyqon-xposed.conf`

Format: one `key=value` per line.

```ini
# skip individual hooks (comma separated, case/separator insensitive)
disabled_hooks=statusbar_logo,battery_style

# or skip everything
# disabled_hooks=all

# crash guard overrides
safe_mode=false
force=false

# examples of existing keys
clock_gravity=center
clock_show_seconds=true
battery_style=circle
qs_columns_portrait=5
show_4g=true
```

`disabled_hooks` accepts `statusbar_clock`, `StatusBarClock` or `statusbar-clock` — all
normalize to the same name.

## Status file

Written on every SystemUI start (and once during resource init, so evidence survives a
crash). Primary location:

```sh
adb shell su -c 'cat /data/user_de/0/com.android.systemui/polyqon-xposed-status.txt'
```

`/data/local/tmp/polyqon-xposed-status.txt` is used when that directory is writable by
SystemUI. Example:

```
# PolyQon Xposed 0.9.80 (180) hook status
written=2026-12-29T00:00:00Z phase=load pid=4211
device=samsung SM-F956B (q6q)
android=16 (sdk 36)
one_ui=8.0 [ro.build.version.oneui=80000]
profile=known (supported Android 8-17 / One UI 1-8.5)
config=safe_mode=false force=false disabled_hooks=(none) conf=remote:polyqon
hooks:
  statusbar_clock         INSTALLED
  statusbar_icons         SKIPPED  class not found: …PhoneStatusBarViewController
  qs_theme                DISABLED disabled: QS tint bleeds into lockscreen
notes:
  module=0.9.80 (180)
  process=com.android.systemui
```

The launcher process writes the same file into its own files directory
(`/data/user_de/0/<launcher>/files/polyqon-xposed-status.txt`).

## Crash guard

`/data/user_de/0/com.android.systemui/polyqon-hooks.state` records SystemUI starts. More
than 3 **unexpected** starts inside 10 minutes skip hooks for that process (SystemUI keeps
booting). Starts within 30 s of `/data/local/tmp/polyqon.intentional-restart` (written by
the app before every apply-time restart) are not counted. Re-arm with root:

```sh
adb shell su -c 'rm -f /data/user_de/0/com.android.systemui/polyqon-hooks.state'
```

`safe_mode=true` skips everything without touching the counter; `force=true` ignores the
guard.

## Build

```sh
bash build.sh
```

Pipeline: `javac --release 17` → `d8 --min-api 26` → replace `classes.dex` in
`polyqon-xposed-base-<version>.apk` → `zipalign -f 4` → `apksigner sign`. The base APK is
built on demand from `base/` when it is missing or older than its manifest. Version comes
from `VERSION`.

The script fails the build unless:

- the signer certificate SHA-256 is `a8b707…9ce88`,
- `versionCode` / `versionName` match `VERSION` (`180` / `0.9.80`) and `minSdkVersion=26`,
- `dexdump` shows **0** class definitions for `de.robv.android.xposed.*` and
  `android.content.res.XResources`,
- every entry in `assets/xposed_init` exists in `classes.dex`.

`stubs/` is compile-only. `build.sh` deletes `classes/de/robv` and
`classes/android/content/res` before `d8`; the real API comes from the framework at runtime.

## LSPosed scope

Select **SystemUI** (`com.android.systemui`) for the normal PolyQon features. Optionally
also select the launcher (`com.unbolt.home`, `com.unbolt.home.debug`).

If the launcher is not installed, do not add it to the scope; the module continues to work
with SystemUI only. Without the launcher bridge the hook reports `standalone mode` and does
nothing.

## Licence

GPL-3.0-or-later — full text in `LICENSE`. `NOTICE` lists every third-party component with
its licence and copyright holder: the libxposed API and Xposed stubs are compile-time only
and stripped from the dex, while DexKit (LGPL-3.0) ships with its Kotlin stdlib and
FlatBuffers runtime only when the build uses `WITH_DEXKIT=1`.

Nothing here is Samsung code: the hook targets are proprietary and are neither copied nor
redistributed.

## Trademarks

"Unbolt", "Unbolt One", "PolyQon" and the other family names are trademarks of Unbolt Inc.
The GPL covers the code only and grants no rights to these names or logos. See
`BRAND-POLICY.md`.

## Provenance

All sources here are original; no Samsung or Good Lock code is included or ported. Hooks
target Android platform APIs (`View`, the resource system, SystemUI's own colour-resolution
calls) and the public `cmd overlay` interface. Behaviour was established by observing a test
device, not by copying another product.
