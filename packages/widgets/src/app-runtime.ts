/**
 * Application runtime — the public execution contract of the TN-133
 * extraction (slice 2).
 *
 * Executes real @tenunjs/core screen definitions (initialState, typed
 * actions, view) against the public display-list lowering: it owns the
 * active route, per-screen sessions, host-verb dispatch, and the
 * STATE_SCHEMA-versioned snapshot that carries application state across
 * bundle swaps (hot reload, OTA).
 *
 * Behavior-preserving extraction of the proven loop that lived in
 * examples/gallery-preview/runtime.ts (GalleryRuntime), with the
 * contract edges the classification (PR #209) marked "provisional →
 * candidate for supported" now made explicit and fail-closed:
 *
 *  - unknown routes, unknown dispatch verbs, malformed/foreign tap ids,
 *    null view() results, schema-mismatched snapshots, and use after
 *    dispose throw ApplicationRuntimeError instead of being silently
 *    swallowed (the gallery loop ignored all of these);
 *  - action contexts receive a REAL AbortSignal when the engine provides
 *    one (aborted by dispose()); bare embeddable engines without the Web
 *    API — QuickJS today — get the runtime's minimal abort surface with
 *    the same `aborted` + 'abort'-listener semantics;
 *  - async action results are still not awaited across the synchronous
 *    host bridge, but rejections are routed to onAsyncActionError
 *    instead of becoming dropped promises, and settlement (fulfilled or
 *    rejected) fires onStateInvalidation so a host can repaint — the
 *    commit-after-TAP path alone cannot see async completion;
 *  - navigation-by-action is not baked in: applications wire it through
 *    `services` (the gallery's home-screen special case moved into the
 *    example, where it belongs);
 *  - TN-153: a split screen's controller `load` hook runs on fresh
 *    mounts (constructor and first navigate) — bootstrap data loads are
 *    a runtime concern, not something each host should have to kick;
 *    restore remounts are exempt (the snapshot is authoritative);
 *  - TN-142: the host→runtime push channel is first-class. Companion
 *    apps are push-driven — live data and link-state reality arrive
 *    while the user is idle — so hosts deliver out-of-band payloads
 *    through push()/pushState()/pushTo() into the SAME action runs taps
 *    use, instead of each app improvising capture-after-mount wrappers
 *    over view() contexts (the pattern this replaced lived in
 *    examples/votol/src/runtime.ts).
 *
 * Rendering goes through layoutScreen with the APPLICATION-OWNED theme;
 * no gallery theming is baked into this module. Hosts consume the scene
 * JSON via ./host-handoff (installHostHandoff) — the exact protocol the
 * Android bridge already speaks.
 *
 * Still example-owned and NOT part of this contract: any specific screen
 * registry, gallery chrome (e.g. the non-home back bar), and the bundle
 * compiler / arbitrary-entry resolution (TN-023).
 */

import type { ScreenDefinition } from "@tenunjs/core";
import type { WidgetNode } from "@tenunjs/jsx-runtime";
import {
  LayoutError, buildTokenSet, layoutScreen, normalizeSceneTransition, resolveRoles,
  validateLayoutViewport, validateLocale, validatePlatform, validateTextScale, withWidgetContext,
} from "./display-list";
import type { DisplayListScene, LayoutViewport, PlatformKind, SceneTransition, SceneTransitionRequest, WidgetContext } from "./display-list";
import type { ThemeConfig } from "./index";
import type { ThemePalette } from "./theme-slots";
import { TextInputError, nextTextRevision, numericDraftError, validateTextEditEvent, validateTextInputIdentity } from "./text-input";
import type { TextFieldBinding, TextInputIdentity, TextInputSessionState } from "./text-input";

/** Snapshot contract version. Bump only with a deliberate migration design:
 *  hosts carry state across a bundle swap only when both sides match. */
export const APPLICATION_STATE_SCHEMA = 1;

/** Plan B2: the back stack is a bounded origin list, not an unbounded history. */
const BACK_STACK_CAP = 64;

/**
 * TN-187: the host's environment descriptor — every field optional;
 * absent fields keep their current value (see setEnvironment).
 */
export interface HostEnvironment {
  locale?: string;
  textScale?: number;
  platform?: PlatformKind;
}

/** Schema-versioned state. Object snapshots detach plain record and array
 *  data; the host handoff still owns JSON serialization. */
export interface ApplicationSnapshot {
  readonly route: string;
  readonly states: Record<string, unknown>;
  readonly stateSchema: number;
}

/**
 * P1-01 internal scene-acceptance result. The host reports one per
 * committed candidate generation; this is an internal ownership signal,
 * NOT a public receipt/CLI contract (that is a later slice).
 */
export interface SceneAcceptanceResult {
  readonly sceneGen: number;
  readonly status: "accepted" | "rejected";
  /** Host diagnostic for a rejection (e.g. contract violation text). */
  readonly diagnostic?: string;
  /** False for duplicate/stale/unknown acknowledgments (ignored). */
  readonly applied: boolean;
}

interface SceneBindings {
  route: string;
  tapRuns: Array<() => void>;
  textFields: Map<string, TextFieldBinding>;
  textInput: TextInputSessionState | undefined;
  textInputEpoch: number;
}

export interface ApplicationRender {
  readonly scene: DisplayListScene;
  /**
   * P1-01: candidate generation for this render. Rendering proposes;
   * only host acceptance (acceptScene) publishes its input bindings as
   * authoritative for generation-tagged dispatch.
   */
  readonly sceneGen: number;
  /** TN-173: present when any widget color prop carried a ColorRef — the
   *  same geometry and taps with slot identity intact (the committed
   *  `scene` is fully baked; hosts never see refs). */
  readonly semanticScene?: DisplayListScene;
  readonly tapRuns: Array<() => void>;
}

/** TN-169: navigation options. `transition` requests a host-evaluated
 *  route transition on the next committed scene (see SceneTransition). */
export interface NavigateOptions {
  transition?: SceneTransitionRequest;
}

export type ApplicationServices = Record<string, unknown>;

