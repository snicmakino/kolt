package kolt.cli

import kotlin.test.Test
import kotlin.test.assertEquals

class SubcommandHelpTest {

  @Test
  fun testHelpPrintsTestUsage() {
    val args = parseKoltArgs(listOf("test", "--help")).filteredArgs

    assertEquals("usage: kolt test [--target <name>] [-- args...]", subcommandUsage(args))
  }

  @Test
  fun testRunnerHelpAfterSeparatorDoesNotPrintKoltHelp() {
    val args = parseKoltArgs(listOf("test", "--", "--help")).filteredArgs

    assertEquals(null, subcommandUsage(args))
  }

  @Test
  fun remainingBuildCommandsPrintTheirOwnUsage() {
    assertEquals("usage: kolt build [--target <name>]", subcommandUsage(listOf("build", "--help")))
    assertEquals("usage: kolt check", subcommandUsage(listOf("check", "-h")))
    assertEquals("usage: kolt run [-- args...]", subcommandUsage(listOf("run", "--help")))
    assertEquals(
      "usage: kolt test [--target <name>] [-- args...]",
      subcommandUsage(listOf("test", "-h")),
    )
  }

  @Test
  fun koltFlagsAlongsideHelpDoNotHideHelp() {
    val args =
      parseKoltArgs(
          listOf(
            "test",
            "--release",
            "--watch",
            "--no-daemon",
            "--no-color",
            "-Dkey=value",
            "--help",
          )
        )
        .filteredArgs

    assertEquals("usage: kolt test [--target <name>] [-- args...]", subcommandUsage(args))
  }

  @Test
  fun programHelpAfterSeparatorDoesNotPrintKoltHelp() {
    val args = parseKoltArgs(listOf("run", "--", "--help")).filteredArgs

    assertEquals(null, subcommandUsage(args))
  }
}
