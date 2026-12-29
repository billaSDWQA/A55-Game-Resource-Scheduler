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
2. [ ] Reproducible offline APK inspection: SHA-256, manifest, DEX inventory, package/version, minSdk and signing certificate.
3. [ ] Fail-closed patch validation: exact target version, method descriptor, unique anchor, register use, and DEX layout.
4. [ ] Build validation: pinned Android SDK / Build Tools, D8, Apktool, zipalign, apksigner.
5. [ ] CI evidence: logs, hashes, certificate comparison, machine-readable report; never publish the proprietary source APK.
6. [ ] Companion-app path using public Android APIs and user-granted permissions.

## Current status

Stage 1 is committed. Real APK transformation is blocked until the exact owner-supplied GameTools APK is provided and independently inspected. No APK binary is currently stored in this repository.

## Input handling

Keep the original APK outside Git, in a private local workspace, at `input/GameTools_Dream.apk`. The inspection pipeline must refuse to patch if the package, version, DEX structure, or approved SHA-256 differs from the reviewed input.

## License

No license is granted for Samsung proprietary binaries or assets. Project source licensing will be decided separately.
