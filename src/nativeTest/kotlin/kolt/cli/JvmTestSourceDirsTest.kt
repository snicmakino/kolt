package kolt.cli

import kolt.config.BuildTargetConfig
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals

// The JVM test compile and its up-to-date check must read the shared
// test_sources plus the active target's leaf, like the native path (#611).
class JvmTestSourceDirsTest {

  @Test
  fun activeLeafJoinsTheSharedTestSourcesAndOtherLeavesStayOut() {
    val config =
      testConfig(
        target = "jvm",
        testSources = listOf("test"),
        targets =
          mapOf(
            "jvm" to BuildTargetConfig(sources = emptyList(), testSources = listOf("jvmTest")),
            "linuxX64" to
              BuildTargetConfig(sources = emptyList(), testSources = listOf("linuxTest")),
          ),
      )

    assertEquals(listOf("test", "jvmTest"), jvmTestSourceDirs(config, exists = { true }))
  }
}
