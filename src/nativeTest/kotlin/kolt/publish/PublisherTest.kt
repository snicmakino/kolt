package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.config.PublishAuthSpec
import kolt.config.PublishSection
import kolt.config.RepositoryAuth
import kolt.infra.UploadError
import kolt.infra.testfixture.setTestEnvironment
import kolt.infra.testfixture.testTempRoot
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.remove

private const val JAR_NAME = "my-app-0.1.0.jar"
private const val POM_NAME = "my-app-0.1.0.pom"
private const val SOURCES_NAME = "my-app-0.1.0-sources.jar"

private fun section(
  repository: String = "https://repo.example.com/maven",
  sources: Boolean = false,
) =
  PublishSection(
    group = "com.example",
    repository = repository,
    auth = PublishAuthSpec.Bearer("PUBLISH_TOKEN"),
    pom = kolt.config.PomMetadata(),
    sources = sources,
  )

// Records every uploadFile call and replays a scripted Result per call so the
// default suite exercises ordering / classification / partial-upload without
// real libcurl or sockets (which fork-hang the suite, see Implementation Notes).
private class StubUploader(private val responses: List<Result<Unit, UploadError>>) {
  data class Call(val url: String, val filePath: String, val headers: Map<String, String>?)

  val calls = mutableListOf<Call>()

  fun upload(
    url: String,
    filePath: String,
    headers: Map<String, String>?,
  ): Result<Unit, UploadError> {
    val index = calls.size
    calls.add(Call(url, filePath, headers))
    return responses[index]
  }

  // Convenience: all uploads succeed.
  companion object {
    fun allOk(): StubUploader = StubUploader(List(6) { Ok(Unit) })
  }
}

@OptIn(ExperimentalForeignApi::class)
class PublisherTest {

  private val jarPath = "$testTempRoot/kolt_publisher_test_my-app-0.1.0.jar"

  private fun writeJar() {
    assertNotNull(writeFileAsString(jarPath, "jar-bytes").get())
  }

  @AfterTest
  fun cleanup() {
    remove(jarPath)
    setTestEnvironment("PUBLISH_TOKEN")
    setTestEnvironment("PUBLISH_PASSWORD")
  }

  // ---- resolvePublishAuth ----

  @Test
  fun envUnsetYieldsEnvMissing() {
    setTestEnvironment("PUBLISH_TOKEN")
    val err = resolvePublishAuth(PublishAuthSpec.Bearer("PUBLISH_TOKEN")).getError()
    assertEquals(PublishError.EnvMissing("PUBLISH_TOKEN"), err)
  }

  @Test
  fun envEmptyYieldsEnvMissing() {
    setTestEnvironment("PUBLISH_TOKEN", "")
    val err = resolvePublishAuth(PublishAuthSpec.Bearer("PUBLISH_TOKEN")).getError()
    assertEquals(PublishError.EnvMissing("PUBLISH_TOKEN"), err)
  }

  @Test
  fun envWhitespaceYieldsEnvMissing() {
    setTestEnvironment("PUBLISH_TOKEN", "   \t  ")
    val err = resolvePublishAuth(PublishAuthSpec.Bearer("PUBLISH_TOKEN")).getError()
    assertEquals(PublishError.EnvMissing("PUBLISH_TOKEN"), err)
  }

  @Test
  fun bearerResolvesToRepositoryAuthBearer() {
    setTestEnvironment("PUBLISH_TOKEN", "tok-123")
    val auth = resolvePublishAuth(PublishAuthSpec.Bearer("PUBLISH_TOKEN")).get()
    assertEquals(RepositoryAuth.Bearer("tok-123"), auth)
  }

  @Test
  fun basicResolvesToRepositoryAuthBasic() {
    setTestEnvironment("PUBLISH_PASSWORD", "pw-456")
    val auth = resolvePublishAuth(PublishAuthSpec.Basic("owner", "PUBLISH_PASSWORD")).get()
    assertEquals(RepositoryAuth.Basic("owner", "pw-456"), auth)
  }

  // ---- publish: ordering + layout ----

  @Test
  fun uploadsInJarFirstPomLastOrder() {
    writeJar()
    val stub = StubUploader.allOk()
    val report =
      publish(jarPath, testConfig(), section(), RepositoryAuth.Bearer("tok"), stub::upload).get()
    assertNotNull(report)

    // Assert on the layout file name carried in the URL; the local source path
    // basename is an unrelated temp-staging name.
    val fileNames = stub.calls.map { it.url.substringAfterLast('/') }
    assertEquals(
      listOf(
        JAR_NAME,
        "$JAR_NAME.md5",
        "$JAR_NAME.sha1",
        POM_NAME,
        "$POM_NAME.md5",
        "$POM_NAME.sha1",
      ),
      fileNames,
    )
  }

