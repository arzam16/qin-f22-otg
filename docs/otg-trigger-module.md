# Qin F22 OTG trigger template and analyzer

## Files

In the monorepo (`magisk-module/`):

- Trigger source: `magisk-module/kernel/qin_otg_trigger.c`
- Stock kernel config: `magisk-module/kernel/kernel.config`
- Static analyzer crate: `magisk-module/analyzer/` (`qin_otg_analyzer`)
- Magisk payload root: `magisk-module/payload/`
  - Bundled template: `magisk-module/payload/qin_otg_trigger.ko.template`
    (prebuilt and checked in; validated structurally by the payload validators
    rather than pinned by size/hash in docs)
  - Analyzer: built by Gradle from `magisk-module/analyzer/` into
    `magisk-module/build/analyzer/qin_otg_analyzer` and staged into the zip
    as `bin/qin_otg_analyzer` (static ELF32 ARM validated by `buildAnalyzer`;
    the payload source tree does not contain a prebuilt analyzer).

The template is prebuilt and checked in. Its source is kept for reference;
rebuilding it is optional and is not required by the default Gradle tasks.

## Template design

The template is built from the pinned `planet-com/astro-kernel` commit
`a79860700bd5f4a2522df9858692b50e2861e30d` with the phone's exact config and
`-fno-stack-protector` so it has zero undefined kernel symbols. It is then
postprocessed so it is **not loadable as-is**:

- `.data` address literals are distinctly invalid sentinels
  `0xdead0001..0xdead0004` (host connect, disconnect, `_set_vbus`,
  `typec_control`).
- `__versions` contains only `module_layout` with placeholder CRC
  `0xdeadbeef`.
- `.modinfo` has `vermagic=` followed by a 128-byte zeroed slot.
- `.gnu.linkonce.this_module` size is `0x200`, matching stock vendor modules.

The module exposes `/sys/module/qin_otg_trigger/parameters/action` (0644):

| action | effect |
|---:|---|
| `1` | set `typec_control = 1`, call `musb_typec_host_connect(0)` (host mode, VBUS on asynchronously) |
| `2` | set `typec_control = 1`, call `musb_typec_host_disconnect(0)` (device mode, VBUS off) |
| `10` | `_set_vbus(..., 1)` diagnostic VBUS boost on |
| `11` | `_set_vbus(..., 0)` diagnostic VBUS boost off |

The analyzer patches the template into
`/data/adb/qin_otg/qin_otg_trigger.ko` using `.data` sentinel symbol values,
the `module_layout` entry found by scanning the `__versions` section bytes,
and the `.modinfo` vermagic slot, then validates the result (sentinels gone,
`this_module` size matches target vendor modules, vermagic/CRC exact) before
`finit_module` loads it.

## Analyzer (kallsyms-independent)

`qin_otg_analyzer` is a single self-contained static ARMv7 Rust binary
(`armv7-unknown-linux-musleabihf`, `-C opt-level=z -C lto=fat -C panic=abort
-C strip=symbols -C linker=rust-lld` plus unwind-table omission and the LLVM
machine outliner for size). It uses the locked lightweight `sha2` crate for
SHA-256 and keeps small in-house bounded DEFLATE/gzip/CRC32, ELF32
parser/patcher, boot-image parser, and ARM32 decoder/pattern code (measured
smaller than flate2/miniz_oxide/crc32fast alternatives).

Every kernel image is analyzed, including the exact stock image; there is no
fingerprint fast path and no hardcoded stock address in the analyzer. The
required addresses are derived from kernel content:

1. `musb_host_work`: unique string xrefs for `"musb is as %s"`, cross-checked
   against `"work start, is_host=%d"` and `"work end, is_host=%d"`, yields the
   function prologue (`0xc081a550` on stock).
2. `typec_control`: inlined `musb_is_host()` select inside `musb_host_work`
   (`movw`/`movt` data pointer -> `ldr` -> compare zero -> conditional select
   -> `strb`) yields the BSS int (`0xc16d732c` on stock) and nearby
   `typec_req_host` byte.
3. `musb_typec_host_connect` / `musb_typec_host_disconnect`: functions writing
   constants 1/0 via `strb` to `typec_req_host`, validated by equal non-empty
   sysfs/BL call target sets and sane sizes (`0xc0818fdc` / `0xc08190b0`).
4. `_set_vbus`: string xref `"op<%d>, status<%d>"` cross-checked with
   `mt_usb_set_vbus` from `"is_on<%d>, control<%d>"` (`0xc0818de8` /
   `0xc0818f18`).

`/proc/kallsyms` is optional corroboration only and is consulted only when
`--kallsyms` is passed (`QIN_OTG_KALLSYMS` in `service.sh`). Missing,
unreadable, empty, or zero-address dumps are ignored and all derived addresses
still come from the image. Non-zero kallsyms entries for the four checked
symbols (`musb_typec_host_connect`, `musb_typec_host_disconnect`, `_set_vbus`,
`musb_host_work`) must agree with the image-derived values or analysis fails
closed. The analyzer reports six `address ...` fields in `analysis.status`.

