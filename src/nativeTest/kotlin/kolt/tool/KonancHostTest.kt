package kolt.tool

import com.github.michaelbull.result.getError
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KonancHostTest {

  @Test
  fun intelMacHostIsRejectedNamingKotlin250() {
    val error = assertNotNull(checkKonancHost(os = "macos", arch = "x86_64").getError())
    assertTrue("Kotlin 2.5.0" in error.message, "missing removal reason in: ${error.message}")
  }

  @Test
  fun appleSiliconHostIsAccepted() {
    assertTrue(checkKonancHost(os = "macos", arch = "aarch64").isOk)
  }
}