  @Test
  fun uploadUrlsFollowMavenLayoutWithSingleSlash() {
    writeJar()
    val stub = StubUploader.allOk()
    publish(
      jarPath,
      testConfig(),
      section("https://repo.example.com/maven/"),
      RepositoryAuth.Bearer("tok"),
      stub::upload,
    )

    // base normalized to a single trailing slash; group dots become slashes.
    assertEquals(
      "https://repo.example.com/maven/com/example/my-app/0.1.0/$JAR_NAME",
      stub.calls.first().url,
    )
    // The POM is the 4th upload (jar, jar.md5, jar.sha1, pom, ...).
    assertEquals(
      "https://repo.example.com/maven/com/example/my-app/0.1.0/$POM_NAME",
      stub.calls[3].url,
    )
  }

  @Test
  fun neverUploadsMavenMetadata() {
    writeJar()
    val stub = StubUploader.allOk()
    publish(jarPath, testConfig(), section(), RepositoryAuth.Bearer("tok"), stub::upload)
    assertTrue(stub.calls.none { it.url.contains("maven-metadata") })
    assertTrue(stub.calls.none { it.filePath.contains("maven-metadata") })
  }

  @Test
  fun attachesAuthHeadersToEveryUpload() {
    writeJar()
    val stub = StubUploader.allOk()
    val auth = RepositoryAuth.Bearer("tok")
    publish(jarPath, testConfig(), section(), auth, stub::upload)
    val expected = mapOf("Authorization" to "Bearer tok")
    assertTrue(stub.calls.all { it.headers == expected })
  }

  // ---- publish: success report ----

  @Test
  fun successReturnsReportWithCoordinatesAndFiles() {
    writeJar()
    val stub = StubUploader.allOk()
    val report =
      publish(jarPath, testConfig(), section(), RepositoryAuth.Bearer("tok"), stub::upload).get()
    assertNotNull(report)
    assertEquals("com.example:my-app:0.1.0", report.coordinates)
    assertEquals("https://repo.example.com/maven", report.repository)
    assertEquals(
      listOf(
        JAR_NAME,
        "$JAR_NAME.md5",
        "$JAR_NAME.sha1",
        POM_NAME,
        "$POM_NAME.md5",
        "$POM_NAME.sha1",
      ),
      report.files,
    )
  }

  // ---- publish: sources jar integration ----

  @Test
  fun sourcesTrueUploadsJarThenSourcesThenPomWithPomLast() {
    writeJar()
    val stub = StubUploader(List(9) { Ok(Unit) })
    val report =
      publish(
          jarPath,
          testConfig(),
          section(sources = true),
          RepositoryAuth.Bearer("tok"),
          stub::upload,
          buildSources = { _, path ->
            assertNotNull(writeFileAsString(path, "sources-jar-bytes").get())
            Ok(Unit)
          },
        )
        .get()
    assertNotNull(report)

    val fileNames = stub.calls.map { it.url.substringAfterLast('/') }
    assertEquals(
      listOf(
        JAR_NAME,
        "$JAR_NAME.md5",
        "$JAR_NAME.sha1",
        SOURCES_NAME,
        "$SOURCES_NAME.md5",
        "$SOURCES_NAME.sha1",
        POM_NAME,
        "$POM_NAME.md5",
        "$POM_NAME.sha1",
      ),
      fileNames,
    )
    assertTrue(report.files.contains(SOURCES_NAME))
    assertTrue(report.files.contains("$SOURCES_NAME.md5"))
    assertTrue(report.files.contains("$SOURCES_NAME.sha1"))
  }

  @Test
  fun sourcesJarBuildFailureReturnsArtifactBuildFailedBeforeAnyUpload() {
    writeJar()
    val stub = StubUploader(emptyList())
    val err =
      publish(
          jarPath,
          testConfig(),
          section(sources = true),
          RepositoryAuth.Bearer("tok"),
          stub::upload,
          buildSources = { _, _ -> Err(SourcesJarError.NoSources) },
        )
        .getError()
    assertIs<PublishError.ArtifactBuildFailed>(assertNotNull(err))
    assertEquals(0, stub.calls.size)
  }

