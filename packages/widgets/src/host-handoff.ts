/**
 * Host handoff — the public commit/dispatch adapter of the TN-133
 * extraction (slice 2).
 *
 * This is literally the protocol the Android bridge already consumes
 * (previously example-private in embedders/android/tools/gallery-bundle/
 * device-entry.ts), behavior-preserving:
 *
 *  - `commit(sceneJson)` hands each rendered scene to the host. The
 *    default stores the last scene for headless drivers; a host passes
 *    its native bridge function (the QuickJS JNI `tenun_commit`).
 *  - `dispatch(action, payloadJson)` is the synchronous host→app entry:
 *    "__TENUN_EXPORT" returns the state snapshot JSON (hot reload / OTA
 *    carry), "__TENUN_STATE_SCHEMA" returns the schema version, "TAP"
 *    and "LONG-PRESS" run the current scene's gesture table and COMMIT
 *    the new scene (the commit after dispatch is what repaints the
 *    phone; a fired long-press suppresses that press's tap — hosts own
 *    that rule), "TENUN_RESTORE" restores a snapshot and commits. Verb
 *    comparison is case-insensitive because display-list regions carry
 *    lowercase "tap"/"long-press" and hosts echo them verbatim. "TEXT_EDIT",
 *    "TEXT_BLUR", and "TEXT_SUBMIT" also commit authoritative widget input
 *    state. A stale edit republishes authority for host resynchronization
 *    before its typed rejection propagates.
 *  - When the application exposes onStateInvalidation (async action
 *    settlement), the handoff commits a fresh scene out-of-band too —
 *    state that changes without a dispatch still reaches the host.
 *  - TNP-006: ONE commit per dispatch. Invalidations that fire INSIDE a
 *    host dispatch (Back's route reactivation, a pushState from a TAP
 *    action, a navigation's channel replay) coalesce into a
 *    dispatch-end flush instead of committing immediately — the
 *    standard two-screen Back press renders and commits ONE scene, and
 *    an explicit dispatch-path commit (TAP/BACK/TENUN_RESTORE/text
 *    input) satisfies the flush. Outside a dispatch, invalidations
 *    commit immediately (async settlement, direct runtime-API
 *    callers); hosts without a subscribed handoff keep the
 *    commit-after-dispatch behavior. Commits are never suppressed
 *    globally — only coalesced to the dispatch boundary.
 *  - Malformed payload JSON degrades to `{}` (hosts may send empty
 *    strings); every other contract violation propagates as
 *    ApplicationRuntimeError to the host — never swallowed here.
 *
 * An install COMMITS the initial scene, matching the legacy adapter:
 * the host sees the first frame without a separate kick.
 *
 * The application side is STRUCTURAL on purpose: ApplicationRuntime
 * satisfies it directly, and an application composition layer (e.g. the
 * gallery's wrapper that adds a back affordance to non-home scenes) can
 * satisfy it too — chrome stays application-side, the protocol stays
 * here.
 */

import type { SceneAcceptanceResult } from "./app-runtime";
import type { DisplayListScene, LayoutViewport, PlatformKind } from "./display-list";
import { TextInputError } from "./text-input";

/** Anything the handoff can drive: ApplicationRuntime, or a wrapper that
 *  composes one with application chrome and still honors the contract. */
