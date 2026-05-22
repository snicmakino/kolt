package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.config.CENTRAL_PORTAL_BASE
import kolt.config.PublishingMode
import kolt.config.RepositoryAuth
import kolt.infra.HttpPostError
import kolt.infra.HttpResponse
import kolt.infra.postForBody
import kolt.infra.postMultipartFile
import kolt.infra.redactUrlUserinfo
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

// Decoded Central Portal deployment status. Errors may be absent in the
// response (e.g. before validation has run), in which case the list is empty.
data class DeploymentStatus(val state: DeploymentState, val errors: List<String>)

// Transport seam over kolt.infra.HttpPost so PortalClient can be exercised with
// an in-memory fake — no real network in unit tests (libcurl + a real server in
// the full suite deadlocks subsequent fork tests).
interface HttpTransport {
  fun postMultipart(
    url: String,
    fieldName: String,
    filePath: String,
    headers: Map<String, String>?,
  ): Result<HttpResponse, HttpPostError>

  fun postBody(url: String, headers: Map<String, String>?): Result<HttpResponse, HttpPostError>
}

private object LibcurlHttpTransport : HttpTransport {
  override fun postMultipart(
    url: String,
    fieldName: String,
    filePath: String,
    headers: Map<String, String>?,
  ): Result<HttpResponse, HttpPostError> = postMultipartFile(url, fieldName, filePath, headers)

  override fun postBody(
    url: String,
    headers: Map<String, String>?,
  ): Result<HttpResponse, HttpPostError> = postForBody(url, headers)
}

@Serializable
private data class StatusDto(
  @SerialName("deploymentState") val deploymentState: String? = null,
  val errors: List<String> = emptyList(),
)

private val STATUS_JSON = Json { ignoreUnknownKeys = true }

private val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "localhost")

// Central Portal API client: bundle upload and status polling. The credential
// lives only inside RepositoryAuth.Basic (redacted toString); the base64
// Authorization value is built per request into a local and never stored on a
// field, logged, or surfaced in any error (2.7).
class PortalClient(
  private val auth: RepositoryAuth.Basic,
  private val transport: HttpTransport = LibcurlHttpTransport,
  private val baseUrl: String = CENTRAL_PORTAL_BASE,
) {
  // multipart POST /api/v1/publisher/upload?publishingType=...; the `bundle`
  // part carries the zip. 2xx returns the deployment id (UUID body).
  fun uploadBundle(bundlePath: String, mode: PublishingMode): Result<String, PublishError> {
    val headers =
      authHeader()
        ?: return Err(
          PublishError.NetworkFailure(baseUrl, "bundle", PLAINTEXT_REMOTE_MESSAGE, emptyList())
        )
    val publishingType =
      when (mode) {
        PublishingMode.UserManaged -> "USER_MANAGED"
        PublishingMode.Automatic -> "AUTOMATIC"
      }
    val url = "$baseUrl/api/v1/publisher/upload?publishingType=$publishingType"

    val response =
      transport.postMultipart(url, "bundle", bundlePath, headers).getOrElse { error ->
        return Err(mapTransportError(error, "bundle"))
      }
    return classifyUpload(response)
  }

  // POST /api/v1/publisher/status?id=...; bodyless. 2xx decodes the status JSON.
  fun fetchStatus(deploymentId: String): Result<DeploymentStatus, PublishError> {
    val headers =
      authHeader()
        ?: return Err(
          PublishError.NetworkFailure(baseUrl, "status", PLAINTEXT_REMOTE_MESSAGE, emptyList())
        )
    val url = "$baseUrl/api/v1/publisher/status?id=$deploymentId"

    val response =
      transport.postBody(url, headers).getOrElse { error ->
        return Err(mapTransportError(error, "status"))
      }
    if (response.status !in 200..299) {
      return Err(PublishError.CentralUploadRejected(response.status, response.body))
    }
    val dto =
      try {
        STATUS_JSON.decodeFromString(StatusDto.serializer(), response.body)
      } catch (e: SerializationException) {
        return Err(PublishError.CentralUploadRejected(response.status, response.body))
      }
    return Ok(DeploymentStatus(parseState(dto.deploymentState), dto.errors))
  }

  private fun classifyUpload(response: HttpResponse): Result<String, PublishError> =
    when (response.status) {
      in 200..299 -> Ok(response.body.trim())
      401,
      403 -> Err(PublishError.AuthRejected(baseUrl, emptyList()))
      else -> Err(PublishError.CentralUploadRejected(response.status, response.body))
    }

  private fun mapTransportError(error: HttpPostError, file: String): PublishError =
    when (error) {
      is HttpPostError.Network ->
        PublishError.NetworkFailure(redactUrlUserinfo(error.url), file, error.message, emptyList())
      // The bundle was unreadable before any byte left the machine, so the
      // remote is untouched — closest fit is a network/transport failure naming
      // the file rather than inventing a new variant.
      is HttpPostError.ReadFailed ->
        PublishError.NetworkFailure(baseUrl, file, "failed to read ${error.path}", emptyList())
    }

  // Builds `Authorization: Bearer base64(user:pass)` into a local map. Returns
  // null when the target is plaintext and not loopback so the caller fails
  // WITHOUT leaking the credential over the wire (6.4).
  @OptIn(ExperimentalEncodingApi::class)
  private fun authHeader(): Map<String, String>? {
    if (!credentialSafe(baseUrl)) return null
    val token = Base64.encode("${auth.user}:${auth.password}".encodeToByteArray())
    return mapOf("Authorization" to "Bearer $token")
  }
}

private const val PLAINTEXT_REMOTE_MESSAGE =
  "refusing to send credentials to a non-https, non-loopback host"

private fun credentialSafe(url: String): Boolean {
  val scheme = url.substringBefore("://", "")
  if (scheme.equals("https", ignoreCase = true)) return true
  return hostOf(url) in LOOPBACK_HOSTS
}

private fun hostOf(url: String): String {
  val afterScheme = url.substringAfter("://", "")
  val authority = afterScheme.substringBefore('/').substringBefore('?')
  val withoutUserinfo = authority.substringAfterLast('@')
  return if (withoutUserinfo.startsWith("[")) {
    withoutUserinfo.substringAfter('[').substringBefore(']')
  } else {
    withoutUserinfo.substringBefore(':')
  }
}

private fun parseState(raw: String?): DeploymentState =
  when (raw) {
    "PENDING" -> DeploymentState.Pending
    "VALIDATING" -> DeploymentState.Validating
    "VALIDATED" -> DeploymentState.Validated
    "PUBLISHING" -> DeploymentState.Publishing
    "PUBLISHED" -> DeploymentState.Published
    "FAILED" -> DeploymentState.Failed
    else -> DeploymentState.Unknown
  }
