@file:OptIn(kotlin.io.path.ExperimentalPathApi::class)

package kolt.daemon.ic

import com.github.michaelbull.result.getOrElse
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

class BtaConfigurationInputsTrackingTest {

  private val btaImplJars: List<Path> = systemClasspath("kolt.ic.btaImplClasspath")
  private val serializationPluginJars: List<Path> =
    systemClasspath("kolt.ic.serializationPluginClasspath")
  private val serializationRuntimeClasspath: List<Path> =
    systemClasspath("kolt.ic.serializationRuntimeClasspath")

  @Test
  fun `enabling a plugin between two compiles of unchanged sources recompiles with it`() {
    val workRoot = Files.createTempDirectory("bta-config-inputs-")
    val source =
      workRoot.resolve("Model.kt").also {
        it.writeText(
          "package fixture\n\nimport kotlinx.serialization.Serializable\n\n" +
            "@Serializable\ndata class Model(val x: Int)\n"
        )
      }
    val outputDir = workRoot.resolve("classes").apply { createDirectories() }
    val workingDir = workRoot.resolve("ic").resolve("main").apply { createDirectories() }
    val request =
      IcRequest(
        projectId = "config-inputs",
        projectRoot = workRoot,
        sources = listOf(source),
        classpath = serializationRuntimeClasspath,
        outputDir = outputDir,
        workingDir = workingDir,
      )

    BtaIncrementalCompiler.create(btaImplJars)
      .getOrElse { fail("failed to load BTA toolchain: $it") }
      .compile(request)
      .getOrElse { fail("compile without plugin: expected success, got Err($it)") }

    BtaIncrementalCompiler.create(
        btaImplJars,
        pluginJars = mapOf("serialization" to serializationPluginJars),
      )
      .getOrElse { fail("failed to load BTA toolchain: $it") }
      .compile(request)
      .getOrElse { fail("compile with plugin: expected success, got Err($it)") }

    val classNames = outputDir.walk().map { it.fileName.toString() }.toList()
    assertTrue(
      "Model\$\$serializer.class" in classNames,
      "plugin change must invalidate the previous output, got: $classNames",
    )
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
