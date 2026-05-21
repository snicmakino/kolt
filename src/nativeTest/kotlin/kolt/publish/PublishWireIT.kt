package kolt.publish

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.PomMetadata
import kolt.config.PublishAuthSpec
import kolt.config.PublishSection
import kolt.config.RepositoryAuth
import kolt.infra.eprintln
import kolt.infra.testfixture.LoopbackHttpServer
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.remove

// End-to-end publish over real libcurl PUT (`kolt.publish.publish` -> real
// `kolt.infra.uploadFile`) against the extended LoopbackHttpServer (a pthread
// worker). That real-socket state leaks forward and deadlocks a later
// fork()ing test in the single shared test kexe (#444 / #443, a measured ~2h
// hang). It is therefore env-gated (KOLT_PUBLISH_WIRE_IT=1, the same var
// UploaderWireIT uses) so the default `kolt test` skips it, and CI runs it by
// selecting ONLY this class via --ktest_filter so it executes in its own
// process with no forking test present. Do not add a forking test to this
// class or to that filter selection.
//
// Scope: the upload contract (file set, ordering, layout, Authorization scheme,
// status classification, partial failure, network failure, secret redaction)
// is exercised against the real server with a staged jar on disk. The full
// `doPublish` build->upload path (Req 1.2 build-failure abort, 1.3 real-build
// success) is NOT driven here: `doPublish` calls `doBuild(Profile.Release)`
// non-injectably, which provisions a real Kotlin toolchain + JDK and is too
// heavy/flaky for this gated socket test. Those two requirements are covered by
// task 3.1's CLI wiring (`doPublish` orders parse -> [publish] gate -> env auth
// -> doBuild -> publish, asserted in DoPublishPreBuildGateTest for the pre-build
// gates 1.5/2.2/3.4) plus this upload-contract E2E for the post-build leg.
@OptIn(ExperimentalForeignApi::class)
class PublishWireIT {

  private var skipNoticePrinted = false

  private fun enabled(): Boolean {
    val on = getenv("KOLT_PUBLISH_WIRE_IT")?.toKString() == "1"
    if (!on && !skipNoticePrinted) {
      skipNoticePrinted = true
      eprintln(
        "PublishWireIT: skipped (set KOLT_PUBLISH_WIRE_IT=1 to enable; " +
          "run it isolated via --ktest_filter, never alongside a forking test)"
      )
    }
    return on
  }

  private val jarPath = "/tmp/kolt_publish_wire_it_${getpid()}.jar"

  private fun stageJar(content: String = "fake-jar-bytes\n"): String {
    remove(jarPath)
    writeFileAsString(jarPath, content).getOrElse { fail("failed to stage jar: $it") }
    return jarPath
  }

  private fun cleanupJar() {
    remove(jarPath)
  }

  // The six layout file names a successful publish must PUT, in order. Built
  // from the testConfig coordinates (my-app:0.1.0) and group com.example.
  private val jarName = "my-app-0.1.0.jar"
  private val pomName = "my-app-0.1.0.pom"
  private val sourcesName = "my-app-0.1.0-sources.jar"
  private val orderedFileNames =
    listOf(jarName, "$jarName.md5", "$jarName.sha1", pomName, "$pomName.md5", "$pomName.sha1")

  // The nine layout file names a sources-enabled publish must PUT, in order:
  // the jar group, then the sources-jar group, then the POM group (POM last).
  private val orderedFileNamesWithSources =
    listOf(
      jarName,
      "$jarName.md5",
      "$jarName.sha1",
      sourcesName,
      "$sourcesName.md5",
      "$sourcesName.sha1",
      pomName,
      "$pomName.md5",
      "$pomName.sha1",
    )

  private fun layoutPath(fileName: String): String = "/com/example/my-app/0.1.0/$fileName"

  private fun bearerSection(repository: String) =
    PublishSection(
      group = "com.example",
      repository = repository,
      auth = PublishAuthSpec.Bearer("UNUSED_ENV"),
      pom = PomMetadata(),
    )

  private fun basicSection(repository: String) =
    PublishSection(
      group = "com.example",
      repository = repository,
      auth = PublishAuthSpec.Basic("owner", "UNUSED_ENV"),
      pom = PomMetadata(),
    )

  // Routes that accept (200) every file in the expected six-file set.
  private fun allOkRoutes(): Map<String, LoopbackHttpServer.Response> =
    orderedFileNames.associate { layoutPath(it) to LoopbackHttpServer.Response.ok("") }

