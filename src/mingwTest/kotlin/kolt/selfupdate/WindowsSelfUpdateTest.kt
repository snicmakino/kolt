package kolt.selfupdate

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import kolt.infra.DownloadError
import kolt.infra.ZipEntry
import kolt.infra.computeSha256
import kolt.infra.copyFile
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.fileExists
import kolt.infra.readFileAsString
import kolt.infra.removeDirectoryRecursive
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.writeFileAsString
import kolt.infra.writeStoredZip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WindowsSelfUpdateTest {
  @Test
  fun switchesVersionWithoutReplacingTheRunningExecutable() {
    val home = createTestTempDir("kolt-windows-update-")
    try {
      val share = "$home/.local/share/kolt"
      val running = "$share/1.0.0/bin/kolt.exe"
      assertTrue(ensureDirectoryRecursive("$share/1.0.0/bin").isOk)
      assertTrue(writeFileAsString(running, "old").isOk)
      assertTrue(writeFileAsString("$share/1.0.0/VERSION", "1.0.0").isOk)
      assertTrue(writeFileAsString("$share/current", "1.0.0\r\n").isOk)
      val assetName = "kolt-1.1.0-windows-x64.tar.gz"
      val payload = "kolt-1.1.0-windows-x64"
      val archive = "$home/$assetName"
      assertTrue(
        writeStoredZip(
            archive,
            listOf(
              ZipEntry("$payload/VERSION", "1.1.0".encodeToByteArray()),
              ZipEntry("$payload/bin/kolt.exe", "new".encodeToByteArray()),
            ),
          )
          .isOk
      )
      val checksum = assertNotNull(computeSha256(archive).get())
      val downloader = Downloader { url, dest, _ ->
        val success =
          when (url) {
            "metadata" ->
              writeFileAsString(
                  dest,
                  """
                  {"tag_name":"v1.1.0","assets":[
                  {"name":"$assetName","browser_download_url":"archive"},
                  {"name":"$assetName.sha256","browser_download_url":"checksum"}]}
                """
                    .trimIndent(),
                )
                .isOk
            "archive" -> copyFile(archive, dest).isOk
            "checksum" -> writeFileAsString(dest, "$checksum  $assetName").isOk
            else -> false
          }
        if (success) Ok(Unit) else Err(DownloadError.WriteFailed(dest))
      }
      val updater =
        SelfUpdater(
          releases = GithubReleasesClient(downloader, "test", { "$home/metadata.json" }),
          home = home,
          currentVersion = "1.0.0",
          readSelfExe = { Ok(running) },
          downloader = downloader,
          releasesUrl = "metadata",
        )
      assertEquals(UpdateOutcome.Switched("1.0.0", "1.1.0"), updater.update().get())
      assertEquals("1.1.0", readFileAsString("$share/current").get()?.trim())
      assertEquals("new", readFileAsString("$share/1.1.0/bin/kolt.exe").get())
      assertTrue(fileExists(running))
    } finally {
      removeDirectoryRecursive(home)
    }
  }
}
