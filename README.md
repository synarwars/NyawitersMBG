# NyawitersMBG

NyawitersMBG is an Android graphics-driver inventory, compatibility-analysis, APK-management and diagnostics project. Its architecture is being refactored for **vendor-, ABI- and Android-version-neutral operation** rather than assuming one Qualcomm device family.

> **Safety status:** custom Vulkan injection and root carrier mutation are currently fail-closed. The application does not replace Android's native GLES/Vulkan drivers or modify HWUI/Skia renderer settings. APK patch metadata can be inspected, but a patched package is not evidence that a custom driver is loaded.

## Current capabilities

- Scan driver ZIP/APK archives as complete packages, not just one meta.json or one hard-coded .so.
- Recursively inspect JSON metadata and enumerate native .so objects.
- Read ELF class, machine architecture, ABI, SONAME and DT_NEEDED dependencies without loading the library.
- Import driver ZIP archives and standalone .so files (standalone libraries are wrapped for inspection).
- Detect common GPU vendor families from available renderer and hardware signals; unknown results remain explicitly unverified.
- Parse explicit vendor and ABI hints from release metadata and local package metadata.
- Inspect installed Android applications and report patch metadata separately from runtime verification.
- Preserve native Android GLES, Vulkan and HWUI/Skia behavior. SkiaVK/SkiaGL remain system-managed and read-only in this application.
- Keep root driver Apply/Remove locked until isolated overlays, backups and tested rollback are implemented.

## Nine master phases

1. Universal scanner and ZIP driver inventory.
2. ELF parser and dependency mapping.
3. Universal GPU identification across vendors.
4. Vendor compatibility parser and badges.
5. Cross-vendor compatibility metadata.
6. GLES/Vulkan management with native-system safety.
7. Root Apply/Remove, backup and rollback.
8. Native/HWUI protection, runtime status and Driver Version Overlay.
9. Final audit and testing.

These phases are being implemented in order. Partial metadata or a successful APK patch must never be presented as proof of runtime driver compatibility.

## Build and download

GitHub Actions builds the Debug APK and runs unit tests. To download a build:

1. Open the repository's Actions tab.
2. Open the latest successful Android CI run for the refactor branch or pull request.
3. Download the NyawitersMBG-debug-apk artifact.

A downloadable artifact is published only when the workflow's build and verification steps succeed. A CI build is not a substitute for physical-device runtime testing.

## Repository modules

- app/ — Android UI, installed-app scanner, patch orchestration and diagnostics.
- drivers/ — source catalog, archive inventory, ELF/JSON inspection, GPU identification and compatibility metadata.
- patcher/ — APK manifest/DEX patching and signing.
- bootstrap/ — application component bootstrap; custom graphics loading is currently disabled.
- bridge/ — native bridge; custom driver hooks are fail-closed.
- privileged/ — Shizuku/root IPC and safety-locked root driver management.
- spike/vkprobe/ — Vulkan diagnostic probe.

## Safety principles

- Never delete or overwrite unrelated system libraries.
- Never change global graphics settings as a shortcut for per-app behavior.
- Never alter native GLES/Vulkan or HWUI/Skia system components.
- Treat every unknown vendor, ABI, dependency or runtime state as **unverified**, not compatible.
- Require verified backups and rollback before enabling privileged driver changes.

## License

GNU Affero General Public License v3. See LICENSE.
