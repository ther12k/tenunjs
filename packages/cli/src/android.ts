/**
 * `tenun run android` — turn ONE authored screen module into an installed,
 * running debug app on a selected Android target.
 *
 * The developer contract is deliberately small and matches the documented
 * single-file screen API: the entry module default-exports a `defineScreen`
 * result and may export its theme. Nothing here asks the author to write
 * host globals, Gradle changes, or an ApplicationRuntime composition. The
 * CLI generates the host wrapper (the same public `installHostHandoff`
 * contract every existing host consumes), bundles it for the embedded
 * QuickJS engine, injects that bundle into an already-built debug host APK,
 * re-signs the APK with the local debug key, and installs + launches it on
 * the explicitly selected serial. After launch it reads the device log for
 * the host's boot marker, so "Status: ok" alone can never be reported as
 * "your app is running".
 *
 * Stages, in order — every check that does not need the built host APK
 * runs before the first slow or destructive step:
 *   1. arguments, platform, entry module
 *   2. (device run) tools, keystore, Gradle wrapper, output/host collision,
 *      device state
 *   3. bundle + smoke run
 *   4. (device run) host APK — built from --host-project or taken as given —
 *      identity checked; an installed package refuses the run without
 *      --replace
 *   5. inject → align → sign → verify inside a private staging directory;
 *      the output APK is published by one rename, so a failed run never
 *      leaves a broken or unsigned APK where the last good one was
 *   6. install, launch, and the boot marker of THIS launch
 *
 * Fail-closed boundaries:
 *  - The bundle is smoke-run in a script context before any device work:
 *    it must install `__tenun_dispatch_action` and commit a display-list
 *    scene, and the wrapper's entry-export check must pass.
 *  - The input host APK is read-only: neither the generated files nor the
 *    output APK may name it (checked by path and file identity). Its
 *    package/launcher identity is verified with aapt2 before use.
 *  - A missing `--serial` is a usage error; the device list is never
 *    consulted implicitly.
 *  - Package replacement is refused unless `--replace` is passed, so an
 *    unknown existing installation is never silently overwritten — and a
 *    failed package listing stops the run instead of skipping that check.
 *  - Native libraries stay 16 KB page-aligned (verified after zipalign); a
 *    zipalign too old to do that is refused instead of downgrading to 4 KB.
 *  - "Launched" is not "booted": the marker must come from the process this
 *    run started, from the packaged bundle, and with a committed scene (the
 *    engine's `{}` answer is not one).
 *
 * Build-only mode (`--bundle-only`) skips APK and device work entirely: it
 * is the path CI and reviewers use to prove the authoring-to-bundle half
 * without an emulator.
 *
 * Every external command goes through one `Runner`; tests script a fake to
 * exercise the device half without a device.
 */

import {
  accessSync,
  constants as fsConstants,
  existsSync,
  readdirSync,
  statSync,
} from "node:fs";
import { copyFile, lstat, mkdir, mkdtemp, readFile, readlink, realpath, rename, rm, stat, writeFile } from "node:fs/promises";
import { basename, delimiter, dirname, isAbsolute, join, parse, resolve, sep } from "node:path";
import { createHash } from "node:crypto";
import { spawn } from "node:child_process";
import { StringDecoder } from "node:string_decoder";
import vm from "node:vm";
import { EXIT_FAILURE, EXIT_OK, EXIT_USAGE } from "./exit-codes";

/** Packaged asset name the embedder boots last (its generic branch). */
export const HOST_ASSET_NAME = "tenun_app.js";

/**
 * The embedder's log line that proves a bundle committed a first scene. It
 * is pinned to the PACKAGED boot correlation: a stored or activated OTA
 * bundle would mean the device ran something other than the injected bundle.
 */
export const BOOT_MARKER = /booted bundle: packaged, scene (\d+) bytes/;

/** Length of the engine's `{}` answer when a process committed no scene. */
const NO_SCENE_BYTES = 2;

/** Where a Gradle build of the embedder leaves its debug host APK. */
const HOST_APK_RELATIVE = join("app", "build", "outputs", "apk", "debug", "app-debug.apk");

export type AndroidRunErrorCode =
  | "TJ_ERR_RUN_USAGE"
  | "TJ_ERR_RUN_PLATFORM"
  | "TJ_ERR_RUN_ENTRY"
  | "TJ_ERR_RUN_ENTRY_EXPORT"
  | "TJ_ERR_RUN_TOOL"
  | "TJ_ERR_RUN_HOST_APK"
  | "TJ_ERR_RUN_HOST_BUILD"
  | "TJ_ERR_RUN_HOST_APK_IDENTITY"
  | "TJ_ERR_RUN_OUTPUT_COLLISION"
  | "TJ_ERR_RUN_BUNDLE"
  | "TJ_ERR_RUN_SIGNER"
  | "TJ_ERR_RUN_ADB"
  | "TJ_ERR_RUN_DEVICE"
  | "TJ_ERR_RUN_INSTALLED_PACKAGE"
  | "TJ_ERR_RUN_BOOT";

export class AndroidRunError extends Error {
  constructor(readonly code: AndroidRunErrorCode, message: string) {
    super(`[${code}] ${message}`);
    this.name = "AndroidRunError";
  }
}

/** Executable paths a device run uses; tests point each at a stand-in. */
export interface RunTools {
  readonly adb: string;
  readonly aapt2: string;
  readonly zipalign: string;
  readonly apksigner: string;
  readonly zip: string;
  readonly unzip: string;
}

export interface AndroidRunOptions {
  /** Project root; the entry is resolved relative to it. */
  readonly projectRoot: string;
  /** Entry module relative to the project root (default "src/main.tsx"). */
  readonly entry: string;
  /** Prebuilt debug host APK; exactly one of this or `hostProject`. */
  readonly hostApk?: string;
  /** Embedders/android Gradle project whose debug host APK is built first. */
  readonly hostProject?: string;
  /** Where the injected APK is published (default <projectRoot>/dist/android/app-debug.apk). */
  readonly outApk?: string;
  /** Explicit ADB serial — never inferred from a global device list. */
  readonly serial?: string;
  /** ADB executable (default from ANDROID_HOME, then PATH). */
  readonly adb?: string;
  /** Debug keystore (default $HOME/.android/debug.keystore; alias androiddebugkey, password android). */
  readonly keystore?: string;
  /** Build and bundle only; never touch an APK or a device. */
  readonly bundleOnly?: boolean;
  /** Allow replacing an already installed host package. */
  readonly replace?: boolean;
  /** Report progress lines for humans. */
  readonly log?: (line: string) => void;
  /** Executes every external command; tests substitute a scripted fake. */
  readonly runner?: Runner;
  /** Tool paths, overriding the SDK/PATH resolution; tests only. */
  readonly tools?: Partial<RunTools>;
  /** How long to wait for the device boot marker (tests shorten it). */
  readonly markerPoll?: { readonly attempts: number; readonly intervalMs: number };
}

