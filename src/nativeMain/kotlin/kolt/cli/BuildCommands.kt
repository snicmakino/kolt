package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.build.*
import kolt.build.daemon.BOOTSTRAP_JDK_VERSION
import kolt.build.daemon.DaemonCompilerBackend
import kolt.build.daemon.DaemonIcInvalidatingBackend
import kolt.build.daemon.DaemonPreconditionError
import kolt.build.daemon.DaemonSetup
import kolt.build.daemon.JVM_DAEMON_FINGERPRINT_LENGTH
import kolt.build.daemon.cleanDaemonIcStateForProject
import kolt.build.daemon.formatDaemonPreconditionWarning
import kolt.build.daemon.resolveDaemonPreconditions
import kolt.build.daemon.wipeNativeIcCache
import kolt.build.nativedaemon.NativeDaemonBackend
import kolt.build.nativedaemon.NativeDaemonPreconditionError
import kolt.build.nativedaemon.NativeDaemonSetup
import kolt.build.nativedaemon.formatNativeDaemonPreconditionWarning
import kolt.build.nativedaemon.resolveNativeDaemonPreconditions
import kolt.concurrency.LockError
import kolt.concurrency.LockHandle
import kolt.concurrency.ProjectLock
import kolt.config.*
import kolt.infra.*
import kolt.infra.output.ColorPolicy
import kolt.infra.output.eprintDiagnostic
import kolt.infra.output.eprintError
import kolt.infra.output.eprintNote
import kolt.infra.output.eprintWarning
import kolt.infra.output.maybeStripAnsi
import kolt.resolve.buildClasspath
import kolt.tool.*
import kotlin.time.TimeSource
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

internal const val KOLT_TOML = "kolt.toml"

// The source-mtime cache input for build/test state. Routed through
// effectiveSourceDirs (common + active leaf) so a non-active leaf's changes
// never enter the cache key and selected sources always do (ADR 0035 §3).
internal fun sourcesNewestMtimeForCache(config: KoltConfig): Long =
  newestMtime(effectiveSourceDirs(config))

// The split-gated multiplatform args for a JVM CompileRequest. The JVM compile
// passes FILES as free source args (expandKotlinSources), so -Xcommon-sources
// must be file-granular and a subset of those files — built from the supplied
// expanded common files, not the dir-based commonSourceArgs the native path
// uses (ADR 0035 §4). Empty when not split, keeping the non-split args
// byte-identical to before this change.
internal fun jvmMultiPlatformArgs(
  config: KoltConfig,
  commonSourceFiles: List<String>,
): List<String> =
  if (isPlatformSplit(config))
    buildList {
      add("-Xmulti-platform")
      addAll(commonSourceFiles.map { "-Xcommon-sources=$it" })
    }
  else emptyList()

// `classpath` is the main closure, `testClasspath` is main ∪ test. The
// split lets doRun / watch-run launch against main-only while doTest
// compiles and runs against the union without a second resolver walk.
// Both are null for native targets.
//
// `bundleClasspaths` carries the per-`[classpaths.<name>]` resolved colon-
// joined classpath strings forward from doBuild to doTest / doRun, so
// SysPropResolver can materialise `-Dkey=path` for `{ classpath = ... }`
// values without re-running the resolver. Always empty for native targets.
internal data class BuildResult(
  val config: KoltConfig,
  val classpath: String?,
  val javaPath: String? = null,
  // JDK install root, propagated as `JAVA_HOME` to any downstream kotlinc
  // subprocess. Null on Native builds where no JVM is provisioned.
  val javaHome: String? = null,
  val testClasspath: String? = null,
  val bundleClasspaths: Map<String, String> = emptyMap(),
  val jvmCompilerBin: String? = null,
)

internal fun ensureTestCompilerBin(
  built: BuildResult,
  paths: KoltPaths,
  useDaemon: Boolean,
  provision: (KotlinSection, KoltPaths, Boolean) -> Result<String, ToolchainError> =
    { kotlin, p, daemon ->
      ensureJvmCompilerBin(kotlin, p, requireJvmLibraries = daemon)
    },
): Result<String, ToolchainError> =
  built.jvmCompilerBin?.let { Ok(it) } ?: provision(built.config.kotlin, paths, useDaemon)

// Pure JVM-test argv builder: resolves declared `[test.sys_props]` against
// `projectRoot` and `bundleClasspaths`, then produces the `java ...`
// argv for the JUnit Console Launcher. Lifted out of `doTestInner` so the
// sysprop wiring (config selection + resolver + runner) can be tested
// without spinning up a build pipeline. Req 3.1 (test JVM `-D`).
//
// `cliSysProps` (#319) overlays `[test.sys_props]`: same-key toml entries
// are dropped, CLI entries appear after surviving toml entries in the
// command-line order they were given. Empty list (the default) is the
// no-op for callers that don't surface CLI sysprops yet.
internal fun jvmTestArgv(
  config: KoltConfig,
  projectRoot: String,
  bundleClasspaths: Map<String, String>,
  classesDir: String,
  testClassesDir: String,
  consoleLauncherPath: String,
  testResourceDirs: List<String>,
  testClasspath: String?,
  testArgs: List<String>,
  javaPath: String?,
  cliSysProps: List<Pair<String, String>> = emptyList(),
): List<String> {
  val sysProps =
    overlayCliSysProps(
      resolveSysProps(config.testSection.sysProps, projectRoot, bundleClasspaths),
      cliSysProps,
    )
  return testRunCommand(
      classesDir = classesDir,
      testClassesDir = testClassesDir,
      consoleLauncherPath = consoleLauncherPath,
      testResourceDirs = testResourceDirs,
      classpath = testClasspath,
      testArgs = testArgs,
      javaPath = javaPath,
      sysProps = sysProps,
    )
    .args
}

// Pure JVM-run argv builder: mirror of `jvmTestArgv` for `[run.sys_props]`.
// Req 3.2 (run JVM `-D`).
internal fun jvmRunArgv(
  config: KoltConfig,
  projectRoot: String,
  bundleClasspaths: Map<String, String>,
  classpath: String?,
  appArgs: List<String>,
  javaPath: String?,
  profile: Profile,
  cliSysProps: List<Pair<String, String>> = emptyList(),
): List<String> {
  // Parser invariant `kind == "app" ⇒ main != null`; lib kind is gated by
  // `rejectIfLibrary` upstream of every doRun-class path. The `?: error`
  // is ADR 0001 safety against a future caller that forgets the gate.
  val main = config.build.main ?: error("invariant: jvmRunArgv requires config.build.main")
  val sysProps =
    overlayCliSysProps(
      resolveSysProps(config.runSection.sysProps, projectRoot, bundleClasspaths),
      cliSysProps,
    )
  return runCommand(
      config,
      main = main,
      classpath = classpath,
      appArgs = appArgs,
      javaPath = javaPath,
      profile = profile,
      sysProps = sysProps,
    )
    .args
}

// `kolt run --watch` shares the JVM-app argv shape with one-shot `kolt
// run`. Lifted to a helper so `[run.sys_props]` resolution stays on a
// single path through `jvmRunArgv` instead of WatchLoop drifting on its
// own `runCommand(...)` call. Native targets keep going through
// `nativeRunCommand` upstream of this helper — the `[run.sys_props]`
// gate at config-validation time forbids the section on native targets,
// so a watch-mode native run has nothing to thread.
internal fun runJvmCommandFor(
  buildResult: BuildResult,
  projectRoot: String,
  appArgs: List<String>,
  profile: Profile,
  cliSysProps: List<Pair<String, String>> = emptyList(),
): RunCommand =
  RunCommand(
    args =
      jvmRunArgv(
        config = buildResult.config,
        projectRoot = projectRoot,
        bundleClasspaths = buildResult.bundleClasspaths,
        classpath = buildResult.classpath,
        appArgs = appArgs,
        javaPath = buildResult.javaPath,
        profile = profile,
        cliSysProps = cliSysProps,
      )
  )

// CLI -D overlay (#319). DoD: CLI flags placed after toml-declared sysprops
// in command-line order; same-key collisions drop the toml entry and keep
// the CLI value. Within CLI, duplicate keys pass through verbatim — the
// JVM resolves last-write-wins for `-Dfoo=a -Dfoo=b`, which matches user
// expectations from `java -Dfoo=...`.
private fun overlayCliSysProps(
  toml: List<Pair<String, String>>,
  cli: List<Pair<String, String>>,
): List<Pair<String, String>> {
  if (cli.isEmpty()) return toml
  val cliKeys = cli.map { it.first }.toSet()
  return toml.filter { it.first !in cliKeys } + cli
}

// ADR 0027 §4 kind/target matrix: JVM `kind = "app"` emits
// `build/<name>-runtime.classpath`; every other combination (JVM lib,
// native app, native lib) must not. A residual manifest from a previous
// kind=app build is deleted so `assemble-dist.sh` never picks up a stale
// classpath after a kind flip (design.md §Components → JVM app tail
// branch, "stale manifest 削除"). File deletion is best-effort: a failure
// here is diagnostic noise, not a build breaker, so the helper swallows it.
internal fun handleRuntimeClasspathManifest(
  config: KoltConfig,
  resolvedJars: List<ResolvedJar>,
  profile: Profile = Profile.Debug,
): Result<Unit, ManifestWriteError> {
  val shouldEmit = config.build.target == "jvm" && !config.isLibrary()
  if (shouldEmit) {
    return writeRuntimeClasspathManifest(config, resolvedJars, profile)
  }
  val manifestPath = outputRuntimeClasspathPath(config, profile)
  if (fileExists(manifestPath)) deleteFile(manifestPath)
  return Ok(Unit)
}

// Kind-gated plan for a native build (ADR 0014 two-stage × ADR 0023 §1).
// `linkMain == null` ⇒ skip stage 2 (library), stage 1 klib is the artifact.
// `linkMain != null` ⇒ run stage 2 (app link) with that entry-point FQN.
internal data class NativeStagePlan(
  val linkMain: String?,
  val artifactKind: String,
  val artifactPath: String,
)

