---
okf_version: 0.2
title: "TN-204: tenun run android — one authored screen to an installed app, plus the tenun executable"
summary: "The authoring-to-device loop for the single-screen case: one TSX module that default-exports defineScreen (plus optional theme) is bundled with the JSX mode pinned, smoke-run in a script context, injected into a debug host APK, re-aligned to 16 KB, signed, installed, launched, and proven by a boot marker with a committed scene from the launched process and the packaged bundle. The command is a real executable with a stable exit-code contract, and every check that does not need the built host APK runs before the first slow or destructive step."
type: issue
status: closed
issue_id: "TN-204"
priority: "P0"
depends_on:
  - "TN-133"
  - "TN-203"
---

# TN-204 — `tenun run android`, and the `tenun` executable

## Status note (2026-12-04, closed)

Landed in [PR #295](https://github.com/ther12k/tenunjs/pull/295),
squash-merged to `main` as `22ac1ff` (branch commits `893fdf0` and
the pre-merge review fixes in `fa83e4f`). Stacked on TN-203 (`cda89d0`):
a fresh install crashes on its first tap without that fix, so the two
landed together. Filed after the fact. The `main` push run at `22ac1ff`
passed 8/8 jobs on the first attempt (60 instrumented tests on the
emulator, `DEVICE ACCEPTANCE PASS`).

Dependency correction (2026-12-15): this issue was filed with TN-106
among its dependencies, and TN-106 is still open. TN-204 never required
it finished — it is the Android-only build/run/package slice of TN-106's
scope, lists that wider scope under "Out of scope", and its actual
prerequisites were TN-133 (the host-handoff contract) and TN-203 (the
first-tap crash). TN-106 was removed from `depends_on` here and in the
index rather than waived, so this closure does not rest on an open
issue.

Residuals, still open and not silently dropped (pre-merge review;
none filed as issues yet):

- The landed command was not run end-to-end on a device after the
  review fixes; the recorded device run is of `893fdf0`. `fa83e4f` is
  covered by the scripted device fakes, the real-tool publish probe,
  and CI. It changed the alignment step, the committed-scene
  requirement (boot marker and `MainActivity`), and command dispatch.
- A top-level `console.log` passes the bundle smoke run, whose context
  exposes `console`, but the device bridge registers only
  `tenun_commit` and `tenun_host_call`: there is no `console` on
  device (read from the bridge code, not run on a device). Authors
  have no on-device log API.
- Only `--flag value` parses; `--flag=value` is refused as an unknown
  option.
- The bundle is written next to the output APK before its smoke run,
  so a bundle that fails the smoke run stays on disk.
- The host-overwrite guard compares file identity before the Gradle
  build, so an `--out-apk` aimed at a not-yet-built host output is
  not caught.
- `bin.test.ts` compares a resolved real path with an unresolved one;
  that should fail wherever the temporary directory is behind a
  symbolic link (macOS). Not run there.
- No negative tests for the "exactly one asset" guard, the package-id
  check, or theme wiring.
- The OTA trial path in `MainActivity` still counts the engine's `{}`
  answer as a committed scene. The boot marker was fixed; this path
  was left as OTA scope.
- The physical-device IME/accessibility journey stays with TN-112.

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
  `-P` fails the run rather than publishing a 4 KB-only APK); the output
  APK changes only after `apksigner verify`; a failed `pm list packages`
  stops the run; "launched" requires the marker of the process this run
  started, for the packaged bundle, with a committed scene (the engine's
  `{}` answer is not one); the bundle build pins `NODE_ENV=production`
  and reports the JSX mode; Windows device runs are refused.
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
- [x] Every precondition that does not need the built host APK fails
      before the first slow step. The already-installed check needs the
      host's package id, so with `--host-project` it runs after the
      Gradle build.
- [x] A failed run leaves the previous output APK intact.
- [x] Published APK stays 16 KB page-aligned and verifies.
- [x] The tarball-only external install runs the command
      (`verify-consumer.sh`).
- [ ] Physical-device IME/accessibility journey (TN-112).

## Evidence

- Branch commit `893fdf0` (25 files, +2704/−19) plus the review fixes
  in `fa83e4f`, landed on `main` as `22ac1ff` (#295).
- 929 Bun tests / 0 fail, typecheck, manifest, consumer rehearsal,
  frozen install; Kotlin JVM tests and device-test compilation pass.
- Real-tool publish probe: the Gradle host APK is 16 KB-aligned, the
  legacy `zipalign -f -p 4` breaks it, the publish path keeps it, the
  signature verifies (`packages/cli/test/publish-probe.ts`).
- Pre-merge review (2026-12-04): with every tool from build-tools
  34.0.0, `893fdf0` published an APK with only a warning, and that APK
  failed `zipalign -c -P 16 4` (both native libraries off by 8192
  bytes). apksigner 36.0.0 re-aligns while signing, which hid this
  whenever only zipalign was old. Fixed in `fa83e4f` (10 files,
  +174/−61): the run is refused with `TJ_ERR_RUN_TOOL` and nothing is
  published. On that commit: typecheck, 931 Bun tests / 0 fail,
  manifest, 144 Kotlin JVM tests, device-test compilation, and the
  probe's refusal leg (`legacyRefused=true`). The device run was not
  repeated for `fa83e4f`.
- Device (Instabox `android-box`, Redroid 14 / API 34) through the
  installed command: scene 1137 bytes, install ok, boot marker
  `booted bundle: packaged, scene 1137 bytes`, accessibility tree
  `AUTHORED APP V2` / `Tap me` / `taps: 0 → 2`, published and installed
  digests equal.
