package kolt.infra

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val NUL = '\u0000'

class WindowsEnvironmentBlockTest {

  @Test
  fun caseInsensitiveOverrideReplacesParentEntryInPlace() {
    val block = mergeWindowsEnvironmentBlock(listOf("PATH=/a", "HOME=/h"), mapOf("Path" to "/b"))
    assertEquals("PATH=/b${NUL}HOME=/h$NUL$NUL", block)
  }

  @Test
  fun newKeyIsAppendedAfterParentEntries() {
    val block = mergeWindowsEnvironmentBlock(listOf("PATH=/a", "HOME=/h"), mapOf("EXTRA" to "x"))
    assertEquals("PATH=/a${NUL}HOME=/h${NUL}EXTRA=x$NUL$NUL", block)
  }

  @Test
  fun outputIsDoubleNulTerminated() {
    val block = mergeWindowsEnvironmentBlock(listOf("A=1"), emptyMap())
    assertTrue(block.endsWith("$NUL$NUL"))
  }

  @Test
  fun parentOrderingPreservedForNonOverriddenEntries() {
    val block =
      mergeWindowsEnvironmentBlock(
        listOf("FIRST=1", "SECOND=2", "THIRD=3"),
        mapOf("Second" to "two"),
      )
    assertEquals("FIRST=1${NUL}SECOND=two${NUL}THIRD=3$NUL$NUL", block)
  }

  @Test
  fun emptyExtraReproducesParentEntriesVerbatim() {
    val block = mergeWindowsEnvironmentBlock(listOf("PATH=/a", "HOME=/h"), emptyMap())
    assertEquals("PATH=/a${NUL}HOME=/h$NUL$NUL", block)
  }
}
