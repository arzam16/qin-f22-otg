# Qin F22 OTG Magisk module (`qin_otg`)

Manual USB OTG host control with a safety guard for the Qin F22 (Duoqin
`k39tv1_bsp`, MT6739WA, Android 11, kernel 4.14.186).

**OTG host mode is never enabled automatically**: boot always forces safe
device mode.

- Module id: `qin_otg`
- Version and versionCode: defined in `magisk-module/payload/module.prop`
  (`version=` and `versionCode=`)
- Flashable zip: `magisk-module/build/dist/qin-otg-magisk-<version>.zip`
  where `<version>` is the `version=` value from `module.prop` (Gradle-built
  reproducible archive; compressed size/hash can vary with JDK/zlib version
  and are validated/generated at build time, not pinned here)
- Bundled zip (includes the companion app):
  `magisk-module/build/dist/qin-otg-magisk-<version>-bundled.zip`
- Offline module tests: `./gradlew :magisk-module:testModuleOffline` (runs
  `magisk-module/tests/test-qin-otg-module.sh`, ending `ALL TESTS PASSED`)
- Analyzer unit tests: `./gradlew :magisk-module:testAnalyzer` or
  `( cd magisk-module/analyzer && cargo test --offline --locked )`; included in
  `./gradlew testAll`. On a fresh Cargo cache run
  `( cd magisk-module/analyzer && cargo fetch --locked )` once.
- Companion app: `app/` in this monorepo (component
  `org.qin.f22.otg/.OtgTileService`)

## Dual backend detection

Detection is read-only and happens before any host/device write:

| Marker `7f3c9a2e-4b1d-4e6a-9c5f-2d8b6a1e0f93` | `option` sysfs | Backend | Behavior |
|---|---|---|---|
| present (`/proc/qin_f22_marker` or `/proc/version`) | exists, mode `0644`, readable | `direct` | Write `option` directly (custom Qin F22 kernel); no `.ko`, analyzer, or `insmod` |
| absent | exists, readable, mode not `0644` (`0400` stock) | `ko-shim` | Run static analyzer, load verified patched module copy |
| any other combination | — | `unknown` (ambiguous) | Fail closed: refuse `on`, leave `option`/`action` untouched, restore `power/control=auto` |

The custom kernel's in-tree `option` parameter (writable `0644`) accepts:
`1` host connect, `2` host disconnect, `10`/`11` VBUS on/off diagnostics,
`0` IDDIG/init (never needed by the CLI; `off`/boot skip `option=2` when the
value is already `0` or `2` and `vbus_on=N`). Values are written as exact
decimal strings; stock kernels keep `option` read-only and use the ko-shim
backend through `qin_otg_trigger`'s `action` parameter (`1`/`2`).

Marker detection never writes host mode/VBUS. `direct` requires `option` mode
exactly `644`; with the marker absent, any readable `option` whose mode is not
exactly `644` selects `ko-shim` (stock `0400`; actual root writability is not
tested).

## Package contents

Packaged payload contents (`magisk-module/payload/` plus the staged analyzer):

| File | Mode | Purpose |
|---|---:|---|
| `module.prop` | 0644 | Magisk metadata (`id=qin_otg`, `version=`, `versionCode=`) |
| `post-fs-data.sh` | 0755 | Creates `/data/adb/qin_otg` (0700), initializes `state=off` if missing (0600), fixes payload permissions |
| `service.sh` | 0755 | Waits for sysfs, detects backend; in ko-shim writes `pending` status only if the status file is missing/empty or has no `analysis:` line (cached status is preserved), then runs analyzer with `--load` (analyzer writes `running`/`ok`/`incomplete`/`failed` atomically); direct skips analyzer entirely; then forces safe `off`; best-effort adds QS tile |
| `uninstall.sh` | 0755 | Stops guard, restores safe device mode via shared helper, unloads `qin_otg_trigger` only if loaded, removes tile, deletes `/data/adb/qin_otg` |
| `system/bin/qin-otg` | 0755 | User wrapper mounted at `/system/bin/qin-otg` |
| `bin/qin-otg-cli.sh` | 0755 | CLI (`on`/`off`/`toggle`/`state`/`status`/`help`) |
| `bin/qin-otg-common.sh` | 0755 | Backend detection, mode operations, power/state/guard helpers |
| `bin/qin-otg-guard.sh` | 0755 | Host-mode safety guard daemon |
| `bin/qin_otg_analyzer` | 0755 | Staged by `buildAnalyzer`; static ARMv7 Rust analyzer/patcher/finit_module loader (not present in the payload source tree) |
| `qin_otg_trigger.ko.template` | 0644 | Non-loadable trigger template (prebuilt/checked in; sentinels/placeholder CRC/128-byte vermagic slot) |
| `META-INF/com/google/android/update-binary` | 0755 | Standard Magisk installer stub that loads Magisk's `util_functions.sh` and calls `install_module` (used by Magisk app "Install from storage") |
| `META-INF/com/google/android/updater-script` | 0644 | `#MAGISK` marker required by Magisk app installer validation |

