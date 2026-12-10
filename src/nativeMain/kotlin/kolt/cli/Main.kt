package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.fold
import com.github.michaelbull.result.getOrElse
import kolt.build.Profile
import kolt.config.versionString
import kolt.infra.eprintln
import kolt.infra.output.ColorPolicy
import kolt.infra.output.eprintError
import kolt.infra.suggest.closestMatch
import kotlin.system.exitProcess

fun main(args: Array<String>) {
  if (args.isEmpty()) {
    printUsage()
    return
  }

  val parsed = parseKoltArgs(args.toList())
  // Resolve color policy once at startup from the kolt-level `--no-color`
  // flag plus the NO_COLOR env var and per-stream isatty state.
  ColorPolicy.install(ColorPolicy.fromEnv(noColorFlag = parsed.noColor))
  if (parsed.unknownFlags.isNotEmpty()) {
    val unknown = parsed.unknownFlags.first()
    val hint = closestMatch(unknown, KNOWN_KOLT_FLAGS)?.let { "Did you mean `$it`?" }
    eprintError("unknown flag '$unknown'", hint = hint)
    exitProcess(EXIT_USAGE_ERROR)
  }
  val useDaemon = parsed.useDaemon
  val watch = parsed.watch
  val profile = parsed.profile
  val cliSysProps = parsed.cliSysProps
  val filteredArgs = parsed.filteredArgs
  if (filteredArgs.isEmpty()) {
    printUsage()
    return
  }
  validateSubcommandArgs(filteredArgs)?.let { error ->
    val hint =
      closestMatch(error.token, subcommandSpec(filteredArgs)?.knownFlags.orEmpty())?.let {
        "Did you mean `$it`?"
      }
    val kind = if (error.token.startsWith("-")) "flag" else "argument"
    eprintError("unknown $kind '${error.token}'", hint = hint)
    eprintln(error.usage)
    exitProcess(EXIT_USAGE_ERROR)
  }
  subcommandUsage(filteredArgs)?.let {
    println(it)
    return
  }

  when (filteredArgs[0]) {
    "init" -> doInit(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "new" -> doNew(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "build" -> {
      val extracted =
        extractTargetFlagFromSubcommand(filteredArgs).getOrElse { exitOnTargetFlagError(it) }
      val targetOverride = extracted.targetOverride
      if (watch)
        watchCommandLoop("build", useDaemon, profile = profile, targetOverride = targetOverride)
      else {
        val build =
          doBuild(useDaemon = useDaemon, profile = profile, targetOverride = targetOverride)
        build.getOrElse { exitProcess(it) }
      }
    }
    "check" ->
      if (watch) exitProcess(rejectCheckWatch())
      else doCheck(useDaemon = useDaemon, profile = profile).getOrElse { exitProcess(it) }
    "run" -> {
      val appArgs =
        filteredArgs.let { all ->
          val sep = all.indexOf("--")
          if (sep >= 0) all.subList(sep + 1, all.size) else emptyList()
        }
      if (watch) {
        watchRunLoop(useDaemon, appArgs, profile = profile, cliSysProps = cliSysProps)
      } else {
        // ADR 0023 §1 kind gate: reject libraries before the
        // build pipeline runs (R4.2). doRun has the same guard
        // for defense-in-depth when called through other paths.
        val parsed = loadProjectConfig().getOrElse { exitProcess(it) }
        rejectIfLibrary(parsed).getOrElse { exitProcess(it) }
        val buildResult =
          doBuild(useDaemon = useDaemon, profile = profile).getOrElse { exitProcess(it) }
        // The build lock is released between doBuild and doRun. Safe today
        // because classpath is in-memory; if doRun ever re-reads
        // build/<name>-runtime.classpath, fold the doRun acquire into
        // doBuild or hold the lock across both calls.
        doRun(
            buildResult.config,
            buildResult.classpath,
            appArgs,
            buildResult.javaPath,
            profile = profile,
            bundleClasspaths = buildResult.bundleClasspaths,
            cliSysProps = cliSysProps,
          )
          .getOrElse { exitProcess(it) }
      }
    }
    "test" -> {
      val extracted =
        extractTargetFlagFromSubcommand(filteredArgs).getOrElse { exitOnTargetFlagError(it) }
      val targetOverride = extracted.targetOverride
      val testArgs = extracted.testArgs ?: emptyList()
      if (watch)
        watchCommandLoop(
          "test",
          useDaemon,
          testArgs,
          profile = profile,
          cliSysProps = cliSysProps,
          targetOverride = targetOverride,
        )
      else
        doTest(
            testArgs,
            useDaemon = useDaemon,
            profile = profile,
            cliSysProps = cliSysProps,
            targetOverride = targetOverride,
          )
          .getOrElse { exitProcess(it) }
    }
    "fmt" -> doFmt(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "clean" -> doClean().getOrElse { exitProcess(it) }
    "add" -> doAdd(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "remove" -> doRemove(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "fetch" -> doFetch().getOrElse { exitProcess(it) }
    "publish" -> doPublish(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "update" -> doUpdate().getOrElse { exitProcess(it) }
    "tree" -> doTree().getOrElse { exitProcess(it) }
    "outdated" -> doOutdated(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "tool" -> {
      // The Ok value carries the tool's own exit code (verbatim propagation, R2.2);
      // the Err value carries kolt's own ToolError-mapped exit code (R5.4). Both flow
      // through exitProcess so the parent shell observes the right code.
      val exit = doTool(filteredArgs.drop(1)).fold(success = { it }, failure = { it })
      exitProcess(exit)
    }
    "self" -> doSelf(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "toolchain" -> doToolchain(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "daemon" -> doDaemon(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "cache" -> doCache(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "info" -> doInfo(filteredArgs.drop(1)).getOrElse { exitProcess(it) }
    "--version",
    "version" -> println(versionString())
    else -> {
      val unknown = filteredArgs[0]
      val hint = closestMatch(unknown, KNOWN_SUBCOMMANDS_SORTED)?.let { "Did you mean `$it`?" }
      eprintError("unknown command '$unknown'", hint = hint)
      printUsage()
      exitProcess(unknownCommandExitCode(unknown))
    }
  }
}

// Sorted alphabetically for deterministic Did-you-mean ordering.
// Source of truth is the dispatcher `when` above; keep this list in sync
// when subcommands are added or removed.
internal val KNOWN_SUBCOMMANDS_SORTED: List<String> =
  listOf(
      "add",
      "build",
      "cache",
      "check",
      "clean",
      "daemon",
      "fetch",
      "fmt",
      "info",
      "init",
      "new",
      "outdated",
      "publish",
      "remove",
      "run",
      "self",
      "test",
      "tool",
      "toolchain",
      "tree",
      "update",
      "version",
    )
    .sorted()

internal const val NO_DAEMON_FLAG = "--no-daemon"
internal const val WATCH_FLAG = "--watch"
internal const val RELEASE_FLAG = "--release"
internal const val NO_COLOR_FLAG = "--no-color"
internal const val SYS_PROP_PREFIX = "-D"

// Sorted alphabetically for deterministic Did-you-mean. Adding a new
// kolt-level flag requires updating both this list and parseKoltArgs.
internal val KNOWN_KOLT_FLAGS: List<String> =
  listOf(NO_COLOR_FLAG, NO_DAEMON_FLAG, RELEASE_FLAG, WATCH_FLAG).sorted()

// `--version` is `--`-prefixed but semantically a subcommand alias (the
// dispatcher routes it through the version branch). Treating it as a
// kolt-level flag would either require special-casing in `unknownFlags`
// detection or break `kolt --version`; carving it out here keeps both
// the boundary computation and the catalog clean.
private val KOLT_SUBCOMMAND_ALIASES: Set<String> = setOf("--version")

internal data class KoltArgs(
  val useDaemon: Boolean,
  val watch: Boolean,
  val profile: Profile,
  val noColor: Boolean,
  val cliSysProps: List<Pair<String, String>>,
  val filteredArgs: List<String>,
  val unknownFlags: List<String>,
)

// Splits the kolt-level flags from the subcommand and from any `--`
// passthrough segment. The kolt-level flags (--no-daemon, --watch,
// --release, --no-color, -D<k>=<v>) are extracted into typed fields and
// stripped from `filteredArgs`; the passthrough block (after `--`) is
// appended verbatim so `kolt run -- --foo` still passes `-- --foo` to the
// subcommand parser.
internal fun parseKoltArgs(argList: List<String>): KoltArgs {
  val passthroughStart = argList.indexOf("--")
  val koltLevel = if (passthroughStart >= 0) argList.subList(0, passthroughStart) else argList
  val passthrough =
    if (passthroughStart >= 0) argList.subList(passthroughStart, argList.size) else emptyList()
  val useDaemon = !koltLevel.contains(NO_DAEMON_FLAG)
  val watch = koltLevel.contains(WATCH_FLAG)
  val profile = if (koltLevel.contains(RELEASE_FLAG)) Profile.Release else Profile.Debug
  val noColor = koltLevel.contains(NO_COLOR_FLAG)
  val cliSysProps = koltLevel.mapNotNull(::parseDFlag)
  // The kolt-level flag block ends at the first non-`--` non-`-D` token,
  // which is the subcommand name (e.g. `build`, `test`); a `--version`
  // alias also closes the block. Tokens after this boundary belong to
  // the subcommand and must not be misclassified as unknown kolt-level
  // flags. Within the kolt-level block, any `--xxx` not in the known set
  // is an unknown flag.
  val subcommandIndex =
    koltLevel.indexOfFirst { token ->
      (!token.startsWith("--") && parseDFlag(token) == null) || token in KOLT_SUBCOMMAND_ALIASES
    }
  val koltLevelOnly = if (subcommandIndex >= 0) koltLevel.subList(0, subcommandIndex) else koltLevel
  val unknownFlags = koltLevelOnly.filter { it.startsWith("--") && it !in KNOWN_KOLT_FLAGS }
  val filteredArgs =
    koltLevel.filter {
      it != NO_DAEMON_FLAG &&
        it != WATCH_FLAG &&
        it != RELEASE_FLAG &&
        it != NO_COLOR_FLAG &&
        parseDFlag(it) == null
    } + passthrough
  return KoltArgs(useDaemon, watch, profile, noColor, cliSysProps, filteredArgs, unknownFlags)
}

// Returns null when `arg` is not a valid `-D<key>=<value>` form. Bare `-D`,
// `-D=value` (empty key), and non-`-D` args fall back to filteredArgs so the
// dispatcher can surface a normal "unknown command" / passthrough error.
// Recognised forms: `-Dkey=value` -> ("key","value"); `-Dkey` -> ("key","");
// `-Dkey=` -> ("key","").
internal fun parseDFlag(arg: String): Pair<String, String>? {
  if (!arg.startsWith(SYS_PROP_PREFIX)) return null
  val rest = arg.substring(SYS_PROP_PREFIX.length)
  if (rest.isEmpty()) return null
  val eq = rest.indexOf('=')
  if (eq < 0) return rest to ""
  val key = rest.substring(0, eq)
  if (key.isEmpty()) return null
  return key to rest.substring(eq + 1)
}

internal fun usageLines(): List<String> =
  listOf(
    "usage: kolt <command>",
    "",
    "commands:",
    "  init       Create a new project in the current directory",
    "  new        Create a new project in <name>/ (same flags as init)",
    "             init/new flags: --lib|--app, --target <target>, --group <group>",
    "  build      Compile the project",
    "  check      Check compilation without producing artifacts",
    "  run        Build and run the project",
    "  test       Build and run tests",
    "  fmt        Format source files with ktfmt",
    "  clean      Remove build artifacts",
    "  add        Add a dependency to kolt.toml",
    "  remove     Remove a dependency from kolt.toml",
    "  fetch      Resolve dependencies and download JARs",
    "  publish    Build and publish the library to a Maven repository",
    "  update     Re-resolve dependencies and update kolt.lock",
    "  tree       Show dependency tree",
    "  outdated   Show dependencies with newer versions on Maven Central",
    "  tool       Run a [tools] alias (kolt tool run <alias> [-- args...])",
    "  self       Self-update kolt (kolt self update [--check])",
    "  toolchain  Manage toolchains (install, list, remove)",
    "  daemon     Manage compiler daemons (stop)",
    "  cache      Manage the global dependency and native library caches (clean)",
    "  info       Display environment and project information",
    "  version    Show version information",
    "",
    "flags:",
    "  --watch         Watch source files and re-run on change",
    "  --no-daemon     Skip the warm compiler daemon for this invocation",
    "  --release       Build under the release profile (Native: -opt; JVM: no-op)",
    "  --target <name> Override the effective target for `kolt build` / `kolt test`. " +
      "Accepted: jvm, linuxArm64, linuxX64, macosArm64, mingwX64. " +
      "`kolt test` defaults to the host target when [build] target is not host-executable.",
    "  -D<key>=<value> JVM system property for kolt test/run; third overlay layer (kolt.toml <- kolt.local.toml <- -D) over [test|run.sys_props]",
    "  kolt.local.toml Optional per-project overlay file; allowed sections: [test.sys_props], [run.sys_props], [repositories.<name>]",
  )

private fun printUsage() {
  for (line in usageLines()) eprintln(line)
}

internal fun subcommandUsage(args: List<String>): String? {
  val usage = subcommandSpec(args)?.usage ?: return null
  val flags = args.drop(1).takeWhile { it != "--" }
  if (flags.none { it == "--help" || it == "-h" }) return null
  return usage
}

internal data class SubcommandArgError(val token: String, val usage: String)

internal fun validateSubcommandArgs(args: List<String>): SubcommandArgError? {
  val spec = subcommandSpec(args) ?: return null
  val beforeSeparator = args.drop(spec.argStart).takeWhile { it != "--" }
  val remaining =
    if (spec.acceptsTarget) {
      parseTargetFlag(beforeSeparator)
        .getOrElse {
          // Target errors exit during dispatch (64), or help exits first; neither reaches an
          // action.
          return null
        }
        .remainingArgs
    } else {
      beforeSeparator
    }
  val unknown = remaining.firstOrNull { it !in spec.knownFlags } ?: return null
  return SubcommandArgError(unknown, spec.usage)
}

private data class SubcommandSpec(
  val usage: String,
  val knownFlags: List<String> = emptyList(),
  val acceptsTarget: Boolean = false,
  val argStart: Int = 1,
)

private fun subcommandSpec(args: List<String>): SubcommandSpec? {
  val help = listOf("--help", "-h")
  return when (args.firstOrNull()) {
    "build" ->
      SubcommandSpec("usage: kolt build [--target <name>]", help + "--target", acceptsTarget = true)
    "check" -> SubcommandSpec("usage: kolt check", help)
    "clean" -> SubcommandSpec("usage: kolt clean", help)
    "fetch" -> SubcommandSpec("usage: kolt fetch", help)
    "fmt" -> SubcommandSpec("usage: kolt fmt [--check]", help + "--check")
    "publish" -> SubcommandSpec("usage: kolt publish", help)
    "run" -> SubcommandSpec("usage: kolt run [-- args...]", help)
    "test" ->
      SubcommandSpec(
        "usage: kolt test [--target <name>] [-- args...]",
        help + "--target",
        acceptsTarget = true,
      )
    "tree" -> SubcommandSpec("usage: kolt tree", help)
    "update" -> SubcommandSpec("usage: kolt update", help)
    "version",
    "--version" -> SubcommandSpec("usage: kolt version", help)
    "toolchain" ->
      when (args.getOrNull(1)) {
        "install" -> SubcommandSpec("usage: kolt toolchain install", help, argStart = 2)
        "list" -> SubcommandSpec("usage: kolt toolchain list", help, argStart = 2)
        else -> null
      }
    "daemon" ->
      when (args.getOrNull(1)) {
        "stop" -> SubcommandSpec("usage: kolt daemon stop [--all]", help + "--all", argStart = 2)
        "reap" -> SubcommandSpec("usage: kolt daemon reap", help, argStart = 2)
        else -> null
      }
    else -> null
  }
}

// `testArgs == null` means the caller's argv did not contain a `--`
// passthrough separator (e.g. `kolt build` or `kolt test --target X`).
// `emptyList` means `--` was present but had no tokens after it.
internal data class SubcommandTargetExtraction(
  val targetOverride: String?,
  val testArgs: List<String>?,
)

// Slices a kolt subcommand argv into the pre-`--` block (where `--target`
// lives) and the post-`--` passthrough block (kolt test's testArgs). The
// first token of `args` is the subcommand name and is dropped before being
// fed to parseTargetFlag.
internal fun extractTargetFlagFromSubcommand(
  args: List<String>
): Result<SubcommandTargetExtraction, TargetFlagError> {
  val passthroughStart = args.indexOf("--")
  val preDoubleDash = if (passthroughStart >= 0) args.subList(1, passthroughStart) else args.drop(1)
  val testArgs: List<String>? =
    if (passthroughStart >= 0) args.subList(passthroughStart + 1, args.size) else null
  val parsed =
    parseTargetFlag(preDoubleDash).getOrElse {
      return Err(it)
    }
  return Ok(SubcommandTargetExtraction(targetOverride = parsed.targetOverride, testArgs = testArgs))
}

internal data class RenderedTargetFlagError(val headline: String, val hint: String?)

// Maps each TargetFlagError variant to the stderr line(s) the user sees
// when `kolt build` / `kolt test` rejects a bad `--target`. The Duplicate
// wording is held in lockstep with `kolt new --target` so the user sees
// the same surface across subcommands.
internal fun renderTargetFlagError(error: TargetFlagError): RenderedTargetFlagError =
  when (error) {
    is TargetFlagError.UnknownTarget ->
      RenderedTargetFlagError(
        headline = "unknown target '${error.value}'",
        hint = "accepted: ${error.accepted.joinToString(", ")}",
      )
    is TargetFlagError.RemovedTarget ->
      RenderedTargetFlagError(headline = "invalid target '${error.value}'", hint = error.reason)
    TargetFlagError.MissingValue ->
      RenderedTargetFlagError(headline = "--target requires a value", hint = null)
    is TargetFlagError.Duplicate ->
      RenderedTargetFlagError(
        headline = "--target already set to '${error.first}'; cannot also set '${error.second}'",
        hint = null,
      )
  }

// `Nothing` return marks this branch as unreachable from the caller's
// perspective — exitProcess(64) terminates before getOrElse returns.
private fun exitOnTargetFlagError(error: TargetFlagError): Nothing {
  val rendered = renderTargetFlagError(error)
  eprintError(rendered.headline, hint = rendered.hint)
  exitProcess(EXIT_USAGE_ERROR)
}
