# A55 Game Resource Scheduler (GRS)

An Android companion app for foreground game classification and monitoring on Samsung Galaxy A55, plus an isolated, metadata-only Samsung GameTools APK inspection pipeline.

## Current implementation

- Android app module: Kotlin, minSdk 26, targetSdk 35.
- User-started foreground service with persistent notification.
- Foreground package detection using Android UsageStats events.
- Game classification using `ApplicationInfo.CATEGORY_GAME`.
- UI to grant Usage Access, start monitoring, and stop monitoring.
- CI workflow builds a debug APK and uploads it as a short-lived artifact.
- APK inspection tool validates package/version metadata, ZIP integrity, DEX headers/checksums, signing certificate information, and SDK metadata.

## Important limitations

- This first app build is a **monitor**, not a CPU/GPU tuner. It does not write sysfs nodes, change governors, force clocks, or claim to boost game performance.
- Android Usage Access must be granted manually in system settings.
- Game detection depends on the app's Android category and usage events. Samsung-specific game classification is not yet integrated; false negatives are possible.
- Read-only CPU aggregate and per-core counters are sampled every two seconds, then mapped to CPU policies using `related_cpus` / `affected_cpus`. Each policy's current and maximum frequencies are displayed together.
- GPU devfreq current/maximum frequency and supported utilization formats are read where exposed. High-load/low-frequency conditions are flagged as diagnostic signals, not proof of a scheduler fault.
- All hardware telemetry is now collected through `su -c`; the output must explicitly confirm UID 0 or it is rejected. There is no unprivileged telemetry fallback. Root authorization is managed by KernelSU/Magisk. No sysfs writes are performed.
- GPU load availability depends on the kernel exposing a recognized read-only utilization node; missing nodes are reported rather than guessed.
- The app has not yet been verified on a physical SM-A5560. CI build success is not device-test success.

## Safety boundary

- Never replace, patch-install, or downgrade system GameTools or Game Optimizing Service (GOS).
- Never spoof Samsung signatures, caller identity, privileged permissions, or Binder trust.
- Never disable Samsung thermal management, SELinux, Knox, or Verified Boot.
- No root, ADB, flashing, installation, or device deployment is performed by CI.
- Any modified proprietary APK is test-only and must never be installed as a system app.

A modified APK cannot retain Samsung's original signing identity. Re-signing with a test key does not preserve privileged Binder access or OEM trust.

## Build

The GitHub Actions workflow runs `:app:testDebugUnitTest` and `:app:assembleDebug` on Ubuntu 24.04 with JDK 17 and Android SDK 35. GRS v0.3.1 build run #42 passed (`:app:testDebugUnitTest` and `:app:assembleDebug`) and uploaded `grs-debug-apk` (artifact ZIP SHA-256 `f807b2d88480f2717fc17755d5bc1ba98cbde20a4d4d1f51cc86305ac7f38bae`). The extracted APK is 839,677 bytes with SHA-256 `14e4beacdd3f0885f3f668e03d70bb56b54ef5ad4b258a529d1b508de4a6a621`; APK ZIP integrity check passed. Artifact retention is seven days. CI success confirms unit tests, compilation, and packaging—not physical-device behavior.

## Next milestones

1. [x] Repository foundation and safety boundaries.
2. [x] Metadata-only APK inspector and unit tests.
3. [x] Foreground game monitor Android app skeleton.
4. [x] Android CI build workflow.
5. [x] CI successfully assembled the initial debug APK (run #3, commit `74f77a4`).
6. [x] Extract foreground event state tracking and add unit tests for event ordering, app switching, background events, and game category.
7. [x] Add root-only CPU/GPU sysfs telemetry probe with explicit UID 0 verification and no unprivileged fallback.
8. [x] Add per-cluster CPU load mapping and compare current frequency with the discovered maximum.
9. [x] Add bounded high-load/low-frequency diagnostic flags and unit tests for counter math, GPU load formats, and CPU-list parsing.
10. [ ] Validate Usage Access and every telemetry node on the physical SM-A5560 under idle, game, and thermal load.
11. [ ] Design bounded, reversible tuning only after physical telemetry is validated; preserve Samsung thermal management.
10. [ ] Design bounded, reversible tuning only after telemetry is validated; preserve Samsung thermal management.
11. [ ] Inspect the exact owner-supplied GameTools APK separately; do not upload proprietary binaries to this public repository.

## Proprietary APK handling

The repository is public. Do not upload Samsung GameTools APKs, extracted DEX files, signing keys, or other proprietary binaries here. Any future inspection must use an appropriately private workspace and an owner-supplied APK with an independently approved SHA-256.

## License

No license is granted for Samsung proprietary binaries or assets. Project source licensing will be decided separately.