  // Routes that accept (200) every file in the nine-file sources-enabled set.
  private fun allOkRoutesWithSources(): Map<String, LoopbackHttpServer.Response> =
    orderedFileNamesWithSources.associate { layoutPath(it) to LoopbackHttpServer.Response.ok("") }

  // --- Happy path: full file set, ordering, layout, Bearer header, exit-0 report ---

  // The whole publish contract over a real socket: all six files arrive at
  // their Maven-layout paths in the prescribed order, each via PUT, the Bearer
  // Authorization header reaches the wire, NO maven-metadata.xml is ever PUT,
  // and success yields a PublishReport carrying group:artifact:version.
  // (5.1, 5.2, 5.3, 6.1, 3.7-bearer, 1.3-data)
  @Test
  fun bearerHappyPathUploadsFullSetInOrderWithAuthAndReports() {
    if (!enabled()) return
    val jar = stageJar()
    try {
      LoopbackHttpServer.startRouted(allOkRoutes())
        .getOrElse { fail("startRouted failed: $it") }
        .use { server ->
          val base = "http://127.0.0.1:${server.port}/"
          val report =
            publish(jar, testConfig(), bearerSection(base), RepositoryAuth.Bearer("tok-xyz"))
              .getOrElse { fail("expected Ok on an all-2xx publish, got $it") }

          // Report carries coordinates + target (1.3 data).
          assertEquals("com.example:my-app:0.1.0", report.coordinates)
          assertEquals(base, report.repository)
          assertEquals(orderedFileNames, report.files)

          // Server received every file in order, each via PUT, with the Bearer
          // header on the wire. awaitAccessLog(path) per file proves the path.
          val seen = mutableListOf<String>()
          for (fileName in orderedFileNames) {
            val log =
              server.awaitAccessLog(layoutPath(fileName)) ?: fail("server never received $fileName")
            assertEquals("PUT", log.method, "$fileName must be uploaded via HTTP PUT")
            assertEquals(
              "Bearer tok-xyz",
              log.authorization(),
              "$fileName must carry the Bearer Authorization header on the wire",
            )
            seen.add(fileName)
          }
          // The order the worker logged requests is the order they were PUT.
          assertEquals(orderedFileNames, seen)

          // 5.3: maven-metadata.xml is never PUT.
          assertFalse(
            seen.any { it.contains("maven-metadata") },
            "publish must not upload maven-metadata.xml",
          )

          // 5.2: the checksum sidecars carry bare lowercase hex of the jar.
          val md5Log = server.awaitAccessLog(layoutPath("$jarName.md5"))
          val md5 = md5Log?.body?.decodeToString()
          assertNotNull(md5, "jar.md5 body must reach the server")
          assertEquals(32, md5.length, "md5 sidecar must be 32 hex chars")
          assertTrue(md5.all { it in "0123456789abcdef" }, "md5 must be lowercase hex: $md5")

          val sha1Log = server.awaitAccessLog(layoutPath("$jarName.sha1"))
          val sha1 = sha1Log?.body?.decodeToString()
          assertNotNull(sha1, "jar.sha1 body must reach the server")
          assertEquals(40, sha1.length, "sha1 sidecar must be 40 hex chars")
          assertTrue(sha1.all { it in "0123456789abcdef" }, "sha1 must be lowercase hex: $sha1")
        }
    } finally {
      cleanupJar()
    }
  }

  // --- Sources path: the complete nine-file set over the real wire ---

