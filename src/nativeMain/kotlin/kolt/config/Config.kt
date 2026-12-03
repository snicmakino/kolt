package kolt.config

import com.akuleshov7.ktoml.Toml
import com.akuleshov7.ktoml.TomlInputConfig
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.output.RenderedDiagnostic
import kolt.infra.output.Severity
import kolt.infra.redactUrlUserinfo
import kolt.resolve.compareVersions
import kolt.usertool.RawToolEntry
import kolt.usertool.ToolEntry
import kolt.usertool.ToolSectionParseError
import kolt.usertool.parseToolSection
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient

const val MAVEN_CENTRAL_BASE = "https://repo1.maven.org/maven2"

// Sonatype Central Portal upload base. Fixed (not user-chosen): selecting the
// Central path fills PublishSection.repository with this so the field stays a
// non-null String for #21's Publisher consumers, even though the Central path
// uses PortalClient's own endpoint rather than a generic PUT to this URL.
const val CENTRAL_PORTAL_BASE = "https://central.sonatype.com"

// Kotlin/Native target identifiers, matching `KonanTarget.<n>.name`. Gradle
// Module Metadata uses snake_case variants of these (`linux_x64` etc.); the
// schema-to-metadata mapping lives inside NativeResolver.
val NATIVE_TARGETS = setOf("linuxX64", "linuxArm64", "macosArm64", "mingwX64")

val VALID_TARGETS = setOf("jvm") + NATIVE_TARGETS

// Targets kolt used to accept, mapped to the reason every rejection path
// (`[build] target`, `[build.targets.<name>]`, `--target`, `kolt new --target`)
// prints instead of the generic valid-targets list.
val REMOVED_TARGETS =
  mapOf(
    "macosX64" to
      "Kotlin 2.5.0 removed the macosX64 target and ships no Intel macOS toolchain; use macosArm64"
  )

val VALID_KINDS = setOf("app", "lib")

// ADR 0023 §1: `kind = "lib"` forbids `[build] main`.
private const val LIB_WITH_MAIN_ERROR = "main has no meaning for a library; remove it"

// ADR 0023 §1: `kind = "app"` requires `[build] main`.
private const val APP_WITHOUT_MAIN_ERROR = "[build] main is required for kind = \"app\""

// Maps a schema-level KonanTarget identifier (camelCase, e.g. `linuxX64`) to
// the snake_case form used by both konanc CLI (`-target linux_x64`) and the
// `org.jetbrains.kotlin.native.target` attribute in Gradle Module Metadata.
// Precondition: `target in NATIVE_TARGETS`. The regex form is total so it
// never throws; callers are responsible for validating the input first.
fun konanTargetGradleName(target: String): String =
  target.replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase()

sealed class ConfigError {
  // Optional fields default to null so single-argument construction
  // (`ParseFailed("...")`) stays valid; the ktoml-origin parse path that
  // knows the file path and line number fills them so error rendering can
  // include line / key / Did-you-mean context.
  data class ParseFailed(
    val message: String,
    val path: String? = null,
    val lineNo: Int? = null,
    val keyPath: String? = null,
    val suggestion: String? = null,
  ) : ConfigError()
}

@Serializable
data class CinteropConfig(
  val name: String,
  val def: String,
  @SerialName("package") val packageName: String? = null,
)

@Serializable
data class KotlinSection(
  val version: String,
  val compiler: String? = null,
  val plugins: Map<String, Boolean> = emptyMap(),
) {
  // Compiler/daemon/toolchain selection uses this. `version` alone stays the
  // language/API version (lockfile key, -language-version flag). When
  // `compiler` is unset, the two collapse — identical to pre-#162 behavior.
  val effectiveCompiler: String
    get() = compiler ?: version
}

@Serializable
data class BuildSection(
  val target: String,
  @SerialName("jvm_target") val jvmTarget: String = "25",
  val jdk: String? = null,
  val main: String?,
  val sources: List<String>,
  @SerialName("test_sources") val testSources: List<String> = listOf("test"),
  val resources: List<String> = emptyList(),
  @SerialName("test_resources") val testResources: List<String> = emptyList(),
  // Per-target leaf source dirs, keyed by target identifier (ADR 0035 §2).
  // Additive to `sources`; the active target's entry augments the common set.
  // @Transient because BuildTargetConfig is not @Serializable — ktoml decodes
  // the wire shape into RawBuildSection.targets, and parseConfig lifts it here.
  @Transient val targets: Map<String, BuildTargetConfig> = emptyMap(),
)

// Per-target leaf declaration. ADR 0035 §5 (amended #463): `sources` and
// `test_sources` are admitted; per-target dependencies / cinterop are still
// rejected as unknown keys.
data class BuildTargetConfig(
  val sources: List<String>,
  val testSources: List<String> = emptyList(),
)

// Wire shape of a `[build.targets.X]` table.
@Serializable
internal data class BuildTargetEntry(
  val sources: List<String> = emptyList(),
  @SerialName("test_sources") val testSources: List<String> = emptyList(),
)

@Serializable data class FmtSection(val style: String = "google")

@Serializable
data class TestSection(
  @SerialName("sys_props") val sysProps: Map<String, SysPropValue> = emptyMap()
)

@Serializable
data class RunSection(
  @SerialName("sys_props") val sysProps: Map<String, SysPropValue> = emptyMap()
)

@Serializable
data class Repository(
  val name: String,
  val url: String,
  @Transient val auth: RepositoryAuth? = null,
)

// Publish-side coordinates + auth + optional POM metadata, lifted from
// [publish]. Anonymous publishing is unsupported, so `auth` is non-null.
// The auth spec carries only env-var names, never secret values — this is the
// type-level redaction invariant (see liftPublishSection).
data class PublishSection(
  val group: String,
  val repository: String,
  val auth: PublishAuthSpec,
  val pom: PomMetadata,
  val sources: Boolean = false,
  // Non-null selects the Sonatype Central Portal path; null leaves the generic
  // Maven repository PUT path (#21) selected.
  val central: CentralPublishSpec? = null,
)

enum class PublishingMode {
  UserManaged,
  Automatic,
}

