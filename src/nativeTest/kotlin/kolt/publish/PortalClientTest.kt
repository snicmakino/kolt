package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.PublishingMode
import kolt.config.RepositoryAuth
import kolt.infra.HttpPostError
import kolt.infra.HttpResponse
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

private class FakeTransport(
  private val multipartResult: Result<HttpResponse, HttpPostError>? = null,
  private val bodyResult: Result<HttpResponse, HttpPostError>? = null,
) : HttpTransport {
  var multipartUrl: String? = null
  var multipartFieldName: String? = null
  var multipartFilePath: String? = null
  var multipartHeaders: Map<String, String>? = null
  var multipartCalled = false

  var bodyUrl: String? = null
  var bodyHeaders: Map<String, String>? = null
  var bodyCalled = false

  override fun postMultipart(
    url: String,
    fieldName: String,
    filePath: String,
    headers: Map<String, String>?,
  ): Result<HttpResponse, HttpPostError> {
    multipartCalled = true
    multipartUrl = url
    multipartFieldName = fieldName
    multipartFilePath = filePath
    multipartHeaders = headers
    return multipartResult ?: fail("postMultipart not stubbed")
  }

  override fun postBody(
    url: String,
    headers: Map<String, String>?,
  ): Result<HttpResponse, HttpPostError> {
    bodyCalled = true
    bodyUrl = url
    bodyHeaders = headers
    return bodyResult ?: fail("postBody not stubbed")
  }
}

private val AUTH = RepositoryAuth.Basic("user", "pass")

@OptIn(ExperimentalEncodingApi::class)
private val EXPECTED_BEARER = "Bearer ${Base64.encode("user:pass".encodeToByteArray())}"

class PortalClientTest {
  @Test
  fun uploadBundleReturnsDeploymentIdOn200() {
    val transport = FakeTransport(multipartResult = Ok(HttpResponse(200, "  the-uuid-123  ")))
    val client = PortalClient(AUTH, transport, baseUrl = "https://central.sonatype.com")

    val id =
      client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged).getOrElse {
        fail("expected Ok, got $it")
      }