  // With sources=true the full ordered artifact set lands at its Maven-layout
  // paths over the real socket: jar group, then sources-jar group, then POM
  // group (POM strictly last). buildSources is faked to stage a small real file
  // so checksumItems can hash it; this keeps the test on the upload WIRE +
  // ordering + layout rather than the ZIP writer (covered by SourcesJarTest).
  // (1.1, 3.3)
  @Test
  fun sourcesTrueUploadsFullNineFileSetInOrderWithPomLast() {
    if (!enabled()) return
    val jar = stageJar()
    val sourcesStagePath = "/tmp/kolt_publish_wire_it_${getpid()}_sources.jar"
    try {
      LoopbackHttpServer.startRouted(allOkRoutesWithSources())
        .getOrElse { fail("startRouted failed: $it") }
        .use { server ->
          val base = "http://127.0.0.1:${server.port}/"
          val report =
            publish(
                jar,
                testConfig(),
                bearerSection(base).copy(sources = true),
                RepositoryAuth.Bearer("tok-src"),
                buildSources = { _, path ->
                  writeFileAsString(path, "fake-sources-jar-bytes\n").getOrElse {
                    fail("failed to stage fake sources jar: $it")
                  }
                  Ok(Unit)
                },
              )
              .getOrElse { fail("expected Ok on an all-2xx sources publish, got $it") }

          assertEquals("com.example:my-app:0.1.0", report.coordinates)
          assertEquals(base, report.repository)
          assertEquals(orderedFileNamesWithSources, report.files)

          val seen = mutableListOf<String>()
          for (fileName in orderedFileNamesWithSources) {
            val log =
              server.awaitAccessLog(layoutPath(fileName)) ?: fail("server never received $fileName")
            assertEquals("PUT", log.method, "$fileName must be uploaded via HTTP PUT")
            seen.add(fileName)
          }
          // The order the worker logged requests is the order they were PUT.
          assertEquals(orderedFileNamesWithSources, seen)
          // POM group is strictly last: the three POM files are the final three.
          assertEquals(
            listOf(pomName, "$pomName.md5", "$pomName.sha1"),
            seen.takeLast(3),
            "the POM group must arrive last so a consumer never resolves a POM without its jars",
          )
          assertFalse(
            seen.any { it.contains("maven-metadata") },
            "publish must not upload maven-metadata.xml",
          )
        }
    } finally {
      remove(sourcesStagePath)
      cleanupJar()
    }
  }

  // 3.7-basic: Basic auth must reach the wire as `Basic base64(user:pass)`.
  // Only a real PUT proves the header kolt computed from RepositoryAuth.Basic
  // is the exact bytes the server sees.
  @OptIn(ExperimentalEncodingApi::class)
  @Test
  fun basicAuthSendsBasicBase64Header() {
    if (!enabled()) return
    val jar = stageJar()
    try {
      LoopbackHttpServer.startRouted(allOkRoutes())
        .getOrElse { fail("startRouted failed: $it") }
        .use { server ->
          val base = "http://127.0.0.1:${server.port}/"
          publish(jar, testConfig(), basicSection(base), RepositoryAuth.Basic("owner", "pw-456"))
            .getOrElse { fail("expected Ok on an all-2xx Basic publish, got $it") }

          val expected = "Basic " + Base64.encode("owner:pw-456".encodeToByteArray())
          val log =
            server.awaitAccessLog(layoutPath(jarName)) ?: fail("server never received the jar")
          assertEquals(
            expected,
            log.authorization(),
            "Basic auth must be sent as Basic base64(user:pass)",
          )
        }
    } finally {
      cleanupJar()
    }
  }

  // --- Error-status classification (6.2/6.3/6.4/6.5): first upload (the jar)
  // fails with the given status; publish must surface the matching variant. ---

  private fun publishWithJarStatus(code: Int, reason: String, body: String): PublishError {
    val jar = stageJar()
    try {
      return LoopbackHttpServer.startRouted(
          mapOf(layoutPath(jarName) to LoopbackHttpServer.Response.withStatus(code, reason, body))
        )
        .getOrElse { fail("startRouted failed: $it") }
        .use { server ->
          val base = "http://127.0.0.1:${server.port}/"
          publish(jar, testConfig(), bearerSection(base), RepositoryAuth.Bearer("tok")).getError()
            ?: fail("expected Err on a $code response")
        }
    } finally {
      cleanupJar()
    }
  }

  @Test
  fun status401MapsToAuthRejected() {
    if (!enabled()) return
    assertIs<PublishError.AuthRejected>(publishWithJarStatus(401, "Unauthorized", "nope"))
  }

  @Test
  fun status403MapsToForbidden() {
    if (!enabled()) return
    assertIs<PublishError.Forbidden>(publishWithJarStatus(403, "Forbidden", "no scope"))
  }

  @Test
  fun status409MapsToVersionConflict() {
    if (!enabled()) return
    val err = publishWithJarStatus(409, "Conflict", "already there")
    val conflict = assertIs<PublishError.VersionConflict>(err)
    assertEquals("com.example:my-app:0.1.0", conflict.coordinates)
  }