// ADR 0023 §1: library kind has no entry point; app kind must carry one
// (parser invariant). The `?: return` keeps ADR 0001 safe without `!!`;
// it is unreachable for apps produced by `parseConfig`.
internal fun nativeStagePlan(
  config: KoltConfig,
  profile: Profile = Profile.Debug,
  checkOnly: Boolean = false,
): Result<NativeStagePlan, Int> {
  if (config.isLibrary() || checkOnly) {
    return Ok(
      NativeStagePlan(
        linkMain = null,
        artifactKind = "library",
        artifactPath = outputNativeKlibPath(config, profile),
      )
    )
  }
  val main = config.build.main ?: return Err(EXIT_BUILD_ERROR)
  return Ok(
    NativeStagePlan(
      linkMain = main,
      artifactKind = "executable",
      artifactPath = outputKexePath(config, profile),
    )
  )
}

internal fun filterExistingDirs(
  paths: List<String>,
  kind: String,
  exists: (String) -> Boolean = ::fileExists,
  warn: (String) -> Unit = ::eprintln,
): List<String> {
  val (existing, missing) = paths.partition { exists(it) }
  for (path in missing) {
    warn("warning: $kind directory \"$path\" does not exist, skipping")
  }
  return existing
}

// Resolve the absolute path the user reads as `kolt.toml`, used by parseConfig
// to embed the file location in ParseFailed for richer renderer output.
// Falls back to the bare filename when cwd is unknown.
internal fun absoluteKoltTomlPath(): String =
  currentWorkingDirectory()?.let { absolutise(KOLT_TOML, it) } ?: KOLT_TOML

internal fun absoluteKoltLocalTomlPath(): String =
  currentWorkingDirectory()?.let { absolutise(KOLT_LOCAL_TOML, it) } ?: KOLT_LOCAL_TOML

// `fileExists` gate distinguishes absence (silent no-op) from a present-but-unreadable
// overlay (surfaced as ConfigError). `readFileAsString` returns a flat `OpenFailed`
// so the gate is the only way to keep "no overlay" from masking a real I/O failure.
internal fun readOverlayIfPresent(): Result<Pair<String?, String?>, ConfigError> {
  if (!fileExists(KOLT_LOCAL_TOML)) return Ok(null to null)
  val content =
    readFileAsString(KOLT_LOCAL_TOML).getOrElse { error ->
      return Err(ConfigError.ParseFailed("could not read ${error.path}"))
    }
  return Ok(content to absoluteKoltLocalTomlPath())
}

internal fun loadProjectConfig(): Result<KoltConfig, Int> {
  val tomlString =
    readFileAsString(KOLT_TOML).getOrElse { error ->
      eprintError("could not read ${error.path}")
      return Err(EXIT_CONFIG_ERROR)
    }
  val (overlayString, overlayPath) =
    readOverlayIfPresent().getOrElse { error ->
      when (error) {
        is ConfigError.ParseFailed -> eprintDiagnostic(renderConfigError(error))
      }
      return Err(EXIT_CONFIG_ERROR)
    }
  return parseConfig(
      tomlString,
      path = absoluteKoltTomlPath(),
      overlayString = overlayString,
      overlayPath = overlayPath,
    )
    .getOrElse { error ->
      when (error) {
        is ConfigError.ParseFailed -> eprintDiagnostic(renderConfigError(error))
      }
      return Err(EXIT_CONFIG_ERROR)
    }
    .let { Ok(it) }
}

/**
 * Parse kolt.toml without printing errors. Side-effect-free counterpart to loadProjectConfig that
 * exposes ConfigError so callers (notably the watch loop change-handling pipeline) can format the
 * message themselves and decide whether to surface it.
 */
internal fun parseProjectConfig(): Result<KoltConfig, ConfigError> {
  val tomlString =
    readFileAsString(KOLT_TOML).getOrElse { error ->
      return Err(ConfigError.ParseFailed("could not read ${error.path}"))
    }
  val (overlayString, overlayPath) =
    readOverlayIfPresent().getOrElse {
      return Err(it)
    }
  return parseConfig(
    tomlString,
    path = absoluteKoltTomlPath(),
    overlayString = overlayString,
    overlayPath = overlayPath,
  )
}

// Single rewrite seam for `--target` / host-default policy. Apply immediately
// after loadProjectConfig and before any downstream consumer reads
// `config.build.target` — rejectCliSysPropsOnNative, native-vs-jvm dispatch,
// overlay resolution, cinterop, sysroot DL, and dependency variant selection
// all follow the rewritten config.
internal data class EffectiveConfigResult(
  val config: KoltConfig,
  val noticeText: String?,
  val warningText: String?,
)

internal fun applyEffectiveTarget(
  rawConfig: KoltConfig,
  override: String?,
  command: TargetCommand,
  hostTarget: String? = detectHostTarget(),
): EffectiveConfigResult {
  val effective =
    resolveEffectiveTarget(
      configTarget = rawConfig.build.target,
      override = override,
      command = command,
      hostTarget = hostTarget,
    )
  val rewritten = rawConfig.copy(build = rawConfig.build.copy(target = effective.target))
  return EffectiveConfigResult(
    config = rewritten,
    noticeText = effective.noticeText,
    warningText = effective.warningText,
  )
}

internal fun doCheck(
  useDaemon: Boolean = true,
  profile: Profile = Profile.Debug,
): Result<Unit, Int> = withProjectLock { doCheckInner(useDaemon, profile) }

private fun doCheckInner(useDaemon: Boolean, profile: Profile): Result<Unit, Int> {
  val startMark = TimeSource.Monotonic.markNow()
  val config =
    loadProjectConfig().getOrElse {
      return Err(it)
    }
  // konanc has no syntax-only mode, but stage 1 (sources → klib, ADR 0014)
  // runs the whole frontend. Stopping there skips the link, which mingwX64
  // cannot shorten: konanc drops non-stdlib library caches on that target.
  // doBuildInner skips the outer lock acquire — doCheck already holds it.
  if (config.build.target in NATIVE_TARGETS) {
    doBuildInner(useDaemon = useDaemon, profile = profile, nativeCheckOnly = true).getOrElse {
      return Err(it)
    }
    return Ok(Unit)
  }
  val paths =
    resolveKoltPaths().getOrElse {
      eprintError("$it")
      return Err(EXIT_BUILD_ERROR)
    }
  val managedKotlincBin =
    ensureJvmCompilerBin(config.kotlin, paths, requireJvmLibraries = false).getOrElse {
      eprintError("${it.message}")
      return Err(EXIT_BUILD_ERROR)
    }
  val managedJdkBins =
    ensureJdkBinsFromConfig(config, paths).getOrElse {
      return Err(it)
    }

  val classpath =
    resolveDependencies(config)
      .getOrElse {
        return Err(it)
      }
      .mainClasspath
  val pArgs =
    resolvePluginArgs(config, paths, EXIT_BUILD_ERROR).getOrElse {
      eprintError("${it.message}")
      return Err(it.exitCode)
    }
  val cmd = checkCommand(config, classpath, pArgs, kotlincPath = managedKotlincBin)
  val argv =
    if (isWindowsHost) windowsKotlincArgv(cmd, managedJdkBins.home, jdkMajorVersionFor(config))
    else cmd

  println("checking ${config.name}...")
  executeCommand(argv, mapOf("JAVA_HOME" to managedJdkBins.home)).getOrElse { error ->
    eprintError(formatProcessError(error, "check"))
    return Err(EXIT_BUILD_ERROR)
  }
  val elapsed = startMark.elapsedNow()
  println("check passed in ${formatDuration(elapsed)}")
  return Ok(Unit)
}

internal fun doClean(): Result<Unit, Int> {
  val buildDirRemoved =
    if (fileExists(BUILD_DIR)) {
      removeDirectoryRecursive(BUILD_DIR).getOrElse { error ->
        eprintError("could not remove ${error.path}")
        return Err(EXIT_BUILD_ERROR)
      }
      println("removed $BUILD_DIR/")
      true
    } else false

  // Daemon-owned IC state at `~/.kolt/daemon/ic/<version>/<projectId>/`
  // (ADR 0019 §5) survives `build/` removal; without this the next
  // daemon-backed build emits an empty `build/classes/` (#135).
  // Best-effort: paths/cwd lookup failure must not block clean.
  val paths = resolveKoltPaths().getOrElse { null }
  val cwd = currentWorkingDirectory()
  if (paths != null && cwd != null) {
    cleanDaemonIcStateForProject(paths, cwd).getOrElse { error ->
      eprintWarning("could not remove daemon IC state at ${error.path}")
    }
  }

  if (!buildDirRemoved) println("nothing to clean")
  return Ok(Unit)
}

internal fun doBuild(
  useDaemon: Boolean = true,
  profile: Profile = Profile.Debug,
  targetOverride: String? = null,
): Result<BuildResult, Int> = withProjectLock {
  doBuildInner(useDaemon, profile, targetOverride = targetOverride)
}

