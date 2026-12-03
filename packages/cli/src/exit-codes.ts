/**
 * Process exit codes — the CLI's stable contract (TN-106). A leaf module so
 * the dispatcher and each command share the same numbers without an import
 * cycle.
 */
export const EXIT_OK = 0;
export const EXIT_FAILURE = 1;
export const EXIT_USAGE = 2;
