package kolt.cli

import com.github.michaelbull.result.getError
import kotlin.test.Test
import kotlin.test.assertEquals

class UsageErrorsTest {
  @Test
  fun unknownNestedCommandsReturnCommandNotFound() {
    val args = listOf("bogus")
    val exits =
      listOf(
        "cache" to doCache(args).getError(),
        "toolchain" to doToolchain(args).getError(),
        "daemon" to doDaemon(args).getError(),
        "tool" to doTool(args).getError(),
        "self" to doSelf(args).getError(),
      )
    for ((command, exit) in exits) assertEquals(EXIT_COMMAND_NOT_FOUND, exit, command)
  }
}
