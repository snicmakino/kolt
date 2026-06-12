package kolt.infra

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HostUnameTest {
  // On linuxX64 the sysname is "Linux" and machine is non-empty. Catches a
  // sysname/machine field swap in the utsname port.
  @Test
  fun reportsLinuxSysnameAndNonEmptyMachine() {
    val host = assertNotNull(hostUname())
    assertEquals("Linux", host.sysname)
    assertTrue(host.machine.isNotEmpty())
  }
}
