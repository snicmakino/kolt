package kolt.cli

import com.github.michaelbull.result.getOrElse
import kolt.infra.eprintln
import kolt.infra.executeCommand
import kolt.infra.fileExists
import kolt.infra.readFileAsString
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kolt.tool.detectHostTarget
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.PATH_MAX
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.mkdtemp

// The fixture test SIGKILLs its parent `kolt test` while the tests run, then the
// next `kolt test` must run the tests again instead of reporting them up to date.
// A passing run filtered by runner arguments must not make the next unfiltered run
// up to date either.
// Gated behind KOLT_INTEGRATION=1: the fixtures pull JUnit, kotlin-stdlib and the
// Kotlin/Native toolchain.
class TestStateAfterKilledRunIT {

  private val createdDirs = mutableListOf<String>()

  @AfterTest
  fun cleanup() {
    for (dir in createdDirs) {
      if (fileExists(dir)) removeDirectoryRecursive(dir)
    }
    createdDirs.clear()
  }

  @Test
  fun jvmRunKilledDuringTestsIsNotUpToDate() {
    if (!enabled()) return
    assertRerunsAfterKilledRun(createFixture("kolt-it-killed-jvm-", JVM_TOML, JVM_TEST))
  }

  @Test
  fun nativeRunKilledDuringTestsIsNotUpToDate() {
    if (!enabled()) return
    assertRerunsAfterKilledRun(createFixture("kolt-it-killed-native-", nativeToml(hostTarget()), NATIVE_TEST))
  }

  @Test
  fun jvmFilteredPassDoesNotMakeUnfilteredRunUpToDate() {
    if (!enabled()) return
    assertUnfilteredRunRunsAfterFilteredPass(
      createFixture("kolt-it-filtered-jvm-", JVM_TOML, FILTER_TEST),
      "--select-class=PassTest",
    )
  }

  @Test
  fun nativeFilteredPassDoesNotMakeUnfilteredRunUpToDate() {
    if (!enabled()) return
    assertUnfilteredRunRunsAfterFilteredPass(
      createFixture("kolt-it-filtered-native-", nativeToml(hostTarget()), FILTER_TEST),
      "--ktest_filter=PassTest.*",
    )
  }

  private fun assertUnfilteredRunRunsAfterFilteredPass(fixture: String, filter: String) {
    val kolt = locateKoltKexe()
    val script =
      """
            set -u
            cd "$fixture"
            "$kolt" test -- '$filter' > t1.stdout 2> t1.stderr
            echo $D? > t1.exit
            "$kolt" test > t2.stdout 2> t2.stderr
            echo $D? > t2.exit
            """
        .trimIndent()
    executeCommand(listOf("bash", "-c", script)).getOrElse { err ->
      fail("harness bash failed: $err — script was:\n$script")
    }
    assertEquals(
      "0",
      read(fixture, "t1.exit").trim(),
      "filtered run must pass; stderr=${read(fixture, "t1.stderr")}",
    )
    val stdout2 = read(fixture, "t2.stdout")
    assertTrue(
      stdout2.contains("running tests...") && !stdout2.contains("tests are up to date"),
      "unfiltered run after a filtered pass must run the tests; stdout=$stdout2",
    )
    assertTrue(read(fixture, "t2.exit").trim() != "0", "unfiltered run must reach the failing test")
  }

  private fun assertRerunsAfterKilledRun(fixture: String) {
    val kolt = locateKoltKexe()
    val script =
      """
            set -u
            cd "$fixture"
            touch kill-parent
            "$kolt" test > t1.stdout 2> t1.stderr
            echo $D? > t1.exit
            rm -f kill-parent
            sleep 6
            "$kolt" test > t2.stdout 2> t2.stderr
            echo $D? > t2.exit
            "$kolt" test > t3.stdout 2> t3.stderr
            """
        .trimIndent()
    executeCommand(listOf("bash", "-c", script)).getOrElse { err ->
      fail("harness bash failed: $err — script was:\n$script")
    }
    val stdout1 = read(fixture, "t1.stdout")
    val stdout2 = read(fixture, "t2.stdout")
    val stderr2 = read(fixture, "t2.stderr")
    assertTrue(
      stdout1.contains("running tests...") && read(fixture, "t1.exit").trim() == "137",
      "first run must be killed while the tests run; stdout=$stdout1",
    )
    assertTrue(
      stdout2.contains("running tests...") && !stdout2.contains("tests are up to date"),
      "run after a killed run must run the tests; stdout=$stdout2 stderr=$stderr2",
    )
    assertEquals("0", read(fixture, "t2.exit").trim(), "rerun must pass; stderr=$stderr2")
    val stdout3 = read(fixture, "t3.stdout")
    assertTrue(
      stdout3.contains("tests are up to date") && !stdout3.contains("running tests..."),
      "unchanged run after a passing run must be up to date; stdout=$stdout3",
    )
  }

