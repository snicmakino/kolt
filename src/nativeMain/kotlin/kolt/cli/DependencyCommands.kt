package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.build.*
import kolt.concurrency.LockError
import kolt.concurrency.LockHandle
import kolt.concurrency.ProjectLock
import kolt.config.*
import kolt.infra.*
import kolt.infra.output.eprintDiagnostic
import kolt.infra.output.eprintError
import kolt.infra.output.eprintWarning
import kolt.resolve.*
import kolt.usertool.ToolEntry
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

internal fun doAdd(args: List<String>): Result<Unit, Int> {
  val addArgs =
    parseAddArgs(args).getOrElse { error ->
      when (error) {
        is AddArgsError.MissingCoordinate ->
          eprintln("usage: kolt add <group:artifact[:version]> [--test]")
        is AddArgsError.InvalidFormat -> eprintError("invalid coordinate '${error.input}'")
      }
      return Err(EXIT_USAGE_ERROR)
    }

  return withDependencyLock { doAddInner(addArgs) }
}

private fun doAddInner(addArgs: AddArgs): Result<Unit, Int> {
  val toml =
    readFileAsString(KOLT_TOML).getOrElse { error ->
      eprintError("could not read ${error.path}")
      return Err(EXIT_CONFIG_ERROR)
    }

  val config =
    parseConfig(toml, path = absoluteKoltTomlPath()).getOrElse { error ->
      when (error) {
        is ConfigError.ParseFailed -> eprintDiagnostic(renderConfigError(error))
      }
      return Err(EXIT_CONFIG_ERROR)
    }

  val version =
    if (addArgs.version != null) {
      addArgs.version
    } else {
      fetchLatestVersion(addArgs.group, addArgs.artifact, config.repositories.values.toList())
        .getOrElse {
          return Err(it)
        }
    }

  val groupArtifact = "${addArgs.group}:${addArgs.artifact}"
  val updatedToml =
    addDependencyToToml(toml, groupArtifact, version, addArgs.isTest).getOrElse { error ->
      when (error) {
        is AlreadyExists ->
          eprintError(
            "'${error.groupArtifact}' already exists in ${if (addArgs.isTest) "[test-dependencies]" else "[dependencies]"}"
          )
      }
      return Err(EXIT_DEPENDENCY_ERROR)
    }

  // Resolve before persisting kolt.toml so an unfetchable coordinate
  // leaves the file byte-identical. `resolveDependencies` may rewrite
  // kolt.lock on the success path, so on a subsequent kolt.toml write
  // failure the lockfile can be ahead of kolt.toml — self-healing on
  // the next resolve.
  val newConfig =
    parseConfig(updatedToml).getOrElse {
      // Unreachable: `addDependencyToToml` produced `updatedToml` from
      // an already-parsed `toml` plus a validated coordinate, so the
      // result must reparse.
      error("invariant violation: addDependencyToToml emitted unparseable TOML: $it")
    }
  resolveDependencies(newConfig, allowLockfileMigration = true).getOrElse {
    return Err(it)
  }

  writeFileAsString(KOLT_TOML, updatedToml).getOrElse { error ->
    eprintError("could not write ${error.path}")
    return Err(EXIT_CONFIG_ERROR)
  }

  val section = if (addArgs.isTest) "[test-dependencies]" else "[dependencies]"
  println("added $groupArtifact = \"$version\" to $section")
  println("fetch complete")
  return Ok(Unit)
}

internal fun doRemove(args: List<String>): Result<Unit, Int> {
  val groupArtifact =
    parseRemoveArgs(args).getOrElse { error ->
      when (error) {
        is RemoveArgsError.MissingCoordinate -> eprintln("usage: kolt remove <group:artifact>")
        is RemoveArgsError.InvalidFormat -> eprintError("invalid coordinate '${error.input}'")
      }
      return Err(EXIT_USAGE_ERROR)
    }

  return withDependencyLock { doRemoveInner(groupArtifact) }
}

