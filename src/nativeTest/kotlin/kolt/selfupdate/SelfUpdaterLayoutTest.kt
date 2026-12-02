package kolt.selfupdate

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.removeDirectoryRecursive
import kolt.selfupdate.testfixture.GithubReleasesFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.O_CREAT
import platform.posix.O_WRONLY
import platform.posix.chmod
import platform.posix.close
import platform.posix.geteuid
import platform.posix.getpid
import platform.posix.open
import platform.posix.symlink

@OptIn(ExperimentalForeignApi::class)
class SelfUpdaterLayoutTest {

  private fun tempHome(): String = "/tmp/kolt_selfupdate_layout_${getpid()}"

  private fun touch(path: String) {
    val fd = open(path, O_CREAT or O_WRONLY, 0b111100100u /* 0644 */)
    if (fd < 0) fail("could not create $path")
    close(fd)
  }

  // Layout / platform gates short-circuit before any fetch, so the metadata
  // downloader is never invoked; an in-memory fake keeps the self-update suite
  // entirely free of real libcurl / loopback state (#444).
  private fun releases(): GithubReleasesClient =
    GithubReleasesClient(
      downloader = GithubReleasesFixture.metadataDownloader(""),
      userAgent = "kolt/test",
      tempPathFactory = { "/tmp/kolt_selfupdate_layout_unused_${getpid()}" },
    )

  private fun updater(
    home: String,
    currentVersion: String = "0.20.0",
    canWrite: (String) -> Boolean = { true },
    uname: () -> Pair<String, String> = { "Linux" to "x86_64" },
  ): SelfUpdater =
    SelfUpdater(
      releases = releases(),
      home = home,
      currentVersion = currentVersion,
      canWrite = canWrite,
      uname = uname,
    )

  // The installer layout: ~/.local/bin/kolt is a symlink whose target lives
  // under ~/.local/share/kolt/<ver>/bin/kolt. detectLayout must accept it and
  // hand back the three resolved paths the rest of update() relies on.
  @Test
  fun detectLayoutAcceptsInstallerSymlink() {
    val home = tempHome()
    removeDirectoryRecursive(home)
    try {
      ensureDirectoryRecursive("$home/.local/bin").getOrElse { fail("mkdir bin failed") }
      ensureDirectoryRecursive("$home/.local/share/kolt/0.20.0/bin").getOrElse {
        fail("mkdir share failed")
      }
      val realBin = "$home/.local/share/kolt/0.20.0/bin/kolt"
      touch(realBin)
      val link = "$home/.local/bin/kolt"
      if (symlink(realBin, link) != 0) fail("setup symlink failed")

      val layout =
        updater(home).detectLayout().get() ?: fail("detectLayout should accept installer layout")

      assertEquals("$home/.local/bin/kolt", layout.binSymlink)
      assertEquals("$home/.local/share/kolt/0.20.0", layout.currentInstallDir)
      assertEquals("$home/.local/share/kolt", layout.shareRoot)
    } finally {
      removeDirectoryRecursive(home)
    }
  }

  // A plain regular file at ~/.local/bin/kolt is not the installer layout.
  @Test
  fun detectLayoutRejectsRegularFile() {
    val home = tempHome()
    removeDirectoryRecursive(home)
    try {
      ensureDirectoryRecursive("$home/.local/bin").getOrElse { fail("mkdir bin failed") }
      touch("$home/.local/bin/kolt")

      val err = updater(home).detectLayout().getError() ?: fail("expected Layout error")
      assertIs<SelfUpdateError.Layout>(err)
      assertTrue(
        err.detail.contains("install.sh"),
        "guidance must mention install.sh, got: ${err.detail}",
      )
    } finally {
      removeDirectoryRecursive(home)
    }
  }

  // A dangling symlink (target missing) is not the installer layout.
  @Test
  fun detectLayoutRejectsDanglingSymlink() {
    val home = tempHome()
    removeDirectoryRecursive(home)
    try {
      ensureDirectoryRecursive("$home/.local/bin").getOrElse { fail("mkdir bin failed") }
      val link = "$home/.local/bin/kolt"
      if (symlink("$home/.local/share/kolt/0.20.0/bin/kolt", link) != 0) {
        fail("setup symlink failed")
      }

      val err = updater(home).detectLayout().getError() ?: fail("expected Layout error")
      assertIs<SelfUpdateError.Layout>(err)
    } finally {
      removeDirectoryRecursive(home)
    }
  }

