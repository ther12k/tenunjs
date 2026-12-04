import { describe, expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { copyFile, mkdir, mkdtemp, realpath, rm } from "node:fs/promises";
import { existsSync, readFileSync, statSync } from "node:fs";
import { dirname, join } from "node:path";
import { tmpdir } from "node:os";
import { USAGE, main } from "../src/cli";
import { EXIT_FAILURE, EXIT_OK, EXIT_USAGE } from "../src/exit-codes";
import { commands, type CliCommand } from "../src/index";
import { HOST_ASSET_NAME, RUN_FLAGS, RUN_USAGE, parseRunArgs } from "../src/android";
import { REPO_ROOT, makeProject } from "./run-fixture";

/**
 * The `tenun` executable. The process contract — which stream carries the
 * output, and the exit code a script or CI sees — is tested by running the
 * real file with real pipes.
 */

const BIN = join(import.meta.dir, "..", "bin", "tenun.ts");

interface Invocation {
  code: number;
  stdout: string;
  stderr: string;
}

/**
 * `direct` executes the file through its shebang, exactly as the installed
 * `tenun` link does; otherwise Bun is passed explicitly, as `bunx` would.
 */
function tenun(args: readonly string[], direct = false): Promise<Invocation> {
  return new Promise((resolve, reject) => {
    // The shebang's `env bun` must resolve to the Bun running this test.
    const env = { ...process.env, PATH: `${dirname(process.execPath)}:${process.env.PATH ?? ""}` };
    const child = spawn(direct ? BIN : process.execPath, direct ? [...args] : [BIN, ...args], {
      stdio: ["ignore", "pipe", "pipe"],
      env,
    });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (chunk) => (stdout += String(chunk)));
    child.stderr.on("data", (chunk) => (stderr += String(chunk)));
    child.on("error", reject);
    child.on("close", (code) => resolve({ code: code ?? -1, stdout, stderr }));
  });
}

function capture(): { io: { stdout: (line: string) => void; stderr: (line: string) => void }; out: string[]; err: string[] } {
  const out: string[] = [];
  const err: string[] = [];
  return { out, err, io: { stdout: (line) => out.push(line), stderr: (line) => err.push(line) } };
}

describe("tenun — dispatch and exit codes", () => {
  test("bare `tenun` is a usage error: help goes to stderr, the code is 2", async () => {
    const result = await tenun([]);
    expect(result.code).toBe(EXIT_USAGE);
    expect(result.stderr).toContain("a command is required");
    expect(result.stderr).toContain("Usage: tenun <command> [options]");
    expect(result.stdout).toBe("");
  });

  test("-h, --help, and help print the same usage on stdout and succeed", async () => {
    for (const flag of ["-h", "--help", "help"]) {
      const result = await tenun([flag]);
      expect(result.code).toBe(EXIT_OK);
      expect(result.stdout.trimEnd()).toBe(USAGE);
      expect(result.stderr).toBe("");
    }
  });

  test("every registered command is listed in the usage text", () => {
    for (const command of Object.values(commands)) {
      expect(USAGE).toContain(command.description);
    }
    expect(USAGE).toContain("Exit codes: 0 success · 1 command failed · 2 usage error");
  });

  test("--version and the version command agree", async () => {
    const flag = await tenun(["--version"]);
    const command = await tenun(["version"]);
    expect(flag.code).toBe(EXIT_OK);
    expect(command.code).toBe(EXIT_OK);
    expect(flag.stdout).toBe(command.stdout);
    expect(flag.stdout).toMatch(/^tenun v\d/);
  });

  test("an unknown command is a usage error that names the command", async () => {
    const result = await tenun(["wat"]);
    expect(result.code).toBe(EXIT_USAGE);
    expect(result.stderr).toContain('unknown command "wat"');
    expect(result.stderr).toContain("Usage: tenun <command> [options]");
    expect(result.stdout).toBe("");
  });

  test("a name inherited from Object.prototype is still an unknown command", async () => {
    // `registry[name]` would find these on the prototype chain.
    for (const name of ["constructor", "toString", "valueOf", "hasOwnProperty", "__proto__"]) {
      const result = await tenun([name]);
      expect(result.code, name).toBe(EXIT_USAGE);
      expect(result.stderr, name).toContain(`unknown command "${name}"`);
      expect(result.stderr, name).not.toContain("TypeError");
    }
  });

  test("a failure no command owns returns 1 and keeps its stack on stderr", async () => {
    const registry: Record<string, CliCommand> = {
      explode: {
        name: "explode",
        description: "test double",
        run: () => {
          throw new TypeError("cli itself broke");
        },
      },
    };
    const { io, out, err } = capture();
    expect(await main(["explode"], io, registry)).toBe(EXIT_FAILURE);
    expect(out).toEqual([]);
    expect(err.join("\n")).toMatch(/TypeError: cli itself broke\n\s+at /);
  });
});

