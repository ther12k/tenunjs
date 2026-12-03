---
okf_version: 0.2
title: "TN-204: tenun run android — one authored screen to an installed app, plus the tenun executable"
summary: "The authoring-to-device loop for the single-screen case: one TSX module that default-exports defineScreen (plus optional theme) is bundled with the JSX mode pinned, smoke-run in a script context, injected into a debug host APK, re-aligned to 16 KB, signed, installed, launched, and proven by a boot marker from the launched process and the packaged bundle. The command is a real executable with a stable exit-code contract, and everything that can fail is checked before the first slow or destructive step."
type: issue
status: in-progress
issue_id: "TN-204"
priority: "P0"
depends_on:
  - "TN-106"
  - "TN-133"
  - "TN-203"
---

# TN-204 — `tenun run android`, and the `tenun` executable

## Status note (2026-12-03)

Implemented on `feat/android-run-command` (`24448d1`), stacked on
TN-203's `1076f1b` — a fresh install crashes on its first tap without
that fix, so the two land together. Filed after the fact.

## Required outcome

An external developer types one command and gets their authored screen
running on a selected Android target, with no app-authored host globals,
Gradle edits, or manual adb steps.

## Design

- **Authoring contract**: the entry module default-exports
  `defineScreen({...})` and may export `theme`. The command generates the
  host wrapper from the public `ApplicationRuntime` +
  `installHostHandoff` contract (TN-133) — the same contract every host
  consumes.
- **Stage order**: arguments/platform → tools (`ANDROID_HOME`
  platform-tools and build-tools, `zip`, `unzip`) → keystore → output
  collision by file identity → Gradle wrapper → device state → bundle +
  smoke run → host identity → installed-package guard →
  inject/align/sign/verify → **atomic rename** onto `--out-apk` →
  install → launch → boot marker.
- **Fail-closed decisions**: native libraries are aligned with
  `zipalign -P 16` and the result is verified (a build-tools without
  `-P` reports that rather than publishing a 4 KB-only APK); the output
  APK changes only after `apksigner verify`; a failed `pm list packages`
  stops the run; "launched" requires the marker of the process this run
  started, for the packaged bundle; the bundle build pins
  `NODE_ENV=production` and reports the JSX mode; Windows device runs
  are refused.
- **Executable**: `bin/tenun.ts`, exit codes 0/1/2, dispatch and help
  rendered from the command registry, `run android --help` rendered from
  the same flag table the parser validates against.
- **Packaging**: Bun 1.4.0 links a workspace bin only along a dependency
  edge, so `@tenunjs/cli` is a root `devDependency`; the boundary
  scanner now covers `bin/` and strips a leading shebang before parsing.

## Out of scope

- Multi-screen applications, iOS, release signing, hot reload
  (TN-023, TN-042, TN-106).
- Physical-device IME/accessibility acceptance (TN-112).
- On-device instrumentation of the CLI itself; the device stages are
  covered by scripted fakes plus the recorded device run.

## Acceptance criteria

- [x] One command takes an authored screen to a launched app on a
      selected serial.
- [x] Exit codes 0/1/2 are tested through the real executable.
- [x] Every precondition fails before the first slow step.
- [x] A failed run leaves the previous output APK intact.
- [x] Published APK stays 16 KB page-aligned and verifies.
- [x] The tarball-only external install runs the command
      (`verify-consumer.sh`).
- [ ] Physical-device IME/accessibility journey (TN-112).

## Evidence

- Commit `24448d1`; 25 files, +2704/−19.
- 929 Bun tests / 0 fail, typecheck, manifest, consumer rehearsal,
  frozen install; Kotlin JVM tests and device-test compilation pass.
- Real-tool publish probe: the Gradle host APK is 16 KB-aligned, the
  legacy `zipalign -f -p 4` breaks it, the publish path keeps it, the
  signature verifies (`packages/cli/test/publish-probe.ts`).
- Device (Instabox `android-box`, Redroid 14 / API 34) through the
  installed command: scene 1137 bytes, install ok, boot marker
  `booted bundle: packaged, scene 1137 bytes`, accessibility tree
  `AUTHORED APP V2` / `Tap me` / `taps: 0 → 2`, published and installed
  digests equal.