private fun doRemoveInner(groupArtifact: String): Result<Unit, Int> {
  val toml =
    readFileAsString(KOLT_TOML).getOrElse { error ->
      eprintError("could not read ${error.path}")
      return Err(EXIT_CONFIG_ERROR)
    }

  val result = removeDependencyFromToml(toml, groupArtifact)
  if (result.removed.isEmpty()) {
    println("no entry for $groupArtifact in [dependencies] or [test-dependencies]")
    return Ok(Unit)
  }

  writeFileAsString(KOLT_TOML, result.newToml).getOrElse { error ->
    eprintError("could not write ${error.path}")
    return Err(EXIT_CONFIG_ERROR)
  }

  for (entry in result.removed) {
    val section = if (entry.isTest) "[test-dependencies]" else "[dependencies]"
    println("removed $groupArtifact = \"${entry.version}\" from $section")
  }

  // doFetchInner (not doFetch) — the outer lock acquired by doRemove
  // already covers the fetch; calling doFetch would attempt a second
  // flock(2) acquire on a fresh OFD and deadlock against ourselves.
  return doFetchInner()
}

private fun fetchLatestVersion(
  group: String,
  artifact: String,
  repos: List<Repository>,
): Result<String, Int> {
  val paths =
    resolveKoltPaths().getOrElse {
      eprintError("$it")
      return Err(EXIT_DEPENDENCY_ERROR)
    }
  val groupPath = group.replace('.', '/')
  val metadataPath = "${paths.cacheBase}/$groupPath/$artifact/maven-metadata.xml"

  ensureDirectoryRecursive("${paths.cacheBase}/$groupPath/$artifact").getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_DEPENDENCY_ERROR)
  }

  eprintln("fetching latest version of $group:$artifact...")
  val failure =
    downloadFromRepositories(
        repos,
        metadataPath,
        { repo -> buildMetadataDownloadUrl(group, artifact, repo.url) },
        ::downloadFile,
      )
      .getError()
  if (failure != null) {
    eprintDiagnostic(
      formatResolveError(ResolveError.MetadataDownloadFailed("$group:$artifact", failure))
    )
    return Err(EXIT_DEPENDENCY_ERROR)
  }

  val xml =
    readFileAsString(metadataPath).getOrElse { error ->
      eprintError("could not read ${error.path}")
      return Err(EXIT_DEPENDENCY_ERROR)
    }

  val resolution =
    parseMetadataXml(xml).getOrElse { error ->
      eprintError("${error.message}")
      return Err(EXIT_DEPENDENCY_ERROR)
    }
  if (resolution.fallbackToPrerelease) {
    eprintWarning("no stable release found for $group:$artifact; using ${resolution.version}")
  }
  return Ok(resolution.version)
}

internal fun doFetch(): Result<Unit, Int> = withDependencyLock { doFetchInner() }

private fun doFetchInner(): Result<Unit, Int> {
  val config =
    loadProjectConfig().getOrElse {
      return Err(it)
    }
  // `kolt fetch` is the single command that may rewrite a v3 kolt.lock
  // as v4 (with a stderr warning). All other commands surface an error
  // and exit so build behavior never silently re-resolves on a stale
  // lockfile. See spec jvm-sys-props design.md, Migration Strategy.
  resolveDependencies(config, allowLockfileMigration = true).getOrElse {
    return Err(it)
  }
  println("fetch complete")
  return Ok(Unit)
}

internal fun doUpdate(): Result<Unit, Int> = withDependencyLock { doUpdateInner() }

