@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package kolt.cli

import com.github.michaelbull.result.getOrElse
import kolt.infra.eprintln
import kolt.infra.executeCommand
import kolt.infra.fileExists
import kolt.infra.readFileAsString
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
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

/**
 * Seam proof (ADR 0035 §1/§4, requirements 2.1/2.2, tasks.md task 4 DoD).
 *
 * Drives kolt's real two-stage native build (Stage 1 klib with `-Xmulti-platform` +
 * `-Xcommon-sources` → Stage 2 link) on a split linuxX64 fixture that puts an `expect fun` in the
 * common set and the `actual fun` in the linux leaf set, then runs the produced `.kexe` and asserts
 * its output. A second variant omits the `actual` and asserts the build fails with a diagnostic
 * (non-zero exit + konanc error on stderr), NOT a crash — proving R2.2's "missing actual →
 * diagnostic, no throw".
 *
 * Gated behind `KOLT_SEAM_IT=1` and the freshly-built `build/debug/kolt.kexe` because it shells out
 * to the current-repo binary (the installed `~/.local/bin/kolt` predates the `[build.targets.X]
 * sources` schema) and invokes real konanc — too slow for the default offline `kolt test`. Without
 * the env variable each case returns immediately. Same gating shape as `ConcurrentBuildIT` /
 * `BuildProfileIT`; the konanc toolchain comes from the user's provisioned `~/.kolt`.
 */
class PerTargetSeamIT {

  private val createdDirs = mutableListOf<String>()

  @AfterTest
  fun cleanup() {
    for (dir in createdDirs) {
      if (fileExists(dir)) {
        removeDirectoryRecursive(dir)
      }
    }
    createdDirs.clear()
  }

  // R2.1: common `expect fun platformName()` + linux leaf `actual` compiles
  // and links for linuxX64 through the real two-stage native build, and the
  // produced binary runs and prints the actual's value. This is the seam DoD:
  // the per-target source split + `-Xmulti-platform`/`-Xcommon-sources` wiring
  // resolves expect/actual within a single konanc compilation.
  @Test
  fun splitExpectActualBuildsRunsAndPrintsActualOutput() {
    if (!enabled()) return
    val kolt = locateKoltKexe() ?: return
    val fixture = createSplitFixture(withActual = true)
    val script =
      """
            set -u
            cd "$fixture"
            "$kolt" build > b.stdout 2> b.stderr
            echo $D? > b.exit
            ./build/debug/seam-it.kexe > run.stdout 2> run.stderr
            echo $D? > run.exit
            """
        .trimIndent()
    runHarness(script)

    val buildExit = readExit(fixture, "b.exit")
    val buildStderr = readOptional(fixture, "b.stderr") ?: ""
    assertEquals(0, buildExit, "split kolt build (linuxX64) must exit 0; stderr=$buildStderr")
    val kexe = "$fixture/build/debug/seam-it.kexe"
    assertTrue(fileExists(kexe), "two-stage native build must produce $kexe; stderr=$buildStderr")

    val runExit = readExit(fixture, "run.exit")
    val runStdout = readOptional(fixture, "run.stdout") ?: ""
    assertEquals(
      0,
      runExit,
      "produced binary must run cleanly; stderr=${readOptional(fixture, "run.stderr")}",
    )
    assertTrue(
      runStdout.contains(EXPECTED_OUTPUT),
      "binary must print the linux leaf's actual value '$EXPECTED_OUTPUT'; got stdout=$runStdout",
    )
  }

  // R2.2: a split project whose active leaf has no `actual` for a common
  // `expect` must FAIL the build with a konanc diagnostic — a returned non-
  // zero exit and an error on stderr — not an exception/crash. The non-zero
  // exit (not a signal/abort) plus a printed diagnostic proves kolt propagates
  // the compiler error through its Result-based path rather than throwing.
  @Test
  fun splitMissingActualFailsWithDiagnosticNotCrash() {
    if (!enabled()) return
    val kolt = locateKoltKexe() ?: return
    val fixture = createSplitFixture(withActual = false)
    val script =
      """
            set -u
            cd "$fixture"
            "$kolt" build > b.stdout 2> b.stderr
            echo $D? > b.exit
            """
        .trimIndent()
    runHarness(script)

    val buildExit = readExit(fixture, "b.exit")
    val buildStderr = readOptional(fixture, "b.stderr") ?: ""
    val buildStdout = readOptional(fixture, "b.stdout") ?: ""
    assertNotEquals(
      0,
      buildExit,
      "missing-actual split build must fail; stdout=$buildStdout stderr=$buildStderr",
    )
    // A genuine konanc diagnostic exits with a small positive code via kolt's
    // EXIT_BUILD_ERROR path. A crash/abort would surface as 128+signal (e.g.
    // 134 SIGABRT, 139 SIGSEGV); assert we are clearly below that band so a
    // future regression that lets an exception escape is caught here.
    assertTrue(
      buildExit in 1..127,
      "missing-actual must be a reported build error, not a crash/signal exit; exit=$buildExit " +
        "stdout=$buildStdout stderr=$buildStderr",
    )
    assertTrue(
      buildStderr.contains("error") ||
        buildStderr.contains("expect") ||
        buildStderr.contains("actual"),
      "missing-actual build must surface a compiler diagnostic on stderr; got: $buildStderr",
    )
  }

