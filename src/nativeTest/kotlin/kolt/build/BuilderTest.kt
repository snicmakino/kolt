package kolt.build

import kolt.config.BuildTargetConfig
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BuilderTest {

  @Test
  fun nativeTargetDirComposesProfileAndRawTarget() {
    assertEquals(
      "build/debug/linuxX64",
      nativeTargetDir(testConfig(target = "linuxX64"), Profile.Debug),
    )
    assertEquals(
      "build/release/linuxX64",
      nativeTargetDir(testConfig(target = "linuxX64"), Profile.Release),
    )
    assertEquals(
      "build/debug/macosArm64",
      nativeTargetDir(testConfig(target = "macosArm64"), Profile.Debug),
    )
    assertEquals(
      "build/release/macosArm64",
      nativeTargetDir(testConfig(target = "macosArm64"), Profile.Release),
    )
  }

  @Test
  fun checkCommandDoesNotIncludeRuntimeOrOutput() {
    val cmd = checkCommand(testConfig())

    assertEquals(listOf("kotlinc", "src", "-jvm-target", "17"), cmd)
  }

  @Test
  fun checkCommandWithClasspath() {
    val cmd = checkCommand(testConfig(), classpath = "/cache/a.jar")

    assertEquals(listOf("kotlinc", "-cp", "/cache/a.jar", "src", "-jvm-target", "17"), cmd)
  }

  @Test
  fun checkCommandWithPluginArgs() {
    val pluginArgs =
      listOf("-Xplugin=/usr/local/kotlinc/lib/kotlinx-serialization-compiler-plugin.jar")

    val cmd = checkCommand(testConfig(), pluginArgs = pluginArgs)

    assertEquals(
      listOf(
        "kotlinc",
        "src",
        "-jvm-target",
        "17",
        "-Xplugin=/usr/local/kotlinc/lib/kotlinx-serialization-compiler-plugin.jar",
      ),
      cmd,
    )
  }

  @Test
  fun checkCommandWithEmptyPluginArgs() {
    val cmd = checkCommand(testConfig(), pluginArgs = emptyList())

    assertEquals(listOf("kotlinc", "src", "-jvm-target", "17"), cmd)
  }

  @Test
  fun checkCommandWithManagedKotlincPathUsesItAsCompiler() {
    val managedKotlincBin = "/home/user/.kolt/toolchains/kotlinc/2.1.0/bin/kotlinc"

    val cmd = checkCommand(testConfig(), kotlincPath = managedKotlincBin)

    assertEquals(listOf(managedKotlincBin, "src", "-jvm-target", "17"), cmd)
  }

  @Test
  fun checkCommandWithNullKotlincPathDefaultsToSystemKotlinc() {
    val cmd = checkCommand(testConfig(), kotlincPath = null)

    assertEquals("kotlinc", cmd.first())
  }

  @Test
  fun checkCommandWithManagedKotlincAndClasspath() {
    val managedKotlincBin = "/home/user/.kolt/toolchains/kotlinc/2.1.0/bin/kotlinc"

    val cmd =
      checkCommand(testConfig(), classpath = "/cache/a.jar", kotlincPath = managedKotlincBin)

    assertEquals(listOf(managedKotlincBin, "-cp", "/cache/a.jar", "src", "-jvm-target", "17"), cmd)
  }

  @Test
  fun jarCommandPackagesClassesDirToJar() {
    val cmd = jarCommand(testConfig())

    assertEquals(
      listOf("jar", "cf", "build/debug/my-app.jar", "-C", "build/classes", "."),
      cmd.args,
    )
    assertEquals("build/debug/my-app.jar", cmd.outputPath)
  }

  @Test
  fun jarCommandOutputPathUsesProjectName() {
    val cmd = jarCommand(testConfig(name = "hello-world"))

    assertEquals("build/debug/hello-world.jar", cmd.outputPath)
    assertEquals(
      listOf("jar", "cf", "build/debug/hello-world.jar", "-C", "build/classes", "."),
      cmd.args,
    )
  }

  @Test
  fun jarCommandSourceDirectoryIsAlwaysClassesDir() {
    val cmd1 = jarCommand(testConfig(name = "app-a"))
    val cmd2 = jarCommand(testConfig(name = "app-b"))

    assertEquals("build/classes", cmd1.args[4])
    assertEquals("build/classes", cmd2.args[4])
  }

  @Test
  fun jarCommandWithManagedJarPathUsesItAsJar() {
    val managedJarBin = "/home/user/.kolt/toolchains/jdk/21/bin/jar"

    val cmd = jarCommand(testConfig(), jarPath = managedJarBin)

    assertEquals(
      listOf(managedJarBin, "cf", "build/debug/my-app.jar", "-C", "build/classes", "."),
      cmd.args,
    )
  }

  @Test
  fun jarCommandWithNullJarPathDefaultsToSystemJar() {
    val cmd = jarCommand(testConfig(), jarPath = null)

    assertEquals("jar", cmd.args.first())
  }

  @Test
  fun nativeLibraryCommandProducesKlibDirectory() {
    val cmd =
      nativeLibraryCommand(testConfig(target = "linuxX64"), konanDataDir = "/managed/konan data")

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-klib",
      ),
      cmd.args,
    )
    assertEquals("build/debug/linuxX64/my-app-klib", cmd.outputPath)
  }

  @Test
  fun nativeLibraryCommandMultipleSources() {
    val cmd =
      nativeLibraryCommand(
        testConfig(sources = listOf("src", "generated"), target = "linuxX64"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "generated",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-klib",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeLibraryCommandWithProjectName() {
    val cmd =
      nativeLibraryCommand(
        testConfig(name = "hello", target = "linuxX64"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals("build/debug/linuxX64/hello-klib", cmd.outputPath)
    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/hello-klib",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeLibraryCommandWithManagedKonancPath() {
    val managedKonanc = "/home/user/.kolt/toolchains/konanc/2.1.0/bin/konanc"
    val cmd =
      nativeLibraryCommand(
        testConfig(target = "linuxX64"),
        konancPath = managedKonanc,
        konanDataDir = "/managed/konan data",
      )

    assertEquals(managedKonanc, cmd.args.first())
  }

  @Test
  fun nativeLibraryCommandWithPluginArgs() {
    val cmd =
      nativeLibraryCommand(
        testConfig(target = "linuxX64"),
        pluginArgs = listOf("-Xplugin=foo.jar"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-klib",
        "-Xplugin=foo.jar",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeLibraryCommandWithMultipleKlibsRepeatsLFlag() {
    val cmd =
      nativeLibraryCommand(
        testConfig(target = "linuxX64"),
        klibs = listOf("/cache/a.klib", "/cache/b.klib", "/cache/c.klib"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "-p",
        "library",
        "-nopack",
        "-l",
        "/cache/a.klib",
        "-l",
        "/cache/b.klib",
        "-l",
        "/cache/c.klib",
        "-o",
        "build/debug/linuxX64/my-app-klib",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeLibraryCommandEmptyKlibsOmitsLibraryFlag() {
    val cmd =
      nativeLibraryCommand(
        testConfig(target = "linuxX64"),
        klibs = emptyList(),
        konanDataDir = "/managed/konan data",
      )

    assertFalse(cmd.args.contains("-l"))
  }

  @Test
  fun nativeLinkCommandLinksKlibToProgramKexe() {
    val cmd =
      nativeLinkCommand(
        testConfig(target = "linuxX64"),
        main = "com.example.main",
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "-p",
        "program",
        "-e",
        "com.example.main",
        "-g",
        "-Xinclude=build/debug/linuxX64/my-app-klib",
        "-Xenable-incremental-compilation",
        "-Xic-cache-dir=build/debug/linuxX64/.ic-cache",
        "-o",
        "build/debug/linuxX64/my-app",
      ),
      cmd.args,
    )
    assertEquals("build/debug/linuxX64/my-app.kexe", cmd.outputPath)
  }

  @Test
  fun uncachedNativeLinkCommandDropsOnlyTheIcFlags() {
    val config = testConfig(target = "linuxX64")
    val ic = nativeLinkCommand(config, main = "com.example.main", konanDataDir = "/k")

    val plain =
      nativeLinkCommand(
        config,
        main = "com.example.main",
        konanDataDir = "/k",
        cache = NativeLinkCache.None,
      )

    assertEquals(
      ic.args -
        setOf("-Xenable-incremental-compilation", "-Xic-cache-dir=build/debug/linuxX64/.ic-cache"),
      plain.args,
    )
    assertEquals(ic.outputPath, plain.outputPath)
  }

  @Test
  fun autoCacheNativeLinkCommandAddsStaticCacheFlagsInsteadOfIcFlags() {
    val config = testConfig(target = "linuxX64")
    val plain =
      nativeLinkCommand(
        config,
        main = "com.example.main",
        konanDataDir = "/k",
        cache = NativeLinkCache.None,
      )

    val autoCache =
      nativeLinkCommand(
        config,
        main = "com.example.main",
        konanDataDir = "/k",
        cache =
          NativeLinkCache.AutoCache(from = "/h/.kolt/cache", dir = "/h/.kolt/native-cache/2.5.0"),
      )

    assertEquals(
      plain.args.dropLast(2) +
        listOf("-Xauto-cache-from=/h/.kolt/cache", "-Xauto-cache-dir=/h/.kolt/native-cache/2.5.0") +
        plain.args.takeLast(2),
      autoCache.args,
    )
  }

  // konanc ignores every cache under -opt and warns about it; auto-cache
  // reaches other targets only with #695.
  @Test
  fun nativeLinkFallbackTriesAutoCacheOnlyForLinuxX64DebugAndNoCacheForRelease() {
    assertEquals(
      NativeLinkFallback.IcThenAutoCacheThenPlain,
      nativeLinkFallback("linuxX64", Profile.Debug),
    )
    assertEquals(NativeLinkFallback.IcThenPlain, nativeLinkFallback("macosArm64", Profile.Debug))
    assertEquals(NativeLinkFallback.IcThenPlain, nativeLinkFallback("linuxArm64", Profile.Debug))
    assertEquals(NativeLinkFallback.NoCache, nativeLinkFallback("linuxX64", Profile.Release))
    assertEquals(NativeLinkFallback.NoCache, nativeLinkFallback("macosArm64", Profile.Release))
  }

  @Test
  fun nativeLinkCommandWithProjectName() {
    val cmd =
      nativeLinkCommand(
        testConfig(name = "hello", target = "linuxX64"),
        main = "com.example.main",
        konanDataDir = "/managed/konan data",
      )

    assertEquals("build/debug/linuxX64/hello.kexe", cmd.outputPath)
    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "-p",
        "program",
        "-e",
        "com.example.main",
        "-g",
        "-Xinclude=build/debug/linuxX64/hello-klib",
        "-Xenable-incremental-compilation",
        "-Xic-cache-dir=build/debug/linuxX64/.ic-cache",
        "-o",
        "build/debug/linuxX64/hello",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeLinkCommandWithManagedKonancPath() {
    val managedKonanc = "/home/user/.kolt/toolchains/konanc/2.1.0/bin/konanc"
    val cmd =
      nativeLinkCommand(
        testConfig(target = "linuxX64"),
        main = "com.example.main",
        konancPath = managedKonanc,
        konanDataDir = "/managed/konan data",
      )

    assertEquals(managedKonanc, cmd.args.first())
  }

  @Test
  fun nativeLinkCommandWithMultipleKlibsRepeatsLFlag() {
    // -Xinclude only pulls the project klib's IR into the link unit; any
    // external references (e.g. kotlinx-serialization-core symbols touched
    // by plugin-generated code) are still unresolved and need the
    // transitive klibs on the library path at link time.
    val cmd =
      nativeLinkCommand(
        testConfig(target = "linuxX64"),
        main = "com.example.main",
        klibs = listOf("/cache/a.klib", "/cache/b.klib"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "-p",
        "program",
        "-e",
        "com.example.main",
        "-l",
        "/cache/a.klib",
        "-l",
        "/cache/b.klib",
        "-g",
        "-Xinclude=build/debug/linuxX64/my-app-klib",
        "-Xenable-incremental-compilation",
        "-Xic-cache-dir=build/debug/linuxX64/.ic-cache",
        "-o",
        "build/debug/linuxX64/my-app",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeLinkCommandEmptyKlibsOmitsLibraryFlag() {
    val cmd =
      nativeLinkCommand(
        testConfig(target = "linuxX64"),
        main = "com.example.main",
        klibs = emptyList(),
        konanDataDir = "/managed/konan data",
      )

    assertFalse(cmd.args.contains("-l"))
  }

  @Test
  fun nativeLinkCommandEmitsEntryPointFromConfigMain() {
    // config.main is already a Kotlin function FQN (validated by parseConfig),
    // so konanc -e consumes it verbatim. Without -e, konanc looks for `main`
    // in the root package and fails when the function lives in a named package.
    val cmd =
      nativeLinkCommand(
        testConfig(target = "linuxX64"),
        main = "com.example.main",
        konanDataDir = "/managed/konan data",
      )

    val eIndex = cmd.args.indexOf("-e")
    assertTrue(eIndex >= 0, "Expected -e in: ${cmd.args}")
    assertEquals("com.example.main", cmd.args[eIndex + 1])
  }

  @Test
  fun nativeLinkCommandEmitsRootPackageEntryPoint() {
    val base = testConfig(target = "linuxX64")
    val cmd = nativeLinkCommand(base, main = "main", konanDataDir = "/managed/konan data")

    val eIndex = cmd.args.indexOf("-e")
    assertTrue(eIndex >= 0)
    assertEquals("main", cmd.args[eIndex + 1])
  }

  @Test
  fun nativeTestLibraryCommandIncludesMainAndTestSources() {
    val cmd =
      nativeTestLibraryCommand(
        testConfig(target = "linuxX64"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "test",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-test-klib",
      ),
      cmd.args,
    )
    assertEquals("build/debug/linuxX64/my-app-test-klib", cmd.outputPath)
  }

  @Test
  fun nativeTestLibraryCommandMultipleSources() {
    val cmd =
      nativeTestLibraryCommand(
        testConfig(
          sources = listOf("src", "generated"),
          testSources = listOf("test", "integration-test"),
          target = "linuxX64",
        ),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "generated",
        "test",
        "integration-test",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-test-klib",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeTestLibraryCommandWithPluginArgs() {
    val cmd =
      nativeTestLibraryCommand(
        testConfig(target = "linuxX64"),
        pluginArgs = listOf("-Xplugin=foo.jar", "-Xplugin=bar.jar"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "test",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-test-klib",
        "-Xplugin=foo.jar",
        "-Xplugin=bar.jar",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeTestLibraryCommandWithMultipleKlibsRepeatsLFlag() {
    val cmd =
      nativeTestLibraryCommand(
        testConfig(target = "linuxX64"),
        klibs = listOf("/cache/a.klib", "/cache/b.klib"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "test",
        "-p",
        "library",
        "-nopack",
        "-l",
        "/cache/a.klib",
        "-l",
        "/cache/b.klib",
        "-o",
        "build/debug/linuxX64/my-app-test-klib",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeTestLibraryCommandWithManagedKonancPath() {
    val managedKonanc = "/home/user/.kolt/toolchains/konanc/2.1.0/bin/konanc"
    val cmd =
      nativeTestLibraryCommand(
        testConfig(target = "linuxX64"),
        konancPath = managedKonanc,
        konanDataDir = "/managed/konan data",
      )

    assertEquals(managedKonanc, cmd.args.first())
  }

  @Test
  fun nativeTestLinkCommandLinksWithGeneratedRunner() {
    val cmd =
      nativeTestLinkCommand(testConfig(target = "linuxX64"), konanDataDir = "/managed/konan data")

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "-p",
        "program",
        "-generate-test-runner",
        "-g",
        "-Xinclude=build/debug/linuxX64/my-app-test-klib",
        "-o",
        "build/debug/linuxX64/my-app-test",
      ),
      cmd.args,
    )
    assertEquals("build/debug/linuxX64/my-app-test.kexe", cmd.outputPath)
  }

  @Test
  fun nativeTestLinkCommandDoesNotEmitEntryPointFlag() {
    val cmd =
      nativeTestLinkCommand(testConfig(target = "linuxX64"), konanDataDir = "/managed/konan data")

    assertFalse(cmd.args.contains("-e"))
  }

  @Test
  fun nativeTestLinkCommandWithProjectName() {
    val cmd =
      nativeTestLinkCommand(
        testConfig(name = "hello", target = "linuxX64"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals("build/debug/linuxX64/hello-test.kexe", cmd.outputPath)
    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "-p",
        "program",
        "-generate-test-runner",
        "-g",
        "-Xinclude=build/debug/linuxX64/hello-test-klib",
        "-o",
        "build/debug/linuxX64/hello-test",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeTestLinkCommandWithMultipleKlibsRepeatsLFlag() {
    val cmd =
      nativeTestLinkCommand(
        testConfig(target = "linuxX64"),
        klibs = listOf("/cache/a.klib", "/cache/b.klib"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "-p",
        "program",
        "-generate-test-runner",
        "-l",
        "/cache/a.klib",
        "-l",
        "/cache/b.klib",
        "-g",
        "-Xinclude=build/debug/linuxX64/my-app-test-klib",
        "-o",
        "build/debug/linuxX64/my-app-test",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeTestLinkCommandWithManagedKonancPath() {
    val managedKonanc = "/home/user/.kolt/toolchains/konanc/2.1.0/bin/konanc"
    val cmd =
      nativeTestLinkCommand(
        testConfig(target = "linuxX64"),
        konancPath = managedKonanc,
        konanDataDir = "/managed/konan data",
      )

    assertEquals(managedKonanc, cmd.args.first())
  }

  @Test
  fun jarCommandWithManagedJarPathPreservesOutputPath() {
    val managedJarBin = "/home/user/.kolt/toolchains/jdk/21/bin/jar"

    val cmd = jarCommand(testConfig(name = "hello-world"), jarPath = managedJarBin)

    assertEquals("build/debug/hello-world.jar", cmd.outputPath)
    assertEquals(
      listOf(managedJarBin, "cf", "build/debug/hello-world.jar", "-C", "build/classes", "."),
      cmd.args,
    )
  }

  @Test
  fun checkCommandOmitsLanguageVersionWhenCompilerEqualsVersion() {
    val cmd = checkCommand(testConfig(kotlinVersion = "2.3.20", kotlinCompiler = "2.3.20"))

    assertFalse(cmd.contains("-language-version"))
    assertFalse(cmd.contains("-api-version"))
  }

  @Test
  fun checkCommandInjectsLanguageVersionWhenCompilerHigherThanVersion() {
    val cmd = checkCommand(testConfig(kotlinVersion = "2.1.0", kotlinCompiler = "2.3.20"))

    val langIdx = cmd.indexOf("-language-version")
    val apiIdx = cmd.indexOf("-api-version")
    assertTrue(langIdx >= 0, "missing -language-version in $cmd")
    assertTrue(apiIdx >= 0, "missing -api-version in $cmd")
    assertEquals("2.1", cmd[langIdx + 1])
    assertEquals("2.1", cmd[apiIdx + 1])
  }

  @Test
  fun nativeLibraryCommandInjectsLanguageVersionWhenCompilerHigherThanVersion() {
    val cmd =
      nativeLibraryCommand(
        testConfig(target = "linuxX64", kotlinVersion = "2.1.0", kotlinCompiler = "2.3.20"),
        konanDataDir = "/managed/konan data",
      )

    val langIdx = cmd.args.indexOf("-language-version")
    val apiIdx = cmd.args.indexOf("-api-version")
    assertTrue(langIdx >= 0)
    assertEquals("2.1", cmd.args[langIdx + 1])
    assertEquals("2.1", cmd.args[apiIdx + 1])
  }

  @Test
  fun nativeLibraryCommandOmitsLanguageVersionWhenCompilerUnset() {
    val cmd =
      nativeLibraryCommand(testConfig(target = "linuxX64"), konanDataDir = "/managed/konan data")

    assertFalse(cmd.args.contains("-language-version"))
    assertFalse(cmd.args.contains("-api-version"))
  }

  @Test
  fun nativeTestLibraryCommandInjectsLanguageVersionWhenCompilerHigherThanVersion() {
    val cmd =
      nativeTestLibraryCommand(
        testConfig(target = "linuxX64", kotlinVersion = "2.1.0", kotlinCompiler = "2.3.20"),
        konanDataDir = "/managed/konan data",
      )

    val langIdx = cmd.args.indexOf("-language-version")
    val apiIdx = cmd.args.indexOf("-api-version")
    assertTrue(langIdx >= 0)
    assertEquals("2.1", cmd.args[langIdx + 1])
    assertEquals("2.1", cmd.args[apiIdx + 1])
  }

  @Test
  fun nativeTestLibraryCommandOmitsLanguageVersionWhenCompilerUnset() {
    val cmd =
      nativeTestLibraryCommand(
        testConfig(target = "linuxX64"),
        konanDataDir = "/managed/konan data",
      )

    assertFalse(cmd.args.contains("-language-version"))
    assertFalse(cmd.args.contains("-api-version"))
  }

  @Test
  fun nativeLinkCommandUnderReleaseAddsOptAndOmitsG() {
    val cmd =
      nativeLinkCommand(
        testConfig(target = "linuxX64"),
        main = "com.example.main",
        profile = Profile.Release,
        konanDataDir = "/managed/konan data",
      )

    assertTrue(cmd.args.contains("-opt"))
    assertFalse(cmd.args.contains("-g"))
    assertEquals("build/release/linuxX64/my-app.kexe", cmd.outputPath)
    assertTrue(cmd.args.contains("-Xinclude=build/release/linuxX64/my-app-klib"))
  }

  @Test
  fun nativeLinkCommandUnderDebugAddsGAndOmitsOpt() {
    val cmd =
      nativeLinkCommand(
        testConfig(target = "linuxX64"),
        main = "com.example.main",
        profile = Profile.Debug,
        konanDataDir = "/managed/konan data",
      )

    assertTrue(cmd.args.contains("-g"))
    assertFalse(cmd.args.contains("-opt"))
  }

  @Test
  fun nativeLibraryCommandKeepsOptAndGOutOfArgsForBothProfiles() {
    val debug =
      nativeLibraryCommand(
        testConfig(target = "linuxX64"),
        profile = Profile.Debug,
        konanDataDir = "/managed/konan data",
      )
    val release =
      nativeLibraryCommand(
        testConfig(target = "linuxX64"),
        profile = Profile.Release,
        konanDataDir = "/managed/konan data",
      )

    assertFalse(debug.args.contains("-opt"))
    assertFalse(debug.args.contains("-g"))
    assertFalse(release.args.contains("-opt"))
    assertFalse(release.args.contains("-g"))
  }

  @Test
  fun nativeTestLinkCommandUnderReleaseAddsOptAndOmitsG() {
    val cmd =
      nativeTestLinkCommand(
        testConfig(target = "linuxX64"),
        profile = Profile.Release,
        konanDataDir = "/managed/konan data",
      )

    assertTrue(cmd.args.contains("-opt"))
    assertFalse(cmd.args.contains("-g"))
    assertEquals("build/release/linuxX64/my-app-test.kexe", cmd.outputPath)
  }

  // A split config: common src/commonMain plus per-target leaves. Active target
  // linuxX64 contributes src/linuxMain; non-active macosArm64's src/darwinMain
  // must never enter the Stage 1 klib compile (ADR 0035 §3/§4).
  private fun splitConfig(target: String = "linuxX64") =
    testConfig(
      sources = listOf("src/commonMain"),
      testSources = listOf("test/commonTest"),
      target = target,
      targets =
        mapOf(
          "linuxX64" to BuildTargetConfig(sources = listOf("src/linuxMain")),
          "macosArm64" to BuildTargetConfig(sources = listOf("src/darwinMain")),
        ),
    )

  @Test
  fun nativeLibraryCommandSplitAddsMpFlagsCommonSourcesAndActiveLeaf() {
    val cmd = nativeLibraryCommand(splitConfig(), konanDataDir = "/managed/konan data")

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src/commonMain",
        "src/linuxMain",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-klib",
        "-Xmulti-platform",
        "-Xcommon-sources=src/commonMain",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeLibraryCommandSplitExcludesNonActiveLeaf() {
    val cmd = nativeLibraryCommand(splitConfig(), konanDataDir = "/managed/konan data")

    assertFalse(cmd.args.contains("src/darwinMain"))
  }

  @Test
  fun nativeTestLibraryCommandSplitAddsMpFlagsCommonSourcesAndActiveLeaf() {
    val cmd = nativeTestLibraryCommand(splitConfig(), konanDataDir = "/managed/konan data")

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src/commonMain",
        "src/linuxMain",
        "test/commonTest",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-test-klib",
        "-Xmulti-platform",
        "-Xcommon-sources=src/commonMain",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeTestLibraryCommandSplitExcludesNonActiveLeaf() {
    val cmd = nativeTestLibraryCommand(splitConfig(), konanDataDir = "/managed/konan data")

    assertFalse(cmd.args.contains("src/darwinMain"))
  }

  // Apart from the managed data directory and partial-linkage log level, non-split projects
  // retain pre-ADR-0035 args:
  // no -Xmulti-platform, no -Xcommon-sources, and the free sources are exactly
  // [build] sources / + testSources.
  @Test
  fun nativeLibraryCommandNonSplitIsByteIdentical() {
    val cmd =
      nativeLibraryCommand(testConfig(target = "linuxX64"), konanDataDir = "/managed/konan data")

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-klib",
      ),
      cmd.args,
    )
    assertFalse(cmd.args.contains("-Xmulti-platform"))
    assertFalse(cmd.args.any { it.startsWith("-Xcommon-sources") })
  }

  @Test
  fun nativeTestLibraryCommandNonSplitIsByteIdentical() {
    val cmd =
      nativeTestLibraryCommand(
        testConfig(target = "linuxX64"),
        konanDataDir = "/managed/konan data",
      )

    assertEquals(
      listOf(
        "konanc",
        "-Xkonan-data-dir=/managed/konan data",
        "-Xpartial-linkage-loglevel=WARNING",
        "-target",
        "linux_x64",
        "src",
        "test",
        "-p",
        "library",
        "-nopack",
        "-o",
        "build/debug/linuxX64/my-app-test-klib",
      ),
      cmd.args,
    )
    assertFalse(cmd.args.contains("-Xmulti-platform"))
    assertFalse(cmd.args.any { it.startsWith("-Xcommon-sources") })
  }

  // checkCommand passes source DIRS as free args (kotlinc recurses), so under a
  // split it gains -Xmulti-platform plus dir-granular -Xcommon-sources matching
  // those free args, and only the active leaf's dir (ADR 0035 §4).
  @Test
  fun checkCommandSplitAddsMpFlagsCommonSourcesAndActiveLeaf() {
    val cmd = checkCommand(splitConfig())

    assertEquals(
      listOf(
        "kotlinc",
        "src/commonMain",
        "src/linuxMain",
        "-jvm-target",
        "17",
        "-Xmulti-platform",
        "-Xcommon-sources=src/commonMain",
      ),
      cmd,
    )
  }

  @Test
  fun checkCommandSplitExcludesNonActiveLeaf() {
    val cmd = checkCommand(splitConfig())

    assertFalse(cmd.contains("src/darwinMain"))
  }

  // Non-split check stays byte-identical: no MP flags, free args are exactly
  // [build] sources.
  @Test
  fun checkCommandNonSplitIsByteIdentical() {
    val cmd = checkCommand(testConfig())

    assertEquals(listOf("kotlinc", "src", "-jvm-target", "17"), cmd)
    assertFalse(cmd.contains("-Xmulti-platform"))
    assertFalse(cmd.any { it.startsWith("-Xcommon-sources") })
  }
}
