package kolt.tool

import kolt.config.NATIVE_TARGETS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostTargetTest {

  @Test
  fun mapsWindowsX64ToMingwX64() {
    assertEquals("mingwX64", mapHostTargetPure("windows", "x86_64"))
  }

  @Test
  fun mapsLinuxX86_64ToLinuxX64() {
    val target = mapHostTargetPure("linux", "x86_64")

    assertEquals("linuxX64", target)
    assertTrue(target in NATIVE_TARGETS)
  }

  @Test
  fun mapsLinuxAarch64ToLinuxArm64() {
    val target = mapHostTargetPure("linux", "aarch64")

    assertEquals("linuxArm64", target)
    assertTrue(target in NATIVE_TARGETS)
  }

  @Test
  fun mapsMacosX86_64ToMacosX64() {
    val target = mapHostTargetPure("macos", "x86_64")

    assertEquals("macosX64", target)
    assertTrue(target in NATIVE_TARGETS)
  }

  @Test
  fun mapsMacosAarch64ToMacosArm64() {
    val target = mapHostTargetPure("macos", "aarch64")

    assertEquals("macosArm64", target)
    assertTrue(target in NATIVE_TARGETS)
  }

  @Test
  fun unknownHostReturnsNull() {
    assertNull(mapHostTargetPure("freebsd", "x86_64"))
  }
}
