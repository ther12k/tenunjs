import { describe, expect, test } from "bun:test";
import { chmod, mkdir, mkdtemp, readFile, readdir, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  AndroidRunError,
  BOOT_MARKER,
  HOST_ASSET_NAME,
  processRunner,
  parseRunArgs,
  runAndroid,
  runCommand,
  smokeRunBundle,
  type AndroidRunOptions,
  type ProcessOptions,
  type ProcessResult,
  type Runner,
  type RunTools,
} from "../src/android";
import { EXIT_OK } from "../src/exit-codes";
import { makeProject } from "./run-fixture";

/**
 * The device half, without a device. Every external command is answered by a
 * scripted fake, so what is under test is the CLI's own logic: the order of
 * the stages, the fail-closed guards, the atomic publish, and what each
 * failure does to the developer's files. Only the real `bun build` runs.
 */

interface Call {
  readonly command: string;
  readonly args: readonly string[];
  readonly options?: ProcessOptions;
}

const OK: ProcessResult = { code: 0, stdout: "", stderr: "", timedOut: false };
const SERIAL = "127.0.0.1:5555";
const PKG = "id.my.tenun.embedder";
const BADGING = `package: name='${PKG}'\nlaunchable-activity: name='${PKG}.MainActivity'\n`;
const MARKER = "12-03 09:00:00.000 I/TenunMainActivity: booted bundle: packaged, scene 1137 bytes\n";

/** A reply with a non-zero status. */
const failed = (stderr: string, stdout = ""): ProcessResult => ({ code: 1, stdout, stderr, timedOut: false });

/** Stand-in tools (distinct executable paths), a host APK, and a keystore. */
async function deviceFixture(): Promise<{
  tools: RunTools;
  hostApk: string;
  keystore: string;
  cleanup: () => Promise<void>;
}> {
  const dir = await mkdtemp(join(tmpdir(), "tenun-run-device-"));
  const tool = async (name: string): Promise<string> => {
    const path = join(dir, name);
    await writeFile(path, "#!/bin/sh\nexit 0\n");
    await chmod(path, 0o755);
    return path;
  };
  const tools: RunTools = {
    adb: await tool("adb"),
    aapt2: await tool("aapt2"),
    zipalign: await tool("zipalign"),
    apksigner: await tool("apksigner"),
    zip: await tool("zip"),
    unzip: await tool("unzip"),
  };
  const hostApk = join(dir, "host.apk");
  await writeFile(hostApk, "host-bytes");
  const keystore = join(dir, "debug.keystore");
  await writeFile(keystore, "keystore");
  return { tools, hostApk, keystore, cleanup: () => rm(dir, { recursive: true, force: true }) };
}

type Overrides = (call: Call) => Promise<ProcessResult | undefined> | ProcessResult | undefined;

/**
 * A scripted device half. Unanswered calls get a healthy device's replies.
 * adb calls carry their verb at index 2 (after `-s <serial>`).
 */