  // A symlink whose target escapes ~/.local/share/kolt/ is not the installer
  // layout — a root-owned /usr/local/bin/kolt-style target must be refused.
  @Test
  fun detectLayoutRejectsTargetOutsideShareRoot() {
    val home = tempHome()
    removeDirectoryRecursive(home)
    try {
      ensureDirectoryRecursive("$home/.local/bin").getOrElse { fail("mkdir bin failed") }
      ensureDirectoryRecursive("$home/elsewhere").getOrElse { fail("mkdir elsewhere failed") }
      val realBin = "$home/elsewhere/kolt"
      touch(realBin)
      val link = "$home/.local/bin/kolt"
      if (symlink(realBin, link) != 0) fail("setup symlink failed")

      val err = updater(home).detectLayout().getError() ?: fail("expected Layout error")
      assertIs<SelfUpdateError.Layout>(err)
      assertTrue(
        err.detectedPath.contains("elsewhere"),
        "error should carry the detected real path, got: ${err.detectedPath}",
      )
    } finally {
      removeDirectoryRecursive(home)
    }
  }

  // verifyWritable refuses when the share root or the bin symlink is not
  // writable by the current user (canWrite seam returns false).
  @Test
  fun verifyWritableRejectsUnwritableShareRoot() {
    val home = tempHome()
    val shareRoot = "$home/.local/share/kolt"
    val layout =
      SelfUpdater.Layout(
        binSymlink = "$home/.local/bin/kolt",
        currentInstallDir = "$shareRoot/0.20.0",
        shareRoot = shareRoot,
      )

    val err =
      updater(home, canWrite = { it != shareRoot }).verifyWritable(layout).getError()
        ?: fail("expected Layout error for unwritable share root")
    assertIs<SelfUpdateError.Layout>(err)
    assertTrue(
      err.detectedPath.contains(shareRoot),
      "error should name the unwritable path, got: ${err.detectedPath}",
    )
  }

  @Test
  fun verifyWritableAcceptsWritableLayout() {
    val home = tempHome()
    val shareRoot = "$home/.local/share/kolt"
    val layout =
      SelfUpdater.Layout(
        binSymlink = "$home/.local/bin/kolt",
        currentInstallDir = "$shareRoot/0.20.0",
        shareRoot = shareRoot,
      )

    val ok = updater(home, canWrite = { true }).verifyWritable(layout)
    assertEquals(Unit, ok.get(), "all-writable layout should pass verifyWritable")
  }

  // The swap is rename(2) inside ~/.local/bin/, so only that directory's
  // write/exec bit matters — never the resolved target binary's mode. A 0555
  // target with a writable ~/.local/bin/ must still pass: if verifyWritable
  // dereferenced the symlink (access(2) on layout.binSymlink) this read-only
  // target would be wrongly refused.
  @Test
  fun verifyWritablePassesWhenTargetBinaryReadOnlyButBinDirWritable() {
    val home = tempHome()
    removeDirectoryRecursive(home)
    try {
      ensureDirectoryRecursive("$home/.local/bin").getOrElse { fail("mkdir bin failed") }
      ensureDirectoryRecursive("$home/.local/share/kolt/0.20.0/bin").getOrElse {
        fail("mkdir share failed")
      }
      val realBin = "$home/.local/share/kolt/0.20.0/bin/kolt"
      touch(realBin)
      chmod(realBin, 0b101101101u) // 0555 — read-only target binary
      val link = "$home/.local/bin/kolt"
      if (symlink(realBin, link) != 0) fail("setup symlink failed")

      val layout =
        SelfUpdater.Layout(
          binSymlink = link,
          currentInstallDir = "$home/.local/share/kolt/0.20.0",
          shareRoot = "$home/.local/share/kolt",
        )

      // Real canWrite (no seam): exercises access(2) symlink dereference.
      val result =
        SelfUpdater(releases = releases(), home = home, currentVersion = "0.20.0")
          .verifyWritable(layout)
      assertNull(
        result.getError(),
        "a read-only target binary must not block the swap; the rename is in " +
          "~/.local/bin/ which is writable",
      )
    } finally {
      chmod("$home/.local/share/kolt/0.20.0/bin/kolt", 0b111101101u) // restore for cleanup
      removeDirectoryRecursive(home)
    }
  }

