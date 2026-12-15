---
okf_version: 0.2
title: "TN-207: A function widget that resolves to null breaks layout"
summary: "FunctionWidget has returned WidgetNode | null since TN-051, but layout read .kind from the result unconditionally, so a null crashed layout with a raw TypeError and a wrapper chain that never resolved had no bound. A function's children prop was always the normalized flat list, and the per-render component cache ignored ThemeScope. Null now omits the child, INVALID_TREE fails non-resolving trees, children keep their authored shape, and the cache is scoped."
type: issue
status: in-progress
issue_id: "TN-207"
priority: "P1"
depends_on:
  - "TN-068"
  - "TN-133"
---

# TN-207 — A function widget that resolves to null breaks layout

## Status note (2026-12-15, in progress)

The fix is open as [PR #299](https://github.com/ther12k/tenunjs/pull/299)
(branch `fix/nullable-function-widgets`). Filed after the fact: the
defect surfaced in a review of the TypeScript packages after the
TN-203/TN-204 authoring loop landed. TN-051's `FunctionWidget` contract
already allowed `null`; TN-068 (theme scopes) and TN-133 (the public
lowering contract) are closed and their behavior is what this changes.

## Defect

- `resolveNode` read `.kind` from a function widget's result
  unconditionally, so a `null` crashed layout with a raw `TypeError`;
  a wrapper chain that never reached a concrete widget had no bound.
- A function's `children` prop was always the normalized flat list, so
  a function taking a single child, or an explicitly supplied array,
  received a different shape than JSX gives it.
- The per-render component cache was global, so a widget used inside
  and outside a `ThemeScope` (TN-068) resolved once, under whichever
  scope reached it first.
- `ThemeScopeBox` only accepted an array as its children.

## Required outcome

1. A function widget may return `null`; the child is omitted from its
   parent's slots, gaps, flex shares and interactive label.
2. A function that returns a non-widget, a screen root that resolves to
   `null`, or a wrapper chain longer than 256 links fails with
   `INVALID_TREE`.
3. A function's `children` prop keeps the authored shape: a single
   child or an explicit array.
4. Function widgets resolve once per render scope, under each scope's
   context.
5. `INVALID_TREE` is documented in the API reference.

## Out of scope

- Documenting function widgets as an API.
- Changing the `FunctionWidget` type.
- Per-widget or per-op opacity.

## Acceptance criteria

- [x] Seven regression tests fail without the fix and pass with it; one
      characterization test pins existing behavior.
- [x] Typecheck, Bun tests, the consumer rehearsal and the manifest gate
      pass on the fix branch.
- [ ] PR #299 merged with green CI.

## Evidence

On the fix branch: 939 Bun tests pass (eight new). Without the fix,
seven of the eight fail: null and absent children, `function` props, a
hidden child's label, a non-widget root, a non-resolving wrapper, and a
reused widget across a theme scope. Merge evidence is recorded here
when PR #299 lands.
