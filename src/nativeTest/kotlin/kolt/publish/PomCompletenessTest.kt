package kolt.publish

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.PomDeveloper
import kolt.config.PomLicense
import kolt.config.PomMetadata
import kolt.config.PomScm
import kolt.config.PublishAuthSpec
import kolt.config.PublishSection
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

private fun completeMetadata() =
  PomMetadata(
    description = "A complete sample library",
    url = "https://example.com/project",
    licenses = listOf(PomLicense("Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0")),
    developers = listOf(PomDeveloper("Jane Doe", "jane@example.com")),
    scm = PomScm("https://github.com/o/r", "scm:git:https://github.com/o/r.git"),
  )

private fun section(pom: PomMetadata) =
  PublishSection(
    group = "com.example",
    repository = "https://repo.example.com",
    auth = PublishAuthSpec.Bearer("PUBLISH_TOKEN"),
    pom = pom,
  )

class PomCompletenessTest {
  @Test
  fun allRequiredFieldsPresentReturnsOk() {
    enforceCentralPom(testConfig(), section(completeMetadata())).getOrElse {
      fail("expected Ok when every Central-required field is present, got $it")
    }
  }

  @Test
  fun missingDescriptionIsReported() {
    val pom = completeMetadata().copy(description = null)
    val missing = missingFields(pom)
    assertTrue("description" in missing, "missing must name description: $missing")
  }

  @Test
  fun whitespaceOnlyDescriptionCountsAsMissing() {
    val pom = completeMetadata().copy(description = "   \t \n ")
    val missing = missingFields(pom)
    assertTrue(
      "description" in missing,
      "whitespace-only description must count as missing: $missing",
    )
  }

  @Test
  fun missingUrlIsReported() {
    val pom = completeMetadata().copy(url = null)
    val missing = missingFields(pom)
    assertTrue("url" in missing, "missing must name url: $missing")
  }

  @Test
  fun noLicensesIsReported() {
    val pom = completeMetadata().copy(licenses = emptyList())
    val missing = missingFields(pom)
    assertTrue("licenses" in missing, "missing must name licenses when none present: $missing")
  }

  @Test
  fun licenseWithoutUrlIsReported() {
    val pom = completeMetadata().copy(licenses = listOf(PomLicense("MIT")))
    val missing = missingFields(pom)
    assertTrue("licenses" in missing, "a license without a url must count as incomplete: $missing")
  }

  @Test
  fun licenseWithBlankNameIsReported() {
    val pom = completeMetadata().copy(licenses = listOf(PomLicense("  ", "https://x")))
    val missing = missingFields(pom)
    assertTrue(
      "licenses" in missing,
      "a license with a blank name must count as incomplete: $missing",
    )
  }

  @Test
  fun noDevelopersIsReported() {
    val pom = completeMetadata().copy(developers = emptyList())
    val missing = missingFields(pom)
    assertTrue("developers" in missing, "missing must name developers when none present: $missing")
  }

  @Test
  fun developerWithBlankNameIsReported() {
    val pom = completeMetadata().copy(developers = listOf(PomDeveloper("   ")))
    val missing = missingFields(pom)
    assertTrue(
      "developers" in missing,
      "a developer with a blank name must count as incomplete: $missing",
    )
  }

  @Test
  fun missingScmIsReported() {
    val pom = completeMetadata().copy(scm = null)
    val missing = missingFields(pom)
    assertTrue("scm" in missing, "missing must name scm when absent: $missing")
  }

  @Test
  fun scmMissingConnectionIsReported() {
    val pom =
      completeMetadata().copy(scm = PomScm(url = "https://github.com/o/r", connection = null))
    val missing = missingFields(pom)
    assertTrue("scm" in missing, "scm without a connection must count as incomplete: $missing")
  }

  @Test
  fun scmMissingUrlIsReported() {
    val pom = completeMetadata().copy(scm = PomScm(url = null, connection = "scm:git:x"))
    val missing = missingFields(pom)
    assertTrue("scm" in missing, "scm without a url must count as incomplete: $missing")
  }

  @Test
  fun everyMissingFieldIsCollectedNotShortCircuited() {
    val missing = missingFields(PomMetadata())
    assertEquals(
      setOf("description", "url", "licenses", "developers", "scm"),
      missing.toSet(),
      "all missing required fields must be collected, not short-circuited on the first",
    )
  }

  private fun missingFields(pom: PomMetadata): List<String> {
    val err =
      enforceCentralPom(testConfig(), section(pom)).getError()
        ?: fail("expected Err(IncompletePom) for $pom")
    return err.missing
  }
}