export interface AndroidRunResult {
  readonly bundlePath: string;
  readonly bundleSha256: string;
  readonly apkPath: string;
  readonly serial?: string;
  readonly installed: boolean;
  readonly launched: boolean;
  /** Scene size reported by the device boot marker (0 until launch). */
  readonly bootSceneBytes: number;
}

// ---------------------------------------------------------------------------
// External commands
// ---------------------------------------------------------------------------

export interface ProcessResult {
  /** Exit status; -1 when the process was killed before exiting normally. */
  readonly code: number;
  readonly stdout: string;
  readonly stderr: string;
  /** The runner killed the process at its deadline. */
  readonly timedOut: boolean;
}

export interface ProcessOptions {
  readonly cwd?: string;
  readonly timeoutMs?: number;
  readonly env?: Readonly<Record<string, string | undefined>>;
}

/** Executes one external command. The real one spawns; tests script it. */
export interface Runner {
  run(command: string, args: readonly string[], options?: ProcessOptions): Promise<ProcessResult>;
}

/** The real runner: spawns the command. Exported for tests that pass builds through. */
export const processRunner: Runner = {
  run(command, args, options = {}) {
    return new Promise((resolvePromise, reject) => {
      const child = spawn(command, args, {
        cwd: options.cwd,
        env: options.env,
        stdio: ["ignore", "pipe", "pipe"],
      });
      // Decode across chunk boundaries: a multi-byte character split between
      // two reads would otherwise be garbled.
      const out = new StringDecoder("utf8");
      const err = new StringDecoder("utf8");
      let stdout = "";
      let stderr = "";
      let timedOut = false;
      const timer = options.timeoutMs
        ? setTimeout(() => {
            timedOut = true;
            child.kill("SIGKILL");
          }, options.timeoutMs)
        : undefined;
      child.stdout.on("data", (chunk) => (stdout += out.write(chunk)));
      child.stderr.on("data", (chunk) => (stderr += err.write(chunk)));
      child.on("error", (error) => {
        if (timer) clearTimeout(timer);
        reject(error);
      });
      child.on("close", (code) => {
        if (timer) clearTimeout(timer);
        resolvePromise({
          code: code ?? -1,
          stdout: stdout + out.end(),
          stderr: stderr + err.end(),
          timedOut,
        });
      });
    });
  },
};

interface Failure {
  readonly code: AndroidRunErrorCode;
  /** What the step was, for the message ("install failed", …). */
  readonly what: string;
}

/**
 * Runs one command and turns the two ways a process can fail WITHOUT an
 * exit status into CLI errors: it could not start (missing tool, no
 * permission) or it hit its deadline.
 */
async function exec(
  run: Runner,
  command: string,
  args: readonly string[],
  options: ProcessOptions | undefined,
  failure: Failure
): Promise<ProcessResult> {
  let result: ProcessResult;
  try {
    result = await run.run(command, args, options);
  } catch (error) {
    const detail = error instanceof Error ? error.message : String(error);
    const code = /ENOENT|EACCES|EPERM/.test(detail) ? "TJ_ERR_RUN_TOOL" : failure.code;
    throw new AndroidRunError(code, `${failure.what}: ${command} could not start\n${detail}`);
  }
  if (result.timedOut) {
    throw new AndroidRunError(
      failure.code,
      `${failure.what}: ${command} timed out after ${options?.timeoutMs} ms`
    );
  }
  return result;
}

function tail(text: string, lines: number): string {
  const all = text.trim().split("\n");
  return all.slice(-lines).join("\n");
}

// ---------------------------------------------------------------------------
// SDK tools
// ---------------------------------------------------------------------------

function sdkRoot(): string | undefined {
  return process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT ?? undefined;
}

/** Resolve the installed SDK's adb; never a workspace-relative executable. */
export function resolveAdb(explicit?: string): string {
  if (explicit) return explicit;
  const sdk = sdkRoot();
  const candidate = sdk ? join(sdk, "platform-tools", "adb") : undefined;
  return candidate && existsSync(candidate) ? candidate : "adb";
}

function newestBuildTool(name: string): string | undefined {
  const sdk = sdkRoot();
  if (!sdk) return undefined;
  const root = join(sdk, "build-tools");
  if (!existsSync(root)) return undefined;
  const versions = readdirSync(root)
    .sort((a, b) => a.localeCompare(b, undefined, { numeric: true }))
    .reverse();
  for (const version of versions) {
    const candidate = join(root, version, name);
    if (existsSync(candidate)) return candidate;
  }
  return undefined;
}

export function resolveApksigner(explicit?: string): string {
  return explicit ?? newestBuildTool("apksigner") ?? "apksigner";
}

function resolveAapt2(): string {
  return newestBuildTool("aapt2") ?? "aapt2";
}

function resolveZipalign(): string {
  return newestBuildTool("zipalign") ?? "zipalign";
}

/** An executable file for `tool`: the path itself, or the name found on PATH. */
function toolLocation(tool: string): string | undefined {
  const isExecutable = (path: string): boolean => {
    try {
      accessSync(path, fsConstants.X_OK);
      return statSync(path).isFile();
    } catch {
      return false;
    }
  };
  if (tool.includes("/")) return isExecutable(tool) ? tool : undefined;
  for (const dir of (process.env.PATH ?? "").split(delimiter)) {
    if (dir && isExecutable(join(dir, tool))) return join(dir, tool);
  }
  return undefined;
}

/** Fail before any slow step when a required tool is not installed. */
function requireTools(tools: Readonly<RunTools>): void {
  for (const [name, tool] of Object.entries(tools)) {
    if (!toolLocation(tool)) {
      throw new AndroidRunError(
        "TJ_ERR_RUN_TOOL",
        `required tool not found: ${name} (${tool}). A device run needs the Android SDK ` +
          `(ANDROID_HOME: platform-tools and build-tools) and the zip and unzip commands.`
      );
    }
  }
}

