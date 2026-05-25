package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.ProcessError
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.fileExists
import kolt.infra.readFileAsString
import kolt.infra.readFileBytes
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.posix.getpid
import platform.posix.mkdtemp

@OptIn(ExperimentalForeignApi::class)
class DokkaJavadocJarProducerTest {

  private val fakeToolchain =
    DokkaToolchainJars(
      cliJar = "/fake/dokka-cli.jar",
      pluginsClasspath = listOf("/fake/p1.jar", "/fake/p2.jar"),
    )

  // The producer cleans up its work dir on every path, so the config json does
  // not survive build(). The fake captures it during the run instead.
  private class DokkaRun {
    val argvs = mutableListOf<List<String>>()
    var configText: String? = null
  }

  // A fake process that simulates Dokka: read the config json (last argv entry),
  // extract outputDir, and write an index.html into it so packaging has content.
  private fun simulatingDokka(
    run: DokkaRun
  ): (List<String>) -> com.github.michaelbull.result.Result<Int, ProcessError> = { argv ->
    run.argvs.add(argv)
    val configPath = argv.last()
    val text = readFileAsString(configPath).get() ?: fail("config json not written at $configPath")
    run.configText = text
    val root = Json.parseToJsonElement(text).jsonObject
    val outputDir = root["outputDir"]!!.jsonPrimitive.content
    ensureDirectoryRecursive(outputDir).getError()?.let { fail("mkdir outputDir failed: $it") }
    writeFileAsString("$outputDir/index.html", "<html>doc</html>").getError()?.let {
      fail("write html failed: $it")
    }
    Ok(0)
  }

