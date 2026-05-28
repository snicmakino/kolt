package kolt.cli

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.NATIVE_TARGETS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TargetFlagTest {

  @Test
  fun parsesSplitForm() {
    val result =
      parseTargetFlag(listOf("--target", "macosArm64")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertEquals("macosArm64", result.targetOverride)
    assertEquals(emptyList(), result.remainingArgs)
  }

  @Test
  fun parsesEqualsForm() {
    val result =
      parseTargetFlag(listOf("--target=macosArm64")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertEquals("macosArm64", result.targetOverride)
    assertEquals(emptyList(), result.remainingArgs)
  }

  @Test
  fun emptyArgsYieldsNoOverride() {
    val result = parseTargetFlag(emptyList()).getOrElse { error("expected Ok, got Err: $it") }
    assertNull(result.targetOverride)
    assertEquals(emptyList(), result.remainingArgs)
  }

  @Test
  fun noTargetFlagLeavesRemainingArgsUntouched() {
    val result =
      parseTargetFlag(listOf("--other", "foo")).getOrElse { error("expected Ok, got Err: $it") }
    assertNull(result.targetOverride)
    assertEquals(listOf("--other", "foo"), result.remainingArgs)
  }

  @Test
  fun preservesOtherArgsOrderAroundTarget() {
    val result =
      parseTargetFlag(listOf("a", "--target", "macosArm64", "b")).getOrElse {
        error("expected Ok, got Err: $it")
      }
    assertEquals("macosArm64", result.targetOverride)
    assertEquals(listOf("a", "b"), result.remainingArgs)
  }

  @Test
  fun jvmIsAcceptedAsTarget() {
    val result =
      parseTargetFlag(listOf("--target", "jvm")).getOrElse { error("expected Ok, got Err: $it") }
    assertEquals("jvm", result.targetOverride)
  }

  @Test
  fun rejectsUnknownTargetValue() {
    val err = parseTargetFlag(listOf("--target", "linuxX46")).getError()
    assertTrue(err is TargetFlagError.UnknownTarget, "got $err")
    val unknown = err as TargetFlagError.UnknownTarget
    assertEquals("linuxX46", unknown.value)
    // accepted should contain every NATIVE_TARGETS member plus "jvm".
    assertEquals((NATIVE_TARGETS + "jvm").sorted(), unknown.accepted)
  }

  @Test
  fun rejectsMissingValueAtEnd() {
    val err = parseTargetFlag(listOf("--target")).getError()
    assertTrue(err is TargetFlagError.MissingValue, "got $err")
  }

  @Test
  fun rejectsMissingValueWhenNextTokenIsFlag() {
    val err = parseTargetFlag(listOf("--target", "--ktest_logger=SILENT")).getError()
    assertTrue(err is TargetFlagError.MissingValue, "got $err")
  }

  @Test
  fun rejectsEmptyValueAfterEquals() {
    val err = parseTargetFlag(listOf("--target=")).getError()
    assertTrue(err is TargetFlagError.MissingValue, "got $err")
  }

  @Test
  fun rejectsDuplicateTargetFlags() {
    val err = parseTargetFlag(listOf("--target", "macosArm64", "--target=linuxX64")).getError()
    assertTrue(err is TargetFlagError.Duplicate, "got $err")
    val dup = err as TargetFlagError.Duplicate
    assertEquals("macosArm64", dup.first)
    assertEquals("linuxX64", dup.second)
  }
}