data class CentralPublishSpec(
  val publishingMode: PublishingMode,
  // gpg --local-user selector; null lets gpg pick its default signing key.
  val signingKeyId: String? = null,
)

sealed class PublishAuthSpec {
  data class Bearer(val tokenEnv: String) : PublishAuthSpec()

  data class Basic(val username: String, val passwordEnv: String) : PublishAuthSpec()
}

data class PomMetadata(
  val description: String? = null,
  // Project homepage. Distinct from PublishSection.repository (upload target).
  val url: String? = null,
  val licenses: List<PomLicense> = emptyList(),
  val developers: List<PomDeveloper> = emptyList(),
  val scm: PomScm? = null,
)

data class PomLicense(val name: String, val url: String? = null)

data class PomDeveloper(val name: String, val email: String? = null)

data class PomScm(val url: String? = null, val connection: String? = null)

@Serializable
data class KoltConfig(
  val name: String,
  val version: String,
  val kind: String = "app",
  val kotlin: KotlinSection,
  val build: BuildSection,
  val fmt: FmtSection = FmtSection(),
  val dependencies: Map<String, String> = emptyMap(),
  @SerialName("test-dependencies") val testDependencies: Map<String, String> = emptyMap(),
  val repositories: Map<String, Repository> =
    mapOf("central" to Repository(name = "central", url = MAVEN_CENTRAL_BASE, auth = null)),
  val cinterop: List<CinteropConfig> = emptyList(),
  // [classpaths.<name>] declares a named, resolvable jar bundle independent
  // of [dependencies]. Bundles feed sysprop values via SysPropValue.ClasspathRef
  // and are persisted into kolt.lock under classpathBundles. The TOML shape is
  // identical to [dependencies] (`"group:artifact" = "version"`), so the value
  // type stays a plain Map<String, String> rather than a wrapper data class.
  val classpaths: Map<String, Map<String, String>> = emptyMap(),
  // [tools.<alias>] declares per-project runnable jar tools (ktlint / detekt / ...).
  // Validated by ToolSectionParse, isolated from [dependencies] / [classpaths].
  // ktoml never decodes into KoltConfig directly (RawKoltConfig owns the wire
  // shape via RawToolEntry), so this field is @Transient to avoid forcing
  // ToolEntry / Coordinate to be @Serializable across kolt.usertool / kolt.resolve.
  // See design.md §Components / ToolSection.
  @Transient val tools: Map<String, ToolEntry> = emptyMap(),
  @SerialName("test") val testSection: TestSection = TestSection(),
  @SerialName("run") val runSection: RunSection = RunSection(),
  // De-sugared from RawPublishSection by liftPublishSection. @Transient because
  // PublishSection / PublishAuthSpec are not @Serializable (and must not be —
  // the auth spec deliberately holds no secret value to serialize).
  @Transient val publish: PublishSection? = null,
)

// Strict-unknown-keys lets a typo in a top-level section (`[koltn]` for
// `[kotlin]`) surface as a `ParseFailed` instead of silently being dropped;
// the catch path below uses parseUnknownKey to attach a Did-you-mean hint
// for top-level typos.
private val toml = Toml(inputConfig = TomlInputConfig(ignoreUnknownNames = false))

// Two-tier parse: ktoml deserializes into the Raw* classes (target/main/sources
// optional, plus `targets` map for `[build.targets.X]`). parseConfig then
// validates and de-sugars into the public KoltConfig/BuildSection where
// `target` is non-null. Keeping the public schema unchanged lets the 22-odd
// `config.build.target` consumers stay typed as String.
@Serializable
internal data class RawBuildSection(
  val target: String? = null,
  @SerialName("jvm_target") val jvmTarget: String = "25",
  val jdk: String? = null,
  val main: String? = null,
  val sources: List<String>,
  @SerialName("test_sources") val testSources: List<String> = listOf("test"),
  val resources: List<String> = emptyList(),
  @SerialName("test_resources") val testResources: List<String> = emptyList(),
  val targets: Map<String, BuildTargetEntry>? = null,
)

@Serializable
internal data class RawTestSection(
  @SerialName("sys_props") val sysProps: Map<String, RawSysPropValue> = emptyMap()
)

@Serializable
internal data class RawRunSection(
  @SerialName("sys_props") val sysProps: Map<String, RawSysPropValue> = emptyMap()
)

@Serializable
internal data class RawRepository(
  val url: String? = null,
  val token: RawCredentialField? = null,
  val user: RawCredentialField? = null,
  val password: RawCredentialField? = null,
)

@Serializable internal data class RawPomLicense(val name: String, val url: String? = null)

@Serializable internal data class RawPomDeveloper(val name: String, val email: String? = null)

@Serializable
internal data class RawPomScm(val url: String? = null, val connection: String? = null)

// ktoml-decoded [publish.central]: its presence selects the Central path.
@Serializable
internal data class RawCentralSection(
  val publishing: String? = null,
  @SerialName("signing_key") val signingKey: String? = null,
)

// ktoml-decoded [publish]: all-optional, with secret fields (`token`/`password`)
// typed as RawCredentialField so the `{ env = "VAR" }` vs literal distinction is
// preserved for liftPublishSection to validate. `username` stays a plain String
// (non-secret literal). POM metadata mirrors the design TOML shape.
@Serializable
internal data class RawPublishSection(
  val group: String? = null,
  val repository: String? = null,
  val token: RawCredentialField? = null,
  val username: String? = null,
  val password: RawCredentialField? = null,
  val description: String? = null,
  val url: String? = null,
  val licenses: List<RawPomLicense> = emptyList(),
  val developers: List<RawPomDeveloper> = emptyList(),
  val scm: RawPomScm? = null,
  val sources: Boolean = false,
  val central: RawCentralSection? = null,
)