export interface ApplicationRuntimeOptions {
  /** Screen registry the application provides; keys are route names. */
  readonly screens: Record<string, ScreenDefinition<any, any>>;
  /** Route mounted at construction. Must exist in `screens`. */
  readonly initial: string;
  /** Application-owned theme passed to layoutScreen unchanged. */
  readonly theme: ThemeConfig;
  /**
   * TN-173: the slot palette ColorRef widget props bake against at the
   * commit boundary. Required exactly when any screen uses colorSlot()
   * colors; composes with `theme` (roles keep driving defaults).
   */
  readonly palette?: ThemePalette;
  /** Merged into every action context (e.g. a navigate callback). */
  readonly services?: ApplicationServices;
  /** TN-068: initial ambient locale tag (default "en-US"). */
  readonly locale?: string;
  /** TN-068: initial ambient textScale factor (default 1.0). */
  readonly textScale?: number;
  /** TN-068: initial target platform environment (default "android"). */
  readonly platform?: PlatformKind;
  /** Legacy design width with unbounded root height; mutually exclusive with viewport. */
  readonly designWidth?: number;
  /** Finite root constraints in design units; copied before the first screen mounts. */
  readonly viewport?: LayoutViewport;
  /** Sink for async action rejections (they cannot cross the sync bridge). */
  readonly onAsyncActionError?: (info: {
    screen: string;
    action: string;
    error: unknown;
  }) => void;
}

export type ApplicationErrorCode =
  | "INVALID_INITIAL_SCREEN"
  | "UNKNOWN_SCREEN"
  | "UNKNOWN_ACTION"
  | "TAP_TARGET_UNKNOWN"
  | "INVALID_VIEW"
  | "INVALID_THEME"
  | "INVALID_INSET"
  | "SNAPSHOT_INVALID"
  | "SNAPSHOT_SCHEMA_MISMATCH"
  | "RUNTIME_DISPOSED";

export class ApplicationRuntimeError extends Error {
  readonly code: ApplicationErrorCode;

  constructor(code: ApplicationErrorCode, message: string) {
    super(`[TENUN_APP_ERROR] ${message}`);
    this.name = "ApplicationRuntimeError";
    this.code = code;
  }
}

function isSnapshotPrototype(prototype: object, intrinsic: ObjectConstructor | ArrayConstructor): boolean {
  if (prototype === intrinsic.prototype) return true;
  // A foreign realm has distinct intrinsics. Check the prototype's own
  // constructor and its backlink, without invoking accessors or trusting a name.
  const constructor = Object.getOwnPropertyDescriptor(prototype, "constructor")?.value;
  return typeof constructor === "function" &&
    Function.prototype.toString.call(constructor) === Function.prototype.toString.call(intrinsic) &&
    Object.getOwnPropertyDescriptor(constructor, "prototype")?.value === prototype;
}

/** Copy plain record and array data without normalizing through JSON or
 *  requiring structuredClone (a bare QuickJS host need not provide it).
 *  Custom objects and objects with accessors or serializers retain their
 *  existing references, outside the detached-data guarantee.
 *
 *  The walk is iterative (explicit stack, one frame per open record/array)
 *  rather than recursive, so nesting depth is bounded by heap, not by the
 *  call stack: a 25,000-deep plain-record state copies without overflowing
 *  (PR #300 fix-forward, issue #336). A copy shell is registered in `copies`
 *  before its children are visited, so cycles and shared references keep
 *  their identity; descriptors are only defined on the shell once every
 *  child has been replaced by its copy, which keeps frozen and
 *  non-extensible sources copyable exactly as before. */
function copySnapshotData(value: unknown, copies: WeakMap<object, object>): unknown {
  interface Frame {
    readonly source: object;
    readonly copy: object;
    readonly properties: Record<PropertyKey, PropertyDescriptor>;
    readonly keys: PropertyKey[];
    index: number;
  }

  // Start copying one value: returns the value to store in the parent
  // descriptor (primitive / by-reference passthrough / existing copy /
  // fresh shell) plus, for a fresh shell, the frame that fills it in.
  const start = (input: unknown): { copied: unknown; frame?: Frame } => {
    if (input === null || typeof input !== "object") return { copied: input };
    const existing = copies.get(input);
    if (existing !== undefined) return { copied: existing };

    const prototype = Object.getPrototypeOf(input);
    const array = Array.isArray(input);
    if (prototype !== null && !isSnapshotPrototype(prototype, array ? Array : Object)) {
      return { copied: input };
    }
    const properties = Object.getOwnPropertyDescriptors(input) as Record<PropertyKey, PropertyDescriptor>;
    const keys = Reflect.ownKeys(properties);
    // Leave executable properties to the existing serializer, with their original receiver.
    if (keys.some((key) => {
      const property = properties[key];
      return !("value" in property) || (key === "toJSON" && typeof property.value === "function");
    })) return { copied: input };
    if (!Object.hasOwn(properties, "toJSON")) {
      for (let parent = prototype; parent !== null; parent = Object.getPrototypeOf(parent)) {
        const serializer = Object.getOwnPropertyDescriptor(parent, "toJSON");
        if (serializer === undefined) continue;
        if (!("value" in serializer) || typeof serializer.value === "function") return { copied: input };
        break;
      }
    }

    const copy: object = array ? Object.setPrototypeOf([], prototype) : Object.create(prototype);
    copies.set(input, copy);
    return { copied: copy, frame: { source: input, copy, properties, keys, index: 0 } };
  };

  const root = start(value);
  if (root.frame === undefined) return root.copied;
  const stack: Frame[] = [root.frame];
  while (stack.length > 0) {
    const frame = stack[stack.length - 1]!;
    if (frame.index < frame.keys.length) {
      const property = frame.properties[frame.keys[frame.index++]!]!;
      const child = start(property.value);
      property.value = child.copied;
      if (child.frame !== undefined) stack.push(child.frame);
    } else {
      stack.pop();
      Object.defineProperties(frame.copy, frame.properties);
      if (!Object.isExtensible(frame.source)) Object.preventExtensions(frame.copy);
    }
  }
  return root.copied;
}

interface Session {
  readonly name: string;
  readonly state: any;
  readonly actions: Record<string, (input?: unknown) => void>;
}

/** Restore options: strict by default; forgiving mode exists for state
 *  carry across bundle SWAPS (hot reload / OTA), where the old snapshot
 *  may legitimately reference screens a newer bundle removed. */
export interface RestoreOptions {
  readonly ignoreUnknownScreens?: boolean;
}

function isThenable(value: unknown): value is Promise<unknown> {
  return (
    typeof value === "object" &&
    value !== null &&
    typeof (value as { then?: unknown }).then === "function"
  );
}

/**
 * Abort source for action signals. The platform AbortController is used
 * whenever the engine provides one (browsers, Node/Bun tooling, host
 * tests); bare embeddable engines — QuickJS in the Android prototype —
 * ship no AbortController (it is a Web API, not ECMAScript), and
 * constructing one at bundle-eval time failed the device boot
 * (verify-android-device, overlay suite). The fallback keeps the surface
 * actions actually consume: `aborted` plus 'abort' listener notification.
 */
