---
okf_version: 0.2
title: "External consumer guide"
summary: "Commands that actually work today for building a TenunJS application outside this monorepo, from packed package tarballs — including the exact boundaries where preview and Android paths stop."
type: guide
status: accepted
---

# External consumer guide (prototype stage)

This guide records a rehearsal performed on 2026-09-21 against baseline
`67bb67597d75ab99f0b88ad18369d816beadd51c`: a small task-list application
was created **outside the monorepo**, installed from packed package
tarballs, type-checked, and compiled through both automatic-JSX
transforms. The fixture lives at `consumers/tasks-app/`. Everything below
was executed twice in two clean directories with byte-identical output.

No package is published to any registry. `bun pm pack` produces private
tarballs; the pinned toolchain is bun 1.4.0 / TypeScript 7.0.2.

## What works today

### 1. Pack the packages (inside a pinned framework checkout)

```sh
git checkout 67bb67597d75ab99f0b88ad18369d816beadd51c
bun install --frozen-lockfile
mkdir -p /path/to/app/vendor
for p in protocol jsx-runtime core widgets navigation; do
  (cd packages/$p && bun pm pack)
done
mv packages/*/tenunjs-*.tgz /path/to/app/vendor/
```

`bun pm pack` rewrites the workspace `workspace:*` dependencies to
concrete versions (`0.1.0`) and preserves the `exports` map, including
both automatic-JSX subpaths.

### 2. Install the application (outside the monorepo)

The application has its own `package.json`, `bun.lock`, and
`tsconfig.json` (see the fixture). Two facts are load-bearing:

- **`resolutions` are required while packages are unpublished.** The
  packed tarballs depend on `@tenunjs/*` by registry version spec
  (`"0.1.0"`), and nothing exists on npm, so a plain install fails with
  `failed to resolve`. Pinning every `@tenunjs/*` package to its vendored
  tarball via the `resolutions` field resolves the whole tree locally.
  Once packages are published (TN-123 owns packaging policy), this field
  goes away.
- bun 1.4.0's `bun pm pack --pack-destination` is not honored; tarballs
  land in the package directory and must be moved by hand.
- bun 1.4.0's `bun build --tsconfig-override` prints a harmless
  "Internal error: directory mismatch" warning; the build completes and
  the transform choice is verified by the checks above.

```sh
cd /path/to/app
bun install
```

Dependency-set precision — what is local and what is not:

- **No registry-hosted TenunJS packages are needed.** The lockfile
  records all five `@tenunjs/*` packages as `file:vendor/…` tarball
  resolutions (that positive lockfile evidence is what the rehearsal
  script asserts).
- **The setup is not offline.** `typescript` and `@types/bun` (the
  toolchain) install from the npm registry, and bun's global package
  cache means two fresh application directories are not two empty-cache
  installation environments. The local-only claim covers the TenunJS
  package set, not the toolchain or cache state.

### 3. Author and compile

The fixture is a task-list-shaped authoring and compilation exercise,
deliberately input-less — it is not a functional task-entry application
(the later TN-160 TextField is exercised by Day Plan; this packaging
rehearsal keeps its original input-less fixture).

```sh
bun run typecheck      # tsc --noEmit, BOTH jsx: react-jsx and react-jsxdev
bun run build:app      # NODE_ENV=production bun build …  → jsx/jsxs from ./jsx-runtime
bun run build:app:dev  # bun build …                     → jsxDEV from ./jsx-dev-runtime
bun run check:runtimes # asserts jsx, jsxs, Fragment, jsxDEV are real functions
```

Type-checking and bundling are separate layers on purpose: bun's
bundler documentation states plainly that bundling does not replace
`tsc` type checking, so the rehearsal runs both.

Verified properties (this is packaging coverage for TN-020's dual
automatic-JSX entry points):

- TypeScript resolves the TS-source packages from `node_modules` under
  `moduleResolution: "bundler"` — including both subpath exports.