/** Package id and launcher component of an APK, from aapt2. */
export async function readApkIdentity(
  run: Runner,
  aapt2: string,
  apkPath: string
): Promise<{ packageId: string; launchableActivity: string }> {
  const result = await exec(
    run,
    aapt2,
    ["dump", "badging", apkPath],
    { timeoutMs: 60_000 },
    { code: "TJ_ERR_RUN_HOST_APK", what: "reading the host APK failed" }
  );
  if (result.code !== 0) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_HOST_APK",
      `aapt2 cannot read ${apkPath}: ${(result.stderr || result.stdout).trim()}`
    );
  }
  const pkg = /^package: name='([^']+)'/m.exec(result.stdout);
  const activity = /^launchable-activity: name='([^']+)'/m.exec(result.stdout);
  if (!pkg || !activity) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_HOST_APK_IDENTITY",
      `${apkPath} has no package id or launchable activity`
    );
  }
  return { packageId: pkg[1]!, launchableActivity: activity[1]! };
}

/** Asset names packaged in the APK (for the injection assertion). */
export async function apkAssetNames(run: Runner, unzip: string, apkPath: string): Promise<string[]> {
  const result = await exec(
    run,
    unzip,
    ["-Z1", apkPath],
    { timeoutMs: 60_000 },
    { code: "TJ_ERR_RUN_HOST_APK", what: `cannot list ${apkPath}` }
  );
  if (result.code !== 0) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_HOST_APK",
      `cannot list ${apkPath}: ${result.stderr.trim()}`
    );
  }
  return result.stdout
    .split("\n")
    .map((line) => line.trim())
    .filter((name) => name.startsWith("assets/"));
}

/**
 * Re-align the rewritten APK (after the last byte-level edit, before
 * signing). `-P 16` keeps the native libraries loadable on 16 KB-page
 * devices. A zipalign without that option is refused: the legacy flags
 * can only 4 KB-align, which would turn a 16 KB-ready host into an APK
 * that does not load on such devices.
 */
async function alignApk(run: Runner, zipalign: string, apkPath: string): Promise<void> {
  const failure: Failure = { code: "TJ_ERR_RUN_SIGNER", what: "zipalign failed" };
  // `-P` support is learned from a dry check: an unsupported option answers
  // with the usage text; a misaligned APK answers without it.
  const probe = await exec(run, zipalign, ["-c", "-P", "16", "4", apkPath], { timeoutMs: 120_000 }, failure);
  if (probe.code !== 0 && /invalid option|unknown flag|Usage:/i.test(probe.stdout + probe.stderr)) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_TOOL",
      `${zipalign} cannot 16 KB-align native libraries (no \`-P\` option); update the Android build-tools — ` +
        "refusing to publish an APK that may not load on a 16 KB-page device"
    );
  }

  const aligned = join(dirname(apkPath), "aligned.apk");
  const align = await exec(run, zipalign, ["-f", "-P", "16", "4", apkPath, aligned], { timeoutMs: 120_000 }, failure);
  if (align.code !== 0) {
    throw new AndroidRunError("TJ_ERR_RUN_SIGNER", `zipalign failed: ${tail(align.stderr || align.stdout, 20)}`);
  }
  await rename(aligned, apkPath);

  const check = await exec(run, zipalign, ["-c", "-P", "16", "4", apkPath], { timeoutMs: 120_000 }, failure);
  if (check.code !== 0) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_SIGNER",
      "zipalign left native libraries below 16 KB page alignment; refusing to publish an APK that may not load on a 16 KB-page device"
    );
  }
}

/**
 * Inject, align, sign, and verify inside a private staging directory next to
 * the output, then publish with one rename. Nothing touches `outApk` before
 * the signature verifies, so a failed run leaves the previous output as it
 * was — and two runs on one project never share a scratch file.
 *
 * Exported as the APK-assembly seam: the tests script it through a fake
 * runner, and a probe can drive it with the real Android tools. A zipalign
 * that cannot 16 KB-align is refused before anything is signed.
 */
export async function publishInjectedApk(params: {
  readonly run: Runner;
  readonly tools: Readonly<RunTools>;
  readonly hostApk: string;
  readonly bundlePath: string;
  readonly outApk: string;
  readonly keystore: string;
}): Promise<void> {
  const { run, tools, hostApk, bundlePath, outApk, keystore } = params;
  const { zip, unzip, zipalign, apksigner } = tools;
  await mkdir(dirname(outApk), { recursive: true });
  const staging = await mkdtemp(join(dirname(outApk), ".tenun-run-"));
  try {
    const workApk = join(staging, "app-debug.apk");
    await copyFile(hostApk, workApk);

    // This host prefers polytron_app.js and gallery_app.js over
    // tenun_app.js, so any other packaged app asset would win the boot.
    const existing = await apkAssetNames(run, unzip, workApk);
    if (existing.length > 0) {
      const remove = await exec(
        run,
        zip,
        ["-qd", workApk, "assets/*"],
        { timeoutMs: 60_000 },
        { code: "TJ_ERR_RUN_HOST_APK", what: "cannot remove the host's app assets" }
      );
      if (remove.code !== 0) {
        throw new AndroidRunError(
          "TJ_ERR_RUN_HOST_APK",
          `cannot remove old assets from ${hostApk}: ${remove.stderr.trim()}`
        );
      }
    }
    await mkdir(join(staging, "assets"), { recursive: true });
    await copyFile(bundlePath, join(staging, "assets", HOST_ASSET_NAME));
    // Add exactly the one file: `zip -r assets` also stores a bare
    // `assets/` directory entry, which would fail the identity check.
    const inject = await exec(
      run,
      zip,
      ["-q", workApk, `assets/${HOST_ASSET_NAME}`],
      { cwd: staging, timeoutMs: 60_000 },
      { code: "TJ_ERR_RUN_HOST_APK", what: "cannot inject the bundle" }
    );
    if (inject.code !== 0) {
      throw new AndroidRunError("TJ_ERR_RUN_HOST_APK", `cannot inject bundle: ${inject.stderr.trim()}`);
    }
    const assets = await apkAssetNames(run, unzip, workApk);
    const expected = `assets/${HOST_ASSET_NAME}`;
    if (assets.length !== 1 || assets[0] !== expected) {
      throw new AndroidRunError(
        "TJ_ERR_RUN_HOST_APK_IDENTITY",
        `injected APK must contain exactly ${expected}; found ${assets.join(", ") || "none"}`
      );
    }

    await alignApk(run, zipalign, workApk);

    const sign = await exec(
      run,
      apksigner,
      [
        "sign",
        "--ks",
        keystore,
        "--ks-pass",
        "pass:android",
        "--ks-key-alias",
        "androiddebugkey",
        workApk,
      ],
      { timeoutMs: 120_000 },
      { code: "TJ_ERR_RUN_SIGNER", what: "signing the APK failed" }
    );
    if (sign.code !== 0) {
      throw new AndroidRunError(
        "TJ_ERR_RUN_SIGNER",
        `apksigner sign failed: ${(sign.stderr || sign.stdout).trim()}`
      );
    }
    const verify = await exec(
      run,
      apksigner,
      ["verify", workApk],
      { timeoutMs: 60_000 },
      { code: "TJ_ERR_RUN_SIGNER", what: "verifying the signature failed" }
    );
    if (verify.code !== 0) {
      throw new AndroidRunError(
        "TJ_ERR_RUN_SIGNER",
        `apksigner verify failed: ${(verify.stderr || verify.stdout).trim()}`
      );
    }
    // Paths may have changed while external tools were running. Recheck at publication.
    await assertDestinationIsNotHost(outApk, hostApk);
    // The only write to the output path: atomic within one directory.
    await rename(workApk, outApk);
  } finally {
    await rm(staging, { recursive: true, force: true });
  }
}

