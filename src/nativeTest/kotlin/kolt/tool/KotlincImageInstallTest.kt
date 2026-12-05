package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.concurrency.LockError
import kolt.config.KoltPaths
import kolt.infra.DownloadError
import kolt.infra.ExtractError
import kolt.infra.OpenFailed
import kolt.infra.RemoveFailed
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.fileExists
import kolt.infra.listSubdirectories
import kolt.infra.readFileAsString
import kolt.infra.removeDirectoryRecursive
import kolt.infra.renameReplacing
import kolt.infra.sha256Hex
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.writeFileAsString
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
  fun failureRecordsStayOutsidePortableToolchainsAndCaches() {
    assertTrue(
      ensureKotlincImageBin(
          "2.5.0",
          paths,
          KotlincImageInstallDeps(
            download = { url, _, _ -> Err(DownloadError.NetworkError(url, "offline")) }
          ),
        )
        .isErr
    )
    assertFalse(fileExists("${paths.toolchainsDir}/kotlinc-native-image/2.5.0.failed"))
    assertEquals(
      "1\n2.5.0\n",
      readFileAsString("$root/.kolt/state/kotlinc-native-image/2.5.0.failed").get(),
    )
    assertFalse(fileExists(paths.cacheBase))
  }

  @Test
  fun corruptOrUnreadableRecordsWarnAndAllowProvisioning() {
    for (unreadable in listOf(false, true)) {
      val paths = KoltPaths("$root/$unreadable")
      val marker = paths.kotlincImageFailurePath("2.5.0")
      assertTrue(ensureDirectoryRecursive(marker.substringBeforeLast('/')).isOk)
      assertTrue(writeFileAsString(marker, if (unreadable) "1\n2.5.0\n" else "broken").isOk)
      val fixture = deps()
      val warnings = mutableListOf<String>()
      val io =
        KotlincImageInstallDeps(
          download = fixture.download,
          extract = fixture.extract,
          read = { path ->
            if (unreadable && path == marker) Err(OpenFailed(path)) else fixture.read(path)
          },
        )
      assertEquals(
        paths.kotlincImageBin("2.5.0"),
        ensureKotlincImageBin("2.5.0", paths, io, warningSink = warnings::add).get(),
      )
      assertEquals(1, warnings.size)
      assertTrue("failure record; ignoring it" in warnings.single())
    }
    assertEquals(4, requests.size)
  }

  @Test
  fun aCompleteImageBypassesARecordWithoutClearingItOnAutomaticSelection() {
    assertTrue(
      ensureDirectoryRecursive(paths.kotlincImagePath("2.5.0").substringBeforeLast('/')).isOk
    )
    val marker = paths.kotlincImageFailurePath("2.5.0")
    assertTrue(ensureDirectoryRecursive(marker.substringBeforeLast('/')).isOk)
    assertTrue(writeFileAsString(marker, "1\n2.5.0\n").isOk)
    deps().extract("unused", "$root/complete").getOrElse { fail("stage image") }
    assertEquals(
      0,
      renameReplacing("$root/complete/upstream-directory", paths.kotlincImagePath("2.5.0")),
    )
    val noProvision =
      KotlincImageInstallDeps(
        download = { _, _, _ -> fail("complete image must not download") },
        read = { _ -> fail("complete image must win before reading a record") },
      )
    assertEquals(
      paths.kotlincImageBin("2.5.0"),
      ensureKotlincImageBin("2.5.0", paths, noProvision).get(),
    )
    assertTrue(fileExists(marker))
  }

  @Test
  fun aConcurrentCompleteImageWinsOverAFailedRetryAndClearsTheRecord() {
    val marker = paths.kotlincImageFailurePath("2.5.0")
    assertTrue(
      ensureKotlincImageBin(
          "2.5.0",
          paths,
          KotlincImageInstallDeps(
            download = { url, _, _ -> Err(DownloadError.NetworkError(url, "offline")) }
          ),
        )
        .isErr
    )
    val fixture = deps()
    val warnings = mutableListOf<String>()
    val retry =
      KotlincImageInstallDeps(
        download = { url, _, _ ->
          assertTrue(fileExists(marker))
          fixture.extract("unused", "$root/concurrent").getOrElse { fail("stage concurrent image") }
          assertEquals(
            0,
            renameReplacing("$root/concurrent/upstream-directory", paths.kotlincImagePath("2.5.0")),
          )
          Err(DownloadError.NetworkError(url, "offline"))
        },
        write = { _, _ -> fail("a complete image must win before recording a failure") },
      )
    assertEquals(
      paths.kotlincImageBin("2.5.0"),
      ensureKotlincImageBin("2.5.0", paths, retry, warningSink = warnings::add, retryFailed = true)
        .get(),
    )
    assertFalse(fileExists(marker))
    assertTrue(warnings.isEmpty())
  }

  @Test
  fun checksumFailureIsRememberedWithoutKeepingTheErrorOrArchive() {
    checksum = "0".repeat(64)
    assertTrue(ensureKotlincImageBin("2.5.0", paths, deps()).isErr)
    assertEquals("1\n2.5.0\n", readFileAsString(paths.kotlincImageFailurePath("2.5.0")).get())
    val noDownload =
      KotlincImageInstallDeps(
        download = { _, _, _ -> fail("checksum failure must suppress downloads") }
      )
    assertTrue(ensureKotlincImageBin("2.5.0", paths, noDownload).isErr)
    assertFalse(fileExists(paths.kotlincImagePath("2.5.0")))
    assertEquals(emptyList(), listSubdirectories("${paths.toolchainsDir}/.install").get())
    assertEquals(
      emptyList(),
      listSubdirectories("${paths.toolchainsDir}/kotlinc-native-image").get(),
    )
  }

  @Test
  fun explicitRetryKeepsTheRecordUntilTheImageIsPublished() {
    val marker = paths.kotlincImageFailurePath("2.5.0")
    assertTrue(
      ensureKotlincImageBin(
          "2.5.0",
          paths,
          KotlincImageInstallDeps(
            download = { url, _, _ -> Err(DownloadError.NetworkError(url, "offline")) }
          ),
        )
        .isErr
    )
    val fixture = deps()
    val retry =
      KotlincImageInstallDeps(
        download = { url, destination, headers ->
          assertTrue(fileExists(marker), "the old failure stays during retry")
          fixture.download(url, destination, headers)
        },
        extract = fixture.extract,
      )
    assertEquals(
      paths.kotlincImageBin("2.5.0"),
      ensureKotlincImageBin("2.5.0", paths, retry, retryFailed = true).get(),
    )
    assertFalse(fileExists(marker))
  }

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
      for ((index, failureAndExpected) in failures.withIndex()) {
        val (failure, expected) = failureAndExpected
        val paths = KoltPaths("$root/$checksumStep/$index")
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

  @Test
  fun aNewInstallationReportsProgressBeforeBlockingIoAndAReusedImageIsQuiet() {
    val events = mutableListOf<String>()
    val fixture = deps()
    val io =
      KotlincImageInstallDeps(
        download = { url, destination, headers ->
          events.add("download")
          fixture.download(url, destination, headers)
        },
        extract = { archive, destination ->
          events.add("extract")
          fixture.extract(archive, destination)
        },
      )
    assertTrue(ensureKotlincImageBin("2.5.0", paths, io, progressSink = events::add).isOk)
    assertEquals("downloading native image 2.5.0...", events.first())
    assertTrue(
      events.indexOf("extracting native image 2.5.0...") in 0 until events.indexOf("extract")
    )
    assertEquals(
      "installed native image 2.5.0 at ${paths.kotlincImagePath("2.5.0")}",
      events.last(),
    )
    events.clear()
    assertTrue(ensureKotlincImageBin("2.5.0", paths, io, progressSink = events::add).isOk)
    assertTrue(events.isEmpty())
  }

  @Test
  fun cleanupFailureWarnsWithoutDiscardingAnInstalledCompiler() {
    val warnings = mutableListOf<String>()
    val fixture = deps()
    val io =
      KotlincImageInstallDeps(
        download = fixture.download,
        extract = fixture.extract,
        remove = { Err(RemoveFailed(it)) },
      )
    val result = ensureKotlincImageBin("2.5.0", paths, io, warningSink = warnings::add)
    assertEquals(paths.kotlincImageBin("2.5.0"), result.get())
    assertEquals(1, warnings.size)
    assertTrue("could not remove temp directory" in warnings.single())
  }

  @Test
  fun incompleteDestinationsAreReplacedWithoutDamagingCompleteInstallations() {
    for (scenario in
      listOf(
        "replace",
        "lockFailure",
        "quarantineFailure",
        "publishFailure",
        "completedWhileStaging",
      )) {
      val paths = KoltPaths("$root/$scenario")
      val destination = paths.kotlincImagePath("2.5.0")
      if (fileExists(destination))
        removeDirectoryRecursive(destination).getOrElse { fail("reset fixture") }
      ensureDirectoryRecursive("$destination/bin").getOrElse { fail("mkdir incomplete install") }
      writeFileAsString(paths.kotlincImageBin("2.5.0"), "incomplete launcher").getOrElse {
        fail("write incomplete install")
      }
      writeFileAsString("$destination/obsolete", "old contents").getOrElse { fail("write marker") }
      val fixture = deps()
      var locked = false
      var moves = 0
      val io =
        KotlincImageInstallDeps(
          download = fixture.download,
          extract = fixture.extract,
          lock = {
            if (scenario == "lockFailure") Err(LockError.IoError(5, "lock unavailable"))
            else {
              locked = true
              if (scenario == "completedWhileStaging") {
                fixture.extract("unused", "$root/concurrent").getOrElse {
                  fail("stage concurrent install")
                }
                removeDirectoryRecursive(destination).getOrElse { fail("replace fixture") }
                assertEquals(0, renameReplacing("$root/concurrent/upstream-directory", destination))
                writeFileAsString("$destination/preserved", "complete install").getOrElse {
                  fail("write marker")
                }
              }
              Ok(
                object : AutoCloseable {
                  override fun close() {
                    locked = false
                  }
                }
              )
            }
          },
          move = { from, to ->
            assertTrue(locked, "publication must hold the shared toolchain lock")
            moves++
            if (
              (scenario == "quarantineFailure" && from == destination) ||
                (scenario == "publishFailure" && to == destination)
            )
              -1
            else renameReplacing(from, to)
          },
        )
      val result = ensureKotlincImageBin("2.5.0", paths, io)
      assertFalse(locked, "lock released: $scenario")
      if (scenario.endsWith("Failure")) {
        assertTrue(result.isErr, scenario)
        assertFalse(completeKotlincImage(destination), scenario)
        if (scenario == "publishFailure") assertFalse(fileExists(destination))
      } else {
        assertEquals(paths.kotlincImageBin("2.5.0"), result.get(), scenario)
        assertTrue(completeKotlincImage(destination), scenario)
        assertFalse(fileExists("$destination/obsolete"), scenario)
        if (scenario == "completedWhileStaging") {
          assertEquals(0, moves)
          assertTrue(fileExists("$destination/preserved"))
        }
        requests.clear()
        assertEquals(result, ensureKotlincImageBin("2.5.0", paths, io))
        assertTrue(requests.isEmpty(), "complete installs are reused")
      }
      assertEquals(emptyList(), listSubdirectories("${paths.toolchainsDir}/.install").get())
    }
  }
}
