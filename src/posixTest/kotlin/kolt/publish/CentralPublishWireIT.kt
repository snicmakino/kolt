package kolt.publish

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.CentralPublishSpec
import kolt.config.PomDeveloper
import kolt.config.PomLicense
import kolt.config.PomMetadata
import kolt.config.PomScm
import kolt.config.PublishAuthSpec
import kolt.config.PublishSection
import kolt.config.PublishingMode
import kolt.config.RepositoryAuth
import kolt.infra.ProcessError
import kolt.infra.eprintln
import kolt.infra.testfixture.LoopbackHttpServer
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.remove

// End-to-end Central publish over real libcurl POST (`PortalClient` -> real
// `kolt.infra.postMultipartFile` / `postForBody`) against the scripted
// LoopbackHttpServer (a pthread worker). That real-socket state leaks forward
// and deadlocks a later fork()ing test in the single shared test kexe (#444 /
// #443, a measured ~2h hang). It is therefore env-gated (KOLT_PUBLISH_WIRE_IT=1,
// the same var PublishWireIT uses) so the default `kolt test` skips it, and CI
// runs it by selecting ONLY this class via --ktest_filter so it executes in its
// own process with no forking test present. Do not add a forking test to this
// class or to that filter selection.
//
// Scope: the Central upload/status contract over the real wire — multipart
// bundle upload (Bearer base64 Authorization header), status poll transitions
// (VALIDATING -> VALIDATED / -> PUBLISHED / -> FAILED), and network failure to a
// closed port — driven through the REAL PortalClient over libcurl. The signer is
// faked (no real gpg) and the poll clock/sleep are injected, so this test stays
// on the HTTP wire rather than gpg or wall-clock waits. `[build].sources` points
// at a tiny staged `.kt` so buildSourcesJar produces a real jar to bundle.
@OptIn(ExperimentalForeignApi::class)
class CentralPublishWireIT {

  private var skipNoticePrinted = false

  private fun enabled(): Boolean {
    val on = getenv("KOLT_PUBLISH_WIRE_IT")?.toKString() == "1"
    if (!on && !skipNoticePrinted) {
      skipNoticePrinted = true
      eprintln(
        "CentralPublishWireIT: skipped (set KOLT_PUBLISH_WIRE_IT=1 to enable; " +
          "run it isolated via --ktest_filter, never alongside a forking test)"
      )
    }
    return on
  }

  private val pid = getpid()
  private val jarPath = "/tmp/kolt_central_wire_it_$pid.jar"
  private val sourcePath = "/tmp/kolt_central_wire_it_${pid}_src.kt"

  private val uploadPath = "/api/v1/publisher/upload"
  private val statusPath = "/api/v1/publisher/status"

  private fun stageInputs(): String {
    remove(jarPath)
    remove(sourcePath)
    writeFileAsString(jarPath, "fake-jar-bytes\n").getOrElse { fail("failed to stage jar: $it") }
    writeFileAsString(sourcePath, "package demo\n\nfun main() {}\n").getOrElse {
      fail("failed to stage source: $it")
    }
    return jarPath
  }

  private fun cleanup() {
    remove(jarPath)
    remove(sourcePath)
  }

  private fun completePom(): PomMetadata =
    PomMetadata(
      description = "a library",
      url = "https://example.com/lib",
      licenses = listOf(PomLicense(name = "Apache-2.0", url = "https://example.com/license")),
      developers = listOf(PomDeveloper(name = "Dev")),
      scm = PomScm(url = "https://example.com/scm", connection = "scm:git:https://example.com/scm"),
    )

  private fun publishSection(mode: PublishingMode): PublishSection =
    PublishSection(
      group = "com.example",
      repository = "https://central.sonatype.com",
      auth = PublishAuthSpec.Basic("user", "PUBLISH_TOKEN"),
      pom = completePom(),
      central = CentralPublishSpec(publishingMode = mode),
    )

  // A gpg stand-in that writes the expected `<file>.asc` and reports success, so
  // the test never invokes real gpg. signDetached only checks the runner exit
  // code and the presence of the `.asc`; preflight is not exercised here (the
  // wire path starts at publishCentral, past precheck).
  private fun fakeSignerRun(
    args: List<String>
  ): com.github.michaelbull.result.Result<Int, ProcessError> {
    if (args.contains("--detach-sign")) {
      val ascPath = args[args.indexOf("--output") + 1]
      writeFileAsString(ascPath, "-----BEGIN PGP SIGNATURE-----\n").getOrElse {
        fail("could not stage fake .asc at $ascPath")
      }
    }
    return Ok(0)
  }

  // Writes a placeholder javadoc jar so the real signing/bundling path has a file
  // to consume; the wire test exercises upload, not Dokka.
  private val placeholderJavadocProducer =
    object : JavadocJarProducer {
      override fun build(
        outputPath: String
      ): com.github.michaelbull.result.Result<Unit, PublishError> {
        writeFileAsString(outputPath, "PK fake javadoc jar").getOrElse {
          fail("could not stage fake javadoc jar at $outputPath")
        }
        return Ok(Unit)
      }
    }

  // A CentralPublisher whose PortalClient is the REAL one over libcurl pointed at
  // the loopback fixture; only the signer and the poll clock/sleep are faked.
  private fun wirePublisher(
    port: Int,
    mode: PublishingMode,
    auth: RepositoryAuth.Basic = RepositoryAuth.Basic("user", "pass"),
  ): CentralPublisher {
    val publish = publishSection(mode)
    var clock = 0L
    return CentralPublisher(
      config = testConfig(name = "my-lib", sources = listOf(sourcePath)),
      publish = publish,
      central = publish.central!!,
      auth = auth,
      javadocProducer = placeholderJavadocProducer,
      signer = Signer(publish.central!!.signingKeyId, run = ::fakeSignerRun),
      portal = PortalClient(auth, baseUrl = "http://127.0.0.1:$port"),
      pollIntervalSeconds = 1L,
      pollTimeoutSeconds = 30L,
      sleep = { clock += it },
      nowSeconds = { clock },
    )
  }