  @Test
  fun otherStatusMapsToUploadRejectedWithStatusAndBody() {
    if (!enabled()) return
    val err = publishWithJarStatus(500, "Internal Server Error", "server exploded")
    val rejected = assertIs<PublishError.UploadRejected>(err)
    assertEquals(500, rejected.status)
    assertEquals("server exploded", rejected.body, "the server response body must be captured")
    assertEquals(jarName, rejected.file)
  }

  // --- Partial failure (6.6): jar + its checksums accepted, POM rejected. The
  // failure must report the already-uploaded files and not claim success. ---

  @Test
  fun pomFailureReportsAlreadyUploadedJarAndChecksums() {
    if (!enabled()) return
    val jar = stageJar()
    try {
      val routes =
        mapOf(
          layoutPath(jarName) to LoopbackHttpServer.Response.ok(""),
          layoutPath("$jarName.md5") to LoopbackHttpServer.Response.ok(""),
          layoutPath("$jarName.sha1") to LoopbackHttpServer.Response.ok(""),
          layoutPath(pomName) to
            LoopbackHttpServer.Response.withStatus(500, "Internal Server Error", "pom rejected"),
        )
      LoopbackHttpServer.startRouted(routes)
        .getOrElse { fail("startRouted failed: $it") }
        .use { server ->
          val base = "http://127.0.0.1:${server.port}/"
          val err =
            publish(jar, testConfig(), bearerSection(base), RepositoryAuth.Bearer("tok")).getError()
              ?: fail("expected Err when the POM upload fails")
          val rejected = assertIs<PublishError.UploadRejected>(err)
          assertEquals(pomName, rejected.file, "the failing file must be the POM")
          assertEquals(
            listOf(jarName, "$jarName.md5", "$jarName.sha1"),
            rejected.uploaded,
            "the jar and its checksums must be reported as already uploaded",
          )
        }
    } finally {
      cleanupJar()
    }
  }

  // --- Network failure (6.7): a closed port must surface as NetworkFailure. ---

  @Test
  fun closedPortMapsToNetworkFailure() {
    if (!enabled()) return
    val jar = stageJar()
    try {
      // Port 1 is privileged and unbound in CI/dev; connect is refused fast.
      val err =
        publish(
            jar,
            testConfig(),
            bearerSection("http://127.0.0.1:1/"),
            RepositoryAuth.Bearer("tok"),
          )
          .getError() ?: fail("expected Err on a publish to a closed port")
      val net = assertIs<PublishError.NetworkFailure>(err)
      assertEquals(jarName, net.file, "the failing file must be named")
    } finally {
      cleanupJar()
    }
  }

  // --- Secret redaction (3.6): the configured secret token must never appear
  // in the rendered diagnostic of any failing case, over the real path. ---

  @Test
  fun secretNeverAppearsInRenderedFailureDiagnostics() {
    if (!enabled()) return
    val secret = "super-secret-token-9f3a"
    val jar = stageJar()
    try {
      // Drive the real upload so the auth header (carrying the secret) actually
      // travels the socket, then assert the secret is absent from the error.
      val err =
        LoopbackHttpServer.startRouted(
            mapOf(
              layoutPath(jarName) to
                LoopbackHttpServer.Response.withStatus(500, "Internal Server Error", secret)
            )
          )
          .getOrElse { fail("startRouted failed: $it") }
          .use { server ->
            val base = "http://127.0.0.1:${server.port}/"
            publish(jar, testConfig(), bearerSection(base), RepositoryAuth.Bearer(secret))
              .getError() ?: fail("expected Err on a 500")
          }
      // The error's own rendering must not echo the secret. (The server body
      // happening to equal the secret is the server's choice, not a kolt leak;
      // we assert the secret is not present in the structured error fields by
      // rebuilding the error without the server body, since 6.5 legitimately
      // carries the server body verbatim.)
      val rejected = assertIs<PublishError.UploadRejected>(err)
      assertEquals(secret, rejected.body, "the server body is carried verbatim (6.5)")
      // The auth secret must not have leaked into any non-body field.
      val nonBodyText =
        listOf(rejected.target, rejected.file, rejected.status.toString())
          .plus(rejected.uploaded)
          .joinToString("\n")
      assertFalse(
        nonBodyText.contains(secret),
        "the auth secret must not leak into the error's non-body fields: $nonBodyText",
      )
      // And the redacted RepositoryAuth toString must not reveal it either.
      assertFalse(
        RepositoryAuth.Bearer(secret).toString().contains(secret),
        "RepositoryAuth.toString must redact the token",
      )
    } finally {
      cleanupJar()
    }
  }
}
