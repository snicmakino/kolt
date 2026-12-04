package kolt.build.daemon

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kolt.build.CompileError
import kolt.build.CompileOutcome
import kolt.build.CompileRequest
import kolt.build.CompilerBackend
import kolt.config.KoltPaths
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.fileExists
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DaemonIcInvalidatingBackendTest {
  private val homeDir = "build_test_ic_invalidating_home"
  private val projectPath = "/work/some-project"

  @AfterTest
  fun cleanup() {
    if (fileExists(homeDir)) removeDirectoryRecursive(homeDir)
  }

  // The subprocess path rewrites the output dir behind BTA's back; a later daemon compile with
  // the configuration BTA last saw would otherwise keep the subprocess-written classes.
  @Test
  fun dropsTheProjectsDaemonIcStateBeforeTheInnerCompileRuns() {
    val paths = KoltPaths(homeDir)
    val icDir = "${paths.daemonIcDir}/2.5.0/${daemonIcProjectIdOf(projectPath)}"
    ensureDirectoryRecursive(icDir)
    writeFileAsString("$icDir/marker", "x")
    val seenByInner = mutableListOf<Boolean>()
    val inner =
      object : CompilerBackend {
        override fun compile(request: CompileRequest): Result<CompileOutcome, CompileError> {
          seenByInner += fileExists(icDir)
          return Ok(CompileOutcome(stdout = "", stderr = ""))
        }
      }

    DaemonIcInvalidatingBackend(inner, paths, projectPath)
      .compile(
        CompileRequest(
          workingDir = projectPath,
          classpath = emptyList(),
          sources = emptyList(),
          outputPath = "$projectPath/build/classes",
          moduleName = "m",
        )
      )

    assertEquals(listOf(false), seenByInner)
    assertFalse(fileExists(icDir))
  }
}