@Serializable
internal data class RawKoltConfig(
  val name: String,
  val version: String,
  val kind: String = "app",
  val kotlin: KotlinSection,
  val build: RawBuildSection,
  val fmt: FmtSection = FmtSection(),
  val dependencies: Map<String, String> = emptyMap(),
  @SerialName("test-dependencies") val testDependencies: Map<String, String> = emptyMap(),
  val repositories: Map<String, RawRepository> =
    mapOf("central" to RawRepository(MAVEN_CENTRAL_BASE)),
  val cinterop: List<CinteropConfig> = emptyList(),
  val classpaths: Map<String, Map<String, String>> = emptyMap(),
  val tools: Map<String, RawToolEntry>? = null,
  val test: RawTestSection? = null,
  val run: RawRunSection? = null,
  val publish: RawPublishSection? = null,
)

private fun validateKind(kind: String): Result<Unit, ConfigError> {
  if (kind !in VALID_KINDS) {
    return Err(
      ConfigError.ParseFailed(
        "invalid kind '$kind' (valid kinds: ${VALID_KINDS.joinToString(", ")})"
      )
    )
  }
  return Ok(Unit)
}

private fun validateTarget(target: String): Result<Unit, ConfigError> {
  REMOVED_TARGETS[target]?.let { reason ->
    return Err(ConfigError.ParseFailed("invalid target '$target': $reason"))
  }
  if (target !in VALID_TARGETS) {
    return Err(
      ConfigError.ParseFailed(
        "invalid target '$target' (valid targets: ${VALID_TARGETS.joinToString(", ")})"
      )
    )
  }
  return Ok(Unit)
}

// Lifts a Map<String, RawSysPropValue> (decoded with all-nullable fields) into
// the typed Map<String, SysPropValue>, attaching offending-key context to any
// shape error. Req 2.1 / 2.2: uniform inline-table value with exactly one of
// { literal, classpath, project_dir } set; otherwise reject naming the key.
private fun liftSysPropsMap(
  raw: Map<String, RawSysPropValue>,
  sectionLabel: String,
): Result<Map<String, SysPropValue>, ConfigError> {
  val out = LinkedHashMap<String, SysPropValue>(raw.size)
  for ((rawKey, rawValue) in raw) {
    val key = rawKey.removeSurrounding("\"")
    val setFields =
      listOfNotNull(
        rawValue.literal?.let { "literal" },
        rawValue.classpath?.let { "classpath" },
        rawValue.projectDir?.let { "project_dir" },
      )
    if (setFields.size != 1) {
      return Err(
        ConfigError.ParseFailed(
          "$sectionLabel \"$key\": value must set exactly one of " +
            "{ literal, classpath, project_dir }, but ${setFields.size} were set: $setFields"
        )
      )
    }
    out[key] =
      when (setFields.single()) {
        "literal" -> SysPropValue.Literal(rawValue.literal!!)
        "classpath" -> SysPropValue.ClasspathRef(rawValue.classpath!!)
        "project_dir" -> SysPropValue.ProjectDir(rawValue.projectDir!!)
        else -> error("unreachable")
      }
  }
  return Ok(out)
}

// Rejects `kolt.toml` (the base file) carrying any credential-related field
// on a repository entry. Shape-blind: both `{ literal = "..." }` and
// `{ env = "..." }` forms trigger the placement-policy message. The
// env-not-supported message (Req 2.3) is emitted later by `liftRepositoriesMap`
// on the merged result, so a user who tries `{ env = ... }` in kolt.toml
// sees the placement message first and, after moving to kolt.local.toml,
// the env-not-supported message (intentional 2-hop in v1.0).
//
// Iteration is in declaration order; the first offending field on the
// first offending repository wins. The error message names the repository
// and the offending field but never the credential value (Req 2.4).
//
// `AuthStateProjection.toDisplayString()`'s "from kolt.local.toml" suffix
// depends on this validator: any credential that reaches the resolver
// provably originated in kolt.local.toml because base-side credentials
// are rejected here. Do not weaken this validator without revisiting
// that display string.
internal fun rejectBaseCredentialFields(
  rawBase: RawKoltConfig,
  basePath: String?,
): Result<Unit, ConfigError.ParseFailed> {
  for ((rawName, repo) in rawBase.repositories) {
    val name = rawName.removeSurrounding("\"")
    val offendingField =
      when {
        repo.token != null -> "token"
        repo.user != null -> "user"
        repo.password != null -> "password"
        else -> null
      } ?: continue
    return Err(
      ConfigError.ParseFailed(
        message =
          "kolt.toml [repositories.$name]: literal $offendingField field. " +
            "kolt.toml is intended to be committed; declare $offendingField in " +
            "kolt.local.toml instead.",
        path = basePath,
      )
    )
  }
  return Ok(Unit)
}