// `quietUpToDate` suppresses the `<name> is up to date (Xms)` line when an
// outer caller (e.g. doTest's JVM path) is about to print its own phase
// banner immediately afterwards. Without the gate the user sees a
// contradictory pair like `uptodate-it is up to date (0.0s)` followed by
// `compiling tests...` (#359). The flag defaults to `false` so standalone
// `kolt build` still emits the cache-hit confirmation.
private fun doBuildInner(
  useDaemon: Boolean,
  profile: Profile,
  quietUpToDate: Boolean = false,
  targetOverride: String? = null,
  nativeCheckOnly: Boolean = false,
): Result<BuildResult, Int> {
  StaleDaemonNotice.reset()
  val startMark = TimeSource.Monotonic.markNow()
  val rawConfig =
    loadProjectConfig().getOrElse {
      return Err(it)
    }
  val effective =
    applyEffectiveTarget(
      rawConfig = rawConfig,
      override = targetOverride,
      command = TargetCommand.Build,
    )
  effective.warningText?.let { eprintWarning(it) }
  effective.noticeText?.let { eprintNote(it) }
  val config = effective.config

  if (config.build.target in NATIVE_TARGETS) {
    // quietUpToDate is JVM-test-only — doTest routes native targets to
    // doNativeTest before reaching doBuildInner, so the native branch
    // here is reached only by standalone `kolt build` / `kolt check`,
    // where the cache-hit confirmation is the desired signal.
    return doNativeBuildInner(config, useDaemon, profile, checkOnly = nativeCheckOnly)
  }

  val stateFile = buildStateFile(config, profile)
  val currentState =
    BuildState(
      configMtime = fileMtime(KOLT_TOML) ?: 0L,
      sourcesNewestMtime = sourcesNewestMtimeForCache(config),
      classesDirMtime = if (fileExists(CLASSES_DIR)) newestMtimeAll(CLASSES_DIR) else null,
      lockfileMtime = if (fileExists(LOCK_FILE)) fileMtime(LOCK_FILE) else null,
      resourcesNewestMtime =
        if (config.build.resources.isEmpty()) null
        else config.build.resources.maxOf { newestMtimeAll(it) },
    )
  val cachedState = readFileAsString(stateFile).getOrElse { null }?.let { parseBuildState(it) }

  val paths =
    resolveKoltPaths().getOrElse {
      eprintError("$it")
      return Err(EXIT_BUILD_ERROR)
    }
  val managedJdkBins =
    ensureJdkBinsFromConfig(config, paths).getOrElse {
      return Err(it)
    }
  val managedJavaBin = managedJdkBins.java
  val managedJarBin = managedJdkBins.jar

  // BuildState.classesDirMtime tracks `build/classes/` (profile-naive on JVM
  // because kotlinc args are profile-independent). The active profile's jar
  // may still be missing if the previous build wrote a different profile's
  // jar, so the artifact existence check is the per-profile gate.
  val jarPath = outputJarPath(config, profile)
  if (isBuildUpToDate(current = currentState, cached = cachedState) && fileExists(jarPath)) {
    val elapsed = startMark.elapsedNow()
    if (!quietUpToDate) {
      println("${config.name} is up to date (${formatDuration(elapsed)})")
    }
    // Invariant: the up-to-date path must stay a pure mtime compare —
    // no plugin jar resolution or toolchain provisioning — so offline
    // cached builds don't hard-exit on a failed fetch.
    //
    // bundleClasspaths is required by SysPropResolver when [classpaths.X]
    // is declared. Skip the resolve call when no bundles exist so the
    // common offline-cached path stays pure mtime compare; with bundles
    // present, resolveDependencies reads kolt.lock and short-circuits
    // without network when declarations match the lock (Req 4.4).
    val cachedBundleClasspaths =
      if (config.classpaths.isEmpty()) emptyMap()
      else
        resolveDependencies(config)
          .getOrElse {
            return Err(it)
          }
          .bundleClasspaths
    return Ok(
      BuildResult(
        config = config,
        classpath = cachedState!!.classpath,
        javaPath = managedJavaBin,
        javaHome = managedJdkBins.home,
        testClasspath = cachedState.testClasspath,
        bundleClasspaths = cachedBundleClasspaths,
      )
    )
  }
  // Out of date → rebuild. Drop the state file first so any failure
  // below leaves cached=null for the next run (#50).
  if (fileExists(stateFile)) deleteFile(stateFile)
  val managedKotlincBin =
    ensureJvmCompilerBin(config.kotlin, paths, requireJvmLibraries = useDaemon).getOrElse {
      eprintError("${it.message}")
      return Err(EXIT_BUILD_ERROR)
    }
  val resolutionOutcome =
    resolveDependencies(config).getOrElse {
      return Err(it)
    }
  val mainClasspath = resolutionOutcome.mainClasspath
  val testClasspath =
    buildClasspath(resolutionOutcome.allJars.map { it.cachePath }).ifEmpty { null }
  val pluginJarPathsByAlias =
    resolveEnabledPluginJarPaths(config, paths, EXIT_BUILD_ERROR).getOrElse {
      eprintError("${it.message}")
      return Err(it.exitCode)
    }
  val pArgs = pluginJarPathsByAlias.values.map { "-Xplugin=$it" }
  val pluginJarsForDaemon = pluginJarPathsByAlias.mapValues { (_, path) -> listOf(path) }
  ensureDirectoryRecursive(CLASSES_DIR).getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_BUILD_ERROR)
  }

  val cwd =
    currentWorkingDirectory()
      ?: run {
        eprintError("could not determine current working directory")
        return Err(EXIT_BUILD_ERROR)
      }

  val subprocessBackend =
    DaemonIcInvalidatingBackend(
      SubprocessCompilerBackend(
        kotlincBin = managedKotlincBin,
        javaHome = managedJdkBins.home,
        jdkMajorVersion = jdkMajorVersionFor(config),
      ),
      paths,
      cwd,
    )
  val backend: CompilerBackend =
    resolveCompilerBackend(
      config = config,
      paths = paths,
      subprocessBackend = subprocessBackend,
      useDaemon = useDaemon,
      absProjectPath = cwd,
      pluginJars = pluginJarsForDaemon,
    )
  // Absolutise all paths: the daemon JVM persists across builds and
  // does not honour CompileRequest.workingDir (ADR 0016 §3).
  //
  // The file-granular common set marks `[build] sources` as the common module
  // for -Xcommon-sources. A subset of the free-arg files above (ADR 0035 §4).
  // Skip the FS walk entirely when not split — jvmMultiPlatformArgs would drop
  // the result anyway, and a large shared source tree shouldn't pay for it.
  val jvmCommonSourceFiles =
    if (isPlatformSplit(config))
      expandKotlinSources(commonSourceDirs(config).map { absolutise(it, cwd) }).getOrElse { err ->
        eprintError("could not list Kotlin sources under ${err.path}")
        return Err(EXIT_BUILD_ERROR)
      }
    else emptyList()
  val request =
    CompileRequest(
      workingDir = cwd,
      // Main compile only sees main closure deps (ADR 0027 §1; spec
      // main-test-closure-separation): test-origin jars never reach kotlinc.
      classpath = resolutionOutcome.mainJars.map { it.cachePath },
      // BTA requires individual .kt files, not directories (#117). Sources are
      // the effective set (common + active leaf) so a split JVM build compiles
      // the same selection as the native path (ADR 0035 §3).
      sources =
        expandKotlinSources(effectiveSourceDirs(config).map { absolutise(it, cwd) }).getOrElse { err
          ->
          eprintError("could not list Kotlin sources under ${err.path}")
          return Err(EXIT_BUILD_ERROR)
        },
      commonSources = jvmCommonSourceFiles,
      multiPlatform = isPlatformSplit(config),
      outputPath = absolutise(CLASSES_DIR, cwd),
      moduleName = config.name,
      extraArgs =
        buildList {
          add("-jvm-target")
          add(config.build.jvmTarget)
          addAll(jvmMultiPlatformArgs(config, jvmCommonSourceFiles))
          addAll(pArgs)
        },
    )

  println("compiling ${config.name}...")
  val outcome =
    backend.compile(request).getOrElse { error ->
      if (error is CompileError.CompilationFailed) {
        val body = renderCompilationFailure(error)
        if (body.isNotEmpty()) eprintln(maybeStripAnsi(body))
      }
      eprintln(formatCompileError(error, "compilation"))
      return Err(EXIT_BUILD_ERROR)
    }
  printCompileWarnings(outcome)

  val existingResourceDirs = filterExistingDirs(config.build.resources, "resource")
  for (resourceDir in existingResourceDirs) {
    copyDirectoryContents(resourceDir, CLASSES_DIR).getOrElse { error ->
      eprintError("could not copy resources from ${error.path}")
      return Err(EXIT_BUILD_ERROR)
    }
  }

  val jarCmd = jarCommand(config, jarPath = managedJarBin, profile = profile)
  ensureDirectoryRecursive(jarCmd.outputPath.substringBeforeLast('/')).getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_BUILD_ERROR)
  }
  executeCommand(jarCmd.args).getOrElse { error ->
    eprintError(formatProcessError(error, "jar packaging"))
    return Err(EXIT_BUILD_ERROR)
  }

  // ADR 0027 §1 / §4: JVM kind=app emits the runtime classpath manifest
  // right after the jar step; every other kind/target combination
  // (handled by the same helper) scrubs any stale manifest left by a
  // previous kind=app build. Manifest write failure is treated as a
  // build failure (ADR 0001: Err propagates, jar artifact is left on
  // disk mirroring the existing jarCmd failure semantics).
  handleRuntimeClasspathManifest(config, resolutionOutcome.mainJars, profile).getOrElse { err ->
    val failure = err as ManifestWriteError.WriteFailed
    eprintError("could not write runtime classpath manifest at ${failure.path}: ${failure.reason}")
    return Err(EXIT_BUILD_ERROR)
  }

  val newState =
    currentState.copy(
      classesDirMtime = newestMtimeAll(CLASSES_DIR),
      lockfileMtime = if (fileExists(LOCK_FILE)) fileMtime(LOCK_FILE) else null,
      classpath = mainClasspath,
      testClasspath = testClasspath,
    )
  writeFileAsString(stateFile, serializeBuildState(newState)).getOrElse {
    eprintWarning("could not write build state file")
  }

  val elapsed = startMark.elapsedNow()
  println("built ${jarCmd.outputPath} in ${formatDuration(elapsed)}")
  return Ok(
    BuildResult(
      config = config,
      classpath = mainClasspath,
      javaPath = managedJavaBin,
      javaHome = managedJdkBins.home,
      testClasspath = testClasspath,
      bundleClasspaths = resolutionOutcome.bundleClasspaths,
      jvmCompilerBin = managedKotlincBin,
    )
  )
}

