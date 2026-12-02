package kolt.infra

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HostUnameTest {
  @Test
  fun reportsHostSysnameAndNonEmptyMachine() {
    val host = assertNotNull(hostUname())
    assertTrue(host.sysname in setOf("Linux", "Darwin", "Windows"))
    if (isWindowsHost) assertEquals("Windows", host.sysname)
    assertTrue(host.machine.isNotEmpty())
  }
}
