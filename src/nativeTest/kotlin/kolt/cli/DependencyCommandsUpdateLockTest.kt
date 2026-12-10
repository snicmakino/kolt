package kolt.cli

import kolt.resolve.LockEntry
import kolt.resolve.ResolvedDep
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class DependencyCommandsUpdateLockTest {

  private val curl =
    ResolvedDep(
      groupArtifact = "io.ktor:ktor-client-curl",
      version = "3.6.2",
      sha256 = "cinterop-sha",
      cachePath = "/cache/ktor-client-curl.klib",
    )
  private val ktlintPin =
    mapOf("ktlint" to mapOf("g:ktlint-cli" to LockEntry(version = "1.3.1", sha256 = "tool-sha")))

  // Catches: native `kolt update` persisting klib entries into kolt.lock that no build reads.
  @Test
  fun nativeUpdateWithoutToolsRemovesLockfile() {
    val config =
      testConfig(target = "linuxX64", dependencies = mapOf(curl.groupArtifact to "3.6.2"))

    val plan = planUpdateLockWrite(config, listOf(curl), emptyMap(), toolsBundles = emptyMap())

    assertEquals(UpdateLockWrite.Remove, plan)
  }

  // Catches: the native fix dropping [tools] pins, which `kolt tool run` reads on every target.
  @Test
  fun nativeUpdateWithToolsWritesToolPinsOnly() {
    val config =
      testConfig(target = "linuxX64", dependencies = mapOf(curl.groupArtifact to "3.6.2"))

    val plan = planUpdateLockWrite(config, listOf(curl), emptyMap(), toolsBundles = ktlintPin)

    val write = assertIs<UpdateLockWrite.Write>(plan)
    assertEquals(emptyMap(), write.lockfile.dependencies)
    assertEquals(ktlintPin, write.lockfile.toolsBundles)
  }

  // Catches: the native branch leaking into JVM and dropping JVM dependency pins.
  @Test
  fun jvmUpdateWritesDependencyPins() {
    val config = testConfig(dependencies = mapOf(curl.groupArtifact to "3.6.2"))

    val plan = planUpdateLockWrite(config, listOf(curl), emptyMap(), toolsBundles = emptyMap())

    val write = assertIs<UpdateLockWrite.Write>(plan)
    assertEquals(setOf(curl.groupArtifact), write.lockfile.dependencies.keys)
  }
}
