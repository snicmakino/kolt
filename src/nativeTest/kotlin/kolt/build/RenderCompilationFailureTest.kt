package kolt.build

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RenderCompilationFailureTest {

  @Test
  fun subprocessPathProducesEmptyBody() {
    val error = CompileError.CompilationFailed(exitCode = 1, stdout = "", stderr = "")
    assertTrue(renderCompilationFailure(error).isEmpty())
  }

  @Test
  fun rendersDaemonStderrVerbatim() {
    val error =
      CompileError.CompilationFailed(exitCode = 1, stdout = "", stderr = "kotlinc: broken")
    assertEquals("kotlinc: broken", renderCompilationFailure(error))
  }

  @Test
  fun trailingNewlineInStderrIsStripped() {
    val error =
      CompileError.CompilationFailed(exitCode = 1, stdout = "", stderr = "line 1\nline 2\n")
    assertEquals("line 1\nline 2", renderCompilationFailure(error))
  }
}