function fakeDevice(tools: RunTools, overrides: Overrides = () => undefined): {
  runner: Runner;
  calls: Call[];
  /** Tool + verb per call, in call order. */
  trace: () => string[];
} {
  const calls: Call[] = [];
  let assetLists = 0;
  // The adb verb: `get-state`/`install`/`logcat` directly, or the shell command.
  const adbVerb = (call: Call): string => (call.args[2] === "shell" ? call.args[3]! : call.args[2]!);
  const healthy = async (call: Call): Promise<ProcessResult> => {
    const [head, ...rest] = call.args;
    const verb = adbVerb(call);
    if (call.command === tools.adb) {
      if (verb === "get-state") return { ...OK, stdout: "device\n" };
      if (verb === "pm") return { ...OK, stdout: "" };
      if (verb === "install") return { ...OK, stdout: "Performing Streamed Install\nSuccess\n" };
      if (verb === "am") return { ...OK, stdout: "Starting: Intent\nStatus: ok\n" };
      if (verb === "pidof") return { ...OK, stdout: "4242\n" };
      if (verb === "logcat") return { ...OK, stdout: MARKER };
      return OK;
    }
    if (head === "dump") return { ...OK, stdout: BADGING };
    // The host ships other app assets; after injection exactly ours remains.
    if (head === "-Z1") {
      assetLists++;
      return {
        ...OK,
        stdout: assetLists === 1 ? `assets/${HOST_ASSET_NAME}\nassets/gallery_app.js\n` : `assets/${HOST_ASSET_NAME}\n`,
      };
    }
    // zipalign must produce its output file, as the real one does.
    if (head === "-f") {
      await writeFile(rest.at(-1)!, "aligned");
      return OK;
    }
    return OK;
  };
  const runner: Runner = {
    async run(command, args, options) {
      const call = { command, args, options };
      calls.push(call);
      if (command === process.execPath) return processRunner.run(command, args, options);
      const answer = await overrides(call);
      return answer ?? healthy(call);
    },
  };
  const verb = (call: Call): string => {
    const args = [...call.args];
    if (call.command === process.execPath) return "bun build";
    if (call.command === tools.adb) {
      const action = adbVerb(call);
      if (action === "install") return `adb install ${args.slice(3, 5).join(" ")}`;
      if (action === "logcat") return "adb logcat -d";
      return `adb ${action}`;
    }
    if (call.command === tools.aapt2) return "aapt2 badging";
    if (call.command === tools.unzip) return "unzip list";
    if (call.command === tools.apksigner) return `apksigner ${args[0]}`;
    if (call.command === tools.zip) return `zip ${args[0]}`;
    if (call.command === tools.zipalign) {
      return args[0] === "-c"
        ? `zipalign check ${args.slice(1, -1).join(" ")}`
        : `zipalign align ${args.slice(1, -2).join(" ")}`;
    }
    return `${call.command} ${args.join(" ")}`;
  };
  return { runner, calls, trace: () => calls.map(verb) };
}

function optionsFor(projectRoot: string, fixture: Awaited<ReturnType<typeof deviceFixture>>, runner: Runner): AndroidRunOptions {
  return {
    projectRoot,
    entry: "src/main.tsx",
    hostApk: fixture.hostApk,
    serial: SERIAL,
    keystore: fixture.keystore,
    tools: fixture.tools,
    runner,
    log: () => {},
    markerPoll: { attempts: 2, intervalMs: 0 },
  };
}

/** Everything a run leaves next to the bundle except its documented files. */
async function scratchLeft(distAndroid: string): Promise<string[]> {
  const documented = new Set(["tenun_app.js", "app-debug.apk", "tenun-entry.generated.ts"]);
  return (await readdir(distAndroid)).filter((name) => !documented.has(name));
}