export interface HandoffApplication {
  render(): { scene: DisplayListScene; sceneGen?: number };
  dispatch(action: string, payload?: unknown): void;
  /**
   * P1-01 generation ownership requires both methods. Wrappers delegate
   * them (including the result) to their runtime, or keep the wire scene
   * unversioned by omitting either method.
   */
  acceptScene?(sceneGen: number): SceneAcceptanceResult;
  rejectScene?(sceneGen: number, diagnostic?: string): SceneAcceptanceResult;
  /** Optional liveness check for recovery. Without it, propose fresh bytes. */
  acceptedSceneGen?(): number | undefined;
  exportState(): unknown;
  stateSchema(): number;
  route(): string;
  /**
   * Optional viewport adoption: when present, the host's "VIEWPORT"
   * dispatch re-lays the application out under the given logical bounds
   * (see dispatch below). ApplicationRuntime provides it; wrappers that
   * own their chrome delegate it after adjusting their own frame — or
   * omit it, in which case VIEWPORT falls through to dispatch() and
   * surfaces as UNKNOWN_ACTION (hosts treat that as "bundle does not
   * negotiate viewports" and keep scaling the committed scene instead).
   */
  setViewport?(viewport: LayoutViewport): void;
  /**
   * Optional environment adoption (TN-187): when present, the host's
   * "ENVIRONMENT" dispatch applies locale/textScale/platform through the
   * same channel as the individual setters (one commit per change).
   * ApplicationRuntime provides it; wrappers may delegate or omit it —
   * omitted, ENVIRONMENT falls through to dispatch() and surfaces as
   * UNKNOWN_ACTION, which hosts read as "bundle does not negotiate
   * environment" and stop delivering it (the VIEWPORT precedent).
   */
  setEnvironment?(environment: { locale?: string; textScale?: number; platform?: PlatformKind }): void;
  /**
   * Optional IME-inset adoption: when present, the host's "INSET" dispatch
   * reserves the given logical px from the next render's viewport height
   * (keyboard-aware reveal floor). Wrappers may delegate or omit it —
   * omitted, INSET falls through to dispatch() and surfaces as
   * UNKNOWN_ACTION; hosts read that as "bundle does not negotiate insets"
   * and stop delivering them (the VIEWPORT precedent).
   */
  setImeInset?(inset: number): void;
  /**
   * Optional Back adoption (plan B2): when present, the host's "BACK"
   * dispatch pops one origin route and answers { handled: boolean } —
   * false lets the host apply its platform default. Wrappers may delegate
   * or omit it; omitted, BACK falls through to dispatch() and surfaces as
   * UNKNOWN_ACTION (the host's "not handled" signal, every press).
   */
  goBack?(): boolean;
  /**
   * Optional out-of-band repaint signal: when application state can
   * change without a synchronous dispatch (async action settlement),
   * the host needs a fresh commit. ApplicationRuntime provides it;
   * wrappers may delegate or omit it (omitting keeps the
   * commit-after-dispatch-only behavior).
   */
  onStateInvalidation?(listener: () => void): () => void;
  /**
   * TN-169: called by the handoff after a dispatch ends (including
   * thrown paths) so a navigation's transition stamp covers exactly one
   * dispatch burst. ApplicationRuntime provides it; wrappers may
   * delegate or omit it.
   */
  endTransitionBurst?(): void;
}

export interface HostHandoff {
  /** Host→app dispatch; returns a small JSON string (route/snapshot). */
  dispatch(action: string, payloadJson: string): string;
  /** Last committed (proposed) scene JSON. */
  lastScene(): string | null;
  /**
   * P1-01: last scene JSON the host acknowledged ACCEPTED — distinct
   * from the last proposal, which may have been rejected. Null until
   * the first acceptance (headless installs auto-accept on commit).
   */
  lastAcceptedScene(): string | null;
  /** Unregisters the invalidation listener; safe to call repeatedly. */
  dispose(): void;
}

export interface HostHandoffOptions {
  app: HandoffApplication;
  /** Native commit sink; omitted in headless tests and dev drivers. */
  commit?: (sceneJson: string) => void;
}

/** Scene JSON identity without the transition stamp (burst continuation). */
function sceneContent(sceneJson: string): string {
  const { transition: _transition, sceneGen: _generation, ...rest } = JSON.parse(sceneJson) as DisplayListScene;
  return JSON.stringify(rest);
}

