# Project Specification

## Objective
Build a safe Samsung Galaxy A55 game-resource scheduler research project. The intended scheduler must prioritize whichever foreground app Android/Samsung classifies as a game, not hard-code Wuthering Waves. Preserve system responsiveness for calls, audio, input, notifications, and thermal control.

## Architecture boundaries

- **Companion mode (preferred):** normal Android app; public APIs; user-granted permissions; no root, bootloader changes, privileged API assumptions, or system APK replacement.
- **Offline GameTools research:** inspect a user-supplied APK in an isolated workspace. Any transformed APK is test-only and must never be installed as a system app.
- **Device validation:** only after a safe companion build exists, with explicit user approval and reversible settings. Never disable thermal protection.

## Hardware facts supplied by the project owner

The target is Samsung SM-A5560 / Galaxy A55 / Exynos 1480 / Xclipse 530. Historical root tests reported CPU policy0 and policy4 min/max/governor nodes accepting same-value write/readback, and GPU min/max/governor nodes accepting same-value write/readback. These are historical observations, not permission to assume root access or current node availability. Re-discover and validate all nodes at runtime before any future control implementation.

## Scheduler design principles

1. Detect foreground game state from supported APIs and Samsung-provided classification where available.
2. Treat CPU/GPU utilization and measured frequency as separate signals; high load with low frequency is a diagnostic condition, not proof of a faulty governor.
3. Prefer bounded, demand-driven boosts over permanent maximum clocks.
4. Reserve responsiveness for non-game system work.
5. Keep Samsung thermal management and hardware safety limits enabled.
6. Apply changes transactionally: snapshot, validate, apply, read back, monitor, restore on failure or exit.
7. A UI panel must be optional; closing it must not silently terminate an explicitly enabled background service.

## Offline APK inspection acceptance criteria

- Input is owner-provided and never committed to Git.
- Record SHA-256, file size, signing certificate digest, package name, version code/name, minSdk, targetSdk, and DEX entry inventory.
- Fail closed on missing tools, malformed APK, unknown package/version, ambiguous DEX layout, or mismatched approved hash.
- No patching occurs in the inspection-only stage.
- Output report contains metadata only; do not include proprietary APK contents.

## DEX patching gate

No patch is authorized until the exact APK is inspected. A future patcher must validate the full containing method and descriptor, exact unique insertion point, register bounds/types, control-flow validity, and DEX count/loader compatibility. A matching text fragment alone is insufficient. If any invariant is uncertain, abort without modifying the APK.

## Non-goals

- Bypassing Samsung signature checks or Binder caller verification.
- Spoofing package identity or privileged permissions.
- Disabling thermal management, Verified Boot, SELinux, or Knox.
- Installing modified GameTools/GOS or writing to system partitions.
- Assuming root, Shizuku privileges, or device connectivity.