    assertEquals("the-uuid-123", id)
    assertEquals("bundle", transport.multipartFieldName)
    assertEquals("/tmp/bundle.zip", transport.multipartFilePath)
    assertTrue(
      transport.multipartUrl!!.startsWith("https://central.sonatype.com/api/v1/publisher/upload")
    )
    assertEquals(EXPECTED_BEARER, transport.multipartHeaders?.get("Authorization"))
  }

  @Test
  fun uploadBundleSendsUserManagedPublishingType() {
    val transport = FakeTransport(multipartResult = Ok(HttpResponse(201, "id")))
    val client = PortalClient(AUTH, transport)

    client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged)

    assertTrue(transport.multipartUrl!!.contains("publishingType=USER_MANAGED"))
  }

  @Test
  fun uploadBundleSendsAutomaticPublishingType() {
    val transport = FakeTransport(multipartResult = Ok(HttpResponse(201, "id")))
    val client = PortalClient(AUTH, transport)

    client.uploadBundle("/tmp/bundle.zip", PublishingMode.Automatic)

    assertTrue(transport.multipartUrl!!.contains("publishingType=AUTOMATIC"))
  }

  @Test
  fun uploadBundleMapsUnauthorizedToAuthRejected() {
    val transport = FakeTransport(multipartResult = Ok(HttpResponse(401, "nope")))
    val client = PortalClient(AUTH, transport, baseUrl = "https://central.sonatype.com")

    val error = client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged).getError()

    assertTrue(error is PublishError.AuthRejected, "got $error")
    assertEquals("https://central.sonatype.com", error.target)
    assertEquals(emptyList(), error.uploaded)
  }

  @Test
  fun uploadBundleMapsForbiddenToAuthRejected() {
    val transport = FakeTransport(multipartResult = Ok(HttpResponse(403, "nope")))
    val client = PortalClient(AUTH, transport)

    val error = client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged).getError()

    assertTrue(error is PublishError.AuthRejected, "got $error")
  }

  @Test
  fun uploadBundleMapsOtherNon2xxToCentralUploadRejected() {
    val transport = FakeTransport(multipartResult = Ok(HttpResponse(500, "boom")))
    val client = PortalClient(AUTH, transport)

    val error = client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged).getError()

    assertTrue(error is PublishError.CentralUploadRejected, "got $error")
    assertEquals(500, error.status)
    assertEquals("boom", error.body)
  }

  @Test
  fun uploadBundleMapsNetworkToNetworkFailure() {
    val transport =
      FakeTransport(
        multipartResult = Err(HttpPostError.Network("https://central.sonatype.com", "conn refused"))
      )
    val client = PortalClient(AUTH, transport, baseUrl = "https://central.sonatype.com")

    val error = client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged).getError()

    assertTrue(error is PublishError.NetworkFailure, "got $error")
    assertEquals("bundle", error.file)
    assertEquals(emptyList(), error.uploaded)
  }

  @Test
  fun uploadBundleMapsReadFailedToError() {
    val transport =
      FakeTransport(multipartResult = Err(HttpPostError.ReadFailed("/tmp/bundle.zip")))
    val client = PortalClient(AUTH, transport)

    val error = client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged).getError()

    assertTrue(
      error is PublishError.NetworkFailure || error is PublishError.CentralUploadRejected,
      "got $error",
    )
  }

  @Test
  fun uploadBundleRefusesPlaintextRemoteWithoutSendingCredential() {
    val transport = FakeTransport()
    val client = PortalClient(AUTH, transport, baseUrl = "http://example.com")

    val result = client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged)

    assertTrue(result.getError() != null, "expected failure for plaintext remote")
    assertTrue(!transport.multipartCalled, "transport must not be invoked for plaintext remote")
  }

  @Test
  fun uploadBundleRefusesMalformedBaseUrlWithoutSendingCredential() {
    // A baseUrl with no scheme separator is neither https nor a recognized
    // loopback host, so the guard must fail safe: refuse without invoking the
    // transport (no credential leaves the machine).
    val transport = FakeTransport()
    val client = PortalClient(AUTH, transport, baseUrl = "not-a-valid-url")

    val result = client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged)

    assertTrue(result.getError() != null, "expected failure for malformed base url")
    assertTrue(!transport.multipartCalled, "transport must not be invoked for a malformed base url")
  }

  @Test
  fun uploadBundleAllowsPlaintextLoopback() {
    val transport = FakeTransport(multipartResult = Ok(HttpResponse(200, "id")))
    val client = PortalClient(AUTH, transport, baseUrl = "http://127.0.0.1:8080")

    client.uploadBundle("/tmp/bundle.zip", PublishingMode.UserManaged)

    assertTrue(transport.multipartCalled)
    assertEquals(EXPECTED_BEARER, transport.multipartHeaders?.get("Authorization"))
  }

  @Test
  fun fetchStatusDecodesEachStateString() {
    val cases =
      mapOf(
        "PENDING" to DeploymentState.Pending,
        "VALIDATING" to DeploymentState.Validating,
        "VALIDATED" to DeploymentState.Validated,
        "PUBLISHING" to DeploymentState.Publishing,
        "PUBLISHED" to DeploymentState.Published,
        "FAILED" to DeploymentState.Failed,
        "SOMETHING_NEW" to DeploymentState.Unknown,
      )
    for ((raw, expected) in cases) {
      val body = """{"deploymentState":"$raw","errors":[]}"""
      val transport = FakeTransport(bodyResult = Ok(HttpResponse(200, body)))
      val client = PortalClient(AUTH, transport)

      val status = client.fetchStatus("dep-1").getOrElse { fail("expected Ok for $raw, got $it") }

      assertEquals(expected, status.state, "for raw=$raw")
    }
  }

  @Test
  fun fetchStatusExtractsErrors() {
    val body = """{"deploymentState":"FAILED","errors":["missing signature","bad pom"]}"""
    val transport = FakeTransport(bodyResult = Ok(HttpResponse(200, body)))
    val client = PortalClient(AUTH, transport)

    val status = client.fetchStatus("dep-1").getOrElse { fail("expected Ok, got $it") }

    assertEquals(DeploymentState.Failed, status.state)
    assertEquals(listOf("missing signature", "bad pom"), status.errors)
  }

  @Test
  fun fetchStatusHandlesAbsentErrors() {
    val body = """{"deploymentState":"VALIDATED"}"""
    val transport = FakeTransport(bodyResult = Ok(HttpResponse(200, body)))
    val client = PortalClient(AUTH, transport)

    val status = client.fetchStatus("dep-1").getOrElse { fail("expected Ok, got $it") }

    assertEquals(DeploymentState.Validated, status.state)
    assertEquals(emptyList(), status.errors)
  }

  @Test
  fun fetchStatusSendsBearerAndIdQuery() {
    val transport =
      FakeTransport(bodyResult = Ok(HttpResponse(200, """{"deploymentState":"PENDING"}""")))
    val client = PortalClient(AUTH, transport, baseUrl = "https://central.sonatype.com")

    client.fetchStatus("dep-xyz")

    assertTrue(
      transport.bodyUrl!!.startsWith("https://central.sonatype.com/api/v1/publisher/status")
    )
    assertTrue(transport.bodyUrl!!.contains("id=dep-xyz"))
    assertEquals(EXPECTED_BEARER, transport.bodyHeaders?.get("Authorization"))
  }

  @Test
  fun fetchStatusMapsNon2xxToCentralUploadRejected() {
    val transport = FakeTransport(bodyResult = Ok(HttpResponse(404, "not found")))
    val client = PortalClient(AUTH, transport)

    val error = client.fetchStatus("dep-1").getError()

    assertTrue(error is PublishError.CentralUploadRejected, "got $error")
    assertEquals(404, error.status)
  }

  @Test
  fun fetchStatusMapsMalformedBodyToCentralUploadRejected() {
    val transport = FakeTransport(bodyResult = Ok(HttpResponse(200, "<html>error</html>")))
    val client = PortalClient(AUTH, transport)

    val error = client.fetchStatus("dep-1").getError()

    assertTrue(error is PublishError.CentralUploadRejected, "got $error")
    assertEquals(200, error.status)
    assertEquals("<html>error</html>", error.body)
  }

  @Test
  fun fetchStatusRefusesPlaintextRemoteWithoutSendingCredential() {
    val transport = FakeTransport()
    val client = PortalClient(AUTH, transport, baseUrl = "http://example.com")

    val result = client.fetchStatus("dep-1")

    assertTrue(result.getError() != null, "expected failure for plaintext remote")
    assertTrue(!transport.bodyCalled, "transport must not be invoked for plaintext remote")
  }
}
