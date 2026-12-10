# NyawitersMBG — Engineering Log

## Refactor branch
refactor/universal-driver-safety-overlay

This log replaces outdated implementation notes. The current goal is universal inspection and safe driver management across GPU vendors, ELF ABIs and supported Android versions. No specific handset is the architecture baseline.

## Safety baseline

- Custom Vulkan loading and native interception are fail-closed.
- Root carrier Apply/Remove is fail-closed until isolated overlays, complete backups and verified rollback exist.
- Native Android GLES, Vulkan, HWUI and Skia system configuration must remain untouched.
- A patched APK or running process is not proof that a custom driver is active.
- SkiaVK/SkiaGL renderer selection remains system-managed; this application reports the safety boundary rather than writing global HWUI properties.

## Master implementation order

1. **Universal scanner and ZIP inventory** — in progress. Added recursive archive/directory inspection for JSON and native shared objects; standalone .so imports are packaged for inventory.
2. **ELF parser and dependency mapping** — in progress. Added ELF class, machine, ABI, SONAME and DT_NEEDED inspection without loading native code.
3. **Universal GPU identification** — in progress. Added vendor-neutral classification for Qualcomm, ARM, Samsung, Imagination, NVIDIA, AMD, Intel, Apple, Broadcom and Vivante; unknown signals remain unverified.
4. **Vendor compatibility parser and badges** — in progress. Added explicit vendor and ABI hints while retaining Adreno generation parsing.
5. **Cross-vendor compatibility metadata** — in progress. Local inventory is attached to driver metadata and used in selection compatibility checks; coverage still requires more source-specific fixtures.
6. **GLES/Vulkan management** — safety-first baseline. No global routing or custom Vulkan load is enabled; native GLES/Vulkan are preserved.
7. **Root Apply/Remove, backup and rollback** — locked. Previous carrier mutation paths could overwrite unrelated files and did not guarantee restoration.
8. **Native/HWUI protection and runtime overlay** — partial. UI distinguishes APK patch metadata from unverified runtime state and reports process activity. It does not claim successful driver loading.
9. **Final audit and testing** — pending successful CI and physical-device validation.

## Current code changes

- Removed active legacy graphics-routing toggle/configuration API and UI.
- Disabled bootstrap native driver loading before any custom library extraction or hook initialization.
- Disabled native bridge initialization and global loader-hook installation.
- Disabled unsafe root carrier mutation paths.
- Added universal artifact inventory models and a read-only scanner for ZIP/APK, directory, JSON, .so and ELF contents.
- Added ABI and dependency information to driver selection details.
- Added universal GPU vendor classification and vendor/ABI compatibility hints.
- Updated UI labels to distinguish patched, running and runtime-unverified states.
- Updated Android CI to cancel superseded builds and publish the Debug APK artifact after verification.

## Validation policy

Do not mark a phase complete based only on source changes. Required evidence includes:
- CI compilation and unit tests.
- ZIP/JSON/ELF fixtures covering multiple architectures and malformed inputs.
- Compatibility fixtures for multiple GPU vendors and Android API ranges.
- Device-side confirmation that stock graphics and HWUI remain intact.
- Explicit runtime evidence before showing a custom driver as working.
