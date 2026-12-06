@file:OptIn(kotlin.io.path.ExperimentalPathApi::class)

package kolt.daemon.ic

import com.github.michaelbull.result.getOrElse
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.extension
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

// Pins output preservation across main/test compiles (ADR 0019 §5).
// The legacy 2.3.0 impl rejects snapshot operations without GRANULARITY, so
// #644's forced full compile must also protect a shared workingDir when
// snapshots are unavailable; the old cross-scope wipe is no longer expected.
class BtaInputsCacheCrossScopeTest {

  private val btaImplJars: List<Path> = systemClasspath("kolt.ic.btaImplOldClasspath")
  private val fixtureClasspath: List<Path> = systemClasspath("kolt.ic.fixtureOldClasspath")

  @Test
  fun `per-scope workingDir keeps main outputDir intact after a test compile`() {
    val fixture = setupFixture(prefix = "bta-cross-scope-positive-")
    val mainOutput = fixture.workRoot.resolve("classes").apply { createDirectories() }
    val testOutput = fixture.workRoot.resolve("test-classes").apply { createDirectories() }
    val projectStateDir = fixture.workRoot.resolve("ic").apply { createDirectories() }
    val mainWorking = projectStateDir.resolve("main").apply { createDirectories() }
    val testWorking = projectStateDir.resolve("test").apply { createDirectories() }

    val compiler = newCompiler()

    compiler
      .compile(
        IcRequest(
          projectId = "cross-scope-positive",
          projectRoot = fixture.workRoot,
          sources = listOf(fixture.mainSource),
          classpath = fixtureClasspath,
          outputDir = mainOutput,
          workingDir = mainWorking,
        )
      )
      .getOrElse { fail("main compile failed: $it") }

    val mainClassFilesBefore = relativeClassFiles(mainOutput)
    assertTrue(
      mainClassFilesBefore.isNotEmpty(),
      "main compile must produce class files; got: $mainClassFilesBefore",
    )

    compiler
      .compile(
        IcRequest(
          projectId = "cross-scope-positive",
          projectRoot = fixture.workRoot,
          sources = listOf(fixture.testSource),
          classpath = fixtureClasspath + listOf(mainOutput),
          outputDir = testOutput,
          workingDir = testWorking,
        )
      )
      .getOrElse { fail("test compile failed: $it") }

    val mainClassFilesAfter = relativeClassFiles(mainOutput)
    assertEquals(
      mainClassFilesBefore.toSet(),
      mainClassFilesAfter.toSet(),
      "main outputDir's class files must survive a per-scope test compile",
    )
  }

  @Test
  fun `snapshot failure forces a full compile that preserves outputs with a shared workingDir`() {
    val fixture = setupFixture(prefix = "bta-cross-scope-negative-")
    val mainOutput = fixture.workRoot.resolve("classes").apply { createDirectories() }
    val testOutput = fixture.workRoot.resolve("test-classes").apply { createDirectories() }
    val sharedWorking = fixture.workRoot.resolve("ic-shared").apply { createDirectories() }

    val compiler = newCompiler()

    compiler
      .compile(
        IcRequest(
          projectId = "cross-scope-negative",
          projectRoot = fixture.workRoot,
          sources = listOf(fixture.mainSource),
          classpath = fixtureClasspath,
          outputDir = mainOutput,
          workingDir = sharedWorking,
        )
      )
      .getOrElse { fail("main compile failed: $it") }

    val mainClassFilesBefore = relativeClassFiles(mainOutput)
    assertTrue(
      mainClassFilesBefore.isNotEmpty(),
      "main compile must produce class files; got: $mainClassFilesBefore",
    )

    // Seed testOutput with a placeholder .class so the IC-desync guard
    // (BtaIncrementalCompiler.executeCompile) stays a no-op here. The guard
    // clears stale IC state when the request's outputDir holds no classes;
    // this test isolates snapshot-failure recovery with a shared workingDir and
    // must not also trip the empty-output recovery, which would cold-compile
    // and mask the BTA wipe it is meant to reproduce.
    Files.createFile(testOutput.resolve("_Seed.class"))

    val testResult =
      compiler.compile(
        IcRequest(
          projectId = "cross-scope-negative",
          projectRoot = fixture.workRoot,
          sources = listOf(fixture.testSource),
          classpath = fixtureClasspath + listOf(mainOutput),
          outputDir = testOutput,
          workingDir = sharedWorking,
        )
      )

    val mainClassFilesAfter = relativeClassFiles(mainOutput)
    assertTrue(testResult.isOk, "test compile must recover from missing snapshots: $testResult")
    assertEquals(
      mainClassFilesBefore.toSet(),
      mainClassFilesAfter.toSet(),
      "forced full compilation must preserve the main output after snapshot failure",
    )
  }

  private data class Fixture(val workRoot: Path, val mainSource: Path, val testSource: Path)

  private fun setupFixture(prefix: String): Fixture {
    val workRoot = Files.createTempDirectory(prefix)
    val mainSource =
      workRoot.resolve("Main.kt").apply {
        writeText(
          """
                package fixture
                object Main {
                    fun greeting(): String = "hello"
                }
                """
            .trimIndent()
        )
      }
    val testSource =
      workRoot.resolve("MainTest.kt").apply {
        writeText(
          """
                package fixture
                fun usesMain(): String = Main.greeting()
                """
            .trimIndent()
        )
      }
    return Fixture(workRoot, mainSource, testSource)
  }

  private fun newCompiler(): IncrementalCompiler =
    BtaIncrementalCompiler.create(btaImplJars).getOrElse {
      fail("failed to load BTA toolchain: $it")
    }

  private fun relativeClassFiles(dir: Path): List<String> =
    dir.walk().filter { it.extension == "class" }.map { dir.relativize(it).toString() }.toList()

  private fun systemClasspath(key: String): List<Path> {
    val raw =
      System.getProperty(key)
        ?: error(
          "$key system property not set — check kolt-jvm-compiler-daemon/kolt.toml [test.sys_props]"
        )
    return raw.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
  }
}
