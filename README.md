# A55 Resource Scheduler (GRS)

Android companion app for global, load-based CPU/GPU minimum-frequency scheduling on Samsung Galaxy A55.

## Current implementation

- Kotlin Android app, minSdk 26, targetSdk 35.
- User-started foreground service with persistent notification.
- Global CPU/GPU tuning: foreground game detection is informational only and never gates tuning.
- Root-only telemetry and reversible load-based CPU policy0/policy4 and GPU minimum-frequency control.
- UI to start monitoring, enable/disable global tuning, and stop monitoring.
- CI builds a debug APK and uploads it as an artifact.

## Global resource policy

- When enabled, CPU/GPU telemetry and demand-based tuning run regardless of foreground app, game category, or missing foreground information.
- Usage Access is optional and used only to display foreground diagnostics.
- The controller raises CPU/GPU minimum-frequency floors according to measured load. It does not pin minimum clocks permanently at maximum; maximum clocks remain available to the platform.
- Only CPU policy0/policy4 `scaling_min_freq` and discovered GPU `gpu_min_clock` are controlled. Maximum-frequency nodes, governors, Samsung thermal controls, SELinux, and Verified Boot are not changed.
- GPU tuning requires a readable supported GPU-load telemetry node. If GPU utilization is unavailable, GPU control is skipped and reported.
- Every root operation verifies UID 0 and reads back writes. A failed tuning operation disables tuning and attempts to restore captured startup floors.
- Stopping the service attempts to restore startup floors. A force-killed process may not run graceful restoration; reboot resets volatile sysfs values.

## Permissions and device validation

- No Usage Access permission is required for global tuning.
- Hardware telemetry and tuning use `su -c` and require explicit UID 0 verification. KernelSU/Magisk must authorize the app.
- This build has not yet been verified on a physical SM-A5560. CI success is not device-test success. Validate node discovery, supported values, write/readback, restoration, thermal behavior, and stability before unattended use.

## Safety boundary

- Keep Samsung thermal management and hardware safety limits enabled.
- Never spoof Samsung signatures, caller identity, privileged permissions, or Binder trust.
- Never disable SELinux, Knox, or Verified Boot.
- Do not replace or patch-install system GameTools/GOS.
- CI does not install or deploy to the phone.

## Build

GitHub Actions runs unit tests and `:app:assembleDebug`. The v0.5.0 global-mode source change requires a fresh CI run. CI success confirms tests, compilation, and packaging—not physical-device behavior.

## Next milestones

1. [x] Root-only CPU/GPU telemetry.
2. [x] Reversible load-based CPU/GPU minimum-frequency controller.
3. [x] Global tuning independent of foreground app/game classification.
4. [ ] Verify Root node discovery, writes, and restoration on physical SM-A5560.
5. [ ] Add thermal-state-aware thresholds using verified A55 thermal zones.
6. [ ] Add watchdog/crash recovery and supported-frequency quantization.
7. [ ] Multi-app frame-time, heat, and stability testing.

## Proprietary APK handling

Do not upload Samsung GameTools APKs, extracted DEX files, signing keys, or other proprietary binaries to this public repository.

## License

No license is granted for Samsung proprietary binaries or assets. Project source licensing will be decided separately.
