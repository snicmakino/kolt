package kolt.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TargetResolutionTest {

  @Test
  fun explicitOverrideBypassesPolicyForTest() {
    val result =
      resolveEffectiveTarget(
        configTarget = "linuxX64",
        override = "macosArm64",
        command = TargetCommand.Test,
        hostTarget = "macosArm64",
      )
    assertEquals("macosArm64", result.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun explicitOverrideBypassesPolicyForBuild() {
    val result =
      resolveEffectiveTarget(
        configTarget = "linuxX64",
        override = "macosArm64",
        command = TargetCommand.Build,
        hostTarget = "linuxX64",
      )
    assertEquals("macosArm64", result.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun buildCommandNeverSwitchesEvenWhenHostDiffers() {
    val result =
      resolveEffectiveTarget(
        configTarget = "linuxX64",
        override = null,
        command = TargetCommand.Build,
        hostTarget = "macosArm64",
      )
    assertEquals("linuxX64", result.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun jvmTargetIsHostCompatibleForTest() {
    val result =
      resolveEffectiveTarget(
        configTarget = "jvm",
        override = null,
        command = TargetCommand.Test,
        hostTarget = "linuxX64",
      )
    assertEquals("jvm", result.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun unknownHostFallsBackToConfigWithWarning() {
    val result =
      resolveEffectiveTarget(
        configTarget = "linuxX64",
        override = null,
        command = TargetCommand.Test,
        hostTarget = null,
      )
    assertEquals("linuxX64", result.target)
    assertNull(result.noticeText)
    val warning = assertNotNull(result.warningText)
    assertTrue(warning.isNotEmpty())
    assertTrue(
      "linuxX64" in warning,
      "warning should mention configured target so user can identify fallback: $warning",
    )
  }

  @Test
  fun testCommandKeepsConfigWhenHostMatches() {
    val result =
      resolveEffectiveTarget(
        configTarget = "linuxX64",
        override = null,
        command = TargetCommand.Test,
        hostTarget = "linuxX64",
      )
    assertEquals("linuxX64", result.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun testCommandSwitchesOnHostIncompatibleConfigWithNotice() {
    val result =
      resolveEffectiveTarget(
        configTarget = "linuxX64",
        override = null,
        command = TargetCommand.Test,
        hostTarget = "macosArm64",
      )
    assertEquals("macosArm64", result.target)
    assertNull(result.warningText)
    val notice = assertNotNull(result.noticeText)
    assertTrue(notice.isNotEmpty())
    assertTrue(
      "macosArm64" in notice,
      "notice should mention the host target now in effect: $notice",
    )
    assertTrue(
      "linuxX64" in notice,
      "notice should mention the configured target so users can debug: $notice",
    )
  }

  @Test
  fun noticeAndWarningTextAreSingleLine() {
    val notice =
      resolveEffectiveTarget(
          configTarget = "linuxX64",
          override = null,
          command = TargetCommand.Test,
          hostTarget = "macosArm64",
        )
        .noticeText
    val warning =
      resolveEffectiveTarget(
          configTarget = "linuxX64",
          override = null,
          command = TargetCommand.Test,
          hostTarget = null,
        )
        .warningText
    assertNotNull(notice)
    assertNotNull(warning)
    assertFalse('\n' in notice, "notice should be one line, got: $notice")
    assertFalse('\n' in warning, "warning should be one line, got: $warning")
  }

  @Test
  fun noticeAndWarningTextAvoidDaemonCanarySubstrings() {
    // Avoid collisions with existing daemon canary greps in CI / tests, which
    // look for these exact substrings on kolt stderr.
    val forbidden =
      listOf(
        "starting compiler daemon",
        "starting native compiler daemon",
        "falling back to subprocess",
      )
    val notice =
      resolveEffectiveTarget(
          configTarget = "linuxX64",
          override = null,
          command = TargetCommand.Test,
          hostTarget = "macosArm64",
        )
        .noticeText
    val warning =
      resolveEffectiveTarget(
          configTarget = "linuxX64",
          override = null,
          command = TargetCommand.Test,
          hostTarget = null,
        )
        .warningText
    assertNotNull(notice)
    assertNotNull(warning)
    for (substr in forbidden) {
      assertFalse(substr in notice, "notice must not contain '$substr': $notice")
      assertFalse(substr in warning, "warning must not contain '$substr': $warning")
    }
  }
}
