package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltPaths
import kolt.infra.DownloadError
import kolt.infra.ExtractError
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.fileExists
import kolt.infra.listSubdirectories
import kolt.infra.removeDirectoryRecursive
import kolt.infra.sha256Hex
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.writeFileAsString
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class KotlincImageInstallTest {
  private val root = createTestTempDir("kolt_image_install_")
  private val paths = KoltPaths(root)
  private var checksum = sha256Hex("image archive".encodeToByteArray())
  private var missingLibrary = false
  private var interruptedExtraction = false
  private val requests = mutableListOf<String>()

  @AfterTest
  fun cleanup() {
    removeDirectoryRecursive(root)
  }

  private fun deps() =
    KotlincImageInstallDeps(
      download = { url, destination, _ ->
        requests.add(url)
        writeFileAsString(destination, if (url.endsWith(".sha256")) checksum else "image archive")
          .getOrElse { fail("write archive") }
        Ok(Unit)
      },
      extract = { _, destination ->
        for (file in
          listOf(
            "bin/kotlinc-native-image.sh",
            "bin/kotlinc-native-image",
            "lib/compiler.jar",
            "lib/kotlin-stdlib.jar",
          )) {
          if (missingLibrary && file == "lib/compiler.jar") continue
          val path = "$destination/upstream-directory/$file"
          ensureDirectoryRecursive(path.substringBeforeLast('/')).getOrElse { fail("mkdir") }
          writeFileAsString(path, "image content").getOrElse { fail("write image") }
        }
        if (interruptedExtraction) Err(ExtractError.ReadFailed("interrupted extraction"))
        else Ok(Unit)
      },
    )

  @Test
  fun extractedImageIsPublishedAndReusedWithoutAnotherDownload() {
    val expected = paths.kotlincImageBin("2.5.0")
    assertEquals(expected, ensureKotlincImageBin("2.5.0", paths, deps()).get())
    assertTrue(fileExists(expected))
    val firstRequests = requests.toList()
    assertEquals(expected, ensureKotlincImageBin("2.5.0", paths, deps()).get())
    assertEquals(firstRequests, requests)
    assertEquals(
      "https://github.com/JetBrains/kotlin/releases/download/v2.5.0/kotlin-compiler-graalvm-native-image-linux-x86_64-2.5.0.tar.gz",
      requests.first(),
    )
  }

  @Test
  fun interruptedExtractionLeavesNeitherAnInstalledImageNorStagingFiles() {
    interruptedExtraction = true
    assertTrue(ensureKotlincImageBin("2.5.0", paths, deps()).isErr)
    assertTrue(!fileExists(paths.kotlincImagePath("2.5.0")))
    assertEquals(emptyList(), listSubdirectories("${paths.toolchainsDir}/.install").get())
  }

  @Test
  fun checksumMismatchNeverPublishesAnImageAndRemovesStagingFiles() {
    checksum = "0".repeat(64)
    assertTrue(ensureKotlincImageBin("2.5.0", paths, deps()).isErr)
    assertTrue(!fileExists(paths.kotlincImagePath("2.5.0")))
    assertEquals(emptyList(), listSubdirectories("${paths.toolchainsDir}/.install").get())
  }

  @Test
  fun anExtractionMissingItsOwnCompilerLibraryIsNeverPublished() {
    missingLibrary = true
    assertTrue(ensureKotlincImageBin("2.5.0", paths, deps()).isErr)
    assertTrue(!fileExists(paths.kotlincImagePath("2.5.0")))
    assertEquals(emptyList(), listSubdirectories("${paths.toolchainsDir}/.install").get())
  }

  @Test
  fun archiveAndChecksumDownloadFailuresUseReadableMessages() {
    val failures =
      listOf(
        DownloadError.HttpFailed("https://example.test/image", 404) to "HTTP 404",
        DownloadError.NetworkError("https://example.test/image", "offline") to
          "network error downloading",
        DownloadError.WriteFailed("archive") to "could not write",
      )
    for (checksumStep in listOf(false, true)) {
      for ((failure, expected) in failures) {
        val fixture = deps()
        val io =
          KotlincImageInstallDeps(
            download = { url, destination, headers ->
              if (url.endsWith(".sha256") == checksumStep) Err(failure)
              else fixture.download(url, destination, headers)
            }
          )
        val message =
          ensureKotlincImageBin("2.5.0", paths, io).getError()?.message
            ?: fail("expected download failure")
        assertTrue(expected in message, message)
      }
    }
  }
}
