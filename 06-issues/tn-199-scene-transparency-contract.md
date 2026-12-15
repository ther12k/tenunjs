---
okf_version: 0.2
title: "TN-199: Scene transparency contract — optional transparent scenes with premultiplied RGBA host output"
summary: "The lekuvo notch is a composited overlay: its scene must declare itself transparent so hosts paint no background fill and output premultiplied RGBA that the host composites. A new optional top-level scene field (transparent) follows the documented unknown-field precedent — hosts that predate it ignore it and degrade to the opaque background fill; nothing mobile changes."
type: issue
status: closed
issue_id: "TN-199"
priority: "P0"
depends_on: []
adr: "ADR-0028"
---

# TN-199 — Scene transparency contract

## Status note (2026-12-15, closed)

The contract landed in PR #292 (`169f665`). That merge changed no
documentation and left required outcome 5 unverified. PR #303 closes
both: it documents the field and the layout option in
`04-api/widgets-and-styling.md`, and adds the Android fallback test.

What is in place, by required outcome:

1. **Wire** — `DisplayListScene.transparent?: true`; `background`
   unchanged on the wire.
2. **TS engine** — the `transparent` option of
   `layoutScreen(theme, tree, viewport, textInput, options)`; a
   non-boolean throws `INVALID_TRANSPARENCY`. `ApplicationRuntime` does
   not expose the option, so only a host that calls `layoutScreen`
   directly can declare a transparent scene.
3. **skia-host** — three Rust tests in
   `engine/render/skia-host/src/lib.rs`: a transparent scene clears to
   premultiplied transparent, partial alpha stays premultiplied, and a
   malformed wire value fails closed at parse.
4. **gallery-preview renderer** — `renderer.test.ts` rejects non-boolean
   wire values and skips the background fill on plain and transition
   frames.
5. **Android painter** — `AndroidOpaqueFallbackTest` (PR #303) drives the
   production `TenunSurfaceView` painter with the flag omitted and with
   `transparent: true`, and asserts the same opaque background and
   painted pixels in both cases. The CI device gate runs it on PR #303.
6. **Parity** — as twin tests, not a pixel comparison: skia-host asserts
   the alpha of rendered pixels, and the preview renderer asserts the
   same scenes issue no background fill. No test renders one scene
   through both renderers and compares the output.

A first run of the fallback test on an API 30 x86_64 emulator was
recorded on 2026-11-20, before TN-203 and TN-204 changed
`TenunSurfaceView`; PR #303 re-runs it at its own head.

Not covered, and not claimed: a physical-device or window-compositor
gate. Compositing, click-through and window concerns belong to
lekuvo-host (TN-202); the framework stops at premultiplied RGBA.

## Purpose

ADR-0028 names the lekuvo pilot: a host-owned fixed 760x560 transparent
overlay composited by the desktop window system. Today every host paints
an opaque background fill — `DisplayListScene.background` is required
and the scene builder hard-codes it from the theme
(`display-list.ts` finish()). There is no way for a scene to declare
itself transparent, and a raw 8-digit hex background is a cross-host
landmine (`#AARRGGBB` Android-order vs `#RRGGBBAA` CSS-order — the
gallery-preview renderer would reject Android-order literals).

The contract change is deliberately shaped as the unknown-field
precedent (`semantics?`, `scene.transition`): one optional top-level
field, ignored by hosts that predate it, so mobile hosts and older
deployments degrade gracefully to the opaque fill and nothing breaks.

## Required outcome

1. **Wire**: `DisplayListScene.transparent?: true` — optional, no
   default (absent = opaque, exactly today's behavior). `background`
   stays required and is UNCHANGED on the wire: transparent-aware hosts
   do not paint it; older hosts paint it (graceful degradation, never
   corruption). No 8-digit-hex background support — the field is
   boolean by design.
2. **TS engine**: the app declares it through the layout options —
   `layoutScreen(..., { transparent?: boolean })` (fail-visible
   validation: a non-boolean option throws `INVALID_TRANSPARENCY`; it
   is not part of `ThemeConfig`). The scene builder emits
   `transparent: true` only when declared; widgets, ops, and color
   slots are unchanged (per-widget alpha is NOT this issue).
3. **skia-host**: a transparent scene clears to premul-transparent
   (never paints the background fill) and outputs premultiplied RGBA8
   — the existing `raster_n32_premul` + `read_pixels(Premul)` output
   already is premul; only the clear path changes. Opaque scenes are
   byte-identical to today. Malformed wire values (`"transparent":
   "false"`, numbers, `null`) fail closed at parse (serde rejects
   non-booleans).
4. **gallery-preview renderer**: honors the field (skips the
   background fill after `clearRect` — the browser compositor supplies
   the alpha); the fixed-anchor pass is unaffected. `sceneContractError`
   rejects the same malformed wire values as skia-host, so neither
   renderer truthiness-paints a non-boolean field.
5. **Android painter**: unchanged by design — `SurfaceView` is
   opaque-format and mobile apps do not request transparency; the
   field is ignored and the background paints as today (verified, not
   assumed).
6. **Parity**: transparent-scene cases in the skia-host scene-parity
   suite (TN-184) and the preview renderer tests — skia-host and the
   preview renderer must agree on which pixels carry alpha (unpainted
   regions alpha 0, painted regions as painted, premul color ≤ alpha
   everywhere, no background fill on plain or transition frames).

## Non-goals

- Per-widget/per-op alpha (half-transparent widgets), gradients, blur:
  separate evidence-gated work.
- Android GPU surface format changes; the Android host stays opaque.
- Window/compositor concerns (layer-shell, click-through): lekuvo-host
  owns those — the framework stops at premultiplied RGBA.
