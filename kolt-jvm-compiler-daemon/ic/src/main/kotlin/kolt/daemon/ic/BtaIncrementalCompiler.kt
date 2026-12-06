@file:OptIn(ExperimentalBuildToolsApi::class, ExperimentalCompilerArgument::class)

package kolt.daemon.ic

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.net.URLClassLoader
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import org.jetbrains.kotlin.buildtools.api.BaseCompilationOperation
import org.jetbrains.kotlin.buildtools.api.BaseIncrementalCompilationConfiguration
import org.jetbrains.kotlin.buildtools.api.BuildOperation
import org.jetbrains.kotlin.buildtools.api.CompilationResult
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.jetbrains.kotlin.buildtools.api.KotlinToolchains
import org.jetbrains.kotlin.buildtools.api.SharedApiClassesClassLoader
import org.jetbrains.kotlin.buildtools.api.SourcesChanges
import org.jetbrains.kotlin.buildtools.api.arguments.ExperimentalCompilerArgument
import org.jetbrains.kotlin.buildtools.api.arguments.JvmCompilerArguments
import org.jetbrains.kotlin.buildtools.api.jvm.JvmPlatformToolchain.Companion.jvm
import org.jetbrains.kotlin.buildtools.api.jvm.operations.JvmCompilationOperation
import org.jetbrains.kotlin.buildtools.api.trackers.BuildMetricsCollector

