package kolt.config

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// End-to-end parseConfig wiring for [publish]: absent => null (no regression),
// present => decoded + lifted. artifactId/version come from top-level name/version (2.6).
class PublishSectionParseTest {

  private val base =
    """
        name = "my-lib"
        version = "0.1.0"
        kind = "lib"

        [kotlin]
        version = "2.1.0"

        [build]
        target = "jvm"
        sources = ["src"]
    """
      .trimIndent()

  @Test
  fun configWithoutPublishStillParses() {
    val config = assertNotNull(parseConfig(base).get())
    assertNull(config.publish, "absent [publish] must leave KoltConfig.publish null")
  }

  @Test
  fun parsesBearerPublishSection() {
    val toml =
      base +
        """

        [publish]
        group = "com.example"
        repository = "https://maven.pkg.github.com/owner/repo"
        token = { env = "PUBLISH_TOKEN" }
      """
          .trimIndent()
    val config = assertNotNull(parseConfig(toml).get())
    val publish = assertNotNull(config.publish)
    assertEquals("com.example", publish.group)
    assertEquals("https://maven.pkg.github.com/owner/repo", publish.repository)
    val auth = assertIs<PublishAuthSpec.Bearer>(publish.auth)
    assertEquals("PUBLISH_TOKEN", auth.tokenEnv)
    // artifactId / version derive from top-level name / version (2.6).
    assertEquals("my-lib", config.name)
    assertEquals("0.1.0", config.version)
  }

  @Test
  fun parsesBasicPublishSectionWithPomMetadata() {
    val toml =
      base +
        """

        [publish]
        group = "com.example"
        repository = "https://nexus.example.com/repo"
        username = "owner"
        password = { env = "NEXUS_PASSWORD" }
        description = "a library"
        url = "https://example.com/project"
        scm = { url = "https://github.com/x/y", connection = "scm:git:https://github.com/x/y.git" }

        [[publish.licenses]]
        name = "Apache-2.0"
        url = "https://www.apache.org/licenses/LICENSE-2.0"

        [[publish.developers]]
        name = "Alice"
        email = "alice@example.com"
      """
          .trimIndent()
    val config = assertNotNull(parseConfig(toml).get())
    val publish = assertNotNull(config.publish)
    val auth = assertIs<PublishAuthSpec.Basic>(publish.auth)
    assertEquals("owner", auth.username)
    assertEquals("NEXUS_PASSWORD", auth.passwordEnv)
    assertEquals("a library", publish.pom.description)
    assertEquals("https://example.com/project", publish.pom.url)
    assertEquals(
      listOf(PomLicense("Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0")),
      publish.pom.licenses,
    )
    assertEquals(listOf(PomDeveloper("Alice", "alice@example.com")), publish.pom.developers)
    assertEquals(
      PomScm("https://github.com/x/y", "scm:git:https://github.com/x/y.git"),
      publish.pom.scm,
    )
  }

  @Test
  fun sourcesOmittedDecodesToFalse() {
    val toml =
      base +
        """

        [publish]
        group = "com.example"
        repository = "https://r.example.com/repo"
        token = { env = "PUBLISH_TOKEN" }
      """
          .trimIndent()
    val config = assertNotNull(parseConfig(toml).get())
    val publish = assertNotNull(config.publish)
    assertEquals(false, publish.sources, "omitted sources must decode to false")
  }

  @Test
  fun sourcesTrueDecodesToTrue() {
    val toml =
      base +
        """

        [publish]
        group = "com.example"
        repository = "https://r.example.com/repo"
        token = { env = "PUBLISH_TOKEN" }
        sources = true
      """
          .trimIndent()
    val config = assertNotNull(parseConfig(toml).get())
    val publish = assertNotNull(config.publish)
    assertEquals(true, publish.sources, "sources = true must decode to true")
  }

  @Test
  fun rejectsNonBooleanSourcesString() {
    val toml =
      base +
        """

        [publish]
        group = "com.example"
        repository = "https://r.example.com/repo"
        token = { env = "PUBLISH_TOKEN" }
        sources = "yes"
      """
          .trimIndent()
    assertIs<ConfigError.ParseFailed>(
      parseConfig(toml).getError(),
      "non-boolean string sources value must yield ParseFailed",
    )
  }

  @Test
  fun rejectsNonBooleanSourcesInt() {
    val toml =
      base +
        """

        [publish]
        group = "com.example"
        repository = "https://r.example.com/repo"
        token = { env = "PUBLISH_TOKEN" }
        sources = 1
      """
          .trimIndent()
    assertIs<ConfigError.ParseFailed>(
      parseConfig(toml).getError(),
      "non-boolean int sources value must yield ParseFailed",
    )
  }

  @Test
  fun rejectsLiteralSecretThroughParseConfig() {
    val toml =
      base +
        """

        [publish]
        group = "com.example"
        repository = "https://r.example.com/repo"
        token = "literal-secret"
      """
          .trimIndent()
    val err = assertIs<ConfigError.ParseFailed>(parseConfig(toml).getError())
    assertEquals(false, "literal-secret" in err.message, "must not echo secret: ${err.message}")
  }
}