// Lifts a Map<String, RawRepository> into Map<String, Repository>: strips
// quotes around keys (consistent with cleanedDeps), validates url and any
// declared credential fields, and preserves trailing-slash normalization.
//
// `sourceMap` (Map<repoName, Map<field, contributingPath?>>) is consulted on
// rejection to surface ParseFailed.path attributing the offending field to
// kolt.toml or kolt.local.toml. See `repositorySourceMap` for shape.
//
// Validation order (fail-fast, first failure wins):
//   1. url non-empty
//   2. url has no userinfo (`@` before path) — message uses redactUrlUserinfo
//   3. auth mutex: token must not coexist with user / password
//   4. auth pair completeness: user iff password
//   5. auth field non-empty: Literal value must not be empty / all whitespace
//   6. env form unsupported in v1.0 — message directs to literal form
//
// Steps 3 / 4 sit ahead of 5 so a structurally-broken config (e.g. token + user
// without password) gets the mutex / pair message rather than a non-empty error
// on whatever happens to be empty. Step 6 sits last so a misplaced env form
// has already passed the schema sanity checks above before its v1.0-specific
// rejection fires.
internal fun liftRepositoriesMap(
  raw: Map<String, RawRepository>,
  sourceMap: Map<String, Map<String, String?>>,
): Result<Map<String, Repository>, ConfigError> {
  val out = LinkedHashMap<String, Repository>(raw.size)
  for ((rawKey, rawValue) in raw) {
    val name = rawKey.removeSurrounding("\"")
    val urlSource = sourceMap[name]?.get("url")

    // 1. url non-empty
    val url = rawValue.url
    if (url.isNullOrEmpty()) {
      return Err(
        ConfigError.ParseFailed(message = "repository '$name' has no url", path = urlSource)
      )
    }

    // 2. url has no userinfo
    val redacted = redactUrlUserinfo(url)
    if (redacted != url) {
      return Err(
        ConfigError.ParseFailed(
          message =
            "[repositories.$name] url contains userinfo (redacted: '$redacted'); " +
              "declare credentials in the token field or the user / password fields instead",
          path = urlSource,
        )
      )
    }

    // 3. auth mutex
    if (rawValue.token != null && (rawValue.user != null || rawValue.password != null)) {
      val other = if (rawValue.user != null) "user" else "password"
      return Err(
        ConfigError.ParseFailed(
          message =
            "[repositories.$name] token is mutually exclusive with $other; " +
              "use either token (Bearer) or user + password (Basic), not both",
          path = sourceMap[name]?.get("token"),
        )
      )
    }

    // 4. pair completeness
    if ((rawValue.user != null) != (rawValue.password != null)) {
      val missing = if (rawValue.user == null) "user" else "password"
      val presentField = if (rawValue.user == null) "password" else "user"
      return Err(
        ConfigError.ParseFailed(
          message =
            "[repositories.$name] $presentField is set without $missing; " +
              "user and password must be declared together",
          path = sourceMap[name]?.get(presentField),
        )
      )
    }

    // 5. non-empty literal check
    for ((fieldName, field) in
      listOf("token" to rawValue.token, "user" to rawValue.user, "password" to rawValue.password)) {
      if (field is RawCredentialField.Literal) {
        if (field.value.isEmpty() || field.value.all { it.isWhitespace() }) {
          return Err(
            ConfigError.ParseFailed(
              message = "[repositories.$name] $fieldName literal value is empty or whitespace-only",
              path = sourceMap[name]?.get(fieldName),
            )
          )
        }
      }
    }

    // 6. env-form not supported in v1.0
    for ((fieldName, field) in
      listOf("token" to rawValue.token, "user" to rawValue.user, "password" to rawValue.password)) {
      if (field is RawCredentialField.Env) {
        return Err(
          ConfigError.ParseFailed(
            message =
              "[repositories.$name] $fieldName = { env = \"...\" } is not supported in v1.0; " +
                "use { literal = \"...\" } in kolt.local.toml",
            path = sourceMap[name]?.get(fieldName),
          )
        )
      }
    }

    // All validators passed; construct typed RepositoryAuth.
    val auth =
      when {
        rawValue.token is RawCredentialField.Literal -> RepositoryAuth.Bearer(rawValue.token.value)
        rawValue.user is RawCredentialField.Literal &&
          rawValue.password is RawCredentialField.Literal ->
          RepositoryAuth.Basic(rawValue.user.value, rawValue.password.value)
        else -> null
      }
    out[name] = Repository(name = name, url = url.trimEnd('/'), auth = auth)
  }
  return Ok(out)
}

private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1")

// Extracts the host of an absolute http(s) URL (no userinfo expected here:
// liftPublishSection only calls this after the scheme check). Strips port and
// any bracketed IPv6 form so loopback comparison works for `[::1]:8080`.
private fun hostOf(url: String): String {
  val afterScheme = url.substringAfter("://", "")
  val authority = afterScheme.substringBefore('/').substringBefore('?')
  val withoutUserinfo = authority.substringAfterLast('@')
  return if (withoutUserinfo.startsWith("[")) {
    // [IPv6]:port — keep the inside of the brackets.
    withoutUserinfo.substringAfter('[').substringBefore(']')
  } else {
    withoutUserinfo.substringBefore(':')
  }
}