private fun doNativeBuildInner(
  config: KoltConfig,
  useDaemon: Boolean,
  profile: Profile,
  checkOnly: Boolean = false,
): Result<BuildResult, Int> {
  val startMark = TimeSource.Monotonic.markNow()
  val stateFile =
    if (checkOnly) nativeCheckStateFile(config, profile) else buildStateFile(config, profile)

  val paths =
    resolveKoltPaths().getOrElse {
      eprintError("$it")
      return Err(EXIT_BUILD_ERROR)
    }
  val managedKonancBin =
    ensureKonancBin(config.kotlin.effectiveCompiler, paths).getOrElse {
      eprintError("${it.message}")
      return Err(EXIT_BUILD_ERROR)
    }

  // ADR 0014 (two-stage native) × ADR 0023 §1 (kind schema): library
  // kind stops at stage 1 (the `-klib` directory), app kind continues
  // into stage 2 (`.kexe`). Artifact path drives both the up-to-date
  // check and the success message so lib builds don't chase a missing
  // `.kexe`.
  val stagePlan =
    nativeStagePlan(config, profile, checkOnly = checkOnly).getOrElse {
      return Err(it)
    }
  val artifactPath = stagePlan.artifactPath
  val defNewestMtime = newestDefMtime(config)
  val currentState =
    BuildState(
      configMtime = fileMtime(KOLT_TOML) ?: 0L,
      sourcesNewestMtime = sourcesNewestMtimeForCache(config),
      classesDirMtime = if (fileExists(artifactPath)) fileMtime(artifactPath) else null,
      lockfileMtime = null,
      resourcesNewestMtime = null,
      defNewestMtime = defNewestMtime,
    )
  val cachedState = readFileAsString(stateFile).getOrElse { null }?.let { parseBuildState(it) }

  // An up-to-date build already compiled these exact sources, so a check
  // has nothing left to do even when it has no state of its own.
  val coveredByBuild =
    checkOnly &&
      nativeStagePlan(config, profile).get()?.let { buildPlan ->
        val buildArtifact = buildPlan.artifactPath
        isBuildUpToDate(
          current =
            currentState.copy(
              classesDirMtime = if (fileExists(buildArtifact)) fileMtime(buildArtifact) else null
            ),
          cached =
            readFileAsString(buildStateFile(config, profile))
              .getOrElse { null }
              ?.let { parseBuildState(it) },
        )
      } == true
  if (coveredByBuild || isBuildUpToDate(current = currentState, cached = cachedState)) {
    val elapsed = startMark.elapsedNow()
    println("${config.name} is up to date (${formatDuration(elapsed)})")
    return Ok(BuildResult(config, classpath = null, javaPath = null))
  }
  // Out of date → rebuild. Drop the state file first so any failure
  // below leaves cached=null for the next run (#50).
  if (fileExists(stateFile)) deleteFile(stateFile)

  // run_konan / cinterop are shell wrappers that resolve `java` through
  // `$JAVA_HOME/bin/java` first and fall back to PATH; on a clean host
  // with no system Java the wrapper exits 127 (#285). Provision a managed
  // JDK before spawning any konanc subprocess. Lazy: kept after the
  // up-to-date branch so cache hits don't trigger an install.
  val managedJdkBins =
    ensureJdkBinsFromConfig(config, paths).getOrElse {
      return Err(it)
    }

  // Resolve after the up-to-date check (#57) so cache hits don't walk
  // the dependency graph and re-hash every cached klib.
  val depKlibs =
    resolveNativeDependencies(config, paths).getOrElse {
      return Err(it)
    }

  val nativePluginArgs =
    resolvePluginArgs(config, paths, EXIT_BUILD_ERROR).getOrElse {
      eprintError("${it.message}")
      return Err(it.exitCode)
    }

  ensureDirectoryRecursive(BUILD_DIR).getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_BUILD_ERROR)
  }

  val cinteropKlibs =
    runCinterop(
        config,
        paths,
        javaHome = managedJdkBins.home,
        jdkMajorVersion = jdkMajorVersionFor(config),
      )
      .getOrElse {
        return Err(it)
      }
  val klibs = depKlibs + cinteropKlibs

  val cwd =
    currentWorkingDirectory()
      ?: run {
        eprintError("could not determine current working directory")
        return Err(EXIT_BUILD_ERROR)
      }
  val subprocessBackend =
    NativeSubprocessBackend(
      konancBin = managedKonancBin,
      javaHome = managedJdkBins.home,
      jdkMajorVersion = jdkMajorVersionFor(config),
      jvmCrashDir = nativeTargetDir(config, profile),
    )
  val backend: NativeCompilerBackend =
    resolveNativeCompilerBackend(
      config = config,
      paths = paths,
      subprocessBackend = subprocessBackend,
      useDaemon = useDaemon,
      absProjectPath = cwd,
    )

  val libraryCmd =
    nativeLibraryCommand(
      config,
      pluginArgs = nativePluginArgs,
      konancPath = managedKonancBin,
      klibs = klibs,
      profile = profile,
      konanDataDir = paths.konanDataDir(config.kotlin.effectiveCompiler),
    )
  ensureDirectoryRecursive(libraryCmd.outputPath.substringBeforeLast('/')).getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_BUILD_ERROR)
  }
  println("compiling ${config.name} (native)...")
  // ADR 0024 §4: backend.compile takes konanc args *after* the binary.
  // `nativeLibraryCommand` / `nativeLinkCommand` put the binary at [0]
  // for the subprocess call site; strip it when handing off to the
  // backend so the daemon and subprocess paths share the same argv shape.
  runNativeCompileAttempt(backend, libraryCmd.args.drop(1)).getOrElse { error ->
    reportNativeCompileError(error, "compilation")
    return Err(EXIT_BUILD_ERROR)
  }

  // ADR 0014 stage 2 × ADR 0023 §1: skip the native link step for library
  // kind; stage 1 already produced the `.klib` artifact.
  if (stagePlan.linkMain != null) {
    fun linkArgs(cache: NativeLinkCache): List<String> =
      nativeLinkCommand(
          config,
          main = stagePlan.linkMain,
          konancPath = managedKonancBin,
          klibs = klibs,
          profile = profile,
          konanDataDir = paths.konanDataDir(config.kotlin.effectiveCompiler),
          cache = cache,
        )
        .args
        .drop(1)
    val fallback = nativeLinkFallback(config.build.target, profile)
    if (fallback != NativeLinkFallback.NoCache) {
      ensureDirectoryRecursive(nativeIcCacheDir(config, profile)).getOrElse { error ->
        eprintError("could not create directory ${error.path}")
        return Err(EXIT_BUILD_ERROR)
      }
    }
    println("linking ${config.name} (native)...")
    val linked =
      when (fallback) {
        NativeLinkFallback.NoCache ->
          runNativeCompileAttempt(backend, linkArgs(NativeLinkCache.None))
        NativeLinkFallback.IcThenPlain,
        NativeLinkFallback.IcThenAutoCacheThenPlain -> {
          val autoCache =
            NativeLinkCache.AutoCache(
              from = paths.cacheBase,
              dir = paths.nativeCacheDir(config.kotlin.effectiveCompiler),
            )
          runNativeLinkWithIcFallback(
            backend,
            icArgs = linkArgs(NativeLinkCache.Incremental),
            autoCache =
              if (fallback == NativeLinkFallback.IcThenAutoCacheThenPlain)
                NativeLinkAttempt(
                  linkArgs(autoCache),
                  nativeAutoCacheLinkLogPath(config, profile),
                  autoCache.dir,
                )
              else null,
            plainArgs = linkArgs(NativeLinkCache.None),
            icOffMarker = nativeIcOffMarkerPath(config, profile),
            icLinkLog = nativeIcLinkLogPath(config, profile),
            wipeCache = { wipeNativeIcCache(config, profile) },
          )
        }
      }
    linked.getOrElse { error ->
      reportNativeCompileError(error, "linking")
      return Err(EXIT_BUILD_ERROR)
    }
  }

  if (!fileExists(artifactPath)) {
    eprintError("$artifactPath not produced by konanc")
    return Err(EXIT_BUILD_ERROR)
  }

  // ADR 0027 §4 stale cleanup: native builds never emit the manifest,
  // but a prior `kind = "app" target = "jvm"` build in the same project
  // directory would have left one behind. Drop it so `assemble-dist.sh`
  // cannot pick up a mismatched artifact after a retarget. The helper
  // takes the "cleanup" arm for every non-jvm-app config and only ever
  // returns Ok, so discarding the Result here is safe by construction.
  handleRuntimeClasspathManifest(config, emptyList(), profile)

  val newState = currentState.copy(classesDirMtime = fileMtime(artifactPath))
  writeFileAsString(stateFile, serializeBuildState(newState)).getOrElse {
    eprintWarning("could not write build state file")
  }

  val elapsed = startMark.elapsedNow()
  if (checkOnly) println("check passed in ${formatDuration(elapsed)}")
  else println("built ${stagePlan.artifactKind} $artifactPath in ${formatDuration(elapsed)}")
  return Ok(BuildResult(config, classpath = null, javaPath = null))
}

internal fun runNativeCompileAttempt(
  backend: NativeCompilerBackend,
  args: List<String>,
  stderrSink: (String) -> Unit = { writeStderr(it).getOrElse {} },
  outputLog: String? = null,
): Result<NativeCompileOutcome, NativeCompileError> {
  val result = backend.compile(args, outputLog)
  val stderr =
    when (val error = result.getError()) {
      is NativeCompileError.CompilationFailed -> error.stderr
      else -> result.get()?.stderr.orEmpty()
    }
  if (stderr.isNotEmpty()) stderrSink(maybeStripAnsi(stderr))
  return result
}

internal fun reportNativeCompileError(
  error: NativeCompileError,
  context: String,
  sink: (String) -> Unit = ::eprintln,
) {
  sink(formatNativeCompileError(error, context))
}

