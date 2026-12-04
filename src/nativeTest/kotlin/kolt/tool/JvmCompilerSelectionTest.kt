package kolt.tool

import com.github.michaelbull.result.Ok
import kolt.tool.testfixture.x86V3CpuInfo
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class JvmCompilerSelectionTest {
  @Test
  fun onlyLinuxX64HostsSelectTheImage() {
    assertNull(
      nativeImageFallbackReason("linuxX64", "2.5.0", emptySet(), { Ok(x86V3CpuInfo()) }, { "2.34" })
    )
    for (host in listOf("linuxArm64", "macosArm64", "mingwX64", null)) {
      assertNotNull(
        nativeImageFallbackReason(host, "2.5.0", emptySet(), { Ok(x86V3CpuInfo()) }, { "2.34" }),
        "$host",
      )
    }
  }

  @Test
  fun versionsBefore250KeepTheJvmLauncher() {
    for (version in listOf("2.3.0", "2.4.20", "2.4.21", "2.5.0-RC2")) {
      assertNotNull(
        nativeImageFallbackReason(
          "linuxX64",
          version,
          emptySet(),
          { Ok(x86V3CpuInfo()) },
          { "2.34" },
        ),
        version,
      )
    }
    for (version in listOf("2.5.0", "2.5.10", "2.6.0", "3.0.0")) {
      assertNull(
        nativeImageFallbackReason(
          "linuxX64",
          version,
          emptySet(),
          { Ok(x86V3CpuInfo()) },
          { "2.34" },
        ),
        version,
      )
    }
  }

  @Test
  fun unverifiedPluginsKeepTheJvmLauncher() {
    for (plugins in listOf(emptySet(), setOf("serialization"), setOf("allopen", "noarg"))) {
      assertNull(
        nativeImageFallbackReason("linuxX64", "2.5.0", plugins, { Ok(x86V3CpuInfo()) }, { "2.34" })
      )
    }
    for (plugins in listOf(setOf("custom"), setOf("serialization", "custom"))) {
      assertNotNull(
        nativeImageFallbackReason("linuxX64", "2.5.0", plugins, { Ok(x86V3CpuInfo()) }, { "2.34" })
      )
    }
  }
}