// Cache eviction is reserved for `kolt cache clean`: `~/.kolt/cache/` is
// host-shared, so a project-local update must not invalidate other projects'
// entries.
private fun doUpdateInner(): Result<Unit, Int> {
  val config =
    loadProjectConfig().getOrElse {
      return Err(it)
    }
  val mainSeeds = autoInjectedMainDeps(config) + config.dependencies
  val testSeeds = autoInjectedTestDeps(config) + config.testDependencies
  val bundleSeedsAll =
    config.classpaths.values.fold(emptyMap<String, String>()) { acc, m -> acc + m }
  val allSeeds = mainSeeds + testSeeds + bundleSeedsAll
  if (allSeeds.isEmpty() && config.tools.isEmpty()) {
    println("no dependencies to update")
    return Ok(Unit)
  }

  val paths =
    resolveKoltPaths().getOrElse {
      eprintError("$it")
      return Err(EXIT_DEPENDENCY_ERROR)
    }

  val resolverDeps = createResolverDeps()
  val resolvedDeps: List<ResolvedDep>
  val bundleDeps: Map<String, List<ResolvedDep>>
  if (allSeeds.isEmpty()) {
    resolvedDeps = emptyList()
    bundleDeps = emptyMap()
  } else {
    eprintln("updating dependencies...")
    val progress = newStderrProgressSink()
    val resolveResult =
      resolve(
          config,
          null,
          paths.cacheBase,
          resolverDeps,
          mainSeeds = mainSeeds,
          testSeeds = testSeeds,
          progress = progress,
        )
        .getOrElse { error ->
          eprintDiagnostic(formatResolveError(error))
          return Err(EXIT_DEPENDENCY_ERROR)
        }

    // Bundles re-resolve with `existingLock = null` so `[classpaths.<name>]`
    // follow the same update policy as main / test.
    val bundleResolutions =
      resolveAllBundles(
          config,
          existingLock = null,
          paths.cacheBase,
          resolverDeps,
          progress = progress,
        )
        .getOrElse { error ->
          eprintDiagnostic(formatResolveError(error))
          return Err(EXIT_DEPENDENCY_ERROR)
        }
    resolvedDeps = resolveResult.deps
    bundleDeps = bundleResolutions.mapValues { it.value.deps }
  }

  // Re-resolve [tools] independently of [dependencies] / [classpaths] (R4.1) using the
  // transitive-skip path; merge into the same atomic lockfile write so [dependencies] readers
  // never observe a half-written file.
  val toolsBundles =
    if (config.tools.isEmpty()) emptyMap()
    else {
      eprintln("updating tools...")
      buildToolsBundleLockMap(config.tools) { coord, classifier, _ ->
          resolveSingleArtifact(
            coord = coord,
            classifier = classifier,
            repos = config.repositories.values.toList(),
            cacheBase = paths.cacheBase,
            deps = resolverDeps,
          )
        }
        .getOrElse { error ->
          eprintDiagnostic(formatResolveError(error))
          return Err(EXIT_DEPENDENCY_ERROR)
        }
    }

  val toolsCount = toolsBundles.values.sumOf { it.size }
  when (val plan = planUpdateLockWrite(config, resolvedDeps, bundleDeps, toolsBundles)) {
    is UpdateLockWrite.Write ->
      writeFileAsString(LOCK_FILE, serializeLockfile(plan.lockfile)).getOrElse { error ->
        eprintError("could not write ${error.path}")
        return Err(EXIT_DEPENDENCY_ERROR)
      }
    UpdateLockWrite.Remove ->
      if (fileExists(LOCK_FILE)) {
        removeFile(LOCK_FILE).getOrElse { error ->
          eprintError("could not remove ${error.path}")
          return Err(EXIT_DEPENDENCY_ERROR)
        }
        println("removed $LOCK_FILE")
      }
  }
  if (config.build.target in NATIVE_TARGETS) {
    if (resolvedDeps.isNotEmpty()) {
      println(
        "resolved ${resolvedDeps.size} dependencies; kolt.lock does not pin native dependencies yet"
      )
    }
    if (toolsCount > 0) println("pinned $toolsCount [tools] jars in $LOCK_FILE")
  } else {
    println(
      "updated ${resolvedDeps.size + bundleDeps.values.sumOf { it.size } + toolsCount} dependencies"
    )
  }
  return Ok(Unit)
}

internal sealed interface UpdateLockWrite {
  data class Write(val lockfile: Lockfile) : UpdateLockWrite

  data object Remove : UpdateLockWrite
}

// Native dependencies are never pinned: no native build reads kolt.lock, and one sha256 per
// coordinate cannot hold a klib plus its cinterop klibs (#688). [tools] pins stay because
// `kolt tool run` reads them on every target.
internal fun planUpdateLockWrite(
  config: KoltConfig,
  deps: List<ResolvedDep>,
  bundleDeps: Map<String, List<ResolvedDep>>,
  toolsBundles: Map<String, Map<String, LockEntry>>,
): UpdateLockWrite {
  if (config.build.target !in NATIVE_TARGETS) {
    return UpdateLockWrite.Write(
      buildLockfileFromResolved(config, deps, bundleDeps).copy(toolsBundles = toolsBundles)
    )
  }
  if (toolsBundles.isEmpty()) return UpdateLockWrite.Remove
  return UpdateLockWrite.Write(
    buildLockfileFromResolved(config, deps = emptyList()).copy(toolsBundles = toolsBundles)
  )
}