describe("tenun run android — the device stages, scripted", () => {
  test("a healthy run: every stage in order, the output published once at the end", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools);
      const result = await runAndroid(optionsFor(root, fixture, device.runner));
      const outApk = join(root, "dist", "android", "app-debug.apk");

      expect(device.trace()).toEqual([
        "adb get-state",
        "bun build",
        "aapt2 badging",
        "adb pm",
        "unzip list",
        "zip -qd",
        "zip -q",
        "unzip list",
        "zipalign check -P 16 4",
        "zipalign align -P 16 4",
        "zipalign check -P 16 4",
        "apksigner sign",
        "apksigner verify",
        "adb install -r -t",
        "adb am",
        "adb pidof",
        "adb logcat -d",
      ]);
      expect(result).toMatchObject({
        installed: true,
        launched: true,
        bootSceneBytes: 1137,
        serial: SERIAL,
        apkPath: outApk,
      });
      // Published, and no scratch is left behind.
      expect(await readFile(outApk, "utf8")).toBe("aligned");
      expect(await scratchLeft(join(root, "dist", "android"))).toEqual([]);
      // The boot marker is read from THIS launch's process only; the device
      // log is never cleared.
      const logcat = device.calls.find((call) => call.args[2] === "logcat")!;
      expect(logcat.args).toEqual(["-s", SERIAL, "logcat", "-d", "--pid=4242", "-s", "TenunMainActivity:I"]);
      expect(device.calls.some((call) => call.command === fixture.tools.adb && call.args.includes("-c"))).toBe(false);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("the bundle build gets NODE_ENV=production whatever the shell says", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    const previous = process.env.NODE_ENV;
    process.env.NODE_ENV = "development";
    try {
      const device = fakeDevice(fixture.tools);
      await runAndroid(optionsFor(root, fixture, device.runner));
      const build = device.calls.find((call) => call.command === process.execPath)!;
      expect(build.options?.env?.NODE_ENV).toBe("production");
      expect(process.env.NODE_ENV).toBe("development");
    } finally {
      if (previous === undefined) delete process.env.NODE_ENV;
      else process.env.NODE_ENV = previous;
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("an installed package refuses the run before anything is injected, signed, or replaced", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools, (call) =>
        call.args[3] === "pm" ? { ...OK, stdout: `package:${PKG}\n` } : undefined
      );
      await expect(runAndroid(optionsFor(root, fixture, device.runner))).rejects.toMatchObject({
        code: "TJ_ERR_RUN_INSTALLED_PACKAGE",
      });
      expect(device.trace()).toEqual(["adb get-state", "bun build", "aapt2 badging", "adb pm"]);
      expect(await scratchLeft(join(root, "dist", "android"))).toEqual([]);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("--replace allows the reinstall", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools, (call) =>
        call.args[3] === "pm" ? { ...OK, stdout: `package:${PKG}\n` } : undefined
      );
      const result = await runAndroid({ ...optionsFor(root, fixture, device.runner), replace: true });
      expect(result.installed).toBe(true);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("a failed package listing stops the run instead of reading as 'nothing installed'", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools, (call) => (call.args[3] === "pm" ? failed("device offline\n") : undefined));
      const failure = await runAndroid(optionsFor(root, fixture, device.runner)).catch((error: unknown) => error);
      expect(failure).toMatchObject({ code: "TJ_ERR_RUN_DEVICE" });
      expect((failure as Error).message).toContain("device offline");
      expect(device.calls.some((call) => call.args[2] === "install")).toBe(false);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("the device is checked before the bundle is built", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools, () => ({ ...OK, code: 1, stdout: "offline\n" }));
      await expect(runAndroid(optionsFor(root, fixture, device.runner))).rejects.toMatchObject({
        code: "TJ_ERR_RUN_DEVICE",
        message: expect.stringContaining('"offline"'),
      });
      expect(device.trace()).toEqual(["adb get-state"]);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("'launched' without this process's boot marker is a failure, with the app log attached", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools, (call) =>
        call.args[2] === "logcat"
          ? {
              ...OK,
              stdout:
                "I/TenunMainActivity: booted bundle: stored-v3, scene 900 bytes\n" +
                "E/TenunMainActivity: packaged bundle failed to boot: ReferenceError: oops\n",
            }
          : undefined
      );
      const failure = await runAndroid(optionsFor(root, fixture, device.runner)).catch((error: unknown) => error);
      expect(failure).toMatchObject({ code: "TJ_ERR_RUN_BOOT" });
      expect((failure as Error).message).toContain("packaged bundle failed to boot: ReferenceError: oops");
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("the engine's '{}' answer (a 2-byte 'scene') is not a boot", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      // A process that evaluated the bundle but committed nothing logs the
      // marker with the engine's no-scene answer. Hosts built before the
      // fix still do, so the CLI must not accept it.
      const device = fakeDevice(fixture.tools, (call) =>
        call.args[2] === "logcat"
          ? { ...OK, stdout: "I/TenunMainActivity: booted bundle: packaged, scene 2 bytes\n" }
          : undefined
      );
      const failure = await runAndroid(optionsFor(root, fixture, device.runner)).catch((error: unknown) => error);
      expect(failure).toMatchObject({ code: "TJ_ERR_RUN_BOOT" });
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("the marker accepts only the packaged bundle's boot", () => {
    expect(BOOT_MARKER.exec("I/TenunMainActivity: booted bundle: packaged, scene 4821 bytes")?.[1]).toBe("4821");
    expect(BOOT_MARKER.test("I/TenunMainActivity: booted bundle: activated-v3, scene 4821 bytes")).toBe(false);
    expect(BOOT_MARKER.test("I/TenunMainActivity: booted bundle: stored-v3, scene 4821 bytes")).toBe(false);
    expect(BOOT_MARKER.test("I/TenunMainActivity: activity started")).toBe(false);
  });

  test("a zipalign without '-P' is refused: nothing is aligned, signed, or published", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const distAndroid = join(root, "dist", "android");
      const outApk = join(distAndroid, "app-debug.apk");
      await mkdir(distAndroid, { recursive: true });
      await writeFile(outApk, "previous-output");
      const device = fakeDevice(fixture.tools, (call) =>
        call.command === fixture.tools.zipalign && call.args[0] === "-c"
          ? failed("zipalign: invalid option -- 'P'\nERROR: unknown flag -?\nUsage: zipalign")
          : undefined
      );
      const failure = await runAndroid(optionsFor(root, fixture, device.runner)).catch((error: unknown) => error);
      expect((failure as AndroidRunError).code).toBe("TJ_ERR_RUN_TOOL");
      expect((failure as Error).message).toContain("cannot 16 KB-align native libraries");
      // The message names the tool, so the developer knows which SDK to update.
      expect((failure as Error).message).toContain(fixture.tools.zipalign);
      // The support probe is the only zipalign call; the 4 KB path is gone.
      expect(device.trace().filter((step) => step.startsWith("zipalign"))).toEqual(["zipalign check -P 16 4"]);
      expect(device.trace()).not.toContain("apksigner sign");
      expect(await readFile(outApk, "utf8")).toBe("previous-output");
      expect(await scratchLeft(distAndroid)).toEqual([]);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("a probe that fails WITHOUT usage text means '-P exists': align with it, then verify", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools, (call) =>
        call.command === fixture.tools.zipalign && call.args[0] === "-c" ? failed("Verification FAILED\n") : undefined
      );
      const failure = await runAndroid(optionsFor(root, fixture, device.runner)).catch((error: unknown) => error);
      expect(failure).toMatchObject({ code: "TJ_ERR_RUN_SIGNER", message: expect.stringContaining("16 KB") });
      expect(device.trace().filter((step) => step.startsWith("zipalign"))).toEqual([
        "zipalign check -P 16 4",
        "zipalign align -P 16 4",
        "zipalign check -P 16 4",
      ]);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("zipalign that breaks 16 KB alignment is refused and the previous output stays", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const distAndroid = join(root, "dist", "android");
      const outApk = join(distAndroid, "app-debug.apk");
      await mkdir(distAndroid, { recursive: true });
      await writeFile(outApk, "previous-output");
      let checks = 0;
      const device = fakeDevice(fixture.tools, (call) => {
        if (call.command !== fixture.tools.zipalign || call.args[0] !== "-c") return undefined;
        checks++;
        // The support probe passes; the verification of the result fails.
        return checks === 1 ? OK : failed("Verification FAILED\n");
      });
      await expect(runAndroid(optionsFor(root, fixture, device.runner))).rejects.toMatchObject({
        code: "TJ_ERR_RUN_SIGNER",
        message: expect.stringContaining("16 KB"),
      });
      expect(await readFile(outApk, "utf8")).toBe("previous-output");
      expect(await scratchLeft(distAndroid)).toEqual([]);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("a signing failure leaves the previous output untouched", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const distAndroid = join(root, "dist", "android");
      const outApk = join(distAndroid, "app-debug.apk");
      await mkdir(distAndroid, { recursive: true });
      await writeFile(outApk, "previous-output");
      const device = fakeDevice(fixture.tools, (call) => (call.args[0] === "sign" ? failed("FAILED: keystore tampered\n") : undefined));
      await expect(runAndroid(optionsFor(root, fixture, device.runner))).rejects.toMatchObject({
        code: "TJ_ERR_RUN_SIGNER",
        message: expect.stringContaining("keystore tampered"),
      });
      expect(await readFile(outApk, "utf8")).toBe("previous-output");
      expect(await scratchLeft(distAndroid)).toEqual([]);
      expect(device.calls.some((call) => call.args[2] === "install")).toBe(false);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("install failures carry the hint for their cause", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools, (call) =>
        call.args[2] === "install"
          ? failed("", "adb: failed to install app-debug.apk: Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n")
          : undefined
      );
      const failure = await runAndroid(optionsFor(root, fixture, device.runner)).catch((error: unknown) => error);
      expect(failure).toMatchObject({ code: "TJ_ERR_RUN_ADB" });
      expect((failure as Error).message).toContain("signed by a different key");
      expect((failure as Error).message).toContain("the CLI never does");
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("a deadline and a tool that cannot start are reported as such, not as empty failures", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const timedOut = fakeDevice(fixture.tools, (call) =>
        call.args[2] === "install" ? { code: -1, stdout: "", stderr: "", timedOut: true } : undefined
      );
      const deadline = await runAndroid(optionsFor(root, fixture, timedOut.runner)).catch((error: unknown) => error);
      expect(deadline).toMatchObject({
        code: "TJ_ERR_RUN_ADB",
        message: expect.stringContaining("timed out after 180000 ms"),
      });

      const missing = fakeDevice(fixture.tools, (call) => {
        if (call.args[2] !== "get-state") return undefined;
        throw Object.assign(new Error("spawn /no/such/adb ENOENT"), { code: "ENOENT" });
      });
      await expect(runAndroid(optionsFor(root, fixture, missing.runner))).rejects.toMatchObject({
        code: "TJ_ERR_RUN_TOOL",
        message: expect.stringContaining("/no/such/adb"),
      });
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("the input host APK is read-only — by file identity, not by path text", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      // A different path to the same file must be recognised.
      const alias = join(root, "host-alias.apk");
      await symlink(fixture.hostApk, alias);
      const device = fakeDevice(fixture.tools);
      await expect(runAndroid({ ...optionsFor(root, fixture, device.runner), outApk: alias })).rejects.toMatchObject({
        code: "TJ_ERR_RUN_OUTPUT_COLLISION",
      });
      expect(device.calls).toEqual([]);
      expect(await readFile(fixture.hostApk, "utf8")).toBe("host-bytes");
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  for (const filename of ["tenun-entry.generated.ts", HOST_ASSET_NAME]) {
    test(`${filename} cannot alias the host APK`, async () => {
      const fixture = await deviceFixture();
      const { root, cleanup } = await makeProject();
      try {
        const outDir = join(root, "dist", "android");
        await mkdir(outDir, { recursive: true });
        const alias = join(outDir, filename);
        await symlink(fixture.hostApk, alias);
        const device = fakeDevice(fixture.tools);
        await expect(runAndroid(optionsFor(root, fixture, device.runner))).rejects.toMatchObject({
          code: "TJ_ERR_RUN_OUTPUT_COLLISION",
          message: expect.stringContaining(alias),
        });
        expect(await readFile(fixture.hostApk, "utf8")).toBe("host-bytes");
        expect(await readdir(outDir)).toEqual([filename]);
        expect(device.trace()).not.toContain("bun build");
      } finally {
        await cleanup();
        await fixture.cleanup();
      }
    }, 120_000);
  }

  for (const filename of ["tenun-entry.generated.ts", HOST_ASSET_NAME]) {
    test(`${filename} cannot alias a host APK that has not been built`, async () => {
      const fixture = await deviceFixture();
      const { root, cleanup } = await makeProject();
      try {
        const hostProject = join(root, "embedder");
        const hostDir = join(hostProject, "app", "build", "outputs", "apk", "debug");
        await mkdir(hostDir, { recursive: true });
        const gradlew = join(hostProject, "gradlew");
        await writeFile(gradlew, "#!/bin/sh\nexit 0\n", { mode: 0o755 });
        const outDir = join(root, "dist", "android");
        await mkdir(outDir, { recursive: true });
        const alias = join(outDir, filename);
        await symlink(hostDir, join(root, "host-output"));
        await symlink("../../host-output/app-debug.apk", alias);

        const device = fakeDevice(fixture.tools);
        const error = await runAndroid({ ...optionsFor(root, fixture, device.runner), hostApk: undefined, hostProject })
          .catch((cause: unknown) => cause);
        expect(await readdir(hostDir)).toEqual([]);
        expect(error).toMatchObject({ code: "TJ_ERR_RUN_OUTPUT_COLLISION", message: expect.stringContaining(alias) });
        expect(await readdir(outDir)).toEqual([filename]);
        expect(device.trace()).not.toContain("bun build");
      } finally {
        await cleanup();
        await fixture.cleanup();
      }
    }, 120_000);
  }

  test("a host and bundle alias that appear as Bun starts cannot redirect generated writes", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const hostProject = join(root, "embedder");
      const hostDir = join(hostProject, "app", "build", "outputs", "apk", "debug");
      const hostApk = join(hostDir, "app-debug.apk");
      await mkdir(hostDir, { recursive: true });
      const gradlew = join(hostProject, "gradlew");
      await writeFile(gradlew, "#!/bin/sh\nexit 0\n", { mode: 0o755 });
      const outDir = join(root, "dist", "android");
      const bundlePath = join(outDir, HOST_ASSET_NAME);
      const device = fakeDevice(fixture.tools);
      const runner: Runner = {
        async run(command, args, options) {
          if (command === process.execPath) {
            await writeFile(hostApk, "new-host-bytes");
            await symlink(hostApk, bundlePath);
          }
          return device.runner.run(command, args, options);
        },
      };
      const error = await runAndroid({ ...optionsFor(root, fixture, runner), hostApk: undefined, hostProject })
        .catch((cause: unknown) => cause);
      expect(await readFile(hostApk, "utf8")).toBe("new-host-bytes");
      expect(error).toMatchObject({ code: "TJ_ERR_RUN_OUTPUT_COLLISION", message: expect.stringContaining(HOST_ASSET_NAME) });
      expect(device.trace()).toEqual(["adb get-state", "bun build"]);
      expect(await scratchLeft(outDir)).toEqual([]);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("preflight fails closed when the output file identity cannot be checked", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const outApk = join(root, "loop.apk");
      await symlink(outApk, outApk);
      const device = fakeDevice(fixture.tools);
      await expect(runAndroid({ ...optionsFor(root, fixture, device.runner), outApk })).rejects.toMatchObject({
        code: "TJ_ERR_RUN_OUTPUT_COLLISION",
        message: expect.stringContaining("cannot verify APK file identity"),
      });
      expect(device.calls).toEqual([]);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("the publish step refuses a host alias that appears after the post-build check", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const hostApk = join(root, "host-link.apk");
      const outApk = join(root, "output.apk");
      await symlink(fixture.hostApk, hostApk);
      await writeFile(outApk, "other-host-bytes");
      const device = fakeDevice(fixture.tools, async (call) => {
        if (call.command === fixture.tools.apksigner && call.args[0] === "verify") {
          await rm(hostApk);
          await symlink(outApk, hostApk);
        }
        return undefined;
      });
      await expect(runAndroid({ ...optionsFor(root, fixture, device.runner), hostApk, outApk })).rejects.toMatchObject({
        code: "TJ_ERR_RUN_OUTPUT_COLLISION",
      });
      expect(device.trace()).toContain("apksigner verify");
      expect(device.trace()).not.toContain("adb install -r -t");
      expect(await readFile(outApk, "utf8")).toBe("other-host-bytes");
      expect(await readFile(fixture.hostApk, "utf8")).toBe("host-bytes");
      expect(await readdir(root)).not.toContainEqual(expect.stringMatching(/^\.tenun-run-/));
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("a missing keystore or tool fails in preflight, before any command runs", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    try {
      const device = fakeDevice(fixture.tools);
      await expect(
        runAndroid({ ...optionsFor(root, fixture, device.runner), keystore: join(root, "none.keystore") })
      ).rejects.toMatchObject({ code: "TJ_ERR_RUN_SIGNER" });
      await expect(
        runAndroid({ ...optionsFor(root, fixture, device.runner), tools: { ...fixture.tools, zip: "/no/such/zip" } })
      ).rejects.toMatchObject({ code: "TJ_ERR_RUN_TOOL", message: expect.stringContaining("zip (/no/such/zip)") });
      expect(device.calls).toEqual([]);
    } finally {
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("Windows gets a clear refusal for a device run; --bundle-only still works", async () => {
    const descriptor = Object.getOwnPropertyDescriptor(process, "platform")!;
    Object.defineProperty(process, "platform", { value: "win32" });
    try {
      const fixture = await deviceFixture();
      const { root, cleanup } = await makeProject();
      try {
        const device = fakeDevice(fixture.tools);
        await expect(runAndroid(optionsFor(root, fixture, device.runner))).rejects.toMatchObject({
          code: "TJ_ERR_RUN_PLATFORM",
          message: expect.stringContaining("--bundle-only"),
        });
        expect(device.calls).toEqual([]);
        const bundleOnly = await runAndroid({ projectRoot: root, entry: "src/main.tsx", bundleOnly: true, log: () => {} });
        expect(bundleOnly.installed).toBe(false);
        expect(bundleOnly.bundleSha256).toMatch(/^[0-9a-f]{64}$/);
      } finally {
        await cleanup();
        await fixture.cleanup();
      }
    } finally {
      Object.defineProperty(process, "platform", descriptor);
    }
  }, 120_000);

  test("--host-project builds the host through the Gradle wrapper and refuses to publish over it", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    const previousSdk = process.env.ANDROID_HOME;
    process.env.ANDROID_HOME ??= tmpdir();
    try {
      const embedder = join(root, "embedders", "android");
      const builtHost = join(embedder, "app", "build", "outputs", "apk", "debug", "app-debug.apk");
      await mkdir(join(embedder, "app", "build", "outputs", "apk", "debug"), { recursive: true });
      await writeFile(builtHost, "host-bytes");
      const gradlew = join(embedder, "gradlew");
      await writeFile(gradlew, "#!/bin/sh\nexit 0\n");
      await chmod(gradlew, 0o755);

      const device = fakeDevice(fixture.tools);
      const options = { ...optionsFor(root, fixture, device.runner), hostApk: undefined, hostProject: embedder };
      const outApk = join(root, "out", "app-debug.apk");

      // Publishing over the Gradle output is overwriting the host APK.
      await expect(runAndroid({ ...options, outApk: builtHost })).rejects.toMatchObject({
        code: "TJ_ERR_RUN_OUTPUT_COLLISION",
      });
      expect(device.calls).toEqual([]);

      const result = await runAndroid({ ...options, outApk });
      const gradle = device.calls.find((call) => call.command === gradlew);
      expect(gradle?.args).toEqual([":app:assembleDebug", "--console=plain"]);
      expect(gradle?.options?.cwd).toBe(embedder);
      expect(device.trace().indexOf("adb get-state")).toBeLessThan(device.trace().indexOf("bun build"));
      expect(result.apkPath).toBe(outApk);

      // A wrapper without the executable bit is refused before Gradle runs.
      await chmod(gradlew, 0o644);
      const before = device.calls.length;
      await expect(runAndroid({ ...options, outApk })).rejects.toMatchObject({
        code: "TJ_ERR_RUN_HOST_BUILD",
        message: expect.stringContaining("chmod +x gradlew"),
      });
      expect(device.calls.length).toBe(before);
    } finally {
      if (previousSdk === undefined) delete process.env.ANDROID_HOME;
      else process.env.ANDROID_HOME = previousSdk;
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("--out-apk aimed at a host output that does not exist yet is refused before anything runs", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    const previousSdk = process.env.ANDROID_HOME;
    process.env.ANDROID_HOME ??= tmpdir();
    try {
      const embedder = join(root, "embedders", "android");
      const builtHost = join(embedder, "app", "build", "outputs", "apk", "debug", "app-debug.apk");
      // A first build: the Gradle output does not exist yet, so file identity cannot see it.
      await mkdir(embedder, { recursive: true });
      const gradlew = join(embedder, "gradlew");
      await writeFile(gradlew, "#!/bin/sh\nexit 0\n");
      await chmod(gradlew, 0o755);

      const device = fakeDevice(fixture.tools);
      const options = { ...optionsFor(root, fixture, device.runner), hostApk: undefined, hostProject: embedder };
      await expect(runAndroid({ ...options, outApk: builtHost })).rejects.toMatchObject({
        code: "TJ_ERR_RUN_OUTPUT_COLLISION",
        message: expect.stringContaining("read-only"),
      });
      expect(device.calls).toEqual([]);
    } finally {
      if (previousSdk === undefined) delete process.env.ANDROID_HOME;
      else process.env.ANDROID_HOME = previousSdk;
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);

  test("an --out-apk alias created by Gradle is refused after the build", async () => {
    const fixture = await deviceFixture();
    const { root, cleanup } = await makeProject();
    const previousSdk = process.env.ANDROID_HOME;
    process.env.ANDROID_HOME ??= tmpdir();
    try {
      const embedder = join(root, "embedders", "android");
      const outputDir = join(embedder, "app", "build", "outputs", "apk", "debug");
      const builtHost = join(outputDir, "app-debug.apk");
      await mkdir(embedder, { recursive: true });
      const gradlew = join(embedder, "gradlew");
      await writeFile(gradlew, "#!/bin/sh\nexit 0\n");
      await chmod(gradlew, 0o755);
      const aliasDir = join(root, "host-output-alias");
      const device = fakeDevice(fixture.tools, async (call) => {
        if (call.command !== gradlew) return undefined;
        await mkdir(outputDir, { recursive: true });
        await writeFile(builtHost, "host-bytes");
        await symlink(outputDir, aliasDir);
        return { ...OK, stdout: "", stderr: "" };
      });
      const options = { ...optionsFor(root, fixture, device.runner), hostApk: undefined, hostProject: embedder };
      await expect(runAndroid({ ...options, outApk: join(aliasDir, "app-debug.apk") })).rejects.toMatchObject({
        code: "TJ_ERR_RUN_OUTPUT_COLLISION",
      });
      // The build had to run before the alias could be recognised; nothing was published.
      expect(device.calls.filter((call) => call.command === gradlew)).toHaveLength(1);
      expect(device.trace().some((entry) => entry.startsWith("adb install"))).toBe(false);
      expect(await readFile(builtHost, "utf8")).toBe("host-bytes");
    } finally {
      if (previousSdk === undefined) delete process.env.ANDROID_HOME;
      else process.env.ANDROID_HOME = previousSdk;
      await cleanup();
      await fixture.cleanup();
    }
  }, 120_000);
});

describe("tenun run android — command exit codes and argument holes", () => {
  test("a failed run exits 1 and prints its diagnostic; a usage error exits 2", async () => {
    const printed: string[] = [];
    const original = console.error;
    console.error = (line: string) => printed.push(line);
    try {
      const dir = await mkdtemp(join(tmpdir(), "tenun-run-empty-"));
      try {
        // No src/main.tsx here: the arguments were valid, the run failed.
        expect(await runCommand(["android", "--bundle-only", "--project", dir])).toBe(1);
        expect(printed.join("\n")).toContain("[TJ_ERR_RUN_ENTRY]");
        expect(await runCommand(["android", "--bundle-only", "--project", dir, "--wat"])).toBe(2);
        expect(await runCommand(["android", "--help"])).toBe(EXIT_OK);
      } finally {
        await rm(dir, { recursive: true, force: true });
      }
    } finally {
      console.error = original;
    }
  });

  test("help for the platform that does not exist is a usage error, not success", async () => {
    const printed: string[] = [];
    const original = console.error;
    console.error = (line: string) => printed.push(line);
    try {
      expect(await runCommand(["ios", "--help"])).toBe(2);
      expect(printed.join("\n")).toContain('unsupported run platform "ios"');
      // ...while help for the platform that does exist (or for none) succeeds.
      expect(await runCommand(["--help"])).toBe(EXIT_OK);
      expect(await runCommand(["android", "--help"])).toBe(EXIT_OK);
    } finally {
      console.error = original;
    }
  });

  test("two host sources, and empty or missing values, are usage errors", () => {
    expect(() => parseRunArgs(["android", "--host-apk", "a.apk", "--host-project", "b"])).toThrow(
      /exactly one of --host-apk or --host-project/
    );
    for (const flag of ["--entry", "--project", "--serial", "--out-apk", "--keystore", "--adb", "--host-apk", "--host-project"]) {
      expect(() => parseRunArgs(["android", flag, ""])).toThrow(/requires a value/);
    }
    expect(parseRunArgs(["android", "--host-apk", "a.apk"]).hostApk).toBe("a.apk");
  });

  test("a bundle whose top level never yields is stopped at the deadline, not hung on", () => {
    const code =
      "tenun_commit = function () {};\n__tenun_dispatch_action = function () {};\n" +
      "const t = Date.now();\nwhile (Date.now() - t < 60000) {}\n";
    const started = Date.now();
    expect(() => smokeRunBundle(code, 200)).toThrow(AndroidRunError);
    expect(Date.now() - started).toBeLessThan(10_000);
  });
});
