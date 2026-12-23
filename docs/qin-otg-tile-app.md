# Qin OTG Quick Settings Tile App

Companion Android app `org.qin.f22.otg` providing an **OTG** Quick Settings
tile and a minimal status screen. It controls Qin F22 USB OTG host mode by
invoking the `qin_otg` Magisk module CLI (`/system/bin/qin-otg`) as root.
The app has no permissions and no internet access, and never writes sysfs
directly.

## Why a separate app?

Qin SystemUI has no built-in OTG tile, and a Magisk module cannot register a
`TileService` by itself. This app ships a standard `TileService`. Add or
refresh the tile with:

```sh
su -c 'cmd statusbar remove-tile org.qin.f22.otg/.OtgTileService >/dev/null 2>&1; cmd statusbar add-tile org.qin.f22.otg/.OtgTileService'
```

Remove-then-add is required to replace a stale tile entry that may have been
registered before the app was installed; plain `add-tile` can be a no-op in
that case.

## Components and configuration

| Item | Value |
| --- | --- |
| Package / applicationId | `org.qin.f22.otg` |
| App label | `Qin OTG` |
| TileService | `org.qin.f22.otg/.OtgTileService` (label `OTG`) |
| Launcher activity | `org.qin.f22.otg/.MainActivity` |
| minSdk / targetSdk / compileSdk | 26 / 30 / 35 |
| Build | Gradle 8.10.2 / AGP 8.7.3, JDK 17, plain Android Views (no AndroidX) |
| Permissions | none (no `INTERNET`; only invokes `su`) |
| Version | `versionName` / `versionCode` from `app/build.gradle.kts` |
| Signing | `QIN_OTG_KEYSTORE` or gitignored `keystore/debug.keystore` (must exist; alias `qinotg`, password `android`); builds enable v1 + v2 + v3 signing, release APK verified with v2 + v3 at minSdk 26 (v1 blocks present) |

## Root control contract

The app expects the module CLI to provide:

- `qin-otg state` — prints `on` or `off`.
- `qin-otg toggle` — toggles host/device mode; returns nonzero on refusal.
- `qin-otg status` — status text parsed by `OtgStatus`.

Root commands run in one persistent `su` shell per app process, serialized
with timeouts and shared by the launcher screen and tile so normal polling
does not spawn new `su` grants. A dead or timed-out shell is respawned lazily
on a later call; after a shell failure or Magisk denial/prompt timeout,
automatic respawns pause for 30 s, cleared by an explicit user action or by
returning to the app after a 2.5 s grace period. The launcher also checks root
and that `/system/bin/qin-otg` exists so missing root and missing module are
reported separately.

## Build and install

From the repository root:

```sh
export JAVA_HOME=/path/to/jdk17
export ANDROID_SDK_ROOT="$HOME/Android/Sdk"
./gradlew buildApp
./gradlew testAll
```

Output: `app/build/outputs/apk/release/qin-otg-tile-<versionName>.apk`
(gitignored). `testAll` runs the parser/UI-sync JUnit tests and the Rust
analyzer tests. The default
keystore is not auto-generated; provide `QIN_OTG_KEYSTORE` or place one at
`keystore/debug.keystore`. Never commit keystores, APKs, or build directories.

`:app:validateReleaseApk` (also run by `buildBundle`) checks badging,
permissions, and the signer certificate SHA-256 pinned in
`buildSrc/src/main/java/org/qin/otg/tools/ApkValidator.java`. A freshly
generated key signs `buildApp` but fails this check unless the pinned digest
is deliberately updated. Updating an installed app requires the same signing
key, or uninstall the old app first.

Install with `adb install -r <apk>`, or copy the APK to the phone and open it
from the Files UI (allow unknown sources when prompted). The `qin_otg` module
must be installed and enabled. Do not connect the phone to the internet.
`./gradlew buildBundle` instead packages the app into the module at
`system/app/QinOtg/QinOtg.apk`; it appears after the module is applied on
reboot and disappears when the module is disabled/removed and rebooted. A
`/data/app` update or stale tile entry may survive module removal.

## First run

1. Launch **Qin OTG** and approve the Magisk root prompt (one prompt per app
   process; missed/denied prompts can be allowed later in Magisk and the app
   retries).
2. Tap **Add Quick Settings tile** (runs the remove-then-add command above).
3. Re-open Quick Settings to see the **OTG** tile. The module's boot service
   may also add it automatically; the app's button refreshes stale entries.

## Launcher behavior

- Shows seven status rows labeled exactly `Root`, `Module`, `Operation`,
  `OTG`, `Guard`, `USB device`, and `External power`, parsed leniently from
  `qin-otg status`, plus an expandable Advanced info panel for analyzer/backend
  details. Malformed, legacy, or pending `ko-shim` status is handled without
  crashing.
- Controls are labeled `Show advanced info` / `Hide advanced info`, the
  primary button `Toggle OTG` (idle/unknown) / `Turn OTG On` / `Turn OTG Off`,
  and the secondary button `Add Quick Settings tile`. In-flight labels are
  `Enabling…`, `Disabling…`, `Working…`, and `Adding tile…`.
- Enabling is disabled and grayed out unless root is granted, the backend is
  ready (`direct`, `ko-shim` with `analysis: ok` and kernel module loaded, or
  legacy loaded), and external power is explicitly `0`. Turning OTG off stays
  allowed while on. The click handler also refuses locally, and the CLI
  re-checks its safety gates.
- The primary button calls `qin-otg toggle`; the secondary button runs the
  tile add/refresh command. In-flight actions disable both buttons with a
  busy label.
- While resumed, status refreshes every 1.5 s, on resume/focus changes, and
  after actions. Polling runs off the main thread, skips overlapping polls,
  and discards stale snapshots using `OtgUiSync` generation counters.

## Tile behavior

- The tile shows `STATE_ACTIVE` when OTG is on and `STATE_INACTIVE` when off
  or unavailable, with an Android 10+ state description.
- While the panel is listening it polls `qin-otg state` every 1 s so guard or
  external state changes appear without rebinding the service.
- Tapping shows immediate feedback, rejects concurrent toggles, runs
  `qin-otg toggle`, re-queries the real state, and shows success/failure
  feedback. `OtgUiSync` notifies an open `MainActivity` of busy/final state.

## Safety

USB OTG host mode sources 5 V VBUS. Never enable it while a charger, PC, or
other external power source is connected. The app only calls the module CLI;
the module refuses host mode while external power is online, for ambiguous
backends, or when `ko-shim` analysis is not `ok`, and its guard reverts to
device mode on charger connection or device disconnect. Unplug external power
before testing OTG.

## Limitations and notes

- Requires the `qin_otg` Magisk module and root; without them the UI reports
  root/module unavailable and toggling fails cleanly.
- `cmd statusbar add-tile` / `remove-tile` are hidden SystemUI commands
  verified on this phone's Android 11 build; behaviour after SystemUI updates
  is not guaranteed.
- Uninstalling the app alone does not remove the tile; remove it from Quick
  Settings edit mode if needed. Module uninstall best-effort removes it via
  `cmd statusbar remove-tile`.
- Debug-signed builds are for personal sideloading, not production
  distribution. Keep the signing key for update-compatible rebuilds.
