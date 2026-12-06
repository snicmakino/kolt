package kolt.build

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.getOrElse
import kolt.infra.ProcessError
import kolt.infra.fileExists
import kolt.infra.readFileAsString
import kolt.infra.removeDirectoryRecursive
import kolt.infra.testfixture.createTestTempDir
import kolt.testConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TestBuildCacheTest {

  private var tempDir: String? = null

  @AfterTest
  fun cleanup() {
    tempDir?.let { removeDirectoryRecursive(it) }
  }

  private fun stateFileInTempDir(): String {
    val dir = createTestTempDir("kolt-test-state-")
    tempDir = dir
    return "$dir/.kolt-test-state.json"
  }

  private val recordedState =
    TestBuildState(
      configMtime = 1000L,
      sourcesNewestMtime = 2000L,
      testSourcesNewestMtime = 2500L,
      testArtifactMtime = 3000L,
    )

  @Test
  fun stateFileIsAbsentWhileTestsRun() {
    val stateFile = stateFileInTempDir()
    var existedDuringRun: Boolean? = null
    runTestsThenRecordState(stateFile, recordedState) {
      existedDuringRun = fileExists(stateFile)
      Ok(Unit)
    }
    assertEquals(false, existedDuringRun)
  }

  @Test
  fun passingRunRecordsStateThatMakesTheNextRunUpToDate() {
    val stateFile = stateFileInTempDir()
    runTestsThenRecordState(stateFile, recordedState) { Ok(Unit) }
    val cached = readFileAsString(stateFile).getOrElse { null }?.let { parseTestBuildState(it) }
    assertTrue(isTestBuildUpToDate(current = recordedState, cached = cached))
  }

  @Test
  fun runThatDidNotPassRecordsNoStateSoTheNextRunRunsTheTests() {
    val notPassing =
      listOf(
        ProcessError.NonZeroExit(1),
        ProcessError.NonZeroExit(130),
        ProcessError.SignalKilled,
        ProcessError.ForkFailed,
      )
    for (error in notPassing) {
      val stateFile = stateFileInTempDir()
      runTestsThenRecordState(stateFile, recordedState) { Err(error) }
      val cached = readFileAsString(stateFile).getOrElse { null }?.let { parseTestBuildState(it) }
      assertFalse(isTestBuildUpToDate(current = recordedState, cached = cached), "after $error")
      cleanup()
    }
  }

  @Test
  fun upToDateWhenAllMtimesMatch() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
      )
    assertTrue(isTestBuildUpToDate(current = state, cached = state))
  }

  @Test
  fun notUpToDateWhenCachedIsNull() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
      )
    assertFalse(isTestBuildUpToDate(current = state, cached = null))
  }

  @Test
  fun notUpToDateWhenConfigMtimeChanged() {
    val cached =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
      )
    val current = cached.copy(configMtime = 1500L)
    assertFalse(isTestBuildUpToDate(current = current, cached = cached))
  }

  @Test
  fun notUpToDateWhenSourceMtimeChanged() {
    val cached =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
      )
    val current = cached.copy(sourcesNewestMtime = 2800L)
    assertFalse(isTestBuildUpToDate(current = current, cached = cached))
  }

  @Test
  fun notUpToDateWhenTestSourceMtimeChanged() {
    val cached =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
      )
    val current = cached.copy(testSourcesNewestMtime = 2900L)
    assertFalse(isTestBuildUpToDate(current = current, cached = cached))
  }

  @Test
  fun notUpToDateWhenTestArtifactMtimeChanged() {
    val cached =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
      )
    val current = cached.copy(testArtifactMtime = 3500L)
    assertFalse(isTestBuildUpToDate(current = current, cached = cached))
  }

  @Test
  fun notUpToDateWhenTestArtifactMissing() {
    val cached =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
      )
    val current = cached.copy(testArtifactMtime = null)
    assertFalse(isTestBuildUpToDate(current = current, cached = cached))
  }

  @Test
  fun notUpToDateWhenDefMtimeChanged() {
    val cached =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
        defNewestMtime = 2700L,
      )
    val current = cached.copy(defNewestMtime = 2800L)
    assertFalse(isTestBuildUpToDate(current = current, cached = cached))
  }

  @Test
  fun notUpToDateWhenLockfileMtimeChanged() {
    val cached =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
        lockfileMtime = 2600L,
      )
    val current = cached.copy(lockfileMtime = 2800L)
    assertFalse(isTestBuildUpToDate(current = current, cached = cached))
  }

  @Test
  fun notUpToDateWhenRunnerArgsChanged() {
    val filtered = recordedState.copy(runnerArgs = listOf("--ktest_filter=PassTest.*"))
    assertFalse(isTestBuildUpToDate(current = recordedState, cached = filtered))
    assertFalse(isTestBuildUpToDate(current = filtered, cached = recordedState))
  }

  // Cross-check: any input newer than the test artifact means the artifact is stale.
  @Test
  fun notUpToDateWhenSourcesNewerThanTestArtifact() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 5000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
      )
    assertFalse(isTestBuildUpToDate(current = state, cached = state))
  }

  @Test
  fun notUpToDateWhenTestSourcesNewerThanTestArtifact() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 5000L,
        testArtifactMtime = 3000L,
      )
    assertFalse(isTestBuildUpToDate(current = state, cached = state))
  }

  @Test
  fun notUpToDateWhenDefNewerThanTestArtifact() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
        defNewestMtime = 4000L,
      )
    assertFalse(isTestBuildUpToDate(current = state, cached = state))
  }

  @Test
  fun notUpToDateWhenLockfileNewerThanTestArtifact() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
        lockfileMtime = 4000L,
      )
    assertFalse(isTestBuildUpToDate(current = state, cached = state))
  }

  @Test
  fun notUpToDateWhenTestArtifactMtimeNullEvenIfStateMatches() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = null,
      )
    assertFalse(isTestBuildUpToDate(current = state, cached = state))
  }

  @Test
  fun upToDateWhenInputsNotNewerThanTestArtifact() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
        defNewestMtime = 2700L,
      )
    assertTrue(isTestBuildUpToDate(current = state, cached = state))
  }

  @Test
  fun serializeAndDeserializeRoundTrip() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
        defNewestMtime = 2700L,
      )
    val json = serializeTestBuildState(state)
    val parsed = parseTestBuildState(json)
    assertEquals(state, parsed)
  }

  @Test
  fun serializeWithNullDefMtime() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
        defNewestMtime = null,
      )
    val json = serializeTestBuildState(state)
    val parsed = parseTestBuildState(json)
    assertEquals(state, parsed)
    assertNotNull(parsed)
    assertNull(parsed.defNewestMtime)
  }

  @Test
  fun serializationUsesSnakeCaseKeys() {
    val state =
      TestBuildState(
        configMtime = 1000L,
        sourcesNewestMtime = 2000L,
        testSourcesNewestMtime = 2500L,
        testArtifactMtime = 3000L,
        defNewestMtime = 2700L,
        lockfileMtime = 2600L,
      )
    val json = serializeTestBuildState(state)
    assertTrue(
      json.contains("test_sources_newest_mtime"),
      "Expected 'test_sources_newest_mtime' in: $json",
    )
    assertTrue(json.contains("test_artifact_mtime"), "Expected 'test_artifact_mtime' in: $json")
    assertTrue(json.contains("def_newest_mtime"), "Expected 'def_newest_mtime' in: $json")
    assertTrue(json.contains("lockfile_mtime"), "Expected 'lockfile_mtime' in: $json")
  }

  @Test
  fun stateRecordedWithoutRunnerArgsIsNotReused() {
    val withoutRunnerArgs =
      """
      {
        "config_mtime": 1000,
        "sources_newest_mtime": 2000,
        "test_sources_newest_mtime": 2500,
        "test_artifact_mtime": 3000
      }
      """
    val cached = parseTestBuildState(withoutRunnerArgs)
    assertFalse(isTestBuildUpToDate(current = recordedState, cached = cached))
  }

  @Test
  fun parseInvalidJsonReturnsNull() {
    assertNull(parseTestBuildState("not json"))
  }

  @Test
  fun parseEmptyStringReturnsNull() {
    assertNull(parseTestBuildState(""))
  }

  @Test
  fun jvmTestStateFilePathLivesDirectlyUnderBuildDir() {
    val config = testConfig(target = "jvm")
    assertEquals(
      "$BUILD_DIR/.kolt-test-state.json",
      testBuildStateFile(config),
      "jvm test state file must stay at the legacy path",
    )
  }

  @Test
  fun jvmTestStateFilePathDiffersFromBuildStateFile() {
    // Separate from build state so test-cache invalidation does not
    // wipe the build-cache entry and vice versa (#59).
    val config = testConfig(target = "jvm")
    assertFalse(
      testBuildStateFile(config) == buildStateFile(config),
      "test state file must not collide with build state file",
    )
  }

  @Test
  fun nativeTestStateFilePathIsPartitionedByProfileAndTarget() {
    val config = testConfig(target = "linuxX64")
    assertEquals(
      "$BUILD_DIR/${Profile.Debug.dirName}/linuxX64/.kolt-test-state.json",
      testBuildStateFile(config, Profile.Debug),
    )
    assertEquals(
      "$BUILD_DIR/${Profile.Release.dirName}/linuxX64/.kolt-test-state.json",
      testBuildStateFile(config, Profile.Release),
    )
    assertFalse(
      testBuildStateFile(config) == buildStateFile(config),
      "native test state file must not collide with native build state file",
    )
  }
}