export function installHostHandoff(options: HostHandoffOptions): HostHandoff {
  const { app } = options;
  const versioned = typeof app.acceptScene === "function" && typeof app.rejectScene === "function";
  let last: string | null = null;
  // P1-01: proposed != accepted. `proposedByGen` lets an acceptance ack
  // promote exactly the bytes that generation carried; rejected bytes
  // never become the stale-recovery authority.
  let lastAccepted: string | null = null;
  const proposedByGen = new Map<number, string>();
  // TNP-006 coalescing state. inDispatch counts host dispatches in flight
  // (depth-safe though dispatch does not recurse today); stalePending marks
  // invalidations seen inside one that the dispatch-end flush still owes.
  let inDispatch = 0;
  let stalePending = false;

  const renderProposal = () => {
    const rendered = app.render();
    const sceneGen = versioned ? rendered.sceneGen : undefined;
    // Do not mutate the application's scene or leak a stamp from a wrapper
    // that returned a stamped scene but did not implement the ack contract.
    const { sceneGen: _stamp, ...scene } = rendered.scene;
    const json = JSON.stringify(sceneGen === undefined ? scene : { ...scene, sceneGen });
    return { json, sceneGen };
  };

  const applySceneResult = (sceneGen: number, status: "accepted" | "rejected", diagnostic?: string): boolean => {
    const proposed = proposedByGen.get(sceneGen);
    if (proposed === undefined) return false;
    const result = status === "accepted" ? app.acceptScene!(sceneGen) : app.rejectScene!(sceneGen, diagnostic);
    proposedByGen.delete(sceneGen);
    if (status === "accepted" && result.applied) {
      lastAccepted = proposed;
      for (const gen of proposedByGen.keys()) {
        if (gen < sceneGen) proposedByGen.delete(gen);
      }
    }
    // Rejecting a newer proposal says nothing about older pending proposals.
    return result.applied;
  };

  const publish = ({ json, sceneGen }: ReturnType<typeof renderProposal>): void => {
    if (sceneGen !== undefined) {
      proposedByGen.set(sceneGen, json);
      while (proposedByGen.size > 8) {
        proposedByGen.delete(proposedByGen.keys().next().value as number);
      }
      // The headless consumer takes the scene synchronously. Never expose
      // a new stamp if the runtime didn't promote its bindings.
      if (!options.commit && !applySceneResult(sceneGen, "accepted")) return;
    }
    last = json;
    stalePending = false;
    options.commit?.(json);
  };

  const commit = (): void => publish(renderProposal());

  const dispatch = (action: string, payloadJson: string): string => {
    let payload: unknown = {};
    try {
      payload = JSON.parse(payloadJson || "{}");
    } catch {
      payload = {};
    }
    const normalized = action.toUpperCase();
    // TN-169 burst semantics: while a navigation's transition stamp is
    // pending, EVERY commit of this dispatch carries it (invalidation
    // commit and dispatch-return commit alike), so hosts that only
    // observe the dispatch's final scene still see the transition. The
    // burst ends when this dispatch does — including the thrown paths,
    // whose recovery commits are byte-identical to the last good scene.
    inDispatch += 1;
    try {
      return dispatchInBurst(normalized, payload);
    } finally {
      // The burst ends first so a flush render cannot carry a stale stamp.
      app.endTransitionBurst?.();
      inDispatch -= 1;
      // TNP-006 flush: invalidations that fired inside this dispatch commit
      // exactly once here — unless a dispatch-path commit already painted a
      // fresher scene (commit() cleared the flag). Outside a dispatch,
      // invalidations commit immediately (see the subscription below), so
      // async settlements and direct runtime-API callers are unchanged.
      if (inDispatch === 0 && stalePending) {
        commit();
      }
    }
  };

  const dispatchInBurst = (normalized: string, payload: unknown): string => {
    if (normalized === "__TENUN_EXPORT") {
      return JSON.stringify(app.exportState());
    }
    if (normalized === "__TENUN_STATE_SCHEMA") {
      return JSON.stringify({ stateSchema: app.stateSchema() });
    }
    if (normalized === "__TENUN_SCENE_RESULT") {
      // P1-01 internal acceptance acknowledgment from the host. Never
      // commits a scene in response (that would recurse the ack loop);
      // malformed payloads fail closed instead of guessing a generation.
      const result = payload as { sceneGen?: unknown; status?: unknown; diagnostic?: unknown } | null;
      if (
        typeof result?.sceneGen !== "number" ||
        !Number.isSafeInteger(result.sceneGen) || result.sceneGen < 1 ||
        (result.status !== "accepted" && result.status !== "rejected")
      ) {
        throw new Error(
          `__TENUN_SCENE_RESULT requires {sceneGen: integer, status: "accepted"|"rejected"}, got ${JSON.stringify(payload ?? null)}`,
        );
      }
      const applied = applySceneResult(result.sceneGen, result.status,
        typeof result.diagnostic === "string" ? result.diagnostic : undefined);
      return JSON.stringify({ route: app.route(), sceneGen: result.sceneGen, status: result.status, applied });
    }
    if (normalized === "VIEWPORT") {
      // Host viewport negotiation (TN-158): a bundle that adopts host
      // bounds re-lays out under them; the resized scene commits through
      // the invalidation subscription (same channel setViewport uses
      // directly). A bundle WITHOUT setViewport falls through to
      // dispatch(), which raises UNKNOWN_ACTION — hosts read that (or a
      // NULL dispatch result across JNI) as "keep scaling the committed
      // scene" and stop delivering viewports. A malformed payload
      // degrades to {} above and fails visibly inside the runtime as
      // INVALID_VIEWPORT rather than being silently ignored.
      if (typeof app.setViewport === "function") {
        app.setViewport(payload as LayoutViewport);
      } else {
        app.dispatch(normalized, payload);
      }
      return JSON.stringify({ route: app.route() });
    }
    if (normalized === "ENVIRONMENT") {
      // TN-187: the host's environment negotiation (VIEWPORT precedent).
      // A bundle WITH setEnvironment applies the partial descriptor and
      // commits through the invalidation subscription; a bundle WITHOUT
      // it falls through to dispatch(), which raises UNKNOWN_ACTION —
      // hosts read that (or a NULL dispatch result across JNI) as "keep
      // the committed scene, stop delivering environment". A malformed
      // payload degrades to {} above; setEnvironment fails visibly with
      // the typed INVALID_THEME_TOKEN diagnostics.
      if (typeof app.setEnvironment === "function") {
        app.setEnvironment(payload as { locale?: string; textScale?: number; platform?: PlatformKind });
      } else {
        app.dispatch(normalized, payload);
      }
      return JSON.stringify({ route: app.route() });
    }
    if (normalized === "INSET") {
      // IME inset negotiation (VIEWPORT precedent): a bundle that adopts
      // host insets re-lays out with the keyboard reserved; one without
      // setImeInset answers UNKNOWN_ACTION (NULL across JNI) and the host
      // stops delivering. `ime` is logical px; a malformed payload fails
      // visibly inside the runtime rather than being silently ignored.
      const inset = typeof (payload as { ime?: unknown } | undefined)?.ime === "number"
        ? ((payload as { ime: number }).ime)
        : Number.NaN;
      const beforeCommit = last;
      if (typeof app.setImeInset === "function") {
        app.setImeInset(inset);
        if (last === beforeCommit) commit();
      } else {
        app.dispatch(normalized, payload);
        if (last === beforeCommit) commit();
      }
      return JSON.stringify({ route: app.route() });
    }
    if (normalized === "BACK") {
      // Plan B2: Back has ONE owner. A bundle WITH goBack answers
      // { handled } — false means the runtime had no origin to pop and the
      // HOST applies its platform default (one decision per press, so a
      // Back press can never commit a navigation twice). A bundle WITHOUT
      // goBack falls through to dispatch() and surfaces as UNKNOWN_ACTION
      // (NULL across JNI) — also "not handled, host decides". A HANDLED pop
      // commits here: wrappers without an invalidation subscription (a
      // legal HandoffApplication shape) would otherwise report success
      // while the last committed scene still paints the previous route.
      if (typeof app.goBack === "function") {
        const handled = app.goBack();
        if (handled) commit();
        return JSON.stringify({ handled, route: app.route() });
      }
      app.dispatch(normalized, payload);
      return JSON.stringify({ route: app.route() });
    }
    const textInput = normalized === "TEXT_EDIT" || normalized === "TEXT_BLUR" || normalized === "TEXT_SUBMIT";
    try {
      app.dispatch(normalized, payload);
    } catch (error) {
      // A delayed InputConnection/DOM callback may lose the revision race.
      // Re-publish authority so the host can replace its optimistic edit, then
      // retain the typed rejection instead of silently treating it as accepted.
      // The republish re-renders (controller state may have changed outside
      // dispatch), but when the fresh scene is content-identical to the last
      // commit the previous BYTES win — a fresh render would drop a burst
      // transition stamp that commit carried (TN-169) and break the
      // rejected-dispatch-preserves-the-scene invariant.
      if (textInput && error instanceof TextInputError &&
          (error.code === "STALE_TEXT_SESSION" || error.code === "STALE_TEXT_REVISION" || error.code === "INVALID_TEXT_CONTENT")) {
        const fresh = renderProposal();
        // Never replay an explicitly rejected generation. An unacknowledged
        // host can still use the legacy untagged text protocol and expects
        // byte-identical recovery when the outstanding proposal is unchanged.
        const authority = lastAccepted ?? last;
        const authorityGen = authority === null ? undefined : (JSON.parse(authority) as DisplayListScene).sceneGen;
        const canReplay = authorityGen === undefined || (authority === lastAccepted
          // Last accepted describes host history, not necessarily live input
          // bindings (viewport, inset, route and restore can retire them).
          ? app.acceptedSceneGen?.() === authorityGen
          : proposedByGen.has(authorityGen));
        if (authority !== null && canReplay && sceneContent(fresh.json) === sceneContent(authority)) {
          last = authority;
          stalePending = false;
          options.commit?.(authority);
        } else {
          publish(fresh);
        }
      }
      throw error;
    }
    if (normalized === "TAP" || normalized === "LONG-PRESS" || normalized === "TENUN_RESTORE" || textInput) commit();
    return JSON.stringify({ route: app.route() });
  };

  // Async repaint: a settled async action mutates state without a
  // synchronous dispatch to commit after — when the application exposes
  // the invalidation signal, subscribe and commit the fresh scene. (On
  // engines whose job queue the host never drains — the QuickJS bridge
  // today — settlement itself cannot occur, so this path is proven by
  // the browser and headless hosts.)
  // TNP-006: invalidations inside a host dispatch COALESCE into the
  // dispatch-end flush (one commit per dispatch — Back's route
  // reactivation, a pushState from a TAP action, a navigation's channel
  // replay used to commit immediately and then again on the dispatch
  // path); outside a dispatch the commit stays immediate.
  const unsubscribe = app.onStateInvalidation?.(() => {
    if (inDispatch > 0) {
      stalePending = true;
      return;
    }
    commit();
  });

  commit();

  return {
    dispatch,
    lastScene: () => last,
    lastAcceptedScene: () => lastAccepted,
    dispose() {
      unsubscribe?.();
    },
  };
}
