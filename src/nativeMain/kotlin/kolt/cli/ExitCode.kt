package kolt.cli

const val EXIT_SUCCESS = 0
const val EXIT_BUILD_ERROR = 1
// Configuration and project environment failures, not argument parsing (ADR 0001 §5).
const val EXIT_CONFIG_ERROR = 2
const val EXIT_DEPENDENCY_ERROR = 3
const val EXIT_TEST_ERROR = 4
const val EXIT_FORMAT_ERROR = 5
const val EXIT_LOCK_TIMEOUT = 6
const val EXIT_TOOL_ERROR = 7
const val EXIT_PUBLISH_ERROR = 8
// ADR 0001 §5: unknown flags, stray or missing arguments, invalid values and conflicts.
const val EXIT_USAGE_ERROR = 64
// Unknown command names at any nesting level; flag-shaped tokens use 64.
const val EXIT_COMMAND_NOT_FOUND = 127

internal fun unknownCommandExitCode(token: String): Int =
  if (token.startsWith("-")) EXIT_USAGE_ERROR else EXIT_COMMAND_NOT_FOUND