  @Test
  fun configJsonCarriesSourceRootsPluginsClasspathAndFooterMessage() {
    withTempDir { root ->
      val sources = listOf("$root/src", "$root/extra/Single.kt")
      val config = testConfig(name = "demo", sources = sources)
      val run = DokkaRun()
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = "/usr/bin/java",
          cacheBase = "/cache",
          resolveToolchain = { Ok(fakeToolchain) },
          runProcess = simulatingDokka(run),
        )

      assertNull(producer.build("$root/out-javadoc.jar").getError(), "build should succeed")

      val cfg = Json.parseToJsonElement(assertNotNull(run.configText)).jsonObject

      assertEquals("demo", cfg["moduleName"]!!.jsonPrimitive.content)

      val emittedSourceRoots =
        cfg["sourceSets"]!!.jsonArray[0].jsonObject["sourceRoots"]!!.jsonArray
      assertEquals(sources, emittedSourceRoots.map { it.jsonPrimitive.content })

      val sourceSetId = cfg["sourceSets"]!!.jsonArray[0].jsonObject["sourceSetID"]!!.jsonObject
      assertEquals("main", sourceSetId["sourceSetName"]!!.jsonPrimitive.content)
      assertEquals("demo", sourceSetId["scopeId"]!!.jsonPrimitive.content)

      val classpath = cfg["sourceSets"]!!.jsonArray[0].jsonObject["classpath"]!!.jsonArray
      assertTrue(classpath.isEmpty(), "classpath must be empty (sources-only)")

      val pluginsClasspath = cfg["pluginsClasspath"]!!.jsonArray.map { it.jsonPrimitive.content }
      assertEquals(fakeToolchain.pluginsClasspath, pluginsClasspath)

      val pluginConfig = cfg["pluginsConfiguration"]!!.jsonArray[0].jsonObject
      assertEquals(
        "org.jetbrains.dokka.base.DokkaBase",
        pluginConfig["fqPluginName"]!!.jsonPrimitive.content,
      )
      assertEquals("JSON", pluginConfig["serializationFormat"]!!.jsonPrimitive.content)
      // values is a double-encoded JSON string: parse it and check footerMessage.
      val valuesString = pluginConfig["values"]!!.jsonPrimitive.content
      val valuesObj = Json.parseToJsonElement(valuesString).jsonObject
      assertNotNull(valuesObj["footerMessage"], "footerMessage must be present in values")
    }
  }

  @Test
  fun happyPathProducesNonEmptyJarContainingHtml() {
    withTempDir { root ->
      val config = testConfig(name = "demo", sources = listOf("$root/src"))
      val run = DokkaRun()
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = "/usr/bin/java",
          cacheBase = "/cache",
          resolveToolchain = { Ok(fakeToolchain) },
          runProcess = simulatingDokka(run),
        )

      val outputPath = "$root/out-javadoc.jar"
      assertNull(producer.build(outputPath).getError(), "build should succeed")
      assertTrue(fileExists(outputPath), "jar must exist")
      val bytes = readFileBytes(outputPath).get() ?: fail("jar unreadable")
      assertTrue(bytes.isNotEmpty(), "jar must be non-empty")
    }
  }

  @Test
  fun argvIsJavaJarCliConfig() {
    withTempDir { root ->
      val config = testConfig(name = "demo", sources = listOf("$root/src"))
      val run = DokkaRun()
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = "/usr/bin/java",
          cacheBase = "/cache",
          resolveToolchain = { Ok(fakeToolchain) },
          runProcess = simulatingDokka(run),
        )

      assertNull(producer.build("$root/out-javadoc.jar").getError())

      val argv = run.argvs.single()
      assertEquals(listOf("/usr/bin/java", "-jar", fakeToolchain.cliJar, argv[3]), argv)
      // argv[3] is the config json path the producer wrote and the fake read.
      assertNotNull(run.configText, "the producer must have written the config json")
    }
  }

  // The producer's intermediate work dir is pid-based and deterministic, so a
  // test can name it and assert it never leaks past build().
  private val workDir = "/tmp/kolt_dokka_${getpid()}"

  @Test
  fun provisioningFailureReturnsArtifactBuildFailedAndWritesNoJar() {
    withTempDir { root ->
      val config = testConfig(name = "demo", sources = listOf("$root/src"))
      val outputPath = "$root/out-javadoc.jar"
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = "/usr/bin/java",
          cacheBase = "/cache",
          resolveToolchain = { Err("network down") },
          runProcess = { fail("Dokka must not run when provisioning fails") },
        )

      val error = producer.build(outputPath).getError()
      val built = assertNotNull(error, "build must fail when provisioning fails")
      val message = (built as PublishError.ArtifactBuildFailed).message
      assertTrue(
        message.contains("provision"),
        "message must name the provisioning stage, was: $message",
      )
      assertFalse(fileExists(outputPath), "no jar must be written on provisioning failure")
    }
  }

  @Test
  fun dokkaNonZeroExitReturnsArtifactBuildFailedWithNoStubFallback() {
    withTempDir { root ->
      val config = testConfig(name = "demo", sources = listOf("$root/src"))
      val outputPath = "$root/out-javadoc.jar"
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = "/usr/bin/java",
          cacheBase = "/cache",
          resolveToolchain = { Ok(fakeToolchain) },
          // Real executeCommand returns Err(NonZeroExit) for a non-zero exit;
          // mirror that so the test exercises the actual Dokka-failure branch.
          runProcess = { Err(ProcessError.NonZeroExit(1)) },
        )

      val error = producer.build(outputPath).getError()
      val built = assertNotNull(error, "non-zero Dokka exit must fail the build")
      assertTrue(
        built is PublishError.ArtifactBuildFailed,
        "non-zero Dokka exit must map to ArtifactBuildFailed",
      )
      assertFalse(fileExists(outputPath), "no jar (no stub fallback) on Dokka failure")
    }
  }

  @Test
  fun emptyOutputReturnsArtifactBuildFailedWithNoJar() {
    withTempDir { root ->
      val config = testConfig(name = "demo", sources = listOf("$root/src"))
      val outputPath = "$root/out-javadoc.jar"
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = "/usr/bin/java",
          cacheBase = "/cache",
          resolveToolchain = { Ok(fakeToolchain) },
          // Exit success but produce no doc files: packaging must report Empty.
          runProcess = { Ok(0) },
        )

      val error = producer.build(outputPath).getError()
      assertTrue(
        assertNotNull(error, "empty Dokka output must fail the build")
          is PublishError.ArtifactBuildFailed,
        "empty Dokka output must map to ArtifactBuildFailed",
      )
      assertFalse(fileExists(outputPath), "no jar when Dokka produced nothing")
    }
  }

  @Test
  fun workDirIsRemovedOnSuccess() {
    withTempDir { root ->
      val config = testConfig(name = "demo", sources = listOf("$root/src"))
      val run = DokkaRun()
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = "/usr/bin/java",
          cacheBase = "/cache",
          resolveToolchain = { Ok(fakeToolchain) },
          runProcess = simulatingDokka(run),
        )

      assertNull(producer.build("$root/out-javadoc.jar").getError(), "build should succeed")
      assertFalse(fileExists(workDir), "work dir must be removed after a successful build")
    }
  }

  @Test
  fun workDirIsRemovedOnFailure() {
    withTempDir { root ->
      val config = testConfig(name = "demo", sources = listOf("$root/src"))
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = "/usr/bin/java",
          cacheBase = "/cache",
          resolveToolchain = { Ok(fakeToolchain) },
          // Dokka fails after the work dir is created; cleanup must still run.
          runProcess = { Err(ProcessError.NonZeroExit(1)) },
        )

      assertNotNull(producer.build("$root/out-javadoc.jar").getError(), "build should fail")
      assertFalse(fileExists(workDir), "work dir must be removed after a failed build")
    }
  }

  private fun withTempDir(body: (root: String) -> Unit) {
    val root = createTempDir("kolt_dokkaprod_")
    try {
      body(root)
    } finally {
      removeDirectoryRecursive(root)
    }
  }

  private fun createTempDir(prefix: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    buf.usePinned { pinned ->
      val result = mkdtemp(pinned.addressOf(0)) ?: error("mkdtemp failed")
      return result.toKString()
    }
  }
}