- **Behavior of the pinned bun 1.4.0 toolchain** (recorded so future
  callers need not rediscover it): the automatic JSX transform picks
  the **production** subpath when `NODE_ENV=production` (zero `jsxDEV`
  references in the output) and the **development** subpath otherwise
  (only `jsxDEV` references). That is why `build:app` sets the variable
  explicitly and the rehearsal script asserts the resulting output
  rather than trusting ambient environment.
- The production bundle is repeatable within the tested inputs: two
  independent pack → install → build runs with the pinned toolchain
  (bun 1.4.0, TypeScript 7.0.2, `react-jsx`, `NODE_ENV=production`)
  produced byte-identical `main.js`. This is repeatability across
  runs — not a claim across Bun versions, operating systems, or build
  configurations.

Application-only iteration was exercised: a label change ("Clear done" →
"Clear completed"), a layout change (root `Column gap` `md` → `lg`), and
an action change (a new `toggleAll` action wired to a new button) — all
inside `src/`, framework untouched, every check still green.

## Where the path stops today (recorded boundaries)

These are **not** defects fixed by this guide; each is an unfinished
subsystem with a designated owner. Do not work around them by importing
example files — that defeats the boundary this rehearsal tests. Do not
duplicate the example renderer inside a consumer fixture either: that
would make a rehearsal pass while preserving the underlying product gap.

