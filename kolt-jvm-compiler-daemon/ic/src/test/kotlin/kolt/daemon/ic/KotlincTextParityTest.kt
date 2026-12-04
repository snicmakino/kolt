package kolt.daemon.ic

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

// The subprocess path prints kotlinc's own CLI text; the daemon path must print the same.
// kotlinc here is the compiler entry point from the impl classpath, run in a child JVM whose
// working directory is the project root, as the subprocess backend runs it.
class KotlincTextParityTest {

  private val btaImplJars: List<Path> = systemClasspath("kolt.ic.btaImplClasspath")
  private val fixtureClasspath: List<Path> = systemClasspath("kolt.ic.fixtureClasspath")

  @Test
  fun `a compile error renders as kotlinc prints it`() {
    val root = project("src/E.kt" to "package p\n\nfun err(): Int = \"oops\"\n")

    val expected = kotlincStderr(root)
    val err =
      compiler().compile(request(root)).getError() ?: fail("expected a compile error, got success")

    assertTrue(err is IcError.CompilationFailed, "expected CompilationFailed, got $err")
    assertEquals(expected, normalized(err.messages.joinToString("\n")))
  }

  @Test
  fun `a warning on a successful compile renders as kotlinc prints it`() {
    val root =
      project("src/W.kt" to "package p\n\nfun warn(s: String): Int {\n    return s!!.length\n}\n")

    val expected = kotlincStderr(root)
    val response =
      compiler().compile(request(root)).getOrElse { fail("expected success, got Err($it)") }

    assertEquals(expected, normalized(response.messages.joinToString("\n")))
  }

  private fun project(vararg files: Pair<String, String>): Path {
    val root = Files.createTempDirectory("kotlinc-parity-")
    for ((rel, text) in files) {
      root.resolve(rel).also { it.parent.createDirectories() }.writeText(text)
    }
    return root
  }

  private fun sources(root: Path): List<Path> =
    Files.walk(root.resolve("src")).use { s ->
      s.filter { it.toString().endsWith(".kt") }.sorted().toList()
    }

  private fun compiler(): BtaIncrementalCompiler =
    BtaIncrementalCompiler.create(btaImplJars).getOrElse {
      fail("failed to load BTA toolchain: $it")
    }

  private fun request(root: Path): IcRequest =
    IcRequest(
      projectId = "kotlinc-parity",
      projectRoot = root,
      sources = sources(root),
      classpath = fixtureClasspath,
      outputDir = root.resolve("build/classes").apply { createDirectories() },
      workingDir = root.resolve("ic/main").apply { createDirectories() },
    )

  private fun kotlincStderr(root: Path): String {
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    val arguments =
      listOf(
        "-no-stdlib",
        "-no-reflect",
        "-cp",
        fixtureClasspath.joinToString(File.pathSeparator),
        "-d",
        root.resolve("kotlinc-out").toString(),
      ) + sources(root).map { it.toString() }
    val jvm =
      compilerOutput(
        root,
        listOf(
          java,
          "--enable-native-access=ALL-UNNAMED",
          "--sun-misc-unsafe-memory-access=allow",
          "-cp",
          btaImplJars.joinToString(File.pathSeparator),
          "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        ) + arguments,
      )
    System.getProperty("kolt.ic.nativeImageCompiler")?.let { image ->
      val native = compilerOutput(root, listOf(image) + arguments)
      assertEquals(jvm.first, native.first, "image exit code differs from JVM launcher")
      assertEquals(jvm.second, native.second, "image diagnostics differ from JVM launcher")
    }
    return jvm.second
  }

  private fun compilerOutput(root: Path, command: List<String>): Pair<Int, String> {
    val stderrFile = root.resolve("kotlinc.stderr")
    val process =
      ProcessBuilder(command)
        .apply {
          environment()["JAVA_HOME"] = System.getProperty("java.home")
          environment()["NO_COLOR"] = "1"
        }
        .directory(root.toFile())
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(stderrFile.toFile())
        .start()
    if (!process.waitFor(120, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      fail("kotlinc did not finish within 120 s")
    }
    return process.exitValue() to normalized(Files.readString(stderrFile))
  }

  // kotlinc ends lines with the platform separator; the comparison is per line.
  private fun normalized(text: String): String = text.replace("\r\n", "\n").trimEnd('\n')

  private fun systemClasspath(key: String): List<Path> {
    val raw =
      System.getProperty(key)
        ?: error(
          "$key system property not set — check kolt-jvm-compiler-daemon/kolt.toml [test.sys_props]"
        )
    return raw.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
  }
}