function createAbortSource(): { signal: AbortSignal; abort(): void } {
  if (typeof AbortController === "function") {
    return new AbortController();
  }
  const listeners = new Set<() => void>();
  const signal = {
    aborted: false,
    addEventListener(_type: string, listener: () => void) {
      listeners.add(listener);
    },
    removeEventListener(_type: string, listener: () => void) {
      listeners.delete(listener);
    },
  };
  return {
    signal: signal as unknown as AbortSignal,
    abort() {
      if (signal.aborted) return;
      signal.aborted = true;
      for (const listener of [...listeners]) listener();
    },
  };
}

export class ApplicationRuntime {
  private readonly screens: Record<string, ScreenDefinition<any, any>>;
  private theme: ThemeConfig;
  private slotPalette: ThemePalette | undefined;
  private locale: string;
  private textScale: number;
  private platform: PlatformKind;
  private readonly services: ApplicationServices;
  private readonly designWidth: number | undefined;
  private viewport: Readonly<LayoutViewport> | undefined;
  /** Host-delivered IME inset in logical px; renders reserve it from the viewport height. */
  private imeInset = 0;
  /** Origin routes recorded by navigate(); goBack pops LIFO. Never in snapshots. */
  private backStack: string[] = [];
  private readonly onAsyncActionError:
    | ((info: { screen: string; action: string; error: unknown }) => void)
    | undefined;
  private readonly abort = createAbortSource();
  private readonly sessions = new Map<string, Session>();
  /** TN-142: latest payload per state channel (latest-wins; see pushState). */
  private readonly stateChannels = new Map<string, unknown>();
  private current: string;
  // Fresh per activation. A route restored later must not recover its old
  // platform action handles, even when its semantic nodes look identical.
  private routeEpoch = 1;
  private lastTapRuns: Array<() => void> = [];
  /**
   * P1-01 generation ownership. `acceptedBindings` is PINNED: rejected
   * candidates never evict it, however many arrive. Pending candidates
   * are bounded separately; an evicted/unknown generation fails closed.
   * Legacy dispatch (no sceneGen in payload) keeps using lastTapRuns —
   * the explicit old-host compatibility path, with no generation claim.
   */
  private nextSceneGen = 1;
  private acceptedBindings: (SceneBindings & { sceneGen: number }) | undefined;
  private readonly pendingBindings = new Map<number, SceneBindings>();
  private sceneAcceptanceActive = false;
  private textFields = new Map<string, TextFieldBinding>();
  private activeTextInput: TextInputSessionState | undefined;
  // A late acceptance must not undo an edit, focus transfer or blur that
  // ran after the candidate was rendered.
  private textInputEpoch = 0;
  private nextTextSessionId = 1;
  private readonly staleListeners = new Set<() => void>();
  /** TN-169: stamped onto the next rendered scene, then cleared. */
  private pendingTransition: SceneTransition | null = null;
  private disposedState = false;

  constructor(options: ApplicationRuntimeOptions) {
    if (!options || typeof options !== "object") {
      throw new ApplicationRuntimeError("INVALID_INITIAL_SCREEN", "runtime options are required");
    }
    if (!options.screens || typeof options.screens !== "object") {
      throw new ApplicationRuntimeError("INVALID_INITIAL_SCREEN", "runtime requires a screens registry");
    }
    if (!Object.hasOwn(options.screens, options.initial)) {
      throw new ApplicationRuntimeError(
        "INVALID_INITIAL_SCREEN",
        `initial route "${options.initial}" is not a registered screen`
      );
    }
    if (options.viewport !== undefined && options.designWidth !== undefined) {
      throw new LayoutError("INVALID_VIEWPORT", "ApplicationRuntime requires either viewport or designWidth, not both");
    }
    const viewport = options.viewport === undefined ? undefined : validateLayoutViewport(options.viewport);
    this.screens = options.screens;
    this.theme = options.theme;
    this.slotPalette = options.palette;
    this.locale = options.locale !== undefined
      ? validateLocale(options.locale, "runtime options.locale")
      : "en-US";
    this.textScale = options.textScale !== undefined
      ? validateTextScale(options.textScale, "runtime options.textScale")
      : 1.0;
    this.platform = options.platform !== undefined
      ? validatePlatform(options.platform, "runtime options.platform")
      : "android";
    this.services = { ...(options.services ?? {}) };
    this.designWidth = options.designWidth;
    this.viewport = viewport;
    this.onAsyncActionError = options.onAsyncActionError;
    this.current = options.initial;
    this.sessions.set(options.initial, this.mount(options.initial));
  }

  route(): string {
    return this.current;
  }

  routes(): string[] {
    return Object.keys(this.screens);
  }

  get disposed(): boolean {
    return this.disposedState;
  }

  /** The schema constant snapshots carry; hosts compare both sides. */
  stateSchema(): number {
    return APPLICATION_STATE_SCHEMA;
  }

  /**
   * Updates finite surface constraints without remounting screens or changing
   * application state. Viewport belongs to the surface, so snapshots never
   * carry it. Hosts must explicitly supply metrics; no new dispatch verb is
   * introduced here. Identical dimensions do not invalidate a committed scene.
   */
  setViewport(viewport: LayoutViewport): void {
    this.assertLive();
    const next = validateLayoutViewport(viewport);
    if (this.viewport?.width === next.width && this.viewport.height === next.height) return;
    this.viewport = next;
    // Coordinates from the previous layout cannot target the new surface.
    // A subscribed handoff rebuilds this table synchronously on invalidation.
    this.lastTapRuns = [];
    this.clearSceneBindings();
    this.notifyStale();
  }

  /**
   * IME inset (logical px) delivered by the host (verb "INSET", VIEWPORT
   * negotiation precedent). The next render lays the scene out in a viewport
   * whose height is reduced by the inset, so bottom-anchored chrome and
   * content sit above the keyboard ("keyboard-aware reveal" floor). Not part
   * of state snapshots; 0 restores the full viewport.
   */
  setImeInset(inset: number): void {
    this.assertLive();
    if (typeof inset !== "number" || !Number.isFinite(inset) || inset < 0) {
      throw new ApplicationRuntimeError("INVALID_INSET", "IME inset must be a finite nonnegative number");
    }
    if (this.imeInset === inset) return;
    this.imeInset = inset;
    this.lastTapRuns = [];
    this.clearSceneBindings();
    this.notifyStale();
  }

  /**
   * TN-170: swaps the application-owned theme through the same
   * invalidation channel as setViewport. Route, screen sessions,
   * application state, viewport, and the active text-input session are
   * preserved — a palette switch updates the next committed frame with
   * no per-screen wiring and no changed input state (colors ride the
   * role plumbing screens already consume). The theme is not part of
   * state snapshots: restoring a snapshot keeps the CURRENT theme.
   */
  setTheme(theme: ThemeConfig): void {
    this.assertLive();
    if (!theme || typeof theme !== "object" || Array.isArray(theme)) {
      throw new ApplicationRuntimeError("INVALID_THEME", "theme must be an object");
    }
    if (theme.colors !== undefined && (typeof theme.colors !== "object" || Array.isArray(theme.colors))) {
      throw new ApplicationRuntimeError("INVALID_THEME", "theme.colors must be an object");
    }
    this.theme = theme;
    this.notifyStale();
  }