/**
 * Map each `[tools.<alias>]` entry through [resolve] (typically
 * `BundleResolver.resolveSingleArtifact`) and gather the per-alias lockfile shape. Pure
 * orchestration so unit tests can drive it with a stubbed resolver — mirrors the design contract
 * that `kolt update` is the sole `[tools]` write path.
 *
 * The lambda signature matches `resolveSingleArtifact` (coord, classifier, deps), but the third
 * argument is unused inside the helper and exists only so the production wiring can pass through
 * any state the caller wants without changing the helper shape later.
 */
internal fun buildToolsBundleLockMap(
  tools: Map<String, ToolEntry>,
  resolve: (Coordinate, String?, ResolverDeps?) -> Result<SingleArtifact, ResolveError>,
): Result<Map<String, Map<String, LockEntry>>, ResolveError> {
  if (tools.isEmpty()) return Ok(emptyMap())
  val out = LinkedHashMap<String, Map<String, LockEntry>>(tools.size)
  for ((alias, entry) in tools) {
    val artifact =
      resolve(entry.coords, entry.classifier, null).getOrElse {
        return Err(it)
      }
    val ga = "${entry.coords.group}:${entry.coords.artifact}"
    val innerKey = if (entry.classifier == null) ga else "$ga:${entry.classifier}"
    out[alias] =
      mapOf(innerKey to LockEntry(version = entry.coords.version, sha256 = artifact.sha256))
  }
  return Ok(out)
}

internal data class DepsTreeSeeds(
  val mainSeeds: Map<String, String>,
  val testSeeds: Map<String, String>,
) {
  val isEmpty: Boolean
    get() = mainSeeds.isEmpty() && testSeeds.isEmpty()
}

internal fun depsTreeSeeds(config: KoltConfig): DepsTreeSeeds =
  DepsTreeSeeds(
    // `autoInjectedMainDeps` filters by target (JVM only); native paths
    // see an empty injected map and the tree shape stays the same as
    // before. Mirrors the auto-inject applied in `resolveDependencies`.
    mainSeeds = autoInjectedMainDeps(config) + config.dependencies,
    // Native targets don't auto-inject `kotlin-test-junit5`; the
    // `autoInjectedTestDeps` helper already filters by target, so both
    // JVM and native paths share this expression.
    testSeeds = autoInjectedTestDeps(config) + config.testDependencies,
  )

internal fun doTree(): Result<Unit, Int> {
  val config =
    loadProjectConfig().getOrElse {
      return Err(it)
    }

  val seeds = depsTreeSeeds(config)
  if (seeds.isEmpty) {
    println("no dependencies")
    return Ok(Unit)
  }

  val paths =
    resolveKoltPaths().getOrElse {
      eprintError("$it")
      return Err(EXIT_DEPENDENCY_ERROR)
    }

  if (config.build.target in NATIVE_TARGETS) {
    val nativeLookup =
      createNativeLookup(
        config.repositories.values.toList(),
        paths.cacheBase,
        createResolverDeps(),
        nativeTarget = konanTargetGradleName(config.build.target),
      )
    if (seeds.mainSeeds.isNotEmpty()) {
      val tree = buildNativeDependencyTree(seeds.mainSeeds, nativeLookup)
      println(formatDependencyTree(tree))
    }
    if (seeds.testSeeds.isNotEmpty()) {
      if (seeds.mainSeeds.isNotEmpty()) println()
      println("test dependencies:")
      val testTree = buildNativeDependencyTree(seeds.testSeeds, nativeLookup)
      println(formatDependencyTree(testTree))
    }
    return Ok(Unit)
  }

  val pomLookup =
    createPomLookup(config.repositories.values.toList(), paths.cacheBase, createResolverDeps())
  if (seeds.mainSeeds.isNotEmpty()) {
    val tree = buildDependencyTree(seeds.mainSeeds, pomLookup)
    println(formatDependencyTree(tree))
  }
  if (seeds.testSeeds.isNotEmpty()) {
    if (seeds.mainSeeds.isNotEmpty()) println()
    println("test dependencies:")
    val testTree = buildDependencyTree(seeds.testSeeds, pomLookup)
    println(formatDependencyTree(testTree))
  }
  val bundlesSection = buildBundlesSection(config.classpaths, pomLookup)
  if (bundlesSection.isNotEmpty()) {
    if (seeds.mainSeeds.isNotEmpty() || seeds.testSeeds.isNotEmpty()) println()
    println(bundlesSection)
  }
  return Ok(Unit)
}