async function apkPathProbe<T>(path: string, probe: () => Promise<T>): Promise<T | undefined> {
  try {
    return await probe();
  } catch (error) {
    // A missing path can be normal; an uninspectable path is not safe to publish to.
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return undefined;
    throw apkIdentityError(path, (error as Error).message);
  }
}

function apkIdentityError(path: string, reason: string): AndroidRunError {
  return new AndroidRunError("TJ_ERR_RUN_OUTPUT_COLLISION", `cannot verify APK file identity for ${path}: ${reason}`);
}

/** Follow symlinks component by component, even when their targets are missing. */
async function resolveApkPath(path: string): Promise<string> {
  const split = (value: string) => value.split(sep === "\\" ? /[\\/]+/ : /\/+/).filter(Boolean);
  let current = parse(path).root;
  let pending = split(path.slice(current.length));
  let followed = 0;
  while (pending.length) {
    const part = pending.shift()!;
    if (part === ".") continue;
    if (part === "..") {
      current = dirname(current);
      continue;
    }
    const next = join(current, part);
    const info = await apkPathProbe(next, () => lstat(next));
    if (!info?.isSymbolicLink()) {
      current = next;
      continue;
    }
    if (++followed > 40) throw apkIdentityError(path, "too many symbolic links");
    const target = await apkPathProbe(next, () => readlink(next));
    if (target === undefined) throw apkIdentityError(path, `symlink disappeared: ${next}`);
    const root = isAbsolute(target) ? parse(target).root : "";
    if (root) current = root;
    // Interpret target components before '..'; a preceding symlink can change its meaning.
    pending = [...split(target.slice(root.length)), ...pending];
  }
  return current;
}

/** The host APK is read-only, including aliases to its not-yet-built path. */
async function assertDestinationIsNotHost(
  destination: string,
  hostApk: string,
  { allowMissingHost = false } = {}
): Promise<void> {
  if (destination !== hostApk) {
    const [out, host] = await Promise.all([
      apkPathProbe(destination, () => stat(destination, { bigint: true })),
      apkPathProbe(hostApk, () => stat(hostApk, { bigint: true })),
    ]);
    if (out && host) {
      if (out.dev !== host.dev || out.ino !== host.ino) return;
    } else {
      const [outPath, hostPath] = await Promise.all([resolveApkPath(destination), resolveApkPath(hostApk)]);
      // When neither stat can prove identity, compare the resolved names.
      if (outPath !== hostPath) {
        if (!host && !allowMissingHost) {
          throw new AndroidRunError("TJ_ERR_RUN_HOST_APK", `host APK not found: ${hostApk}`);
        }
        return;
      }
    }
  }
  throw new AndroidRunError(
    "TJ_ERR_RUN_OUTPUT_COLLISION",
    `destination ${destination} is the input host APK; the host artifact is read-only`
  );
}

// ---------------------------------------------------------------------------
// Bundle
// ---------------------------------------------------------------------------

/** The exact host-wrapper source written for the entry (also the test seam). */
export function hostWrapperSource(entrySpecifier: string): string {
  return `// Generated by tenun run android — do not edit.
// The authored module supplies ONE screen and its theme. This wrapper is
// the only host composition: the supported public runtime + handoff.
import * as entry from ${JSON.stringify(entrySpecifier)};
import { ApplicationRuntime, installHostHandoff } from "@tenunjs/widgets";

const screen = (entry as Record<string, unknown>).default;
const theme = (entry as Record<string, unknown>).theme ?? {};

if (!screen || typeof screen !== "object" || typeof (screen as { view?: unknown }).view !== "function") {
  throw new TypeError("TENUN_RUN_ENTRY_EXPORT: the entry module must default-export defineScreen({...})");
}

const app = new ApplicationRuntime({
  screens: { main: screen as never },
  initial: "main",
  theme: theme as never,
});

const host = globalThis as Record<string, unknown>;
const handoff = installHostHandoff({
  app,
  commit: (json: string) => {
    const sink = host["tenun_commit"];
    if (typeof sink === "function") (sink as (value: string) => void)(json);
    else host["__tenun_last_scene"] = json;
  },
});
host["__tenun_dispatch_action"] = handoff.dispatch;
`;
}

function sha256(bytes: Uint8Array): string {
  return createHash("sha256").update(bytes).digest("hex");
}

/**
 * Runs the built bundle the way the host loads it — plain script evaluation
 * with a `tenun_commit` sink, under the contract the host requires: install
 * `__tenun_dispatch_action`, commit one display-list scene. It proves the
 * author's entry boots and lowers through the public API; it is not the
 * device engine, and the host's own evaluation budgets still apply there.
 * Returns the committed scene size.
 */