| Missing capability (today) | Evidence | Owner |
|---|---|---|
| Resolve and package an **arbitrary external application entry** into a host-consumable artifact | `bundle-lib.ts:16` compiles a hard-coded gallery entry; `device-entry.ts:2` imports the example-private `GalleryRuntime` | TN-023 (runtime-compatible bundle/bytecode compiler, status: ready/not implemented) |
| Supply an external application to the **browser preview** (today a fixed shell with hard-wired screens) | `examples/gallery-preview/index.html:41` loads a fixed `./preview.js`; `runtime.ts` hard-wires the 16 gallery screens; no generic "load this app bundle" entry | TN-042 (renderer-neutral display list); its integration relationship to TN-023 should be made explicit when either is scheduled |
| Make the **runtime/lowering functionality available outside `examples/`** as a public contract — **partially closed**: the scene model + `layoutScreen` lowering are now public in `@tenunjs/widgets` (TN-133 extraction slice; this fixture's `scripts/produce-scene.ts` emits a host-consumable scene from tarballs only, digest-checked in CI). Still example-side: execution/orchestration (`GalleryRuntime`), snapshot restore, `runApp` host binding | lowering now public; execution/orchestration still lacks an owner-recorded public contract | TN-133 (owns the contract; the row shrinks as its slices land) |
| Public **text-input widget** — narrow prototype now implemented | `@tenunjs/widgets` exports TN-160's controlled single-line TextField; Day Plan exercises its browser/Android adapter path. This rehearsal remains input-less and therefore supplies no editing evidence. | TN-160 (single-line slice); TN-079 and related M4 issues retain broader forms/platform responsibilities |

Consequence: an external app can currently be **installed, authored,
type-checked, and compiled** entirely from package artifacts, but it
cannot yet be previewed in a browser or packaged for the Android
prototype without importing monorepo example code. TN-023 **coordinates
the missing route** — it owns resolving and packaging an external entry —
but it does not absorb the preview, widget, or runtime-publicization
responsibilities, which stay with TN-042, TN-079, and a yet-unrecorded
public-contract decision respectively. Closing the gap means finishing
those owned pieces, not extending this guide or the fixture.

## Addendum — 2026-09-26: the runtime-publicization boundary closed (TN-133 slices 1+2)

The third boundary row above ("runtime/lowering functionality available
outside `examples/`") is now closed at the contract level, in two stacked
steps against this guide's recorded gaps:

1. **Lowering public** (slice 1, PR #211): the display-list scene model
   and `layoutScreen` moved verbatim into `@tenunjs/widgets`; this
   fixture's `produce-scene.ts` already consumes them from tarballs (see
   above), and the ui-kit module became a compatibility shim.
2. **Execution + host handoff public** (slice 2, stacked on #211):
   `@tenunjs/widgets` additionally owns `ApplicationRuntime` — the
   screen-session loop, host-verb dispatch, and `STATE_SCHEMA`-versioned
   snapshots, fail-closed on unknown screens/verbs/tap targets/snapshots
   and after dispose — plus `installHostHandoff`, the commit/dispatch
   adapter the Android bridge consumes. The Android device entry now
   composes the public contract; `runApp` in `@tenunjs/core` remains the
   minimal entry convenience and gains no host binding from this slice.

The consequence above narrows accordingly: an external app still cannot
be **packaged for the Android prototype or previewed in a browser**
without example code — those are TN-023 (arbitrary-entry packaging) and
TN-042 (preview shell integration), unchanged — but the execution and
lowering contract it will target is now public package API, and
`@tenunjs/widgets` declaring `@tenunjs/core` is part of that boundary
decision (the dependency policy map is updated with it).

## Addendum — 2026-09-26 (later): the preview boundary, contract-level (TN-133 slice 3)

The second boundary row above ("supply an external application to the
browser preview") is now closed at the **contract** level:

- `examples/gallery-preview/host.html` + `host.ts` is a GENERIC
  application host — no gallery or screen knowledge. It installs
  `tenun_commit` before loading, dynamic-imports the bundle named by
  `?bundle=<same-origin url>`, paints committed display-list scenes with
  the shared renderer, dispatches tap hits through
  `__tenun_dispatch_action`, and rejects scene-contract violations
  fail-visibly. It is the browser twin of the Android JNI bridge: one
  protocol, three hosts (device, gallery shell, contract host).
- This fixture builds a host bundle through public API only
  (`src/host.ts`: `ApplicationRuntime` + `installHostHandoff` over
  `TasksScreen`; `bun run build:host` → `.out/host-app.js`).
- `bun run check:host` (run by `verify-consumer.sh`) proves the loop
  headlessly through the protocol alone — including an
  application-only variant (label + `toggleAll` behavior changed in
  `src/`, framework untouched) whose outcome differs observably.
- Observed in the browser host with real input: stock sequence reaches
  "2 of 2 done" with both items checked; the application-only variant
  shows "Clear done" and inverts membership ("1 of 2 done", ✓ moves to
  the second item). Both through taps on the committed scene only.

Still open, unchanged: packaging an arbitrary entry for the Android
prototype (TN-023) and integrating the generic host into the main
preview shell's UX — hot reload, route rail, dev-server routes (TN-042).
The host page builds with a one-line `bun build` (see its header
comment); dev-server integration is deliberately not in this slice.

## Addendum — 2026-09-28: contract edges hardened (post-landing review)

A review of the landed contract probed its fail-closed edges and found
four loosenings, all closed in the public packages with pinned tests
(full record in TN-133's slice record of the same date). Consumers see:

- **`restore()` requires `stateSchema` and is atomic.** A snapshot
  without a schema is rejected (`SNAPSHOT_INVALID`) instead of silently
  accepted, and a rejected restore leaves route, per-screen state, and
  the tap table exactly as they were. Restoring the JSON string
  `__TENUN_EXPORT` returns is the supported shape — it always carried
  the schema, so no caller inside or outside the tree had to change.
- **Tap ids are invalidated by `navigate()` and successful restores.**
  Ids from a previously committed scene fail closed
  (`TAP_TARGET_UNKNOWN`) until the next `render()` — the interim window
  where an old id could mutate the newly-mounted screen is gone.
- **Async actions repaint.** `ApplicationRuntime.onStateInvalidation()`
  fires when an async action settles (fulfilled or rejected), and
  `installHostHandoff` subscribes to it when present, committing a
  fresh scene out-of-band; the returned handle gained `dispose()` to
  unsubscribe. `HandoffApplication` marks `onStateInvalidation?`
  optional, so existing wrappers stay valid — the gallery wrapper
  delegates it.

## Addendum — 2026-12-03: an arbitrary single-screen entry runs on Android (`tenun run android`)

The first boundary row ("resolve and package an arbitrary external
application entry") is closed for the single-screen case, and the
"packaged for the Android prototype" consequence narrows with it.
`@tenunjs/cli` ships a `tenun` executable (`bun run tenun …` once it is
installed):

- `tenun run android` takes ONE authored entry — the default export of
  `defineScreen({...})`, plus an optional `theme` export — and generates
  the host wrapper from the public `ApplicationRuntime` +
  `installHostHandoff` contract, so the author writes no host globals. It
  bundles the entry (JSX mode pinned to production, reported in the
  transcript), smoke-runs the bundle in a fresh script context (it must
  install `__tenun_dispatch_action` and commit a display-list scene), and
  — unless `--bundle-only` — injects it as `assets/tenun_app.js` into a
  debug host APK, re-signs it with the local debug keystore, installs and
  launches it on the explicitly selected `--serial` (never inferred), and
  fails unless the host logs its boot marker. Exit codes: 0 success,
  1 failure, 2 usage error.
- The APK is assembled in a private staging directory and published with
  one rename only after `apksigner verify` passes, so a failed run leaves
  the previous output untouched. Native libraries stay 16 KB page-aligned
  (`zipalign -P 16`, verified after alignment; a build-tools too old for
  `-P` fails the run instead of producing a 4 KB-only APK). "Launched"
  requires the boot marker of the process the run started, with a
  committed scene (`logcat --pid`); and only the packaged assignment of
  a bundle counts —
  a stored/activated OTA bundle is a different boot.
- Device runs need `ANDROID_HOME` (platform-tools and build-tools),
  `zip`/`unzip`, the debug keystore, and `--serial` plus exactly one of
  `--host-apk` / `--host-project`; all of that is checked before the first
  slow step. Windows device runs are refused explicitly (`--bundle-only`
  works). Every flag's requirements are in the embedded README.
- Rehearsed outside the monorepo on 2026-12-03 (bun 1.4.0, on top of base
  `169f665`): five tarballs (`protocol`, `jsx-runtime`, `core`, `widgets`,
  `cli`) installed with the `resolutions` field above;
  `bun run tenun run android --bundle-only` produced a 101105-byte bundle
  (sha256 `3f0718efd8a419de8c40831687712d1d518c4af3b0aaafb4cebe751c404f191b`)
  that committed a 1137-byte scene, byte-identical across two runs. The
  fixture's own screen bundles the same way in `verify-consumer.sh`
  (104068 bytes, scene 2274 bytes). The device half was run from inside
  the checkout against a cloud device (`--host-project embedders/android`),
  not from the tarball-only app; the APK-assembly path was additionally
  probed with the real Android tools on the Gradle-built host (see
  `packages/cli/test/publish-probe.ts`: the host APK is 16 KB aligned, the
  legacy flag breaks it, the publish path keeps it, the signature verifies).
- Still required from the repository: the debug host APK itself —
  `--host-apk <path>` to a built `app-debug.apk`, or `--host-project`
  pointing at an `embedders/android` checkout. Multi-screen applications,
  iOS, release signing, and hot reload are unchanged (TN-023, TN-042,
  TN-106).

## Addendum — 2026-12-15: snapshot ownership

- **`exportState()` returns a detached copy.** Plain records and arrays
  in state are deep-copied per export, so editing state afterwards does
  not change a snapshot you already hold. Values that are not plain
  data — class instances, accessors, a `toJSON` method — are still
  passed by reference for the host's serializer.
- **`restore()` is all-or-nothing.** Every state copy and session mount
  is prepared before any live session is replaced. A snapshot whose
  state throws when it is mounted leaves route, per-screen state, and
  the tap table as they were.

## Reproducing the rehearsal

`.github/scripts/verify-consumer.sh` (run by the `verify-typescript` CI
gate) performs the whole loop from a clean checkout: pack the six
tarballs (the five runtime packages plus `cli`), scaffold the fixture into
a fresh temporary directory, install, type-check both JSX modes, build
both transforms, run the runtime check, bundle the fixture's single screen
with the installed `tenun` (`run android --bundle-only`), and assert the
fixture contains no repository-relative imports. The
committed fixture (`consumers/tasks-app/`) is the same code CI rehearses;
its `bun.lock` is committed and its `vendor/` tarballs are regenerated by
the script above.