// konanc's exit code cannot tell a source error from a failure to build the
// per-library IC cache (#682: an atomicfu klib crashes cache generation, and
// retrying with IC crashes again), so any CompilationFailed retries once
// without IC: with static library caches when `autoCache` is given, then
// uncached. Source errors are caught at stage 1, so the extra attempts are
// rare outside cache failures. A retry that succeeds records the IC args and
// its mode so later builds start from that mode until those args change.
// Attempts that may be retried log their output and show it only when no
// retry follows: a cache failure dumps hundreds of lines of IR (#684).
internal fun runNativeLinkWithIcFallback(
  backend: NativeCompilerBackend,
  icArgs: List<String>,
  autoCache: NativeLinkAttempt? = null,
  plainArgs: List<String>,
  icOffMarker: String,
  icLinkLog: String,
  stderrSink: (String) -> Unit = { writeStderr(it).getOrElse {} },
  policy: ColorPolicy = ColorPolicy.current(),
  wipeCache: () -> Unit,
): Result<NativeCompileOutcome, NativeCompileError> {
  val icKey = icArgs.joinToString("\n")
  val note: (String) -> Unit = {
    eprintNote(it, policy = policy, sink = { line -> stderrSink(line + "\n") })
  }
  val recorded = readFileAsString(icOffMarker).get()?.let { parseIcOffMarker(it, icKey) }

  fun linkPlain(): Result<NativeCompileOutcome, NativeCompileError> {
    val result = runNativeCompileAttempt(backend, plainArgs, stderrSink)
    if (result.isOk && recorded != NativeLinkMode.Plain) {
      recordLinkMode(icOffMarker, NativeLinkMode.Plain, icKey)
    }
    return result
  }

  fun linkAutoCacheThenPlain(
    attempt: NativeLinkAttempt
  ): Result<NativeCompileOutcome, NativeCompileError> {
    if (attempt.cacheDir != null) {
      ensureDirectoryRecursive(attempt.cacheDir).getOrElse {
        eprintWarning(
          "could not create directory ${it.path}; linking without static library caches"
        )
        return runNativeCompileAttempt(backend, plainArgs, stderrSink)
      }
    }
    val result = runLoggedLinkAttempt(backend, attempt, stderrSink)
    val error = result.getError()
    if (error !is NativeCompileError.CompilationFailed) {
      if (result.isOk && recorded != NativeLinkMode.AutoCache) {
        recordLinkMode(icOffMarker, NativeLinkMode.AutoCache, icKey)
      }
      return result
    }
    note(
      "link with static library caches failed (konanc exit code ${error.exitCode}, " +
        "output in ${attempt.log}); retrying without caches"
    )
    return linkPlain()
  }

  when (recorded) {
    NativeLinkMode.Plain -> return linkPlain()
    NativeLinkMode.AutoCache -> if (autoCache != null) return linkAutoCacheThenPlain(autoCache)
    null -> {}
  }
  val first = runLoggedLinkAttempt(backend, NativeLinkAttempt(icArgs, icLinkLog), stderrSink)
  val firstError = first.getError()
  if (firstError !is NativeCompileError.CompilationFailed) return first
  wipeCache()
  val failed =
    "incremental link failed (konanc exit code ${firstError.exitCode}, output in $icLinkLog)"
  if (autoCache != null) {
    note("$failed; retrying with static library caches")
    return linkAutoCacheThenPlain(autoCache)
  }
  note("$failed; retrying without the native IC cache")
  return linkPlain()
}

internal class NativeLinkAttempt(
  val args: List<String>,
  val log: String,
  val cacheDir: String? = null,
)

private enum class NativeLinkMode(val tag: String) {
  AutoCache("auto-cache"),
  Plain("plain"),
}

private fun parseIcOffMarker(content: String, icKey: String): NativeLinkMode? {
  if (content.substringAfter('\n') != icKey) return null
  val tag = content.substringBefore('\n')
  return NativeLinkMode.entries.firstOrNull { it.tag == tag }
}

private fun recordLinkMode(icOffMarker: String, mode: NativeLinkMode, icKey: String) {
  writeFileAsString(icOffMarker, "${mode.tag}\n$icKey").getOrElse {
    eprintWarning("could not write ${it.path}; the next build retries incremental linking")
  }
}

// The log is kept only on CompilationFailed, which the caller retries.
private fun runLoggedLinkAttempt(
  backend: NativeCompilerBackend,
  attempt: NativeLinkAttempt,
  stderrSink: (String) -> Unit,
): Result<NativeCompileOutcome, NativeCompileError> {
  // A backend that cannot write the log leaves it alone; an earlier run's log
  // must not be shown as this run's output.
  deleteFile(attempt.log)
  val result = runNativeCompileAttempt(backend, attempt.args, stderrSink, outputLog = attempt.log)
  if (result.getError() !is NativeCompileError.CompilationFailed) {
    readFileAsString(attempt.log)
      .get()
      ?.takeIf { it.isNotEmpty() }
      ?.let { stderrSink(maybeStripAnsi(it)) }
    deleteFile(attempt.log)
  }
  return result
}

private fun newestDefMtime(config: KoltConfig): Long? {
  if (config.cinterop.isEmpty()) return null
  val mtimes = config.cinterop.mapNotNull { fileMtime(it.def) }
  return if (mtimes.isEmpty()) null else mtimes.max()
}

private fun runCinterop(
  config: KoltConfig,
  paths: KoltPaths,
  javaHome: String? = null,
  jdkMajorVersion: Int? = null,
): Result<List<String>, Int> {
  if (config.cinterop.isEmpty()) return Ok(emptyList())
  val managedCinteropBin = paths.cinteropBin(config.kotlin.effectiveCompiler)
  val cinteropEnv = buildMap {
    if (javaHome != null) put("JAVA_HOME", javaHome)
    if (isWindowsHost) put("LIBCLANG_DISABLE_CRASH_RECOVERY", "1")
  }
  val target = config.build.target
  val klibs = mutableListOf<String>()
  for (entry in config.cinterop) {
    val klibPath = cinteropOutputKlibPath(entry, target)
    val stampPath = cinteropStampPath(entry, target)
    val defMtime = fileMtime(entry.def)
    val currentStamp =
      defMtime?.let { cinteropStamp(entry, target, it, config.kotlin.effectiveCompiler) }

    if (currentStamp != null && fileExists(klibPath) && fileExists(stampPath)) {
      val previousStamp = readFileAsString(stampPath).get()
      if (previousStamp == currentStamp) {
        klibs.add(klibPath)
        continue
      }
    }

    val cmd =
      cinteropCommand(
        entry,
        target = target,
        cinteropPath = managedCinteropBin,
        jdkMajorVersion = if (isWindowsHost) null else jdkMajorVersion,
        konanDataDir = paths.konanDataDir(config.kotlin.effectiveCompiler),
      )
    ensureDirectoryRecursive(cmd.outputPath.substringBeforeLast('/')).getOrElse { error ->
      eprintError("could not create directory ${error.path}")
      return Err(EXIT_BUILD_ERROR)
    }
    println("generating cinterop klib for ${entry.name}...")
    val argv =
      if (isWindowsHost)
        windowsKonanToolArgv(
          managedCinteropBin,
          "cinterop",
          cmd.args.drop(1),
          javaHome,
          jdkMajorVersion,
        )
      else cmd.args
    executeCommand(argv, cinteropEnv).getOrElse { error ->
      eprintError(formatProcessError(error, "cinterop (${entry.name})"))
      return Err(EXIT_BUILD_ERROR)
    }
    if (currentStamp != null) {
      writeFileAsString(stampPath, currentStamp).getOrElse { error ->
        eprintWarning("failed to write cinterop stamp ${error.path}")
      }
    }
    klibs.add(klibPath)
  }
  return Ok(klibs)
}

// ADR 0023 §1: library kind has no entry point; `kolt run` pre-empts the
// build pipeline with this canonical stderr line.
private const val RUN_LIB_ERROR = "library projects cannot be run"

// Pure kind guard for `kolt run` / `kolt run --watch`. Returns
// `Err(EXIT_CONFIG_ERROR)` for library configs (ADR 0023 §1) and `Ok`
// for apps. Lifted to a top-level helper so `doRun` and `watchRunLoop`
// share one rejection path and the guard can be tested hermetically
// per design.md §Testing Strategy.
internal fun rejectIfLibrary(
  config: KoltConfig,
  eprint: (String) -> Unit = ::eprintln,
): Result<Unit, Int> {
  if (!config.isLibrary()) return Ok(Unit)
  eprint("error: $RUN_LIB_ERROR")
  return Err(EXIT_CONFIG_ERROR)
}

// `kolt check --watch` overlaps with LSP responsibility — incremental
// editor type-check feedback is what an LSP exists for.
internal fun rejectCheckWatch(eprint: (String) -> Unit = ::eprintln): Int {
  eprint("error: --watch is not supported on `kolt check`; use an LSP for live type-check feedback")
  return EXIT_USAGE_ERROR
}

// CLI `-D<key>=<value>` is JVM-only (ADR 0032 §3). Mirrors the parse-time
// rejection of `[test.sys_props]` / `[run.sys_props]` on native targets
// (Config.kt) so the contract is symmetric: a user who declares sysprops
// in kolt.toml hits the parser error; a user who supplies them on the CLI
// hits this one. Without this gate `kolt {run,test} -Dfoo=bar` on native
// silently drops the flag.
internal fun rejectCliSysPropsOnNative(
  config: KoltConfig,
  cliSysProps: List<Pair<String, String>>,
  eprint: (String) -> Unit = ::eprintln,
): Result<Unit, Int> {
  if (cliSysProps.isEmpty() || config.build.target !in NATIVE_TARGETS) return Ok(Unit)
  eprint(
    "error: -D<key>=<value> is JVM-only and cannot be used with native target " +
      "'${config.build.target}'"
  )
  return Err(EXIT_CONFIG_ERROR)
}

// `doRun` does not acquire the project lock. ADR 0029 §1's contract
// limits the lock to `kolt.lock` rewrite plus `build/` finalisation;
// `doRunInner` performs neither, only reading prebuilt artifacts and
// spawning the child. Holding the lock through the child's lifetime
// would deadlock nested `kolt` invocations from inside the run target
// (#303).
internal fun doRun(
  config: KoltConfig,
  classpath: String?,
  appArgs: List<String> = emptyList(),
  javaPath: String? = null,
  profile: Profile = Profile.Debug,
  bundleClasspaths: Map<String, String> = emptyMap(),
  cliSysProps: List<Pair<String, String>> = emptyList(),
): Result<Unit, Int> =
  doRunInner(config, classpath, appArgs, javaPath, profile, bundleClasspaths, cliSysProps)

