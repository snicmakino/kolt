package kolt.config

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Pins the Central branch of `liftPublishSection`: [publish.central] presence as
// opt-in (2.1), publishing-mode parse + default (2.2), optional signing key (2.3),
// Basic-only auth with Bearer rejected (2.4), literal-secret rejection reused (2.5),
// and the repository/central mutex (2.8). Mirrors LiftPublishSectionTest style.
class LiftPublishSectionCentralTest {

  private fun env(name: String = "PORTAL_PASS") = RawCredentialField.Env(name)

  private fun basicCentral(
    publishing: String? = null,
    signingKey: String? = null,
    repository: String? = null,
  ) =
    RawPublishSection(
      group = "com.example",
      repository = repository,
      username = "portal-user",
      password = env(),
      central = RawCentralSection(publishing = publishing, signingKey = signingKey),
    )

  // --- opt-in: presence of [publish.central] selects Central (2.1) ---

  @Test
  fun absentCentralLeavesGenericPathSelected() {
    // Generic path: central must be null and repository must stay user-supplied.
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        token = env("PUBLISH_TOKEN"),
      )
    val section = assertNotNull(liftPublishSection(raw, "kolt.toml").get())
    assertNull(section.central, "absent [publish.central] must leave central null")
    assertEquals("https://r.example.com/repo", section.repository)
  }

  @Test
  fun presentCentralSelectsCentralAndFillsFixedRepository() {
    val section = assertNotNull(liftPublishSection(basicCentral(), "kolt.toml").get())
    val central = assertNotNull(section.central, "[publish.central] presence must select Central")
    assertEquals(PublishingMode.UserManaged, central.publishingMode)
    // repository stays a non-null String, filled with the fixed Central base.
    assertEquals(CENTRAL_PORTAL_BASE, section.repository)
    assertEquals("https://central.sonatype.com", CENTRAL_PORTAL_BASE)
  }

  // --- repository / central mutex (2.8) ---

  @Test
  fun rejectsCentralWithExplicitRepository() {
    val raw = basicCentral(repository = "https://r.example.com/repo")
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("repository" in pf.message, "must name repository conflict: ${pf.message}")
    assertTrue("central" in pf.message, "must name central: ${pf.message}")
    assertEquals("kolt.toml", pf.path)
  }

  // --- auth: Basic required, Bearer rejected (2.4) ---

  @Test
  fun rejectsBearerAuthForCentral() {
    val raw =
      RawPublishSection(
        group = "com.example",
        token = env("PORTAL_TOKEN"),
        central = RawCentralSection(),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue(
      "token" in pf.message || "Basic" in pf.message || "username" in pf.message,
      "must explain Basic-only requirement: ${pf.message}",
    )
    assertEquals("kolt.toml", pf.path)
  }

  @Test
  fun acceptsBasicAuthForCentral() {
    val section = assertNotNull(liftPublishSection(basicCentral(), "kolt.toml").get())
    val auth = assertIs<PublishAuthSpec.Basic>(section.auth)
    assertEquals("portal-user", auth.username)
    assertEquals("PORTAL_PASS", auth.passwordEnv)
  }

  // --- literal secret rejected, no echo (2.5, reused logic) ---

  @Test
  fun rejectsLiteralPasswordForCentralWithoutEchoing() {
    val raw =
      RawPublishSection(
        group = "com.example",
        username = "portal-user",
        password = RawCredentialField.Literal("s3cret-value"),
        central = RawCentralSection(),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("password" in pf.message, "must name password: ${pf.message}")
    assertTrue("env" in pf.message, "must direct to env reference: ${pf.message}")
    assertFalse("s3cret-value" in pf.message, "must not echo secret: ${pf.message}")
  }

  // --- publishing mode parse + default (2.2) ---

  @Test
  fun publishingModeDefaultsToUserManagedWhenAbsent() {
    val section =
      assertNotNull(liftPublishSection(basicCentral(publishing = null), "kolt.toml").get())
    assertEquals(PublishingMode.UserManaged, assertNotNull(section.central).publishingMode)
  }

  @Test
  fun publishingUserManagedParses() {
    val section =
      assertNotNull(
        liftPublishSection(basicCentral(publishing = "user_managed"), "kolt.toml").get()
      )
    assertEquals(PublishingMode.UserManaged, assertNotNull(section.central).publishingMode)
  }

  @Test
  fun publishingAutomaticParses() {
    val section =
      assertNotNull(liftPublishSection(basicCentral(publishing = "automatic"), "kolt.toml").get())
    assertEquals(PublishingMode.Automatic, assertNotNull(section.central).publishingMode)
  }

  @Test
  fun rejectsUnknownPublishingMode() {
    val raw = basicCentral(publishing = "auto")
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("publishing" in pf.message, "must name publishing field: ${pf.message}")
    assertEquals("kolt.toml", pf.path)
  }

  // --- optional signing key (2.3) ---

  @Test
  fun signingKeyDefaultsToNull() {
    val section =
      assertNotNull(liftPublishSection(basicCentral(signingKey = null), "kolt.toml").get())
    assertNull(assertNotNull(section.central).signingKeyId)
  }

  @Test
  fun signingKeyLiftsThrough() {
    val section =
      assertNotNull(liftPublishSection(basicCentral(signingKey = "0xDEADBEEF"), "kolt.toml").get())
    assertEquals("0xDEADBEEF", assertNotNull(section.central).signingKeyId)
  }
}