  @Test
  fun sourcesFalseStagesNoSourcesAndUploadsJarThenPomOnly() {
    writeJar()
    val stub = StubUploader.allOk()
    var buildSourcesCalled = false
    val report =
      publish(
          jarPath,
          testConfig(),
          section(sources = false),
          RepositoryAuth.Bearer("tok"),
          stub::upload,
          buildSources = { _, _ ->
            buildSourcesCalled = true
            Ok(Unit)
          },
        )
        .get()
    assertNotNull(report)
    assertTrue(!buildSourcesCalled, "buildSources must not run when sources=false")
    val fileNames = stub.calls.map { it.url.substringAfterLast('/') }
    assertEquals(
      listOf(
        JAR_NAME,
        "$JAR_NAME.md5",
        "$JAR_NAME.sha1",
        POM_NAME,
        "$POM_NAME.md5",
        "$POM_NAME.sha1",
      ),
      fileNames,
    )
    assertTrue(fileNames.none { it.contains("sources") })
  }

  // ---- publish: status classification ----

  private fun firstCallFails(error: UploadError): PublishError {
    writeJar()
    val stub = StubUploader(listOf(Err(error)) + List(5) { Ok(Unit) })
    return assertNotNull(
      publish(jarPath, testConfig(), section(), RepositoryAuth.Bearer("tok"), stub::upload)
        .getError()
    )
  }

  @Test
  fun status401MapsToAuthRejected() {
    val err = firstCallFails(UploadError.HttpStatus("u", 401, "nope"))
    val rejected = assertIs<PublishError.AuthRejected>(err)
    assertEquals(emptyList(), rejected.uploaded)
  }

  @Test
  fun status403MapsToForbidden() {
    assertIs<PublishError.Forbidden>(firstCallFails(UploadError.HttpStatus("u", 403, null)))
  }

  @Test
  fun status409MapsToVersionConflict() {
    val err = firstCallFails(UploadError.HttpStatus("u", 409, null))
    val conflict = assertIs<PublishError.VersionConflict>(err)
    assertEquals("com.example:my-app:0.1.0", conflict.coordinates)
  }

  @Test
  fun otherStatusMapsToUploadRejected() {
    val err = firstCallFails(UploadError.HttpStatus("u", 500, "boom"))
    val rejected = assertIs<PublishError.UploadRejected>(err)
    assertEquals(500, rejected.status)
    assertEquals("boom", rejected.body)
    assertEquals(JAR_NAME, rejected.file)
  }

  @Test
  fun networkErrorMapsToNetworkFailure() {
    val err = firstCallFails(UploadError.Network("u", "connection refused"))
    val net = assertIs<PublishError.NetworkFailure>(err)
    assertEquals(JAR_NAME, net.file)
    assertEquals("connection refused", net.message)
  }

  @Test
  fun readFailedMapsToNetworkFailure() {
    // ReadFailed surfaced honestly as a network/transport failure; the file name
    // is preserved so the user knows which upload could not be sent.
    val err = firstCallFails(UploadError.ReadFailed("/tmp/whatever"))
    assertIs<PublishError.NetworkFailure>(err)
  }

  // ---- publish: partial-upload reporting ----

  @Test
  fun partialUploadPopulatesUploadedWithSucceededFiles() {
    writeJar()
    // jar, jar.md5, jar.sha1 succeed; pom (4th) fails.
    val stub =
      StubUploader(
        listOf(Ok(Unit), Ok(Unit), Ok(Unit), Err(UploadError.HttpStatus("u", 500, "x"))) +
          List(2) { Ok(Unit) }
      )
    val err =
      publish(jarPath, testConfig(), section(), RepositoryAuth.Bearer("tok"), stub::upload)
        .getError()
    val rejected = assertIs<PublishError.UploadRejected>(assertNotNull(err))
    assertEquals(listOf(JAR_NAME, "$JAR_NAME.md5", "$JAR_NAME.sha1"), rejected.uploaded)
    assertEquals(POM_NAME, rejected.file)
    // Upload stopped at the failing file; the two trailing checksums were never sent.
    assertEquals(4, stub.calls.size)
  }

  // ---- 3.6: secret never leaks ----

  @Test
  fun secretNeverAppearsInPublishError() {
    setTestEnvironment("PUBLISH_TOKEN", "super-secret-token")
    val auth = resolvePublishAuth(PublishAuthSpec.Bearer("PUBLISH_TOKEN")).get()
    assertNotNull(auth)
    writeJar()
    val stub =
      StubUploader(listOf(Err(UploadError.HttpStatus("u", 500, "body"))) + List(5) { Ok(Unit) })
    val err = publish(jarPath, testConfig(), section(), auth, stub::upload).getError().toString()
    assertTrue(!err.contains("super-secret-token"), "secret leaked into PublishError: $err")
  }
}
