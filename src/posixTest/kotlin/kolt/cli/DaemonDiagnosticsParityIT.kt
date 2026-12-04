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
import kotlin.test.assertFalse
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

// Runs the built kolt.kexe on one project through the subprocess path and the daemon path and
// compares what each prints. Gated on KOLT_DAEMON_JAR (a built daemon thin jar), like
// MultiShapeDaemonTestCoverageIT.
class DaemonDiagnosticsParityIT {

  private val createdDirs = mutableListOf<String>()

  @AfterTest
  fun cleanup() {
    for (dir in createdDirs) {
      if (fileExists(dir)) removeDirectoryRecursive(dir)
    }
    createdDirs.clear()
  }

  @Test
  fun warningOnSuccessfulBuildIsPrintedOnceAndAsTheSubprocessPathPrintsIt() {
    val daemonJar = getenv(PARITY_GATE_ENV)?.toKString()
    if (daemonJar.isNullOrEmpty()) {
      eprintln("DaemonDiagnosticsParityIT: skipped (set $PARITY_GATE_ENV to a daemon thin jar)")
      return
    }
    val kolt = locateKoltKexe()
    val fixture = createTempDir("kolt-it-diag-parity-")
    writeFileAsString("$fixture/kolt.toml", PARITY_TOML).getOrElse { error("write kolt.toml") }
    executeCommand(listOf("mkdir", "-p", "$fixture/src")).getOrElse { error("mkdir src: $it") }
    writeFileAsString("$fixture/src/W.kt", PARITY_WARNING_SOURCE).getOrElse { error("write W.kt") }

    val script =
      """
        set -u
        cd "$fixture"
        "$kolt" build --no-daemon > sub.stdout 2> sub.stderr
        echo ${PARITY_D}? > sub.exit
        rm -rf build
        "$kolt" build > daemon.stdout 2> daemon.stderr
        echo ${PARITY_D}? > daemon.exit
        "$kolt" daemon stop > /dev/null 2>&1 || true
        """
        .trimIndent()
    executeCommand(listOf("bash", "-c", script), extraEnv = mapOf(PARITY_GATE_ENV to daemonJar))
      .getOrElse { error("harness bash failed: $it") }

    assertEquals("0", read(fixture, "sub.exit").trim(), read(fixture, "sub.stderr"))
    assertEquals("0", read(fixture, "daemon.exit").trim(), read(fixture, "daemon.stderr"))
    val daemonStderr = read(fixture, "daemon.stderr")
    assertFalse("falling back" in daemonStderr, "daemon path fell back: $daemonStderr")
    assertEquals(diagnosticLines(read(fixture, "sub.stderr")), diagnosticLines(daemonStderr))
    assertEquals(1, daemonStderr.lines().count { "warning: unnecessary non-null assertion" in it })
  }

  private fun diagnosticLines(stderr: String): List<String> =
    stderr.lines().filter { it.isNotEmpty() && it !in PARITY_PROGRESS_LINES }

  private fun read(dir: String, name: String): String =
    readFileAsString("$dir/$name").getOrElse { error("missing $dir/$name") }

  private fun locateKoltKexe(): String {
    val cwd = memScoped {
      val buf = allocArray<ByteVar>(PATH_MAX)
      getcwd(buf, PATH_MAX.toULong())?.toKString()
    } ?: error("DaemonDiagnosticsParityIT: getcwd() failed")
    val candidates =
      listOf(
        "$cwd/build/debug/linuxX64/kolt.kexe",
        "$cwd/build/release/linuxX64/kolt.kexe",
        "$cwd/build/debug/kolt.kexe",
        "$cwd/build/release/kolt.kexe",
      )
    return candidates.firstOrNull { fileExists(it) }
      ?: error("DaemonDiagnosticsParityIT: kolt.kexe not built; looked under $candidates")
  }

  private fun createTempDir(prefix: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    buf.usePinned { pinned ->
      val path = mkdtemp(pinned.addressOf(0))?.toKString() ?: error("mkdtemp failed")
      createdDirs.add(path)
      return path
    }
  }
}

private const val PARITY_GATE_ENV = "KOLT_DAEMON_JAR"

private const val PARITY_D = "$"

private val PARITY_PROGRESS_LINES =
  setOf("resolving dependencies...", "starting compiler daemon...")

private val PARITY_TOML =
  """
    name = "diag-parity"
    version = "0.0.1"
    kind = "lib"

    [kotlin]
    version = "2.5.0"

    [build]
    target = "jvm"
    jvm_target = "21"
    sources = ["src"]
    """
    .trimIndent()

private val PARITY_WARNING_SOURCE =
  """
    package parity

    fun warn(s: String): Int {
        return s!!.length
    }
    """
    .trimIndent() + "\n"
