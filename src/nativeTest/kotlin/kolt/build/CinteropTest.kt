package kolt.build

import kolt.config.CinteropConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CinteropTest {

  @Test
  fun cinteropCommandMinimalProducesDefAndOutput() {
    val entry = CinteropConfig(name = "libcurl", def = "src/nativeInterop/cinterop/libcurl.def")

    val cmd = cinteropCommand(entry, target = "linuxX64", konanDataDir = "/managed/konan data")

    assertEquals(
      listOf(
        "cinterop",
        "-Xkonan-data-dir",
        "/managed/konan data",
        "-target",
        "linux_x64",
        "-def",
        "src/nativeInterop/cinterop/libcurl.def",
        "-o",
        "build/linuxX64/libcurl",
      ),
      cmd.args,
    )
  }

  @Test
  fun cinteropCommandOutputPathIsInBuildDir() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val cmd = cinteropCommand(entry, target = "linuxX64", konanDataDir = "/managed/konan data")

    assertEquals("build/linuxX64/libcurl", cmd.outputPath)
  }

  @Test
  fun cinteropCommandOutputPathPartitionsByTarget() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    assertEquals(
      "build/linuxX64/libcurl",
      cinteropCommand(entry, target = "linuxX64", konanDataDir = "/managed/konan data").outputPath,
    )
    assertEquals(
      "build/linuxArm64/libcurl",
      cinteropCommand(entry, target = "linuxArm64", konanDataDir = "/managed/konan data").outputPath,
    )
  }

  @Test
  fun cinteropCommandWithPackageNameEmitsPkgFlag() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def", packageName = "libcurl")

    val cmd = cinteropCommand(entry, target = "linuxX64", konanDataDir = "/managed/konan data")

    assertTrue(cmd.args.contains("-pkg"), "Expected -pkg flag in: ${cmd.args}")
    val pkgIndex = cmd.args.indexOf("-pkg")
    assertEquals("libcurl", cmd.args[pkgIndex + 1])
  }

  @Test
  fun cinteropCommandWithoutPackageNameOmitsPkgFlag() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def", packageName = null)

    val cmd = cinteropCommand(entry, target = "linuxX64", konanDataDir = "/managed/konan data")

    assertFalse(cmd.args.contains("-pkg"), "Unexpected -pkg flag in: ${cmd.args}")
  }

  @Test
  fun cinteropCommandWithAllOptionsProducesFullArgs() {
    val entry =
      CinteropConfig(
        name = "libcurl",
        def = "src/nativeInterop/cinterop/libcurl.def",
        packageName = "libcurl",
      )

    val cmd = cinteropCommand(entry, target = "linuxX64", konanDataDir = "/managed/konan data")

    assertEquals(
      listOf(
        "cinterop",
        "-Xkonan-data-dir",
        "/managed/konan data",
        "-target",
        "linux_x64",
        "-def",
        "src/nativeInterop/cinterop/libcurl.def",
        "-o",
        "build/linuxX64/libcurl",
        "-pkg",
        "libcurl",
      ),
      cmd.args,
    )
  }

  @Test
  fun cinteropCommandWithCustomCinteropPath() {
    val managedPath = "/home/user/.kolt/toolchains/konanc/2.1.0/bin/cinterop"
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val cmd =
      cinteropCommand(
        entry,
        target = "linuxX64",
        cinteropPath = managedPath,
        konanDataDir = "/managed/konan data",
      )

    assertEquals(managedPath, cmd.args.first())
  }

  @Test
  fun cinteropCommandWithNullCinteropPathDefaultsToSystemCinterop() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val cmd =
      cinteropCommand(
        entry,
        target = "linuxX64",
        cinteropPath = null,
        konanDataDir = "/managed/konan data",
      )

    assertEquals("cinterop", cmd.args.first())
  }

  @Test
  fun cinteropCommandWithCustomOutputDir() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val cmd =
      cinteropCommand(
        entry,
        target = "linuxX64",
        outputDir = "custom/build",
        konanDataDir = "/managed/konan data",
      )

    val outputIndex = cmd.args.indexOf("-o")
    assertEquals("custom/build/linuxX64/libcurl", cmd.args[outputIndex + 1])
    assertEquals("custom/build/linuxX64/libcurl", cmd.outputPath)
  }

  @Test
  fun cinteropCommandOutputPathDoesNotIncludeKlibExtension() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val cmd = cinteropCommand(entry, target = "linuxX64", konanDataDir = "/managed/konan data")

    assertFalse(
      cmd.outputPath.endsWith(".klib.klib"),
      "outputPath must not double .klib: ${cmd.outputPath}",
    )
    assertFalse(
      cmd.args.any { it.endsWith(".klib") },
      "No .klib suffix expected in args: ${cmd.args}",
    )
  }

  @Test
  fun cinteropCommandOmitsJvmFlagsOnPreJdk23() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val cmd =
      cinteropCommand(
        entry,
        target = "linuxX64",
        jdkMajorVersion = 22,
        konanDataDir = "/managed/konan data",
      )

    assertFalse(
      cmd.args.any { it.startsWith("-J--") },
      "no -J flags expected on pre-23 JDK: ${cmd.args}",
    )
  }

  @Test
  fun cinteropCommandAddsJvmFlagsAfterBinaryOnJdk23() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val cmd =
      cinteropCommand(
        entry,
        target = "linuxX64",
        jdkMajorVersion = 23,
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "cinterop",
        "-J--sun-misc-unsafe-memory-access=allow",
        "-J--enable-native-access=ALL-UNNAMED",
        "-Xkonan-data-dir",
        "/managed/konan data",
        "-target",
        "linux_x64",
        "-def",
        "libcurl.def",
        "-o",
        "build/linuxX64/libcurl",
      ),
      cmd.args,
    )
  }

  @Test
  fun cinteropOutputKlibPathReturnsExpectedPath() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val path = cinteropOutputKlibPath(entry, target = "linuxX64")

    assertEquals("build/linuxX64/libcurl.klib", path)
  }

  @Test
  fun cinteropOutputKlibPathPartitionsByTarget() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    assertEquals("build/linuxX64/libcurl.klib", cinteropOutputKlibPath(entry, target = "linuxX64"))
    assertEquals(
      "build/linuxArm64/libcurl.klib",
      cinteropOutputKlibPath(entry, target = "linuxArm64"),
    )
  }

  @Test
  fun cinteropOutputKlibPathWithCustomOutputDir() {
    val entry = CinteropConfig(name = "libssl", def = "libssl.def")

    val path = cinteropOutputKlibPath(entry, target = "linuxX64", outputDir = "custom/build")

    assertEquals("custom/build/linuxX64/libssl.klib", path)
  }

  @Test
  fun cinteropStampIsStableForIdenticalInputs() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def", packageName = "libcurl")
    assertEquals(
      cinteropStamp(entry, "linuxX64", 1000L, "2.1.0"),
      cinteropStamp(entry, "linuxX64", 1000L, "2.1.0"),
    )
  }

  @Test
  fun cinteropStampChangesWhenTargetChanges() {
    // The regression behind #473: a klib built for one target is invalid for
    // another, so a target switch must invalidate the up-to-date stamp.
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")
    assertFalse(
      cinteropStamp(entry, "linuxX64", 1000L, "2.1.0") ==
        cinteropStamp(entry, "linuxArm64", 1000L, "2.1.0")
    )
  }

  @Test
  fun cinteropStampChangesWhenDefMtimeChanges() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")
    assertFalse(
      cinteropStamp(entry, "linuxX64", 1000L, "2.1.0") ==
        cinteropStamp(entry, "linuxX64", 1001L, "2.1.0")
    )
  }

  @Test
  fun cinteropStampChangesWhenNameChanges() {
    val a = CinteropConfig(name = "libcurl", def = "libcurl.def")
    val b = CinteropConfig(name = "libssl", def = "libcurl.def")
    assertFalse(
      cinteropStamp(a, "linuxX64", 1000L, "2.1.0") == cinteropStamp(b, "linuxX64", 1000L, "2.1.0")
    )
  }

  @Test
  fun cinteropStampChangesWhenDefPathChanges() {
    val a = CinteropConfig(name = "libcurl", def = "a/libcurl.def")
    val b = CinteropConfig(name = "libcurl", def = "b/libcurl.def")
    assertFalse(
      cinteropStamp(a, "linuxX64", 1000L, "2.1.0") == cinteropStamp(b, "linuxX64", 1000L, "2.1.0")
    )
  }

  @Test
  fun cinteropStampChangesWhenPackageChanges() {
    val a = CinteropConfig(name = "libcurl", def = "libcurl.def", packageName = null)
    val b = CinteropConfig(name = "libcurl", def = "libcurl.def", packageName = "libcurl")
    assertFalse(
      cinteropStamp(a, "linuxX64", 1000L, "2.1.0") == cinteropStamp(b, "linuxX64", 1000L, "2.1.0")
    )
  }

  @Test
  fun cinteropStampChangesWhenKotlinVersionChanges() {
    // klib format is not guaranteed compatible across Kotlin versions.
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")
    assertFalse(
      cinteropStamp(entry, "linuxX64", 1000L, "2.1.0") ==
        cinteropStamp(entry, "linuxX64", 1000L, "2.3.20")
    )
  }

  @Test
  fun cinteropStampPathIsKlibPathPlusStamp() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")
    assertEquals("build/linuxX64/libcurl.klib.stamp", cinteropStampPath(entry, target = "linuxX64"))
    assertEquals("build/linuxX64/libcurl.klib", cinteropOutputKlibPath(entry, target = "linuxX64"))
  }

  @Test
  fun cinteropStampPathPartitionsByTarget() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")
    assertEquals("build/linuxX64/libcurl.klib.stamp", cinteropStampPath(entry, target = "linuxX64"))
    assertEquals(
      "build/linuxArm64/libcurl.klib.stamp",
      cinteropStampPath(entry, target = "linuxArm64"),
    )
  }

  @Test
  fun cinteropStampPathHonorsCustomOutputDir() {
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")
    assertEquals(
      "custom/build/linuxX64/libcurl.klib.stamp",
      cinteropStampPath(entry, target = "linuxX64", outputDir = "custom/build"),
    )
  }

  @Test
  fun cinteropOutputKlibPathUsesEntryName() {
    val curl = CinteropConfig(name = "libcurl", def = "libcurl.def")
    val ssl = CinteropConfig(name = "openssl", def = "openssl.def")

    val curlPath = cinteropOutputKlibPath(curl, target = "linuxX64")
    val sslPath = cinteropOutputKlibPath(ssl, target = "linuxX64")

    assertEquals("build/linuxX64/libcurl.klib", curlPath)
    assertEquals("build/linuxX64/openssl.klib", sslPath)
  }
}