private fun doRunInner(
  config: KoltConfig,
  classpath: String?,
  appArgs: List<String>,
  javaPath: String?,
  profile: Profile,
  bundleClasspaths: Map<String, String>,
  cliSysProps: List<Pair<String, String>>,
): Result<Unit, Int> {
  // ADR 0023 §1 kind gate: reject libraries before any artifact lookup
  // or process launch. Target-agnostic by design (R4.3).
  rejectIfLibrary(config).getOrElse {
    return Err(it)
  }
  rejectCliSysPropsOnNative(config, cliSysProps).getOrElse {
    return Err(it)
  }

  if (config.build.target in NATIVE_TARGETS) {
    val kexePath = outputKexePath(config, profile)
    if (!fileExists(kexePath)) {
      eprintError("$kexePath not found. Run 'kolt build' first.")
      return Err(EXIT_BUILD_ERROR)
    }
    val cmd = nativeRunCommand(config, appArgs, profile)
    executeCommand(cmd.args).getOrElse { error ->
      return Err(
        when (error) {
          is ProcessError.NonZeroExit -> error.exitCode
          else -> EXIT_BUILD_ERROR
        }
      )
    }
    return Ok(Unit)
  }
  if (!fileExists(CLASSES_DIR)) {
    eprintError("$CLASSES_DIR not found. Run 'kolt build' first.")
    return Err(EXIT_BUILD_ERROR)
  }

  // Parser invariant `kind == "app" ⇒ main != null` guarantees non-null;
  // the kind gate above pre-empts libs, so the failing branch in
  // `jvmRunArgv` is ADR 0001 safety for the parser invariant.
  val projectRoot =
    currentWorkingDirectory()
      ?: run {
        eprintError("could not determine current working directory")
        return Err(EXIT_BUILD_ERROR)
      }
  val args =
    jvmRunArgv(
      config = config,
      projectRoot = projectRoot,
      bundleClasspaths = bundleClasspaths,
      classpath = classpath,
      appArgs = appArgs,
      javaPath = javaPath,
      profile = profile,
      cliSysProps = cliSysProps,
    )
  executeCommand(args).getOrElse { error ->
    return Err(
      when (error) {
        is ProcessError.NonZeroExit -> error.exitCode
        else -> EXIT_BUILD_ERROR
      }
    )
  }
  return Ok(Unit)
}

internal fun doTest(
  testArgs: List<String> = emptyList(),
  useDaemon: Boolean = true,
  profile: Profile = Profile.Debug,
  cliSysProps: List<Pair<String, String>> = emptyList(),
  targetOverride: String? = null,
): Result<Unit, Int> = withProjectLock { lock ->
  doTestInner(testArgs, useDaemon, profile, cliSysProps, lock, targetOverride = targetOverride)
}

private fun doTestInner(
  testArgs: List<String>,
  useDaemon: Boolean,
  profile: Profile,
  cliSysProps: List<Pair<String, String>>,
  lock: LockHandle,
  targetOverride: String? = null,
): Result<Unit, Int> {
  StaleDaemonNotice.reset()
  val rawConfig =
    loadProjectConfig().getOrElse {
      return Err(it)
    }
  val effective =
    applyEffectiveTarget(
      rawConfig = rawConfig,
      override = targetOverride,
      command = TargetCommand.Test,
    )
  effective.warningText?.let { eprintWarning(it) }
  effective.noticeText?.let { eprintNote(it) }
  val config = effective.config
  rejectCliSysPropsOnNative(config, cliSysProps).getOrElse {
    return Err(it)
  }
  if (config.build.target in NATIVE_TARGETS) {
    return doNativeTest(config, testArgs, useDaemon, profile, lock)
  }
  val testStateFile = testBuildStateFile(config, profile)
  // doBuildInner (not doBuild) — the outer lock acquired by doTest
  // already covers the build; calling doBuild would attempt a second
  // flock(2) acquire on a fresh OFD and deadlock against ourselves.
  // quietUpToDate=true so the main-artifact "up to date" line does not
  // precede the test pipeline's own "compiling tests..." banner (#359).
  // targetOverride threads through so the inner build sees the same
  // effective target (Build command path emits no notice, so no duplicate).
  val buildResult =
    doBuildInner(
        useDaemon = useDaemon,
        profile = profile,
        quietUpToDate = true,
        targetOverride = targetOverride,
      )
      .getOrElse {
        return Err(it)
      }
  // R4.1: test compile/run classpath is main ∪ test. Fall through to the
  // main-only classpath if the resolver found no test origin deps (the
  // union collapses to the main closure).
  val testClasspath = buildResult.testClasspath ?: buildResult.classpath
  val javaPath = buildResult.javaPath
  val javaHome = buildResult.javaHome

  val existingTestSources = jvmTestSourceDirs(config)
  if (existingTestSources.isEmpty()) {
    eprintError("no test sources found in ${effectiveTestSourceDirs(config)}")
    return Err(EXIT_TEST_ERROR)
  }

  val testStartMark = TimeSource.Monotonic.markNow()

  // Cache hit short-circuits compile *and* the JUnit launcher entirely
  // — same semantics as `kolt build`'s `is up to date` line: variant of
  // input-unchanged ⇒ no work. Stays a pure mtime compare so offline
  // cached test runs don't hard-exit on a failed fetch (mirror of
  // doBuildInner up-to-date invariant).
  //
  // Test compile is intentionally NOT routed through the JVM compile
  // daemon here: doing so corrupts `build/classes/` because the daemon's
  // BTA wrapper assumes one project ⇒ one module ⇒ one outputDir, and
  // sees the test compile as the same module relocating its output.
  // Daemon engagement for the test compile path is tracked separately.
  val currentState =
    TestBuildState(
      configMtime = fileMtime(KOLT_TOML) ?: 0L,
      sourcesNewestMtime = sourcesNewestMtimeForCache(config),
      testSourcesNewestMtime = newestMtime(existingTestSources),
      testArtifactMtime =
        if (fileExists(TEST_CLASSES_DIR)) newestMtimeAll(TEST_CLASSES_DIR) else null,
      lockfileMtime = if (fileExists(LOCK_FILE)) fileMtime(LOCK_FILE) else null,
      runnerArgs = testArgs,
    )
  val cachedState =
    readFileAsString(testStateFile).getOrElse { null }?.let { parseTestBuildState(it) }

  if (isTestBuildUpToDate(current = currentState, cached = cachedState)) {
    val elapsed = testStartMark.elapsedNow()
    lock.close()
    println("${config.name} tests are up to date (${formatDuration(elapsed)})")
    return Ok(Unit)
  }

  // Out of date → rebuild. Drop the state file first so any failure
  // below leaves cached=null for the next run (mirror of BuildCache's
  // delete-then-write pattern).
  if (fileExists(testStateFile)) deleteFile(testStateFile)

  val paths =
    resolveKoltPaths().getOrElse {
      eprintError("$it")
      return Err(EXIT_TEST_ERROR)
    }
  val consoleLauncherPath =
    ensureTool(paths, CONSOLE_LAUNCHER_SPEC).getOrElse {
      eprintError("$it")
      return Err(EXIT_TEST_ERROR)
    }
  val managedKotlincBin =
    ensureTestCompilerBin(buildResult, paths, useDaemon).getOrElse {
      eprintError("${it.message}")
      return Err(EXIT_TEST_ERROR)
    }

  val pluginJarPathsByAlias =
    resolveEnabledPluginJarPaths(config, paths, EXIT_TEST_ERROR).getOrElse {
      eprintError("${it.message}")
      return Err(it.exitCode)
    }
  val pArgs = pluginJarPathsByAlias.values.map { "-Xplugin=$it" }
  val pluginJarsForDaemon = pluginJarPathsByAlias.mapValues { (_, path) -> listOf(path) }

  val testConfig = config.copy(build = config.build.copy(testSources = existingTestSources))
  // testBuildCommand still informs the run-side `testCmd.outputPath` and the
  // language-version args used as extraArgs for the subprocess fallback.
  val testCmd =
    testBuildCommand(
      testConfig,
      CLASSES_DIR,
      testClasspath,
      pArgs,
      kotlincPath = managedKotlincBin,
      profile = profile,
    )

  val cwd =
    currentWorkingDirectory()
      ?: run {
        eprintError("could not determine current working directory")
        return Err(EXIT_TEST_ERROR)
      }

  val testSubprocessBackend =
    DaemonIcInvalidatingBackend(
      SubprocessCompilerBackend(
        kotlincBin = managedKotlincBin,
        javaHome = javaHome,
        jdkMajorVersion = jdkMajorVersionFor(config),
      ),
      paths,
      cwd,
    )
  // #376: route the test compile through the same daemon-or-fallback path as
  // the main compile. The compileScope=Test segment isolates the BTA
  // workingDirectory so test-side IC state cannot wipe `build/classes/` via
  // BTA's `removeOutputForSourceFiles` reconciliation (root cause: BTA's
  // inputsCache lives under `workingDir/inputs/` and is keyed by source path,
  // so a shared workingDir treats the *other* compile's sources as removed).
  val testBackend: CompilerBackend =
    resolveCompilerBackend(
      config = config,
      paths = paths,
      subprocessBackend = testSubprocessBackend,
      useDaemon = useDaemon,
      absProjectPath = cwd,
      pluginJars = pluginJarsForDaemon,
    )
  val absMainClassesDir = absolutise(CLASSES_DIR, cwd)
  val testSources =
    expandKotlinSources(existingTestSources.map { absolutise(it, cwd) }).getOrElse { err ->
      eprintError("could not list Kotlin sources under ${err.path}")
      return Err(EXIT_TEST_ERROR)
    }
  val testRequestClasspath = buildList {
    add(absMainClassesDir)
    if (!testClasspath.isNullOrEmpty()) {
      addAll(testClasspath.split(pathListSeparator).filter { it.isNotEmpty() })
    }
  }
  val testRequest =
    CompileRequest(
      workingDir = cwd,
      classpath = testRequestClasspath,
      sources = testSources,
      outputPath = absolutise(TEST_CLASSES_DIR, cwd),
      // Match `testBuildCommand`: test set shares the main module's identity
      // for `internal` access. `-Xfriend-paths` carries the rest.
      moduleName = config.name,
      extraArgs =
        buildList {
          add("-jvm-target")
          add(config.build.jvmTarget)
          addAll(languageVersionArgs(config))
          addAll(pArgs)
        },
      compileScope = kolt.daemon.wire.CompileScope.Test,
      friendPaths = listOf(absMainClassesDir),
    )
  println("compiling tests...")
  val testOutcome =
    testBackend.compile(testRequest).getOrElse { error ->
      if (error is CompileError.CompilationFailed) {
        val body = renderCompilationFailure(error)
        if (body.isNotEmpty()) eprintln(maybeStripAnsi(body))
      }
      eprintln(formatCompileError(error, "test compilation"))
      return Err(EXIT_BUILD_ERROR)
    }
  printCompileWarnings(testOutcome)

  // Persist new state — only `testArtifactMtime` moves between the
  // cache check above and here. The lockfile / sources / config / def
  // mtimes can't change under the project lock, so reusing the
  // pre-compile snapshot avoids a redundant filesystem walk.
  val newState =
    currentState.copy(
      testArtifactMtime =
        if (fileExists(TEST_CLASSES_DIR)) newestMtimeAll(TEST_CLASSES_DIR) else null
    )

  val existingTestResourceDirs = filterExistingDirs(config.build.testResources, "test resource")
  val runArgs =
    jvmTestArgv(
      config = config,
      projectRoot = cwd,
      bundleClasspaths = buildResult.bundleClasspaths,
      classesDir = CLASSES_DIR,
      testClassesDir = testCmd.outputPath,
      consoleLauncherPath = consoleLauncherPath,
      testResourceDirs = existingTestResourceDirs,
      testClasspath = testClasspath,
      testArgs = testArgs,
      javaPath = javaPath,
      cliSysProps = cliSysProps,
    )
  // Release the project lock before spawning the test child. Test compile
  // above wrote build/classes/ under the lock; the test runner is a pure
  // child spawn that does not need lock-protected state, and a held lock
  // would deadlock nested kolt invocations from inside the test (#303).
  lock.close()
  println("running tests...")
  runTestsThenRecordState(testStateFile, newState) { executeCommand(runArgs) }
    .getOrElse { error ->
      when (error) {
        is ProcessError.NonZeroExit -> {
          val elapsed = testStartMark.elapsedNow()
          eprintln("tests failed in ${formatDuration(elapsed)}")
        }
        else -> eprintError("failed to run tests")
      }
      return Err(EXIT_TEST_ERROR)
    }
  val elapsed = testStartMark.elapsedNow()
  println("tests passed in ${formatDuration(elapsed)}")
  return Ok(Unit)
}

