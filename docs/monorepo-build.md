# Monorepo build, tasks, and packaging

This document describes the single Gradle build for the Qin F22 OTG.
Gradle is the only build entry point: there are no custom build shell scripts
or Python build helpers. Magisk runtime payload shell scripts, the offline
runtime test harness (`magisk-module/tests/test-qin-otg-module.sh`),
and the Gradle wrapper remain as expected runtime/test/wrapper files. Cargo
owns Rust crate resolution.

## Toolchain

- Gradle wrapper `8.10.2`
- Android Gradle Plugin `8.7.3`
- JDK 17 (`JAVA_HOME`)
- Android SDK (`ANDROID_SDK_ROOT` / `ANDROID_HOME`), `platforms;android-35`,
  `build-tools;35.0.0`
- `compileSdk 35`, `minSdk 26`, `targetSdk 30`
- Rust toolchain with `armv7-unknown-linux-musleabihf` target and `rust-lld`;
  analyzer crate uses the locked lightweight `sha2` crate and is built with
  `cargo build --release --locked --offline --target armv7-unknown-linux-musleabihf`.
  On a fresh Cargo cache, prefetch once with
  `( cd magisk-module/analyzer && cargo fetch --locked )`.
- When Gradle and Cargo caches are populated, use `--offline`
  (`./gradlew --offline ...`); the Cargo invocation already passes `--offline`.

## Modules and tasks

| Task | Alias / underlying task | Output |
|---|---|---|
| `buildApp` | `:app:assembleRelease` | Signed APK under `app/build/outputs/apk/release/` |
| `buildModule` | `:magisk-module:packageModule` | `magisk-module/build/dist/qin-otg-magisk-<version>.zip` |
| `buildBundle` | `:magisk-module:packageBundledModule` | `magisk-module/build/dist/qin-otg-magisk-<version>-bundled.zip` |
| `testAll` | `:app:testDebugUnitTest` + `:magisk-module:testAnalyzer` | Test reports; no artifacts |
| `:app:testDebugUnitTest` | — | Pure-Java `OtgStatus`/`OtgUiSync` JUnit tests |
| `:magisk-module:testAnalyzer` | — | Offline Cargo analyzer tests (`--offline --locked`) |
| `:magisk-module:testModuleOffline` | — | Offline Magisk runtime harness (`tests/test-qin-otg-module.sh`: fake sysfs, mocked analyzer/insmod/cmd) |
| `:app:validateReleaseApk` | — | Validates release APK badging, permissions, version fields, and pinned signer certificate (update-compatible key; run by `packageBundledModule`) |
| `:magisk-module:validatePayload` | — | Validates payload layout, scripts (`sh -n`), `module.prop`, and template (run by `stageModule`); analyzer ELF validation happens in `buildAnalyzer` |

Gradle property `qinOtgCargo` or env `CARGO` overrides the Cargo executable;
property `qinOtgRustTarget` or env `QIN_OTG_RUST_TARGET` overrides the Rust
target (default `armv7-unknown-linux-musleabihf`).

### App module (`app/`)

Standard `com.android.application` module with package/applicationId
`org.qin.f22.otg`, versionName/versionCode defined in `app/build.gradle.kts`,
no AndroidX/runtime dependencies, and no manifest permissions (unit tests use
JUnit 4.13.2 as a test-only dependency, so an `--offline` build needs it
cached). `buildApp` / `:app:assembleRelease` produces the signed release APK at
`app/build/outputs/apk/release/qin-otg-tile-<versionName>.apk` (using the app
`versionName`); APK size and SHA-256 are not fixed across clean/incremental
builds, toolchains, or keystores. Note that `build.gradle.kts`,
`magisk-module/build.gradle.kts`, and `ApkValidator.EXPECTED_VERSION_NAME`/
`EXPECTED_VERSION_CODE` currently hardcode the app version for output paths
and validation; update them when bumping the app version. Sources and resources
live under `app/src/main/`, tests under `app/src/test/` (parser and UI-sync
unit tests).

### Magisk module (`magisk-module/`)

Gradle packaging module around `magisk-module/payload/` (`module.prop`,
scripts, `system/bin/qin-otg`, trigger template, and the standard
`META-INF/com/google/android/update-binary` + `updater-script` installer
stub for Magisk app "Install from storage"), `magisk-module/analyzer/`
(Rust crate), and `magisk-module/kernel/` (reference trigger source and stock
config). The payload source tree does not contain a prebuilt analyzer; the
Gradle analyzer task builds it and stages it into the zip as
`bin/qin_otg_analyzer`.

