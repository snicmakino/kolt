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

// The adapter is compiled against the bundled BTA API but loads whichever
// impl the project's `[kotlin] version` asks for (ADR 0022 §7). These run it
// against the soft-floor impl (2.3.0). Path-valued arguments are where the
// impl families diverge: structured keys are `List<Path>` from 2.5.0 and
// `String` / `Array<String>` before.
class BtaFloorImplCompatTest {

  private val btaImplJars: List<Path> = systemClasspath("kolt.ic.btaImplFloorClasspath")
  private val fixtureClasspath: List<Path> = systemClasspath("kolt.ic.fixtureFloorClasspath")

  @Test
  fun `cold compile with a classpath succeeds on the floor impl`() {
    val workRoot = Files.createTempDirectory("bta-floor-")
    val sourceFile =
      workRoot.resolve("Main.kt").also {
        it.writeText(
          """
          package fixture
          object Main {
              fun greeting(): String = listOf("hello").first()
          }
          """
            .trimIndent()
        )
      }
    val outputDir = workRoot.resolve("classes").apply { createDirectories() }
    val workingDir = workRoot.resolve("ic").resolve("main").apply { createDirectories() }

    val compiler =
      BtaIncrementalCompiler.create(btaImplJars, jvmTarget = "17").getOrElse {
        fail("failed to load BTA toolchain: $it")
      }

    compiler
      .compile(
        IcRequest(
          projectId = "floor-compat",
          projectRoot = workRoot,
          sources = listOf(sourceFile),
          classpath = fixtureClasspath,
          outputDir = outputDir,
          workingDir = workingDir,
        )
      )
      .getOrElse { err -> fail("expected success, got Err($err)") }

    val classFiles = outputDir.walk().filter { it.extension == "class" }.toList()
    assertTrue(
      classFiles.any { it.fileName.toString() == "Main.class" },
      "expected fixture.Main.class in output: $classFiles",
    )
    val bytes = Files.readAllBytes(outputDir.resolve("fixture/Main.class"))
    assertEquals(61, ((bytes[6].toInt() and 255) shl 8) or (bytes[7].toInt() and 255))
  }

  @Test
  fun `test-scope compile sees main internals through friend paths on the floor impl`() {
    val workRoot = Files.createTempDirectory("bta-floor-friend-")
    val compiler =
      BtaIncrementalCompiler.create(btaImplJars).getOrElse {
        fail("failed to load BTA toolchain: $it")
      }

    val mainSource =
      workRoot.resolve("Lib.kt").also {
        it.writeText("package fixture\ninternal object Lib { fun secret(): Int = 42 }\n")
      }
    val mainOut = workRoot.resolve("classes-main").apply { createDirectories() }
    compiler
      .compile(
        IcRequest(
          projectId = "floor-friend",
          projectRoot = workRoot,
          sources = listOf(mainSource),
          classpath = fixtureClasspath,
          outputDir = mainOut,
          workingDir = workRoot.resolve("ic").resolve("main").apply { createDirectories() },
        )
      )
      .getOrElse { err -> fail("main compile: expected success, got Err($err)") }

    val testSource =
      workRoot.resolve("LibTest.kt").also {
        it.writeText("package fixture\nfun useSecret(): Int = Lib.secret()\n")
      }
    val testOut = workRoot.resolve("classes-test").apply { createDirectories() }
    compiler
      .compile(
        IcRequest(
          projectId = "floor-friend",
          projectRoot = workRoot,
          sources = listOf(testSource),
          classpath = fixtureClasspath + listOf(mainOut),
          outputDir = testOut,
          workingDir = workRoot.resolve("ic").resolve("test").apply { createDirectories() },
          friendPaths = listOf(mainOut),
        )
      )
      .getOrElse { err -> fail("test compile: expected success, got Err($err)") }

    assertTrue(testOut.walk().any { it.fileName.toString() == "LibTestKt.class" })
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
