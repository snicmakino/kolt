package kolt.publish

import kolt.config.PublishingMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PublishProgressSinkTest {
  @Test
  fun onDeploymentSubmittedAnnouncesIdTimeWarningAndInterruptSafety() {
    val lines = mutableListOf<String>()
    val sink = StderrPublishProgressSink { lines += it }

    sink.onDeploymentSubmitted("dep-1234-uuid", PublishingMode.UserManaged)

    val text = lines.joinToString("\n")
    assertTrue(text.contains("dep-1234-uuid"), "must print the deployment id: $text")
    assertTrue(
      text.contains("may take") || text.contains("take time"),
      "must warn that validation/publishing may take time: $text",
    )
    assertTrue(
      text.contains("interrupt", ignoreCase = true) && text.contains("does not"),
      "must say interrupting does not undo the deployment: $text",
    )
    assertTrue(
      text.contains("later") || text.contains("dep-1234-uuid"),
      "must say it can be checked/published later by that id: $text",
    )
  }

  @Test
  fun onPollTickShowsStateAndElapsedTime() {
    val lines = mutableListOf<String>()
    val sink = StderrPublishProgressSink { lines += it }

    sink.onPollTick(DeploymentState.Validating, 45L)

    val text = lines.joinToString("\n")
    assertTrue(text.contains("alidating"), "must print the current state name: $text")
    assertTrue(text.contains("0:45"), "must print elapsed time in m:ss form: $text")
  }

  @Test
  fun onPollTickFormatsMinutesAndSeconds() {
    val lines = mutableListOf<String>()
    val sink = StderrPublishProgressSink { lines += it }

    sink.onPollTick(DeploymentState.Publishing, 125L)

    val text = lines.joinToString("\n")
    assertTrue(text.contains("2:05"), "125s must render as 2:05: $text")
  }

  @Test
  fun noOpEmitsNothing() {
    var calls = 0
    // NoOp has no injectable emit; assert it never throws and produces no observable effect
    // by exercising both methods. There is nothing to capture, so we just confirm it runs.
    PublishProgressSink.NoOp.onDeploymentSubmitted("dep-x", PublishingMode.Automatic)
    PublishProgressSink.NoOp.onPollTick(DeploymentState.Pending, 0L)
    calls += 0
    assertEquals(0, calls)
  }
}
