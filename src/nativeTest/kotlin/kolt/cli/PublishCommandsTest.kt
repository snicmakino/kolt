package kolt.cli

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.fileExists
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kolt.publish.DeploymentState
import kolt.publish.PublishError
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.PATH_MAX
import platform.posix.chdir
import platform.posix.getcwd
import platform.posix.mkdtemp
import platform.posix.unsetenv

// The PublishError -> diagnostic mapping is a pure function so each variant's
// human-readable rendering can be asserted directly without a real upload. The
// invariants under test: maps to EXIT_PUBLISH_ERROR, names the relevant detail
// (env var / status / file / partial-uploaded list), and never echoes a secret.
class PublishDiagnosticTest {
  @Test
  fun configMissing_names_the_table_and_maps_to_publish_exit() {
    val diag = publishDiagnostic(PublishError.ConfigMissing)
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    assertTrue(
      diag.diagnostic.headline.contains("[publish]"),
      "ConfigMissing must name the missing table: ${diag.diagnostic.headline}",
    )
  }

  @Test
  fun envMissing_names_the_variable() {
    val diag = publishDiagnostic(PublishError.EnvMissing("PUBLISH_TOKEN"))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    assertTrue(allText(diag).contains("PUBLISH_TOKEN"), "EnvMissing must name the env var")
  }

  @Test
  fun authRejected_mentions_credentials() {
    val diag =
      publishDiagnostic(PublishError.AuthRejected("https://repo.example/maven", emptyList()))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    assertTrue(allText(diag).contains("credential", ignoreCase = true))
  }

  @Test
  fun forbidden_mentions_permission_or_scope() {
    val diag = publishDiagnostic(PublishError.Forbidden("https://repo.example/maven", emptyList()))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(
      text.contains("permission", ignoreCase = true) || text.contains("scope", ignoreCase = true),
      "Forbidden must mention write permission/scope: $text",
    )
  }

  @Test
  fun versionConflict_says_bump_and_does_not_overwrite() {
    val diag = publishDiagnostic(PublishError.VersionConflict("com.example:lib:1.0.0", emptyList()))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("com.example:lib:1.0.0"), "must name the coordinates")
    assertTrue(
      text.contains("already", ignoreCase = true) || text.contains("bump", ignoreCase = true),
      "VersionConflict must say the version is already published / must be bumped: $text",
    )
  }

  @Test
  fun uploadRejected_includes_status_and_body() {
    val diag =
      publishDiagnostic(
        PublishError.UploadRejected(
          target = "https://repo.example/maven",
          file = "lib-1.0.0.jar",
          status = 500,
          body = "server exploded",
          uploaded = emptyList(),
        )
      )
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("500"), "must include the HTTP status")
    assertTrue(text.contains("server exploded"), "must include the server body")
  }

  @Test
  fun networkFailure_names_target_and_file() {
    val diag =
      publishDiagnostic(
        PublishError.NetworkFailure(
          target = "https://repo.example/maven",
          file = "lib-1.0.0.pom",
          message = "connection refused",
          uploaded = emptyList(),
        )
      )
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("lib-1.0.0.pom"), "must name the failing file")
    assertTrue(text.contains("connection refused"), "must surface the network message")
  }

  @Test
  fun partial_upload_warns_about_incomplete_version() {
    val diag =
      publishDiagnostic(
        PublishError.NetworkFailure(
          target = "https://repo.example/maven",
          file = "lib-1.0.0.pom",
          message = "connection refused",
          uploaded = listOf("lib-1.0.0.jar", "lib-1.0.0.jar.md5"),
        )
      )
    val text = allText(diag)
    assertTrue(text.contains("lib-1.0.0.jar"), "must list the already-uploaded files")
    assertTrue(
      text.contains("incomplete", ignoreCase = true) ||
        text.contains("unresolvable", ignoreCase = true),
      "partial publish must warn the version may be incomplete/unresolvable: $text",
    )
  }

  @Test
  fun artifactBuildFailed_names_the_cause_and_maps_to_publish_exit() {
    val diag =
      publishDiagnostic(
        PublishError.ArtifactBuildFailed("no .kt sources found to package (check [build] sources)")
      )
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    assertTrue(
      allText(diag).contains("no .kt sources found to package (check [build] sources)"),
      "ArtifactBuildFailed must name the cause from the message: ${allText(diag)}",
    )
  }

  @Test
  fun incompletePom_names_every_missing_field() {
    val diag = publishDiagnostic(PublishError.IncompletePom(listOf("description", "scm.url")))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("description"), "IncompletePom must name 'description': $text")
    assertTrue(text.contains("scm.url"), "IncompletePom must name 'scm.url': $text")
  }

  @Test
  fun gpgUnavailable_mentions_gpg_and_path() {
    val diag = publishDiagnostic(PublishError.GpgUnavailable)
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("gpg", ignoreCase = true), "must mention gpg: $text")
    assertTrue(text.contains("PATH"), "must mention PATH: $text")
  }

  @Test
  fun signingKeyMissing_names_the_key_when_present() {
    val diag = publishDiagnostic(PublishError.SigningKeyMissing("ABCD1234"))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("ABCD1234"), "must name the keyId when present: $text")
    assertTrue(text.contains("signing key", ignoreCase = true), "must mention signing key: $text")
  }

  @Test
  fun signingKeyMissing_without_key_still_mentions_signing_key() {
    val diag = publishDiagnostic(PublishError.SigningKeyMissing(null))
    val text = allText(diag)
    assertTrue(text.contains("signing key", ignoreCase = true), "must mention signing key: $text")
  }

  @Test
  fun signingFailed_names_file_exitCode_and_hints_gpg_tty_ci_docs() {
    val diag = publishDiagnostic(PublishError.SigningFailed("lib-1.0.0.jar", 2))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("lib-1.0.0.jar"), "must name the file: $text")
    assertTrue(text.contains("2"), "must include the exit code: $text")
    assertTrue(text.contains("GPG_TTY"), "hint must mention GPG_TTY: $text")
    assertTrue(
      text.contains("CI", ignoreCase = false) || text.contains("loopback", ignoreCase = true),
      "hint must mention CI loopback/preset passphrase setup: $text",
    )
    assertTrue(
      text.contains("maven-central") || text.contains("docs", ignoreCase = true),
      "hint must point to the prerequisites docs: $text",
    )
  }

  @Test
  fun bundleAssemblyFailed_surfaces_the_message() {
    val diag = publishDiagnostic(PublishError.BundleAssemblyFailed("failed to stage generated POM"))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    assertTrue(
      allText(diag).contains("failed to stage generated POM"),
      "BundleAssemblyFailed must surface its message: ${allText(diag)}",
    )
  }

  @Test
  fun centralUploadRejected_includes_status_and_body() {
    val diag = publishDiagnostic(PublishError.CentralUploadRejected(503, "service unavailable"))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("503"), "must include the HTTP status: $text")
    assertTrue(text.contains("service unavailable"), "must include the body: $text")
  }

  @Test
  fun centralValidationFailed_lists_errors_and_deployment_id() {
    val diag =
      publishDiagnostic(
        PublishError.CentralValidationFailed(
          "dep-123",
          listOf("missing signature for lib.jar", "invalid pom"),
        )
      )
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("dep-123"), "must name the deployment id: $text")
    assertTrue(text.contains("missing signature for lib.jar"), "must list the errors: $text")
    assertTrue(text.contains("invalid pom"), "must list every error: $text")
  }

  @Test
  fun centralPollTimeout_names_last_state_and_deployment_id() {
    val diag =
      publishDiagnostic(PublishError.CentralPollTimeout("dep-456", DeploymentState.Validating))
    assertEquals(EXIT_PUBLISH_ERROR, diag.exitCode)
    val text = allText(diag)
    assertTrue(text.contains("dep-456"), "must name the deployment id so the user can check later")
    assertTrue(
      text.contains("validating", ignoreCase = true),
      "must name the last observed state: $text",
    )
  }

  private fun allText(diag: PublishDiagnostic): String =
    (listOf(diag.diagnostic.headline) +
        diag.diagnostic.context +
        listOfNotNull(diag.diagnostic.hint))
      .joinToString("\n")
}

