package kolt.publish

import kolt.config.PublishingMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CentralPublishErrorTest {
  @Test
  fun deploymentStateHasAllSevenValues() {
    assertEquals(
      listOf(
        DeploymentState.Pending,
        DeploymentState.Validating,
        DeploymentState.Validated,
        DeploymentState.Publishing,
        DeploymentState.Published,
        DeploymentState.Failed,
        DeploymentState.Unknown,
      ),
      DeploymentState.entries.toList(),
    )
  }

  @Test
  fun centralPublishReportCarriesAllFields() {
    val report =
      CentralPublishReport(
        coordinates = "com.example:lib:1.0.0",
        deploymentId = "dep-123",
        state = DeploymentState.Validated,
        mode = PublishingMode.UserManaged,
      )
    assertEquals("com.example:lib:1.0.0", report.coordinates)
    assertEquals("dep-123", report.deploymentId)
    assertEquals(DeploymentState.Validated, report.state)
    assertEquals(PublishingMode.UserManaged, report.mode)
  }

  @Test
  fun incompletePomCarriesMissingFields() {
    val error: PublishError = PublishError.IncompletePom(listOf("description", "scm"))
    assertEquals(listOf("description", "scm"), (error as PublishError.IncompletePom).missing)
  }

  @Test
  fun gpgUnavailableIsSingleton() {
    val error: PublishError = PublishError.GpgUnavailable
    assertEquals(PublishError.GpgUnavailable, error)
  }

  @Test
  fun signingKeyMissingCarriesNullableKeyId() {
    assertEquals("ABCD", (PublishError.SigningKeyMissing("ABCD")).keyId)
    assertNull(PublishError.SigningKeyMissing(null).keyId)
  }

  @Test
  fun signingFailedCarriesFileAndExitCode() {
    val error = PublishError.SigningFailed("lib.jar", 2)
    assertEquals("lib.jar", error.file)
    assertEquals(2, error.exitCode)
  }

  @Test
  fun bundleAssemblyFailedCarriesMessage() {
    assertEquals("zip write failed", PublishError.BundleAssemblyFailed("zip write failed").message)
  }

  @Test
  fun centralUploadRejectedCarriesStatusAndBody() {
    val error = PublishError.CentralUploadRejected(409, "conflict")
    assertEquals(409, error.status)
    assertEquals("conflict", error.body)
    assertNull(PublishError.CentralUploadRejected(500, null).body)
  }

  @Test
  fun centralValidationFailedCarriesIdAndErrors() {
    val error = PublishError.CentralValidationFailed("dep-9", listOf("missing signature"))
    assertEquals("dep-9", error.deploymentId)
    assertEquals(listOf("missing signature"), error.errors)
  }

  @Test
  fun centralPollTimeoutCarriesIdAndLastState() {
    val error = PublishError.CentralPollTimeout("dep-7", DeploymentState.Validating)
    assertEquals("dep-7", error.deploymentId)
    assertEquals(DeploymentState.Validating, error.lastState)
  }
}