  // The IT needs a kolt-built `kolt.kexe`; `kolt test` does not produce it on
  // its own. When missing we surface a clear error rather than silently
  // passing — the env gate already guarded the "do not run" path, so an
  // opted-in run really should have the binary.
  private fun locateKoltKexe(): String? {
    val cwd =
      currentWorkingDir()
        ?: error("KOLT_SEAM_IT=1 but cannot determine the current working directory")
    val candidates = listOf("$cwd/build/debug/kolt.kexe", "$cwd/build/release/kolt.kexe")
    val found = candidates.firstOrNull { fileExists(it) }
    if (found == null) {
      error(
        "KOLT_SEAM_IT=1 but kolt.kexe is not built. Run `kolt build` first. " +
          "Looked under: $candidates"
      )
    }
    return found
  }

  private fun createSplitFixture(withActual: Boolean): String {
    val dir = createTempDir("kolt-it-seam-")
    writeFileAsString("$dir/kolt.toml", FIXTURE_TOML).getOrElse { error("write kolt.toml: $it") }
    val commonDir = "$dir/src/commonMain/kotlin"
    val linuxDir = "$dir/src/linuxMain/kotlin"
    executeCommand(listOf("mkdir", "-p", commonDir)).getOrElse { error("mkdir commonMain: $it") }
    executeCommand(listOf("mkdir", "-p", linuxDir)).getOrElse { error("mkdir linuxMain: $it") }
    // Common set: `expect` declaration + the `main` that calls it. The expect
    // lives in the common module so the active leaf's `actual` is what resolves
    // it under `-Xmulti-platform`.
    writeFileAsString("$commonDir/Main.kt", COMMON_MAIN).getOrElse { error("write Main.kt: $it") }
    // Leaf set: the linux `actual`. Omitting it leaves the common `expect`
    // unresolved, which konanc must report (R2.2). The leaf dir is still
    // declared in kolt.toml either way, so `isPlatformSplit` holds.
    if (withActual) {
      writeFileAsString("$linuxDir/Actual.kt", LINUX_ACTUAL).getOrElse {
        error("write Actual.kt: $it")
      }
    } else {
      // A non-expect source keeps the leaf dir non-empty so the split is real
      // but the `expect platformName()` stays unactualised.
      writeFileAsString("$linuxDir/Filler.kt", LINUX_FILLER).getOrElse {
        error("write Filler.kt: $it")
      }
    }
    return dir
  }

  private fun createTempDir(prefix: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    buf.usePinned { pinned ->
      val result = mkdtemp(pinned.addressOf(0)) ?: error("mkdtemp failed")
      val path = result.toKString()
      createdDirs.add(path)
      return path
    }
  }

  private fun currentWorkingDir(): String? = memScoped {
    val buf = allocArray<ByteVar>(PATH_MAX)
    getcwd(buf, PATH_MAX.toULong())?.toKString()
  }

  private fun runHarness(script: String) {
    executeCommand(listOf("bash", "-c", script)).getOrElse { err ->
      error("harness bash failed: $err — script was:\n$script")
    }
  }

  private fun readExit(dir: String, name: String): Int {
    val raw =
      readFileAsString("$dir/$name").getOrElse {
        error("missing $dir/$name — harness did not record an exit code")
      }
    return raw.trim().toIntOrNull() ?: error("could not parse exit code from $dir/$name: '$raw'")
  }

  private fun readOptional(dir: String, name: String): String? {
    val path = "$dir/$name"
    if (!fileExists(path)) return null
    return readFileAsString(path).getOrElse {
      return null
    }
  }

  private fun enabled(): Boolean {
    val on = getenv("KOLT_SEAM_IT")?.toKString() == "1"
    if (!on && !skipNoticePrinted) {
      skipNoticePrinted = true
      eprintln("PerTargetSeamIT: skipped (set KOLT_SEAM_IT=1 and run `kolt build` to enable)")
    }
    return on
  }

  companion object {
    // Single literal "$" token for the bash heredoc raw strings; Kotlin would
    // otherwise interpret `$?` as a template lookup.
    private const val D = "$"

    private var skipNoticePrinted = false

    private const val EXPECTED_OUTPUT = "platform=linuxX64"

    private val FIXTURE_TOML =
      """
            name = "seam-it"
            version = "0.0.1"
            kind = "app"

            [kotlin]
            version = "$FIXTURE_KOTLIN_VERSION"

            [build]
            target = "linuxX64"
            main = "main"
            sources = ["src/commonMain/kotlin"]
            test_sources = []

            [build.targets.linuxX64]
            sources = ["src/linuxMain/kotlin"]
            """
        .trimIndent()

    private val COMMON_MAIN =
      """
            expect fun platformName(): String

            fun main() {
                println("platform=" + platformName())
            }
            """
        .trimIndent()

    private val LINUX_ACTUAL =
      """
            actual fun platformName(): String = "linuxX64"
            """
        .trimIndent()

    private val LINUX_FILLER =
      """
            fun unrelatedLinuxHelper(): Int = 1
            """
        .trimIndent()
  }
}
