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
import {
  ApplicationRuntime, Button, Column, GestureDetector, installHostHandoff, Text, TextField,
  type DisplayListScene, type TextInputAction, type TextInputOp, type TextKeyboardType,
} from "../src/index";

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
    expect(JSON.parse(h.ack(9999, "accepted")).applied).toBe(false);
    for (const sceneGen of [9999, null, `${genA}`, 0, 1.5, Number.MAX_SAFE_INTEGER + 1]) {
      expect(() => h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen })))
        .toThrow("not the accepted live generation");
      if (sceneGen !== 9999) {
        expect(() => h.handoff.dispatch("__TENUN_SCENE_RESULT", JSON.stringify({ sceneGen, status: "accepted" })))
          .toThrow("__TENUN_SCENE_RESULT requires");
      }
    }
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

  test("an evicted pending generation cannot replace the accepted one", () => {
    const h = harness();
    const accepted = h.lastGen();
    h.ack(accepted, "accepted");
    h.app.push("flip", "B");
    const oldest = h.lastGen();
    for (let i = 0; i < 8; i++) h.app.push("flip", i % 2 === 0 ? "C" : "B");
    expect(h.app.acceptScene(oldest).applied).toBe(false);
    expect(JSON.parse(h.ack(oldest, "accepted")).applied).toBe(false);
    expect(h.app.acceptedSceneGen()).toBe(accepted);
    h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen: accepted }));
    expect(h.state().a).toBe(1);
  });

  test("rejecting newer B leaves older A pending in both the handoff and runtime", () => {
    const h = harness();
    const initial = h.lastGen();
    h.ack(initial, "accepted");
    h.app.push("flip", "B");
    const genA = h.lastGen();
    const bytesA = h.handoff.lastScene();
    h.app.push("flip", "C");
    const genB = h.lastGen();
    expect(JSON.parse(h.ack(genB, "rejected")).applied).toBe(true);
    expect(JSON.parse(h.ack(genA, "accepted")).applied).toBe(true);
    expect(h.app.acceptedSceneGen()).toBe(genA);
    expect(h.handoff.lastAcceptedScene()).toBe(bytesA);
    expect(JSON.parse(h.ack(genB, "accepted")).applied).toBe(false);
    expect(JSON.parse(h.ack(initial, "accepted")).applied).toBe(false);
    h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId(), sceneGen: genA }));
    expect(h.state().b).toBe(1);
    expect(h.state().c).toBe(0);
  });

  test("handoff does not advertise an acceptance the runtime didn't apply", () => {
    const h = harness();
    const genA = h.lastGen();
    h.ack(genA, "accepted");
    const bytesA = h.handoff.lastAcceptedScene();
    h.app.push("flip", "B");
    const genB = h.lastGen();
    h.app.setViewport({ width: 300, height: 500 }); // retires the old layout's pending table
    expect(JSON.parse(h.ack(genB, "accepted")).applied).toBe(false);
    expect(h.app.acceptedSceneGen()).toBeUndefined();
    expect(h.handoff.lastAcceptedScene()).toBe(bytesA);
  });

  test("semantic owner survives repaints but scopes identical controls to their route activation", () => {
    const shared = defineScreen({ name: "Shared", initialState: () => ({}), actions: {},
      view: () => jsx(Button, { semanticsId: "shared", onPress: () => undefined, children: "Go" }) });
    const app = new ApplicationRuntime({ screens: { a: shared, b: shared }, initial: "a", theme });
    const handoff = installHostHandoff({ app });
    const current = (): DisplayListScene => JSON.parse(handoff.lastScene()!);
    const initial = current();
    handoff.dispatch("TAP", JSON.stringify({ ...initial.taps[0]!.payload, sceneGen: initial.sceneGen }));
    const repaint = current();
    expect(repaint.sceneGen).toBeGreaterThan(initial.sceneGen!);
    expect(repaint.semantics).toEqual(initial.semantics);

    const publish = (route: string, locale: string) => {
      app.navigate(route);
      app.setLocale(locale);
      return current();
    };
    const sameRoute = publish("a", "id-ID");
    expect(sameRoute.semantics?.ownerId).toBe(initial.semantics?.ownerId);
    const destination = publish("b", "en-US");
    handoff.dispatch("BACK", "{}");
    const returned = current();
    const snapshot = JSON.stringify(app.exportState());
    const away = publish("b", "id-ID");
    handoff.dispatch("TENUN_RESTORE", snapshot);
    const restored = current();
    handoff.dispatch("TENUN_RESTORE", snapshot);
    const sameRouteRestored = current();

    const owners = [initial, destination, returned, away, restored, sameRouteRestored].map((scene) => {
      expect(scene.semantics?.nodes).toEqual(initial.semantics?.nodes);
      expect(scene.semantics?.ownerId).toBeTruthy();
      return scene.semantics?.ownerId;
    });
    expect(new Set(owners).size).toBe(owners.length);
  });

  test("legacy dispatch without sceneGen keeps working (old host compat)", () => {
    const h = harness();
    h.handoff.dispatch("TAP", JSON.stringify({ id: h.tapId() }));
    expect(h.state().a).toBe(1);
  });
});

