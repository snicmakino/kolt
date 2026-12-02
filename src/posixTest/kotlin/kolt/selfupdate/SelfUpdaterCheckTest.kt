package kolt.selfupdate

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.fileExists
import kolt.infra.removeDirectoryRecursive
import kolt.selfupdate.testfixture.GithubReleasesFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.getpid
import platform.posix.remove

@OptIn(ExperimentalForeignApi::class)
class SelfUpdaterCheckTest {

  private fun tempPath(): String = "/tmp/kolt_selfupdate_check_${getpid()}.json"

  private fun tempHome(): String = "/tmp/kolt_selfupdate_check_home_${getpid()}"

  private fun releasesClient(downloader: Downloader): GithubReleasesClient =
    GithubReleasesClient(
      downloader = downloader,
      userAgent = "kolt/test",
      tempPathFactory = ::tempPath,
    )

  private fun updater(
    downloader: Downloader,
    home: String = tempHome(),
    currentVersion: String = "0.20.0",
    uname: () -> Pair<String, String> = { "Linux" to "x86_64" },
    out: (String) -> Unit = {},
  ): SelfUpdater =
    SelfUpdater(
      releases = releasesClient(downloader),
      home = home,
      currentVersion = currentVersion,
      uname = uname,
      out = out,
      releasesUrl = "https://example.test/releases/latest",
    )

  // Req 2.3: latest > current resolves to UpdateAvailable carrying both the
  // running version and the newer release version.
  @Test
  fun latestNewerThanCurrentIsUpdateAvailable() {
    remove(tempPath())
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.21.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      val outcome =
        updater(GithubReleasesFixture.metadataDownloader(json), currentVersion = "0.20.0")
          .check()
          .get() ?: fail("check should succeed when a newer release exists")
      val available = assertIs<CheckOutcome.UpdateAvailable>(outcome)
      assertEquals("0.20.0", available.current)
      assertEquals("0.21.0", available.latest)
    } finally {
      remove(tempPath())
    }
  }

  // Req 2.4: latest == current resolves to AlreadyLatest (no update offered
  // for an exact version match).
  @Test
  fun latestEqualToCurrentIsAlreadyLatest() {
    remove(tempPath())
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.20.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      val outcome =
        updater(GithubReleasesFixture.metadataDownloader(json), currentVersion = "0.20.0")
          .check()
          .get() ?: fail("check should succeed when current equals latest")
      val latest = assertIs<CheckOutcome.AlreadyLatest>(outcome)
      assertEquals("0.20.0", latest.current)
    } finally {
      remove(tempPath())
    }
  }

  // Req 2.4: a current build that is newer than the published release (e.g. a
  // dev build ahead of the latest tag) is still AlreadyLatest, not a downgrade
  // offer.
  @Test
  fun currentNewerThanLatestIsAlreadyLatest() {
    remove(tempPath())
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.20.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      val outcome =
        updater(GithubReleasesFixture.metadataDownloader(json), currentVersion = "0.21.0")
          .check()
          .get() ?: fail("check should succeed when current is ahead of latest")
      val latest = assertIs<CheckOutcome.AlreadyLatest>(outcome)
      assertEquals("0.21.0", latest.current)
    } finally {
      remove(tempPath())
    }
  }

  // Req 6.1 / 6.2: a non-Linux platform short-circuits to Platform BEFORE any
  // metadata fetch. fetchLatest's first action is the metadata downloader call,
  // so a downloader that fails on invocation is a faithful, stronger probe than
  // the old loopback access-log heuristic: the gate must reject before the
  // downloader is ever touched.
  @Test
  fun unsupportedPlatformShortCircuitsBeforeFetch() {
    remove(tempPath())
    try {
      val error =
        updater(
            Downloader { _, _, _ ->
              fail("platform gate must reject before fetchLatest touches the metadata downloader")
            },
            uname = { "Windows" to "x86_64" },
          )
          .check()
          .getError() ?: fail("check must fail on an unsupported platform")
      val platform = assertIs<SelfUpdateError.Platform>(error)
      assertEquals("Windows", platform.sysname)
      assertEquals("x86_64", platform.machine)
    } finally {
      remove(tempPath())
    }
  }

  // Arm64 Linux and arm64 macOS are supported platforms; the gate must pass
  // and check must return a version-comparison outcome, not a Platform error.
  @Test
  fun linuxArm64PassesPlatformGate() {
    remove(tempPath())
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.21.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      val result =
        updater(GithubReleasesFixture.metadataDownloader(json), uname = { "Linux" to "aarch64" })
          .check()
      val error = result.getError()
      assertFalse(
        error is SelfUpdateError.Platform,
        "linuxArm64 (aarch64) must pass the platform gate, got: $error",
      )
    } finally {
      remove(tempPath())
    }
  }

  @Test
  fun macosArm64PassesPlatformGate() {
    remove(tempPath())
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.21.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      val result =
        updater(GithubReleasesFixture.metadataDownloader(json), uname = { "Darwin" to "arm64" })
          .check()
      val error = result.getError()
      assertFalse(
        error is SelfUpdateError.Platform,
        "macosArm64 (Darwin/arm64) must pass the platform gate, got: $error",
      )
    } finally {
      remove(tempPath())
    }
  }

  // Req 5.1: --check has no layout gate. Even with no installer symlink under
  // HOME at all, check still answers a version comparison result.
  @Test
  fun installerLayoutMismatchIsIrrelevantToCheck() {
    remove(tempPath())
    val home = tempHome()
    removeDirectoryRecursive(home)
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.21.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      val outcome =
        updater(
            GithubReleasesFixture.metadataDownloader(json),
            home = home,
            currentVersion = "0.20.0",
          )
          .check()
          .get() ?: fail("check must not depend on installer layout")
      assertIs<CheckOutcome.UpdateAvailable>(outcome)
    } finally {
      remove(tempPath())
      removeDirectoryRecursive(home)
    }
  }

  // Req 2.5: --check performs zero install-layout filesystem writes. No
  // staging dir, no share root, no bin symlink dir is created under HOME, and
  // the only side effect on `out` is whatever the caller chooses to print.
  @Test
  fun checkPerformsNoInstallLayoutWrites() {
    remove(tempPath())
    val home = tempHome()
    removeDirectoryRecursive(home)
    val captured = mutableListOf<String>()
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.21.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      updater(
          GithubReleasesFixture.metadataDownloader(json),
          home = home,
          currentVersion = "0.20.0",
          out = { captured.add(it) },
        )
        .check()
        .get() ?: fail("check should succeed")

      assertFalse(fileExists("$home/.local/share/kolt"), "check must not create the share root")
      assertFalse(
        fileExists("$home/.local/bin/kolt"),
        "check must not create or touch the bin symlink",
      )
      assertFalse(
        fileExists("$home/.local/share/kolt/.staging-${getpid()}"),
        "check must not create a staging dir",
      )
      assertEquals(
        emptyList(),
        captured,
        "check itself must not print; formatting is the caller's job",
      )
    } finally {
      remove(tempPath())
      removeDirectoryRecursive(home)
    }
  }
}