export function smokeRunBundle(code: string, timeoutMs = 10_000): number {
  // A FRESH context, like the real host: the bundle's top-level
  // declarations must not collide with anything already loaded here.
  const host: Record<string, unknown> = {};
  const context = vm.createContext(host);
  let last = "";
  host.tenun_commit = (json: string) => {
    last = json;
  };
  try {
    vm.runInContext(code, context, { filename: HOST_ASSET_NAME, timeout: timeoutMs });
    if (typeof host.__tenun_dispatch_action !== "function") {
      throw new AndroidRunError(
        "TJ_ERR_RUN_BUNDLE",
        "bundle did not install __tenun_dispatch_action (the host entry point)"
      );
    }
    if (!last) {
      throw new AndroidRunError("TJ_ERR_RUN_BUNDLE", "bundle did not commit an initial scene");
    }
    let scene: { tenun?: unknown };
    try {
      scene = JSON.parse(last) as { tenun?: unknown };
    } catch {
      throw new AndroidRunError("TJ_ERR_RUN_BUNDLE", "bundle committed a non-JSON scene");
    }
    if (scene.tenun !== "display-list") {
      throw new AndroidRunError(
        "TJ_ERR_RUN_BUNDLE",
        `bundle committed an unexpected scene contract (tenun=${String(scene.tenun)})`
      );
    }
    return last.length;
  } catch (error) {
    if (error instanceof AndroidRunError) throw error;
    const message = error instanceof Error ? error.message : String(error);
    const code = /TENUN_RUN_ENTRY_EXPORT/.test(message) ? "TJ_ERR_RUN_ENTRY_EXPORT" : "TJ_ERR_RUN_BUNDLE";
    throw new AndroidRunError(code, `bundle smoke run failed: ${message}`);
  }
}

/** Build the debug host APK from the embedder Gradle project and return it. */
export async function buildHostApk(
  hostProject: string,
  log: (line: string) => void,
  run: Runner = processRunner
): Promise<string> {
  const project = resolve(hostProject);
  const wrapper = join(project, "gradlew");
  const located = toolLocation(wrapper);
  if (!located) {
    const remedy = existsSync(wrapper)
      ? "it is not executable (run: chmod +x gradlew)"
      : "Gradle wrapper not found";
    throw new AndroidRunError("TJ_ERR_RUN_HOST_BUILD", `${remedy}: ${wrapper}`);
  }
  if (!sdkRoot()) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_HOST_BUILD",
      "ANDROID_HOME (or ANDROID_SDK_ROOT) must be set to build the host APK"
    );
  }
  log(`host:   building ${project} (:app:assembleDebug; a cold build can take minutes)`);
  const build = await exec(
    run,
    located,
    [":app:assembleDebug", "--console=plain"],
    { cwd: project, timeoutMs: 1_800_000 },
    { code: "TJ_ERR_RUN_HOST_BUILD", what: "the host APK build could not run" }
  );
  if (build.code !== 0) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_HOST_BUILD",
      `host APK build failed:\n${tail(`${build.stdout}\n${build.stderr}`, 40)}`
    );
  }
  const apk = join(project, HOST_APK_RELATIVE);
  if (!existsSync(apk)) {
    throw new AndroidRunError("TJ_ERR_RUN_HOST_BUILD", `build finished but ${apk} is missing`);
  }
  return apk;
}

// ---------------------------------------------------------------------------
// Arguments
// ---------------------------------------------------------------------------

/**
 * One `run android` flag. A flag with an `argument` consumes the next argv
 * element; without one it is a switch.
 */
interface RunFlag {
  readonly help: string;
  readonly argument?: string;
}

/**
 * Every `run android` flag. The parser validates against this table and
 * switches exhaustively over its keys, and the help text is rendered from
 * it — a flag cannot be accepted but undocumented, or the reverse.
 */
export const RUN_FLAGS = {
  "--entry": { argument: "module", help: "entry module, relative to the project (default src/main.tsx)" },
  "--project": { argument: "dir", help: "project root (default: current directory)" },
  "--host-apk": { argument: "apk", help: "prebuilt debug host APK to inject the bundle into" },
  "--host-project": { argument: "dir", help: "embedder Gradle project; its debug host APK is built first" },
  "--out-apk": { argument: "path", help: "where the injected APK is published (default <project>/dist/android/app-debug.apk)" },
  "--serial": { argument: "serial", help: "ADB serial — required for a device run, never inferred" },
  "--adb": { argument: "path", help: "adb executable (default: ANDROID_HOME, then PATH)" },
  "--keystore": { argument: "path", help: "debug keystore (default ~/.android/debug.keystore; alias androiddebugkey, password android)" },
  "--bundle-only": { help: "build and smoke-run the bundle only; touch no APK or device" },
  "--replace": { help: "allow replacing an already installed host package" },
} as const satisfies Record<string, RunFlag>;

const usageLabel = (flag: string, spec: RunFlag): string =>
  spec.argument === undefined ? flag : `${flag} <${spec.argument}>`;

const flagColumn = Math.max(...Object.entries<RunFlag>(RUN_FLAGS).map(([flag, spec]) => usageLabel(flag, spec).length)) + 3;

/** `tenun run android --help`; rendered from RUN_FLAGS. */
export const RUN_USAGE = [
  "Usage: tenun run android [options]",
  "",
  "Bundle ONE authored screen (the default export of defineScreen), inject it",
  "into the debug host APK, then install and launch it on the selected target.",
  "",
  ...Object.entries<RunFlag>(RUN_FLAGS).map(
    ([flag, spec]) => `  ${usageLabel(flag, spec).padEnd(flagColumn)}${spec.help}`
  ),
  "",
  "A device run needs --serial plus exactly one of --host-apk or --host-project.",
  "The project must have @tenunjs/widgets installed (the generated host",
  "wrapper imports it). A device run also needs ANDROID_HOME (platform-tools",
  "and build-tools), zip, unzip, and a debug keystore.",
].join("\n");

export interface ParsedRunArgs {
  readonly entry: string;
  readonly projectRoot: string;
  readonly hostApk?: string;
  readonly hostProject?: string;
  readonly outApk?: string;
  readonly serial?: string;
  readonly adb?: string;
  readonly keystore?: string;
  readonly bundleOnly: boolean;
  readonly replace: boolean;
}

