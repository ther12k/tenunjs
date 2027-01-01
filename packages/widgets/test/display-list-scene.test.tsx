/**
 * TN-133 extraction equivalence tests: the display-list scene model and
 * layoutScreen lowering moved verbatim from examples/ui-kit/src/display-list.ts
 * into this package. Proves:
 *  1. Golden equivalence — the moved code produces byte-identical scene
 *     JSON to fixtures captured from the ORIGINAL implementation before
 *     the move (representative trees: structural+taps, theme-scope+text
 *     wrap, canvas emit).
 *  2. Example-path equivalence — the ui-kit compatibility shim (the path
 *     every existing examples/ consumer takes) yields the identical scene
 *     for the same inputs.
 *  3. Established invalid-input behavior is preserved (unknown host kind
 *     and non-node children fail the same way the original did).
 */
import { describe, expect, test } from "bun:test";
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { jsx, jsxs } from "@tenunjs/jsx-runtime";
import {
  AppBar,
  Button,
  Canvas,
  Card,
  Column,
  GestureDetector,
  LayoutError,
  layoutScreen,
  Row,
  Scaffold,
  SizedBox,
  Stack,
  Text,
  ThemeScopeBox,
  type DisplayListScene,
  type WidgetNode,
} from "../src/index";

const theme = {
  colors: { surface: "#101014", surfaceRaised: "#1C1C24", text: "#F2F2F7", accent: "#7C4DFF" },
  spacing: { sm: 8, md: 16, lg: 24 },
};

// The exact trees used for the pre-move golden capture (scene digests are
// the load-bearing assertion; trees are duplicated verbatim).
const structuralTree = jsxs(Scaffold, {
  appBar: jsx(AppBar, { title: "Golden" }),
  children: jsxs(Column, {
    padding: "lg",
    gap: "md",
    children: [
      jsx(Text, { variant: "title", children: "Structural fixture" }),
      jsx(Button, { onPress: () => {}, children: "Tap me" }),
      jsx(Card, { padding: "md", radius: "md", background: "surfaceRaised", children:
        jsx(Text, { variant: "body", children: "card body" }) }),
    ],
  }),
});

const textWrapTree = jsxs(Column, {
  gap: "sm",
  children: [
    ThemeScopeBox({ scheme: { onSurface: "#00E5FF" }, children: [
      jsx(Text, { variant: "body", children: "Scoped color text that is long enough to require wrapping across multiple lines in the seven hundred twenty pixel design width." }),
    ] }),
    jsx(Text, { children: "plain" }),
  ],
}) as never;

const canvasTree = {
  kind: Canvas,
  key: null,
  props: { paint: (_frame: unknown, emitOp: (op: Record<string, unknown>) => void) => {
    emitOp({ op: "circle", cx: 60, cy: 60, r: 40, color: "#7C4DFF" });
  } },
  children: [],
} as never;

function golden(name: string): string {
  return readFileSync(join(import.meta.dir, "fixtures/display-list", `${name}.json`), "utf-8");
}

/**
 * Deliberate wire-contract changes regenerate the fixtures from this same
 * file: `UPDATE_GOLDEN=1 bun test display-list-scene` rewrites the JSON
 * from the trees below (review the diff — a golden that changed without a
 * contract change is the regression this suite exists to catch).
 */
function expectGolden(name: string, json: string): void {
  if (process.env.UPDATE_GOLDEN === "1") {
    writeFileSync(join(import.meta.dir, "fixtures/display-list", `${name}.json`), json);
    return;
  }
  expect(json).toBe(golden(name));
}

function sceneJsonOf(tree: never): string {
  const { scene } = layoutScreen(theme as never, tree, 720);
  return JSON.stringify(scene, null, 2) + "\n";
}

describe("TN-133 extraction: golden equivalence with the original implementation", () => {
  test("structural tree (scaffold/app-bar/buttons/taps) matches the pre-move golden byte-for-byte", () => {
    expectGolden("structural", sceneJsonOf(structuralTree as never));
  });

  test("theme-scope + wrapped text matches the pre-move golden byte-for-byte", () => {
    expectGolden("text-wrap", sceneJsonOf(textWrapTree));
  });

  test("canvas emit closure matches the pre-move golden byte-for-byte", () => {
    expectGolden("canvas", sceneJsonOf(canvasTree));
  });

  test("scene contract shape is host-consumable (tenun marker, version 1, ops, taps)", () => {
    const scene: DisplayListScene = layoutScreen(theme as never, structuralTree as never, 720).scene;
    expect(scene.tenun).toBe("display-list");
    expect(scene.version).toBe(1);
    expect(Array.isArray(scene.ops)).toBe(true);
    expect(Array.isArray(scene.taps)).toBe(true);
    expect(scene.taps.length).toBe(1);
  });
});

