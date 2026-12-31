---
okf_version: 0.2
title: "TN-208: State snapshots alias live state, and restore can half-apply"
summary: "exportState() returned each session's live state object and restore() mounted sessions straight from the snapshot's objects, so the runtime, the host and any older snapshot shared nested records and arrays. exportState() now returns detached copies of plain data, and restore() prepares every copy and mount before replacing any live session."
type: issue
status: in-progress
issue_id: "TN-208"
priority: "P1"
depends_on:
  - "TN-133"
  - "TN-163"
---

# TN-208 — State snapshots alias live state, and restore can half-apply

## Status note (2026-12-15, in progress)

The fix is open as [PR #300](https://github.com/ther12k/tenunjs/pull/300)
(branch `fix/tssnapshot-isolation`). Filed after the fact: the defect
surfaced in a review of the TypeScript packages after the TN-203/TN-204
authoring loop landed. It sits on TN-133's public execution contract
(export and restore) and beside TN-163's acknowledged-restore refusal;
both are closed.

## Defect

`exportState()` handed out each session's live state object, and
`restore()` mounted sessions straight from the snapshot's objects. The
runtime, the host and anything still holding an older snapshot shared
the same nested records and arrays: editing state after an export
changed the "snapshot", and restoring one snapshot into two runtimes
left them sharing state.

`restore()`'s validation pass only checked screen names, so a state
that threw when mounted part-way through the apply loop left the
earlier screens already replaced.

## Required outcome

1. `exportState()` returns a detached deep copy of plain records and
   arrays, with shared references preserved inside one copy.
2. Values that are not plain data (class instances, accessors,
   `toJSON`) keep their by-reference behavior for the host's
   serializer; no `structuredClone` dependency.
3. `restore()` prepares every copy and every session mount before
   replacing any live session.
4. The JSON an unchanged host serializes is identical.
5. The ownership rule is stated in the external consumer guide.

## Out of scope

- Copying class instances.
- Changing `APPLICATION_STATE_SCHEMA` or the `__TENUN_EXPORT` wire shape.

## Acceptance criteria

- [x] Three regression tests fail without the fix and pass with it; one
      characterization test pins existing behavior.
- [x] Typecheck, Bun tests, the consumer rehearsal and the manifest gate
      pass on the fix branch.
- [ ] PR #300 merged with green CI.

## Evidence

On the fix branch: 935 Bun tests pass (four new). Without the fix,
three of the four fail: export detaches nested data from the live
session, restore isolates two runtimes sharing one snapshot, and restore
leaves existing sessions and taps intact when a later state throws as
it is mounted. Merge evidence is recorded here when PR #300 lands.
