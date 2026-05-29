package kolt.cli

import com.github.michaelbull.result.Ok
import kolt.build.Profile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WatchLoopTargetTest {

  // defaultWatchCommandRunner captures targetOverride in its closure so the
  // one-shot CLI intent survives every re-trigger of the watch loop and any
  // mid-watch kolt.toml edit. These tests drive the factory directly with
  // recording fakes so we assert real threading — not just compile-time
  // signature presence — without unblocking the real file watcher.

  @Test
  fun runnerThreadsTargetOverrideIntoBuildAction() {
    var captured: String? = "untouched"
    val runner =
      defaultWatchCommandRunner(
        profile = Profile.Debug,
        cliSysProps = emptyList(),
        targetOverride = "macosArm64",
        buildAction = { _, _, target ->
          captured = target
          Ok(Unit)
        },
      )
    runner("build", true, emptyList())
    assertEquals("macosArm64", captured)
  }

  @Test
  fun runnerThreadsTargetOverrideIntoTestAction() {
    var captured: String? = "untouched"
    val runner =
      defaultWatchCommandRunner(
        profile = Profile.Debug,
        cliSysProps = emptyList(),
        targetOverride = "linuxArm64",
        testAction = { _, _, _, _, target ->
          captured = target
          Ok(Unit)
        },
      )
    runner("test", true, emptyList())
    assertEquals("linuxArm64", captured)
  }

  @Test
  fun runnerPassesNullTargetOverrideThroughUnchanged() {
    var captured: String? = "untouched"
    val runner =
      defaultWatchCommandRunner(
        profile = Profile.Debug,
        cliSysProps = emptyList(),
        targetOverride = null,
        buildAction = { _, _, target ->
          captured = target
          Ok(Unit)
        },
      )
    runner("build", true, emptyList())
    assertNull(captured)
  }

  @Test
  fun runnerForwardsArgsAndCliSysPropsToTestAction() {
    var capturedArgs: List<String>? = null
    var capturedProps: List<Pair<String, String>>? = null
    val runner =
      defaultWatchCommandRunner(
        profile = Profile.Debug,
        cliSysProps = listOf("foo" to "bar"),
        targetOverride = "macosArm64",
        testAction = { args, _, _, props, _ ->
          capturedArgs = args
          capturedProps = props
          Ok(Unit)
        },
      )
    runner("test", true, listOf("--ktest_logger=SILENT"))
    assertEquals(listOf("--ktest_logger=SILENT"), capturedArgs)
    assertEquals(listOf("foo" to "bar"), capturedProps)
  }

  @Test
  fun runnerPreservesTargetOverrideAcrossRepeatedInvocations() {
    val captured = mutableListOf<String?>()
    val runner =
      defaultWatchCommandRunner(
        profile = Profile.Debug,
        cliSysProps = emptyList(),
        targetOverride = "macosArm64",
        buildAction = { _, _, target ->
          captured += target
          Ok(Unit)
        },
      )
    runner("build", true, emptyList())
    runner("build", true, emptyList())
    runner("build", true, emptyList())
    assertEquals(listOf<String?>("macosArm64", "macosArm64", "macosArm64"), captured)
  }
}
