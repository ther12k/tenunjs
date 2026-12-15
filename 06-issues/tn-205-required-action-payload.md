---
okf_version: 0.2
title: "TN-205: A required action payload can be omitted at the call site"
summary: "ActionDispatchers typed every simple action's dispatcher as (input?: I) => void, so an action declared with a required string input could be called with no payload and its dispatcher could be passed to a no-argument callback; only defineAction actions were strict. The dispatcher now omits its parameter only when the input type includes undefined."
type: issue
status: in-progress
issue_id: "TN-205"
priority: "P1"
depends_on:
  - "TN-133"
---

# TN-205 — A required action payload can be omitted at the call site

## Status note (2026-12-15, in progress)

The fix is open as [PR #297](https://github.com/ther12k/tenunjs/pull/297)
(branch `fix/required-action-payloads`). Filed after the fact: the
defect surfaced in a review of the TypeScript packages after the
TN-203/TN-204 authoring loop landed, and no existing issue names the
dispatcher type, so this is a new issue rather than a borrowed ID.

## Defect

`ActionDispatchers<A>` mapped every simple action to
`(input?: I) => void`. For
`changePlanTitle({ state, input }: ScreenActionContext<PlanState, string>)`,
`actions.changePlanTitle()` compiled and the handler ran with
`undefined`. The same dispatcher type was assignable to a no-argument
callback such as `Button`'s `onPress`. `defineAction` actions were
already strict.

## Required outcome

1. A simple action's dispatcher requires its parameter unless the input
   type itself includes `undefined`.
2. The default `unknown` input still accepts a call with or without a
   payload, so actions declared without an input type are unaffected.
3. No runtime change; the serialized scene is identical.
4. The rule is stated in the API reference.

## Out of scope

- Runtime payload validation.
- `defineAction` input schemas.
- Apps compiled without `strictNullChecks`, where `undefined` belongs to
  every input type and every dispatcher stays optional.

## Acceptance criteria

- [x] A compile-time contract fails without the fix and passes with it.
- [x] Typecheck, Bun tests, the consumer rehearsal and the manifest gate
      pass on the fix branch.
- [ ] PR #297 merged with green CI.

## Evidence

On the fix branch: the root typecheck fails on
`examples/framework-feel/test/action-dispatchers.types.tsx` without the
fix (two unused `@ts-expect-error` directives: the omitted payload, and
the dispatcher passed to a no-argument `onPress`) and passes with it;
931 Bun tests pass with the count unchanged. Merge evidence is recorded
here when PR #297 lands.