describe("tenun run — usage", () => {
  test("a missing or unsupported platform exits 2 with its diagnostic on stderr", async () => {
    const missing = await tenun(["run"]);
    expect(missing.code).toBe(EXIT_USAGE);
    expect(missing.stderr).toContain("[TJ_ERR_RUN_USAGE] tenun run requires a platform");
    expect(missing.stderr).toContain("tenun run android --help");

    const unsupported = await tenun(["run", "ios"]);
    expect(unsupported.code).toBe(EXIT_USAGE);
    expect(unsupported.stderr).toContain('only "android" exists');
  });

  test("--help prints the run flags and exits 0", async () => {
    for (const args of [["run", "--help"], ["run", "android", "--help"], ["run", "-h"]]) {
      const result = await tenun(args);
      expect(result.code).toBe(EXIT_OK);
      expect(result.stdout.trimEnd()).toBe(RUN_USAGE);
      expect(result.stderr).toBe("");
    }
  });

  test("the run usage documents exactly the flags the parser accepts", () => {
    for (const [flag, spec] of Object.entries(RUN_FLAGS)) {
      const label = "argument" in spec ? `${flag} <${spec.argument}>` : flag;
      expect(RUN_USAGE).toContain(`  ${label} `);
      // Accepted with the arity the help declares.
      const args = "argument" in spec ? ["android", flag, "value"] : ["android", flag];
      expect(() => parseRunArgs(args)).not.toThrow();
    }
    expect(() => parseRunArgs(["android", "--wat"])).toThrow(/unknown run option/);
  });

  test("a flag documented as taking a value rejects a missing one", () => {
    for (const [flag, spec] of Object.entries(RUN_FLAGS)) {
      if (!("argument" in spec)) continue;
      expect(() => parseRunArgs(["android", flag, "--bundle-only"])).toThrow(/requires a value/);
    }
  });
});

describe("tenun — the installed shape", () => {
  test("the package ships the executable, and the repo links it", () => {
    // Static facts, so this does not depend on whether `bun install` ran:
    // Bun links a workspace package's bin only along a dependency edge.
    const cli = JSON.parse(readFileSync(join(REPO_ROOT, "packages", "cli", "package.json"), "utf8")) as {
      bin?: Record<string, string>;
    };
    expect(cli.bin?.tenun).toBe("bin/tenun.ts");
    expect(readFileSync(BIN, "utf8").split("\n")[0]).toBe("#!/usr/bin/env bun");

    const root = JSON.parse(readFileSync(join(REPO_ROOT, "package.json"), "utf8")) as {
      devDependencies?: Record<string, string>;
    };
    expect(root.devDependencies?.["@tenunjs/cli"]).toBe("workspace:*");

    // The lockfile must carry both facts, or a frozen install loses the link.
    const lock = readFileSync(join(REPO_ROOT, "bun.lock"), "utf8");
    expect(lock).toContain('"@tenunjs/cli": "workspace:*"');
    expect(lock).toContain('"tenun": "bin/tenun.ts"');
  });

  test("the executable runs through its own shebang", async () => {
    // The installed `tenun` is a link to this file: without the executable
    // bit the link fails with EACCES, so the bit is part of the contract.
    expect(statSync(BIN).mode & 0o111, "bin/tenun.ts must be executable (git mode 100755)").not.toBe(0);
    const result = await tenun(["version"], true);
    expect(result.code).toBe(EXIT_OK);
    expect(result.stdout).toMatch(/^tenun v\d/);
  });
});

