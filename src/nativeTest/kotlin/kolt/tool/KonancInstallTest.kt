package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.config.KOLT_VERSION
import kolt.config.KoltPaths
import kolt.infra.DownloadError
import kolt.infra.OpenFailed
import kolt.infra.Sha256Error
import kolt.infra.listSubdirectories
import kolt.infra.removeDirectoryRecursive
import kolt.infra.sha256Hex
import kolt.infra.testfixture.createTestTempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KonancInstallTest {
  @Test
  fun activeWorkspaceIsNotListedAsAnInstalledKonancVersion() {
    val parent = createTestTempDir("kolt_install_listing_")
    val paths = KoltPaths(parent)
    var requested = false
    try {
      val deps =
        KonancInstallDeps(
          download = { url, _, _ ->
            requested = true
            assertEquals(emptyList(), listSubdirectories("${paths.toolchainsDir}/konanc").get())
            Err(DownloadError.NetworkError(url, "stop after checking workspace visibility"))
          }
        )
      assertTrue(installKonancToolchain("2.5.0", paths, {}, "x86_64", "linux", deps).isErr)
      assertTrue(requested)
    } finally {
      removeDirectoryRecursive(parent)
    }
  }

  @Test
  fun verificationFailuresNeverExtractOrTryAnotherArchive() {
    for (failure in
      listOf(
        "old-checksum-404",
        "old-mismatch",
        "new-mismatch",
        "invalid-metadata",
        "metadata-read",
        "hash",
        "api-404",
        "api-500",
        "api-network",
      )) {
      val fake = KonancInstallFake()
      when (failure) {
        "old-checksum-404" -> fake.responses[fake.oldUrl] = fake.archive
        "old-mismatch" -> {
          fake.responses[fake.oldUrl] = fake.archive
          fake.responses["${fake.oldUrl}.sha256"] = "0".repeat(64).encodeToByteArray()
        }
        "new-mismatch" -> fake.responses[fake.newUrl] = "tampered archive".encodeToByteArray()
        "invalid-metadata" -> fake.responses[fake.metadataUrl] = "{}".encodeToByteArray()
        "metadata-read" -> fake.readFails = true
        "hash" -> fake.hashFails = true
        "api-404" -> fake.responses.remove(fake.metadataUrl)
        "api-500" ->
          fake.downloadErrors[fake.metadataUrl] = DownloadError.HttpFailed(fake.metadataUrl, 500)
        "api-network" ->
          fake.downloadErrors[fake.metadataUrl] =
            DownloadError.NetworkError(fake.metadataUrl, "offline")
      }
      val result = installKonancToolchain("2.5.0", fake.paths, {}, "x86_64", "linux", fake.deps)
      assertTrue(result.isErr, failure)
      assertTrue("extract" !in fake.operations && "move" !in fake.operations, failure)
      assertTrue(fake.files.isEmpty(), failure)
      assertEquals(
        if (failure.startsWith("old-")) listOf(fake.oldUrl, "${fake.oldUrl}.sha256")
        else listOf(fake.oldUrl, fake.newUrl, fake.metadataUrl),
        fake.requests,
        failure,
      )
    }
  }

  @Test
  fun archiveFailuresOtherThan404NeverSelectAnotherName() {
    for (onNewName in listOf(false, true)) {
      for (failure in listOf("403", "429", "500", "network", "write")) {
        val fake = KonancInstallFake()
        val url = if (onNewName) fake.newUrl else fake.oldUrl
        fake.downloadErrors[url] =
          when (failure) {
            "network" -> DownloadError.NetworkError(url, "network unavailable")
            "write" -> DownloadError.WriteFailed("/write-failed")
            else -> DownloadError.HttpFailed(url, failure.toInt())
          }
        val error =
          assertNotNull(
            installKonancToolchain("2.5.0", fake.paths, {}, "x86_64", "linux", fake.deps).getError()
          )
        assertTrue(failure in error.message, error.message)
        assertEquals(
          if (onNewName) listOf(fake.oldUrl, fake.newUrl) else listOf(fake.oldUrl),
          fake.requests,
        )
        assertTrue(fake.operations.isEmpty())
        assertTrue(fake.files.isEmpty())
      }
    }
  }

  @Test
  fun publishedOldArchiveUsesItsOwnChecksumWithoutCallingTheApi() {
    val fake = KonancInstallFake()
    val oldBytes = "different legacy archive bytes".encodeToByteArray()
    fake.responses[fake.oldUrl] = oldBytes
    fake.responses["${fake.oldUrl}.sha256"] =
      "${sha256Hex(oldBytes)}  ${fake.oldName}\n".encodeToByteArray()
    fake.responses[fake.metadataUrl] = "API must not be called".encodeToByteArray()
    val result = installKonancToolchain("2.5.0", fake.paths, {}, "x86_64", "linux", fake.deps)
    assertTrue(result.isOk, result.getError()?.message)
    assertEquals(listOf(fake.oldUrl, "${fake.oldUrl}.sha256"), fake.requests)
    assertTrue(fake.paths.konancBin("2.5.0") in fake.files)
  }

  @Test
  fun missingCompilerIsRejectedBeforePublishingTheDirectory() {
    val fake = KonancInstallFake()
    fake.includeBinary = false
    val result = installKonancToolchain("2.5.0", fake.paths, {}, "x86_64", "linux", fake.deps)
    assertTrue(result.isErr)
    assertEquals(listOf("hash", "extract"), fake.operations)
    assertTrue(fake.files.isEmpty())
  }

  @Test
  fun extractionRequiresExactlyOneActualTopLevelDirectory() {
    for (roots in
      listOf(listOf("different-upstream-layout"), emptyList(), listOf("first", "second"))) {
      val fake = KonancInstallFake()
      fake.roots = roots
      val result = installKonancToolchain("2.5.0", fake.paths, {}, "x86_64", "linux", fake.deps)
      assertEquals(roots.size == 1, result.isOk, result.getError()?.message)
      assertEquals(roots.size == 1, fake.paths.konancBin("2.5.0") in fake.files)
      assertEquals(roots.size == 1, "move" in fake.operations)
      assertTrue(fake.files.keys.none { it.startsWith(fake.workspace) })
    }
  }

  @Test
  fun apiRateLimitAbortsWithoutExtractingOrChangingVerificationSource() {
    for (status in listOf(403, 429)) {
      val fake = KonancInstallFake()
      fake.downloadErrors[fake.metadataUrl] = DownloadError.HttpFailed(fake.metadataUrl, status)
      val error =
        assertNotNull(
          installKonancToolchain("2.5.0", fake.paths, {}, "x86_64", "linux", fake.deps).getError()
        )
      assertTrue("rate limit" in error.message, error.message)
      assertTrue(status.toString() in error.message, error.message)
      assertEquals(listOf(fake.oldUrl, fake.newUrl, fake.metadataUrl), fake.requests)
      assertTrue(fake.operations.isEmpty())
      assertTrue(fake.files.isEmpty())
    }
  }

  @Test
  fun missingBothArchivesNamesBothCandidates() {
    val fake = KonancInstallFake()
    fake.responses.remove(fake.newUrl)
    val error =
      assertNotNull(
        installKonancToolchain("2.5.0", fake.paths, {}, "x86_64", "linux", fake.deps).getError()
      )
    assertTrue(fake.oldName in error.message, error.message)
    assertTrue(fake.newName in error.message, error.message)
    assertEquals(listOf(fake.oldUrl, fake.newUrl), fake.requests)
    assertTrue(fake.operations.isEmpty())
    assertTrue(fake.files.isEmpty())
  }

  @Test
  fun digestRequiresOneExactAssetAndAWellFormedSha256String() {
    val name = "compiler.tar.gz"
    val asset = """{"name":"$name","digest":"sha256:${"a".repeat(64)}"}"""
    val invalid =
      listOf(
        """{"assets":[$asset,$asset]}""",
        """{"assets":[{"name":"$name","digest":"sha1:${"a".repeat(64)}"}]}""",
        """{"assets":[{"name":"$name","digest":"sha256:abc"}]}""",
        """{"assets":[{"name":"$name","digest":"sha256:${"g".repeat(64)}"}]}""",
        """{"assets":[{"name":"$name","digest":null}]}""",
        """{"assets":[{"name":"$name"}]}""",
        """{"assets":[{"name":"other","digest":"sha256:${"a".repeat(64)}"}]}""",
        """{"assets":{}}""",
        "not JSON",
      )
    for (json in invalid) assertTrue(parseKonancDigest(json, name).isErr, json)
  }

  @Test
  fun oldArchive404InstallsVerifiedNewArchiveOnEachHost() {
    for ((os, arch) in listOf("linux" to "x86_64", "macos" to "aarch64", "windows" to "x86_64")) {
      val fake = KonancInstallFake(os, arch)
      val result = installKonancToolchain("2.5.0", fake.paths, {}, arch, os, fake.deps)

      assertTrue(result.isOk, result.getError()?.message)
      assertEquals(listOf(fake.oldUrl, fake.newUrl, fake.metadataUrl), fake.requests)
      assertTrue(fake.files.containsKey(fake.paths.konancBin("2.5.0")))
      assertEquals(listOf("hash", "extract", "move"), fake.operations)
      assertTrue(fake.files.keys.none { it.startsWith(fake.workspace) })
    }
  }
}

