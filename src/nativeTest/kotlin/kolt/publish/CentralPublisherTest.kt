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
import kolt.infra.writeFileAsString
import kolt.testConfig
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
  val dir = opendir("/tmp") ?: return 0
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
      ): Result<HttpResponse, HttpPostError> = fail("status poll not part of task 3.1")
    }
  return PortalClient(AUTH, transport, baseUrl = "https://central.sonatype.com")
}

private fun centralPublisher(
  publish: PublishSection = publishSection(),
  signer: Signer = signer(publish.central!!),
  portal: PortalClient = portal(Ok("the-deployment-id")),
): CentralPublisher =
  CentralPublisher(
    config = testConfig(name = "my-lib"),
    publish = publish,
    central = publish.central!!,
    auth = AUTH,
    signer = signer,
    portal = portal,
  )

private fun stagedFakeJar(): String {
  val path = "/tmp/kolt_publisher_test_input_${platform.posix.getpid()}.jar"
  writeFileAsString(path, "PK fake jar bytes").getOrElse { fail("could not stage fake jar") }
  return path
}

class CentralPublisherTest {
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
    kolt.infra.deleteFile(jar)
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
    kolt.infra.deleteFile(jar)
  }

  @Test
  fun assembleAndUploadMapsUploadAuthRejection() {
    val cp = centralPublisher(portal = portal(Err(PublishError.AuthRejected("x", emptyList()))))
    val jar = stagedFakeJar()

    val error = cp.assembleAndUpload(jar).getError()

    assertTrue(error is PublishError.AuthRejected, "got $error")
    kolt.infra.deleteFile(jar)
  }
}
