package kolt.daemon.ic

import com.github.michaelbull.result.getOrElse
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.fail

// One icRoot serves daemons running different BTA impls (ADR 0022 §7), and
// snapshot files are impl-format-specific. Both compiles below see the same
// classpath jars, so an unpartitioned cache hands the second impl the first
// impl's files.
class BtaSnapshotCacheImplIsolationTest {

  private val bundledImplJars: List<Path> = systemClasspath("kolt.ic.btaImplClasspath")
  private val floorImplJars: List<Path> = systemClasspath("kolt.ic.btaImplFloorClasspath")
  // The floor stdlib: its metadata is readable by both compilers.
  private val sharedClasspath: List<Path> = systemClasspath("kolt.ic.fixtureFloorClasspath")

  @Test
  fun `two impl versions sharing cache directories both compile the same classpath`() {
    val root = Files.createTempDirectory("bta-cache-isolation-")
    val classpathSnapshotsDir = root.resolve("classpath-snapshots")
    val shrunkSnapshotsDir = root.resolve("shrunk-snapshots")

    for ((label, implJars) in listOf("bundled" to bundledImplJars, "floor" to floorImplJars)) {
      val workRoot = root.resolve(label).apply { createDirectories() }
      val source =
        workRoot.resolve("Main.kt").also {
          it.writeText("package fixture\nobject Main { fun one(): Int = listOf(1).first() }\n")
        }
      val compiler =
        BtaIncrementalCompiler.create(
            btaImplJars = implJars,
            classpathSnapshotsDir = classpathSnapshotsDir,
            shrunkSnapshotsDir = shrunkSnapshotsDir,
          )
          .getOrElse { fail("$label: failed to load BTA toolchain: $it") }
      compiler
        .compile(
          IcRequest(
            projectId = "cache-isolation-$label",
            projectRoot = workRoot,
            sources = listOf(source),
            classpath = sharedClasspath,
            outputDir = workRoot.resolve("classes").apply { createDirectories() },
            workingDir = workRoot.resolve("ic").resolve("main").apply { createDirectories() },
          )
        )
        .getOrElse { err -> fail("$label: expected success, got Err($err)") }
    }
  }

  private fun systemClasspath(key: String): List<Path> {
    val raw =
      System.getProperty(key)
        ?: error(
          "$key system property not set — check kolt-jvm-compiler-daemon/kolt.toml [test.sys_props]"
        )
    return raw.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
  }
}
