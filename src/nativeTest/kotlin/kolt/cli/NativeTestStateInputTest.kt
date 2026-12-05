package kolt.cli

import com.github.michaelbull.result.getOrElse
import kolt.config.BuildTargetConfig
import kolt.infra.mkdirCompat
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.remove
import platform.posix.rmdir
import platform.posix.utimbuf
import platform.posix.utime

// The native test up-to-date check must key on the same test dirs the test
// compile reads: shared test_sources plus the active target's leaf (#598).
@OptIn(ExperimentalForeignApi::class)
class NativeTestStateInputTest {

  private lateinit var root: String
  private val sharedTest
    get() = "$root/test"

  private val activeLeafTest
    get() = "$root/linuxTest"

  private val nonActiveLeafTest
    get() = "$root/darwinTest"

  private fun splitConfig() =
    testConfig(
      target = "linuxX64",
      sources = listOf("$root/src"),
      testSources = listOf(sharedTest),
      targets =
        mapOf(
          "linuxX64" to
            BuildTargetConfig(sources = emptyList(), testSources = listOf(activeLeafTest)),
          "macosArm64" to
            BuildTargetConfig(sources = emptyList(), testSources = listOf(nonActiveLeafTest)),
        ),
    )

  private fun setup(sharedMtime: Long, activeLeafMtime: Long, nonActiveLeafMtime: Long) {
    root = createTestTempDir("kolt-native-test-state-")
    for (dir in listOf(sharedTest, activeLeafTest, nonActiveLeafTest)) {
      mkdirCompat(dir, 0b111_111_111u)
    }
    writeKt("$sharedTest/SharedTest.kt", sharedMtime)
    writeKt("$activeLeafTest/LinuxTest.kt", activeLeafMtime)
    writeKt("$nonActiveLeafTest/DarwinTest.kt", nonActiveLeafMtime)
  }

  @AfterTest
  fun cleanup() {
    remove("$sharedTest/SharedTest.kt")
    remove("$activeLeafTest/LinuxTest.kt")
    remove("$nonActiveLeafTest/DarwinTest.kt")
    rmdir(sharedTest)
    rmdir(activeLeafTest)
    rmdir(nonActiveLeafTest)
    rmdir(root)
  }

  @Test
  fun activeLeafTestChangeEntersTheState() {
    setup(sharedMtime = 1_000_000L, activeLeafMtime = 3_000_000L, nonActiveLeafMtime = 2_000_000L)

    val state = nativeTestBuildState(splitConfig(), "$root/missing.kexe", emptyList())

    assertEquals(3_000_000L, state.testSourcesNewestMtime)
  }

  @Test
  fun nonActiveLeafTestChangeStaysOutOfTheState() {
    setup(sharedMtime = 1_000_000L, activeLeafMtime = 2_000_000L, nonActiveLeafMtime = 9_000_000L)

    val state = nativeTestBuildState(splitConfig(), "$root/missing.kexe", emptyList())

    assertEquals(2_000_000L, state.testSourcesNewestMtime)
  }

  private fun writeKt(path: String, mtime: Long) {
    writeFileAsString(path, "// kt").getOrElse {}
    memScoped {
      val buf = alloc<utimbuf>()
      buf.actime = mtime
      buf.modtime = mtime
      utime(path, buf.ptr)
    }
  }
}
