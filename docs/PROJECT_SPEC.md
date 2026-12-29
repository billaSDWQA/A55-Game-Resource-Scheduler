# Project Specification

## Objective
Build a safe Samsung Galaxy A55 global resource scheduler. When explicitly enabled, CPU/GPU load-based tuning applies regardless of foreground app or Android game classification. Foreground identity is diagnostic only and must never gate tuning.

## Scheduler principles

1. Run CPU/GPU telemetry and demand-based minimum-frequency tuning independently of foreground package/game classification.
2. Treat utilization and measured frequency as separate signals.
3. Raise minimum-frequency floors according to demand; do not pin clocks permanently at maximum.
4. Preserve calls, audio, input, notifications, and system responsiveness.
5. Keep Samsung thermal management and hardware safety limits enabled.
6. Snapshot, validate, apply, read back, and restore on failure or exit.
7. Usage Access is optional and only provides foreground diagnostics.

## Hardware context

Target: Samsung SM-A5560 / Galaxy A55 / Exynos 1480 / Xclipse 530. Historical owner tests reported CPU policy0/policy4 min/max/governor nodes and GPU min/max/governor nodes accepting same-value writes and readback. These are historical observations; discover and validate nodes at runtime.

## Acceptance criteria

- Global tuning remains active with games, non-game apps, home screen, or unavailable foreground classification.
- Usage Access is not required.
- CPU/GPU sampling and tuning are independent of foreground detection.
- Each write is read back; failures disable tuning and attempt restoration.
- Stop/disable attempts to restore captured baselines.
- Physical SM-A5560 testing validates node behavior, thermal response, and stability before release.

## Safety boundaries

Never disable thermal protection, SELinux, Verified Boot, or Knox. Never bypass Samsung signature checks, spoof Binder identity, or replace system GameTools/GOS.