function editorFixture(headless = false) {
  const state = { mode: "A", value: "initial", readOnly: false, visible: true,
    keyboardType: "text" as TextKeyboardType, inputAction: "done" as TextInputAction, follower: "" };
  const edits: string[] = [];
  const submits: string[] = [];
  const main = defineScreen({
    name: "Main", initialState: () => state, actions: {},
    view: () => {
      const { mode, value, readOnly, keyboardType, inputAction } = state;
      return state.visible ? jsxs(Column, { children: [jsx(TextField, {
        id: "title", value, readOnly, keyboardType, inputAction,
        onChanged: (text: string) => { edits.push(mode); state.value = text; },
        onSubmitted: () => submits.push(mode),
      }), state.follower ? jsx(TextField, { id: state.follower, value: "follower", onChanged: () => undefined }) : null] })
        : jsx(Text, { children: "No editor" });
    },
  });
  const app = new ApplicationRuntime({ screens: { main }, initial: "main", theme });
  const handoff = installHostHandoff({ app, ...(headless ? {} : { commit: () => undefined }) });
  const scene = (): DisplayListScene => JSON.parse(handoff.lastScene()!);
  const field = (s: DisplayListScene) => s.ops.find((op): op is TextInputOp => op.op === "text-input")!;
  const send = (action: string, payload: unknown) => JSON.parse(handoff.dispatch(action, JSON.stringify(payload)));
  const ack = (s: DisplayListScene, status = "accepted") => send("__TENUN_SCENE_RESULT", { sceneGen: s.sceneGen, status });
  const focus = () => {
    const s = scene();
    if (!headless) ack(s);
    send("TAP", { ...s.taps[0]!.payload, sceneGen: s.sceneGen });
    const focused = scene();
    if (!headless) ack(focused);
    return focused;
  };
  const identity = (s: DisplayListScene) => ({ sceneGen: s.sceneGen, id: field(s).id,
    sessionId: field(s).sessionId, baseRevision: field(s).revision });
  const edit = (s: DisplayListScene, text: string) => send("TEXT_EDIT", {
    ...identity(s), text, selection: { base: text.length, extent: text.length }, composing: null,
  });
  return { app, handoff, state, edits, submits, scene, send, ack, field, focus, identity, edit };
}

