import { describe, expect, test } from "bun:test";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import {
  AndroidRunError,
  BOOT_MARKER,
  HOST_ASSET_NAME,
  buildHostApk,
  hostWrapperSource,
  parseRunArgs,
  runAndroid,
  smokeRunBundle,
} from "../src/android";
import { linkPackages, makeProject, screenEntry } from "./run-fixture";

/**
 * `tenun run android` contract: one authored screen module → one bundle →
 * (on a real run) one installed app. These tests cover the authoring half
 * fully; device stages are exercised separately against a selected serial.
 */

describe("tenun run android — argument contract", () => {
  test("platform is mandatory and only android is known", () => {
    expect(() => parseRunArgs([])).toThrow(AndroidRunError);
    expect(() => parseRunArgs(["ios"])).toThrow(/only "android" exists/);
    expect(parseRunArgs(["android"]).entry).toBe("src/main.tsx");
  });

  test("flags parse strictly: unknown flags and missing values fail", () => {
    expect(() => parseRunArgs(["android", "--wat"])).toThrow(/unknown run option/);
    expect(() => parseRunArgs(["android", "--serial"])).toThrow(/requires a value/);
    expect(() => parseRunArgs(["android", "--serial", "--replace"])).toThrow(/requires a value/);

    const parsed = parseRunArgs([
      "android",
      "--serial", "emulator-5554",
      "--host-apk", "/tmp/host.apk",
      "--entry", "app/screen.tsx",
      "--replace",
    ]);
    expect(parsed.serial).toBe("emulator-5554");
    expect(parsed.entry).toBe("app/screen.tsx");
    expect(parsed.replace).toBe(true);
    expect(parsed.bundleOnly).toBe(false);
  });

  test("a real run needs an explicit serial and host APK; bundle-only needs neither", () => {
    expect(parseRunArgs(["android", "--bundle-only"]).bundleOnly).toBe(true);
    // Parsing allows omission; the run itself refuses it (checked below).
    expect(parseRunArgs(["android"]).serial).toBeUndefined();
  });
});

describe("tenun run android — host wrapper", () => {
  test("wrapper binds the authored default export and theme through the public handoff", () => {
    const source = hostWrapperSource("/app/src/main.tsx");
    expect(source).toContain('import * as entry from "/app/src/main.tsx"');
    expect(source).toContain("installHostHandoff");
    expect(source).toContain("__tenun_dispatch_action");
    expect(source).toContain("TENUN_RUN_ENTRY_EXPORT");
    // No app-authored host globals: the only globals are the host contract.
    expect(source.match(/globalThis as Record<string, unknown>/g)?.length).toBe(1);
  });

  test("a non-screen default export fails before any device work", async () => {
    const root = await mkdtemp(join(import.meta.dir, ".run-bad-"));
    try {
      await mkdir(join(root, "src"), { recursive: true });
      await linkPackages(root);
      await writeFile(join(root, "src", "main.tsx"), "export default { not: 'a screen' };\n");
      await expect(
        runAndroid({ projectRoot: root, entry: "src/main.tsx", bundleOnly: true })
      ).rejects.toMatchObject({ code: "TJ_ERR_RUN_ENTRY_EXPORT" });
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  });

  test("a run without a serial or a host source is a usage error, not a device guess", async () => {
    const { root, cleanup } = await makeProject();
    try {
      await expect(
        runAndroid({ projectRoot: root, entry: "src/main.tsx" })
      ).rejects.toMatchObject({ code: "TJ_ERR_RUN_USAGE" });
      await expect(
        runAndroid({ projectRoot: root, entry: "src/main.tsx", hostApk: "/tmp/none.apk" })
      ).rejects.toMatchObject({ code: "TJ_ERR_RUN_USAGE" });
      await expect(
        runAndroid({ projectRoot: root, entry: "src/main.tsx", hostProject: root })
      ).rejects.toMatchObject({ code: "TJ_ERR_RUN_USAGE" });
    } finally {
      await cleanup();
    }
  });

  test("--host-project parses and a directory without a Gradle wrapper fails clearly", async () => {
    const parsed = parseRunArgs(["android", "--serial", "x", "--host-project", "/tmp/embedders"]);
    expect(parsed.hostProject).toBe("/tmp/embedders");
    await expect(buildHostApk(import.meta.dir, () => {})).rejects.toMatchObject({
      code: "TJ_ERR_RUN_HOST_BUILD",
    });
  });
});

describe("tenun run android — bundle smoke contract", () => {
  test("rejects code that never installs the dispatch entry point", () => {
    expect(() => smokeRunBundle("var x = 1;")).toThrow(/__tenun_dispatch_action/);
  });

  test("rejects a commit that is not a display-list scene", () => {
    const code =
      "tenun_commit(JSON.stringify({ tenun: 'not-a-scene' }));" +
      "__tenun_dispatch_action = function () { return '{}'; };";
    expect(() => smokeRunBundle(code)).toThrow(/unexpected scene contract/);
  });

  test("a bundled screen commits a display-list scene in a script context", async () => {
    const { root, cleanup } = await makeProject();
    try {
      const result = await runAndroid({
        projectRoot: root,
        entry: "src/main.tsx",
        bundleOnly: true,
        log: () => {},
      });
      expect(result.bundlePath.endsWith(HOST_ASSET_NAME)).toBe(true);
      expect(result.bundleSha256).toMatch(/^[0-9a-f]{64}$/);
      expect(result.installed).toBe(false);
      expect(result.launched).toBe(false);
      const repeated = await runAndroid({ projectRoot: root, entry: "src/main.tsx", bundleOnly: true, log: () => {} });
      expect(repeated.bundleSha256).toBe(result.bundleSha256);
    } finally {
      await cleanup();
    }
  }, 120_000);

  test("a theme export is optional: a screen module without one bundles and commits", async () => {
    // Same screen as the fixture, minus the `theme` export.
    const withoutTheme = screenEntry.replace(/^export const theme = .*\n\n/m, "");
    expect(withoutTheme).not.toContain("export const theme");
    const { root, cleanup } = await makeProject(withoutTheme);
    try {
      const result = await runAndroid({ projectRoot: root, entry: "src/main.tsx", bundleOnly: true, log: () => {} });
      expect(result.bundleSha256).toMatch(/^[0-9a-f]{64}$/);
    } finally {
      await cleanup();
    }
  }, 120_000);
});

describe("tenun run android — boot marker", () => {
  test("extracts the committed scene size from the host log line", () => {
    const match = BOOT_MARKER.exec("12-03 09:00:00.000 I/TenunMainActivity: booted bundle: packaged, scene 4821 bytes");
    expect(match?.[1]).toBe("4821");
    expect(BOOT_MARKER.test("activity started")).toBe(false);
  });
});
