package kolt.cli

const val EXIT_SUCCESS = 0
const val EXIT_BUILD_ERROR = 1
const val EXIT_CONFIG_ERROR = 2
const val EXIT_DEPENDENCY_ERROR = 3
const val EXIT_TEST_ERROR = 4
const val EXIT_FORMAT_ERROR = 5
const val EXIT_LOCK_TIMEOUT = 6
const val EXIT_TOOL_ERROR = 7
const val EXIT_PUBLISH_ERROR = 8
// EX_USAGE from sysexits.h: command was used incorrectly (bad flag value,
// missing argument).
const val EXIT_USAGE_ERROR = 64
const val EXIT_COMMAND_NOT_FOUND = 127
