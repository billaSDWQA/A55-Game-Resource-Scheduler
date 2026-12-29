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
- CPU/GPU utilization and actual frequencies are not yet collected by this app.
- The app has not yet been verified on a physical SM-A5560. CI build success is not device-test success.

## Safety boundary

- Never replace, patch-install, or downgrade system GameTools or Game Optimizing Service (GOS).
- Never spoof Samsung signatures, caller identity, privileged permissions, or Binder trust.
- Never disable Samsung thermal management, SELinux, Knox, or Verified Boot.
- No root, ADB, flashing, installation, or device deployment is performed by CI.
- Any modified proprietary APK is test-only and must never be installed as a system app.

A modified APK cannot retain Samsung's original signing identity. Re-signing with a test key does not preserve privileged Binder access or OEM trust.

## Build

The GitHub Actions workflow `.github/workflows/android-build.yml` builds `:app:assembleDebug` on Ubuntu 24.04 with JDK 17 and Android SDK 35. Build run #3 completed successfully and uploaded `grs-debug-apk`. The extracted APK is 820,077 bytes with SHA-256 `deaf06023347db174fef1a9673653155b4ad9628deb7cedeb1d255f515b30a21`. The artifact is retained for seven days. The APK ZIP contains AndroidManifest.xml and three DEX files. This confirms packaging, not physical-device behavior.

## Next milestones

1. [x] Repository foundation and safety boundaries.
2. [x] Metadata-only APK inspector and unit tests.
3. [x] Foreground game monitor Android app skeleton.
4. [x] Android CI build workflow.
5. [x] CI successfully assembled the debug APK (run #3, commit `74f77a4`). Artifact ZIP SHA-256: `e57bea4fe43136ca3d99839f3b727a36100fc62cfef1d7566c98b8ec0efaab16`; extracted APK SHA-256: `deaf06023347db174fef1a9673653155b4ad9628deb7cedeb1d255f515b30a21`.
6. [ ] Add tests for foreground event parsing and classification.
7. [ ] Validate Usage Access behavior on the physical SM-A5560.
8. [ ] Add read-only CPU/GPU telemetry only after runtime node discovery and permission checks.
9. [ ] Consider bounded, reversible tuning only where a supported and verified control interface exists.
10. [ ] Inspect the exact owner-supplied GameTools APK separately; do not upload proprietary binaries to this public repository.

## Proprietary APK handling

The repository is public. Do not upload Samsung GameTools APKs, extracted DEX files, signing keys, or other proprietary binaries here. Any future inspection must use an appropriately private workspace and an owner-supplied APK with an independently approved SHA-256.

## License

No license is granted for Samsung proprietary binaries or assets. Project source licensing will be decided separately.