// Lifts the ktoml-decoded [publish] table into the public PublishSection,
// validating coordinates and auth. Absent [publish] is valid (a non-publishing
// project) and lifts to null. The secret env-var name is the only thing stored
// in PublishAuthSpec — secret values never enter the model (redaction by
// construction; see PublishSection doc). Anonymous publishing is unsupported
// (design Issue-3), so auth is required.
//
// Validation order (fail-fast, first failure wins), mirroring
// liftRepositoriesMap:
//   1. group non-empty / non-whitespace (2.3)
//   2. repository non-empty + absolute http(s) URL (2.4)
//   3. auth required — at least one of token / username / password (匿名公開非対応)
//   4. mutex: token must not coexist with username / password (3.2)
//   5. pair: username iff password (3.2)
//   6. secret (token / password) must be { env }, not literal — no value echoed (3.3)
//   7. secret over non-HTTPS to a non-loopback host is rejected (3.5; auth is
//      required, so a secret is always present)
//
// Error messages name the offending field and the source file and never echo a
// secret value.
internal fun liftPublishSection(
  raw: RawPublishSection?,
  sourceFile: String,
): Result<PublishSection?, ConfigError> {
  if (raw == null) return Ok(null)

  // 1. group
  val group = raw.group
  if (group.isNullOrEmpty() || group.all { it.isWhitespace() }) {
    return Err(
      ConfigError.ParseFailed(
        message = "[publish] group is missing, empty, or whitespace-only",
        path = sourceFile,
      )
    )
  }

  // 2. repository — Central fixes the upload target, so when [publish.central]
  // is present a user-supplied repository is a conflict (2.8), and the field is
  // back-filled with CENTRAL_PORTAL_BASE to keep PublishSection.repository
  // non-null for #21's consumers. The generic path requires an absolute http(s)
  // URL (validated below).
  val isCentral = raw.central != null
  if (isCentral && raw.repository != null) {
    return Err(
      ConfigError.ParseFailed(
        message =
          "[publish] repository must not be set together with [publish.central]; the Central " +
            "upload target is fixed and is not a user-chosen repository URL",
        path = sourceFile,
      )
    )
  }
  val repository = if (isCentral) CENTRAL_PORTAL_BASE else raw.repository
  if (repository.isNullOrEmpty()) {
    return Err(
      ConfigError.ParseFailed(
        message = "[publish] repository is missing or empty",
        path = sourceFile,
      )
    )
  }
  val isHttp = repository.startsWith("http://")
  val isHttps = repository.startsWith("https://")
  if (!isHttp && !isHttps) {
    return Err(
      ConfigError.ParseFailed(
        message = "[publish] repository must be an absolute http(s) URL, got '$repository'",
        path = sourceFile,
      )
    )
  }
  // userinfo in the repository URL would smuggle a credential into kolt.toml and
  // leak it into upload-failure diagnostics (PublishError.target). Reject it at
  // parse time — same stance as [repositories.<name>] — so no secret can reach
  // the model or the diagnostic surface.
  val redactedRepository = redactUrlUserinfo(repository)
  if (redactedRepository != repository) {
    return Err(
      ConfigError.ParseFailed(
        message =
          "[publish] repository contains userinfo (redacted: '$redactedRepository'); " +
            "supply the secret via token = { env = \"VAR\" } or password = { env = \"VAR\" } instead",
        path = sourceFile,
      )
    )
  }

  // 3. auth required
  if (raw.token == null && raw.username == null && raw.password == null) {
    return Err(
      ConfigError.ParseFailed(
        message =
          "[publish] auth is required (anonymous publishing is unsupported); declare " +
            "either token = { env = \"VAR\" } (Bearer) or username + password = { env = \"VAR\" } (Basic)",
        path = sourceFile,
      )
    )
  }

  // 3b. Central auth must be Basic-shaped (username + password = { env }); the
  // Portal token is a user:pass pair, so a token-only (Bearer) auth is rejected
  // (2.4). literal-secret rejection is handled by the shared step 6 below.
  if (isCentral && raw.token != null) {
    return Err(
      ConfigError.ParseFailed(
        message =
          "[publish] [publish.central] requires Basic auth (username + password = { env = \"VAR\" }); " +
            "the Portal token is a username/password pair, so token (Bearer) is not accepted",
        path = sourceFile,
      )
    )
  }

  // 4. mutex
  if (raw.token != null && (raw.username != null || raw.password != null)) {
    val other = if (raw.username != null) "username" else "password"
    return Err(
      ConfigError.ParseFailed(
        message =
          "[publish] token is mutually exclusive with $other; " +
            "use either token (Bearer) or username + password (Basic), not both",
        path = sourceFile,
      )
    )
  }

  // 5. pair completeness (Basic path; only reachable when token is absent)
  if (raw.token == null && (raw.username != null) != (raw.password != null)) {
    val missing = if (raw.username == null) "username" else "password"
    val present = if (raw.username == null) "password" else "username"
    return Err(
      ConfigError.ParseFailed(
        message =
          "[publish] $present is set without $missing; " +
            "username and password must be declared together",
        path = sourceFile,
      )
    )
  }

  // 6. secret must be { env }, not literal (no value echoed)
  for ((fieldName, field) in listOf("token" to raw.token, "password" to raw.password)) {
    if (field is RawCredentialField.Literal) {
      return Err(
        ConfigError.ParseFailed(
          message =
            "[publish] $fieldName must be an environment-variable reference " +
              "({ env = \"VAR\" }), not a literal value",
          path = sourceFile,
        )
      )
    }
  }

  val auth =
    when {
      raw.token is RawCredentialField.Env -> PublishAuthSpec.Bearer(raw.token.varName)
      raw.password is RawCredentialField.Env ->
        PublishAuthSpec.Basic(raw.username!!, raw.password.varName)
      else -> error("unreachable: auth required and secret env-form checks passed")
    }

  // 7. secret over non-HTTPS to a non-loopback host (auth is required → secret present)
  if (isHttp && hostOf(repository) !in LOOPBACK_HOSTS) {
    return Err(
      ConfigError.ParseFailed(
        message =
          "[publish] repository uses non-HTTPS scheme to a non-loopback host while a publish " +
            "secret is configured (credential-exposure risk); use https or a loopback host",
        path = sourceFile,
      )
    )
  }

  // 8. Central spec — parse the publishing mode (default user-managed) and lift
  // the optional signing key. Unknown modes are rejected (no throw, 2.2).
  val central =
    if (raw.central == null) {
      null
    } else {
      val mode =
        when (raw.central.publishing) {
          null,
          "user_managed" -> PublishingMode.UserManaged
          "automatic" -> PublishingMode.Automatic
          else ->
            return Err(
              ConfigError.ParseFailed(
                message = "[publish.central] publishing must be \"user_managed\" or \"automatic\"",
                path = sourceFile,
              )
            )
        }
      CentralPublishSpec(publishingMode = mode, signingKeyId = raw.central.signingKey)
    }

  return Ok(
    PublishSection(
      group = group,
      repository = repository,
      auth = auth,
      pom =
        PomMetadata(
          description = raw.description,
          url = raw.url,
          licenses = raw.licenses.map { PomLicense(it.name, it.url) },
          developers = raw.developers.map { PomDeveloper(it.name, it.email) },
          scm = raw.scm?.let { PomScm(it.url, it.connection) },
        ),
      sources = raw.sources,
      central = central,
    )
  )
}

// Validates a project-root-relative path string. Rejects: empty string,
// absolute paths (leading "/"), and any sequence of segments that resolves
// outside the project root via ".." (Req 2.4 / 2.5). Accepts ".", trailing
// slashes, and non-existent directories (existence is consumer responsibility,
// see design.md SysPropResolver corner-case table).
internal fun validateProjectRelativePath(rel: String): Result<Unit, ConfigError> {
  if (rel.isEmpty()) {
    return Err(ConfigError.ParseFailed("project_dir must not be empty"))
  }
  if (rel.startsWith("/")) {
    return Err(
      ConfigError.ParseFailed(
        "project_dir must be a project-root-relative path, got absolute path '$rel'"
      )
    )
  }
  val segments = rel.split("/").filter { it.isNotEmpty() }
  var depth = 0
  for (seg in segments) {
    when (seg) {
      "." -> Unit // same directory, no depth change
      ".." -> {
        depth -= 1
        if (depth < 0) {
          return Err(
            ConfigError.ParseFailed(
              "project_dir must stay within the project root, got escaping path '$rel'"
            )
          )
        }
      }
      else -> depth += 1
    }
  }
  return Ok(Unit)
}

