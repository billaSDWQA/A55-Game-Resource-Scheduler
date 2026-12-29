# A55 Game Resource Scheduler (GRS)

A research project for a Samsung Galaxy A55 companion scheduler and a **non-installable, test-only** analysis pipeline for Samsung GameTools.

## Safety boundary

- Never replace, patch-install, or downgrade the system GameTools or Game Optimizing Service (GOS).
- Never attempt to spoof Samsung signatures, caller identity, privileged permissions, or Binder trust.
- Never disable Samsung thermal management or Verified Boot.
- Modified APK output is **TEST_ONLY / NOT FOR INSTALLATION**.
- The original Samsung APK must be supplied by the project owner. Never download it from the device or third-party mirrors.
- CI performs no ADB, root, flashing, installation, or device deployment.

A modified APK cannot retain Samsung's original signing identity. Re-signing with a test key will not preserve privileged Binder access or OEM trust.

## Development checklist

1. [x] Repository foundation and safety boundaries.
2. [x] Metadata-only APK inspector with ZIP integrity and DEX header/checksum validation.
3. [x] Unit tests for DEX integrity checks and fail-closed behavior.
4. [x] GitHub Actions source-validation workflow (latest run pending).
5. [x] Manual private-release APK inspection workflow with SHA-256 approval gate.
6. [ ] Validate inspection against the exact owner-supplied GameTools APK.
7. [ ] Only then decide whether any offline DEX transformation is technically valid. Never bypass Samsung signing or Binder trust.
8. [ ] Companion-app implementation and device validation using supported public APIs.

## Current status

Stage 1 is committed. Real APK transformation is blocked until the exact owner-supplied GameTools APK is provided and independently inspected. No APK binary is currently stored in this repository.

## Input handling

Keep the original APK outside Git, in a private local workspace, at `input/GameTools_Dream.apk`. The inspection pipeline must refuse to patch if the package, version, DEX structure, or approved SHA-256 differs from the reviewed input.

## License

No license is granted for Samsung proprietary binaries or assets. Project source licensing will be decided separately.
