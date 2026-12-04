package kolt.build.daemon

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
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
import kotlin.test.assertIs
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.chmod

@OptIn(ExperimentalForeignApi::class)
class DaemonIcInvalidatingBackendPosixTest {
  private val homeDir = "build_test_ic_invalidating_posix_home_${platform.posix.getpid()}"
  private val projectPath = "/work/some-project"
  private val versionDir = "${KoltPaths(homeDir).daemonIcDir}/2.5.0"

  @AfterTest
  fun cleanup() {
    chmod(KoltPaths(homeDir).daemonIcDir, 0b111101101u)
    chmod(versionDir, 0b111101101u)
    if (fileExists(homeDir)) removeDirectoryRecursive(homeDir)
  }

  @Test
  fun anUnlistableIcRootStopsTheSubprocessCompile() {
    ensureDirectoryRecursive("$versionDir/${daemonIcProjectIdOf(projectPath)}/main")
    chmod(KoltPaths(homeDir).daemonIcDir, 0b011000000u)
    var innerCalls = 0
    val inner =
      object : CompilerBackend {
        override fun compile(request: CompileRequest): Result<CompileOutcome, CompileError> {
          innerCalls++
          return Ok(CompileOutcome(stdout = "", stderr = ""))
        }
      }

    val result =
      DaemonIcInvalidatingBackend(inner, KoltPaths(homeDir), projectPath).compile(request())

    assertIs<CompileError.BackendUnavailable.Other>(result.getError())
    assertEquals(0, innerCalls)
  }

  private fun request(): CompileRequest =
    CompileRequest(
      workingDir = projectPath,
      classpath = emptyList(),
      sources = emptyList(),
      outputPath = "$projectPath/build/classes",
      moduleName = "m",
    )

  @Test
  fun aFailedRemovalStopsTheSubprocessCompile() {
    val icDir = "$versionDir/${daemonIcProjectIdOf(projectPath)}"
    ensureDirectoryRecursive("$icDir/main")
    writeFileAsString("$icDir/main/marker", "x")
    chmod(versionDir, 0b101101101u)
    var innerCalls = 0
    val inner =
      object : CompilerBackend {
        override fun compile(request: CompileRequest): Result<CompileOutcome, CompileError> {
          innerCalls++
          return Ok(CompileOutcome(stdout = "", stderr = ""))
        }
      }

    val result =
      DaemonIcInvalidatingBackend(inner, KoltPaths(homeDir), projectPath)
        .compile(
          CompileRequest(
            workingDir = projectPath,
            classpath = emptyList(),
            sources = emptyList(),
            outputPath = "$projectPath/build/classes",
            moduleName = "m",
          )
        )

    assertIs<CompileError.BackendUnavailable.Other>(result.getError())
    assertEquals(0, innerCalls)
  }
}