  // A read-only ~/.local/bin/ (where rename(2) lands) must be refused even
  // when the resolved target binary is writable: if verifyWritable
  // dereferenced the symlink it would wrongly pass the gate and the final
  // rename would fail after a full network + extract.
  @Test
  fun verifyWritableRejectsReadOnlyBinDirEvenWhenTargetWritable() {
    // access(2) grants root write on a 0555 directory, so the read-only
    // precondition cannot be staged under euid 0 (root-run containers).
    if (geteuid() == 0u) {
      println(
        "verifyWritableRejectsReadOnlyBinDirEvenWhenTargetWritable: skipped (running as root)"
      )
      return
    }
    val home = tempHome()
    removeDirectoryRecursive(home)
    try {
      ensureDirectoryRecursive("$home/.local/bin").getOrElse { fail("mkdir bin failed") }
      ensureDirectoryRecursive("$home/.local/share/kolt/0.20.0/bin").getOrElse {
        fail("mkdir share failed")
      }
      val realBin = "$home/.local/share/kolt/0.20.0/bin/kolt"
      touch(realBin) // writable target (0644 from touch)
      val link = "$home/.local/bin/kolt"
      if (symlink(realBin, link) != 0) fail("setup symlink failed")
      chmod("$home/.local/bin", 0b101101101u) // 0555 — read-only bin dir

      val layout =
        SelfUpdater.Layout(
          binSymlink = link,
          currentInstallDir = "$home/.local/share/kolt/0.20.0",
          shareRoot = "$home/.local/share/kolt",
        )

      val err =
        SelfUpdater(releases = releases(), home = home, currentVersion = "0.20.0")
          .verifyWritable(layout)
          .getError() ?: fail("expected Layout error for a read-only ~/.local/bin")
      assertIs<SelfUpdateError.Layout>(err)
      assertTrue(
        err.detectedPath.contains("$home/.local/bin"),
        "error should name the unwritable bin directory, got: ${err.detectedPath}",
      )
    } finally {
      chmod("$home/.local/bin", 0b111101101u) // restore for cleanup
      removeDirectoryRecursive(home)
    }
  }

  // Platform gate: unsupported sysname or architecture yields Platform error;
  // supported Linux and macOS targets return the release platform label.
  @Test
  fun ensureSupportedPlatformRejectsUnsupportedSysname() {
    val err =
      updater(tempHome(), uname = { "Windows" to "x86_64" }).ensureSupportedPlatform().getError()
        ?: fail("expected Platform error on an unsupported sysname")
    assertIs<SelfUpdateError.Platform>(err)
    assertEquals("Windows", err.sysname)
    assertEquals("x86_64", err.machine)
  }

  @Test
  fun ensureSupportedPlatformRejectsUnsupportedArch() {
    val err =
      updater(tempHome(), uname = { "Linux" to "mips" }).ensureSupportedPlatform().getError()
        ?: fail("expected Platform error on unsupported Linux arch")
    assertIs<SelfUpdateError.Platform>(err)
    assertEquals("mips", err.machine)
  }

  @Test
  fun ensureSupportedPlatformReturnsLinuxX64ForX86_64() {
    val ok = updater(tempHome(), uname = { "Linux" to "x86_64" }).ensureSupportedPlatform()
    assertEquals("linux-x64", ok.get(), "Linux/x86_64 must return linux-x64 platform")
  }

  @Test
  fun ensureSupportedPlatformReturnsLinuxX64ForAmd64() {
    val ok = updater(tempHome(), uname = { "Linux" to "amd64" }).ensureSupportedPlatform()
    assertEquals("linux-x64", ok.get(), "Linux/amd64 must return linux-x64 platform")
  }

  @Test
  fun ensureSupportedPlatformReturnsLinuxArm64ForAarch64() {
    val ok = updater(tempHome(), uname = { "Linux" to "aarch64" }).ensureSupportedPlatform()
    assertEquals("linux-arm64", ok.get(), "Linux/aarch64 must return linux-arm64 platform")
  }

  @Test
  fun ensureSupportedPlatformReturnsMacosArm64ForDarwinArm64() {
    val ok = updater(tempHome(), uname = { "Darwin" to "arm64" }).ensureSupportedPlatform()
    assertEquals("macos-arm64", ok.get(), "Darwin/arm64 must return macos-arm64 platform")
  }

  @Test
  fun ensureSupportedPlatformReturnsMacosX64ForDarwinX86_64() {
    val ok = updater(tempHome(), uname = { "Darwin" to "x86_64" }).ensureSupportedPlatform()
    assertEquals("macos-x64", ok.get(), "Darwin/x86_64 must return macos-x64 platform")
  }
}
