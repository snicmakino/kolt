package kolt.infra

import com.github.michaelbull.result.get
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SelfExeTest {

  @Test
  fun readSelfExeReturnsAbsolutePathToExistingFile() {
    // Runs on every native target, so it doubles as the darwin actual's
    // sanity check (#502): the returned value must be a non-empty absolute
    // path pointing at a real file — the running test kexe itself. We do not
    // assert the exact suffix because the test binary name moves across
    // Kotlin versions.
    val path = assertNotNull(readSelfExe().get())
    assertTrue(isAbsolutePath(path), "expected absolute path, got: $path")
    assertTrue(fileExists(path), "expected file to exist at: $path")
  }
}
