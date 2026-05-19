package kolt.selfupdate

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.selfupdate.testfixture.GithubReleasesFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.getpid
import platform.posix.remove

// Transport is the in-memory fake metadata Downloader (NOT libcurl /
// LoopbackHttpServer): these tests pin the seam essence — JSON decode, tag
// validation, asset resolution — none of which needs a real wire. The single
// real-libcurl GET+decode contract lives, isolated and env-gated, in
// GithubReleasesClientWireIT so its libcurl/pthread state never leaks into a
// later forking test (#444 / #443).
@OptIn(ExperimentalForeignApi::class)
class GithubReleasesClientTest {

  private fun tempPath(): String = "/tmp/kolt_gh_releases_test_${getpid()}.json"

  private fun client(json: String): GithubReleasesClient =
    GithubReleasesClient(
      downloader = GithubReleasesFixture.metadataDownloader(json),
      userAgent = "kolt/9.9.9",
      tempPathFactory = ::tempPath,
    )

  // Req 2.1 / 4.1: a well-formed releases/latest body decodes into the
  // expected tag and both assets with their browser_download_url.
  @Test
  fun fetchLatestDecodesTagAndAssets() {
    remove(tempPath())
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.21.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      val release =
        client(json).fetchLatest("https://example.test/releases/latest").get()
          ?: fail("fetchLatest should succeed on valid JSON")
      assertEquals("v0.21.0", release.tagName)
      val tarball = release.assetByName("kolt-0.21.0-linux-x64.tar.gz")
      assertEquals(
        "https://example.test/dl/kolt-0.21.0-linux-x64.tar.gz",
        tarball?.browserDownloadUrl,
        "tarball asset URL must round-trip from the JSON",
      )
      assertTrue(
        release.assets.any { it.name == "kolt-0.21.0-linux-x64.tar.gz.sha256" },
        "the .sha256 asset must also be present",
      )
    } finally {
      remove(tempPath())
    }
  }

  // Req 7.1: a syntactically broken / tag_name-less body is a metadata
  // failure, distinguishable from a network failure.
  @Test
  fun malformedBodyIsMetadataError() {
    remove(tempPath())
    try {
      val error =
        client("""{ "not_a_release": true }""")
          .fetchLatest("https://example.test/releases/latest")
          .getError() ?: fail("fetchLatest must fail when tag_name is absent")
      assertIs<SelfUpdateError.Metadata>(error)
    } finally {
      remove(tempPath())
    }
  }

  // Req 2.1: tag validation accepts exactly vX.Y.Z and strips the leading v.
  @Test
  fun validateTagAcceptsSemverAndStripsV() {
    assertEquals("1.2.3", client("").validateTag("v1.2.3").get())
  }

  // Req 2.1 / 7.1: non-vX.Y.Z tags (prerelease suffix, missing v, extra
  // component) are metadata failures, not silently accepted.
  @Test
  fun validateTagRejectsNonSemver() {
    val client = client("")
    for (bad in listOf("1.2.3", "v1.2", "v1.2.3.4", "v1.2.3-rc1", "vX.Y.Z", "")) {
      val error = client.validateTag(bad).getError() ?: fail("'$bad' must be rejected")
      assertIs<SelfUpdateError.Metadata>(error)
    }
  }

  // Req 4.4 / 7.2: an asset that the release does not publish surfaces as
  // SelfUpdateError.Asset carrying the missing asset's name.
  @Test
  fun missingAssetIsAssetErrorCarryingName() {
    remove(tempPath())
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.21.0",
        assetBaseUrl = "https://example.test/dl",
      )
    try {
      val client = client(json)
      val release =
        client.fetchLatest("https://example.test/releases/latest").get()
          ?: fail("fetchLatest should succeed")
      assertNull(
        release.assetByName("kolt-9.9.9-linux-x64.tar.gz"),
        "an absent asset must not be found by assetByName",
      )
      val error =
        client.assetUrl(release, "kolt-9.9.9-linux-x64.tar.gz").getError()
          ?: fail("resolving an absent asset must fail")
      val asset = assertIs<SelfUpdateError.Asset>(error)
      assertEquals("kolt-9.9.9-linux-x64.tar.gz", asset.name)
    } finally {
      remove(tempPath())
    }
  }
}
