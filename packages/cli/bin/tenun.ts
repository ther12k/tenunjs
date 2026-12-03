#!/usr/bin/env bun
/** The `tenun` executable (the package's "bin"): argv → exit code. */
import { main } from "../src/cli";

process.exit(await main(process.argv.slice(2)));