  private fun statusJson(state: String, errors: List<String> = emptyList()): String {
    val errs = errors.joinToString(",") { "\"$it\"" }
    return "{\"deploymentState\":\"$state\",\"errors\":[$errs]}"
  }

  // 6.2, 6.3, 7.4: USER_MANAGED upload returns a deployment id, status polls
  // VALIDATING -> VALIDATED, and publishCentral reports Validated. The server's
  // upload request must carry the Bearer base64(user:pass) header and a non-empty
  // bundle body over the real wire.
  @OptIn(ExperimentalEncodingApi::class)
  @Test
  fun userManagedUploadAndPollReachesValidated() {
    if (!enabled()) return
    val jar = stageInputs()
    try {
      val routes =
        mapOf(
          uploadPath to listOf(LoopbackHttpServer.Response.ok("dep-um-1")),
          statusPath to
            listOf(
              LoopbackHttpServer.Response.ok(statusJson("VALIDATING")),
              LoopbackHttpServer.Response.ok(statusJson("VALIDATED")),
            ),
        )
      LoopbackHttpServer.startScripted(routes)
        .getOrElse { fail("startScripted failed: $it") }
        .use { server ->
          val cp = wirePublisher(server.port, PublishingMode.UserManaged)
          val report = cp.publishCentral(jar).getOrElse { fail("expected Ok, got $it") }

          assertEquals(DeploymentState.Validated, report.state)
          assertEquals("dep-um-1", report.deploymentId)
          assertEquals("com.example:my-lib:0.1.0", report.coordinates)
          assertEquals(PublishingMode.UserManaged, report.mode)

          val uploadLog =
            server.awaitAccessLog(uploadPath) ?: fail("server never received the bundle upload")
          assertEquals("POST", uploadLog.method, "bundle must be uploaded via HTTP POST")
          val expectedAuth = "Bearer " + Base64.encode("user:pass".encodeToByteArray())
          assertEquals(
            expectedAuth,
            uploadLog.authorization(),
            "upload must carry Bearer base64(user:pass) on the wire",
          )
          assertNotNull(uploadLog.body, "the multipart bundle body must reach the server")
          assertTrue(uploadLog.body!!.isNotEmpty(), "the bundle body must be non-empty")
        }
    } finally {
      cleanup()
    }
  }

  // 7.5: AUTOMATIC keeps polling past VALIDATED until PUBLISHED, then reports
  // Published over the real wire.
  @Test
  fun automaticUploadAndPollReachesPublished() {
    if (!enabled()) return
    val jar = stageInputs()
    try {
      val routes =
        mapOf(
          uploadPath to listOf(LoopbackHttpServer.Response.ok("dep-auto-1")),
          statusPath to
            listOf(
              LoopbackHttpServer.Response.ok(statusJson("VALIDATING")),
              LoopbackHttpServer.Response.ok(statusJson("VALIDATED")),
              LoopbackHttpServer.Response.ok(statusJson("PUBLISHING")),
              LoopbackHttpServer.Response.ok(statusJson("PUBLISHED")),
            ),
        )
      LoopbackHttpServer.startScripted(routes)
        .getOrElse { fail("startScripted failed: $it") }
        .use { server ->
          val cp = wirePublisher(server.port, PublishingMode.Automatic)
          val report = cp.publishCentral(jar).getOrElse { fail("expected Ok, got $it") }

          assertEquals(DeploymentState.Published, report.state)
          assertEquals(PublishingMode.Automatic, report.mode)
        }
    } finally {
      cleanup()
    }
  }

  // 7.6: a status that reaches FAILED with errors surfaces as
  // CentralValidationFailed carrying those errors, over the real wire.
  @Test
  fun failedStatusSurfacesValidationErrors() {
    if (!enabled()) return
    val jar = stageInputs()
    try {
      val routes =
        mapOf(
          uploadPath to listOf(LoopbackHttpServer.Response.ok("dep-fail-1")),
          statusPath to
            listOf(
              LoopbackHttpServer.Response.ok(statusJson("VALIDATING")),
              LoopbackHttpServer.Response.ok(statusJson("FAILED", listOf("bad pom", "missing sig"))),
            ),
        )
      LoopbackHttpServer.startScripted(routes)
        .getOrElse { fail("startScripted failed: $it") }
        .use { server ->
          val cp = wirePublisher(server.port, PublishingMode.UserManaged)
          val error = cp.publishCentral(jar).getError() ?: fail("expected Err on FAILED status")
          val failed = assertIs<PublishError.CentralValidationFailed>(error)
          assertEquals("dep-fail-1", failed.deploymentId)
          assertEquals(listOf("bad pom", "missing sig"), failed.errors)
        }
    } finally {
      cleanup()
    }
  }

  // 7.7-ish / 6.7: a closed port must surface as NetworkFailure naming the bundle
  // target, promptly (no long timeout).
  @Test
  fun closedPortMapsToNetworkFailure() {
    if (!enabled()) return
    val jar = stageInputs()
    try {
      // Port 1 is privileged and unbound in CI/dev; connect is refused fast.
      val cp = wirePublisher(1, PublishingMode.UserManaged)
      val error = cp.publishCentral(jar).getError() ?: fail("expected Err on a closed port")
      val net = assertIs<PublishError.NetworkFailure>(error)
      assertEquals("bundle", net.file, "the failing target must be named")
    } finally {
      cleanup()
    }
  }
}
