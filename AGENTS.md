# AGENTS.md

## What this is

A Kotlin/Native Windows desktop app (Compose Multiplatform + miuix-mingw UI) for flashing MIUI/HyperOS ROMs via fastboot. Single `:app` module targeting `mingwX64`. ROOT images are patched offline on the PC before flashing.

## Build commands

All from repo root. **Windows only** — always use `gradlew.bat`.

```
gradlew.bat :app:linkReleaseExecutableMingwX64    # release build (primary)
gradlew.bat :app:linkDebugExecutableMingwX64      # debug build
gradlew.bat :app:compileKotlinMingwX64            # compile only, no link
gradlew.bat :app:mingwX64Test                     # unit tests, excludes OfflinePatchSmokeTest
gradlew.bat :app:offlinePatchSmokeTest "-PofflineSmokeBoot=D:\fixtures\boot.img" "-PofflineSmokeInitBoot=D:\fixtures\init_boot.img"
gradlew.bat :app:clean                            # clean outputs
```

Output: `app/build/bin/mingwX64/releaseExecutable/MiuixWinSample.exe`

## Post-link hook

The native link tasks track `META-INF/` as input, check the 42 expected relative paths under `META-INF/tools/` and copy the resources beside the executable. Missing, empty or unexpected bundled tools fail the build. The copy excludes `temp.gz`. The post-link hook also copies ANGLE DLLs, firmware, Compose resources and app icons.

## Architecture

- **Entrypoint**: `Main.mingw.kt` — `main()` → `SampleApp()` composable; all UI state lives here with `remember`.
- **FlashWorkflow.mingw.kt** — `executeFlashWorkflow()` extracts the package and prepares the selected image. `flashPreparedFirmware()` applies exclusions and replacements, requires a nonempty target list, checks the device product, validates local physical super metadata, resolves boot slots, and rejects oversized boot/init_boot images when the bootloader reports partition capacity before any state-changing fastboot command. A/B devices use slot A. Slotless devices use direct partition names. Dual-super packages flash `super_ext` first (before firmware) and `super` last, without blocking on `fastboot getvar partition-size:super*`.
- **RootPatchSupport.mingw.kt** — offline patchers built on `magiskboot.exe`: Magisk (ramdisk), KernelSU-LKM (ksuinit + kernelsu.ko in ramdisk), KernelPatch/FolkPatch/APatch (kptools on the decompressed kernel). Every patcher repacks, re-unpacks and verifies the result before it is flashed.
- **RootManagerSupport.mingw.kt** — pinned ROOT assets (release tags + SHA-256) and their resolution from `META-INF/tools`, with GitHub as a fallback for Magisk/KernelSU only.
- **PhysicalSuper.mingw.kt** — LP metadata parsing and size checks for `super` / `super_ext`.
- **Other `*.mingw.kt` files** — `FastbootSupport`, `PlatformToolsSupport`, `ProcessStreamSupport`, `RomPackageSupport`, `AppRuntimePaths`, `WindowsUnicodeSupport`, `RuntimeFileSupport`, `GithubAvatarSupport`, `WindowIconSupport`.
- **Pure UI files** (no `.mingw` suffix): `LiquidBottomBar`, `DampedDragAnimation`, `DragGestureInspector`, `InteractiveHighlight`.

## Bundled ROOT patch assets

`META-INF/tools/` (≈33 MB, committed) holds everything needed to patch without network access:

| Path | Content |
| --- | --- |
| `magisk/Magisk-v31.1.apk` | Official Magisk; payload is extracted from the APK at patch time |
| `kernelsu/<variant>/` | arm64 `ksuinit-aarch64` + the 8 GKI `kernelsu.ko` modules for `kernelsu-official`, `kernelsu-next`, `sukisu-ultra`, `resukisu` |
| `kernelpatch/kptools.exe` (+ `msys-2.0.dll`, `msys-z.dll`) | KernelPatch 0.13.9 Windows kptools |
| `kernelpatch/{folkpatch,apatch}/kpimg` | kpimg taken from the matching FolkPatch / APatch manager APK |

`tools/fetch-root-assets.ps1` re-downloads and verifies all of them. Hashes are pinned in both the script and `RootManagerSupport.mingw.kt`; bump them together. The app rejects any file whose hash does not match.

The runtime verifies both files in `META-INF` before starting the boot image tool.

| File | Required SHA-256 |
| --- | --- |
| `magiskboot.exe` | `9284ab86f910ae33821de23991cab244b89557ffa8adabdc4c42a3e5842ea312` |
| `cygwin1.dll` | `b62ee04c0d293df8335853e01e7ab8baaaf035ab3fa58236888537666ac22d7e` |

KernelPatch rejects previously patched kernels to preserve existing KPMs and authorization settings. An empty superkey selects manager authorization. The pinned kptools 0.13.9 accepts a custom hash-mode key via `-S KEY`, which exposes it in the child process command line during execution. All kptools calls use `CreateProcessW` and an anonymous pipe. Patch output is drained and discarded in memory.

Inputs with an AVB footer require a same-length output with a valid 1.0 footer and a bounded AVB0 header. Structural checks and patch-content readback run offline. Boot acceptance depends on the device's bootloader and verification policy.

## Removed: fake relock (伪装回锁)

Preview and execution share `isSkippedFlashPartition()`. It excludes `efisp`, `abl_loadelisp`, `abl_loadefisp` and their `_a`, `_b`, `_ab` aliases case-insensitively. The stock `abl` partition remains eligible.

## Composite build: miuix-mingw-ref

The UI library is resolved from `miuix-mingw-ref/` via `includeBuild`. It's a git submodule pointing to `https://github.com/YuKongA/miuix-mingw`. Run `git submodule update --init` if the directory is empty.

## Dependencies

Versions in `gradle/libs.versions.toml`: Kotlin 2.3.20, Compose 1.11.0-alpha04, miuix 0.9.0. Repositories include a custom `compose-mingw-maven-repository` from GitHub raw — this is required, not all artifacts are on Maven Central.

## Key gradle.properties flags

- `configuration-cache=false` — configuration cache is off
- `kotlin.mpp.applyDefaultHierarchyTemplate=false` — no default source set hierarchy
- `kotlin.native.binary.smallBinary=true` — optimized for binary size
- `kotlin.mpp.enableCInteropCommonization=true` — CInterop commonization enabled

## Verification

Run the unit, smoke and release link tasks above. The mandatory smoke suite needs an unmodified arm64 Android 12 5.10 GKI boot image with ramdisk, kallsyms and an AVB footer, plus a stock AVB `init_boot.img` with ramdisk. Default fixture locations are `fixtures/offline-patch/{boot,init_boot}.img` at the repository root. The task works on copies in `app/build/offline-patch-smoke`, derives a bare boot image using the stock footer, and fails if fixtures are missing. The two test tasks write separate XML and HTML reports and never contact a phone.

## CLAUDE.md is stale

`CLAUDE.md` predates offline patching and the bundled assets. Prefer this AGENTS.md.