/** Parse `run android` flags; unknown or incomplete input is a usage error. */
export function parseRunArgs(args: readonly string[], cwd: string = process.cwd()): ParsedRunArgs {
  if (args[0] !== "android") {
    throw new AndroidRunError(
      "TJ_ERR_RUN_USAGE",
      args[0] === undefined
        ? "tenun run requires a platform: tenun run android (see: tenun run android --help)"
        : `unsupported run platform "${args[0]}" (only "android" exists today; see: tenun run android --help)`
    );
  }
  let entry = "src/main.tsx";
  let projectRoot = cwd;
  let hostApk: string | undefined;
  let hostProject: string | undefined;
  let outApk: string | undefined;
  let serial: string | undefined;
  let adb: string | undefined;
  let keystore: string | undefined;
  let bundleOnly = false;
  let replace = false;

  const value = (flag: string, index: number): string => {
    const raw = args[index + 1];
    if (raw === undefined || raw.length === 0 || raw.startsWith("--")) {
      throw new AndroidRunError("TJ_ERR_RUN_USAGE", `${flag} requires a value`);
    }
    return raw;
  };

  for (let index = 1; index < args.length; index++) {
    const arg = args[index]!;
    if (!Object.hasOwn(RUN_FLAGS, arg)) {
      throw new AndroidRunError("TJ_ERR_RUN_USAGE", `unknown run option "${arg}"`);
    }
    // Exhaustive over RUN_FLAGS: a table entry without a case below, or a
    // case without a table entry, is a compile error, not a silent flag.
    const flag = arg as keyof typeof RUN_FLAGS;
    switch (flag) {
      case "--entry": entry = value(flag, index); index++; break;
      case "--project": projectRoot = value(flag, index); index++; break;
      case "--host-apk": hostApk = value(flag, index); index++; break;
      case "--host-project": hostProject = value(flag, index); index++; break;
      case "--out-apk": outApk = value(flag, index); index++; break;
      case "--serial": serial = value(flag, index); index++; break;
      case "--adb": adb = value(flag, index); index++; break;
      case "--keystore": keystore = value(flag, index); index++; break;
      case "--bundle-only": bundleOnly = true; break;
      case "--replace": replace = true; break;
      default: {
        const unhandled: never = flag;
        throw new Error(`unhandled run flag ${String(unhandled)}`);
      }
    }
  }
  if (hostApk && hostProject) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_USAGE",
      "pass exactly one of --host-apk or --host-project (they would race for the same output)"
    );
  }
  return { entry, projectRoot, hostApk, hostProject, outApk, serial, adb, keystore, bundleOnly, replace };
}

// ---------------------------------------------------------------------------
// The run
// ---------------------------------------------------------------------------

const INSTALL_FAILURES: readonly (readonly [pattern: RegExp, hint: string])[] = [
  [
    /INSTALL_FAILED_UPDATE_INCOMPATIBLE/,
    "The installed package was signed by a different key. Uninstall it explicitly (the CLI never does) and re-run.",
  ],
  [
    /INSTALL_FAILED_VERSION_DOWNGRADE/,
    "The installed package is newer than this host APK. Uninstall it explicitly (the CLI never does), or build a newer host.",
  ],
  [
    /INSTALL_FAILED_INSUFFICIENT_STORAGE/,
    "The device is out of space for the install.",
  ],
];

const DEFAULT_MARKER_POLL = { attempts: 10, intervalMs: 500 } as const;

function sleep(ms: number): Promise<void> {
  return new Promise((done) => setTimeout(done, ms));
}

/**
 * Bundle the entry and smoke-run it. The JSX mode is pinned: Bun picks the
 * development JSX runtime unless NODE_ENV=production, so the ambient shell
 * must not decide which bytes reach the device or which sha256 is reported.
 */
async function bundleEntry(params: {
  readonly run: Runner;
  readonly projectRoot: string;
  readonly entryPath: string;
  readonly wrapper: string;
  readonly bundlePath: string;
  readonly hostPath?: string;
  readonly allowMissingHost: boolean;
  readonly log: (line: string) => void;
}): Promise<{ bundleSha256: string; sceneBytes: number }> {
  const { run, projectRoot, entryPath, wrapper, bundlePath, hostPath, allowMissingHost, log } = params;
  const checkDestinations = async (destinationDir: string) => {
    if (!hostPath) return;
    await assertDestinationIsNotHost(join(destinationDir, basename(wrapper)), hostPath, { allowMissingHost });
    await assertDestinationIsNotHost(join(destinationDir, basename(bundlePath)), hostPath, { allowMissingHost });
  };
  await checkDestinations(dirname(bundlePath));
  // Stage both writes privately on the destination filesystem. Rename
  // replaces a leaf symlink without following it.
  await mkdir(dirname(bundlePath), { recursive: true });
  const outDir = await realpath(dirname(bundlePath));
  const staging = await mkdtemp(join(outDir, ".tenun-bundle-"));
  const stagedWrapper = join(staging, basename(wrapper));
  const stagedBundle = join(staging, basename(bundlePath));
  try {
    await writeFile(stagedWrapper, hostWrapperSource(entryPath.replace(/\\/g, "/")), { flag: "wx" });
    const build = await exec(
      run,
      process.execPath,
      [
        "build",
        stagedWrapper,
        "--target",
        "browser",
        "--format",
        "esm",
        // Explicit JSX transform: an external project needs no tsconfig jsxImportSource.
        "--jsx-runtime",
        "automatic",
        "--jsx-import-source",
        "@tenunjs/jsx-runtime",
        "--outfile",
        stagedBundle,
      ],
      { cwd: projectRoot, timeoutMs: 120_000, env: { ...process.env, NODE_ENV: "production" } },
      { code: "TJ_ERR_RUN_BUNDLE", what: "the bundle build could not run" }
    );
    if (build.code !== 0) {
      throw new AndroidRunError("TJ_ERR_RUN_BUNDLE", `bundle build failed:\n${(build.stderr || build.stdout).trim()}`);
    }
    const built = await readFile(stagedBundle, "utf8");
    // Remove the random directory from Bun's wrapper source label for reproducible bytes.
    let code = built.replace(/^\/\/ .+$/gm, (line) =>
      line.endsWith(`/${basename(staging)}/${basename(wrapper)}`)
        ? line.replace(`/${basename(staging)}/`, "/")
        : line
    );
    if (/^\s*(import|export)\s/m.test(code)) {
      // Defensive: JS_Eval(GLOBAL) rejects module syntax outright.
      code = `(function(){\n${code}\n})();`;
    }
    const sceneBytes = smokeRunBundle(code);
    const bundleBytes = Buffer.from(code);
    const readyBundle = code === built ? stagedBundle : join(staging, "bundle.ready");
    if (readyBundle !== stagedBundle) await writeFile(readyBundle, bundleBytes, { flag: "wx" });
    // A host or alias may have appeared during the build.
    if (await realpath(dirname(bundlePath)) !== outDir) {
      throw apkIdentityError(bundlePath, "output directory changed during the bundle build");
    }
    await checkDestinations(outDir);
    await rename(stagedWrapper, join(outDir, basename(wrapper)));
    const finalBundle = join(outDir, basename(bundlePath));
    if (hostPath) await assertDestinationIsNotHost(finalBundle, hostPath, { allowMissingHost });
    await rename(readyBundle, finalBundle);
    const bundleSha256 = sha256(bundleBytes);
    log(`entry:  ${entryPath}`);
    log(`bundle: ${bundlePath} (${bundleBytes.length} bytes, sha256:${bundleSha256}, scene ${sceneBytes} bytes, jsx: production)`);
    return { bundleSha256, sceneBytes };
  } finally {
    await rm(staging, { recursive: true, force: true });
  }
}