describe("accepted text scene ownership", () => {
  test("same field identity in rejected B cannot receive edits or replace A's submit callback", () => {
    const f = editorFixture();
    const a = f.focus();
    f.state.mode = "B";
    f.app.setLocale("id-ID");
    const b = f.scene();
    expect(f.field(b)).toEqual(f.field(a)); // equal session/revision cannot substitute for scene ownership
    f.ack(b, "rejected");
    expect(() => f.edit(b, "candidate edit")).toThrow("STALE_TEXT_SESSION");
    expect(() => f.send("TEXT_SUBMIT", f.identity(b))).toThrow("STALE_TEXT_SESSION");
    expect(f.edits).toEqual([]);
    expect(f.submits).toEqual([]);
    f.edit(a, "accepted edit");
    expect(f.edits).toEqual(["A"]);
    f.ack(f.scene(), "rejected");
    expect(() => f.edit(a, "duplicate old revision")).toThrow("STALE_TEXT_REVISION");
    f.ack(f.scene()); // accept the edit's recovered value and revision
    const c = f.scene();
    f.state.mode = "D";
    f.app.setLocale("en-US");
    f.ack(f.scene(), "rejected");
    f.send("TEXT_SUBMIT", f.identity(c));
    expect(f.submits).toEqual(["B"]); // C captured mode B, not the later, rejected D
  });

  test("IME Next transfers to the live successor when it matches the accepted scene", () => {
    const f = editorFixture();
    f.state.inputAction = "next";
    f.state.follower = "accepted-follower";
    f.app.setLocale("id-ID");
    const a = f.focus();
    f.send("TEXT_SUBMIT", f.identity(a));
    expect(f.submits).toEqual(["A"]);
    expect(f.scene().ops.find((op) => op.op === "text-input" && op.focused)).toMatchObject({ id: "accepted-follower" });
  });

  test("IME Next cannot transfer focus to a field visible only in a rejected scene", () => {
    const f = editorFixture();
    f.state.inputAction = "next";
    f.state.follower = "accepted-follower";
    f.app.setLocale("id-ID");
    const a = f.focus();
    f.state.mode = "B";
    f.state.follower = "rejected-follower";
    f.app.setLocale("en-US");
    const b = f.scene();
    f.ack(b, "rejected");
    expect(() => f.send("TEXT_BLUR", f.identity(b))).toThrow("STALE_TEXT_SESSION");
    f.send("TEXT_SUBMIT", f.identity(a));
    expect(f.submits).toEqual(["A"]);
    expect(f.scene().ops.filter((op) => op.op === "text-input" && op.focused)).toEqual([]);
  });

  test.each(["keyboardType", "returnAction"] as const)(
    "unannounced %s change blocks edits and submits from the accepted scene", (constraint) => {
      const f = editorFixture();
      f.state.value = "123"; // valid under both the old and new keyboard constraints
      const a = f.focus();
      if (constraint === "keyboardType") f.state.keyboardType = "number";
      else f.state.inputAction = "next";

      expect(() => f.edit(a, "letters")).toThrow("STALE_TEXT_SESSION");
      expect(() => f.send("TEXT_SUBMIT", f.identity(a))).toThrow("STALE_TEXT_SESSION");
      expect(f.state.value).toBe("123");
      expect(f.edits).toEqual([]);
      expect(f.submits).toEqual([]);
      expect(f.app.acceptedSceneGen()).toBe(a.sceneGen);

      const b = f.scene();
      expect(f.field(b)).toMatchObject({ focused: true, sessionId: f.field(a).sessionId });
      expect(f.ack(b).applied).toBe(true);
      f.edit(b, "456");
      expect(f.state.value).toBe("456");
      expect(f.edits).toEqual(["A"]);
    },
  );

  test("unannounced readOnly blocks edits even while the old scene is retained", () => {
    const f = editorFixture();
    const a = f.focus();
    f.state.readOnly = true;
    expect(() => f.edit(a, "must not edit")).toThrow("STALE_TEXT_SESSION");
    const b = f.scene();
    expect(f.field(b)).toMatchObject({ focused: false, readOnly: true });
    f.ack(b, "rejected");
    expect(() => f.edit(a, "still must not edit")).toThrow("STALE_TEXT_SESSION");
    expect(f.edits).toEqual([]);
    expect(f.state.value).toBe("initial");
    expect(f.app.acceptedSceneGen()).toBe(a.sceneGen);

    // The probe did not adopt the rejected scene or end A's session.
    f.state.readOnly = false;
    f.edit(a, "editable again");
    expect(f.edits).toEqual(["A"]);
    expect(f.state.value).toBe("editable again");
  });

  test.each(["removed", "readOnly", "new value"] as const)(
    "unannounced %s blocks submit without running either callback", (change) => {
      const f = editorFixture();
      const a = f.focus();
      f.state.mode = "B";
      if (change === "removed") f.state.visible = false;
      else if (change === "readOnly") f.state.readOnly = true;
      else f.state.value = "server overwrite";
      expect(() => f.send("TEXT_SUBMIT", f.identity(a))).toThrow(
        change === "new value" ? "STALE_TEXT_REVISION" : "STALE_TEXT_SESSION",
      );
      expect(f.submits).toEqual([]);
      expect(f.app.acceptedSceneGen()).toBe(a.sceneGen);
      const b = f.scene();
      if (change === "new value") {
        expect(f.field(b)).toMatchObject({ text: "server overwrite", revision: f.field(a).revision + 1 });
        expect(f.ack(b).applied).toBe(true);
        f.send("TEXT_SUBMIT", f.identity(b));
        expect(f.submits).toEqual(["B"]);
      } else {
        expect(b.ops.some((op) => op.op === "text-input" && op.focused)).toBe(false);
      }
    },
  );

  test("a late acknowledgment cannot roll back an intervening text edit", () => {
    const f = editorFixture();
    const a = f.focus();
    f.app.setLocale("id-ID");
    const b = f.scene();
    f.edit(a, "new text");
    const c = f.scene();
    expect(f.ack(b).applied).toBe(false);
    expect(f.app.acceptedSceneGen()).toBe(a.sceneGen);
    expect(f.ack(c).applied).toBe(true);
    f.send("TEXT_SUBMIT", f.identity(c));
    expect(f.submits).toEqual(["A"]);
  });

  test("accepting an advanced text session retires older-epoch candidates (no revision aliasing)", () => {
    const f = editorFixture();
    const a = f.focus();
    // Two pending candidates rendered before either is accepted: both
    // claim revision+1, for different controller text.
    f.state.value = "one";
    f.app.setLocale("id-ID");
    const b = f.scene();
    f.state.value = "two";
    f.app.setLocale("en-US");
    const c = f.scene();
    expect(f.field(b).revision).toBe(f.field(a).revision + 1);
    expect(f.field(c).revision).toBe(f.field(b).revision);
    expect(f.field(c).text).toBe("two");

    // Accepting B advances the authoritative session and bumps the epoch,
    // so C (rendered under the old epoch) can no longer be accepted and
    // alias the same revision to different text.
    expect(f.ack(b).applied).toBe(true);
    expect(f.ack(c).applied).toBe(false);
    expect(f.app.acceptedSceneGen()).toBe(b.sceneGen);

    // Live controller text is still "two", so editing against B's
    // accepted "one" fails closed instead of aliasing revision+1.
    expect(() => f.edit(b, "edited")).toThrow("STALE_TEXT_REVISION");
    // A fresh render under the new epoch accepts and edits cleanly.
    const d = f.scene();
    expect(f.field(d).text).toBe("two");
    expect(f.ack(d).applied).toBe(true);
    expect(f.app.acceptedSceneGen()).toBe(d.sceneGen);
    f.edit(d, "edited");
    expect(f.state.value).toBe("edited");
  });

  test("a queued IME edit cannot overwrite an unannounced controller value", () => {
    const f = editorFixture();
    const a = f.focus();
    f.state.mode = "B";
    f.state.value = "server overwrite";
    expect(() => f.edit(a, "queued edit")).toThrow("STALE_TEXT_REVISION");
    expect(f.state.value).toBe("server overwrite");
    expect(f.edits).toEqual([]);
    const b = f.scene();
    expect(b.sceneGen).toBe(a.sceneGen! + 1); // reading the current value didn't propose a hidden scene
    expect(f.field(b)).toMatchObject({ text: "server overwrite", revision: f.field(a).revision + 1 });
    expect(f.app.acceptedSceneGen()).toBe(a.sceneGen);
    f.ack(b, "rejected");
    expect(() => f.edit(a, "another queued edit")).toThrow("STALE_TEXT_REVISION");
    expect(f.edits).toEqual([]);
    const c = f.scene();
    expect(f.ack(c).applied).toBe(true);
    f.edit(c, "after resync");
    expect(f.edits).toEqual(["B"]);
    expect(f.state.value).toBe("after resync");
  });

  test("stale recovery does not replay a generation retired by inset changes", () => {
    // On a design-width-only screen, INSET retires bindings but leaves the
    // actual scene content identical. Host rejection must not revive A.
    const f = editorFixture();
    const a = f.focus();
    f.send("INSET", { ime: 37 });
    const b = f.scene();
    expect(b).toEqual({ ...a, sceneGen: b.sceneGen });
    expect(f.ack(b, "rejected").applied).toBe(true);
    expect(f.app.acceptedSceneGen()).toBeUndefined();
    expect(() => f.edit(a, "late edit")).toThrow("STALE_TEXT_SESSION");
    const recovered = f.scene();
    expect(recovered.sceneGen).toBeGreaterThan(b.sceneGen!);
    expect(recovered).toEqual({ ...a, sceneGen: recovered.sceneGen });
    expect(f.ack(recovered).applied).toBe(true);
    f.edit(recovered, "valid after recovery");
    expect(f.state.value).toBe("valid after recovery");
  });

  test("headless stale-edit recovery promotes the new bytes and their bindings together", () => {
    const f = editorFixture(true);
    const a = f.focus();
    f.state.value = "server overwrite";
    expect(() => f.edit(a, "stale edit")).toThrow("STALE_TEXT_REVISION");
    const recovered = f.scene();
    expect(recovered.sceneGen).toBeGreaterThan(a.sceneGen!);
    expect(f.field(recovered).text).toBe("server overwrite");
    expect(f.handoff.lastAcceptedScene()).toBe(f.handoff.lastScene());
    expect(f.app.acceptedSceneGen()).toBe(recovered.sceneGen);
    f.edit(recovered, "valid after recovery");
    expect(f.state.value).toBe("valid after recovery");
  });
});
