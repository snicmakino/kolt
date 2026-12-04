package kolt.cli

import kotlin.test.Test
import kotlin.test.assertEquals

class SubcommandArgsTest {

  @Test
  fun buildRejectsUnknownFlagBeforeBuilding() {
    assertEquals(
      SubcommandArgError("--frobnicate", "usage: kolt build [--target <name>]"),
      validateSubcommandArgs(listOf("build", "--frobnicate")),
    )
  }

  @Test
  fun commandsThatPreviouslyIgnoredArgumentsRejectUnexpectedTokens() {
    val cases =
      listOf(
        listOf("check", "--typo"),
        listOf("run", "foo"),
        listOf("test", "--typo"),
        listOf("clean", "x"),
        listOf("fetch", "--typo"),
        listOf("publish", "--typo"),
        listOf("update", "--typo"),
        listOf("tree", "--typo"),
        listOf("fmt", "--typo"),
        listOf("toolchain", "install", "--typo"),
        listOf("toolchain", "list", "--typo"),
        listOf("daemon", "stop", "--typo"),
        listOf("daemon", "reap", "--typo"),
        listOf("version", "--typo"),
      )
    for (args in cases) {
      assertEquals(args.last(), validateSubcommandArgs(args)?.token, args.joinToString(" "))
    }
  }

  @Test
  fun koltLevelReleaseFlagAfterBuildStillPassesSubcommandValidation() {
    val args = parseKoltArgs(listOf("build", "--release")).filteredArgs
    assertEquals(null, validateSubcommandArgs(args))
  }

  @Test
  fun testRunnerArgumentsAfterSeparatorBypassSubcommandValidation() {
    val args = parseKoltArgs(listOf("test", "--", "--anything")).filteredArgs
    assertEquals(null, validateSubcommandArgs(args))
  }

  @Test
  fun existingCommandSpecificFlagsAndToolArgumentsRemainAccepted() {
    val cases =
      listOf(
        listOf("build", "--target", "jvm"),
        listOf("test", "--target=linuxX64"),
        listOf("fmt", "--check"),
        listOf("daemon", "stop", "--all"),
        listOf("tool", "run", "custom", "--anything"),
      )
    for (args in cases) {
      assertEquals(null, validateSubcommandArgs(args), args.joinToString(" "))
    }
  }
}