`qin_otg_trigger.ko.template` is never loaded. In ko-shim the analyzer writes
the patched, validated copy to `/data/adb/qin_otg/qin_otg_trigger.ko` and loads
that copy via `finit_module`.

In the bundled zip (`./gradlew buildBundle`), the companion app is also
packaged at `system/app/QinOtg/QinOtg.apk`; the module scripts remain required
and the app appears/disappears across reboot when the module is applied,
disabled, or removed. See `docs/monorepo-build.md`.

## Analyzer and status

On ko-shim boot `service.sh` invokes the analyzer with the real boot partition
(`/dev/block/by-name/boot_a` or `boot`), vendor module directory
(`/vendor/lib/modules`), `/proc/config.gz`, and the packaged template. Every
image is analyzed; there is no known-kernel fast path or hardcoded address
shortcut. Addresses are derived from decompressed kernel content (ARM
instruction/string-xref patterns). It reports six `address ...` fields.
`/proc/kallsyms` is optional corroboration only, read only when `--kallsyms`
is passed (`QIN_OTG_KALLSYMS` in `service.sh`): missing, empty, zeroed, or
unreadable kallsyms still yields all derived addresses, and mismatching
non-zero entries for the four checked symbols (`musb_typec_host_connect`,
`musb_typec_host_disconnect`, `_set_vbus`, `musb_host_work`) fail closed.

`/data/adb/qin_otg/analysis.status` is written atomically with a lock against
concurrent analyzer runs and a safe cache keyed on image hash, template hash,
vermagic, `module_layout` CRC, and `this_module` size; any change reanalyzes.
Fields include:

```text
analysis: pending|running|ok|incomplete|failed
analysis message: ...
missing: none|comma-separated items
analyzer version: <version>
analysis timestamp: <unix>
kernel release: 4.14.186
kernel version: ...
image sha256: ...
kernel base: 0xc0008000
vermagic: ...
module_layout crc: 0x0d2c15cc
this_module size: 0x200
template sha256: ...
patched sha256: ...
address musb_typec_host_connect: 0xc0818fdc
address musb_typec_host_disconnect: 0xc08190b0
address _set_vbus: 0xc0818de8
address typec_control: 0xc16d732c
address musb_host_work: 0xc081a550
address mt_usb_set_vbus: 0xc0818f18
load status: loaded|already-loaded|not requested|failed (...)
```

Analysis/patch failures (KASLR/Thumb-2/module signatures, bad
config/boot/gzip, bad template ELF, address ambiguity, vendor
metadata/vermagic/CRC/this_module mismatch, patch/write verification) remove
the stale patched output and record `analysis: failed` or `incomplete` with a
message and `missing:` list. Load failures (`finit_module` errors) and
`--load-only` hash mismatches record `analysis: failed` and
`load status: failed (...)` and refuse to load, but may leave the existing
patched file in place. On analysis failure the CLI refuses `on` until the
state is `ok`.

## CLI behavior

```sh
su -c 'qin-otg on'
su -c 'qin-otg off'
su -c 'qin-otg toggle'
su -c 'qin-otg state'
su -c 'qin-otg status'
```

- `state`: prints exactly `on` or `off`; missing/invalid is `off`.
- `on`: refuses unless all of `usb/online`, `ac/online`, `charger/online` are
  readable and `0`; also refuses ambiguous backend or ko-shim analysis state
  other than `ok` / missing patched module. Re-checks external power after
  preparation, after any gadget rebind, and in the final gate immediately
  before host write; on refusal or failure restores safe device mode/state
  off. Starts the guard on success. Direct host write is `option=1`; ko-shim
  host write is `action=1` after loading the verified patched module.
- **USB-disconnect softconnect recovery:** after booting with a USB cable
  attached and then unplugging it, Android's `adbd` unbinds the configfs USB
  gadget and the stock MUSB driver leaves `softconnect=0`. Enabling OTG host
  mode in that state asserts VBUS but the stock IRQ handler ignores the first
  device CONNECT because `!softconnect`, so the attached OTG device is not
  enumerated. Before host mode (and only after the external-power check
  passes), `on` detects an empty `/config/usb_gadget/g1/UDC` and asks init to
  rebind the gadget through `sys.usb.config` (`adb`, or a `mtp,adb` -> `adb`
  retrigger when already `adb`), which restores `softconnect=1` without
  stopping `adbd`. If no controller or `setprop` is available, or the UDC does
  not become non-empty, `on` fails closed and leaves device mode/state off.
  On non-configfs/custom setups without the UDC file this step is a no-op.
