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

// Pins each `liftPublishSection` validator branch with a minimal fixture, plus
// the absent-[publish] => null path. Mirrors LiftRepositoriesMapAuthValidatorTest.
class LiftPublishSectionTest {

  private fun bearer(env: String = "PUBLISH_TOKEN") = RawCredentialField.Env(env)

  // --- absent / null ---

  @Test
  fun absentPublishSectionYieldsNull() {
    // Existing configs without [publish] must parse to null (no regression).
    val result = liftPublishSection(null, "kolt.toml")
    assertNull(result.get(), "absent [publish] must lift to null, got error: ${result.getError()}")
  }

  // --- group (2.3) ---

  @Test
  fun rejectsMissingGroup() {
    val raw = RawPublishSection(repository = "https://r.example.com/repo", token = bearer())
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("group" in pf.message, "must name group: ${pf.message}")
    assertEquals("kolt.toml", pf.path)
  }

  @Test
  fun rejectsEmptyGroup() {
    val raw =
      RawPublishSection(group = "", repository = "https://r.example.com/repo", token = bearer())
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("group" in pf.message, "must name group: ${pf.message}")
  }

  @Test
  fun rejectsWhitespaceOnlyGroup() {
    val raw =
      RawPublishSection(
        group = " \t \n",
        repository = "https://r.example.com/repo",
        token = bearer(),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("group" in pf.message, "must name group: ${pf.message}")
  }

  // --- repository (2.4) ---

  @Test
  fun rejectsMissingRepository() {
    val raw = RawPublishSection(group = "com.example", token = bearer())
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("repository" in pf.message, "must name repository: ${pf.message}")
    assertEquals("kolt.toml", pf.path)
  }

  @Test
  fun rejectsEmptyRepository() {
    val raw = RawPublishSection(group = "com.example", repository = "", token = bearer())
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("repository" in pf.message, "must name repository: ${pf.message}")
  }

  @Test
  fun rejectsRelativeRepository() {
    val raw = RawPublishSection(group = "com.example", repository = "repo/path", token = bearer())
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("repository" in pf.message, "must name repository: ${pf.message}")
  }

  @Test
  fun rejectsNonHttpRepositoryScheme() {
    val raw =
      RawPublishSection(group = "com.example", repository = "ftp://r.example.com", token = bearer())
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("repository" in pf.message, "must name repository: ${pf.message}")
  }

  @Test
  fun rejectsRepositoryWithUserinfoWithoutEchoingSecret() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://alice:s3cret@r.example.com/repo",
        token = bearer(),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("userinfo" in pf.message, "must name userinfo: ${pf.message}")
    assertTrue("s3cret" !in pf.message, "must not echo the embedded secret: ${pf.message}")
  }

  // --- auth required (匿名公開非対応; design Issue-3) ---

  @Test
  fun rejectsMissingAuth() {
    val raw = RawPublishSection(group = "com.example", repository = "https://r.example.com/repo")
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("auth" in pf.message || "token" in pf.message, "must mention auth: ${pf.message}")
    assertEquals("kolt.toml", pf.path)
  }

  // --- mutex / pair (3.2) ---