// Native targets and library kinds reject the JVM-only schema additions
// loudly rather than silently ignoring them, so configurations that have
// no effect never ship (Req 5.1, 5.2). Library kinds may still declare
// [test.sys_props] and [classpaths.X] (Req 5.3, 5.4) — only [run.sys_props]
// is meaningless there.
private fun validateNewSchemaTargetCompat(
  target: String,
  kind: String,
  classpaths: Map<String, Map<String, String>>,
  testSysProps: Map<String, SysPropValue>,
  runSysProps: Map<String, SysPropValue>,
): Result<Unit, ConfigError> {
  if (target in NATIVE_TARGETS) {
    if (classpaths.isNotEmpty()) {
      return Err(
        ConfigError.ParseFailed(
          "[classpaths.*] is JVM-only and cannot be used with native target '$target'"
        )
      )
    }
    if (testSysProps.isNotEmpty()) {
      return Err(
        ConfigError.ParseFailed(
          "[test.sys_props] is JVM-only and cannot be used with native target '$target'"
        )
      )
    }
    if (runSysProps.isNotEmpty()) {
      return Err(
        ConfigError.ParseFailed(
          "[run.sys_props] is JVM-only and cannot be used with native target '$target'"
        )
      )
    }
  }
  if (kind == "lib" && runSysProps.isNotEmpty()) {
    return Err(
      ConfigError.ParseFailed(
        "[run.sys_props] has no effect for kind = \"lib\" (libraries cannot be run); remove it"
      )
    )
  }
  return Ok(Unit)
}

// Every SysPropValue.ClasspathRef must point at a declared bundle. The
// rendered diagnostic surfaces the offending sysprop key, the missing
// bundle name, and the source file the entry came from (Req 2.3, Req 3.3).
// `testSysPropSources` / `runSysPropSources` map each sysprop key to the
// file that contributed it (overlay wins on collision, mirroring the
// mergeSysProps semantics); the resolved path lands in ParseFailed.path
// so renderConfigError(AsLine) names kolt.local.toml for overlay-sourced
// violations and kolt.toml for base-sourced ones.
private fun validateBundleReferences(
  testSysProps: Map<String, SysPropValue>,
  runSysProps: Map<String, SysPropValue>,
  classpaths: Map<String, Map<String, String>>,
  testSysPropSources: Map<String, String?>,
  runSysPropSources: Map<String, String?>,
): Result<Unit, ConfigError> {
  for ((key, value) in testSysProps) {
    if (value is SysPropValue.ClasspathRef && value.bundleName !in classpaths) {
      return Err(
        ConfigError.ParseFailed(
          message =
            "[test.sys_props] \"$key\": references undeclared classpath bundle '${value.bundleName}'",
          path = testSysPropSources[key],
        )
      )
    }
  }
  for ((key, value) in runSysProps) {
    if (value is SysPropValue.ClasspathRef && value.bundleName !in classpaths) {
      return Err(
        ConfigError.ParseFailed(
          message =
            "[run.sys_props] \"$key\": references undeclared classpath bundle '${value.bundleName}'",
          path = runSysPropSources[key],
        )
      )
    }
  }
  return Ok(Unit)
}

// Per-repository, per-field source attribution: maps the lifted repository
// name (quotes stripped, matching liftRepositoriesMap) to a per-field map
// from the field name (one of "url" / "token" / "user" / "password") to the
// file path that contributed it. Overlay last-write-wins, matching
// mergeRepositories. A field key is absent when neither base nor overlay
// sets it on that repository. A null inner value means the contributing
// file path is unknown (only happens when the caller did not pass `path`
// to parseConfig, e.g. internal tests).
internal fun repositorySourceMap(
  baseRepositories: Map<String, RawRepository>,
  overlayRepositories: Map<String, RawRepository>?,
  basePath: String?,
  overlayPath: String?,
): Map<String, Map<String, String?>> {
  val out =
    LinkedHashMap<String, LinkedHashMap<String, String?>>(
      baseRepositories.size + (overlayRepositories?.size ?: 0)
    )
  for ((rawName, repo) in baseRepositories) {
    val name = rawName.removeSurrounding("\"")
    val inner = out.getOrPut(name) { LinkedHashMap() }
    if (repo.url != null) inner["url"] = basePath
    if (repo.token != null) inner["token"] = basePath
    if (repo.user != null) inner["user"] = basePath
    if (repo.password != null) inner["password"] = basePath
  }
  if (overlayRepositories != null) {
    for ((rawName, repo) in overlayRepositories) {
      val name = rawName.removeSurrounding("\"")
      val inner = out.getOrPut(name) { LinkedHashMap() }
      if (repo.url != null) inner["url"] = overlayPath
      if (repo.token != null) inner["token"] = overlayPath
      if (repo.user != null) inner["user"] = overlayPath
      if (repo.password != null) inner["password"] = overlayPath
    }
  }
  return out
}

// Per-sysprop-key source attribution: maps the lifted key (quotes stripped,
// matching liftSysPropsMap) to the file that contributed it. Overlay keys
// override base keys, matching mergeSysProps' last-write-wins semantics. A
// null value means the contributing file path is unknown (only happens when
// the caller did not pass `path` to parseConfig, e.g. internal tests).
private fun sysPropSourceMap(
  baseSysProps: Map<String, RawSysPropValue>,
  overlaySysProps: Map<String, RawSysPropValue>?,
  basePath: String?,
  overlayPath: String?,
): Map<String, String?> {
  val out = LinkedHashMap<String, String?>(baseSysProps.size + (overlaySysProps?.size ?: 0))
  for (key in baseSysProps.keys) {
    out[key.removeSurrounding("\"")] = basePath
  }
  if (overlaySysProps != null) {
    for (key in overlaySysProps.keys) {
      out[key.removeSurrounding("\"")] = overlayPath
    }
  }
  return out
}