  /**
   * TN-173: swaps the slot palette ColorRef props bake against — the
   * same invalidation channel as setTheme (route, sessions, state,
   * viewport, and input preserved; one commit per swap). Not part of
   * state snapshots.
   */
  setPalette(palette: ThemePalette): void {
    this.assertLive();
    if (!palette || typeof palette !== "object" || Array.isArray(palette)) {
      throw new ApplicationRuntimeError("INVALID_THEME", "palette must be an object");
    }
    this.slotPalette = palette;
    this.notifyStale();
  }

  /** Current inherited locale tag (TN-068). */
  getLocale(): string {
    return this.locale;
  }

  /** Sets the ambient locale and triggers invalidation (TN-068). */
  setLocale(locale: string): void {
    this.assertLive();
    this.locale = validateLocale(locale, "setLocale");
    this.notifyStale();
  }

  /** Current inherited textScale factor (TN-068). */
  getTextScale(): number {
    return this.textScale;
  }

  /** Sets the ambient textScale and triggers invalidation (TN-068). */
  setTextScale(scale: number): void {
    this.assertLive();
    this.textScale = validateTextScale(scale, "setTextScale");
    this.notifyStale();
  }

  /** Current target platform (TN-068). */
  getPlatform(): PlatformKind {
    return this.platform;
  }

  /** Sets the target platform and triggers invalidation (TN-068). */
  setPlatform(platform: PlatformKind): void {
    this.assertLive();
    this.platform = validatePlatform(platform, "setPlatform");
    this.notifyStale();
  }

  /** Current inherited root widget context (TN-068). */
  getWidgetContext(): WidgetContext {
    return Object.freeze({
      theme: this.theme,
      tokens: buildTokenSet(this.theme),
      palette: resolveRoles(this.theme),
      slotPalette: this.slotPalette,
      locale: this.locale,
      textScale: this.textScale,
      platform: this.platform,
    });
  }

  /**
   * TN-187: applies a PARTIAL host environment (the host's ENVIRONMENT
   * dispatch — locale/textScale/platform). Every field is optional;
   * absent fields keep their current value. All present fields validate
   * BEFORE any assignment (a malformed payload leaves the current
   * environment intact), and the invalidation fires once only when a
   * value actually changed. Not part of state snapshots.
   */
  setEnvironment(environment: HostEnvironment): void {
    this.assertLive();
    if (!environment || typeof environment !== "object" || Array.isArray(environment)) {
      throw new ApplicationRuntimeError("INVALID_THEME", "environment must be an object");
    }
    const locale = environment.locale !== undefined
      ? validateLocale(environment.locale, "environment.locale")
      : this.locale;
    const textScale = environment.textScale !== undefined
      ? validateTextScale(environment.textScale, "environment.textScale")
      : this.textScale;
    const platform = environment.platform !== undefined
      ? validatePlatform(environment.platform, "environment.platform")
      : this.platform;
    const changed = locale !== this.locale || textScale !== this.textScale || platform !== this.platform;
    this.locale = locale;
    this.textScale = textScale;
    this.platform = platform;
    if (changed) this.notifyStale();
  }

  /**
   * TN-169 burst semantics: the stamp rides EVERY commit of the dispatch
   * that carried the navigation, and the host handoff ends the burst when
   * that dispatch ends (see installHostHandoff). Since TNP-006 the handoff
   * coalesces one dispatch to ONE commit — invalidations that fire inside
   * it defer to a dispatch-end flush — so a navigation's transition
   * normally rides its single commit; hosts that only observe the
   * dispatch's final scene see the transition either way. This runtime
   * method itself stays a plain field clear: hosts driving the runtime
   * directly (without the handoff) own their own commit policy.
   */
  endTransitionBurst(): void {
    this.pendingTransition = null;
  }

  navigate(name: string, options?: NavigateOptions): void {
    this.assertLive();
    if (!Object.hasOwn(this.screens, name)) {
      throw new ApplicationRuntimeError("UNKNOWN_SCREEN", `unknown screen "${name}"`);
    }
    // TN-169: a navigation may request a host-evaluated transition. The
    // descriptor is stamped on the FIRST scene rendered after this call
    // (exactly one commit) and then clears; a navigation without options
    // cancels any pending one. Snapshots never carry it.
    this.pendingTransition = options?.transition === undefined
      ? null
      : normalizeSceneTransition(options.transition);
    if (this.current !== name) {
      this.endTextInput();
      // Plan B2: Back routes through one owner. Every route CHANGE records
      // the origin for goBack() — same-name navigation never grows the
      // stack. Bounded: a long-lived session cycling routes cannot grow it
      // without limit; the oldest origins drop past the cap.
      this.backStack.push(this.current);
      if (this.backStack.length > BACK_STACK_CAP) this.backStack.shift();
      this.routeEpoch = this.nextSceneGen;
    }
    this.current = name;
    this.activateRoute(name);
  }

  /**
   * Route activation shared by navigate() and goBack(): mount if needed,
   * drop stale tap/field tables, and TN-142-replay every cached state
   * channel the screen implements — the "no stale hero after Back" property
   * (goBack reactivation MUST see the same state reality a fresh navigate
   * would; otherwise cached device state goes stale on the way back).
   */
  private activateRoute(name: string): void {
    if (!this.sessions.has(name)) this.sessions.set(name, this.mount(name));
    // The new screen has not rendered yet: tap ids from the PREVIOUS
    // scene's committed table must not dispatch against it. render()
    // repopulates the table for the new scene.
    this.lastTapRuns = [];
    this.clearSceneBindings();
    this.textFields.clear();
    if (this.stateChannels.size > 0) {
      const session = this.sessions.get(name)!;
      let delivered = false;
      for (const [channel, input] of this.stateChannels) {
        const action = session.actions[channel];
        if (typeof action === "function") {
          action(input);
          delivered = true;
        }
      }
      if (delivered) this.notifyStale();
    }
  }

  /** Whether goBack() has an origin to pop (plan B2 back ownership). */
  canGoBack(): boolean {
    this.assertLive();
    return this.backStack.length > 0;
  }

