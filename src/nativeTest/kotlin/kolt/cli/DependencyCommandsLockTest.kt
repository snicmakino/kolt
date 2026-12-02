@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package kolt.cli

import kolt.concurrency.ProjectLock
import kolt.infra.testfixture.setTestEnvironment
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

// Sanity check that DependencyCommands carries its own private
// `parseLockTimeoutMs` env parser (tasks.md 3.2 explicitly disallows
// shared abstraction with BuildCommands). The full 7-case env-parse
// matrix is covered by BuildCommandsLockTimeoutEnvTest; here we only
// verify the symbol exists and the happy path agrees, so a future
// accidental re-import from BuildCommands would still leave this test
// passing while the 7-case suite continues to gate the parser shape.
class DependencyCommandsLockTimeoutEnvTest {

  private val envVar = "KOLT_LOCK_TIMEOUT_MS"

  @AfterTest
  fun cleanup() {
    setTestEnvironment(envVar)
  }

  @Test
  fun unsetReturnsDefault() {
    setTestEnvironment(envVar)
    assertEquals(ProjectLock.DEFAULT_TIMEOUT_MS, parseDependencyLockTimeoutMs())
  }

  @Test
  fun positiveValueIsAccepted() {
    setTestEnvironment(envVar, "200")
    assertEquals(200L, parseDependencyLockTimeoutMs())
  }
}
