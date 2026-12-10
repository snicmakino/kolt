package kolt.cli

import com.github.michaelbull.result.getError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScaffoldTest {

  @Test
  fun newTargetMacosX64IsRejectedNamingKotlin250Removal() {
    val error = assertNotNull(parseInitArgs(listOf("myapp", "--target", "macosX64")).getError())
    assertTrue("macosX64" in error, "missing target in: $error")
    assertTrue("Kotlin 2.5.0" in error, "missing removal reason in: $error")
  }

  @Test
  fun unsetDefaultBranchPointsTargetHeadAtMain() {
    assertEquals(
      listOf("git", "-C", "probe", "symbolic-ref", "HEAD", "refs/heads/main"),
      initialBranchCommand("probe", defaultBranchConfigured = false),
    )
  }

  @Test
  fun configuredDefaultBranchLeavesGitsChoiceAlone() {
    assertNull(initialBranchCommand("probe", defaultBranchConfigured = true))
  }
}