// Walks all SysPropValue.ProjectDir entries in [test.sys_props] and
// [run.sys_props] and applies validateProjectRelativePath, attaching the
// offending sysprop key to the error message (Req 2.4 / 2.5).
private fun validateSysPropsProjectDirs(
  testSysProps: Map<String, SysPropValue>,
  runSysProps: Map<String, SysPropValue>,
): Result<Unit, ConfigError> {
  for ((key, value) in testSysProps) {
    if (value is SysPropValue.ProjectDir) {
      val err = validateProjectRelativePath(value.relativePath).getError()
      if (err is ConfigError.ParseFailed) {
        return Err(ConfigError.ParseFailed("[test.sys_props] \"$key\": ${err.message}"))
      }
    }
  }
  for ((key, value) in runSysProps) {
    if (value is SysPropValue.ProjectDir) {
      val err = validateProjectRelativePath(value.relativePath).getError()
      if (err is ConfigError.ParseFailed) {
        return Err(ConfigError.ParseFailed("[run.sys_props] \"$key\": ${err.message}"))
      }
    }
  }
  return Ok(Unit)
}

// Render a ToolSectionParseError for the existing ConfigError.ParseFailed
// envelope. The detailed `ToolError` sealed (task 3.1) will replace this with
// a structured `tool '<alias>': parse error: ...` prefix; for now we keep the
// message inline so kolt.toml load failures stay loud and self-explanatory.
private fun formatToolSectionParseError(err: ToolSectionParseError): String =
  when (err) {
    is ToolSectionParseError.ForbiddenField ->
      "[tools.${err.alias}]: field '${err.field}' is not allowed in [tools] entries"
    is ToolSectionParseError.InvalidAlias -> "[tools.${err.alias}]: ${err.reason}"
    is ToolSectionParseError.MalformedCoords ->
      "[tools.${err.alias}]: malformed coords '${err.coords}': ${err.reason}"
    is ToolSectionParseError.DuplicateAlias -> "[tools.${err.alias}]: duplicate alias"
    is ToolSectionParseError.MissingCoords -> "[tools.${err.alias}]: 'coords' is required"
  }

// ADR 0035 §2: the scalar `[build] target = "X"` is the required selector of
// the single active target per invocation. `[build.targets.Y]` tables declare
// additive per-target leaf sources and may coexist with the scalar; multiple
// tables are allowed. This supersedes ADR 0023 §3's scalar-XOR-tables exclusion,
// its ">1 table" rejection, and its "one table de-sugars to scalar" rule. A
// config with tables but no scalar `target` is a hard error.
private fun resolveEffectiveTarget(raw: RawBuildSection): Result<String, ConfigError> {
  if (raw.target == null) {
    return Err(ConfigError.ParseFailed("[build] target is required"))
  }
  return Ok(raw.target)
}

// Lifts the ktoml-decoded `[build.targets.X]` tables into the public
// Map<String, BuildTargetConfig>. Keys are de-quoted and each must be a valid
// target identifier (ADR 0035 §2 / R6.1) — an invalid key is a ParseFailed
// rather than a silently-dropped table. Declaration order is preserved.
private fun liftBuildTargets(
  raw: Map<String, BuildTargetEntry>?
): Result<Map<String, BuildTargetConfig>, ConfigError> {
  if (raw == null) return Ok(emptyMap())
  val out = LinkedHashMap<String, BuildTargetConfig>(raw.size)
  for ((rawKey, entry) in raw) {
    val key = rawKey.removeSurrounding("\"")
    REMOVED_TARGETS[key]?.let { reason ->
      return Err(ConfigError.ParseFailed("invalid [build.targets] key '$key': $reason"))
    }
    if (key !in VALID_TARGETS) {
      return Err(
        ConfigError.ParseFailed(
          "invalid [build.targets] key '$key' " +
            "(valid targets: ${VALID_TARGETS.joinToString(", ")})"
        )
      )
    }
    out[key] = BuildTargetConfig(sources = entry.sources, testSources = entry.testSources)
  }
  return Ok(out)
}

