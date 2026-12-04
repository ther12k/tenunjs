/**
 * `tenun` — the executable command surface.
 *
 * One dispatcher, one help text, and one exit-code contract shared by every
 * command (TN-106):
 *
 *   0  the command succeeded
 *   1  the command ran and failed; its diagnostic is on stderr
 *   2  usage error; nothing ran, and the diagnostic is on stderr
 *
 * The dispatcher's own output goes through the given streams; commands print
 * their own diagnostics with `console`. `main` takes argv and returns the
 * code and never touches the process, so the executable (`bin/tenun.ts`) and
 * the tests share it and the exit-code contract is tested as shipped.
 */

import { CLI_VERSION, commands, type CliCommand } from "./index";
import { EXIT_FAILURE, EXIT_OK, EXIT_USAGE } from "./exit-codes";

export { EXIT_FAILURE, EXIT_OK, EXIT_USAGE };

const commandColumn = Math.max(...Object.keys(commands).map((name) => name.length)) + 3;

/** Top-level help; the command list is rendered from the registry so it cannot drift. */
export const USAGE = [
  `tenun v${CLI_VERSION} — the TenunJS developer CLI`,
  "",
  "Usage: tenun <command> [options]",
  "",
  "Commands:",
  ...Object.values(commands).map(
    (command) => `  ${command.name.padEnd(commandColumn)}${command.description}`
  ),
  "",
  'Run "tenun run android --help" for the run options.',
  "",
  "Global options:",
  "  -h, --help     print this help",
  "  --version      print the CLI version",
  "",
  "Exit codes: 0 success · 1 command failed · 2 usage error",
].join("\n");

export interface CliIO {
  readonly stdout: (line: string) => void;
  readonly stderr: (line: string) => void;
}

const consoleIO: CliIO = {
  stdout: (line) => console.log(line),
  stderr: (line) => console.error(line),
};

const HELP = new Set(["-h", "--help", "help"]);

/**
 * Dispatch one invocation (`argv` excludes the executable) to its exit code.
 * `registry` is a seam for tests; the executable always uses the real one.
 */
export async function main(
  argv: readonly string[],
  io: CliIO = consoleIO,
  registry: Record<string, CliCommand> = commands
): Promise<number> {
  const [name, ...rest] = argv;
  if (name === undefined) {
    // Bare `tenun` asked for nothing: help, but on the error path.
    io.stderr(`a command is required\n\n${USAGE}`);
    return EXIT_USAGE;
  }
  if (HELP.has(name)) {
    io.stdout(USAGE);
    return EXIT_OK;
  }
  if (name === "--version") {
    io.stdout(`tenun v${CLI_VERSION}`);
    return EXIT_OK;
  }
  // Own properties only: `registry["constructor"]` would otherwise answer
  // with an inherited function and fail as a crash, not a usage error.
  const command = Object.hasOwn(registry, name) ? registry[name] : undefined;
  if (!command) {
    io.stderr(`unknown command "${name}"\n\n${USAGE}`);
    return EXIT_USAGE;
  }
  try {
    return await command.run(rest);
  } catch (error) {
    // No command owns this failure: keep the stack, because it is the only
    // evidence of where the CLI itself broke.
    io.stderr(error instanceof Error ? (error.stack ?? error.message) : String(error));
    return EXIT_FAILURE;
  }
}