Vendor module metadata is read from `/vendor/lib/modules/*.ko` (sorted).
Unreadable or unparseable `.ko` files are skipped; up to 64 valid modules are
parsed. Analysis fails if no valid metadata remains or if successfully parsed
modules disagree on vermagic, `module_layout` CRC, or
`.gnu.linkonce.this_module` size. Vermagic must match the kernel release and
`this_module` size must match the template; the `module_layout` CRC is
consistency-checked across vendor modules and patched into the template.

### Fail-closed validation

Config is rejected if KASLR (`CONFIG_RANDOMIZE_BASE`/`ARM_KASLR`), Thumb-2, or
module signatures are enabled, or if `CONFIG_MODULES`/`CONFIG_MODVERSIONS` is
missing. Analysis/patch failures (malformed boot/gzip/config/template,
address ambiguity, invalid/inconsistent vendor metadata, patch/write
verification failure) remove stale patched output, record exact `analysis:`
state/message and `missing:` fields in `analysis.status`, and refuse to load.
`finit_module` load errors and `--load-only` hash mismatches record
`analysis: failed` and `load status: failed (...)`, refuse to load, and may
leave the existing patched file in place.

## Custom kernel direct backend

The custom Qin F22 kernel (branch `qin-f22` at `5ecc369f3`) exposes the in-tree
`usb20_host.parameters.option` writable (`0644`) and publishes marker
`7f3c9a2e-4b1d-4e6a-9c5f-2d8b6a1e0f93` (`/proc/qin_f22_marker` and
`/proc/version`). On this backend the Magisk module writes `option=1` for host
and `option=2` for device (with the same external-power/TOCTOU/safety gates)
and never runs the analyzer or loads a `.ko`. `option` values `10`/`11` remain
available as VBUS diagnostics; the CLI does not write `0`. Same-mode
host/device writes are no-ops, and runtime PM is handled in-kernel.

## Build and tests

Analyzer build and module tests are driven by Gradle from the monorepo root;
the analyzer build task invokes Cargo directly:

```sh
# One-time crate prefetch for offline builds (uses Cargo.lock):
( cd magisk-module/analyzer && cargo fetch --locked )

./gradlew :magisk-module:buildAnalyzer        # static analyzer (Cargo --release --locked --offline + RUSTFLAGS)
./gradlew :magisk-module:testAnalyzer         # Cargo analyzer tests (offline, locked)
./gradlew :magisk-module:testModuleOffline    # offline Magisk runtime harness
./gradlew testAll                              # app unit tests + analyzer tests
./gradlew buildModule                          # deterministic Magisk zip
./gradlew buildBundle                          # bundled zip including companion app
```

The `buildAnalyzer` task invokes
`cargo build --release --locked --offline --target armv7-unknown-linux-musleabihf`
from `magisk-module/analyzer/` with `CARGO_TARGET_DIR` and the static/linker
`RUSTFLAGS` defined in `magisk-module/build.gradle.kts`. A bare `cargo build`
from that directory does not apply those flags and may require separate cross
linker configuration.

Analyzer unit tests can also be run directly with
`( cd magisk-module/analyzer && cargo test --offline --locked )`.

Optional manual template rebuild is not required by the default Gradle tasks
and no build helper/automation is tracked in this repository. A future manual
rebuild requires the pinned `planet-com/astro-kernel` source/config and an ARM
cross toolchain, must compile with `-fno-stack-protector`, and must reproduce
the same template post-processing (sentinel addresses, `0xdeadbeef` CRC,
zeroed 128-byte vermagic slot, version magic/metadata, and validation).

Template validation must keep checking zero undefined symbols, placeholder
`module_layout` CRC `0xdeadbeef` as the only `__versions` entry, four unique
sentinel words `0xdead0001..4` in `.data`, `.modinfo` with exactly one
`vermagic=` followed by a zeroed 128-byte slot at section end, and a present
`.gnu.linkonce.this_module` (size at least 64 and a multiple of 4) whose
`__this_module` symbol size matches the section. The analyzer compares
template `this_module` size against vendor modules (stock target `0x200`) and
rejects mismatches. Validators do not scan the whole file for embedded
release/vermagic strings or host paths.

## Verification status

- Host and on-device (stock boot_a, `/vendor/lib/modules`, `/proc/config.gz`)
  analysis returns `ok` with exact stock addresses and reproducible patched
  output (the same image/template produces the same patched bytes; the hash
  is recorded in `analysis.status`).
- Empty and all-zero kallsyms inputs produce identical addresses.
- KASLR/Thumb-2/module-sig configs, malformed boot/template, vendor metadata
  with no valid module or inconsistent valid modules, and load-only hash
  mismatch fail closed with recorded status and no load.
- Patched module loaded on the phone via `finit_module` (ARM syscall 379) with
  `action=0`, `state=off`, `vbus_on=N`; repeat load reports `already-loaded`.
- The template is never loaded; only the verified patched copy is.