  /**
   * Plan B2: Android Back routes through ONE owner. Pops the most recent
   * origin route and returns true; with an empty stack returns false WITHOUT
   * touching state (the host then applies its platform default, e.g. finish).
   * The popped screen's mounted session — and its controller state — is
   * reactivated through the SAME activation path as navigate (channel replay
   * included), never remounted. The stack is not part of state snapshots;
   * restore keeps the current stack. goBack itself carries no transition;
   * apps that want one navigate with explicit options.
   */
  goBack(): boolean {
    this.assertLive();
    const origin = this.backStack.pop();
    if (origin === undefined) return false;
    this.pendingTransition = null;
    if (this.current !== origin) {
      this.endTextInput();
      this.routeEpoch = this.nextSceneGen;
    }
    this.current = origin;
    this.activateRoute(origin);
    this.notifyStale();
    return true;
  }

  /**
   * Renders the active screen through the public lowering. The returned
   * tapRuns array is the live dispatch table for THIS render: hosts echo
   * a region's payload id, dispatch("TAP", id) runs taps[id]. The caller
   * may append entries (example chrome does) before the scene is
   * serialized; dispatch keeps working because the array identity is
   * preserved.
   */
  render(): ApplicationRender {
    this.assertLive();
    let fields: Map<string, TextFieldBinding>;
    const { scene, semanticScene, tapRuns, textFields } = this.lowerCurrentScreen((id) => this.focusTextInput(fields.get(id)));
    fields = new Map(textFields.map((binding) => [binding.props.id, binding]));
    const focused = textFields.find((binding) => binding.descriptor.focused)?.descriptor;
    const textInput = focused ? {
      id: focused.id, sessionId: focused.sessionId, revision: focused.revision,
      text: focused.text, selection: focused.selection, composing: focused.composing,
    } : undefined;
    this.textFields = fields;
    // Old hosts have no ack; retain eager reconciliation for that path only.
    if (!this.sceneAcceptanceActive) this.activeTextInput = textInput;
    this.lastTapRuns = tapRuns;
    // P1-01: this render PROPOSES a candidate generation; it does not
    // publish. Pending retention is bounded; accepted bindings are pinned.
    const sceneGen = this.nextSceneGen;
    if (!Number.isSafeInteger(sceneGen)) {
      throw new ApplicationRuntimeError("INVALID_VIEW", "scene generations are exhausted");
    }
    this.nextSceneGen++;
    // semanticScene shares the same projection when color refs are present.
    if (scene.semantics) scene.semantics.ownerId = `${this.current}#${this.routeEpoch}`;
    this.pendingBindings.set(sceneGen, { route: this.current, tapRuns, textFields: fields, textInput,
      textInputEpoch: this.textInputEpoch });
    while (this.pendingBindings.size > 8) {
      const oldest = this.pendingBindings.keys().next().value as number;
      this.pendingBindings.delete(oldest);
    }
    // TN-169 burst semantics: every commit of the navigation burst carries
    // the stamp; the next dispatch entry clears it (see dispatch).
    if (this.pendingTransition !== null) {
      scene.transition = this.pendingTransition;
    }
    return semanticScene !== undefined
      ? { scene, semanticScene, tapRuns, sceneGen }
      : { scene, tapRuns, sceneGen };
  }

  /** Lower without changing scene ownership or reconciling the active session. */
  private lowerCurrentScreen(focus: (id: string) => void) {
    const session = this.sessions.get(this.current) ?? this.mount(this.current);
    this.sessions.set(this.current, session);
    const rootCtx = this.getWidgetContext();
    const tree = withWidgetContext(rootCtx, () =>
      (this.screens[session.name]!.view as (context: unknown, widgetContext?: WidgetContext) => WidgetNode)({
        state: session.state,
        actions: session.actions,
      }, rootCtx)
    ) as ReturnType<ScreenDefinition<any, any>["view"]>;
    if (tree === null || tree === undefined) {
      throw new ApplicationRuntimeError(
        "INVALID_VIEW",
        `screen "${session.name}" produced a null view`
      );
    }
    // The IME inset reserves the bottom of the viewport for the keyboard:
    // the scene lays out (and bottom-anchored chrome anchors) above it.
    const base = this.viewport ?? this.designWidth;
    const effective = this.imeInset > 0 && typeof base === "object"
      ? { width: base.width, height: Math.max(1, base.height - this.imeInset) }
      : base;
    return layoutScreen(this.theme, tree, effective, {
      active: this.activeTextInput,
      focus,
    }, {
      palette: this.slotPalette,
      locale: this.locale,
      textScale: this.textScale,
      platform: this.platform,
    });
  }

  /**
   * P1-01: host accepted candidate `sceneGen` — publish its bindings as
   * authoritative and retire every older pending candidate. Duplicate,
   * stale (<= accepted), or unknown acknowledgments are ignored
   * (`applied: false`) and can never revive retired bindings.
   */
  acceptScene(sceneGen: number): SceneAcceptanceResult {
    this.assertLive();
    const candidate = this.pendingBindings.get(sceneGen);
    if (candidate === undefined || (this.acceptedBindings !== undefined && sceneGen <= this.acceptedBindings.sceneGen)) {
      return { sceneGen, status: "accepted", applied: false };
    }
    if (candidate.textInputEpoch !== this.textInputEpoch) {
      this.pendingBindings.delete(sceneGen);
      return { sceneGen, status: "accepted", applied: false };
    }
    this.sceneAcceptanceActive = true;
    this.acceptedBindings = { ...candidate, sceneGen };
    // Once the host has accepted removal/readOnly, no pending proposal
    // rendered before that cancellation can resurrect its session.
    if (this.activeTextInput && !candidate.textInput) this.endTextInput();
    else if (candidate.textInput !== this.activeTextInput) {
      // Acceptance advances the authoritative session (e.g. a controller
      // overwrite at revision+1). Bump the epoch so candidates rendered
      // before this acceptance — which captured the old epoch and may
      // carry the same revision for different text — cannot later be
      // accepted and alias/regress the session. They fail closed and
      // the host re-renders against the new epoch.
      this.textInputEpoch++;
      this.activeTextInput = candidate.textInput;
    }
    for (const gen of [...this.pendingBindings.keys()]) {
      if (gen <= sceneGen) this.pendingBindings.delete(gen);
    }
    return { sceneGen, status: "accepted", applied: true };
  }

  /**
   * P1-01: host rejected candidate `sceneGen` — discard its bindings.
   * The pinned accepted generation (the scene still on screen) remains
   * authoritative, however many candidates are rejected in a row.
   */
  rejectScene(sceneGen: number, diagnostic?: string): SceneAcceptanceResult {
    this.assertLive();
    const applied = this.pendingBindings.delete(sceneGen);
    if (applied) this.sceneAcceptanceActive = true;
    return diagnostic === undefined
      ? { sceneGen, status: "rejected", applied }
      : { sceneGen, status: "rejected", diagnostic, applied };
  }