// `path` is the kolt.toml location the caller read `tomlString` from,
// surfaced verbatim in the rendered diagnostic when populated. Internal
// validation paths and tests omit it (defaults to null).
//
// `overlayString` / `overlayPath` carry an optional `kolt.local.toml` payload
// to merge into the base before validation. The pair must be both null or both
// non-null; a half-set call is a programmer-error contract surfaced as
// ParseFailed (exceptions are prohibited).
fun parseConfig(
  tomlString: String,
  path: String? = null,
  overlayString: String? = null,
  overlayPath: String? = null,
): Result<KoltConfig, ConfigError> {
  if ((overlayString == null) != (overlayPath == null)) {
    return Err(
      ConfigError.ParseFailed(
        "overlayString and overlayPath must be supplied together or both null"
      )
    )
  }
  return try {
    val rawBase = toml.decodeFromString(RawKoltConfig.serializer(), tomlString)
    // Placement-policy gate: credentials in `kolt.toml` are rejected before
    // the overlay is merged, so the diagnostic path points at the base file
    // even when an overlay is supplied.
    rejectBaseCredentialFields(rawBase, path).getError()?.let {
      return Err(it)
    }
    val rawOverlay: RawLocalOverlayConfig? =
      if (overlayString != null && overlayPath != null) {
        parseLocalOverlay(overlayString, overlayPath).getOrElse {
          return Err(it)
        }
      } else {
        null
      }
    val raw =
      if (rawOverlay != null && overlayPath != null) {
        mergeOverlay(rawBase, rawOverlay, overlayPath).getOrElse {
          return Err(it)
        }
      } else {
        rawBase
      }
    // Validation order is load-bearing: tests match on canonical error
    // substrings per design.md §Components → Config parser kind+main rule.
    validateKind(raw.kind).getError()?.let {
      return Err(it)
    }
    if (raw.kind == "lib" && raw.build.main != null) {
      return Err(ConfigError.ParseFailed(LIB_WITH_MAIN_ERROR))
    }
    if (raw.kind == "app" && raw.build.main == null) {
      return Err(ConfigError.ParseFailed(APP_WITHOUT_MAIN_ERROR))
    }
    raw.build.main?.let { main ->
      validateMainFqn(main).getError()?.let {
        return Err(it)
      }
    }
    val effectiveTarget =
      resolveEffectiveTarget(raw.build).getOrElse {
        return Err(it)
      }
    validateTarget(effectiveTarget).getError()?.let {
      return Err(it)
    }
    val buildTargets =
      liftBuildTargets(raw.build.targets).getOrElse {
        return Err(it)
      }
    raw.kotlin.compiler?.let { compiler ->
      if (compareVersions(compiler, raw.kotlin.version) < 0) {
        return Err(
          ConfigError.ParseFailed(
            "[kotlin] compiler '$compiler' is lower than version '${raw.kotlin.version}' " +
              "(a compiler cannot target a newer language than itself)"
          )
        )
      }
    }
    // ktoml preserves quotes in map keys; strip them.
    val cleanedDeps = raw.dependencies.mapKeys { (key, _) -> key.removeSurrounding("\"") }
    val cleanedTestDeps = raw.testDependencies.mapKeys { (key, _) -> key.removeSurrounding("\"") }
    val repoSources =
      repositorySourceMap(
        baseRepositories = rawBase.repositories,
        overlayRepositories = rawOverlay?.repositories,
        basePath = path,
        overlayPath = overlayPath,
      )
    val cleanedRepos =
      liftRepositoriesMap(raw.repositories, repoSources).getOrElse {
        return Err(it)
      }
    val cleanedClasspaths =
      raw.classpaths
        .mapKeys { (key, _) -> key.removeSurrounding("\"") }
        .mapValues { (_, bundle) -> bundle.mapKeys { (k, _) -> k.removeSurrounding("\"") } }
    val testSysProps =
      liftSysPropsMap(raw.test?.sysProps ?: emptyMap(), "[test.sys_props]").getOrElse {
        return Err(it)
      }
    val runSysProps =
      liftSysPropsMap(raw.run?.sysProps ?: emptyMap(), "[run.sys_props]").getOrElse {
        return Err(it)
      }
    validateNewSchemaTargetCompat(
        target = effectiveTarget,
        kind = raw.kind,
        classpaths = cleanedClasspaths,
        testSysProps = testSysProps,
        runSysProps = runSysProps,
      )
      .getError()
      ?.let {
        return Err(it)
      }
    val testSysPropSources =
      sysPropSourceMap(
        baseSysProps = rawBase.test?.sysProps.orEmpty(),
        overlaySysProps = rawOverlay?.test?.sysProps,
        basePath = path,
        overlayPath = overlayPath,
      )
    val runSysPropSources =
      sysPropSourceMap(
        baseSysProps = rawBase.run?.sysProps.orEmpty(),
        overlaySysProps = rawOverlay?.run?.sysProps,
        basePath = path,
        overlayPath = overlayPath,
      )
    validateBundleReferences(
        testSysProps,
        runSysProps,
        cleanedClasspaths,
        testSysPropSources,
        runSysPropSources,
      )
      .getError()
      ?.let {
        return Err(it)
      }
    validateSysPropsProjectDirs(testSysProps, runSysProps).getError()?.let {
      return Err(it)
    }
    val cleanedTools =
      parseToolSection(raw.tools).getOrElse {
        return Err(ConfigError.ParseFailed(formatToolSectionParseError(it)))
      }
    val publishSection =
      liftPublishSection(raw.publish, path ?: "kolt.toml").getOrElse {
        return Err(it)
      }
    Ok(
      KoltConfig(
        name = raw.name,
        version = raw.version,
        kind = raw.kind,
        kotlin = raw.kotlin,
        build =
          BuildSection(
            target = effectiveTarget,
            jvmTarget = raw.build.jvmTarget,
            jdk = raw.build.jdk,
            main = raw.build.main,
            sources = raw.build.sources,
            testSources = raw.build.testSources,
            resources = raw.build.resources,
            testResources = raw.build.testResources,
            targets = buildTargets,
          ),
        fmt = raw.fmt,
        dependencies = cleanedDeps,
        testDependencies = cleanedTestDeps,
        repositories = cleanedRepos,
        cinterop = raw.cinterop,
        classpaths = cleanedClasspaths,
        tools = cleanedTools,
        testSection = TestSection(testSysProps),
        runSection = RunSection(runSysProps),
        publish = publishSection,
      )
    )
  } catch (e: SerializationException) {
    Err(buildKtomlParseError(e.message, path, tomlString))
  } catch (e: IllegalArgumentException) {
    Err(buildKtomlParseError(e.message, path, tomlString))
  }
}

// Renders a ParseFailed into the writer-ready diagnostic shape. The headline
// already begins with `failed to parse kolt.toml: ...` for ktoml-origin
// errors; legacy validation errors carry a domain-specific message and just
// pass through. Location and key-path lines are only added when populated.
fun renderConfigError(e: ConfigError.ParseFailed): RenderedDiagnostic {
  val context = buildList {
    val location =
      when {
        e.path != null && e.lineNo != null -> "${e.path}:${e.lineNo}"
        e.path != null -> e.path
        else -> null
      }
    if (location != null) add("at $location")
    if (e.keyPath != null) add("key: ${e.keyPath}")
  }
  val hint = e.suggestion?.let { "Did you mean `$it`?" }
  return RenderedDiagnostic(Severity.Error, e.message, context, hint)
}

// Single-line composite for callers that emit a one-line notification
// (watch-mode marker line) or carry the message through a String-typed
// channel (kolt info JSON `parseError`). Equivalent semantically to
// renderConfigError but flattened — preserves path/lineNo/keyPath/suggestion
// rather than dropping them.
fun renderConfigErrorAsLine(e: ConfigError.ParseFailed): String = buildString {
  append(e.message)
  val location =
    when {
      e.path != null && e.lineNo != null -> "${e.path}:${e.lineNo}"
      e.path != null -> e.path
      else -> null
    }
  if (location != null) append(" at ").append(location)
  if (e.keyPath != null) append(" (key: ").append(e.keyPath).append(")")
  if (e.suggestion != null) append(" -- Did you mean `").append(e.suggestion).append("`?")
}

internal fun KoltConfig.isLibrary(): Boolean = kind == "lib"
