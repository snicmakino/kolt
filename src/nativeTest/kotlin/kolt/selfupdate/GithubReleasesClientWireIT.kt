package kolt.selfupdate

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getOrElse
import kolt.infra.downloadFile
import kolt.infra.eprintln
import kolt.infra.testfixture.LoopbackHttpServer
import kolt.selfupdate.testfixture.GithubReleasesFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.remove

// The ONLY test that exercises real libcurl (`::downloadFile`) +
// LoopbackHttpServer (a pthread worker). That state leaks forward and
// deadlocks a later fork()ing test in the single shared test kexe — a
// measured ~2h hang (#444 / #443). It is therefore env-gated
// (KOLT_SELFUPDATE_WIRE_IT=1) so the default `kolt test` skips it, and CI
// runs it by selecting ONLY this class via --ktest_filter so it executes in
// its own process with no forking test present. Do not add a forking test to
// this class or to that filter selection.
@OptIn(ExperimentalForeignApi::class)
class GithubReleasesClientWireIT {

  private var skipNoticePrinted = false

  private fun enabled(): Boolean {
    val on = getenv("KOLT_SELFUPDATE_WIRE_IT")?.toKString() == "1"
    if (!on && !skipNoticePrinted) {
      skipNoticePrinted = true
      eprintln(
        "GithubReleasesClientWireIT: skipped (set KOLT_SELFUPDATE_WIRE_IT=1 to enable; " +
          "run it isolated via --ktest_filter, never alongside a forking test)"
      )
    }
    return on
  }

  private fun tempPath(): String = "/tmp/kolt_gh_releases_wire_it_${getpid()}.json"

  // Real libcurl GET against a loopback server, asserting both halves of the
  // "can actually GET and decode" contract: the JSON round-trips to the tag +
  // both assets, AND the configured User-Agent reaches the wire (GitHub's API
  // 403s requests without a UA, so UA-on-the-wire is integral to a real GET,
  // not a courtesy header). Fakes can verify the decode; only a real socket
  // proves the UA header is actually sent.
  @Test
  fun realLibcurlGetDecodesReleaseAndSendsUserAgent() {
    if (!enabled()) return
    remove(tempPath())
    val json =
      GithubReleasesFixture.releasesLatestJson(
        version = "0.21.0",
        assetBaseUrl = "https://example.test/dl",
      )
    val client =
      GithubReleasesClient(
        downloader = ::downloadFile,
        userAgent = "kolt/9.9.9",
        tempPathFactory = ::tempPath,
      )
    LoopbackHttpServer.start(LoopbackHttpServer.Response.ok(json))
      .getOrElse { fail("LoopbackHttpServer.start failed: $it") }
      .use { server ->
        try {
          val release =
            client.fetchLatest("http://127.0.0.1:${server.port}/releases/latest").get()
              ?: fail("fetchLatest should succeed on a real libcurl GET of valid JSON")
          assertEquals("v0.21.0", release.tagName)
          val tarball = release.assetByName("kolt-0.21.0-linux-x64.tar.gz")
          assertEquals(
            "https://example.test/dl/kolt-0.21.0-linux-x64.tar.gz",
            tarball?.browserDownloadUrl,
            "tarball asset URL must round-trip from the JSON over the wire",
          )
          assertTrue(
            release.assets.any { it.name == "kolt-0.21.0-linux-x64.tar.gz.sha256" },
            "the .sha256 asset must also be present",
          )

          val log = server.awaitAccessLog()
          assertEquals(
            "kolt/9.9.9",
            log.headers.entries
              .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
              ?.value,
            "server access log must capture the exact User-Agent kolt sent",
          )
        } finally {
          remove(tempPath())
        }
      }
  }
}