// Renders the [classpaths.<name>] block of `kolt tree` (Req 4.2). Pure
// projection over the bundle declarations + a JVM POM lookup; the only
// reason this is internal-and-public-to-the-test is so we can assert the
// format without invoking `createPomLookup` (which hits the network).
//
// Empty bundle map yields an empty string so the caller skips the section
// entirely (no header, no separator).
internal fun buildBundlesSection(
  bundles: Map<String, Map<String, String>>,
  pomLookup: (groupArtifact: String, version: String) -> PomInfo?,
): String {
  if (bundles.isEmpty()) return ""
  val parts = mutableListOf<String>()
  parts.add("bundles:")
  val perBundle =
    bundles.entries.map { (bundleName, seeds) ->
      val tree = buildDependencyTree(seeds, pomLookup)
      "$bundleName:\n${formatDependencyTree(tree)}"
    }
  // Blank line between the section header and the first bundle, plus blank
  // lines between subsequent bundles. Mirrors the visual cadence of the
  // existing main / test sections (which the caller separates with `println()`).
  parts.add("")
  parts.add(perBundle.joinToString("\n\n"))
  return parts.joinToString("\n")
}

// Read KOLT_LOCK_TIMEOUT_MS from the env. Anything that does not parse as
// a non-negative Long (unset, empty, "abc", "-5") collapses to the
// default. Zero is allowed and means "fail immediately if a peer holds".
// Duplicated from BuildCommands by design (tasks.md 3.2: no shared
// abstraction yet) — the two CLI layers stay independently understandable.
@OptIn(ExperimentalForeignApi::class)
internal fun parseDependencyLockTimeoutMs(): Long {
  val raw = getenv("KOLT_LOCK_TIMEOUT_MS")?.toKString()
  val parsed = raw?.toLongOrNull() ?: return ProjectLock.DEFAULT_TIMEOUT_MS
  return if (parsed >= 0L) parsed else ProjectLock.DEFAULT_TIMEOUT_MS
}

// Wrap a deps-system entry in the project-local advisory lock. Mirrors
// `withProjectLock` in BuildCommands but routes IO failures to
// EXIT_DEPENDENCY_ERROR (the deps tree of CLI exit codes — task 3.2).
internal inline fun <T> withDependencyLock(crossinline body: () -> Result<T, Int>): Result<T, Int> {
  ensureDirectoryRecursive(BUILD_DIR).getOrElse { error ->
    eprintError("could not create directory ${error.path}")
    return Err(EXIT_DEPENDENCY_ERROR)
  }
  val timeoutMs = parseDependencyLockTimeoutMs()
  val handle: LockHandle =
    ProjectLock.acquire(BUILD_DIR, timeoutMs).getOrElse { lockError ->
      return Err(mapDependencyLockErrorToExitCode(lockError, timeoutMs))
    }
  return handle.use { body() }
}

private fun mapDependencyLockErrorToExitCode(error: LockError, requestedTimeoutMs: Long): Int =
  when (error) {
    is LockError.TimedOut -> {
      val reportedMs = if (error.waitedMs > 0L) error.waitedMs else requestedTimeoutMs
      eprintError(
        "lock acquisition timed out after ${reportedMs}ms; " + "another kolt build may be stuck"
      )
      EXIT_LOCK_TIMEOUT
    }
    is LockError.IoError -> {
      eprintError(
        "could not acquire build lock at $BUILD_DIR/.kolt-build.lock " +
          "(errno=${error.errno}: ${error.message})"
      )
      EXIT_DEPENDENCY_ERROR
    }
  }