describe("TN-133 extraction: invalid-input behavior preserved", () => {
  test("unknown host kind is rejected with the stable JSX error (fail-closed at construction)", () => {
    expect(() => jsx("no-such-kind" as never, { children: "x" })).toThrow(
      /TENUN_JSX_ERROR.*no-such-kind/,
    );
  });

  test("layoutScreen rejects a null tree (unchanged contract)", () => {
    expect(() => layoutScreen(theme as never, null as never, 720)).toThrow();
  });
});

// Canvas symbol identity is part of the public contract (trees built by
// external consumers reference the exported symbol).
test("Canvas virtual kind is the documented registered symbol", () => {
  expect(Canvas === Symbol.for("tenun.preview.canvas")).toBe(true);
});

describe("function components resolve once per render (measure and place share one resolution)", () => {
  test("a component is invoked exactly once per layoutScreen call", () => {
    let calls = 0;
    const Once = (props: { children?: unknown }): ReturnType<typeof jsx> => {
      calls += 1;
      return jsx(Text, { variant: "body", children: props.children }) as never;
    };
    const tree = jsxs(Column, {
      padding: "lg",
      gap: "md",
      children: [
        jsx(Once, { children: "stable" }),
        jsx(Once, { children: "stable" }),
      ],
    });
    // measure and place each walk the tree; without the per-render cache
    // the component ran once PER WALK (call-count 4 for two nodes).
    const { scene } = layoutScreen(theme as never, tree as never, 720);
    expect(calls).toBe(2);
    const texts = scene.ops.filter((op) => op.op === "text").map((op) => (op as { text: string }).text);
    expect(texts.filter((t) => t === "stable")).toHaveLength(2);
  });

  test("an impure component paints its FIRST result — geometry and paint agree", () => {
    let calls = 0;
    const Impure = (): ReturnType<typeof jsx> => {
      calls += 1;
      // Returns a different label each invocation: pre-fix, measure sized
      // result #1 while place painted result #2.
      return jsx(Text, { variant: "title", children: `invocation ${calls}` }) as never;
    };
    const tree = jsxs(Column, { padding: "lg", gap: "md", children: jsx(Impure, {}) });
    const { scene } = layoutScreen(theme as never, tree as never, 720);
    expect(calls).toBe(1);
    const texts = scene.ops.filter((op) => op.op === "text").map((op) => (op as { text: string }).text);
    expect(texts).toContain("invocation 1");
    expect(texts.some((t) => t === "invocation 2")).toBe(false);
  });

  test("an absent function child has the same scene and gaps as an omitted child", () => {
    const button = (label: string) => jsx(Button, { onPress: () => {}, children: label });
    let calls = 0;
    function MaybeButton({ show }: { show: boolean }): WidgetNode | null {
      calls += 1;
      return show ? button("Optional") : null;
    }
    function WrappedButton(props: { show: boolean }): WidgetNode {
      return jsx(MaybeButton, props);
    }
    const before = button("Before");
    const after = button("After");
    const row = (middle?: WidgetNode) => jsxs(Row, { gap: 12, children: [before, middle, after] });
    const omitted = layoutScreen(theme, row(), 320);
    const hidden = layoutScreen(theme, row(jsx(WrappedButton, { show: false })), 320);
    expect(hidden.scene).toEqual(omitted.scene);
    expect(hidden.tapRuns).toHaveLength(2);
    expect(calls).toBe(1);

    const visible = layoutScreen(theme, row(jsx(WrappedButton, { show: true })), 320);
    expect(visible.scene.semantics?.nodes.map((node) => node.label)).toEqual(["Before", "Optional", "After"]);
    expect(visible.tapRuns).toHaveLength(3);
    expect(calls).toBe(2);
  });

  test("a null child cannot become the sizing child of a Stack", () => {
    function Hidden(): null { return null; }
    const base = jsx(SizedBox, { width: 140, height: 84 });
    const text = jsx(Text, { children: "Overlay" });
    const omitted = layoutScreen(theme, jsxs(Stack, { children: [base, text] }), 320);
    const hidden = layoutScreen(theme, jsxs(Stack, { children: [jsx(Hidden, {}), base, text] }), 320);
    expect(hidden.scene).toEqual(omitted.scene);
    expect(hidden.scene.contentHeight).toBe(84);
  });

  test("function props preserve a single widget and an explicitly supplied child array", () => {
    function PassThrough({ children }: { children: WidgetNode }): WidgetNode {
      return children;
    }
    function FromTuple({ children }: { children: readonly [null, WidgetNode] }): WidgetNode {
      return children[1];
    }
    const text = jsx(Text, { children: "Passed through" });
    const expected = layoutScreen(theme, text, 320).scene;
    const authoredTuple = [null, text] as const;
    expect(layoutScreen(theme, jsx(PassThrough, { children: text }), 320).scene).toEqual(expected);
    expect(layoutScreen(theme, jsx(FromTuple, { children: authoredTuple }), 320).scene).toEqual(expected);
  });

  test("a function receives the child array captured when its node was constructed", () => {
    function First({ children }: { children: readonly WidgetNode[] }): WidgetNode {
      return children[0]!;
    }
    const original = jsx(Text, { children: "Original" });
    const children = [original];
    const tree = jsx(First, { children });
    children[0] = jsx(Text, { children: "Changed later" });
    expect(layoutScreen(theme, tree, 320).scene).toEqual(layoutScreen(theme, original, 320).scene);
  });

  test("a hidden function child does not contribute text to its parent's interactive label", () => {
    function Hidden(_props: { children: string }): null { return null; }
    function WrappedHidden(props: { children: string }): WidgetNode { return jsx(Hidden, props); }
    function WrappedScaffold(): WidgetNode { return jsx(Scaffold, { children: "Unpainted text" }); }
    const tree = jsx(GestureDetector, {
      onTap: () => {},
      children: jsxs(Column, { children: [
        jsx(WrappedHidden, { children: "Hidden label" }),
        jsx(Text, { children: "Visible label" }),
        jsx(WrappedScaffold, {}),
      ] }),
    });
    const { scene } = layoutScreen(theme, tree, 320);
    expect(scene.semantics?.nodes.map((node) => node.label)).toEqual(["Visible label"]);
  });

  test("interactive semantics follow the resolved tree, not authored children", () => {
    function Hidden(_props: { children: string }): null { return null; }
    function Label(_props: { children: string }): WidgetNode {
      return jsxs(Column, { children: [
        jsx(Text, { children: "Visible label" }),
        jsx(Hidden, { children: "Hidden label" }),
      ] });
    }
    const tree = jsx(GestureDetector, {
      onTap: () => {},
      children: jsx(Label, { children: "Authored label" }),
    });
    const { scene } = layoutScreen(theme, tree, 320);
    expect(scene.semantics?.nodes.map((node) => node.label)).toEqual(["Visible label"]);
  });

  test("a null decision inside ThemeScope uses the scoped scheme in measure and place", () => {
    function ScopedOnly(_props: Record<string, never>, context?: { palette: { primary: string } }): WidgetNode | null {
      return context?.palette.primary === "#00E5FF" ? jsx(Text, { children: "Scoped visible" }) : null;
    }
    const tree = ThemeScopeBox({
      scheme: { primary: "#00E5FF" },
      children: jsx(ScopedOnly, {}),
    });
    const { scene } = layoutScreen(theme, tree as never, 320);
    const texts = scene.ops.filter((op) => op.op === "text").map((op) => (op as { text: string }).text);
    expect(texts).toContain("Scoped visible");
  });

  test("a function returning a malformed widget shape fails with INVALID_TREE", () => {
    const malformed: unknown[] = [
      { kind: "text" },
      { kind: 42, props: {}, children: [] },
      { kind: "text", props: null, children: [] },
      { kind: "text", props: [], children: [] },
      { kind: "text", props: {}, children: "not-a-list" },
      ["text"],
      "text",
      undefined,
    ];
    for (const result of malformed) {
      function Bad(): WidgetNode { return result as WidgetNode; }
      expect(() => layoutScreen(theme, jsx(Card, { children: jsx(Bad, {}) }), 320))
        .toThrow(/must return a widget node or null/);
    }
  });

  test("an unknown host kind fails INVALID_TREE uniformly at root, return, and child", () => {
    const unknown = { kind: "bogus-kind", props: {}, children: [] } as unknown as WidgetNode;
    expect(() => layoutScreen(theme, unknown, 320)).toThrow(/INVALID_TREE|root widget node/);
    function Bad(): WidgetNode { return unknown; }
    expect(() => layoutScreen(theme, jsx(Card, { children: jsx(Bad, {}) }), 320))
      .toThrow(/must return a widget node or null/);
    expect(() => layoutScreen(theme, jsx(Card, { children: unknown }), 320))
      .toThrow(/widget child must be a widget node/);
  });

  test("a root function must resolve to a widget node", () => {
    function Hidden(): null { return null; }
    expect(() => layoutScreen(theme, jsx(Hidden, {}), 320)).toThrow(/root widget cannot resolve to null/);
  });

  test("non-resolving function wrappers fail visibly instead of hanging layout", () => {
    function Loop(): WidgetNode { return jsx(Loop, {}); }
    const tree = jsx(Card, { children: jsx(Loop, {}) });
    expect(() => layoutScreen(theme, tree, 320)).toThrow(/Function widget wrappers did not resolve/);
  });
});

