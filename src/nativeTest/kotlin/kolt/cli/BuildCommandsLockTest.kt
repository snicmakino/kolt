@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package kolt.cli

import kolt.concurrency.ProjectLock
import kolt.infra.testfixture.setTestEnvironment
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BuildCommandsLockTimeoutEnvTest {

  private val envVar = "KOLT_LOCK_TIMEOUT_MS"

  @AfterTest
  fun cleanup() {
    setTestEnvironment(envVar)
  }

  @Test
  fun unsetReturnsDefault() {
    setTestEnvironment(envVar)
    assertEquals(ProjectLock.DEFAULT_TIMEOUT_MS, parseLockTimeoutMs())
  }

  @Test
  fun emptyStringReturnsDefault() {
    setTestEnvironment(envVar, "")
    assertEquals(ProjectLock.DEFAULT_TIMEOUT_MS, parseLockTimeoutMs())
  }

  @Test
  fun nonNumericReturnsDefault() {
    setTestEnvironment(envVar, "abc")
    assertEquals(ProjectLock.DEFAULT_TIMEOUT_MS, parseLockTimeoutMs())
  }

  @Test
  fun negativeReturnsDefault() {
    setTestEnvironment(envVar, "-5")
    assertEquals(ProjectLock.DEFAULT_TIMEOUT_MS, parseLockTimeoutMs())
  }

  @Test
  fun zeroIsAccepted() {
    setTestEnvironment(envVar, "0")
    assertEquals(0L, parseLockTimeoutMs())
  }

  @Test
  fun positiveValueIsAccepted() {
    setTestEnvironment(envVar, "200")
    assertEquals(200L, parseLockTimeoutMs())
  }

  @Test
  fun defaultMagnitudeReturnsThirtySeconds() {
    setTestEnvironment(envVar, "30000")
    assertEquals(30_000L, parseLockTimeoutMs())
  }
}
