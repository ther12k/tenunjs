#!/usr/bin/env bun
/**
 * Real-tool probe for the APK publish path (review fix verification).
 *
 * Drives the exported `publishInjectedApk` with the REAL zip, unzip,
 * zipalign and apksigner against the real Gradle-built host APK, then
 * measures native-library alignment with `zipalign -c -P 16 4`. When an
 * installed build-tools still ships a zipalign without `-P`, the same seam
 * is driven with it and must refuse to publish.
 *
 * Usage: publish-probe.ts <host.apk> <bundle.js> <out-dir>
 */
import { mkdir, mkdtemp, rm, writeFile, stat } from "node:fs/promises";
import { existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { spawnSync } from "node:child_process";
import { AndroidRunError, publishInjectedApk, type Runner } from "../src/android";

const [hostApkArg, bundleArg, outDirArg] = process.argv.slice(2);
if (!hostApkArg || !bundleArg || !outDirArg) {
  console.error("usage: publish-probe.ts <host.apk> <bundle.js> <out-dir>");
  process.exit(2);
}
const hostApk = resolve(hostApkArg);
const bundlePath = resolve(bundleArg);
const outDir = resolve(outDirArg);
const outApk = join(outDir, "app-debug.apk");
const sdk = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT ?? "";
const versions = existsSync(sdk)
  ? (await Bun.$`ls ${join(sdk, "build-tools")}`.text()).trim().split("\n").filter(Boolean).sort().reverse()
  : [];
const buildTools = join(sdk, "build-tools", versions[0] ?? "");
const tools = {
  adb: join(sdk, "platform-tools", "adb"),
  aapt2: join(buildTools, "aapt2"),
  zipalign: join(buildTools, "zipalign"),
  apksigner: join(buildTools, "apksigner"),
  zip: "zip",
  unzip: "unzip",
};
for (const tool of Object.values(tools)) {
  if (tool.includes("/") && !existsSync(tool)) throw new Error(`missing tool ${tool}`);
}

const keystore = join(process.env.HOME ?? "", ".android", "debug.keystore");
if (!existsSync(keystore)) throw new Error(`missing keystore ${keystore}`);

const run: Runner = {
  run: async (command, args, options) => {
    const result = spawnSync(command, [...args], { encoding: "utf8", cwd: options?.cwd });
    return { code: result.status ?? -1, stdout: result.stdout ?? "", stderr: result.stderr ?? "", timedOut: false };
  },
};

function alignCheck(apk: string): { ok: boolean; offsets: string } {
  const check = spawnSync(tools.zipalign, ["-c", "-P", "16", "4", apk], { encoding: "utf8" });
  const verbose = spawnSync(tools.zipalign, ["-c", "-v", "4", apk], { encoding: "utf8" });
  const offsets = verbose.stdout
    .split("\n")
    .filter((line) => /lib\/.*\.so/.test(line))
    .map((line) => line.trim())
    .join("\n");
  return { ok: check.status === 0, offsets };
}

await mkdir(outDir, { recursive: true });
const breaking = await mkdtemp(join(tmpdir(), "tenun-bad-align-"));
try {
  // Control 1: the host APK as Gradle built it.
  const host = alignCheck(hostApk);
  console.log(`host APK, as built:          16K aligned = ${host.ok}`);
  console.log(host.offsets.replace(/^( *)/gm, "  "));

  // Control 2: the legacy flag the review flagged (alignment must break).
  const legacy = join(breaking, "legacy.apk");
  spawnSync(tools.zipalign, ["-f", "-p", "4", hostApk, legacy]);
  const broken = alignCheck(legacy);
  console.log(`after 'zipalign -f -p 4':    16K aligned = ${broken.ok}  (control: expected false)`);

  // The publish path under test.
  await publishInjectedApk({ run, tools, hostApk, bundlePath, outApk, keystore });
  const published = alignCheck(outApk);
  const size = (await stat(outApk)).size;
  console.log(`published by publishInjectedApk: 16K aligned = ${published.ok} (${size} bytes)`);
  console.log(published.offsets.replace(/^( *)/gm, "  "));

  const verified = spawnSync(tools.apksigner, ["verify", outApk], { encoding: "utf8" });
  console.log(`apksigner verify: exit ${verified.status}`);

  if (!host.ok) throw new Error("the Gradle host APK is not 16 KB aligned; probe is meaningless");
  if (broken.ok) throw new Error("control failed: legacy -p 4 still produced 16 KB alignment");
  if (!published.ok) throw new Error("published APK lost 16 KB alignment");
  if (verified.status !== 0) throw new Error("published APK does not verify");

  // The refusal path: a zipalign without `-P` must stop the publish before
  // anything is signed. Skipped when every installed build-tools is new enough.
  const withoutP = (zipalign: string): boolean => {
    const probe = spawnSync(zipalign, ["-c", "-P", "16", "4", hostApk], { encoding: "utf8" });
    return probe.status !== 0 && /invalid option|unknown flag|Usage:/i.test(probe.stdout + probe.stderr);
  };
  const legacyZipalign = versions.map((version) => join(sdk, "build-tools", version, "zipalign")).find(withoutP);
  let legacyRefused = "skipped";
  if (legacyZipalign) {
    const refusedOut = join(outDir, "refused.apk");
    const refusal = await publishInjectedApk({
      run,
      tools: { ...tools, zipalign: legacyZipalign },
      hostApk,
      bundlePath,
      outApk: refusedOut,
      keystore,
    }).then(
      () => undefined,
      (error: unknown) => error
    );
    if (!(refusal instanceof AndroidRunError) || refusal.code !== "TJ_ERR_RUN_TOOL") {
      throw new Error(`zipalign without -P was not refused: ${refusal instanceof Error ? refusal.message : "published"}`);
    }
    if (existsSync(refusedOut)) throw new Error("a zipalign without -P published an APK");
    legacyRefused = "true";
    console.log(`legacy refusal: ${legacyZipalign} refused with ${refusal.code}; nothing published`);
  } else {
    console.log("legacy refusal: SKIPPED (every installed zipalign has -P)");
  }

  await writeFile(
    join(outDir, "probe.txt"),
    `host16k=${host.ok}\nlegacy16k=${broken.ok}\npublished16k=${published.ok}\nsize=${size}\nverified=${verified.status}\nlegacyRefused=${legacyRefused}\n`
  );
  console.log(`PUBLISH PROBE PASS (host 16K, legacy breaks, publish keeps 16K, signature verifies; legacy refusal ${legacyRefused})`);
} finally {
  await rm(breaking, { recursive: true, force: true });
}