// The JVM test compile and its up-to-date check both read this list.
internal fun jvmTestSourceDirs(
  config: KoltConfig,
  exists: (String) -> Boolean = ::fileExists,
): List<String> = filterExistingDirs(effectiveTestSourceDirs(config), "test source", exists)

internal fun nativeTestBuildState(
  testConfig: KoltConfig,
  testKexePath: String,
  runnerArgs: List<String>,
): TestBuildState =
  TestBuildState(
    configMtime = fileMtime(KOLT_TOML) ?: 0L,
    sourcesNewestMtime = sourcesNewestMtimeForCache(testConfig),
    testSourcesNewestMtime = newestMtime(effectiveTestSourceDirs(testConfig)),
    testArtifactMtime = if (fileExists(testKexePath)) fileMtime(testKexePath) else null,
    defNewestMtime = newestDefMtime(testConfig),
    lockfileMtime = if (fileExists(LOCK_FILE)) fileMtime(LOCK_FILE) else null,
    runnerArgs = runnerArgs,
  )

private fun doNativeTest(
  config: KoltConfig,
  testArgs: List<String>,
  useDaemon: Boolean,
  profile: Profile,
  lock: LockHandle,
): Result<Unit, Int> {
  val existingTestSources = filterExistingDirs(config.build.testSources, "test source")
  if (existingTestSources.isEmpty()) {
    eprintError("no test sources found in ${config.build.testSources}")
    return Err(EXIT_TEST_ERROR)
  }

  val testStartMark = TimeSource.Monotonic.markNow()
  val testStateFile = testBuildStateFile(config, profile)
  val testConfig = config.copy(build = config.build.copy(testSources = existingTestSources))
  val testKexePath = outputNativeTestKexePath(testConfig, profile)

  val currentState = nativeTestBuildState(testConfig, testKexePath, testArgs)
  val cachedState =
    readFileAsString(testStateFile).getOrElse { null }?.let { parseTestBuildState(it) }

  // Cache hit short-circuits compile *and* the kexe entirely — same
  // semantics as `kolt build` and the JVM test path: input-unchanged ⇒
  // no work. The kexe run is ~24ms warm so the saving is small, but
  // keeping the rule uniform across targets removes a long-standing
  // asymmetry with `kolt build`.
  if (isTestBuildUpToDate(current = currentState, cached = cachedState)) {
    val elapsed = testStartMark.elapsedNow()
    lock.close()
    println("${config.name} tests are up to date (${formatDuration(elapsed)})")
    return Ok(Unit)
  }

  // Out of date → rebuild. Drop the state file first so any failure
  // below leaves cached=null for the next run (mirror of #50).
  if (fileExists(testStateFile)) deleteFile(testStateFile)

  val paths =
    resolveKoltPaths().getOrElse {
      eprintError("$it")
      return Err(EXIT_TEST_ERROR)
    }
  val managedKonancBin =
    ensureKonancBin(config.kotlin.effectiveCompiler, paths).getOrElse {
      eprintError("${it.message}")
      return Err(EXIT_TEST_ERROR)
    }
  val managedJdkBins =
    ensureJdkBinsFromConfig(config, paths).getOrElse {
      return Err(it)
    }
  val nativePluginArgs =
    resolvePluginArgs(config, paths, EXIT_TEST_ERROR).getOrElse {
      eprintError("${it.message}")
      return Err(it.exitCode)
    }

  val depKlibs =
    resolveNativeDependencies(config, paths).getOrElse {
      return Err(it)
    }

  ensureDirectoryRecursive(BUILD_DIR).getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_BUILD_ERROR)
  }

  val cinteropKlibs =
    runCinterop(config, paths, javaHome = managedJdkBins.home).getOrElse {
      return Err(it)
    }
  val klibs = depKlibs + cinteropKlibs

  val cwd =
    currentWorkingDirectory()
      ?: run {
        eprintError("could not determine current working directory")
        return Err(EXIT_BUILD_ERROR)
      }
  val subprocessBackend =
    NativeSubprocessBackend(
      konancBin = managedKonancBin,
      javaHome = managedJdkBins.home,
      jdkMajorVersion = jdkMajorVersionFor(config),
      jvmCrashDir = nativeTargetDir(config, profile),
    )
  val backend: NativeCompilerBackend =
    resolveNativeCompilerBackend(
      config = config,
      paths = paths,
      subprocessBackend = subprocessBackend,
      useDaemon = useDaemon,
      absProjectPath = cwd,
    )

  val libraryCmd =
    nativeTestLibraryCommand(
      testConfig,
      pluginArgs = nativePluginArgs,
      konancPath = managedKonancBin,
      klibs = klibs,
      profile = profile,
      konanDataDir = paths.konanDataDir(config.kotlin.effectiveCompiler),
    )
  ensureDirectoryRecursive(libraryCmd.outputPath.substringBeforeLast('/')).getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_BUILD_ERROR)
  }
  println("compiling tests (native)...")
  // ADR 0024 §4: backend.compile takes konanc args *after* the binary;
  // mirror doNativeBuildInner's drop(1).
  runNativeCompileAttempt(backend, libraryCmd.args.drop(1)).getOrElse { error ->
    reportNativeCompileError(error, "test compilation")
    return Err(EXIT_BUILD_ERROR)
  }

  val linkCmd =
    nativeTestLinkCommand(
      testConfig,
      konancPath = managedKonancBin,
      klibs = klibs,
      profile = profile,
      konanDataDir = paths.konanDataDir(config.kotlin.effectiveCompiler),
    )
  println("linking tests (native)...")
  runNativeCompileAttempt(backend, linkCmd.args.drop(1)).getOrElse { error ->
    reportNativeCompileError(error, "test linking")
    return Err(EXIT_BUILD_ERROR)
  }

  if (!fileExists(linkCmd.outputPath)) {
    eprintError("${linkCmd.outputPath} not produced by konanc")
    return Err(EXIT_BUILD_ERROR)
  }

  val newState = currentState.copy(testArtifactMtime = fileMtime(linkCmd.outputPath))

  val runCmd = nativeTestRunCommand(testConfig, testArgs, profile)
  // Release the project lock before spawning the test child. The build
  // / link above ran under the lock; the test kexe
  // run is a pure child spawn that does not need lock-protected state,
  // and a held lock would deadlock nested kolt invocations from inside
  // the test (#303).
  lock.close()
  println("running tests...")
  runTestsThenRecordState(testStateFile, newState) { executeCommand(runCmd.args) }
    .getOrElse { error ->
      when (error) {
        is ProcessError.NonZeroExit -> {
          val elapsed = testStartMark.elapsedNow()
          eprintln("tests failed in ${formatDuration(elapsed)}")
        }
        else -> eprintError("failed to run tests")
      }
      return Err(EXIT_TEST_ERROR)
    }
  val elapsed = testStartMark.elapsedNow()
  println("tests passed in ${formatDuration(elapsed)}")
  return Ok(Unit)
}

// Falls back to the bootstrap JDK (ADR 0017) when `[build] jdk` is unset so
// downstream consumers always have a managed `java`/`jar` available. The
// pin in `kolt.toml` still wins; this only fills the unset case.
internal fun ensureJdkBinsFromConfig(
  config: KoltConfig,
  paths: KoltPaths,
  ensureJdkBins: (String, KoltPaths) -> Result<JdkBins, ToolchainError> = ::ensureJdkBins,
): Result<JdkBins, Int> {
  val version = config.build.jdk ?: BOOTSTRAP_JDK_VERSION
  return ensureJdkBins(version, paths)
    .getOrElse { err ->
      eprintError("${err.message}")
      return Err(EXIT_BUILD_ERROR)
    }
    .let { Ok(it) }
}

internal const val WARNING_DAEMON_DIR_UNWRITABLE =
  "warning: could not create daemon state directory — falling back to subprocess compile"

// The subprocess path leaves `stderr` empty: kotlinc already wrote to the inherited stream.
private fun printCompileWarnings(outcome: CompileOutcome) {
  if (outcome.stderr.isNotEmpty()) eprintln(maybeStripAnsi(outcome.stderr.trimEnd('\n')))
}