  private fun hostTarget(): String = detectHostTarget() ?: fail("no kolt target for this host")

  @OptIn(ExperimentalForeignApi::class)
  private fun locateKoltKexe(): String {
    val cwd = memScoped {
      val buf = allocArray<ByteVar>(PATH_MAX)
      getcwd(buf, PATH_MAX.toULong())?.toKString()
    } ?: fail("could not determine the working directory")
    val host = hostTarget()
    val candidates = listOf("$cwd/build/debug/$host/kolt.kexe", "$cwd/build/release/$host/kolt.kexe")
    return candidates.firstOrNull { fileExists(it) }
      ?: fail("KOLT_INTEGRATION=1 but kolt.kexe is not built. Looked under: $candidates")
  }

  @OptIn(ExperimentalForeignApi::class)
  private fun createFixture(prefix: String, toml: String, test: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    val dir = buf.usePinned { mkdtemp(it.addressOf(0))?.toKString() } ?: fail("mkdtemp failed")
    createdDirs.add(dir)
    executeCommand(listOf("mkdir", "-p", "$dir/src", "$dir/test")).getOrElse { fail("mkdir: $it") }
    writeFileAsString("$dir/kolt.toml", toml).getOrElse { fail("write kolt.toml: $it") }
    writeFileAsString("$dir/src/Main.kt", MAIN).getOrElse { fail("write Main.kt: $it") }
    writeFileAsString("$dir/test/KillTest.kt", test).getOrElse { fail("write KillTest.kt: $it") }
    return dir
  }

  private fun read(dir: String, name: String): String =
    readFileAsString("$dir/$name").getOrElse { "" }

  @OptIn(ExperimentalForeignApi::class)
  private fun enabled(): Boolean {
    val on = getenv("KOLT_INTEGRATION")?.toKString() == "1"
    if (!on && !skipNoticePrinted) {
      skipNoticePrinted = true
      eprintln("TestStateAfterKilledRunIT: skipped (set KOLT_INTEGRATION=1 and build kolt.kexe)")
    }
    return on
  }

  companion object {
    private const val D = "$"

    private var skipNoticePrinted = false

    private val JVM_TOML =
      """
            name = "killed-jvm-it"
            version = "0.0.1"
            kind = "app"

            [kotlin]
            version = "2.3.20"

            [build]
            target = "jvm"
            jvm_target = "21"
            main = "main"
            sources = ["src"]
            test_sources = ["test"]
            """
        .trimIndent()

    private fun nativeToml(target: String) =
      """
            name = "killed-native-it"
            version = "0.0.1"
            kind = "app"

            [kotlin]
            version = "2.3.20"

            [build]
            target = "$target"
            main = "main"
            sources = ["src"]
            test_sources = ["test"]
            """
        .trimIndent()

    private val MAIN =
      """
            fun main() {
                println("hello")
            }
            """
        .trimIndent()

    private val JVM_TEST =
      """
            import java.io.File
            import kotlin.test.Test

            class KillTest {
                @Test
                fun killsParentOnMarker() {
                    if (File("kill-parent").exists()) {
                        ProcessHandle.current().parent().ifPresent { it.destroyForcibly() }
                        Thread.sleep(5000)
                    }
                }
            }
            """
        .trimIndent()

    private val FILTER_TEST =
      """
            import kotlin.test.Test
            import kotlin.test.fail

            class PassTest {
                @Test
                fun passes() {}
            }

            class FailTest {
                @Test
                fun fails() {
                    fail("an unfiltered run must reach this test")
                }
            }
            """
        .trimIndent()

    private val NATIVE_TEST =
      """
            import kotlin.test.Test
            import kotlinx.cinterop.ExperimentalForeignApi
            import platform.posix.F_OK
            import platform.posix.SIGKILL
            import platform.posix.access
            import platform.posix.getppid
            import platform.posix.kill
            import platform.posix.sleep

            class KillTest {
                @OptIn(ExperimentalForeignApi::class)
                @Test
                fun killsParentOnMarker() {
                    if (access("kill-parent", F_OK) == 0) {
                        kill(getppid(), SIGKILL)
                        sleep(5u)
                    }
                }
            }
            """
        .trimIndent()
  }
}
