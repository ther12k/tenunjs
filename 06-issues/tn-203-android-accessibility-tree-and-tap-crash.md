---
okf_version: 0.2
title: "TN-203: Android accessibility tree reachable from the window, and no crash on taps without a service"
summary: "A freshly installed app exposed no virtual nodes to window-level traversal (TalkBack, uiautomator, any AccessibilityService) because createAccessibilityNodeInfo(HOST_VIEW_ID) returned a childless node, and the first tap crashed with IllegalStateException('Accessibility off') because the host sent virtual-view events unconditionally. Both are fixed in the host: the host node carries the scene's virtual ids in display order with a subtree-invalidation event on structural change, and events are gated on AccessibilityManager.isEnabled."
type: issue
status: in-progress
issue_id: "TN-203"
priority: "P0"
depends_on:
  - "TN-179"
  - "TN-180"
---

# TN-203 — Android accessibility tree reachable from the window, and no crash on taps without a service

## Status note (2026-12-03)

Implemented on `fix/android-accessibility-tree` (`1076f1b`), stacked
under `feat/android-run-command` (`24448d1`). Filed after the fact: the
defects surfaced while verifying the new developer loop on a device and
no open issue covered them (TN-180 and TN-186 are closed and are not
their declared scope).

## Required outcome

A device-level accessibility service sees the scene semantics of a
freshly installed app without enabling anything special, and a tap never
crashes when no service is running.

## Why this issue exists

Both defects were found by installing the app and using it:

1. `EngineAccessibilityProviderTest` exercised the provider by id and
   passed, but `createAccessibilityNodeInfo(HOST_VIEW_ID)` returned a
   node with no children, so anything that starts from the window —
   TalkBack, `uiautomator dump`, every `AccessibilityService` — saw an
   empty tree.
2. `TenunSurfaceView.sendVirtualViewEvent` threw
   `IllegalStateException("Accessibility off. Did you forget to check
   that?")` whenever a tap arrived with no service enabled, which is the
   default state of a fresh install. The first tap crashed the app.

A third, narrower defect was in the same area: the OTA trial-health
latch counted a consumed-but-throwing touch as a successful dispatch, so
a broken JS handler could satisfy the interaction check.

## In scope

- Host node population: `virtualIdsInOrder()` children on the host node.
- Structure invalidation: `TYPE_WINDOW_CONTENT_CHANGED` with
  `CONTENT_CHANGE_TYPE_SUBTREE` when the ordered child list changes
  (route switches, list updates), so cached subtrees are dropped.
- `AccessibilityManager.isEnabled` gating for virtual-view events.
- A shared successful-dispatch latch for the touch path and
  `ACTION_CLICK`, counting only dispatches that did not throw.
- Tests: a window-traversal journey over the Day Plan bundle
  (discover, click, observe the state change, then a route change that
  must emit the subtree event and remove the outgoing route), the
  failing-touch / healthy-click latch assertions, and the
  structure-change flag at the bridge level.

## Out of scope

- Focus traversal, scopes, and restoration (TN-081).
- Physical-device TalkBack and IME acceptance (TN-112).
- The independent accessibility review (TN-126).

## Acceptance criteria

- [x] A window-level traversal reaches the scene's labelled nodes.
- [x] A route change emits a subtree invalidation from the host node.
- [x] A tap with no accessibility service enabled does not crash.
- [x] A consumed-but-throwing touch does not count as trial health.
- [ ] Physical-device TalkBack journey (TN-112 owns it).

## Evidence

- Commit `1076f1b`; four files, +190/−31.
- `:app:testDebugUnitTest` and `:app:compileDebugAndroidTestKotlin` pass.
- Device (Instabox `android-box`, Redroid 14 / API 34): with the app
  freshly installed, `uiautomator` reads `AUTHORED APP V2` / `Tap me` /
  `taps: 0`; two taps reach `taps: 2` both with accessibility disabled
  (the setting the device shipped with) and with it enabled, no crash.
