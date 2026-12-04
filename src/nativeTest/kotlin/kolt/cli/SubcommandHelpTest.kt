package kolt.cli

import kotlin.test.Test
import kotlin.test.assertEquals

class SubcommandHelpTest {

  @Test
  fun publishHelpPrintsUsageBeforePublishing() {
    assertEquals("usage: kolt publish", subcommandUsage(listOf("publish", "--help")))
  }

  @Test
  fun cleanHelpPrintsUsageBeforeDeletingArtifacts() {
    assertEquals("usage: kolt clean", subcommandUsage(listOf("clean", "--help")))
  }

  @Test
  fun remainingCommandsThatIgnoredHelpPrintUsageBeforeTheirActions() {
    val cases =
      listOf(
        listOf("fetch", "--help") to "usage: kolt fetch",
        listOf("update", "-h") to "usage: kolt update",
        listOf("tree", "--help") to "usage: kolt tree",
        listOf("toolchain", "install", "--help") to "usage: kolt toolchain install",
        listOf("toolchain", "list", "-h") to "usage: kolt toolchain list",
        listOf("daemon", "stop", "--help") to "usage: kolt daemon stop [--all]",
        listOf("daemon", "reap", "-h") to "usage: kolt daemon reap",
        listOf("fmt", "--help") to "usage: kolt fmt [--check]",
      )
    for ((args, usage) in cases) {
      assertEquals(usage, subcommandUsage(args))
    }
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
