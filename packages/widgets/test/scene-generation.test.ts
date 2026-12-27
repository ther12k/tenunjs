/**
 * P1-01 — atomic scene/input ownership.
 *
 * A scene the host rejects must never dispatch its callbacks: the
 * retained (accepted) scene's tap/long-press bindings stay authoritative,
 * pinned across any number of rejected candidates, until a newer scene
 * is acknowledged accepted. Generation-tagged dispatch for a rejected,
 * stale, or unknown generation fails closed.
 */
import { describe, expect, test } from "bun:test";
import { defineScreen } from "@tenunjs/core";
import { jsx, jsxs } from "@tenunjs/jsx-runtime";
import { ApplicationRuntime, Button, Column, GestureDetector, installHostHandoff, Text } from "../src/index";

const theme = {
  colors: { surface: "#101014", surfaceRaised: "#1C1C24", text: "#F2F2F7", accent: "#7C4DFF" },
  spacing: { sm: 8, md: 16, lg: 24 },
} as never;

interface State {
  mode: "A" | "B" | "C";
  a: number;
  b: number;
  c: number;
}

function ownershipApp() {
  return new ApplicationRuntime({
    screens: {
      main: defineScreen({
        name: "Main",
        initialState: (): State => ({ mode: "A", a: 0, b: 0, c: 0 }),
        actions: {
          flip: ({ state, input }: { state: State; input: State["mode"] }) => {
            state.mode = input;
          },
        },
        view: ({ state }: { state: State }) => {
          // Capture the mode at render time: each scene's bindings are
          // distinct closures, which is exactly what ownership protects.
          const mode = state.mode;
          return jsxs(Column, {
            padding: "lg",
            gap: "md",
            children: [
              jsx(Text, { variant: "title", children: `mode ${state.mode}` }),
              jsx(Button, {
                onPress: () => {
                  if (mode === "A") state.a += 1;
                  else if (mode === "B") state.b += 1;
                  else state.c += 1;
                },
                children: `press ${state.mode}`,
              }),
              jsx(GestureDetector, {
                onLongPress: () => {
                  if (mode === "A") state.a += 10;
                  else if (mode === "B") state.b += 10;
                  else state.c += 10;
                },
                children: `hold ${state.mode}`,
              }),
            ],
          }) as never;
        },
      }) as never,
    },
    initial: "main",
    theme,
  } as never);
}

function harness() {
  const app = ownershipApp();
  const committed: string[] = [];
  const handoff = installHostHandoff({ app, commit: (json) => committed.push(json) });
  const lastGen = () => JSON.parse(committed[committed.length - 1]!).sceneGen as number;
  const tapId = (action = "tap") =>
    JSON.parse(committed[committed.length - 1]!).taps.find(
      (t: { action: string }) => t.action === action,
    ).payload.id as number;
  const ack = (sceneGen: number, status: "accepted" | "rejected") =>
    handoff.dispatch("__TENUN_SCENE_RESULT", JSON.stringify({ sceneGen, status }));
  const state = () => (app.exportState().states as { main: State }).main;
  return { app, handoff, committed, lastGen, tapId, ack, state };
}

describe("P1-01 scene generation ownership", () => {
  test("rejected scene B never dispatches B; retained A stays authoritative", () => {
    const h = harness();
    const genA = h.lastGen();
    expect(typeof genA).toBe("number");
    h.ack(genA, "accepted");

    // Render/commit candidate B (same tap id, different callback), host rejects it.
    h.app.push("flip", "B");
    const genB = h.lastGen();
    expect(genB).toBeGreaterThan(genA);
    h.ack(genB, "rejected");

    // Touching retained scene A dispatches A's binding, never B's.
    h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen: genA }));
    expect(h.state().a).toBe(1);
    expect(h.state().b).toBe(0);

    // Long-press follows the same ownership rule. (The TAP above committed
    // a fresh candidate; reject it too so A remains the accepted scene.)
    h.ack(h.lastGen(), "rejected");
    h.handoff.dispatch("LONG-PRESS", JSON.stringify({ id: h.tapId("long-press"), sceneGen: genA }));
    expect(h.state().a).toBe(11);
    expect(h.state().b).toBe(0);
  });

  test("generation-tagged dispatch for rejected/unknown generations fails closed", () => {
    const h = harness();
    const genA = h.lastGen();
    h.ack(genA, "accepted");
    h.app.push("flip", "B");
    const genB = h.lastGen();
    h.ack(genB, "rejected");

    expect(() =>
      h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen: genB })),
    ).toThrow();
    expect(() =>
      h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen: 9999 })),
    ).toThrow();
    expect(h.state().a).toBe(0);
    expect(h.state().b).toBe(0);
  });

  test("accepted generation is pinned across many rejections; valid C recovers", () => {
    const h = harness();
    const genA = h.lastGen();
    h.ack(genA, "accepted");
    for (let i = 0; i < 20; i++) {
      h.app.push("flip", i % 2 === 0 ? "B" : "C");
      h.ack(h.lastGen(), "rejected");
    }
    h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen: genA }));
    expect(h.state().a).toBe(1);
    expect(h.state().b).toBe(0);
    expect(h.state().c).toBe(0);

    // The TAP committed a candidate in mode C (last flip); accept it and
    // dispatch against its generation: C's binding runs.
    h.app.push("flip", "C");
    const genC = h.lastGen();
    h.ack(genC, "accepted");
    h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen: genC }));
    expect(h.state().c).toBe(1);

    // Stale/duplicate acks cannot revive the retired A bindings.
    h.ack(genA, "accepted");
    expect(() =>
      h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen: genA })),
    ).toThrow();
  });

  test("legacy dispatch without sceneGen keeps working (old host compat)", () => {
    const h = harness();
    h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId() }));
    expect(h.state().a).toBe(1);
  });
});
