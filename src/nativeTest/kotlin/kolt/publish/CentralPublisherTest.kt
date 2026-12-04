package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.fold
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
import kolt.infra.HttpPostError
import kolt.infra.HttpResponse
import kolt.infra.ProcessError
import kolt.infra.testfixture.testTempRoot
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir

private val AUTH = RepositoryAuth.Basic("user", "pass")

private fun completePom(): PomMetadata =
  PomMetadata(
    description = "a library",
    url = "https://example.com/lib",
    licenses = listOf(PomLicense(name = "Apache-2.0", url = "https://example.com/license")),
    developers = listOf(PomDeveloper(name = "Dev")),
    scm = PomScm(url = "https://example.com/scm", connection = "scm:git:https://example.com/scm"),
  )

private fun publishSection(pom: PomMetadata = completePom()): PublishSection =
  PublishSection(
    group = "com.example",
    repository = "https://central.sonatype.com",
    auth = PublishAuthSpec.Basic("user", "PUBLISH_TOKEN"),
    pom = pom,
    central = CentralPublishSpec(publishingMode = PublishingMode.UserManaged),
  )

// A runner standing in for gpg. preflight() args are checked against a canned
// outcome; signDetached writes the expected `.asc` file (since the test has no
// real gpg) and returns success or a non-zero exit per `signExit`.
private class FakeSignerRun(
  private val versionAvailable: Boolean = true,
  private val keyPresent: Boolean = true,
  private val signExit: Int = 0,
) {
  operator fun invoke(args: List<String>): Result<Int, ProcessError> {
    if (args.contains("--version")) {
      return if (versionAvailable) Ok(0) else Err(ProcessError.NonZeroExit(127))
    }
    if (args.contains("--list-secret-keys")) {
      return if (keyPresent) Ok(0) else Err(ProcessError.NonZeroExit(2))
    }
    if (args.contains("--detach-sign")) {
      val outIndex = args.indexOf("--output")
      val ascPath = args[outIndex + 1]
      if (signExit == 0) {
        writeFileAsString(ascPath, "-----BEGIN PGP SIGNATURE-----\n").getOrElse {
          fail("could not stage fake .asc at $ascPath")
        }
        return Ok(0)
      }
      return Err(ProcessError.NonZeroExit(signExit))
    }
    fail("unexpected gpg args: $args")
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun stagedTempCount(): Int {
  val dir = opendir(testTempRoot) ?: return 0
  var count = 0
  try {
    while (true) {
      val entry = readdir(dir) ?: break
      val name = entry.pointed.d_name.toKString()
      if (name.startsWith("kolt_publish_")) count++
    }
  } finally {
    closedir(dir)
  }
  return count
}

private fun signer(
  central: CentralPublishSpec,
  versionAvailable: Boolean = true,
  keyPresent: Boolean = true,
  signExit: Int = 0,
): Signer =
  Signer(central.signingKeyId, run = FakeSignerRun(versionAvailable, keyPresent, signExit)::invoke)

// Produces a canned outcome and, on Ok, writes a placeholder file at outputPath
// so the subsequent detached-signing of the javadoc jar finds a file to sign.
private class FakeJavadocJarProducer(private val outcome: Result<Unit, PublishError>) :
  JavadocJarProducer {
  var requestedPath: String? = null

  override fun build(outputPath: String): Result<Unit, PublishError> {
    requestedPath = outputPath
    return outcome.fold(
      success = {
        writeFileAsString(outputPath, "PK fake javadoc jar").getOrElse {
          fail("could not stage fake javadoc jar at $outputPath")
        }
        Ok(Unit)
      },
      failure = { Err(it) },
    )
  }
}

// A PortalClient over a transport that records how many uploads were attempted,
// so a test can assert that a pre-upload abort never reaches the wire.
private class RecordingPortal(result: Result<String, PublishError>) {
  var uploads = 0
  val client: PortalClient

  init {
    val transport =
      object : HttpTransport {
        override fun postMultipart(
          url: String,
          fieldName: String,
          filePath: String,
          headers: Map<String, String>?,
        ): Result<HttpResponse, HttpPostError> {
          uploads++
          return result.fold(
            success = { Ok(HttpResponse(200, it)) },
            failure = { Err(HttpPostError.Network(url, "boom")) },
          )
        }

        override fun postBody(
          url: String,
          headers: Map<String, String>?,
        ): Result<HttpResponse, HttpPostError> = fail("status poll not part of this scenario")
      }
    client = PortalClient(AUTH, transport, baseUrl = "https://central.sonatype.com")
  }
}

private fun portal(result: Result<String, PublishError>): PortalClient {
  // PortalClient cannot be subclassed to canned-stub uploadBundle; instead drive
  // it through an HttpTransport that returns the desired upload outcome.
  val transport =
    object : HttpTransport {
      override fun postMultipart(
        url: String,
        fieldName: String,
        filePath: String,
        headers: Map<String, String>?,
      ): Result<HttpResponse, HttpPostError> =
        result.fold(
          success = { Ok(HttpResponse(200, it)) },
          failure = { err ->
            when (err) {
              is PublishError.AuthRejected -> Ok(HttpResponse(401, "nope"))
              is PublishError.CentralUploadRejected -> Ok(HttpResponse(err.status, err.body ?: ""))
              else -> Err(HttpPostError.Network(url, "boom"))
            }
          },
        )

      override fun postBody(
        url: String,
        headers: Map<String, String>?,
      ): Result<HttpResponse, HttpPostError> = fail("status poll not part of this scenario")
    }
  return PortalClient(AUTH, transport, baseUrl = "https://central.sonatype.com")
}

private fun stateJson(state: String, errors: List<String> = emptyList()): String {
  val errs = errors.joinToString(",") { "\"$it\"" }
  return "{\"deploymentState\":\"$state\",\"errors\":[$errs]}"
}

// Drives the real PortalClient through a scripted sequence of status responses:
// uploadBundle yields `deploymentId`, then each fetchStatus consumes the next
// JSON body. The last entry repeats once the script is exhausted (used by the
// timeout case, where the state never reaches a terminal value).
private fun scriptedPortal(deploymentId: String, statusJsons: List<String>): PortalClient {
  var index = 0
  val transport =
    object : HttpTransport {
      override fun postMultipart(
        url: String,
        fieldName: String,
        filePath: String,
        headers: Map<String, String>?,
      ): Result<HttpResponse, HttpPostError> = Ok(HttpResponse(200, deploymentId))

      override fun postBody(
        url: String,
        headers: Map<String, String>?,
      ): Result<HttpResponse, HttpPostError> {
        val body = statusJsons[minOf(index, statusJsons.size - 1)]
        index++
        return Ok(HttpResponse(200, body))
      }
    }
  return PortalClient(AUTH, transport, baseUrl = "https://central.sonatype.com")
}

// Records progress callbacks so tests can assert id is announced before polling
// and that ticks are emitted.
private class RecordingProgressSink : PublishProgressSink {
  val submitted = mutableListOf<Pair<String, PublishingMode>>()
  val ticks = mutableListOf<Pair<DeploymentState, Long>>()

  override fun onDeploymentSubmitted(deploymentId: String, mode: PublishingMode) {
    submitted += deploymentId to mode
  }

  override fun onPollTick(state: DeploymentState, elapsedSeconds: Long) {
    ticks += state to elapsedSeconds
  }
}

// A monotonic clock the test advances by `pollIntervalSeconds` on every sleep,
// so the loop runs instantly while elapsed time still progresses deterministically.
private class FakeClock {
  var seconds: Long = 0L

  fun now(): Long = seconds

  fun advance(by: Long) {
    seconds += by
  }
}

private fun centralPublisher(
  publish: PublishSection = publishSection(),
  signer: Signer = signer(publish.central!!),
  portal: PortalClient = portal(Ok("the-deployment-id")),
  javadocProducer: JavadocJarProducer = FakeJavadocJarProducer(Ok(Unit)),
  pollIntervalSeconds: Long = DEFAULT_POLL_INTERVAL,
  pollTimeoutSeconds: Long = DEFAULT_POLL_TIMEOUT,
  clock: FakeClock = FakeClock(),
): CentralPublisher =
  CentralPublisher(
    config = testConfig(name = "my-lib", sources = listOf(stagedSource())),
    publish = publish,
    central = publish.central!!,
    auth = AUTH,
    signer = signer,
    portal = portal,
    javadocProducer = javadocProducer,
    pollIntervalSeconds = pollIntervalSeconds,
    pollTimeoutSeconds = pollTimeoutSeconds,
    // No-op sleep that only advances the fake clock — the loop never really blocks.
    sleep = { clock.advance(it) },
    nowSeconds = { clock.now() },
  )

private fun centralPublishSection(mode: PublishingMode): PublishSection =
  publishSection().copy(central = CentralPublishSpec(publishingMode = mode))

private fun stagedFakeJarPath(): String =
  "$testTempRoot/kolt_publisher_test_input_${platform.posix.getpid()}.jar"

// The default `sources = ["src"]` would resolve against the kolt checkout and
// zip its whole tree into the sources jar on every assemble (#617).
private fun stagedSourcePath(): String =
  "$testTempRoot/kolt_publisher_test_source_${platform.posix.getpid()}.kt"

private fun stagedSource(): String {
  val path = stagedSourcePath()
  writeFileAsString(path, "package my.lib\n").getOrElse { fail("could not stage source") }
  return path
}

private fun stagedFakeJar(): String {
  val path = stagedFakeJarPath()
  writeFileAsString(path, "PK fake jar bytes").getOrElse { fail("could not stage fake jar") }
  return path
}

class CentralPublisherTest {
  // The staged inputs live at fixed per-pid paths; remove them after every test
  // (even on assertion failure) so a failing test never leaks them into /tmp.
  @AfterTest
  fun cleanupStagedFiles() {
    kolt.infra.deleteFile(stagedFakeJarPath())
    kolt.infra.deleteFile(stagedSourcePath())
  }

  @Test
  fun precheckFailsWhenGpgUnavailable() {
    val publish = publishSection()
    val cp = centralPublisher(publish, signer = signer(publish.central!!, versionAvailable = false))

    val error = cp.precheck().getError()

    assertTrue(error is PublishError.GpgUnavailable, "got $error")
  }

  @Test
  fun precheckFailsWhenSigningKeyMissing() {
    val publish = publishSection()
    val cp = centralPublisher(publish, signer = signer(publish.central!!, keyPresent = false))

    val error = cp.precheck().getError()

    assertTrue(error is PublishError.SigningKeyMissing, "got $error")
  }

  @Test
  fun precheckFailsOnIncompletePom() {
    val publish = publishSection(pom = PomMetadata(description = "only this"))
    val cp = centralPublisher(publish)

    val error = cp.precheck().getError()

    assertTrue(error is PublishError.IncompletePom, "got $error")
    assertTrue(error.missing.isNotEmpty())
  }

  @Test
  fun precheckSucceedsWhenGpgAndPomAreGood() {
    val cp = centralPublisher()

    val result = cp.precheck()

    assertEquals(Ok(Unit), result)
  }

  @Test
  fun assembleAndUploadReturnsDeploymentIdAndCleansTemps() {
    val before = stagedTempCount()
    val cp = centralPublisher(portal = portal(Ok("the-deployment-id")))
    val jar = stagedFakeJar()

    val id = cp.assembleAndUpload(jar).getOrElse { fail("expected Ok, got $it") }

    assertEquals("the-deployment-id", id)
    assertEquals(before, stagedTempCount(), "all staged kolt_publish_* temps must be removed")
  }

  @Test
  fun assembleAndUploadMapsSigningFailureAndCleansTemps() {
    val before = stagedTempCount()
    val publish = publishSection()
    val cp = centralPublisher(publish, signer = signer(publish.central!!, signExit = 2))
    val jar = stagedFakeJar()

    val error = cp.assembleAndUpload(jar).getError()

    assertTrue(error is PublishError.SigningFailed, "got $error")
    assertEquals(2, error.exitCode)
    assertEquals(before, stagedTempCount(), "temps must be cleaned even on signing failure")
  }

  @Test
  fun assembleAndUploadMapsUploadAuthRejection() {
    val cp = centralPublisher(portal = portal(Err(PublishError.AuthRejected("x", emptyList()))))
    val jar = stagedFakeJar()

    val error = cp.assembleAndUpload(jar).getError()

    assertTrue(error is PublishError.AuthRejected, "got $error")
  }

  @Test
  fun publishCentralUserManagedSucceedsAtValidated() {
    val publish = centralPublishSection(PublishingMode.UserManaged)
    val portal = scriptedPortal("dep-1", listOf(stateJson("VALIDATING"), stateJson("VALIDATED")))
    val sink = RecordingProgressSink()
    val cp = centralPublisher(publish = publish, portal = portal)
    val jar = stagedFakeJar()

    val report = cp.publishCentral(jar, sink).getOrElse { fail("expected Ok, got $it") }

    assertEquals(DeploymentState.Validated, report.state)
    assertEquals("dep-1", report.deploymentId)
    assertEquals("com.example:my-lib:0.1.0", report.coordinates)
    assertEquals(PublishingMode.UserManaged, report.mode)
    assertEquals(listOf("dep-1" to PublishingMode.UserManaged), sink.submitted)
    assertTrue(sink.ticks.isNotEmpty(), "poll ticks must be emitted")
  }

  @Test
  fun publishCentralUserManagedSucceedsAtPublished() {
    val publish = centralPublishSection(PublishingMode.UserManaged)
    val portal = scriptedPortal("dep-2", listOf(stateJson("VALIDATING"), stateJson("PUBLISHED")))
    val cp = centralPublisher(publish = publish, portal = portal)
    val jar = stagedFakeJar()

    val report = cp.publishCentral(jar).getOrElse { fail("expected Ok, got $it") }

    assertEquals(DeploymentState.Published, report.state)
  }

  @Test
  fun publishCentralAutomaticKeepsPollingPastValidated() {
    val publish = centralPublishSection(PublishingMode.Automatic)
    val portal =
      scriptedPortal(
        "dep-3",
        listOf(
          stateJson("VALIDATING"),
          stateJson("VALIDATED"),
          stateJson("PUBLISHING"),
          stateJson("PUBLISHED"),
        ),
      )
    val cp = centralPublisher(publish = publish, portal = portal)
    val jar = stagedFakeJar()

    val report = cp.publishCentral(jar).getOrElse { fail("expected Ok, got $it") }

    assertEquals(DeploymentState.Published, report.state)
    assertEquals(PublishingMode.Automatic, report.mode)
  }

  @Test
  fun publishCentralFailedReturnsValidationErrors() {
    val publish = centralPublishSection(PublishingMode.UserManaged)
    val portal =
      scriptedPortal(
        "dep-4",
        listOf(stateJson("VALIDATING"), stateJson("FAILED", listOf("bad pom", "missing sig"))),
      )
    val cp = centralPublisher(publish = publish, portal = portal)
    val jar = stagedFakeJar()

    val error = cp.publishCentral(jar).getError()

    assertTrue(error is PublishError.CentralValidationFailed, "got $error")
    assertEquals("dep-4", error.deploymentId)
    assertEquals(listOf("bad pom", "missing sig"), error.errors)
  }

  @Test
  fun publishCentralTimesOutReportingLastState() {
    val publish = centralPublishSection(PublishingMode.UserManaged)
    // State never leaves Validating, so only the timeout can end the loop.
    val portal = scriptedPortal("dep-5", listOf(stateJson("VALIDATING")))
    val cp =
      centralPublisher(
        publish = publish,
        portal = portal,
        pollIntervalSeconds = 10L,
        pollTimeoutSeconds = 30L,
      )
    val jar = stagedFakeJar()

    val error = cp.publishCentral(jar).getError()

    assertTrue(error is PublishError.CentralPollTimeout, "got $error")
    assertEquals("dep-5", error.deploymentId)
    assertEquals(DeploymentState.Validating, error.lastState)
  }

  @Test
  fun publishCentralPropagatesAssembleUploadFailure() {
    val cp = centralPublisher(portal = portal(Err(PublishError.AuthRejected("x", emptyList()))))
    val jar = stagedFakeJar()

    val error = cp.publishCentral(jar).getError()

    assertTrue(error is PublishError.AuthRejected, "got $error")
  }

  @Test
  fun assembleAndUploadAbortsBeforeUploadWhenProducerFails() {
    val portal = RecordingPortal(Ok("the-deployment-id"))
    val cp =
      centralPublisher(
        portal = portal.client,
        javadocProducer =
          FakeJavadocJarProducer(Err(PublishError.ArtifactBuildFailed("dokka exploded"))),
      )
    val jar = stagedFakeJar()

    val error = cp.assembleAndUpload(jar).getError()

    assertTrue(error is PublishError.ArtifactBuildFailed, "got $error")
    assertEquals("dokka exploded", error.message)
    assertEquals(0, portal.uploads, "upload must not be attempted when the producer fails")
  }

  @Test
  fun assembleAndUploadInvokesProducerForJavadocPath() {
    val producer = FakeJavadocJarProducer(Ok(Unit))
    val cp = centralPublisher(javadocProducer = producer)
    val jar = stagedFakeJar()

    cp.assembleAndUpload(jar).getOrElse { fail("expected Ok, got $it") }

    val invoked = producer.requestedPath ?: fail("producer was not invoked")
    assertTrue(invoked.endsWith("my-lib-0.1.0-javadoc.jar"), "got $invoked")
  }
}
