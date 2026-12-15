---
okf_version: 0.2
title: "TN-206: Bounded Row shrinks its children in child order instead of in proportion"
summary: "In a bounded Row without Expanded, the shrink of overlong text, Row and Column children walked the children in order and stopped when the excess was gone, so the first children gave up width and later ones kept theirs; the same labels got different caps when reversed. Children now shrink in proportion to their measured width with a 96-unit floor, independent of order."
type: issue
status: in-progress
issue_id: "TN-206"
priority: "P2"
depends_on:
  - "TN-157"
---

# TN-206 — Bounded Row shrinks its children in child order instead of in proportion

## Status note (2026-12-15, in progress)

The fix is open as [PR #298](https://github.com/ther12k/tenunjs/pull/298)
(branch `fix/bounded-row-shrink`). Filed after the fact: the defect
surfaced in a review of the TypeScript packages after the TN-203/TN-204
authoring loop landed, in the bounded layout TN-157 adopted. TN-157 is
closed and this is not its declared scope.

## Defect

A bounded Row without `Expanded` shrinks overlong text, Row and Column
children so they wrap. The shrink walked the children in order and
stopped once the excess was gone, so the first children gave up width
and the later ones kept theirs: the same two labels ended up with
different caps when their order was reversed. The per-child floor was
`min(96, w)`, which did not say what happens when the budget is too
small for the floors to fit.

## Required outcome

1. Each shrinkable child receives a maximum width proportional to its
   measured width, independent of child order, and never below 96 units.
2. Children no wider than the floor, and children of other kinds, keep
   their width and are taken out of the budget before it is shared.
3. When the floors cannot all fit, the Row overflows instead of
   collapsing children below the floor.
4. Columns and unbounded Rows are unchanged.
5. The rule is stated in the API reference.

## Out of scope

- Column shrink, a `Flexible` widget, per-child shrink factors.
- Text measurement.

## Acceptance criteria

- [x] Three regression tests fail without the fix and pass with it.
- [x] Typecheck, Bun tests, the consumer rehearsal and the manifest gate
      pass on the fix branch.
- [ ] PR #298 merged with green CI.

## Evidence

On the fix branch: three tests in the TN-157 bounded-layout suite
(`packages/widgets/test/bounded-layout.test.ts`) fail without the fix —
the same two labels in either order get the same caps, a longer label
takes the shrink left over once the shorter one reaches its floor, and
overflow is preserved when the floors cannot fit. 934 Bun tests pass.
Merge evidence is recorded here when PR #298 lands.
