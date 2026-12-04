package kolt.build

import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltConfig
import kolt.infra.ProcessError
import kolt.infra.output.eprintWarning
import kolt.infra.writeFileAsString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Separate from buildStateFile so a test-cache invalidation does not
// wipe the build-cache entry and vice versa (#59). Native state is
// partitioned per (profile, target); JVM stays at the legacy flat path.
internal fun testBuildStateFile(config: KoltConfig, profile: Profile = Profile.Debug): String =
  if (config.build.target == "jvm") {
    "$BUILD_DIR/.kolt-test-state.json"
  } else {
    "${nativeTargetDir(config, profile)}/.kolt-test-state.json"
  }

// `testArtifactMtime` is target-neutral by design: Native stores the test
// kexe file's mtime, JVM stores `newestMtimeAll(TEST_CLASSES_DIR)`. The
// cross-check below treats them identically — any input newer than the
// artifact means the artifact is stale.
//
// `lockfileMtime` mirrors BuildState's lockfile signal so a `kolt deps`
// update invalidates the test cache too. Without this, dependency
// changes that do not touch source files leave a stale test artifact
// silently re-used.
@Serializable
data class TestBuildState(
  @SerialName("config_mtime") val configMtime: Long,
  @SerialName("sources_newest_mtime") val sourcesNewestMtime: Long,
  @SerialName("test_sources_newest_mtime") val testSourcesNewestMtime: Long,
  @SerialName("test_artifact_mtime") val testArtifactMtime: Long?,
  @SerialName("def_newest_mtime") val defNewestMtime: Long? = null,
  @SerialName("lockfile_mtime") val lockfileMtime: Long? = null,
)

fun isTestBuildUpToDate(current: TestBuildState, cached: TestBuildState?): Boolean {
  if (cached == null) return false
  val stateMatches =
    current.configMtime == cached.configMtime &&
      current.sourcesNewestMtime == cached.sourcesNewestMtime &&
      current.testSourcesNewestMtime == cached.testSourcesNewestMtime &&
      current.testArtifactMtime == cached.testArtifactMtime &&
      current.defNewestMtime == cached.defNewestMtime &&
      current.lockfileMtime == cached.lockfileMtime
  if (!stateMatches) return false
  // Mirror of BuildCache cross-check (#50): no input mtime may exceed
  // the test artifact mtime, even when cached state matches.
  val artifact = current.testArtifactMtime ?: return false
  if (current.sourcesNewestMtime > artifact) return false
  if (current.testSourcesNewestMtime > artifact) return false
  if ((current.defNewestMtime ?: 0L) > artifact) return false
  if ((current.lockfileMtime ?: 0L) > artifact) return false
  return true
}

// The state is written only once the run has ended on its own. Written
// earlier, a run killed or interrupted mid-way leaves it behind and the next
// `kolt test` reports the tests up to date without running them. The write
// happens after the project lock is released; a stale write only costs the
// next run a rebuild, because the check compares the test artifact's mtime.
internal fun <T> runTestsThenRecordState(
  stateFile: String,
  state: TestBuildState,
  runTests: () -> Result<T, ProcessError>,
): Result<T, ProcessError> {
  val result = runTests()
  if (ranToCompletion(result)) {
    writeFileAsString(stateFile, serializeTestBuildState(state)).getOrElse {
      eprintWarning("could not write test state file")
    }
  }
  return result
}

// A JVM test runner stopped by SIGINT / SIGTERM exits 128+n through its shutdown
// path instead of dying by the signal, and `kolt test --watch` survives Ctrl-C,
// so a code from 128 up is read as an interrupted run.
private fun ranToCompletion(result: Result<*, ProcessError>): Boolean =
  when (val error = result.getError()) {
    null -> true
    is ProcessError.NonZeroExit -> error.exitCode < 128
    else -> false
  }

private val json = Json { prettyPrint = true }

fun serializeTestBuildState(state: TestBuildState): String = json.encodeToString(state)

fun parseTestBuildState(input: String): TestBuildState? =
  try {
    json.decodeFromString<TestBuildState>(input)
  } catch (_: Exception) {
    null
  }