  /** The generation whose bindings generation-tagged dispatch may run. */
  acceptedSceneGen(): number | undefined {
    return this.acceptedBindings?.sceneGen;
  }

  /**
   * Drop every generation binding (route activation, restore, viewport
   * or inset change, dispose): coordinates/ownership from the previous
   * scene must fail closed until a fresh candidate is accepted. Legacy
   * lastTapRuns clearing stays with the existing call sites.
   */
  private clearSceneBindings(): void {
    this.acceptedBindings = undefined;
    this.pendingBindings.clear();
  }

  /**
   * Host-verb dispatch. The verb set is closed (the display-list contract
   * puts lowercase "tap"/"long-press" in scene regions and hosts echo it
   * verbatim, so comparison is case-insensitive):
   *
   *  - "TAP" { id } — run the tap-run the CURRENT render assigned.
   *  - "LONG-PRESS" { id } — same run table; hosts fire it on hold and
   *    must not also dispatch "TAP" for that press (TN-148).
   *  - "TEXT_EDIT" — full text/selection/composition snapshot guarded by
   *    current field id, sessionId and baseRevision (TN-160).
   *  - "TEXT_BLUR" / "TEXT_SUBMIT" — close that guarded edit session;
   *    submit also invokes the field's current onSubmitted callback.
   *  - "TENUN_RESTORE" — restore a snapshot (see restore).
   *  - "__TENUN_EXPORT" — no-op here; hosts pull state via exportState().
   *
   * Anything else throws UNKNOWN_ACTION (fail-closed).
   */
  dispatch(action: string, payload?: unknown): void {
    this.assertLive();
    const normalized = action.toUpperCase();
    if (normalized === "__TENUN_EXPORT") return;
    if (normalized === "TENUN_RESTORE") {
      this.restore(payload as Partial<ApplicationSnapshot>);
      return;
    }
    if (normalized === "TEXT_EDIT") {
      const edit = validateTextEditEvent(payload);
      const field = this.requireTextInput(edit, true);
      // Numeric-intent fields fail closed on out-of-contract content (a paste or
      // IME leaking letters into a number field). The draft is not adopted; the
      // handoff republishes authority so the host resyncs its editable.
      const contentError = numericDraftError(field.props.keyboardType, edit.text);
      if (contentError !== null) throw new TextInputError("INVALID_TEXT_CONTENT", contentError);
      const previous = this.activeTextInput!;
      const next: TextInputSessionState = {
        id: edit.id, sessionId: edit.sessionId, revision: nextTextRevision(previous.revision),
        text: edit.text, selection: edit.selection, composing: edit.composing,
      };
      this.textInputEpoch++;
      this.activeTextInput = next;
      if (edit.text !== previous.text) {
        try {
          field.props.onChanged(edit.text);
        } catch (error) {
          // Preserve cancellation/navigation performed by a callback. Controller
          // side effects are its own contract; the pending edit itself is not adopted.
          if (this.activeTextInput === next) this.activeTextInput = previous;
          throw error;
        }
      }
      return;
    }
    if (normalized === "TEXT_BLUR" || normalized === "TEXT_SUBMIT") {
      const identity = validateTextInputIdentity(payload);
      const field = this.requireTextInput(identity, normalized === "TEXT_SUBMIT");
      this.endTextInput();
      if (normalized === "TEXT_SUBMIT") {
        // Plan A2: "next" advances focus to the following editable field in
        // layout order — but ONLY on the same screen. onSubmitted may
        // navigate; an automatic transfer must never land on a DIFFERENT
        // route's field that happens to sort after the origin id.
        const originRoute = this.current;
        const authority = this.sceneAcceptanceActive ? this.acceptedBindings : undefined;
        field.props.onSubmitted?.();
        if (field.props.inputAction === "next" && this.current === originRoute) {
          if (authority) {
            if (this.acceptedBindings !== authority) return;
            // Next belongs to the submitted scene, not the latest render.
            // Verify that live layout still has the same successor (the
            // callback may remove/reorder fields) without publishing it.
            const target = this.nextEditableField(authority.textFields, field.props.id);
            if (target) {
              const live = this.lowerCurrentScreen(() => undefined).textFields;
              const liveTarget = this.nextEditableField(new Map(live.map((binding) => [binding.props.id, binding])), field.props.id);
              if (liveTarget?.props.id === target.props.id) this.focusTextInput(liveTarget);
            }
          } else {
            this.render();
            const target = this.nextEditableField(this.textFields, field.props.id);
            if (target) this.focusTextInput(target);
          }
        }
      }
      return;
    }
    if (normalized === "TAP" || normalized === "LONG-PRESS") {
      const id =
        typeof payload === "number"
          ? payload
          : typeof (payload as { id?: unknown } | undefined)?.id === "number"
            ? ((payload as { id: number }).id as number)
            : NaN;
      const sceneGen = (payload as { sceneGen?: unknown } | undefined)?.sceneGen;
      // P1-01: a generation-tagged gesture (host knows the protocol)
      // routes ONLY through the pinned accepted bindings for exactly
      // that generation. Rejected/stale/unknown generations, and an
      // accepted scene whose route is no longer live (state navigated
      // under it), fail closed — correct binding or no action, never a
      // different scene's callback. Untagged payloads are the explicit
      // legacy-host path and keep the latest-render table.
      let tapRuns = this.lastTapRuns;
      if (sceneGen !== undefined) {
        const accepted = this.acceptedBindings;
        if (
          typeof sceneGen !== "number" ||
          accepted === undefined ||
          accepted.sceneGen !== sceneGen ||
          accepted.route !== this.current
        ) {
          throw new ApplicationRuntimeError(
            "TAP_TARGET_UNKNOWN",
            `tap payload ${JSON.stringify(payload ?? null)} names scene generation ${String(sceneGen)}, which is not the accepted live generation (${accepted?.sceneGen ?? "none"})`
          );
        }
        tapRuns = accepted.tapRuns;
      }
      if (!Number.isInteger(id) || id < 0 || id >= tapRuns.length) {
        throw new ApplicationRuntimeError(
          "TAP_TARGET_UNKNOWN",
          `tap payload ${JSON.stringify(payload ?? null)} does not name a run in the current scene (${tapRuns.length} runs)`
        );
      }
      tapRuns[id]!();
      return;
    }
    throw new ApplicationRuntimeError("UNKNOWN_ACTION", `unknown dispatch verb "${action}"`);
  }