- `off`: stops guard, saves `state=off`, enforces safe device mode. Ko-shim
  skips `action=2` for fresh `action=0` + `vbus_on=N`; direct skips `option=2`
  when `option` is already `0`/`2` and `vbus_on=N`. Restores `power/control=auto`.
- `toggle`: on -> off, otherwise on; exit status mirrors the operation.
- `status`: read-only, stable prefixes:

```text
state: on|off
guard: running (pid N)|stopped
operation: direct|ko-shim|unknown
kernel module: in-tree (option=N) | loaded (action=N) | not loaded | unavailable (...)
vbus_on: Y|N|n/a
external power: 0|1|unknown (power_supply/usb online=X, ac online=Y, charger online=Z)
power/control: usb1=... musb-hdrc=... mt_usb=...
role:
  ...
usb devices: none | indented list
```

Then analyzer fields appear verbatim for `ko-shim`; for `direct` status prints
`analysis: n/a`, a direct message, `missing: none`, and `load status: n/a
(in-tree)`. For `unknown` it prints `analysis: failed` with an ambiguous
backend message. Fields are consumed by the companion app's Operation row and
expandable Advanced info screen.

## Guard daemon

Runs only while `state=on`; never enables host mode from `state=off` (while
`state=on` it re-asserts host mode through the backend helper if the backend
value changes). Reverts to
device mode, writes `state=off`, logs and exits when external power is `1` or
unknown, or when a previously seen USB child device disappears. Keeps host
mode while devices are present or before any device has appeared. Singleton
via `guard.lock` + verified `guard.pid`; stale/recycled PIDs are handled
safely. Works through the same backend operations (`option` or `action`).

## Verification

Live-verified on the stock Qin F22 4.14.186 kernel in ko-shim mode:

- On-device analyzer on `/dev/block/by-name/boot_a`, `/vendor/lib/modules`,
  `/proc/config.gz` produced `analysis: ok`, exact stock addresses
  `0xc0818fdc`, `0xc08190b0`, `0xc0818de8`, `0xc16d732c`, `0xc081a550`,
  `0xc0818f18`, vermagic
  `4.14.186 SMP preempt mod_unload modversions ARMv7 p2v8`, CRC `0x0d2c15cc`.
- Patched module loaded with `finit_module` to `action=0`, `state=off`,
  `vbus_on=N`; repeated load returned `already-loaded`.
- `qin-otg on` refused while external power was online and left `action=0`,
  `vbus_on=N`, `state=off`, `option=0`.
- Offline tests cover direct/ko-shim/ambiguous detection, direct `option`
  writes/guards/TOCTOU, ko-shim pending/running/incomplete/failed refusal,
  missing patched module refusal, service boot paths, all safety regression
  tests, and gadget softconnect recovery/refusal paths.

Live-verified on the stock Qin F22 with the bundled zip: booted
with a USB cable connected, unplugged the cable (UDC empty, `sys.usb.config`
still `atm_gs0gs3`, `action=0`, external power 0), ran `qin-otg on`; the log
recorded `gadget unbound ... rebinding before host mode` and `gadget rebound
(UDC=musb-hdrc)`, then host mode came up (`state=on`, `action=1`, `vbus_on=Y`,
~5.6 V VBUS) and a plugged USB Storage reader enumerated as
`1-1 05e3:0747 USB Storage` (`host_connected=true`, `num_connects=1`).
Unplugging the reader triggered the guard: `state=off`, guard stopped,
`action=2`, `vbus_on=N`, UDC still `musb-hdrc`. Wireless ADB stayed connected
throughout the rebind.

Root cause of the post-cable boot OTG bug was confirmed from the stock
4.14.186 MUSB sources and live logs: `adbd` unregistering the gadget on USB
disconnect clears `softconnect`; starting host mode with `action=1` then skips
reasserting `MUSB_POWER_SOFTCONN`, and `musb_interrupt()` early-returns on
device attach while `!softconnect`. A clean boot (no prior cable unplug) keeps
`softconnect=1`, which is why first-time host enable worked.

## Install and uninstall

Install with Magisk (wireless ADB recommended):

```sh
ZIP=$(ls -t magisk-module/build/dist/qin-otg-magisk-*.zip | grep -v -- '-bundled\.zip$' | head -n 1)
adb push "$ZIP" /data/local/tmp/
adb shell "su -c 'magisk --install-module /data/local/tmp/$(basename "$ZIP")'"
adb shell "su -c 'reboot'"
```

Or install from storage in the Magisk app (**Modules → Install from storage**)
and reboot. After boot the phone is always left in safe device mode
(`state=off`, guard stopped); the analyzer result is in
`/data/adb/qin_otg/analysis.status`. The uninstall hook stops the guard,
restores safe device mode, unloads the trigger if loaded, removes the tile, and
deletes `/data/adb/qin_otg`; reboot afterwards to unmount the module files and
finish removal of `/system/bin/qin-otg`.