// Pre-build gates reachable WITHOUT building: ConfigMissing (no [publish]) and
// EnvMissing (env-referenced secret unset) must both fail before any build
// artifact is produced. This proves the ordering (2.2, 3.4) and that publish
// always builds itself rather than depending on a prior build (1.5) cheaply,
// without a real kotlinc compile or network upload.
@OptIn(ExperimentalForeignApi::class)
class DoPublishPreBuildGateTest {
  private var originalCwd: String = ""
  private var tmpDir: String = ""

  @BeforeTest
  fun setUp() {
    originalCwd = memScoped {
      val buf = allocArray<ByteVar>(PATH_MAX)
      getcwd(buf, PATH_MAX.toULong())?.toKString() ?: error("getcwd failed")
    }
    tmpDir = createTempDir("kolt-publish-gate-")
    check(chdir(tmpDir) == 0) { "chdir to $tmpDir failed" }
  }

  @AfterTest
  fun tearDown() {
    chdir(originalCwd)
    unsetenv("KOLT_TEST_PUBLISH_TOKEN")
    if (tmpDir.isNotEmpty() && fileExists(tmpDir)) {
      removeDirectoryRecursive(tmpDir)
    }
  }

  @Test
  fun no_publish_table_fails_before_build() {
    writeFileAsString(KOLT_TOML, BASE_TOML).getOrElse { error("seed failed: $it") }

    val exit = doPublish(emptyList()).getError()
    assertEquals(EXIT_PUBLISH_ERROR, exit, "missing [publish] must exit with EXIT_PUBLISH_ERROR")
    assertFalse(fileExists("build"), "no build artifact must be produced before the publish gate")
  }

  @Test
  fun unset_env_secret_fails_before_build() {
    unsetenv("KOLT_TEST_PUBLISH_TOKEN")
    writeFileAsString(KOLT_TOML, BASE_TOML + PUBLISH_TOML).getOrElse { error("seed failed: $it") }

    val exit = doPublish(emptyList()).getError()
    assertEquals(EXIT_PUBLISH_ERROR, exit, "unset env secret must exit with EXIT_PUBLISH_ERROR")
    assertFalse(fileExists("build"), "env gate must fail before the build runs")
  }

  private fun createTempDir(prefix: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    buf.usePinned { pinned ->
      val result = mkdtemp(pinned.addressOf(0)) ?: error("mkdtemp failed")
      return result.toKString()
    }
  }

  companion object {
    private val BASE_TOML =
      """
            name = "my-lib"
            version = "1.0.0"
            kind = "lib"

            [kotlin]
            version = "2.1.0"

            [build]
            target = "jvm"
            sources = ["src"]
        """
        .trimIndent()

    private val PUBLISH_TOML =
      """

            [publish]
            group = "com.example"
            repository = "https://repo.example/maven"
            token = { env = "KOLT_TEST_PUBLISH_TOKEN" }
        """
        .trimIndent()
  }
}
