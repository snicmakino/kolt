package kolt.cli

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MainTargetDispatchTest {

  // The dispatch helper slices argv into the pre-`--` block (where --target
  // lives) and the testArgs passthrough block (after `--`), then routes the
  // pre-block through parseTargetFlag. Tests exercise this helper directly
  // so we never have to invoke `main` and trigger exitProcess.

  @Test
  fun extractTargetFromBuildArgvWithNoFlag() {
    val result =
      extractTargetFlagFromSubcommand(listOf("build")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertNull(result.targetOverride)
    assertNull(result.testArgs)
  }

  @Test
  fun extractTargetFromBuildArgvWithSplitForm() {
    val result =
      extractTargetFlagFromSubcommand(listOf("build", "--target", "macosArm64")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertEquals("macosArm64", result.targetOverride)
  }

  @Test
  fun extractTargetFromBuildArgvWithEqualsForm() {
    val result =
      extractTargetFlagFromSubcommand(listOf("build", "--target=linuxX64")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertEquals("linuxX64", result.targetOverride)
  }

  @Test
  fun extractTargetFromTestArgvWithPassthrough() {
    val result =
      extractTargetFlagFromSubcommand(
          listOf("test", "--target", "macosArm64", "--", "--ktest_logger=SILENT")
        )
        .getOrElse { error("expected Ok, got Err: $it") }
    assertEquals("macosArm64", result.targetOverride)
    val testArgs = assertNotNull(result.testArgs)
    assertEquals(listOf("--ktest_logger=SILENT"), testArgs)
  }

  @Test
  fun extractTargetFromTestArgvWithEmptyPassthroughBlock() {
    val result =
      extractTargetFlagFromSubcommand(listOf("test", "--target", "macosArm64", "--")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertEquals("macosArm64", result.targetOverride)
    val testArgs = assertNotNull(result.testArgs)
    assertEquals(emptyList(), testArgs)
  }

  @Test
  fun extractTargetFromTestWithoutDoubleDashHasNullTestArgs() {
    // When the caller did not pass `--`, testArgs is null so the caller
    // can distinguish "no passthrough block was given" from "an empty
    // passthrough block was given".
    val result =
      extractTargetFlagFromSubcommand(listOf("test", "--target", "linuxX64")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertEquals("linuxX64", result.targetOverride)
    assertNull(result.testArgs)
  }

  @Test
  fun extractTargetReportsUnknownTargetError() {
    val err = extractTargetFlagFromSubcommand(listOf("build", "--target", "linuxX46")).getError()
    assertTrue(err is TargetFlagError.UnknownTarget, "got $err")
    val unknown = err as TargetFlagError.UnknownTarget
    assertEquals("linuxX46", unknown.value)
  }

  @Test
  fun macosX64OverrideRendersKotlin250Removal() {
    val err =
      extractTargetFlagFromSubcommand(listOf("build", "--target", "macosX64")).getError()
        ?: error("expected Err for --target macosX64")
    val rendered = renderTargetFlagError(err)
    val text = rendered.headline + " " + (rendered.hint ?: "")
    assertTrue("macosX64" in text, "missing target in: $text")
    assertTrue("Kotlin 2.5.0" in text, "missing removal reason in: $text")
  }

  @Test
  fun extractTargetReportsMissingValueError() {
    val err = extractTargetFlagFromSubcommand(listOf("build", "--target")).getError()
    assertTrue(err is TargetFlagError.MissingValue, "got $err")
  }

  @Test
  fun extractTargetIgnoresTargetFlagInsidePassthrough() {
    // `--target` after `--` belongs to the test runner (or app, if test ever
    // grows passthrough semantics that include flags). It must not be
    // interpreted as a kolt-level override.
    val result =
      extractTargetFlagFromSubcommand(listOf("test", "--", "--target", "linuxX46")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertNull(result.targetOverride)
    val testArgs = assertNotNull(result.testArgs)
    assertEquals(listOf("--target", "linuxX46"), testArgs)
  }

  // Diagnostic rendering: the headline and hint shape the stderr message the
  // user sees when `kolt build --target linuxX46` (and friends) is rejected.

  @Test
  fun rendersUnknownTargetWithAcceptedValuesHint() {
    val rendered =
      renderTargetFlagError(
        TargetFlagError.UnknownTarget("linuxX46", listOf("jvm", "linuxArm64", "linuxX64"))
      )
    assertTrue("linuxX46" in rendered.headline, "expected value in headline: ${rendered.headline}")
    val hint = assertNotNull(rendered.hint)
    assertTrue("linuxX64" in hint, "expected accepted list in hint: $hint")
    assertTrue("jvm" in hint, "expected jvm in hint: $hint")
  }

  @Test
  fun rendersMissingValueWithoutHint() {
    val rendered = renderTargetFlagError(TargetFlagError.MissingValue)
    assertTrue(
      "--target" in rendered.headline && "value" in rendered.headline,
      "expected value-required headline: ${rendered.headline}",
    )
  }

  @Test
  fun rendersDuplicateWithBothValues() {
    val rendered = renderTargetFlagError(TargetFlagError.Duplicate("macosArm64", "linuxX64"))
    assertTrue(
      "macosArm64" in rendered.headline,
      "expected first in headline: ${rendered.headline}",
    )
    assertTrue("linuxX64" in rendered.headline, "expected second in headline: ${rendered.headline}")
  }
}
