package kolt.build.daemon

import com.github.michaelbull.result.getError
import kolt.build.Profile
import kolt.build.nativeIcCacheDir
import kolt.config.KoltPaths
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.fileExists
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.PATH_MAX
import platform.posix.chdir
import platform.posix.getcwd
import platform.posix.mkdtemp

class IcStateCleanupTest {
  private val homeDir = "build_test_ic_cleanup_home"
  private val projectPath = "/work/some-project"

  @AfterTest
  fun cleanup() {
    if (fileExists(homeDir)) removeDirectoryRecursive(homeDir)
  }

  @Test
  fun projectIdMatchesDaemonAlgorithm() {
    // Pin the algorithm to IcStateLayout.projectIdFor (32 hex chars,
    // first 16 bytes of SHA-256 of the absolute path string).
    val id = daemonIcProjectIdOf("/abs/path")
    assertEquals(32, id.length)
    assertTrue(id.all { it.isDigit() || it in 'a'..'f' }, "id must be lowercase hex, got: $id")
    // Same input on the daemon side produces the same value
    // (kept in sync via IcStateLayoutTest's "uses the absolute path string verbatim").
    assertEquals("6d80187b454107127bf995f2c31a2a92", daemonIcProjectIdOf("/abs/path"))
  }

  @Test
  fun removesIcStateForProjectAcrossAllKotlinVersions() {
    val paths = KoltPaths(homeDir)
    val projectId = daemonIcProjectIdOf(projectPath)
    val v1Dir = "${paths.daemonIcDir}/2.3.20/$projectId"
    val v2Dir = "${paths.daemonIcDir}/2.4.0/$projectId"
    val otherProjectDir = "${paths.daemonIcDir}/2.3.20/0123456789abcdef0123456789abcdef"
    ensureDirectoryRecursive(v1Dir)
    ensureDirectoryRecursive(v2Dir)
    ensureDirectoryRecursive(otherProjectDir)
    writeFileAsString("$v1Dir/marker", "x")
    writeFileAsString("$v2Dir/marker", "y")
    writeFileAsString("$otherProjectDir/marker", "z")

    cleanDaemonIcStateForProject(paths, projectPath)

    assertFalse(fileExists(v1Dir), "v1 IC state for this project must be removed")
    assertFalse(fileExists(v2Dir), "v2 IC state for this project must be removed")
    assertTrue(fileExists(otherProjectDir), "other project's IC state must be left intact")
  }

  @Test
  fun noOpWhenIcRootMissing() {
    val paths = KoltPaths(homeDir)

    val result = cleanDaemonIcStateForProject(paths, projectPath)

    assertNull(result.getError())
    assertFalse(fileExists(paths.daemonIcDir))
  }
}

@OptIn(ExperimentalForeignApi::class)
class WipeNativeIcCacheTest {

  private var originalCwd: String = ""
  private var tmpDir: String = ""

  @kotlin.test.BeforeTest
  fun setUp() {
    originalCwd = memScoped {
      val buf = allocArray<ByteVar>(PATH_MAX)
      getcwd(buf, PATH_MAX.toULong())?.toKString() ?: error("getcwd failed")
    }
    tmpDir = createTempDir("kolt-wipe-native-ic-")
    check(chdir(tmpDir) == 0) { "chdir to $tmpDir failed" }
  }

  @AfterTest
  fun tearDown() {
    chdir(originalCwd)
    if (tmpDir.isNotEmpty() && fileExists(tmpDir)) {
      removeDirectoryRecursive(tmpDir)
    }
  }

  private val config = testConfig(name = "wipe-app", target = "linuxX64")

  @Test
  fun wipingDebugLeavesReleaseUntouched() {
    val debugDir = nativeIcCacheDir(config, Profile.Debug)
    val releaseDir = nativeIcCacheDir(config, Profile.Release)
    assertEquals("build/debug/linuxX64/.ic-cache", debugDir)
    assertEquals("build/release/linuxX64/.ic-cache", releaseDir)
    ensureDirectoryRecursive(debugDir)
    ensureDirectoryRecursive(releaseDir)
    writeFileAsString("$debugDir/marker", "debug")
    writeFileAsString("$releaseDir/marker", "release")

    val ok = wipeNativeIcCache(config, Profile.Debug)

    assertTrue(ok, "wipe must report success")
    assertFalse(fileExists(debugDir), "debug IC must be removed")
    assertTrue(fileExists(releaseDir), "release IC must survive a debug wipe")
  }

  @Test
  fun wipingReleaseLeavesDebugUntouched() {
    val debugDir = nativeIcCacheDir(config, Profile.Debug)
    val releaseDir = nativeIcCacheDir(config, Profile.Release)
    ensureDirectoryRecursive(debugDir)
    ensureDirectoryRecursive(releaseDir)
    writeFileAsString("$debugDir/marker", "debug")
    writeFileAsString("$releaseDir/marker", "release")

    val ok = wipeNativeIcCache(config, Profile.Release)

    assertTrue(ok)
    assertTrue(fileExists(debugDir))
    assertFalse(fileExists(releaseDir))
  }

  @Test
  fun wipingNonExistentCacheIsNoOpReturnsTrue() {
    val ok = wipeNativeIcCache(config, Profile.Debug)

    assertTrue(ok, "missing cache must report success")
  }

  private fun createTempDir(prefix: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    buf.usePinned { pinned ->
      val result = mkdtemp(pinned.addressOf(0)) ?: error("mkdtemp failed")
      return result.toKString()
    }
  }
}