  private focusTextInput(field: TextFieldBinding | undefined): void {
    this.assertLive();
    if (!field || field.props.readOnly) {
      throw new TextInputError("STALE_TEXT_SESSION", "TextField is not editable in this scene");
    }
    const id = field.props.id;
    if (this.activeTextInput?.id === id) return;
    const sessionId = this.nextTextSessionId;
    if (!Number.isSafeInteger(sessionId)) {
      throw new TextInputError("INVALID_TEXT_EDIT", "Text input session identities are exhausted");
    }
    this.nextTextSessionId++;
    this.textInputEpoch++;
    const text = field.props.value;
    this.activeTextInput = { id, sessionId, revision: 0, text,
      selection: { base: text.length, extent: text.length }, composing: null };
  }

  /** IME "next": find the following editable field in layout order. */
  private nextEditableField(fields: Map<string, TextFieldBinding>, fromId: string): TextFieldBinding | undefined {
    let afterOrigin = false;
    for (const field of fields.values()) {
      if (afterOrigin && !field.props.readOnly) return field;
      if (field.props.id === fromId) afterOrigin = true;
    }
    return undefined;
  }

  private requireTextInput(identity: TextInputIdentity, checkLive: boolean): TextFieldBinding {
    let fields: Map<string, TextFieldBinding>;
    let published: TextInputSessionState | undefined;
    const versioned = this.sceneAcceptanceActive || identity.sceneGen !== undefined;
    if (versioned) {
      const accepted = this.acceptedBindings;
      if (!accepted || accepted.route !== this.current ||
          (identity.sceneGen !== undefined && identity.sceneGen !== accepted.sceneGen)) {
        throw new TextInputError("STALE_TEXT_SESSION", "Text input callback does not belong to the accepted scene");
      }
      fields = accepted.textFields;
      published = accepted.textInput;
    } else {
      // Legacy callers have no acceptance boundary. Reconcile unannounced
      // controller overwrites/removal/readOnly state before an old IME echo.
      this.render();
      fields = this.textFields;
      published = this.activeTextInput;
    }
    const active = this.activeTextInput;
    const field = fields.get(identity.id);
    if (!published || published.id !== identity.id || published.sessionId !== identity.sessionId ||
        !active || active.id !== identity.id || active.sessionId !== identity.sessionId ||
        !field || field.props.readOnly) {
      throw new TextInputError("STALE_TEXT_SESSION", "Text input callback belongs to an ended or different session");
    }
    if (published.revision !== identity.baseRevision || active.revision !== identity.baseRevision) {
      throw new TextInputError("STALE_TEXT_REVISION", "Text input callback does not match the authoritative revision");
    }
    if (checkLive && versioned) {
      // The controller can change without a host repaint. Inspect the live
      // descriptor without adopting its callbacks or changing scene ownership.
      const live = this.lowerCurrentScreen(() => undefined).textFields.find(({ props }) => props.id === identity.id)?.descriptor;
      const accepted = field.descriptor;
      if (!live?.focused || live.sessionId !== identity.sessionId ||
          live.keyboardType !== accepted.keyboardType || live.readOnly !== accepted.readOnly ||
          live.returnAction !== accepted.returnAction) {
        throw new TextInputError("STALE_TEXT_SESSION", "Text input field is no longer editable under the accepted constraints");
      }
      if (live.revision !== identity.baseRevision) {
        throw new TextInputError("STALE_TEXT_REVISION", "Controlled text changed since the accepted scene");
      }
    }
    return field;
  }

  private endTextInput(): void {
    // Composition already lives in the controlled string; ending a session
    // clears its transient ranges rather than inventing a rollback of app state.
    this.textInputEpoch++;
    this.activeTextInput = undefined;
  }

  // -------------------------------------------------------------------------
  // TN-142 — host→runtime push channel
  // -------------------------------------------------------------------------

  /**
   * Transient push: deliver an out-of-band payload to the ACTIVE
   * screen's action named `channel`, if it has one. No buffering: a
   * channel the active screen doesn't implement is dropped at call time
   * (broadcast semantics — screens subscribe by declaring the action),
   * and nothing is replayed later. Use for routed one-shot events
   * (command results) while the target is on screen.
   */
  push(channel: string, input?: unknown): void {
    this.assertLive();
    this.deliverTo(this.current, channel, input);
  }

  /**
   * State push: like push(), but the payload is cached LATEST-WINS per
   * channel and replayed onto every screen that implements the channel
   * when it becomes active (navigate) — so a host may push before a
   * route is ever mounted and the screen still renders current state,
   * never a blank. Use for live data reality: snapshots, link state.
   *
   * Coalescing/backpressure policy (explicit, frozen): there is no
   * queue anywhere. Active screens receive every push synchronously;
   * pushes that arrive while nobody consumes a channel collapse to the
   * latest one. A screen cannot "fall behind" — it either sees the
   * latest state or is mid-apply of it. Hosts wanting a coarser cadence
   * throttle at the source (their poll loop), not here.
   *
   * restore() is exempt from replay by design: a snapshot is
   * authoritative state replacement, not a route change.
   */
  pushState(channel: string, input?: unknown): void {
    this.assertLive();
    this.stateChannels.set(channel, input);
    this.deliverTo(this.current, channel, input);
  }

  /**
   * Targeted transient push: deliver to a NAMED screen's session —
   * mounted or not — so a result routed back to its origin screen
   * lands even if the user navigated away (the session keeps state;
   * returning shows the outcome). Dropped silently, by contract, when
   * the screen has never been mounted: a result for a screen the user
   * never opened has no session to update (this matches the
   * deliver-if-ever-visited semantics this API replaced). Not cached,
   * never replayed.
   */
  pushTo(screen: string, channel: string, input?: unknown): void {
    this.assertLive();
    this.deliverTo(screen, channel, input);
  }

  /** Shared delivery: session action run + post-apply invalidation. */
  private deliverTo(target: string, channel: string, input: unknown): void {
    const session = this.sessions.get(target);
    if (!session) return;
    const action = session.actions[channel];
    if (typeof action !== "function") return;
    action(input);
    // A delivered sync push mutated state outside a dispatch the host
    // commits after — invalidation-driven hosts repaint; hosts that own
    // their push loop (poll-driven) re-render on their own cadence.
    this.notifyStale();
  }

  exportState(): ApplicationSnapshot {
    this.assertLive();
    const copies = new WeakMap<object, object>();
    const states = Object.fromEntries(Array.from(this.sessions, ([name, session]) =>
      [name, copySnapshotData(session.state, copies)] as const
    ));
    return { route: this.current, states, stateSchema: APPLICATION_STATE_SCHEMA };
  }

