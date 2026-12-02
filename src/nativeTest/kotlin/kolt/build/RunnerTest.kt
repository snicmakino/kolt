package kolt.build

import kolt.infra.pathListSeparator
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals

class RunnerTest {

  @Test
  fun runCommandUsesClassesDirAsClasspath() {
    val cmd = runCommand(testConfig(), main = "com.example.main", classpath = null)
    assertEquals(listOf("java", "-cp", "build/classes", "com.example.MainKt"), cmd.args)
  }

  @Test
  fun runCommandWithClasspathAppendedToClassesDir() {
    val cmd =
      runCommand(
        testConfig(),
        main = "com.example.main",
        classpath = "/cache/lib.jar${pathListSeparator}/cache/util.jar",
      )
    assertEquals(
      listOf(
        "java",
        "-cp",
        "build/classes${pathListSeparator}/cache/lib.jar${pathListSeparator}/cache/util.jar",
        "com.example.MainKt",
      ),
      cmd.args,
    )
  }

  @Test
  fun runCommandWithAppArgs() {
    val cmd =
      runCommand(
        testConfig(),
        main = "com.example.main",
        classpath = null,
        appArgs = listOf("--port", "8080"),
      )
    assertEquals(
      listOf("java", "-cp", "build/classes", "com.example.MainKt", "--port", "8080"),
      cmd.args,
    )
  }

  @Test
  fun runCommandWithEmptyAppArgs() {
    val cmd =
      runCommand(testConfig(), main = "com.example.main", classpath = null, appArgs = emptyList())
    assertEquals(listOf("java", "-cp", "build/classes", "com.example.MainKt"), cmd.args)
  }

  @Test
  fun runCommandEmptyClasspathIsIgnored() {
    val cmd = runCommand(testConfig(), main = "com.example.main", classpath = "")
    assertEquals(listOf("java", "-cp", "build/classes", "com.example.MainKt"), cmd.args)
  }

  @Test
  fun runCommandWithManagedJavaPathUsesItAsJava() {
    val managedJavaBin = "/home/user/.kolt/toolchains/jdk/21/bin/java"

    val cmd =
      runCommand(
        testConfig(),
        main = "com.example.main",
        classpath = null,
        javaPath = managedJavaBin,
      )

    assertEquals(listOf(managedJavaBin, "-cp", "build/classes", "com.example.MainKt"), cmd.args)
  }

  @Test
  fun runCommandWithNullJavaPathDefaultsToSystemJava() {
    val cmd = runCommand(testConfig(), main = "com.example.main", classpath = null, javaPath = null)

    assertEquals("java", cmd.args.first())
  }

  @Test
  fun runCommandWithManagedJavaAndClasspath() {
    val managedJavaBin = "/home/user/.kolt/toolchains/jdk/21/bin/java"

    val cmd =
      runCommand(
        testConfig(),
        main = "com.example.main",
        classpath = "/cache/lib.jar",
        javaPath = managedJavaBin,
      )

    assertEquals(
      listOf(
        managedJavaBin,
        "-cp",
        "build/classes${pathListSeparator}/cache/lib.jar",
        "com.example.MainKt",
      ),
      cmd.args,
    )
  }

  @Test
  fun nativeRunCommandExecutesKexeBinary() {
    val cmd = nativeRunCommand(testConfig(target = "linuxX64"))
    assertEquals(listOf("build/debug/linuxX64/my-app.kexe"), cmd.args)
  }

  @Test
  fun nativeRunCommandAppendsAppArgs() {
    val cmd = nativeRunCommand(testConfig(target = "linuxX64"), listOf("--port", "8080"))
    assertEquals(listOf("build/debug/linuxX64/my-app.kexe", "--port", "8080"), cmd.args)
  }

  @Test
  fun nativeRunCommandUsesProjectName() {
    val cmd = nativeRunCommand(testConfig(name = "hello", target = "linuxX64"))
    assertEquals(listOf("build/debug/linuxX64/hello.kexe"), cmd.args)
  }

  @Test
  fun nativeTestRunCommandExecutesTestKexeBinary() {
    val cmd = nativeTestRunCommand(testConfig(target = "linuxX64"))
    assertEquals(listOf("build/debug/linuxX64/my-app-test.kexe"), cmd.args)
  }

  @Test
  fun nativeTestRunCommandUsesProjectName() {
    val cmd = nativeTestRunCommand(testConfig(name = "hello", target = "linuxX64"))
    assertEquals(listOf("build/debug/linuxX64/hello-test.kexe"), cmd.args)
  }

  @Test
  fun nativeTestRunCommandAppendsTestArgs() {
    val cmd =
      nativeTestRunCommand(
        testConfig(target = "linuxX64"),
        testArgs = listOf("--ktest_filter=MyTest.*", "--ktest_logger=SIMPLE"),
      )
    assertEquals(
      listOf(
        "build/debug/linuxX64/my-app-test.kexe",
        "--ktest_filter=MyTest.*",
        "--ktest_logger=SIMPLE",
      ),
      cmd.args,
    )
  }

  @Test
  fun runCommandWithManagedJavaAndAppArgs() {
    val managedJavaBin = "/home/user/.kolt/toolchains/jdk/21/bin/java"

    val cmd =
      runCommand(
        testConfig(),
        main = "com.example.main",
        classpath = null,
        appArgs = listOf("--port", "8080"),
        javaPath = managedJavaBin,
      )

    assertEquals(
      listOf(managedJavaBin, "-cp", "build/classes", "com.example.MainKt", "--port", "8080"),
      cmd.args,
    )
  }

  @Test
  fun runCommandIsByteIdenticalAcrossProfiles() {
    val debug =
      runCommand(
        testConfig(),
        main = "com.example.main",
        classpath = "/cache/lib.jar",
        appArgs = listOf("--flag"),
        profile = Profile.Debug,
      )
    val release =
      runCommand(
        testConfig(),
        main = "com.example.main",
        classpath = "/cache/lib.jar",
        appArgs = listOf("--flag"),
        profile = Profile.Release,
      )

    assertEquals(debug.args, release.args)
  }

  @Test
  fun nativeRunCommandUnderReleaseUsesReleaseKexePath() {
    val cmd = nativeRunCommand(testConfig(target = "linuxX64"), profile = Profile.Release)

    assertEquals(listOf("build/release/linuxX64/my-app.kexe"), cmd.args)
  }

  @Test
  fun nativeTestRunCommandUnderReleaseUsesReleaseTestKexePath() {
    val cmd = nativeTestRunCommand(testConfig(target = "linuxX64"), profile = Profile.Release)

    assertEquals(listOf("build/release/linuxX64/my-app-test.kexe"), cmd.args)
  }
}
