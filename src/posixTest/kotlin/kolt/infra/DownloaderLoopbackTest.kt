package kolt.infra

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.testfixture.LoopbackHttpServer
import kolt.infra.testfixture.testTempRoot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.rmdir

// Downloads served from a loopback server, so the default suite does not
// depend on repo1.maven.org (#601).
@OptIn(ExperimentalForeignApi::class)
class DownloaderLoopbackTest {

  private fun withDir(name: String, body: (String) -> Unit) {
    val dir = "$testTempRoot/kolt_dl_loopback_${name}_${currentPid()}"
    cleanDirectory(dir)
    mkdirCompat(dir, 0b111111101u)
    try {
      body(dir)
    } finally {
      cleanDirectory(dir)
      rmdir(dir)
    }
  }

  private fun serve(response: LoopbackHttpServer.Response): LoopbackHttpServer =
    LoopbackHttpServer.start(response).getOrElse { fail("LoopbackHttpServer.start failed: $it") }

  // A successful download lands via temp + rename: the body arrives intact
  // and no `*.tmp.*` sibling is left behind.
  @Test
  fun successfulDownloadWritesBodyAndLeavesNoTempSibling() = withDir("ok") { dir ->
    val destPath = "$dir/maven-metadata.xml"
    serve(LoopbackHttpServer.Response.ok("<artifactId>junit</artifactId>")).use { server ->
      downloadFile("http://127.0.0.1:${server.port}/maven-metadata.xml", destPath).getOrElse {
        fail("download failed: $it")
      }
    }
    assertEquals("<artifactId>junit</artifactId>", readFileAsString(destPath).getOrElse { fail("$it") })
    val temps = listDirEntries(dir).filter { it.contains(".tmp.") }
    assertTrue(temps.isEmpty(), "expected no .tmp.* siblings, found $temps")
  }

  // An HTTP failure leaves an existing destPath untouched and no temp file.
  @Test
  fun httpFailurePreservesDestPathAndLeavesNoTemp() = withDir("404") { dir ->
    val destPath = "$dir/preserved.jar"
    val sentinel = "PRE-EXISTING-CONTENT\n"
    writeFileAsString(destPath, sentinel)
    serve(LoopbackHttpServer.Response.withStatus(404, "Not Found", "")).use { server ->
      val url = "http://127.0.0.1:${server.port}/missing.jar"
      assertEquals(DownloadError.HttpFailed(url, 404), downloadFile(url, destPath).getError())
    }
    assertEquals(sentinel, readFileAsString(destPath).getOrElse { fail("$it") })
    val temps = listDirEntries(dir).filter { it.contains(".tmp.") }
    assertTrue(temps.isEmpty(), "expected no .tmp.* leftover, found $temps")
  }

  // Temps older than 24 h, left by a crashed process, are swept on the next
  // download; a recent temp may belong to a live sibling and stays.
  @Test
  fun staleTempIsSweptOnDownload() = withDir("sweep") { dir ->
    val destPath = "$dir/maven-metadata.xml"
    val staleTemp = "$dir/maven-metadata.xml.tmp.999999"
    val recentTemp = "$dir/maven-metadata.xml.tmp.999998"
    writeFileAsString(staleTemp, "stale-bytes")
    writeFileAsString(recentTemp, "recent-bytes")
    backdateMtime(staleTemp, secondsFromNow = -2L * 24L * 3600L)
    serve(LoopbackHttpServer.Response.ok("body")).use { server ->
      downloadFile("http://127.0.0.1:${server.port}/maven-metadata.xml", destPath).getOrElse {
        fail("download failed: $it")
      }
    }
    assertFalse(fileExists(staleTemp), "stale temp must be swept")
    assertTrue(fileExists(recentTemp), "recent temp must be left alone")
    assertTrue(fileExists(destPath), "destPath must materialise")
  }
}
