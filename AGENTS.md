# AGENTS.md — Qin F22 OTG

Guidance for coding agents working in this repository. Keep this file in sync
with the code, `README.md`, and `docs/`; do not introduce contradictions.

## Overview

Monorepo for USB OTG host mode on the **Qin (Duoqin) F22** non-Pro
(`k39tv1_bsp`, MT6739WA, Android 11, kernel 4.14.186). It contains:

- **`app/`** — Android app `org.qin.f22.otg` (versionName/versionCode in
  `app/build.gradle.kts`), an **OTG**
  Quick Settings tile and minimal status screen. Plain Android Views, no
  AndroidX, no permissions (especially no `INTERNET`). Its only module
  interaction is the CLI `/system/bin/qin-otg` as root via `su`; other root
  commands are limited to `id -u` and tile management via `cmd statusbar`. It
  must never write sysfs, USB gadget configfs, or kernel module attributes
  directly.
- **`magisk-module/`** — Magisk module `qin_otg` (version/versionCode in
  `magisk-module/payload/module.prop`) with
  dual backends (`direct` custom kernel, `ko-shim` stock kernel), the static
  ARMv7 Rust analyzer/patcher, unloadable trigger template, reference kernel
  trigger source/config, and Gradle packaging.
- **`docs/`** — component and monorepo build documentation.

The root `README.md` must keep the LLM-generated notice at the top.

## Licensing

- Android app sources/tests/resources (`app/src/**`): MIT
  (`SPDX-License-Identifier: MIT`).
- Magisk module payload scripts/tests: MIT (`SPDX-License-Identifier: MIT`).
- Analyzer Rust code (`magisk-module/analyzer/`): GPL-2.0-only.
- Kernel trigger (`magisk-module/kernel/`): GPL-2.0; the prebuilt trigger
  template is derived from it and retains its `license=GPL` modinfo.