private class KonancInstallFake(os: String = "linux", arch: String = "x86_64") {
  val paths = KoltPaths("/memory")
  val workspace = "${paths.toolchainsDir}/.install/install-1"
  private val extension = if (os == "windows") "zip" else "tar.gz"
  val oldName = "kotlin-native-prebuilt-$os-$arch-2.5.0.$extension"
  val newName = "kotlin-native-prebuilt-2.5.0-$os-$arch.$extension"
  val oldUrl = "https://github.com/JetBrains/kotlin/releases/download/v2.5.0/$oldName"
  val newUrl = "https://github.com/JetBrains/kotlin/releases/download/v2.5.0/$newName"
  val metadataUrl = "https://api.github.com/repos/JetBrains/kotlin/releases/tags/v2.5.0"
  val root = "kotlin-native-prebuilt-$os-$arch-2.5.0"
  var roots = listOf(root)
  var includeBinary = true
  var readFails = false
  var hashFails = false
  val archive = "verified compiler archive".encodeToByteArray()
  val hash = sha256Hex(archive)
  val requests = mutableListOf<String>()
  val operations = mutableListOf<String>()
  val files = mutableMapOf<String, ByteArray>()
  val downloadErrors = mutableMapOf<String, DownloadError>()
  val responses =
    mutableMapOf(
      newUrl to archive,
      metadataUrl to
        """{"tag_name":"v2.5.0","assets":[{"name":"$newName","digest":"sha256:$hash"}]}"""
          .encodeToByteArray(),
    )
  val deps =
    KonancInstallDeps(
      exists = { it in files },
      createWorkspace = { Ok(workspace) },
      download = { url, destination, headers ->
        requests.add(url)
        if (url == metadataUrl) assertEquals("kolt/$KOLT_VERSION", headers?.get("User-Agent"))
        val body = responses[url]
        val error = downloadErrors[url]
        if (error != null) Err(error)
        else if (body == null) Err(DownloadError.HttpFailed(url, 404))
        else {
          files[destination] = body
          Ok(Unit)
        }
      },
      read = { path ->
        if (readFails) Err(OpenFailed(path))
        else files[path]?.let { Ok(it.decodeToString()) } ?: Err(OpenFailed(path))
      },
      hash = { path ->
        operations.add("hash")
        if (hashFails) Err(Sha256Error(path)) else Ok(sha256Hex(files.getValue(path)))
      },
      mkdir = { Ok(Unit) },
      extract = { _, destination ->
        operations.add("extract")
        if (includeBinary)
          for (directory in roots) files["$destination/$directory/bin/konanc"] =
            "compiler".encodeToByteArray()
        Ok(Unit)
      },
      directories = { Ok(roots) },
      move = { source, destination ->
        operations.add("move")
        for ((path, bytes) in files.toMap()) {
          if (path.startsWith("$source/")) {
            files[destination + path.removePrefix(source)] = bytes
            files.remove(path)
          }
        }
        0
      },
      remove = { path ->
        files.keys.removeAll { it.startsWith("$path/") }
        Ok(Unit)
      },
    )
}