/**
 * Runs the whole authoring-to-device journey. Every step reports through
 * `log` so the command's transcript is usable as evidence.
 */
export async function runAndroid(options: AndroidRunOptions): Promise<AndroidRunResult> {
  const log = options.log ?? ((line: string) => console.log(line));
  const run = options.runner ?? processRunner;
  const projectRoot = resolve(options.projectRoot);
  const entryPath = resolve(projectRoot, options.entry);
  if (!existsSync(entryPath)) {
    throw new AndroidRunError("TJ_ERR_RUN_ENTRY", `entry module not found: ${entryPath}`);
  }
  const bundleOnly = options.bundleOnly === true;
  const hostApkOption = options.hostApk ? resolve(options.hostApk) : undefined;
  const hostProject = options.hostProject ? resolve(options.hostProject) : undefined;
  const serial = options.serial?.trim();

  // ---- 1. arguments and platform: nothing has run yet ----------------------
  if (!bundleOnly) {
    if (process.platform === "win32") {
      throw new AndroidRunError(
        "TJ_ERR_RUN_PLATFORM",
        "device runs support macOS and Linux today; use --bundle-only on Windows"
      );
    }
    if (!hostApkOption && !hostProject) {
      throw new AndroidRunError(
        "TJ_ERR_RUN_USAGE",
        "one of --host-apk <debug apk> or --host-project <embedders/android> is required unless --bundle-only is used"
      );
    }
    if (hostApkOption && hostProject) {
      throw new AndroidRunError("TJ_ERR_RUN_USAGE", "pass exactly one of --host-apk or --host-project");
    }
    if (!serial) {
      throw new AndroidRunError(
        "TJ_ERR_RUN_USAGE",
        "--serial <adb serial> is required (no implicit device selection)"
      );
    }
  }

  const outDir = join(projectRoot, "dist", "android");
  const bundlePath = join(outDir, HOST_ASSET_NAME);
  const outApk = resolve(options.outApk ?? join(outDir, "app-debug.apk"));
  const hostPath = hostApkOption ?? (hostProject ? join(hostProject, HOST_APK_RELATIVE) : undefined);

  // ---- 2. preflight: everything that can fail, before anything is slow ----
  const tools: RunTools = {
    adb: resolveAdb(options.adb),
    aapt2: resolveAapt2(),
    zipalign: resolveZipalign(),
    apksigner: resolveApksigner(),
    zip: "zip",
    unzip: "unzip",
    ...options.tools,
  };
  let keystore = "";
  if (!bundleOnly) {
    requireTools(tools);
    keystore = resolve(
      options.keystore ??
        join(process.env.HOME ?? process.env.USERPROFILE ?? "", ".android", "debug.keystore")
    );
    if (!existsSync(keystore)) {
      throw new AndroidRunError("TJ_ERR_RUN_SIGNER", `debug keystore not found: ${keystore} (pass --keystore)`);
    }
    // The host APK is read-only; refuse before it could be built or copied.
    await assertDestinationIsNotHost(outApk, hostPath!, { allowMissingHost: hostProject !== undefined });
    if (hostProject && !toolLocation(join(hostProject, "gradlew"))) {
      const wrapper = join(hostProject, "gradlew");
      const remedy = existsSync(wrapper) ? "it is not executable (run: chmod +x gradlew)" : "not found";
      throw new AndroidRunError("TJ_ERR_RUN_HOST_BUILD", `Gradle wrapper ${remedy}: ${wrapper}`);
    }
    const state = await exec(
      run,
      tools.adb,
      ["-s", serial!, "get-state"],
      { timeoutMs: 30_000 },
      { code: "TJ_ERR_RUN_DEVICE", what: `ADB serial ${serial} is not ready` }
    );
    if (state.code !== 0 || state.stdout.trim() !== "device") {
      throw new AndroidRunError(
        "TJ_ERR_RUN_DEVICE",
        `ADB serial ${serial} is not ready (\`get-state\` = ${JSON.stringify(state.stdout.trim() || state.stderr.trim())})`
      );
    }
  }

  // ---- 3. bundle ------------------------------------------------------------
  // The wrapper stays inside the project so `@tenunjs/*` resolves through
  // the project's own node_modules, never through the CLI's location.
  const wrapper = join(outDir, "tenun-entry.generated.ts");
  const { bundleSha256, sceneBytes } = await bundleEntry({
    run,
    projectRoot,
    entryPath,
    wrapper,
    bundlePath,
    hostPath,
    allowMissingHost: bundleOnly || hostProject !== undefined,
    log,
  });

  if (bundleOnly) {
    return {
      bundlePath,
      bundleSha256,
      apkPath: "",
      installed: false,
      launched: false,
      bootSceneBytes: 0,
    };
  }

  // ---- 4. host APK ----------------------------------------------------------
  const hostApk = hostProject ? await buildHostApk(hostProject, log, run) : hostApkOption!;
  // The build may have created the file an --out-apk alias points at.
  await assertDestinationIsNotHost(outApk, hostApk);
  const identity = await readApkIdentity(run, tools.aapt2, hostApk);
  if (!identity.packageId.includes("tenun")) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_HOST_APK_IDENTITY",
      `${hostApk} does not look like a TenunJS host (package ${identity.packageId})`
    );
  }
  log(`host:   ${hostApk} (${identity.packageId}/${identity.launchableActivity})`);

  const adbArgs = ["-s", serial!] as const;
  // A listing that fails proves nothing about what is installed, so it
  // stops the run instead of reading as "nothing installed".
  const listed = await exec(
    run,
    tools.adb,
    [...adbArgs, "shell", "pm", "list", "packages", identity.packageId],
    { timeoutMs: 30_000 },
    { code: "TJ_ERR_RUN_DEVICE", what: `cannot list packages on ${serial}` }
  );
  if (listed.code !== 0) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_DEVICE",
      `cannot list packages on ${serial}: ${tail(listed.stderr || listed.stdout, 5)}`
    );
  }
  const installedPackage = listed.stdout
    .split("\n")
    .map((line) => line.trim())
    .includes(`package:${identity.packageId}`);
  if (installedPackage && !options.replace) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_INSTALLED_PACKAGE",
      `${identity.packageId} is already installed on ${serial}; pass --replace to overwrite it`
    );
  }

  // ---- 5. inject, align, sign, verify, publish ------------------------------
  await publishInjectedApk({ run, tools, hostApk, bundlePath, outApk, keystore });
  log(`apk:    ${outApk}`);

  // ---- 6. install, launch, and prove THIS launch booted ---------------------
  const install = await exec(
    run,
    tools.adb,
    [...adbArgs, "install", "-r", "-t", outApk],
    { timeoutMs: 180_000 },
    { code: "TJ_ERR_RUN_ADB", what: "install failed" }
  );
  const installOutput = (install.stdout || install.stderr).trim();
  if (install.code !== 0 || !/^Success$/m.test(install.stdout.trim())) {
    const hint = INSTALL_FAILURES.find(([pattern]) => pattern.test(installOutput))?.[1];
    throw new AndroidRunError(
      "TJ_ERR_RUN_ADB",
      `install failed:\n${installOutput}${hint ? `\n${hint}` : ""}`
    );
  }
  log(`install: ok on ${serial}`);

  const launch = await exec(
    run,
    tools.adb,
    [...adbArgs, "shell", "am", "start", "-W", "-n", `${identity.packageId}/${identity.launchableActivity}`],
    { timeoutMs: 60_000 },
    { code: "TJ_ERR_RUN_ADB", what: "launch failed" }
  );
  if (launch.code !== 0 || !launch.stdout.includes("Status: ok")) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_ADB",
      `launch failed:\n${tail(launch.stdout || launch.stderr, 15)}`
    );
  }

  // "Status: ok" only means the activity started; the hosted app can still
  // fail to boot into its terminal error panel. Read only the process this
  // launch started, so an earlier run's marker can never stand in for it.
  const poll = options.markerPoll ?? DEFAULT_MARKER_POLL;
  let pid = "";
  let lastLog = "";
  const appLog = async (): Promise<string> => {
    if (!pid) {
      const found = await exec(
        run,
        tools.adb,
        [...adbArgs, "shell", "pidof", identity.packageId],
        { timeoutMs: 30_000 },
        { code: "TJ_ERR_RUN_ADB", what: "cannot look up the launched app's process" }
      );
      pid = found.code === 0 ? (found.stdout.trim().split(/\s+/)[0] ?? "") : "";
    }
    if (!pid) return "";
    const logs = await exec(
      run,
      tools.adb,
      [...adbArgs, "logcat", "-d", `--pid=${pid}`, "-s", "TenunMainActivity:I"],
      { timeoutMs: 30_000 },
      { code: "TJ_ERR_RUN_ADB", what: "cannot read the app's log" }
    );
    return logs.code === 0 ? logs.stdout : "";
  };
  let bootSceneBytes = 0;
  for (let attempt = 0; attempt < poll.attempts && bootSceneBytes === 0; attempt++) {
    if (attempt > 0) await sleep(poll.intervalMs);
    lastLog = await appLog();
    const match = BOOT_MARKER.exec(lastLog);
    if (match) bootSceneBytes = Number(match[1]);
  }
  // "{}" (2 bytes) is the engine's answer when a process committed no scene.
  // A host built before it told the two apart still logs it as a marker.
  if (bootSceneBytes <= NO_SCENE_BYTES) {
    throw new AndroidRunError(
      "TJ_ERR_RUN_BOOT",
      `activity started but no boot marker with a committed scene appeared on ${serial} ` +
        `(check: adb -s ${serial} logcat -s TenunMainActivity)` +
        (lastLog.trim() ? `\n--- app log ---\n${tail(lastLog, 15)}` : "")
    );
  }
  log(`launch: ${identity.packageId}/${identity.launchableActivity} on ${serial} (scene ${bootSceneBytes} bytes)`);
  if (bootSceneBytes !== sceneBytes) {
    log(`note:   the device committed a ${bootSceneBytes}-byte scene; the smoke run committed ${sceneBytes} bytes`);
  }
  return {
    bundlePath,
    bundleSha256,
    apkPath: outApk,
    serial,
    installed: true,
    launched: true,
    bootSceneBytes,
  };
}

/**
 * Command entry: `tenun run android ...` → exit code (0 ok, 1 failed, 2
 * usage). Help is answered before the strict flag parse — but only for the
 * platform that exists: `tenun run ios --help` is still a usage error.
 */
export async function runCommand(args: readonly string[]): Promise<number> {
  const wantsHelp = args.includes("--help") || args.includes("-h");
  const platform = args[0];
  const helpApplies =
    platform === undefined || platform === "android" || platform === "--help" || platform === "-h";
  if (wantsHelp && helpApplies) {
    console.log(RUN_USAGE);
    return EXIT_OK;
  }
  try {
    const parsed = parseRunArgs(args);
    await runAndroid(parsed);
    return EXIT_OK;
  } catch (error) {
    if (error instanceof AndroidRunError) {
      console.error(error.message);
      return error.code === "TJ_ERR_RUN_USAGE" ? EXIT_USAGE : EXIT_FAILURE;
    }
    throw error;
  }
}