  restore(snapshot: Partial<ApplicationSnapshot>, options: RestoreOptions = {}): void {
    this.assertLive();
    if (!snapshot || typeof snapshot !== "object") {
      throw new ApplicationRuntimeError("SNAPSHOT_INVALID", "snapshot must be an object");
    }
    // Cross-bundle state carry is schema-versioned by contract: a snapshot
    // without a schema cannot be compared and is rejected whole. (A schema
    // LESS restore was previously accepted silently — the review probe that
    // pinned this made it a documented fail-closed edge.)
    const stateSchema = snapshot.stateSchema;
    if (stateSchema === undefined) {
      throw new ApplicationRuntimeError(
        "SNAPSHOT_INVALID",
        "snapshot is missing stateSchema — export via exportState() before restoring"
      );
    }
    if (stateSchema !== APPLICATION_STATE_SCHEMA) {
      throw new ApplicationRuntimeError(
        "SNAPSHOT_SCHEMA_MISMATCH",
        `snapshot stateSchema ${String(stateSchema)} does not match runtime schema ${APPLICATION_STATE_SCHEMA}`
      );
    }
    const route = snapshot.route;
    if (route !== undefined && typeof route !== "string") {
      throw new ApplicationRuntimeError("SNAPSHOT_INVALID", "snapshot.route must be a string");
    }
    const ignoreUnknown = options.ignoreUnknownScreens === true;
    const states = snapshot.states;
    if (states !== undefined && (!states || typeof states !== "object")) {
      throw new ApplicationRuntimeError("SNAPSHOT_INVALID", "snapshot.states must be an object");
    }
    const names: string[] = [];
    if (states !== undefined) {
      for (const name of Object.keys(states)) {
        if (Object.hasOwn(this.screens, name)) {
          names.push(name);
        } else if (!ignoreUnknown) {
          throw new ApplicationRuntimeError(
            "UNKNOWN_SCREEN",
            `snapshot references unknown screen "${name}"`
          );
        }
      }
    }
    const knownRoute = route !== undefined && Object.hasOwn(this.screens, route);
    if (route !== undefined && !knownRoute && !ignoreUnknown) {
      throw new ApplicationRuntimeError(
        "UNKNOWN_SCREEN",
        `snapshot route "${route}" is not a registered screen`
      );
    }
    // Prepare all state copies and sessions before replacing any live state.
    // A failed read, copy or mount must not half-apply the snapshot.
    if (states !== undefined) {
      const copies = new WeakMap<object, object>();
      const pending = names.map((name) => [name, copySnapshotData(states[name], copies)] as const);
      const replacements = pending.map(([name, state]) => this.mount(name, { state }));
      for (const session of replacements) this.sessions.set(session.name, session);
    }
    if ((knownRoute && route !== this.current) || names.includes(this.current)) this.routeEpoch = this.nextSceneGen;
    if (knownRoute) this.current = route;
    // The restored screen has not rendered yet: ids from the previously
    // committed scene must not dispatch against it.
    this.lastTapRuns = [];
    this.clearSceneBindings();
    this.textFields.clear();
    this.endTextInput();
  }

  /**
   * Subscribe to out-of-band state changes: fired when an async action
   * settles (fulfilled OR rejected) — the moments state may have mutated
   * without a synchronous dispatch the host could commit after. Hosts use
   * this to repaint; the commit-after-TAP path alone cannot see async
   * completion (the review probe pinned a settled action leaving the
   * committed scene stale). A changed setViewport() also uses this signal
   * so subscribed hosts can commit the new layout. Returns an unsubscribe function. Listeners
   * registered on a disposed runtime simply never fire.
   */
  onStateInvalidation(listener: () => void): () => void {
    this.staleListeners.add(listener);
    return () => {
      this.staleListeners.delete(listener);
    };
  }

  /**
   * Terminal teardown: aborts every action signal. Mutating and
   * rendering entry points (navigate, setViewport, render, dispatch, exportState,
   * restore) throw RUNTIME_DISPOSED afterwards — a host must never
   * drive a disposed runtime. Identity reads (route, routes,
   * stateSchema, disposed) survive for post-mortem logging. Active input and
   * its field callbacks are released; edit-session state is never restored.
   */
  dispose(): void {
    if (this.disposedState) return;
    this.endTextInput();
    this.textFields.clear();
    this.lastTapRuns = [];
    this.clearSceneBindings();
    this.abort.abort();
    this.disposedState = true;
  }

  private assertLive(): void {
    if (this.disposedState) {
      throw new ApplicationRuntimeError("RUNTIME_DISPOSED", "runtime has been disposed");
    }
  }

  /** Out-of-band state changed (async settle) while still live. */
  private notifyStale(): void {
    if (this.disposedState) return;
    for (const listener of [...this.staleListeners]) listener();
  }

  private mount(name: string, restored?: { state: unknown }): Session {
    const screen = this.screens[name]!;
    const controller = "controller" in screen ? screen.controller : screen;
    // The presence of a snapshot entry marks a restore, even for undefined state.
    const state = restored !== undefined ? restored.state : controller.initialState();
    const actions: Record<string, (input?: unknown) => void> = {};
    for (const key of Object.keys(controller.actions)) {
      actions[key] = (input?: unknown) => {
        if (this.disposedState) {
          throw new ApplicationRuntimeError(
            "RUNTIME_DISPOSED",
            `action "${key}" ran against a disposed runtime`
          );
        }
        const handler = (controller.actions as Record<string, unknown>)[key] as
          | ((ctx: unknown) => unknown)
          | { run: (ctx: unknown) => unknown };
        const context = {
          input,
          state,
          services: this.services,
          signal: this.abort.signal,
        };
        const result =
          typeof handler === "function" ? handler(context) : handler.run(context);
        if (isThenable(result)) {
          result.then(
            () => {
              this.notifyStale();
            },
            (error: unknown) => {
              this.notifyStale();
              if (this.onAsyncActionError) {
                this.onAsyncActionError({ screen: name, action: key, error });
              } else {
                throw error;
              }
            },
          );
        }
      };
    }
    // TN-153: the controller's optional load() hook runs on FRESH mounts
    // (constructor and first navigate) — never on restore remounts, where
    // the snapshot is authoritative state and re-loading would overwrite
    // what was just restored. An async load settles out-of-band:
    // settlement fires onStateInvalidation exactly like an async action,
    // so invalidation-driven hosts repaint when the data lands (the
    // Android host settles it through the native job drain, TN-151).
    if (restored === undefined) {
      const load = (controller as { load?: (ctx: unknown) => unknown }).load;
      if (typeof load === "function") {
        const loaded = load({
          state,
          services: this.services,
          signal: this.abort.signal,
        });
        if (isThenable(loaded)) {
          loaded.then(
            () => {
              this.notifyStale();
            },
            (error: unknown) => {
              this.notifyStale();
              if (this.onAsyncActionError) {
                this.onAsyncActionError({ screen: name, action: "load", error });
              } else {
                throw error;
              }
            },
          );
        }
      }
    }
    return { name, state, actions };
  }
}