describe("tenun run android — one command from an authored screen", () => {
  test("the executable bundles an authored screen with no device work", async () => {
    const { root, cleanup } = await makeProject();
    try {
      const result = await tenun(["run", "android", "--bundle-only", "--project", root]);
      expect(result.stderr).toBe("");
      expect(result.code).toBe(EXIT_OK);
      expect(result.stdout).toContain(`bundle: ${join(root, "dist", "android", HOST_ASSET_NAME)}`);
      expect(existsSync(join(root, "dist", "android", HOST_ASSET_NAME))).toBe(true);
    } finally {
      await cleanup();
    }
  }, 120_000);

  test("a run that fails (valid arguments, missing entry) exits 1 with its diagnostic on stderr", async () => {
    const root = await mkdtemp(join(tmpdir(), "tenun-run-empty-"));
    try {
      const result = await tenun(["run", "android", "--bundle-only", "--project", root]);
      expect(result.code).toBe(EXIT_FAILURE);
      expect(result.stderr).toContain("[TJ_ERR_RUN_ENTRY] entry module not found");
      expect(result.stdout).toBe("");
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  }, 120_000);
});

describe("tenun — installed by the package manager", () => {
  test("a fresh frozen install links the executable, and the link runs", async () => {
    // Bun 1.4.0 links a workspace package's bin only along a dependency
    // edge, only when the lockfile records it, and only when the executable
    // file exists — all asserted against a real frozen install of just the
    // manifests (all a frozen install reads) plus that executable.
    const dir = await mkdtemp(join(tmpdir(), "tenun-install-"));
    try {
      const workspaces = async (pattern: string): Promise<string[]> =>
        Array.fromAsync(new Bun.Glob(pattern).scan({ cwd: REPO_ROOT }));
      const files = [
        "package.json",
        "bun.lock",
        // Enough of the CLI to execute the installed link: the executable,
        // its sources, and the one package it imports at load time.
        ...(await workspaces("packages/cli/{bin,src}/*.ts")),
        ...(await workspaces("packages/protocol/src/*.ts")),
        ...(await workspaces("packages/*/package.json")),
        ...(await workspaces("examples/*/package.json")),
      ];
      expect(files.length).toBeGreaterThan(10);
      for (const file of files) {
        await mkdir(dirname(join(dir, file)), { recursive: true });
        await copyFile(join(REPO_ROOT, file), join(dir, file));
      }
      const install = Bun.spawnSync([process.execPath, "install", "--frozen-lockfile"], {
        cwd: dir,
        stdout: "pipe",
        stderr: "pipe",
      });
      expect(install.exitCode, `bun install:\n${install.stderr.toString()}`).toBe(0);

      const link = join(dir, "node_modules", ".bin", "tenun");
      expect(existsSync(link)).toBe(true);
      expect(await realpath(link)).toBe(join(dir, "packages", "cli", "bin", "tenun.ts"));

      const run = Bun.spawnSync([link, "version"], {
        stdout: "pipe",
        stderr: "pipe",
        env: { ...process.env, PATH: `${dirname(process.execPath)}:${process.env.PATH ?? ""}` },
      });
      expect(run.exitCode, run.stderr.toString()).toBe(0);
      expect(run.stdout.toString()).toMatch(/^tenun v\d/);
    } finally {
      await rm(dir, { recursive: true, force: true });
    }
  }, 120_000);
});