- `module.prop` metadata has no SPDX header.
- `buildSrc/**` and Gradle build files: unlicensed.
- Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/*`): upstream
  Apache-2.0.

## Documentation updates (mandatory after every change)

**Every change to code, build configuration, payload scripts, analyzer,
kernel/template sources, or app behavior MUST include a documentation review
and updates to every affected file (`README.md`, `AGENTS.md`, and `docs/`).**
This is mandatory, not optional cleanup:

- Before finishing or committing a change, re-read the affected
  `README.md`/`docs/` sections and verify every statement is still factually
  correct against the new code.
- Update commands, flags, file paths, filenames, dependencies, CLI/status
  fields, behavior, requirements, limitations, and examples affected by the
  change. Search the docs for old paths/names/commands and stale claims.
- Check that examples and commands are valid and runnable as written, and that
  cross-references between README, AGENTS.md, and docs/ do not contradict the
  code or each other.
- If behavior did not change, say so explicitly in your verification notes
  after checking the docs; do not skip the review.
- Keep docs concise and developer-focused; do not duplicate code that LLMs can
  read or hardcode release versions/checksums (docs must stay version-agnostic).

## Physical safety (critical — read before changing anything)

> **DANGER — 5 V VBUS backfeed.** USB OTG host mode makes the phone **source
> 5 V VBUS** on its USB port. Enabling host mode while a charger, PC, or any
> other powered USB source is connected can backfeed 5 V into that source (or
> into the phone's charging path), causing **hardware damage, battery swelling,
> or fire**. **Never enable or test OTG host mode while the phone is connected
> to a charger or PC. Never connect the phone to a PC USB port while OTG host
> mode is active. Leave OTG off in safe device mode unless actively and safely
> testing with a peripheral; unplug external power first.** Charging/battery
> misbehavior must never be worked around.

- **The module's `qin-otg` CLI is the authoritative safety gate.** The app is
  only a UI convenience and must never bypass, reimplement, or weaken it, and
  must never write sysfs (including `option`, `action`, `vbus_on`, USB
  gadget/configfs, or kernel module attributes) directly.
- **Keep the app's UI guard intact:** enabling is **disabled and grayed out**
  unless root is granted, the module/backend is ready (direct, ko-shim
  `analysis: ok` with kernel module loaded, or legacy loaded), and
  `external power:` is explicitly `0`;
  turning OTG off remains allowed whenever state is on. `toggleOtg()` also
  refuses locally when power is not `0` or the module is not ready as defense
  in depth. Unknown/unreadable/ambiguous power state must always fail closed
  (never be treated as safe to enable).
- **Do not remove the disable/gray-out path** to make testing or UI flows
  easier. If the status cannot prove external power is `0`, fail safe (keep
  enabling unavailable).
- **Never test host mode while connected to a PC or charger.** Never connect
  the phone to a PC in host mode. Leave OTG off/safe device mode when not
  actively testing, and never write `action`, `vbus_on`, or USB sysfs from the
  app. Never instruct users to connect the phone to a PC USB port in host
  mode.
- **OTG host mode is manual-only.** Boot always forces safe device mode
  (`state=off`, `power/control=auto`, guard stopped). Never restore `on`.
  Never reintroduce `auto` mode, `qin-otg-daemon.sh`, or auto-probing strings.
- The module performs the final TOCTOU check immediately before writing host
  mode (`qin_force_host_mode()` / `qin_ensure_host_mode()`) and the safety
  guard reverts to device mode if external power appears. The app must surface
  refusals gracefully and must not retry to force host mode.
- `on` is refused unless `usb/online`, `ac/online`, and `charger/online` are
  readable and `0`, backend is not ambiguous, and ko-shim analysis state is
  `ok` with patched module present. Re-check in the final TOCTOU gate. Do not
  add a bypass.
- Guard keeps host mode while a device is present, disables on removal after
  a device was seen, and reverts on external power/unknown power.
- Never touch any `backups/raw/*`, `backups/magisk_patched_boot.img`, or
  `qin_adb_fix` files (protected device backups/patches from the original
  project, if present; never flash, overwrite, or upload them). Never commit
  device dumps/backups.

## Repository layout

```text
qin-f22-otg/
  app/                 # Android app (com.android.application): sources/res/tests
  magisk-module/       # Gradle packaging module + payload/ + analyzer/ (Rust) + kernel/
  docs/                # component + monorepo docs
  AGENTS.md, README.md
  Gradle wrapper 8.10.2, AGP 8.7.3, JDK 17, compileSdk 35, minSdk 26, targetSdk 30
```

- `app/src/main/...` — manifest, resources, Java sources; `app/src/test/...` —
  pure-Java parser and UI-sync tests.
- `magisk-module/payload/` — Magisk payload sources (`module.prop`, `*.sh`,
  `system/bin/qin-otg`, `bin/*.sh`, unloadable
  `qin_otg_trigger.ko.template`, and the standard Magisk installer stub
  `META-INF/com/google/android/{update-binary,updater-script}` where
  `updater-script` contains `#MAGISK` for the Magisk app installer). Commit the
  template; never commit a
  prebuilt analyzer inside `payload/`, a loadable root `qin_otg_trigger.ko`,
  or build artifacts. `:magisk-module:buildAnalyzer` builds the analyzer from
  `magisk-module/analyzer/` and stages it into the zip as
  `bin/qin_otg_analyzer`.
- `magisk-module/analyzer/` — small static Rust analyzer/patcher
  (`qin_otg_analyzer`, locked `sha2` dependency; in-house bounded
  DEFLATE/gzip/CRC32, ELF32, ARM32 and boot-image code), builds for
  `armv7-unknown-linux-musleabihf` with `rust-lld`.
- `magisk-module/kernel/` — out-of-tree trigger module source with sentinel
  addresses (`0xdead0001..4`) and stock Qin F22 kernel config. The template is
  prebuilt/checked in; keep source for reference (optional future rebuild, not
  required by default Gradle tasks).
- `magisk-module/build.gradle*` — Gradle packaging tasks (analyzer build,
  module test, Magisk zip, bundled zip).
- `docs/` — `qin-otg-tile-app.md`, `otg-trigger-module.md`,
  `qin-otg-magisk-module.md`, `monorepo-build.md`.

## Build, test, and packaging

No custom build shell scripts or Python build helpers; Gradle is the only
build entry point. Magisk runtime payload shell scripts, the offline runtime
test harness (`magisk-module/tests/test-qin-otg-module.sh`), and the Gradle
wrapper are expected/unavoidable. Rust crate resolution is owned by Cargo;
the Gradle analyzer task invokes Cargo directly.

Gradle tasks (wrapper `./gradlew`, AGP 8.7.3, JDK 17, compileSdk 35, minSdk 26,
targetSdk 30):

```sh
./gradlew buildApp                  # or :app:assembleRelease
./gradlew buildModule               # or :magisk-module:packageModule
./gradlew buildBundle               # or :magisk-module:packageBundledModule
./gradlew testAll                   # or :app:testDebugUnitTest :magisk-module:testAnalyzer
```

- `buildApp` -> app-only signed APK
  `app/build/outputs/apk/release/qin-otg-tile-<versionName>.apk`.
- `buildModule` -> `magisk-module/build/dist/qin-otg-magisk-<version>.zip`.
- `buildBundle` ->
  `magisk-module/build/dist/qin-otg-magisk-<version>-bundled.zip`
  containing the app at `system/app/QinOtg/QinOtg.apk`.
- Analyzer is built via Gradle invoking
  `cargo build --release --locked --offline --target armv7-unknown-linux-musleabihf`.
- `testAll` depends on `:app:testDebugUnitTest` (JUnit parser/UI-sync tests)
  and `:magisk-module:testAnalyzer` (Cargo analyzer tests, `--offline
  --locked`). `:magisk-module:testModuleOffline` runs the offline Magisk
  runtime harness (`magisk-module/tests/test-qin-otg-module.sh`: fake sysfs,
  mocked analyzer/insmod/cmd). Validation tasks `:app:validateReleaseApk`
  (badging/permissions/signing) and `:magisk-module:validatePayload` (payload,
  scripts, template) are wired into packaging (`packageBundledModule` runs
  `validateReleaseApk`; `stageModule` runs `validatePayload`).
- Analyzer overrides: Gradle property `qinOtgCargo` or env `CARGO`; Gradle
  property `qinOtgRustTarget` or env `QIN_OTG_RUST_TARGET` (default
  `armv7-unknown-linux-musleabihf`).

Host environment: `JAVA_HOME` (JDK 17), `ANDROID_SDK_ROOT` (or
`ANDROID_HOME`); Rust toolchain with the `armv7-unknown-linux-musleabihf`
target and `rust-lld`. Host may build `--offline` when caches are populated;
on a fresh cache run `( cd magisk-module/analyzer && cargo fetch --locked )`
once. Do not add machine-specific hardcoded paths.

Signing: `QIN_OTG_KEYSTORE` env/Gradle property selects the keystore, default
is gitignored `keystore/debug.keystore`, which must exist (not
auto-generated; alias `qinotg`, store/key password `android`). The build
config enables v1 + v2 + v3 signing; `apksigner` at minSdk 26 reports v2 + v3
(v1 blocks are present and valid for older SDKs, but not selected/verified at
minSdk 26). Reuse the keystore that signed an installed app when
updating it. `:app:validateReleaseApk` (also run by `packageBundledModule`)
pins the expected signer certificate SHA-256 digest in
`buildSrc/src/main/java/org/qin/otg/tools/ApkValidator.java`; a freshly
generated key signs `buildApp` but fails that validation unless the pinned
expectation is deliberately updated with the key. Never commit keystores
(`.keystore`, `.jks`), private keys, APKs, zips, `.idsig`, build dirs, caches,
device dumps/backups, tokens, or credentials. Build outputs go to gitignored
build directories. Do not assert a fixed APK hash or size in docs: APKs are
not byte-reproducible across clean/incremental builds or toolchains.

Verification checklist after any change:

- [ ] Relevant Gradle build/test tasks succeed from a clean state and fail
      clearly when JDK/SDK/Rust are missing or invalid.
- [ ] Release APK has a valid signature (`apksigner verify --verbose
      --print-certs`), package `org.qin.f22.otg`, versionCode/versionName
      matching `app/build.gradle.kts`, minSdk 26, targetSdk 30, and no
      `uses-permission` lines (especially no `INTERNET`).
- [ ] `:app:testDebugUnitTest`, `:magisk-module:testAnalyzer`, and
      `:magisk-module:testModuleOffline` pass (`testAll` covers the first two).
- [ ] Module zip is deterministic for the same toolchain/JDK/zlib (fixed
      timestamps/order, compressed bytes may vary with JDK/zlib), contains
      analyzer + template, no `.ko`, and no shell `insmod`; bundled zip
      contains `system/app/QinOtg/QinOtg.apk`.
- [ ] No keystore, APK, zip, `.idsig`, build dir, or credentials are tracked
      (`git status --ignored`, `git ls-files`).
- [ ] `README.md` leads with the LLM-generated notice; docs/AGENTS remain
      consistent with code and tasks.
- [ ] No user/machine-specific paths, hostnames, IPs, or credentials anywhere.

## Analyzer and module rules

- Module scripts target Android `/system/bin/sh` and must also pass host
  `sh -n`; POSIX compatible, quote variables, use `${QIN_OTG_*:-default}`
  overrides for tests.
- Keep user-facing output stable: `qin-otg state` prints exactly `on` or
  `off`; `status` line prefixes are consumed by the companion app
  (`operation:`, `analysis:`, `analysis message:`, `missing:`,
  `address <name>:`, hashes, `load status:`).
- Analyzer must be self-contained static ARMv7 Rust (no Go/BusyBox/capstone
  runtime dependency), memory-safe Rust with only the locked lightweight
  `sha2` crate (keep the in-house bounded DEFLATE/gzip/CRC32 parser unless a
  replacement is measured no larger; no custom crypto/hash code), kallsyms-
  independent address derivation, fail-closed status updates, and **no
  hardcoded stock-address/fingerprint fast path** — every kernel image is
  analyzed.
- Kernel source is GPL-2.0; keep SPDX and metadata intact.
- Backend detection is read-only. `direct` requires marker
  `7f3c9a2e-4b1d-4e6a-9c5f-2d8b6a1e0f93` plus readable `option` with mode
  exactly `0644`; `ko-shim` requires marker absent plus readable `option`
  whose mode is not exactly `0644` (stock is `0400`, and the shell does not
  test actual root writability); anything else is ambiguous and must fail
  closed without writing option/action or loading.
- Direct backend writes only exact `option` values `1` (host), `2` (device);
  `10`/`11` remain manual VBUS diagnostics; CLI never writes `0`. Skip `off`
  write when `option` is `0`/`2` and `vbus_on=N`.
- Ko-shim loads only the analyzer-patched, hash-verified copy under
  `/data/adb/qin_otg/`; never `insmod` the template. Skip `action=2` when
  fresh `action=0` + `vbus_on=N` (avoids stock MTK clock-refcount underflow).
- Template validation must keep checking: zero undefined symbols, placeholder
  `module_layout` CRC `0xdeadbeef` as the only `__versions` entry, four unique
  sentinel words `0xdead0001..4` in `.data`, a `.modinfo` with exactly one
  `vermagic=` followed by a zeroed 128-byte slot at the end of the section,
  and a present `.gnu.linkonce.this_module` (size at least 64 and a multiple
  of 4) whose `__this_module` symbol size matches the section. The analyzer
  also compares template `this_module` size against vendor modules (stock
  target `0x200`); validators do not scan the whole file for embedded strings
  or host paths.
- `/proc/kallsyms` is optional corroboration only and is read only when
  `--kallsyms` is passed (`QIN_OTG_KALLSYMS` in `service.sh`). Missing,
  unreadable, empty, or zero-address dumps are ignored and all required
  addresses are derived from the image. Non-zero kallsyms entries for the four
  checked symbols (`musb_typec_host_connect`, `musb_typec_host_disconnect`,
  `_set_vbus`, `musb_host_work`) must agree with image-derived values or
  analysis fails closed.
- Built/packaged artifacts are validated by the Gradle validators
  (`buildAnalyzer`/analyzers ELF checks, `validatePayload` template checks,
  `packageModule`/`packageBundledModule` zip layout checks), not by fixed
  sizes or hashes: document generic verification steps instead of pinning
  artifact byte sizes or SHA-256 values. The module zip is reproducible in
  timestamps/entry order, but compressed size/hash can vary with the
  JDK/zlib version; APK sizes/hashes vary with source, toolchain, build
  cleanliness, and signing keystore.

- Required stock addresses: connect `0xc0818fdc`, disconnect `0xc08190b0`,
  `_set_vbus` `0xc0818de8`, `typec_control` `0xc16d732c`; `musb_host_work`
  `0xc081a550`, `mt_usb_set_vbus` `0xc0818f18`; base `0xc0008000`.
- Stock vendor metadata: vermagic
  `4.14.186 SMP preempt mod_unload modversions ARMv7 p2v8`, CRC `0x0d2c15cc`,
  `this_module` size `0x200`.
- ARM `finit_module` syscall number is **379** (raw `svc 0`; 378 is `kcmp`).
- `-fno-stack-protector` is required so the module imports no stack symbols.
- Custom kernel direct semantics are verified in `qin-f22-kernel` branch
  `qin-f22` at `5ecc369f3`: `option` 1/2 connect/disconnect, 10/11 VBUS,
  same-mode host/device writes are no-ops, runtime PM handled in-kernel.
- Kernel source/config are reference material only: no kernel build helper or
  template rebuild automation is tracked, and rebuilding is not part of the
  Gradle tasks. A future manual rebuild must use the pinned
  `planet-com/astro-kernel` source/config, `-fno-stack-protector`, and the
  same template post-processing/validation; document any new helper and its
  environment variables if automation is added.

## App rules

### Root CLI contract

- `qin-otg state` -> first stdout line exactly `on` or `off`, exit 0.
- `qin-otg toggle` -> exit 0 on success, nonzero on refusal (e.g. external
  power connected/unknown, module unavailable, ko-shim analysis not `ok`).
- `qin-otg status` -> human-readable lines parsed by `OtgStatus`:
  `state: on|off`, `guard: running ...|stopped`,
  `operation: direct|ko-shim|unknown`,
  `kernel module: loaded ...|not loaded|in-tree (option=N)`,
  `external power: 1|0|unknown`, `usb devices:`, analyzer fields
  `analysis:`, `analysis message:`, `missing:`, `load status:`,
  kernel/vermagic/CRC/size/hash lines, and `address <name>:` lines.
- `MainActivity` may also run `id -u` and checks `/system/bin/qin-otg` exists.
- Tile add command: `cmd statusbar remove-tile org.qin.f22.otg/.OtgTileService >/dev/null 2>&1; cmd statusbar add-tile org.qin.f22.otg/.OtgTileService`.
  Remove-then-add is required because the module's boot service can add the
  component to the secure tile list before the app is installed, leaving a
  stale entry that makes a plain `add-tile` a no-op (tile stays invisible).
- Keep the parser lenient: unknown/missing lines must leave fields unknown
  rather than throw.

### Persistent root shell constraints

`OtgRoot` is the only place that talks to `su`:

- One shared persistent `/system/bin/su` shell (fallback `su` on PATH) for the
  whole app process, shared by activity and tile. Do not spawn `su` per poll or
  per tile click; Magisk would show repeated grant toasts.
- All commands run through the single-thread `OtgRoot.EXECUTOR`; never block
  the main thread. Post UI updates via `OtgRoot.MAIN`.
- Serialize commands under the lock; frame each command with unique nonce
  markers carrying the exit code on stdout and stderr. Keep continuous reader
  threads draining both streams to avoid deadlocks.
- Every call has a timeout; on timeout, write failure, or unexpected shell
  exit, destroy/reset the shell; respawn is lazy on the next call subject to
  the 30 s failure backoff below.
- If a shell dies before completing its command (root denied or Magisk's
  default 10 s prompt timed out into a permanent deny), pause automatic root
  respawns for 30 s so 1 s tile / 1.5 s activity polling cannot trigger a
  Magisk denial toast every tick. Explicit user actions (toggle/add tile) and
  returning to the app after a short grace period clear the pause so a grant
  made in Magisk is picked up promptly. Keep the "Waiting for Magisk root
  prompt…" hint and the actionable "allow Qin OTG in Magisk" message.
- `OtgRoot.shutdown()` must not be called from the tile (e.g. `onDestroy`);
  tile rebinds must not tear down the shared shell.

### Tile polling lifecycle

`OtgTileService`:

- `onStartListening()`: set `listening = true`, immediate `refreshState()`,
  then poll every 1000 ms (1 s) only while listening.
- `onStopListening()` and `onDestroy()`: set `listening = false` and remove
  handler callbacks. Do not call `OtgRoot.shutdown()`.
- `refreshState()` must use the `refreshInFlight` guard to suppress queued
  overlapping root queries, and clear it on the main thread after applying the
  result.
- `onClick()`: show an immediate short Toast on the main thread before the
  root toggle runs — `Enabling OTG, please wait` when last known state is
  off, `Disabling OTG, please wait` when last known state is on, or
  `Updating OTG, please wait` when no state has been observed yet. A
  `toggleInFlight` guard ignores/notifies repeated clicks while a toggle is
  running (`OTG update already in progress`, never queues another toggle) and
  suppresses tile polling until the operation completes. Run `qin-otg toggle`,
  always re-query real state, update tile, notify `OtgUiSync` (start/finish
  events for the visible activity), and preserve the concise success/failure
  Toast after the operation.
- Tile state: icon `ic_otg_usb`, label `OTG`, `STATE_ACTIVE` when on,
  `STATE_INACTIVE` when off/unknown; set state description on API 29+.

### MainActivity behavior

- Readiness/state handling: direct is ready with no analyzer wait; ko-shim
  pending/running show `Initializing` (never permanent Missing) and
  auto-update; incomplete/failed show `Unavailable` with reason/missing and
  disable enabling; ambiguous `operation: unknown` fails closed; legacy module
  without operation/analysis lines shows Operation `Unknown` and preserves
  legacy loaded/not-loaded behavior.
- Seven status rows (Root, Module, Operation, OTG, Guard, USB device, External
  power), an expandable Advanced info panel (state preserved across polling),
  one primary toggle button, one add-tile button. The system ActionBar shows
  the title; no in-layout title view.
- Advanced info panel expansion state and text are preserved across 1500 ms
  polls; text is only replaced when changed; polling must not clear/steal
  keypad focus or reset scroll position.
- Polls every 1500 ms (1.5 s) only while resumed; stops in `onPause()`; skips
  refresh while a refresh or user action is in flight; refreshes explicitly on
  `onResume()`, on `onWindowFocusChanged(true)` (notification shade close may
  not pause/resume the activity on this ROM), and after every action/tile
  completion. Ordinary poll ticks do not queue back-to-back follow-up
  refreshes; explicit refresh requests while one is running set
  `refreshPending`.
- Each status snapshot carries `OtgUiSync.generation()`; if the generation
  advanced while the slow `qin-otg status` query was loading (e.g. tile action
  started/finished), the stale snapshot is discarded instead of overwriting
  newer UI state.
- Tile actions are coordinated through `OtgUiSync`: on tile start the activity
  immediately enters the same busy/gray disabled state (label `Enabling…`,
  `Disabling…`, or `Working…`); on tile finish it applies the verified final
  state optimistically to the OTG/Guard rows, summary and button label (with
  all other rows preserved), then immediately requests a fresh full status
  snapshot to confirm guard/USB/external power/readiness.
- Only user/tile actions set busy, which disables both buttons and shows a
  gray disabled state + in-flight label (`Enabling…`, `Disabling…`,
  `Working…`, `Adding tile…`). Ordinary polling refreshes may update
  readiness-based enablement of the primary toggle (enabling must still be
  disabled/grayed when the safety/readiness gates fail, and turning OTG off
  remains allowed while on), but must not enter the busy/gray in-flight state
  or disable the Add-tile button.

### Keypad navigation

The F22 keypad sends `DPAD_UP`/`DPAD_DOWN`/`DPAD_LEFT`/`DPAD_RIGHT`,
`DPAD_CENTER`/`ENTER`, `TAB`, and `BACK` key events (the ROM's `mtk-kpd.kl`
maps the nav cluster to `DPAD_CENTER`/`DPAD_UP`/`DPAD_DOWN`/`DPAD_LEFT`/
`DPAD_RIGHT`). Requirements:

- All actionable controls (Show/Hide advanced info, primary OTG button,
  Add Quick Settings tile) must be reachable and activatable with D-pad/TAB +
  center/ENTER; buttons show an explicit focused background tint/highlight.
- The outer `ScrollView` must stay non-focusable (`setFocusable(false)`), so
  when the expanded Advanced info panel pushes the buttons off-screen,
  FocusFinder moves between real controls instead of landing on the ScrollView.
- The expanded `advancedView` is focusable with a visible focus highlight.
  D-pad up/down (and Page keys) scroll the outer ScrollView while it is
  focused; at the top edge UP moves focus to Show/Hide advanced info and at
  the bottom edge DOWN moves focus to the primary tile/toggle button, so it
  can never trap focus. When collapsed it is `GONE` and skipped in traversal.
- Toggling Show/Hide advanced info keeps focus on the toggle button and keeps
  it scrolled into view; polling/action updates that disable or re-enable the
  focused control restore focus to the previously focused control (or an
  enabled fallback) and scroll it into view without otherwise moving scroll.

### UI rules

- Minimal, plain Android Views only — no AndroidX, no external dependencies.
- No clutter, help walls, or extra buttons; concise rows and one summary line
  only when there is something to say.
- Preserve exact row labels/values and button wording documented in
  `docs/qin-otg-tile-app.md` unless updating docs in the same change.
- The system ActionBar provides the "Qin OTG" title; do not add a duplicate
  in-layout title view.
- Handle missing root/module gracefully with clear, short messages.
- Never add `INTERNET` or other permissions to the manifest.
- Keep `minSdk 26` / `targetSdk 30` / `compileSdk 35` unless deliberately
  changing and documenting.
- Do not log sensitive data or embed machine-specific paths/IPs/usernames.

### Bundled app deployment

The bundled module zip includes the app at `system/app/QinOtg/QinOtg.apk`,
mounted by Magisk after reboot applying the module. It disappears when the
module is disabled/removed and the phone reboots. Document these caveats:

- Updates installed through Android PackageManager into `/data/app` can
  survive module disable/removal and take precedence.
- A stale Quick Settings tile component entry can remain after removal;
  remove-then-add refreshes it.
- The module's runtime scripts (backend, analyzer, guard) are still required;
  the bundled APK is only a convenience.

## Versioning and commits

- Module version and versionCode live in `magisk-module/payload/module.prop`
  and drive module packaging output filenames; do not hardcode them in docs.
- App versionName and versionCode live in `app/build.gradle.kts`
  (`defaultConfig`); do not hardcode them in docs, but note that
  `build.gradle.kts` (`appApkPath`), `magisk-module/build.gradle.kts`
  (`appReleaseApk`), and `ApkValidator.EXPECTED_VERSION_NAME`/
  `EXPECTED_VERSION_CODE` currently hardcode the current app version and must
  be updated alongside any app version bump.
- Bump versions in `module.prop` and the app Gradle config (plus the
  app-version constants above) together when making a release-worthy change,
  and keep docs generic or reference those sources.
- Commit messages should be short, imperative, and describe one logical
  change. Keep the working tree clean of build artifacts before committing;
  include doc updates with code changes so README/docs/AGENTS stay consistent.
- Update `docs/monorepo-build.md` if Gradle task names or output paths change.
