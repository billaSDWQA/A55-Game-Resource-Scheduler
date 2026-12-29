# A55 Game Resource Scheduler (GRS)

An Android companion app for foreground game classification, Root telemetry, and reversible load-based CPU/GPU minimum-frequency scheduling on Samsung Galaxy A55.

## Current implementation

- Android app module: Kotlin, minSdk 26, targetSdk 35.
- User-started foreground service with persistent notification.
- Foreground package detection using Android UsageStats events.
- Game classification using `ApplicationInfo.CATEGORY_GAME`.
- UI to grant Usage Access, start monitoring, and stop monitoring.
- CI workflow builds a debug APK and uploads it as a short-lived artifact.
- APK inspection tool validates package/version metadata, ZIP integrity, DEX headers/checksums, signing certificate information, and SDK metadata.

## Important limitations

- GRS 0.4.0 adds an opt-in Root tuning engine. It adjusts only CPU policy0/policy4 `scaling_min_freq` and the discovered `gpu_min_clock`; maximum frequencies, governors, Samsung thermal controls, SELinux and Verified Boot are not changed.
- Android Usage Access must be granted manually in system settings.
- Game detection depends on the app's Android category and usage events. Samsung-specific game classification is not yet integrated; false negatives are possible.
- Read-only CPU aggregate and per-core counters are sampled every two seconds, then mapped to CPU policies using `related_cpus` / `affected_cpus`. Each policy's current and maximum frequencies are displayed together.
- GPU devfreq current/maximum frequency and supported utilization formats are read where exposed. High-load/low-frequency conditions are flagged as diagnostic signals, not proof of a scheduler fault.
- All hardware telemetry and tuning commands use `su -c` and require explicit UID 0 verification. No unprivileged fallback is used. KernelSU/Magisk must authorize the app.
- GPU load availability depends on the kernel exposing a recognized read-only utilization node; missing nodes are reported rather than guessed.
- The tuning policy raises only the minimum-frequency floor in load bands (35%, 50%, 70%, 85%) and returns to the captured startup baseline when the game exits, tuning is disabled, or the service stops. Every write is read back; a failed write disables tuning. GPU tuning is skipped if GPU load is unavailable. This is a conservative first controller, not a replacement for Samsung's scheduler.
- The app has not yet been verified on a physical SM-A5560. CI build success is not device-test success. Process termination may prevent the graceful restore callback; reboot resets volatile sysfs settings. Do not enable tuning until the Root grant and node behavior are confirmed on-device.

## Safety boundary

- Never replace, patch-install, or downgrade system GameTools or Game Optimizing Service (GOS).
- Never spoof Samsung signatures, caller identity, privileged permissions, or Binder trust.
- Never disable Samsung thermal management, SELinux, Knox, or Verified Boot.
- No root, ADB, flashing, installation, or device deployment is performed by CI.
- Any modified proprietary APK is test-only and must never be installed as a system app.

A modified APK cannot retain Samsung's original signing identity. Re-signing with a test key does not preserve privileged Binder access or OEM trust.

## Build

The GitHub Actions workflow runs `:app:testDebugUnitTest` and `:app:assembleDebug` on Ubuntu 24.04 with JDK 17 and Android SDK 35. GRS v0.4.0 build run #54 passed (`:app:testDebugUnitTest` and `:app:assembleDebug`); artifact ZIP SHA-256 `9ca095b249ec3b73518a7ebe09497f3d6cc33b92a26eb963dea3ac11d54d8448`. Extracted APK is 845,673 bytes, SHA-256 `27f507dc5679b314d97a54588518c2b37113d03cd075c5e95880325a1ec8a2c8`; APK ZIP integrity check passed. Prior v0.3.1 build run #42 passed (`:app:testDebugUnitTest` and `:app:assembleDebug`) and uploaded `grs-debug-apk` (artifact ZIP SHA-256 `f807b2d88480f2717fc17755d5bc1ba98cbde20a4d4d1f51cc86305ac7f38bae`). The extracted APK is 839,677 bytes with SHA-256 `14e4beacdd3f0885f3f668e03d70bb56b54ef5ad4b258a529d1b508de4a6a621`; APK ZIP integrity check passed. Artifact retention is seven days. CI success confirms unit tests, compilation, and packaging—not physical-device behavior.

## Next milestones

1. [x] Repository foundation and safety boundaries.
2. [x] Foreground game classification and monitoring service.
3. [x] Root-only CPU/GPU telemetry with UID 0 verification.
4. [x] Reversible load-based CPU policy0/policy4 and GPU minimum-frequency controller.
5. [x] Explicit UI enable/disable control, per-write readback verification, and startup-baseline restore path.
6. [x] Unit tests for load-band decisions.
7. [x] Verify GRS 0.4.0 CI compilation, tests, and APK packaging (run #54).
8. [ ] Verify Root node discovery, writes, and restoration on physical SM-A5560.
9. [ ] Add thermal-state-aware controller thresholds after reading actual A55 thermal zones.
10. [ ] Evaluate Samsung game classification and safe system-resource arbitration; do not assume changing nice/cgroups is supported.
11. [ ] Multi-game frame-time, heat, and stability testing.
12. [ ] Final acceptance and release APK.

## Proprietary APK handling

The repository is public. Do not upload Samsung GameTools APKs, extracted DEX files, signing keys, or other proprietary binaries here. Any future inspection must use an appropriately private workspace and an owner-supplied APK with an independently approved SHA-256.

## License

No license is granted for Samsung proprietary binaries or assets. Project source licensing will be decided separately.
