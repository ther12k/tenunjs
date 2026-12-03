import { mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

/**
 * A throwaway author project for the `tenun run android` tests: one
 * TSX screen module plus the node_modules layout an author's `bun install`
 * produces.
 */

export const screenEntry = `
import { defineScreen } from "@tenunjs/core";
import { Button, Column, Scaffold, Text } from "@tenunjs/widgets";

export const theme = { colors: { surface: "#101014", text: "#F2F2F7" } };

export default defineScreen({
  name: "RunSmoke",
  initialState: () => ({ count: 0 }),
  actions: {
    increment({ state }: { state: { count: number } }) { state.count += 1; },
  },
  view({ state, actions }) {
    return (
      <Scaffold>
        <Column padding="lg" gap="md">
          <Text variant="title">Run Command Smoke</Text>
          <Text>{state.count}</Text>
          <Button onPress={actions.increment}>Add</Button>
        </Column>
      </Scaffold>
    );
  },
});
`;

export const REPO_ROOT = join(import.meta.dir, "..", "..", "..");

/**
 * An author project's `bun install` result: node_modules/@tenunjs entries
 * resolving to the packages. Repo-local tests symlink them; an external
 * project gets the same shape from the published tarballs (the consumer
 * rehearsal proves that install path).
 */
export async function linkPackages(root: string): Promise<void> {
  const scope = join(root, "node_modules", "@tenunjs");
  await mkdir(scope, { recursive: true });
  for (const pkg of ["protocol", "jsx-runtime", "core", "widgets"]) {
    await symlink(join(REPO_ROOT, "packages", pkg), join(scope, pkg), "dir");
  }
}

/**
 * A project with `src/main.tsx` set to `entry` (the screen by default). It
 * lives in the OS temp directory: a fixture left inside the package tree by
 * an interrupted run would be picked up by tsc and the boundary scanner.
 */
export async function makeProject(entry: string = screenEntry): Promise<{ root: string; cleanup: () => Promise<void> }> {
  const root = await mkdtemp(join(tmpdir(), "tenun-run-project-"));
  await mkdir(join(root, "src"), { recursive: true });
  await linkPackages(root);
  await writeFile(join(root, "src", "main.tsx"), entry);
  return { root, cleanup: () => rm(root, { recursive: true, force: true }) };
}