// Adapter over kotlin-build-tools-api 2.5.0 per ADR 0019 §3.
//
// Classloader topology (issue #112 acceptance criterion 2 relies on this):
//
//   daemon-core classloader
//     └─ SharedApiClassesClassLoader  (serves org.jetbrains.kotlin.buildtools.api.*
//         └─ URLClassLoader            only — no -impl classes reachable upward)
//             └─ kotlin-build-tools-impl-*.jar [+ transitive]
//
// The entire BTA call sequence is fenced by a single `try { ... } catch (Throwable)`
// at the adapter boundary so that a thrown `KotlinBuildToolsException` (or any other
// failure mode on the experimental surface) becomes an `IcError.InternalError`
// instead of propagating into daemon core. Per ADR 0019 §7, `InternalError` is the
// signal B-2b's self-heal path keys off — it must cover both (a) thrown exceptions
// and (b) non-COMPILATION_ERROR `CompilationResult` values (`COMPILER_INTERNAL_ERROR`,
// `COMPILATION_OOM_ERROR`), because those are compiler-infrastructure failures, not
// user-code type errors. Only `COMPILATION_ERROR` represents "the user's source
// does not type-check" and is the one variant that must reach daemon core as
// `CompilationFailed`.
class BtaIncrementalCompiler
private constructor(
  private val toolchain: KotlinToolchains,
  // Pre-resolved per ADR 0019 §9; daemon hands plugin paths through
  // unchanged.
  private val pluginJars: Map<String, List<Path>>,
  // Wire-supplied per ADR 0019 §9; daemon hands raw values through unchanged.
  private val kotlinLanguageVersion: String?,
  private val kotlinCompilerVersion: String?,
  private val jvmTarget: String?,
  // ADR 0019 §7 observability: adapter-level counters are recorded here.
  // Defaults to no-op so tests that only care about the Result<,> shape
  // stay terse; Main wires `StderrIcMetricsSink` in production so
  // dogfood runs leave a parsable structured-metric trail.
  private val metrics: IcMetricsSink,
  // ADR 0019 §Negative follow-up (#127): caches ClasspathEntrySnapshot
  // files keyed by classpathEntryDigest. Shared across projects under a
  // version-stamped directory so kotlin-stdlib and common deps are
  // snapshotted once per daemon lifetime.
  private val classpathSnapshotCache: ClasspathSnapshotCache,
  // Global content-keyed cache for BTA's `shrunk-classpath-snapshot.bin`,
  // shared across projectIds and scopes. Cold-state `lookupAndPlace`
  // may seed the per-scope shrunk file from an exact or longest-prefix
  // cache hit; post-compile `storeIfNew` returns the freshly produced
  // file to the cache. Cache failures are logged by the cache itself
  // and never affect the compile Result — the cache is a best-effort
  // optimisation on top of BTA's existing from-scratch shrink path.
  private val shrunkSnapshotCache: ShrunkClasspathSnapshotCache,
) : IncrementalCompiler {

  // Advisory `flock` held on `<workingDir>/LOCK` for the daemon
  // process lifetime, keyed by `workingDir`. The IC reaper probes
  // `tryLock` on the same file; a held entry here means "this dir is
  // in use" and the reaper will skip it.
  //
  // Each entry caches both the `FileLock` and the backing
  // `FileChannel`. When `SelfHealingIncrementalCompiler` wipes
  // `workingDir` after a corruption, the LOCK file on disk is also
  // deleted — the cached entry then points at a dead inode and the
  // next compile must close the stale channel and re-acquire the
  // lock against the freshly-created file. A naive "cache by
  // containsKey" short-circuit would leave the daemon holding a dead
  // lock for the rest of its lifetime.
  private class HeldLock(val channel: FileChannel, val lock: FileLock)

  private val heldLocks: MutableMap<Path, HeldLock> = ConcurrentHashMap()

  override fun compile(request: IcRequest): Result<IcResponse, IcError> =
    try {
      executeCompile(request)
    } catch (vme: VirtualMachineError) {
      // ADR 0019 §7: JVM-fatal errors are **not** absorbed. Routing an
      // `OutOfMemoryError` through `IcError.InternalError` would fire
      // `SelfHealingIncrementalCompiler`'s wipe+retry path, which
      // allocates more objects and reproduces the OOM in a loop. Let
      // the VME propagate past daemon core so `FallbackCompilerBackend`
      // (ADR 0016 §5) can take over — that is the escape hatch for
      // "the daemon JVM itself is broken".
      throw vme
    } catch (t: Throwable) {
      Err(IcError.InternalError(t))
    }

  private fun executeCompile(request: IcRequest): Result<IcResponse, IcError> {
    // ADR 0019 §5: the adapter is the sole writer under `workingDir`.
    // Lazy mkdir (not eager on daemon startup) because the daemon does
    // not learn which project is compiling until the first request
    // arrives. `createDirectories` is a no-op if the tree already
    // exists, which is the common case for every non-initial request.
    Files.createDirectories(request.workingDir)

    // #376: with scope-segregated workingDirs (`<projectIdDir>/<scope>`),
    // LOCK and breadcrumb live at `projectIdDir` so a single project owns
    // exactly one of each — the reaper still walks `projectIdDir` and
    // does not need to know about the scope dimension.
    val projectStateDir = request.workingDir.parent
    Files.createDirectories(projectStateDir)

    // LOCK must be the first write on projectStateDir — IcReaper treats
    // LOCK-existence as proof the dir is alive, so any earlier write
    // opens a concurrent-boot wipe window. Contended LOCK continues:
    // reaper keys off existence, not ownership.
    ensureLock(projectStateDir).getOrElse {
      return Err(it)
    }

    val directorySnapshots = IcStateLayout.requestSnapshotsDirFor(request.workingDir)
    return SnapshotCacheLock.withScopeLock(directorySnapshots) {
        try {
          clearRequestSnapshots(directorySnapshots).getOrElse {
            return@withScopeLock Err(IcError.InternalError(it))
          }
          executeWithSnapshots(request, directorySnapshots)
        } finally {
          clearRequestSnapshots(directorySnapshots).getOrElse {
            metrics.record("ic.request_snapshot_cleanup_error")
          }
        }
      }
      .getOrElse { Err(IcError.InternalError(it)) }
  }

  private fun clearRequestSnapshots(directory: Path): Result<Unit, IOException> =
    try {
      Files.list(directory).use { files ->
        files
          .filter { it.fileName.toString() != IcStateLayout.LOCK_FILE }
          .forEach { Files.deleteIfExists(it) }
      }
      Ok(Unit)
    } catch (ioe: UncheckedIOException) {
      Err(ioe.cause ?: IOException(ioe))
    } catch (ioe: IOException) {
      Err(ioe)
    }

  private fun executeWithSnapshots(
    request: IcRequest,
    directorySnapshots: Path,
  ): Result<IcResponse, IcError> {
    val projectStateDir = request.workingDir.parent
    val btaWorkingDir = request.workingDir.resolve(BTA_SUBDIR)

    // IC desync guard. BTA's snapshot under `btaWorkingDir` records the
    // outputs it previously emitted but never verifies they still exist on
    // disk. When the output dir is wiped out from under the IC state — a
    // `rm -rf build`, or a CI fresh checkout paired with a cached `~/.kolt` —
    // `SourcesChanges.ToBeCalculated` finds no source delta and emits zero
    // classes, leaving the output dir (and any thin jar packaged from it)
    // empty. This shipped the empty JVM-daemon jar in v0.21.0/v0.22.0. Clear
    // the stale IC state so the compile falls back to the proven cold full
    // recompile that repopulates the output dir.
    if (outputHasNoClasses(request.outputDir) && !isEmptyDir(btaWorkingDir)) {
      btaWorkingDir.toFile().deleteRecursively()
      metrics.record(METRIC_OUTPUT_DESYNC_RECOVERED)
    }

    val wasEmptyBeforeCompile = isEmptyDir(btaWorkingDir)
    Files.createDirectories(btaWorkingDir)

    // ADR 0019 §Negative follow-up (IC reaper): drop a `project.path`
    // breadcrumb at projectStateDir so the reaper can decide whether
    // this projectId's source tree still exists. Idempotent on every
    // compile (across all scopes) — the project root is the same
    // regardless of which scope is compiling. Failure to write is
    // logged as a reaper concern and does not fail the compile.
    runCatching {
        Files.writeString(
          projectStateDir.resolve(PROJECT_PATH_BREADCRUMB),
          request.projectRoot.toString(),
          StandardOpenOption.CREATE,
          StandardOpenOption.WRITE,
          StandardOpenOption.TRUNCATE_EXISTING,
        )
      }
      .onFailure { metrics.record(METRIC_REAPER_BREADCRUMB_FAILED) }

    val builder = toolchain.jvm.jvmCompilationOperationBuilder(request.sources, request.outputDir)

    // ADR 0019 §9 + #148: kolt.toml [kotlin.plugins] → `-Xplugin=<jar>` freeArgs
    // translation happens inside the adapter, not in daemon core. The
    // translated list is pushed through `applyArgumentStrings` rather
    // than the structured `COMPILER_PLUGINS` key: the structured key is
    // BTA 2.3.20 only and rejects even an empty list on 2.3.0 / 2.3.10
    // impls, whereas `-Xplugin=` passthrough is accepted across the whole
    // 2.3.x family (verified by spike/bta-compat-138/REPORT.md §"Plugin-passthrough spike: GREEN").
    //
    // **Ordering is load-bearing.** `applyArgumentStrings` resets every
    // argument it does not mention back to the parser default — observed
    // failure: running it after `MODULE_NAME` was assigned via the
    // structured setter nulls out `moduleName` and BTA fails the compile
    // with `'moduleName' is null!` at `IncrementalJvmCompilerRunnerBase.makeServices`.
    // The structured `set(...)` calls therefore come AFTER the
    // passthrough so their values survive into the final compile.
    // Language/api-version, JVM-target, and multiplatform args must ride the same
    // applyArgumentStrings batch as plugin args — the reset-to-default behavior documented above
    // would wipe whichever translator fed an earlier call.
    val translatedPluginArgs = PluginTranslator.translate(pluginJars)
    val translatedLanguageArgs =
      LanguageVersionTranslator.translate(kotlinLanguageVersion, kotlinCompilerVersion)
    // Path-valued arguments ride the passthrough too: the structured
    // `CLASSPATH` / `X_FRIEND_PATHS` keys are `String` / `Array<String>` up
    // to BTA 2.4.x and `List<Path>` from 2.5.0, so no single typed value
    // works across impls.
    val classpathArgs =
      if (request.classpath.isEmpty()) emptyList()
      else
        listOf("-classpath", request.classpath.joinToString(File.pathSeparator) { it.toString() })
    // #376: test compile gets `-Xfriend-paths=<main classes dir>` so it
    // sees `internal` symbols from the main classes — same friend-path
    // contract as `testBuildCommand` on the subprocess path.
    val friendPathArgs =
      if (request.friendPaths.isEmpty()) emptyList()
      else listOf("-Xfriend-paths=" + request.friendPaths.joinToString(",") { it.toString() })
    // The impl has no Kotlin home, so without these kotlinc warns that it cannot find the
    // stdlib and reflect jars there. The client already puts kotlin-stdlib on the classpath.
    val noKotlinHomeArgs = listOf("-no-stdlib", "-no-reflect")
    val multiplatformArgs =
      if (!request.multiPlatform) emptyList()
      else listOf("-Xmulti-platform") + request.commonSources.map { "-Xcommon-sources=$it" }
    val freeArgs =
      translatedPluginArgs +
        translatedLanguageArgs +
        classpathArgs +
        friendPathArgs +
        multiplatformArgs +
        noKotlinHomeArgs +
        (jvmTarget?.let { listOf("-jvm-target", it) } ?: emptyList())
    if (freeArgs.isNotEmpty()) {
      builder.compilerArguments.applyArgumentStrings(freeArgs)
    }

    builder.compilerArguments[JvmCompilerArguments.MODULE_NAME] = moduleNameFor(request)
    // #127: cached by ClasspathSnapshotCache; see class doc for key/error policy.
    val dependenciesSnapshotFiles =
      classpathSnapshotCache.getOrComputeSnapshots(request.classpath, directorySnapshots)
    val dependencySnapshotsUnavailable =
      request.classpath.isNotEmpty() && dependenciesSnapshotFiles.isEmpty()

    // BTA picks this location itself: API 2.5.0 no longer takes a
    // caller-supplied path. The seed and harvest below depend on the name.
    val shrunkClasspathSnapshot = btaWorkingDir.resolve(SHRUNK_CLASSPATH_SNAPSHOT)

    // A warm scope must retain its own baseline: a historical shared snapshot can hide
    // ABI changes when directory contents repeat (A -> B -> A, #644).
    if (wasEmptyBeforeCompile) {
      shrunkSnapshotCache.lookupAndPlace(request.classpath, shrunkClasspathSnapshot)
    }

    val icConfigBuilder =
      builder.snapshotBasedIcConfigurationBuilder(
        workingDirectory = btaWorkingDir,
        sourcesChanges = SourcesChanges.ToBeCalculated,
        dependenciesSnapshotFiles = dependenciesSnapshotFiles,
      )
    // Impls below 2.4.0 accept the key and ignore it (verified 2.3.0): ADR 0022 §7.
    icConfigBuilder[BaseIncrementalCompilationConfiguration.TRACK_CONFIGURATION_INPUTS] = true
    icConfigBuilder[BaseIncrementalCompilationConfiguration.FORCE_RECOMPILATION] =
      dependencySnapshotsUnavailable
    val icConfig = icConfigBuilder.build()
    builder[JvmCompilationOperation.INCREMENTAL_COMPILATION] = icConfig

    // ADR 0019 §7 "observability via metrics": attach a BTA-level
    // `BuildMetricsCollector` that forwards every internal counter to
    // the adapter's `IcMetricsSink` with an `ic.bta.` prefix. A future
    // `kolt doctor` or smoke test can then see the raw BTA numbers
    // (compiled file counts, lines analysed, etc.) without daemon
    // core knowing the metric names.
    builder[BuildOperation.METRICS_COLLECTOR] =
      object : BuildMetricsCollector {
        override fun collectMetric(
          name: String,
          type: BuildMetricsCollector.ValueType,
          value: Long,
        ) {
          metrics.record("ic.bta.${sanitiseMetricName(name)}", value)
        }
      }

    // ADR 0019 §7: BTA returns no diagnostics in `CompilationResult`; the renderer
    // formats each one and BTA hands the text to the injected logger.
    // Impls below 2.4.0 accept the key and never call the renderer (verified 2.3.0); their
    // diagnostics keep BTA's default `file://<path>:<line>:<col> <message>` text.
    builder[BaseCompilationOperation.COMPILER_MESSAGE_RENDERER] =
      KotlincTextRenderer(request.projectRoot)

    val diagnostics = CapturingKotlinLogger(metrics)

    // Per-request `BuildSession`: ADR 0019 §6.
    val policy = toolchain.createInProcessExecutionPolicy()
    val start = TimeSource.Monotonic.markNow()
    val op = builder.build()
    val compilationResult =
      toolchain.createBuildSession().use { session ->
        session.executeOperation(op, policy, diagnostics)
      }
    val wall = start.elapsedNow().toLong(DurationUnit.MILLISECONDS)

    return when (compilationResult) {
      CompilationResult.COMPILATION_SUCCESS -> {
        metrics.record(METRIC_SUCCESS)
        metrics.record(METRIC_WALL_MS, wall)
        // Record cold-state and forced full recompiles without relying on
        // version-specific BTA compiled-file metrics (ADR 0019 §7).
        if (wasEmptyBeforeCompile || dependencySnapshotsUnavailable) {
          metrics.record(METRIC_FALLBACK_TO_FULL)
        }
        // Return the freshly produced shrunk file to the global cache
        // so the next compile against the same classpath can hit it.
        // Only on the success branch — a failed compile may have left
        // a torn shrunk file behind. Cache errors are logged and never
        // propagate to the compile Result.
        shrunkSnapshotCache.storeIfNew(request.classpath, shrunkClasspathSnapshot)
        Ok(
          IcResponse(wallMillis = wall, compiledFileCount = null, messages = diagnostics.messages())
        )
      }
      // User source does not type-check. The captured logger
      // lines are the actual kotlinc diagnostics; we fall
      // back to a synthetic "kotlinc reported ..." line only when
      // BTA reports COMPILATION_ERROR without emitting any error
      // log entry (shouldn't happen in practice, but we must not
      // surface an empty `messages` list — daemon core prints it
      // verbatim to the user's stderr). Self-heal must NOT fire on
      // this path: a wipe+retry would just reproduce the same
      // type error.
      CompilationResult.COMPILATION_ERROR -> {
        val captured = diagnostics.messages()
        Err(
          IcError.CompilationFailed(
            messages = captured.ifEmpty { listOf("kotlinc reported $compilationResult") }
          )
        )
      }
      // Compiler-infrastructure failures, not user-code failures. Routed as
      // `InternalError` so B-2b's `wipe workingDir + full recompile retry`
      // path (ADR 0019 §7) can fire: OOM often clears on retry with a fresh
      // heap state, and `COMPILER_INTERNAL_ERROR` is indistinguishable from
      // a thrown `KotlinBuildToolsException` in terms of the right recovery.
      CompilationResult.COMPILATION_OOM_ERROR,
      CompilationResult.COMPILER_INTERNAL_ERROR ->
        Err(IcError.InternalError(RuntimeException("kotlinc reported $compilationResult")))
    }
  }

  private fun moduleNameFor(request: IcRequest): String =
    // projectId is a stable caller-derived hash per ADR 0019 §3; it is
    // already URL/FS-safe enough to serve as a kotlinc module name.
    "kolt-${request.projectId}"

  // Err = LOCK file could not be created; caller must abort before any
  // non-LOCK write. Ok = either we hold it or another owner does
  // (reaper's existence probe is load-bearing in both cases).
  // #376: keyed by projectStateDir (= projectIdDir), shared across all
  // scopes of a project so main- and test-compile within the same
  // daemon process reuse one lock instead of contending against
  // themselves through different file channels.
  private fun ensureLock(projectStateDir: Path): Result<Unit, IcError.InternalError> {
    val lockPath = projectStateDir.resolve(LOCK_FILE)
    val cached = heldLocks[projectStateDir]
    if (cached != null && cached.lock.isValid && Files.isRegularFile(lockPath)) {
      return Ok(Unit)
    }
    if (cached != null) {
      // Stale cache entry: either the lock was released or
      // `SelfHealingIncrementalCompiler` wiped the LOCK file when
      // it cleaned `workingDir`. Close the dead channel and drop
      // the entry so the next block re-acquires cleanly.
      runCatching { cached.channel.close() }
      heldLocks.remove(projectStateDir)
    }
    val channel =
      try {
        FileChannel.open(
          lockPath,
          StandardOpenOption.CREATE,
          StandardOpenOption.READ,
          StandardOpenOption.WRITE,
        )
      } catch (vme: VirtualMachineError) {
        throw vme
      } catch (t: Throwable) {
        // Disk full, EACCES, FS error, or LOCK path collides with a
        // non-file entry (EISDIR → `FileSystemException`). Self-heal's
        // wipe+retry does not help — the same failure recurs — so
        // surface InternalError and let the caller abort.
        metrics.record(METRIC_REAPER_LOCK_FAILED)
        return Err(IcError.InternalError(t))
      }
    val lock: FileLock? =
      try {
        channel.tryLock()
      } catch (_: OverlappingFileLockException) {
        null
      }
    if (lock == null) {
      channel.close()
      metrics.record(METRIC_REAPER_LOCK_CONFLICT)
      return Ok(Unit)
    }
    heldLocks[projectStateDir] = HeldLock(channel, lock)
    return Ok(Unit)
  }

  private fun isEmptyDir(workingDir: Path): Boolean {
    if (!Files.exists(workingDir)) return true
    if (!Files.isDirectory(workingDir)) return false
    Files.newDirectoryStream(workingDir).use { stream ->
      return !stream.iterator().hasNext()
    }
  }

  private fun outputHasNoClasses(outputDir: Path): Boolean {
    if (!Files.exists(outputDir)) return true
    Files.walk(outputDir).use { stream ->
      return stream.noneMatch { it.fileName?.toString()?.endsWith(".class") == true }
    }
  }

  private fun sanitiseMetricName(raw: String): String {
    // BTA metric names include spaces, `:`, `->`, and other
    // separators that break the stderr sink's single-line JSON
    // wire. Replace anything that would need escaping with `_`
    // so the wire stays simple. Letters, digits, `_`, `.`, `-`
    // pass through untouched.
    val sb = StringBuilder(raw.length)
    for (ch in raw) {
      sb.append(if (ch.isLetterOrDigit() || ch == '_' || ch == '.' || ch == '-') ch else '_')
    }
    return sb.toString()
  }

  companion object {
    // File name under `workingDir` where BTA persists the shrunk
    // classpath snapshot. Promoted to a constant so a reader can
    // grep both for the directory layout and for any future reaper
    // that needs to recognise it.
    internal const val SHRUNK_CLASSPATH_SNAPSHOT: String = "shrunk-classpath-snapshot.bin"

    internal const val METRIC_SUCCESS: String = "ic.success"
    internal const val METRIC_WALL_MS: String = "ic.wall_ms"
    internal const val METRIC_FALLBACK_TO_FULL: String = "ic.fallback_to_full"
    // Stale IC state was cleared because the output dir held no compiled
    // classes — the IC-desync recovery path (see executeCompile).
    internal const val METRIC_OUTPUT_DESYNC_RECOVERED: String = "ic.output_desync_recovered"
    internal const val METRIC_LOG_ERROR: String = "ic.log.error"
    internal const val METRIC_LOG_WARN: String = "ic.log.warn"
    internal const val METRIC_LOG_INFO: String = "ic.log.info"
    internal const val METRIC_LOG_LIFECYCLE: String = "ic.log.lifecycle"

    internal const val METRIC_REAPER_BREADCRUMB_FAILED: String = "reaper.breadcrumb_failed"
    internal const val METRIC_REAPER_LOCK_FAILED: String = "reaper.lock_failed"
    internal const val METRIC_REAPER_LOCK_CONFLICT: String = "reaper.lock_conflict"

    // Layout constants are mirrored from `IcStateLayout` for call-
    // site terseness. The authoritative definition is there.
    private const val PROJECT_PATH_BREADCRUMB: String = IcStateLayout.BREADCRUMB_FILE
    private const val LOCK_FILE: String = IcStateLayout.LOCK_FILE
    private const val BTA_SUBDIR: String = IcStateLayout.BTA_SUBDIR

    // Loads kotlin-build-tools-impl from [btaImplJars] through a URLClassLoader
    // whose parent is SharedApiClassesClassLoader. This matches the isolation
    // policy used by Gradle's Kotlin plugin and by spike #104. Failure here is
    // load-bearing: if -impl classes cannot be found, BTA cannot initialise, so
    // we surface the classloader failure as an IcError.InternalError in the
    // Result returned to daemon core rather than throwing.
    fun create(
      btaImplJars: List<Path>,
      pluginJars: Map<String, List<Path>> = emptyMap(),
      kotlinLanguageVersion: String? = null,
      kotlinCompilerVersion: String? = null,
      jvmTarget: String? = null,
      metrics: IcMetricsSink = NoopIcMetricsSink,
      // ADR 0019 §Negative follow-up (#127): shared directory for cached
      // ClasspathEntrySnapshot files. When null, a temp directory is used
      // (test convenience — production always passes the real path).
      classpathSnapshotsDir: Path? = null,
      // Shared directory for the content-keyed cache of BTA's
      // shrunk-classpath snapshot. When null, a temp directory is used;
      // production passes `~/.kolt/daemon/ic/<v>/shrunk-snapshots/` so
      // the cache survives across daemon lifetimes.
      shrunkSnapshotsDir: Path? = null,
    ): Result<BtaIncrementalCompiler, IcError.InternalError> =
      try {
        require(btaImplJars.isNotEmpty()) {
          "btaImplJars is empty — daemon must receive kotlin-build-tools-impl classpath via --bta-impl-jars"
        }
        val urls = btaImplJars.map { it.toUri().toURL() }.toTypedArray()
        val implLoader = URLClassLoader(urls, SharedApiClassesClassLoader())
        val toolchain = KotlinToolchains.loadImplementation(implLoader)
        // Snapshot files are impl-format-specific and one cache root serves
        // daemons running different impls (ADR 0022 §7), so both caches
        // are partitioned by the loaded impl's compiler version.
        val implVersion = toolchain.getCompilerVersion()
        val snapshotsDir =
          (classpathSnapshotsDir ?: Files.createTempDirectory("kolt-cp-snapshots-")).resolve(
            implVersion
          )
        val effectiveShrunkCache =
          ShrunkClasspathSnapshotCache(
            cacheDir =
              (shrunkSnapshotsDir ?: Files.createTempDirectory("kolt-shrunk-snapshots-")).resolve(
                implVersion
              ),
            metrics = metrics,
          )
        Ok(
          BtaIncrementalCompiler(
            toolchain = toolchain,
            pluginJars = pluginJars,
            kotlinLanguageVersion = kotlinLanguageVersion,
            kotlinCompilerVersion = kotlinCompilerVersion,
            jvmTarget = jvmTarget,
            metrics = metrics,
            classpathSnapshotCache = ClasspathSnapshotCache(toolchain, snapshotsDir, metrics),
            shrunkSnapshotCache = effectiveShrunkCache,
          )
        )
      } catch (vme: VirtualMachineError) {
        // Same rationale as `compile` above: a VME during classloader
        // construction (e.g. OOM loading the impl jars) is a daemon-
        // JVM-broken signal, not a recoverable `InternalError`. Let
        // it propagate to the daemon `main` which exits to
        // `FallbackCompilerBackend`.
        throw vme
      } catch (t: Throwable) {
        Err(IcError.InternalError(t))
      }
  }
}