- `packageModule` depends on `stageModule` (`buildAnalyzer` + `validatePayload`),
  validates the resulting zip, and builds the deterministic Magisk zip with
  payload at the zip root:
  `magisk-module/build/dist/qin-otg-magisk-<version>.zip` (where `<version>`
  is the `version=` value from `module.prop`).
  Validators require a static ARMv7 analyzer; validate the template (zero
  undefined symbols, placeholder `module_layout` CRC `0xdeadbeef` as the only
  `__versions` entry, four unique sentinel words `0xdead0001..4` in `.data`,
  `.modinfo` with exactly one `vermagic=` followed by a zeroed 128-byte slot
  at section end, present `.gnu.linkonce.this_module` size >= 64 and multiple
  of 4 with matching `__this_module` symbol size); the analyzer additionally
  matches template `this_module` size against vendor modules (stock target
  `0x200`). Validators do not scan the whole file for embedded strings or host
  paths. They also reject legacy `.ko` files and shell `insmod` calls, and
  enforce exact zip layout/modes/timestamps.
- `packageBundledModule` depends on `stageBundledModule` (`stageModule` +
  `:app:assembleRelease`) and `:app:validateReleaseApk`; it stages the signed
  app APK at `system/app/QinOtg/QinOtg.apk` and validates the resulting zip:
  `magisk-module/build/dist/qin-otg-magisk-<version>-bundled.zip`.
- The trigger template is prebuilt and checked in. Kernel source/config are
  kept for reference; rebuilding them is optional and not part of the default
  Gradle tasks (no kernel compiler is required for `buildModule`/`buildBundle`).
- The analyzer (`buildAnalyzer`), template (`validatePayload`), and Gradle
  module zip (`packageModule`/`packageBundledModule`) are validated by the
  Gradle validators at build time; do not pin their byte sizes or SHA-256
  values in docs. Gradle fixes module zip timestamps to 1980-02-01 and entry
  order, while compressed bytes/size/hash can vary with the JDK/zlib version.
  The template is prebuilt/checked in; the analyzer is always built from
  source.

## Signing

- Keystore: Gradle property or environment variable `QIN_OTG_KEYSTORE`, or
  default gitignored `keystore/debug.keystore`. The keystore must exist; it is
  not generated automatically.
- Default debug key: alias `qinotg`, store/key password `android`, certificate
  `CN=Qin OTG Debug, OU=QinF22, O=Personal, C=US` (RSA 2048). Create a local
  debug key with `keytool -genkeypair -keystore keystore/debug.keystore
  -storepass android -keypass android -alias qinotg -keyalg RSA -keysize 2048
  -validity 10000 -dname "CN=Qin OTG Debug, OU=QinF22, O=Personal, C=US"`.
  A freshly generated key has a different certificate; it works for
  `buildApp`, but `:app:validateReleaseApk` (run by `buildBundle`) requires the
  signer certificate SHA-256 pinned in
  `buildSrc/src/main/java/org/qin/otg/tools/ApkValidator.java`. Use the
  existing update-compatible key, or deliberately update that pinned constant
  if you intend to rotate keys.
- The app build config enables APK Signature Scheme v1 + v2 + v3
  (`enableV1Signing`/`enableV2Signing`/`enableV3Signing = true` in
  `app/build.gradle.kts`); the built minSdk 26 release APK is verified by
  `apksigner` with v2 + v3. v1 signature blocks (`META-INF/CERT.SF`,
  `CERT.RSA`, `MANIFEST.MF`) are present and valid for older SDKs, but are not
  selected/verified at minSdk 26. Reuse the same keystore when updating an
  installed app, or uninstall the old app first.
- Never commit keystores, private keys, APKs, zips, `.idsig`, or build
  directories; all are gitignored.

## Bundled app deployment and caveats

With the bundled zip installed, Magisk mounts `system/app/QinOtg/QinOtg.apk`
after the reboot that applies the module.

- Disabling or removing the module removes the bundled APK after a reboot.
- An app update installed via Android PackageManager into `/data/app` can
  survive module disable/removal and takes precedence over the bundled copy.
- A stale Quick Settings tile component entry can remain after removal; use
  the app's remove-then-add action or the `cmd statusbar remove-tile ...;
  cmd statusbar add-tile ...` command.
- The module's runtime scripts (backend detection, analyzer, guard, CLI) are
  still required. The bundled APK is only a convenience; the app never writes
  sysfs or bypasses the CLI's safety gates.

## Verification checklist

```sh
./gradlew testAll
./gradlew buildApp buildModule buildBundle
```

- App: `apksigner verify --verbose --print-certs` on the release APK; `aapt2
  dump badging` shows `org.qin.f22.otg`, versionCode/versionName matching
  `app/build.gradle.kts`, minSdk 26, targetSdk 30, and no `uses-permission`
  lines (especially no `INTERNET`). `:app:validateReleaseApk` additionally
  checks the signer certificate SHA-256 pinned in `ApkValidator`.
- Module: zip contains analyzer + template and no `.ko`, and no shell `insmod`
  calls; archive timestamps are fixed for determinism.
- Bundle: zip additionally contains `system/app/QinOtg/QinOtg.apk`.
- `git status --ignored` / `git ls-files` show no keystores, APKs, zips, or
  build artifacts tracked.