describe("TN-148 long-press regions", () => {
  const heldTree = jsxs(Column, {
    padding: "lg",
    children: jsx(
      GestureDetector,
      {
        onTap: () => {},
        onLongPress: () => {},
        children: jsx(Text, { children: "icon" }),
      }
    ),
  });

  test("a GestureDetector with both handlers emits two regions, same frame, gestures tap and long-press", () => {
    const { scene, tapRuns } = layoutScreen(theme as never, heldTree as never, 720);
    expect(scene.taps).toHaveLength(2);
    const [tap, hold] = scene.taps;
    expect(tap!.action).toBe("tap");
    expect(hold!.action).toBe("long-press");
    expect(hold!.x).toBe(tap!.x);
    expect(hold!.y).toBe(tap!.y);
    expect(hold!.w).toBe(tap!.w);
    expect(hold!.h).toBe(tap!.h);
    // Same run table, index-aligned: payload.id is the tapRuns index.
    expect(tap!.payload.id).toBeLessThan(tapRuns.length);
    expect(hold!.payload.id).toBeLessThan(tapRuns.length);
    expect(tap!.payload.id).not.toBe(hold!.payload.id);
  });

  test("tap-only widgets are unchanged — exactly one region, action tap (golden trees keep their digests)", () => {
    const tree = jsxs(Column, {
      padding: "lg",
      children: jsx(GestureDetector, { onTap: () => {}, children: jsx(Text, { children: "plain" }) }),
    });
    const { scene } = layoutScreen(theme as never, tree as never, 720);
    expect(scene.taps).toHaveLength(1);
    expect(scene.taps[0]!.action).toBe("tap");
  });

  test("onLongPress alone registers only the long-press region (onTap stays optional)", () => {
    const tree = jsxs(Column, {
      padding: "lg",
      children: jsx(GestureDetector, { onLongPress: () => {}, children: jsx(Text, { children: "hold" }) }),
    });
    const { scene } = layoutScreen(theme as never, tree as never, 720);
    expect(scene.taps).toHaveLength(1);
    expect(scene.taps[0]!.action).toBe("long-press");
  });
});

describe("TN-199 scene transparency", () => {
  const tree = Column({ children: [Text({ children: "notch" })] }) as never;
  const theme = { colors: { surface: "#101014" } } as never;

  test("transparent option emits scene.transparent and leaves background for degradation", () => {
    const { scene } = layoutScreen(theme as never, tree, 720, undefined, {
      transparent: true,
    });
    expect(scene.transparent).toBe(true);
    // background stays on the wire: older hosts degrade to the opaque fill.
    expect(scene.background).toBe("#101014");
  });

  test("absent option leaves the field off the scene (byte-identical to before)", () => {
    const { scene } = layoutScreen(theme as never, tree, 720);
    expect(scene.transparent).toBeUndefined();
    expect(JSON.stringify(scene)).not.toContain('"transparent"');
  });

  test("non-boolean fails the commit (fail-visible)", () => {
    let caught: unknown;
    try {
      layoutScreen(theme as never, tree, 720, undefined, {
        transparent: "yes" as never,
      });
    } catch (e) {
      caught = e;
    }
    expect(caught).toBeInstanceOf(LayoutError);
    expect((caught as LayoutError).code).toBe("INVALID_TRANSPARENCY");
  });
});