// Daemon is never load-bearing for correctness (ADR 0016 §5): any
// precondition or wiring failure degrades to the subprocess backend.
internal fun resolveCompilerBackend(
  config: KoltConfig,
  paths: KoltPaths,
  subprocessBackend: CompilerBackend,
  useDaemon: Boolean,
  absProjectPath: String,
  bundledKotlinVersion: String = BUNDLED_DAEMON_KOTLIN_VERSION,
  pluginJars: Map<String, List<String>> = emptyMap(),
  daemonDirCreator: (String) -> Result<Unit, MkdirFailed> = ::ensureDirectoryRecursive,
  daemonBackendFactory:
    (DaemonSetup, Map<String, List<String>>, String?, String?, String) -> CompilerBackend =
    ::createDaemonBackend,
  warningSink: (String) -> Unit = ::eprintln,
  preconditionResolver:
    (KoltPaths, String, String, String) -> Result<DaemonSetup, DaemonPreconditionError> =
    { p, kotlincVersion, cwd, bundled ->
      resolveDaemonPreconditions(
        paths = p,
        kotlincVersion = kotlincVersion,
        absProjectPath = cwd,
        bundledKotlinVersion = bundled,
        warningSink = warningSink,
      )
    },
): CompilerBackend {
  if (!useDaemon) return subprocessBackend

  val setup =
    preconditionResolver(
        paths,
        config.kotlin.effectiveCompiler,
        absProjectPath,
        bundledKotlinVersion,
      )
      .getOrElse { err ->
        warningSink(formatDaemonPreconditionWarning(err))
        return subprocessBackend
      }

  // spawnDetached opens the log with O_CREAT but not the parent dir;
  // create it before the daemon tries to bind the socket.
  if (daemonDirCreator(setup.daemonDir).getError() != null) {
    warningSink(WARNING_DAEMON_DIR_UNWRITABLE)
    return subprocessBackend
  }

  return FallbackCompilerBackend(
    primary =
      daemonBackendFactory(
        setup,
        pluginJars,
        config.kotlin.version,
        config.kotlin.compiler,
        config.build.jvmTarget,
      ),
    fallback = subprocessBackend,
    onFallback = ::reportFallback,
  )
}

// ADR 0024 §7: native daemon is never load-bearing either. Same fallback
// shape as `resolveCompilerBackend`, but simpler: no plugin fingerprinting
// (no daemon-side plugin channel per §6) and a different precondition
// resolver.
internal fun resolveNativeCompilerBackend(
  config: KoltConfig,
  paths: KoltPaths,
  subprocessBackend: NativeCompilerBackend,
  useDaemon: Boolean,
  absProjectPath: String,
  preconditionResolver:
    (KoltPaths, String, String) -> Result<NativeDaemonSetup, NativeDaemonPreconditionError> =
    { p, kotlincVersion, cwd ->
      resolveNativeDaemonPreconditions(p, kotlincVersion, cwd)
    },
  daemonDirCreator: (String) -> Result<Unit, MkdirFailed> = ::ensureDirectoryRecursive,
  daemonBackendFactory: (NativeDaemonSetup) -> NativeCompilerBackend = ::createNativeDaemonBackend,
  warningSink: (String) -> Unit = ::eprintln,
): NativeCompilerBackend {
  if (!useDaemon) return subprocessBackend

  val setup =
    preconditionResolver(paths, config.kotlin.effectiveCompiler, absProjectPath).getOrElse { err ->
      warningSink(formatNativeDaemonPreconditionWarning(err))
      return subprocessBackend
    }

  // spawnDetached opens the log with O_CREAT but not the parent dir;
  // create it before the daemon tries to bind the socket. Mirrors the
  // JVM daemon wiring.
  if (daemonDirCreator(setup.daemonDir).getError() != null) {
    warningSink(WARNING_DAEMON_DIR_UNWRITABLE)
    return subprocessBackend
  }

  return FallbackNativeCompilerBackend(
    primary = daemonBackendFactory(setup),
    fallback = subprocessBackend,
    onFallback = ::reportNativeFallback,
  )
}

internal fun createNativeDaemonBackend(setup: NativeDaemonSetup): NativeCompilerBackend =
  NativeDaemonBackend(
    javaBin = setup.javaBin,
    daemonLaunchArgs = setup.daemonLaunchArgs,
    konancJar = setup.konancJar,
    konanHome = setup.konanHome,
    socketPath = setup.socketPath,
    logPath = setup.logPath,
    jvmCrashDir = setup.daemonDir,
    onSpawn = { eprintln("starting native compiler daemon...") },
  )

internal fun createDaemonBackend(
  setup: DaemonSetup,
  pluginJars: Map<String, List<String>>,
  kotlinLanguageVersion: String?,
  kotlinCompilerVersion: String?,
  jvmTarget: String,
): CompilerBackend {
  // Plugin jars, the user's `[kotlin]` version pair, and the JVM target are baked
  // into the daemon at spawn time. A fingerprint in the socket name forces a new
  // daemon when any of those inputs change so a stale daemon does not emit
  // obsolete `-Xplugin=` / `-language-version` / `-jvm-target` args for a refreshed
  // request.
  val fp =
    daemonInputsFingerprint(pluginJars, kotlinLanguageVersion, kotlinCompilerVersion, jvmTarget)
  val socketPath = applyDaemonInputsFingerprintToFile(setup.socketPath, fp)
  val logPath = applyDaemonInputsFingerprintToFile(setup.logPath, fp)
  return DaemonCompilerBackend(
    javaBin = setup.javaBin,
    daemonLaunchArgs = setup.daemonLaunchArgs,
    compilerJars = setup.compilerJars,
    btaImplJars = setup.btaImplJars,
    socketPath = socketPath,
    logPath = logPath,
    pluginJars = pluginJars,
    kotlinLanguageVersion = kotlinLanguageVersion,
    kotlinCompilerVersion = kotlinCompilerVersion,
    jvmTarget = jvmTarget,
    onSpawn = { eprintln("starting compiler daemon...") },
  )
}

// Inner classpath order is significant (BTA plugin classpath order). Alias
// order is normalised to keep the fingerprint stable across map iteration
// orders.
internal fun daemonInputsFingerprint(
  pluginJars: Map<String, List<String>>,
  kotlinLanguageVersion: String?,
  kotlinCompilerVersion: String?,
  jvmTarget: String,
): String {
  val pluginsCanonical =
    pluginJars.entries
      .sortedBy { it.key }
      .joinToString(";") { (alias, cp) -> "$alias=${cp.joinToString(":")}" }
  val canonical =
    "plugins=$pluginsCanonical|lang=${kotlinLanguageVersion ?: ""}|cc=${kotlinCompilerVersion ?: ""}|jvm=$jvmTarget"
  return kolt.infra.sha256Hex(canonical.encodeToByteArray()).take(JVM_DAEMON_FINGERPRINT_LENGTH)
}

internal fun applyDaemonInputsFingerprintToFile(path: String, fingerprint: String): String {
  val slash = path.lastIndexOf('/')
  val dir = if (slash >= 0) path.substring(0, slash + 1) else ""
  val name = if (slash >= 0) path.substring(slash + 1) else path
  val dot = name.lastIndexOf('.')
  return if (dot > 0) {
    "$dir${name.substring(0, dot)}-$fingerprint${name.substring(dot)}"
  } else {
    "$dir$name-$fingerprint"
  }
}

// Read KOLT_LOCK_TIMEOUT_MS from the env. Anything that does not parse as
// a non-negative Long (unset, empty, "abc", "-5") collapses to the
// default. Zero is allowed and means "fail immediately if a peer holds".
// Duplicated in DependencyCommands by design (tasks.md 3.1: no shared
// abstraction yet) — the two CLI layers stay independently understandable.
@OptIn(ExperimentalForeignApi::class)
internal fun parseLockTimeoutMs(): Long {
  val raw = getenv("KOLT_LOCK_TIMEOUT_MS")?.toKString()
  val parsed = raw?.toLongOrNull() ?: return ProjectLock.DEFAULT_TIMEOUT_MS
  return if (parsed >= 0L) parsed else ProjectLock.DEFAULT_TIMEOUT_MS
}

// Wrap a build-system entry in the project-local advisory lock. The
// lock guards `kolt.lock` rewrite and `build/` finalisation — a peer
// that holds it for longer than the (env-overridable) timeout exits via
// EXIT_LOCK_TIMEOUT; a flock(2) IO failure (FS read-only, EBADF, ...)
// drops to EXIT_BUILD_ERROR with errno + message on stderr.
//
// The handle is passed to `body` so callers that spawn long-running
// children (`kolt test` runner, `kolt run` target) can release the lock
// before the spawn. Without an early release the lock survives the
// child's lifetime, deadlocking nested kolt invocations from inside the
// child against the parent's still-held lock (#303). `LockHandle.close`
// is idempotent, so the outer `use { }` cleanup remains correct on the
// happy path and on early-error returns.
private inline fun <T> withProjectLock(
  crossinline body: (LockHandle) -> Result<T, Int>
): Result<T, Int> {
  ensureDirectoryRecursive(BUILD_DIR).getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_BUILD_ERROR)
  }
  val timeoutMs = parseLockTimeoutMs()
  val handle: LockHandle =
    ProjectLock.acquire(BUILD_DIR, timeoutMs).getOrElse { lockError ->
      return Err(mapLockErrorToExitCode(lockError, timeoutMs))
    }
  return handle.use { body(handle) }
}

private fun mapLockErrorToExitCode(error: LockError, requestedTimeoutMs: Long): Int =
  when (error) {
    is LockError.TimedOut -> {
      val reportedMs = if (error.waitedMs > 0L) error.waitedMs else requestedTimeoutMs
      eprintError(
        "lock acquisition timed out after ${reportedMs}ms; another kolt build may be stuck"
      )
      EXIT_LOCK_TIMEOUT
    }
    is LockError.IoError -> {
      eprintError(
        "could not acquire build lock at $BUILD_DIR/.kolt-build.lock (errno=${error.errno}: ${error.message})"
      )
      EXIT_BUILD_ERROR
    }
  }