  @Test
  fun rejectsTokenWithUsername() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        token = RawCredentialField.Env("T"),
        username = "alice",
        password = RawCredentialField.Env("P"),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("token" in pf.message, "must name token: ${pf.message}")
    assertTrue(
      "username" in pf.message || "password" in pf.message,
      "must mention basic field: ${pf.message}",
    )
    assertTrue("exclusive" in pf.message, "must explain mutex: ${pf.message}")
  }

  @Test
  fun rejectsUsernameWithoutPassword() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        username = "alice",
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("password" in pf.message, "must name missing password: ${pf.message}")
  }

  @Test
  fun rejectsPasswordWithoutUsername() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        password = RawCredentialField.Env("P"),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("username" in pf.message, "must name missing username: ${pf.message}")
  }

  // --- literal secret rejected, no echo (3.3) ---

  @Test
  fun rejectsLiteralTokenWithoutEchoing() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        token = RawCredentialField.Literal("s3cret-value"),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("token" in pf.message, "must name token: ${pf.message}")
    assertTrue("env" in pf.message, "must direct to env reference: ${pf.message}")
    assertFalse("s3cret-value" in pf.message, "must not echo secret: ${pf.message}")
  }

  @Test
  fun rejectsLiteralPasswordWithoutEchoing() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        username = "alice",
        password = RawCredentialField.Literal("s3cret-value"),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue("password" in pf.message, "must name password: ${pf.message}")
    assertTrue("env" in pf.message, "must direct to env reference: ${pf.message}")
    assertFalse("s3cret-value" in pf.message, "must not echo secret: ${pf.message}")
  }

  // --- secret x non-HTTPS non-loopback (3.5) ---

  @Test
  fun rejectsSecretOverNonHttpsToPublicHost() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "http://r.example.com/repo",
        token = bearer(),
      )
    val pf = assertIs<ConfigError.ParseFailed>(liftPublishSection(raw, "kolt.toml").getError())
    assertTrue(
      "HTTPS" in pf.message || "https" in pf.message || "exposure" in pf.message,
      "must name credential-exposure risk: ${pf.message}",
    )
  }

  @Test
  fun acceptsSecretOverHttpToLoopback() {
    for (host in listOf("127.0.0.1", "localhost", "[::1]")) {
      val raw =
        RawPublishSection(
          group = "com.example",
          repository = "http://$host:8080/repo",
          token = bearer(),
        )
      val section =
        assertNotNull(
          liftPublishSection(raw, "kolt.toml").get(),
          "loopback http must be accepted for $host",
        )
      assertEquals("http://$host:8080/repo", section.repository)
    }
  }

  // --- accept: Bearer ---

  @Test
  fun acceptsBearer() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        token = RawCredentialField.Env("PUBLISH_TOKEN"),
      )
    val section = assertNotNull(liftPublishSection(raw, "kolt.toml").get())
    assertEquals("com.example", section.group)
    assertEquals("https://r.example.com/repo", section.repository)
    val auth = assertIs<PublishAuthSpec.Bearer>(section.auth)
    assertEquals("PUBLISH_TOKEN", auth.tokenEnv)
  }

  // --- accept: Basic ---

  @Test
  fun acceptsBasic() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        username = "owner",
        password = RawCredentialField.Env("GITHUB_TOKEN"),
      )
    val section = assertNotNull(liftPublishSection(raw, "kolt.toml").get())
    val auth = assertIs<PublishAuthSpec.Basic>(section.auth)
    assertEquals("owner", auth.username)
    assertEquals("GITHUB_TOKEN", auth.passwordEnv)
  }

  // --- secret model holds no value (redaction by construction) ---

  @Test
  fun publishAuthSpecHoldsOnlyEnvVarName() {
    val bearer = PublishAuthSpec.Bearer("MY_TOKEN")
    assertEquals("MY_TOKEN", bearer.tokenEnv)
    val basic = PublishAuthSpec.Basic("alice", "MY_PASS")
    assertEquals("MY_PASS", basic.passwordEnv)
  }

  // --- optional POM metadata accepted but not required (2.5) ---

  @Test
  fun acceptsOptionalPomMetadata() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        token = bearer(),
        description = "a library",
        url = "https://example.com/project",
        licenses = listOf(RawPomLicense(name = "Apache-2.0", url = "https://apache.org/l")),
        developers = listOf(RawPomDeveloper(name = "Alice", email = "a@example.com")),
        scm = RawPomScm(url = "https://github.com/x/y", connection = "scm:git:..."),
      )
    val section = assertNotNull(liftPublishSection(raw, "kolt.toml").get())
    assertEquals("a library", section.pom.description)
    assertEquals("https://example.com/project", section.pom.url)
    assertEquals(listOf(PomLicense("Apache-2.0", "https://apache.org/l")), section.pom.licenses)
    assertEquals(listOf(PomDeveloper("Alice", "a@example.com")), section.pom.developers)
    assertEquals(PomScm("https://github.com/x/y", "scm:git:..."), section.pom.scm)
  }

  @Test
  fun acceptsWithoutPomMetadata() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        token = bearer(),
      )
    val section = assertNotNull(liftPublishSection(raw, "kolt.toml").get())
    assertEquals(PomMetadata(), section.pom)
  }

  // --- sources toggle (1.2) ---

  @Test
  fun sourcesDefaultsToFalse() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        token = bearer(),
      )
    val section = assertNotNull(liftPublishSection(raw, "kolt.toml").get())
    assertFalse(section.sources, "omitted sources must lift to false")
  }

  @Test
  fun sourcesTrueLiftsThrough() {
    val raw =
      RawPublishSection(
        group = "com.example",
        repository = "https://r.example.com/repo",
        token = bearer(),
        sources = true,
      )
    val section = assertNotNull(liftPublishSection(raw, "kolt.toml").get())
    assertTrue(section.sources, "sources = true must lift to true")
  }
}
