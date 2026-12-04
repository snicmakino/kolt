package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.config.KOLT_VERSION
import kolt.config.KoltPaths
import kolt.infra.*
import kotlinx.serialization.json.*

internal data class ToolchainError(val message: String)

// Konan's host detection returns "macos" / "x86_64", but Adoptium's URL
// scheme uses "mac" / "x64". The two mappers are split out for testability.
internal fun jdkOsForAdoptium(konancOs: String): String =
  when (konancOs) {
    "macos" -> "mac"
    "windows" -> "windows"
    else -> "linux"
  }

internal fun jdkArchForAdoptium(konancArch: String): String =
  if (konancArch == "aarch64") "aarch64" else "x64"

internal fun jdkHostOs(): String = jdkOsForAdoptium(konancHostOs())

internal fun jdkHostArch(): String = jdkArchForAdoptium(konancHostArch())

internal fun jdkDownloadUrl(
  version: String,
  arch: String = jdkHostArch(),
  os: String = jdkHostOs(),
): String =
  "https://api.adoptium.net/v3/binary/latest/$version/ga/$os/$arch/jdk/hotspot/normal/eclipse"

internal fun jdkMetadataUrl(
  version: String,
  arch: String = jdkHostArch(),
  os: String = jdkHostOs(),
): String =
  "https://api.adoptium.net/v3/assets/latest/$version/hotspot?architecture=$arch&image_type=jdk&os=$os&vendor=eclipse"

internal fun parseJdkChecksum(json: String): String? =
  try {
    Json.parseToJsonElement(json)
      .jsonArray
      .firstOrNull()
      ?.jsonObject
      ?.get("binary")
      ?.jsonObject
      ?.get("package")
      ?.jsonObject
      ?.get("checksum")
      ?.jsonPrimitive
      ?.content
  } catch (_: Exception) {
    null
  }

internal fun resolveJavaBinPath(version: String, paths: KoltPaths): String? {
  val binPath = paths.javaBin(version)
  return if (fileExists(binPath)) binPath else null
}

internal fun resolveJarBinPath(version: String, paths: KoltPaths): String? {
  val binPath = paths.jarBin(version)
  return if (fileExists(binPath)) binPath else null
}

internal fun formatDownloadError(
  tool: String,
  version: String,
  writePath: String,
  err: DownloadError,
): String =
  when (err) {
    is DownloadError.HttpFailed -> "failed to download $tool $version (HTTP ${err.statusCode})"
    is DownloadError.WriteFailed -> "could not write $writePath"
    is DownloadError.NetworkError -> "network error downloading $tool $version: ${err.message}"
  }

private fun formatExtractError(error: ExtractError, tool: String, version: String): ToolchainError =
  ToolchainError("could not extract $tool $version: ${error.message}")

internal fun installJdkToolchain(
  version: String,
  paths: KoltPaths,
  progressSink: (String) -> Unit = ::println,
): Result<Unit, ToolchainError> {
  val finalPath = paths.jdkPath(version)
  val javaBinPath = paths.javaBin(version)

  if (fileExists(javaBinPath)) {
    progressSink("jdk $version is already installed at $finalPath")
    return Ok(Unit)
  }

  val jdkBaseDir = "${paths.toolchainsDir}/jdk"
  ensureDirectoryRecursive(jdkBaseDir).getOrElse { error ->
    return Err(ToolchainError("could not create directory ${error.path}"))
  }

  val extension = if (isWindowsHost) "zip" else "tar.gz"
  val tarPath = "$jdkBaseDir/$version.$extension"
  val metadataPath = "$jdkBaseDir/$version.metadata.json"
  val extractTempDir = "$jdkBaseDir/${version}_extract"

  progressSink("downloading jdk $version...")
  downloadFile(jdkDownloadUrl(version), tarPath).getOrElse { error ->
    return Err(ToolchainError(formatDownloadError("jdk", version, tarPath, error)))
  }

  downloadFile(jdkMetadataUrl(version), metadataPath).getOrElse { error ->
    deleteFile(tarPath)
    val msg =
      when (error) {
        is DownloadError.HttpFailed ->
          "failed to download metadata for jdk $version (HTTP ${error.statusCode})"
        is DownloadError.WriteFailed -> "could not write $metadataPath"
        is DownloadError.NetworkError -> "network error downloading metadata: ${error.message}"
      }
    return Err(ToolchainError(msg))
  }

  val metadataContent =
    readFileAsString(metadataPath).getOrElse { error ->
      deleteFile(tarPath)
      deleteFile(metadataPath)
      return Err(ToolchainError("could not read ${error.path}"))
    }
  val expectedHash = parseJdkChecksum(metadataContent)
  deleteFile(metadataPath)

  if (expectedHash == null) {
    deleteFile(tarPath)
    return Err(ToolchainError("could not parse checksum from jdk $version metadata"))
  }

  val actualHash =
    computeSha256(tarPath).getOrElse { _ ->
      deleteFile(tarPath)
      return Err(ToolchainError("could not compute sha256 for $tarPath"))
    }

  if (actualHash != expectedHash) {
    deleteFile(tarPath)
    return Err(
      ToolchainError("sha256 mismatch for jdk $version (expected $expectedHash, got $actualHash)")
    )
  }

  ensureDirectoryRecursive(extractTempDir).getOrElse { error ->
    deleteFile(tarPath)
    return Err(ToolchainError("could not create directory ${error.path}"))
  }

  progressSink("extracting jdk $version...")
  extractArchive(tarPath, extractTempDir).getOrElse { error ->
    deleteFile(tarPath)
    removeDirectoryRecursive(extractTempDir).getOrElse { e ->
      eprintln("warning: could not remove temp directory ${e.path}")
    }
    return Err(formatExtractError(error, "jdk", version))
  }
  deleteFile(tarPath)

  val extractedDirectories =
    listSubdirectories(extractTempDir).getOrElse { _ ->
      removeDirectoryRecursive(extractTempDir).getOrElse { e ->
        eprintln("warning: could not remove temp directory ${e.path}")
      }
      return Err(ToolchainError("could not list extracted jdk directory"))
    }
  val topLevelDir = extractedDirectories.singleOrNull()
  if (topLevelDir == null) {
    removeDirectoryRecursive(extractTempDir).getOrElse { e ->
      eprintln("warning: could not remove temp directory ${e.path}")
    }
    return Err(
      ToolchainError(
        "expected exactly one top-level directory in jdk archive, got: $extractedDirectories"
      )
    )
  }

  // macOS Adoptium tarballs wrap the JDK in an Apple bundle
  // (`<top>/Contents/Home/bin/java` + `Contents/MacOS/libjli.dylib` for
  // Finder launch). The kolt-managed install convention is that
  // `<v>/bin/java` exists, matching Linux. Detect the bundle and move
  // `Contents/Home` instead of the top-level dir so JAVA_HOME = `<v>`
  // on both platforms. `Contents/MacOS/` is dropped — `Contents/Home/lib`
  // has its own libjli.dylib that the command-line launcher uses.
  val bundleRoot = "$extractTempDir/$topLevelDir/Contents/Home"
  val moveSource =
    if (fileExists("$bundleRoot/bin/java")) bundleRoot else "$extractTempDir/$topLevelDir"
  if (renameReplacing(moveSource, finalPath) != 0) {
    removeDirectoryRecursive(extractTempDir).getOrElse { e ->
      eprintln("warning: could not remove temp directory ${e.path}")
    }
    return Err(ToolchainError("could not move extracted JDK to $finalPath"))
  }
  removeDirectoryRecursive(extractTempDir).getOrElse { e ->
    eprintln("warning: could not remove temp directory ${e.path}")
  }

  if (!fileExists(javaBinPath)) {
    return Err(ToolchainError("java binary not found at $javaBinPath after installation"))
  }

  progressSink("installed jdk $version at $finalPath")
  return Ok(Unit)
}

internal fun kotlincDownloadUrl(version: String): String =
  "https://github.com/JetBrains/kotlin/releases/download/v$version/kotlin-compiler-$version.zip"

internal fun kotlincSha256Url(version: String): String = "${kotlincDownloadUrl(version)}.sha256"

internal fun resolveKotlincPath(version: String, paths: KoltPaths): String? {
  val binPath = paths.kotlincBin(version)
  return if (fileExists(binPath)) binPath else null
}

internal fun ensureKotlincBin(version: String, paths: KoltPaths): Result<String, ToolchainError> {
  resolveKotlincPath(version, paths)?.let {
    return Ok(it)
  }
  installKotlincToolchain(version, paths).getOrElse {
    return Err(it)
  }
  return resolveKotlincPath(version, paths)?.let { Ok(it) }
    ?: Err(ToolchainError("kotlinc $version not found after installation"))
}

// `home` is the JDK install root (parent of `bin/`), surfaced so callers
// can hand it off as `JAVA_HOME` to the kotlinc shell wrapper.
internal data class JdkBins(val home: String, val java: String, val jar: String?)

internal fun ensureJdkBins(version: String, paths: KoltPaths): Result<JdkBins, ToolchainError> {
  val home = paths.jdkPath(version)
  val javaBin = resolveJavaBinPath(version, paths)
  if (javaBin != null) {
    val jarBin = resolveJarBinPath(version, paths)
    return Ok(JdkBins(home = home, java = javaBin, jar = jarBin))
  }
  installJdkToolchain(version, paths).getOrElse {
    return Err(it)
  }
  val java =
    resolveJavaBinPath(version, paths)
      ?: return Err(ToolchainError("java binary not found after installation"))
  return Ok(JdkBins(home = home, java = java, jar = resolveJarBinPath(version, paths)))
}

internal fun installKotlincToolchain(
  version: String,
  paths: KoltPaths,
  progressSink: (String) -> Unit = ::println,
): Result<Unit, ToolchainError> {
  val finalPath = paths.kotlincPath(version)
  val binPath = paths.kotlincBin(version)

  if (fileExists(binPath)) {
    progressSink("kotlinc $version is already installed at $finalPath")
    return Ok(Unit)
  }

  val kotlincBaseDir = "${paths.toolchainsDir}/kotlinc"
  ensureDirectoryRecursive(kotlincBaseDir).getOrElse { error ->
    return Err(ToolchainError("could not create directory ${error.path}"))
  }

  val zipPath = "$kotlincBaseDir/$version.zip"
  val sha256Path = "$kotlincBaseDir/$version.zip.sha256"
  val extractTempDir = "$kotlincBaseDir/${version}_extract"

  progressSink("downloading kotlin-compiler-$version.zip...")
  downloadFile(kotlincDownloadUrl(version), zipPath).getOrElse { error ->
    return Err(ToolchainError(formatDownloadError("kotlinc", version, zipPath, error)))
  }

  downloadFile(kotlincSha256Url(version), sha256Path).getOrElse { error ->
    deleteFile(zipPath)
    val msg =
      when (error) {
        is DownloadError.HttpFailed ->
          "failed to download sha256 for kotlinc $version (HTTP ${error.statusCode})"
        is DownloadError.WriteFailed -> "could not write $sha256Path"
        is DownloadError.NetworkError -> "network error downloading sha256: ${error.message}"
      }
    return Err(ToolchainError(msg))
  }

  val sha256Content =
    readFileAsString(sha256Path).getOrElse { error ->
      deleteFile(zipPath)
      deleteFile(sha256Path)
      return Err(ToolchainError("could not read ${error.path}"))
    }
  val expectedHash = sha256Content.trim().split(Regex("\\s+")).first()
  deleteFile(sha256Path)

  val actualHash =
    computeSha256(zipPath).getOrElse { _ ->
      deleteFile(zipPath)
      return Err(ToolchainError("could not compute sha256 for $zipPath"))
    }

  if (actualHash != expectedHash) {
    deleteFile(zipPath)
    return Err(
      ToolchainError(
        "sha256 mismatch for kotlinc $version (expected $expectedHash, got $actualHash)"
      )
    )
  }

  ensureDirectoryRecursive(extractTempDir).getOrElse { error ->
    deleteFile(zipPath)
    return Err(ToolchainError("could not create directory ${error.path}"))
  }

  progressSink("extracting kotlinc $version...")
  extractArchive(zipPath, extractTempDir).getOrElse { error ->
    deleteFile(zipPath)
    removeDirectoryRecursive(extractTempDir).getOrElse { e ->
      eprintln("warning: could not remove temp directory ${e.path}")
    }
    return Err(formatExtractError(error, "kotlinc", version))
  }
  deleteFile(zipPath)

  if (renameReplacing("$extractTempDir/kotlinc", finalPath) != 0) {
    removeDirectoryRecursive(extractTempDir).getOrElse { e ->
      eprintln("warning: could not remove temp directory ${e.path}")
    }
    return Err(ToolchainError("could not move extracted kotlinc to $finalPath"))
  }
  removeDirectoryRecursive(extractTempDir).getOrElse { e ->
    eprintln("warning: could not remove temp directory ${e.path}")
  }

  if (!fileExists(binPath)) {
    return Err(ToolchainError("kotlinc binary not found at $binPath after installation"))
  }

  progressSink("installed kotlinc $version at $finalPath")
  return Ok(Unit)
}

// Maps a uname -m machine string to the architecture label used in Kotlin/Native
// prebuilt archive names. `amd64` is an alias for `x86_64` on some kernels; macOS
// reports `arm64` where Linux reports `aarch64`, both of which map to `aarch64`.
internal fun konancArchFromMachine(machine: String): String =
  if (machine == "aarch64" || machine == "arm64") "aarch64" else "x86_64"

// Maps a uname sysname to the OS segment of Kotlin/Native prebuilt archive names.
// Only Darwin diverges; everything else is treated as Linux.
internal fun konancOsFromSysname(sysname: String): String =
  when (sysname) {
    "Darwin" -> "macos"
    "Windows" -> "windows"
    else -> "linux"
  }

internal fun konancHostArch(): String {
  val host =
    hostUname()
      ?: run {
        eprintln("warning: uname() failed; assuming x86_64 toolchain (wrong on an arm64 host)")
        return "x86_64"
      }
  return konancArchFromMachine(host.machine)
}

internal fun konancHostOs(): String {
  val host =
    hostUname()
      ?: run {
        eprintln("warning: uname() failed; assuming linux toolchain (wrong on a macOS host)")
        return "linux"
      }
  return konancOsFromSysname(host.sysname)
}

internal fun konancDownloadUrl(
  version: String,
  arch: String = konancHostArch(),
  os: String = konancHostOs(),
): String =
  "https://github.com/JetBrains/kotlin/releases/download/v$version/kotlin-native-prebuilt-$os-$arch-$version.${konancArchiveExtension(os)}"

internal fun konancVersionFirstDownloadUrl(
  version: String,
  arch: String = konancHostArch(),
  os: String = konancHostOs(),
): String =
  "https://github.com/JetBrains/kotlin/releases/download/v$version/kotlin-native-prebuilt-$version-$os-$arch.${konancArchiveExtension(os)}"

internal fun konancReleaseApiUrl(version: String): String =
  "https://api.github.com/repos/JetBrains/kotlin/releases/tags/v$version"

private fun konancArchiveExtension(os: String): String = if (os == "windows") "zip" else "tar.gz"

internal fun konancSha256Url(
  version: String,
  arch: String = konancHostArch(),
  os: String = konancHostOs(),
): String = "${konancDownloadUrl(version, arch, os)}.sha256"

internal fun resolveKonancPath(version: String, paths: KoltPaths): String? {
  val binPath = paths.konancBin(version)
  return if (fileExists(binPath)) binPath else null
}

internal fun ensureKonancBin(version: String, paths: KoltPaths): Result<String, ToolchainError> {
  checkKonancHost().getOrElse {
    return Err(it)
  }
  resolveKonancPath(version, paths)?.let {
    return Ok(it)
  }
  installKonancToolchain(version, paths).getOrElse {
    return Err(it)
  }
  return resolveKonancPath(version, paths)?.let { Ok(it) }
    ?: Err(ToolchainError("konanc $version not found after installation"))
}

internal fun parseKonancDigest(json: String, assetName: String): Result<String, ToolchainError> {
  val digest =
    try {
      Json.parseToJsonElement(json)
        .jsonObject["assets"]
        ?.jsonArray
        ?.filter { it.jsonObject["name"]?.jsonPrimitive?.content == assetName }
        ?.singleOrNull()
        ?.jsonObject
        ?.get("digest")
        ?.jsonPrimitive
        ?.takeIf { it.isString }
        ?.content
    } catch (_: Exception) {
      null
    }
  val hash = digest?.let { Regex("sha256:([0-9a-fA-F]{64})").matchEntire(it)?.groupValues?.get(1) }
  return hash?.let { Ok(it.lowercase()) }
    ?: Err(ToolchainError("expected exactly one asset with a valid SHA256 digest for $assetName"))
}

internal fun installKonancToolchain(
  version: String,
  paths: KoltPaths,
  progressSink: (String) -> Unit = ::println,
  arch: String = konancHostArch(),
  os: String = konancHostOs(),
  deps: KonancInstallDeps = KonancInstallDeps(),
): Result<Unit, ToolchainError> {
  val finalPath = paths.konancPath(version)
  val binPath = paths.konancBin(version)
  if (deps.exists(binPath)) {
    progressSink("konanc $version is already installed at $finalPath")
    return Ok(Unit)
  }
  deps.mkdir("${paths.toolchainsDir}/konanc").getOrElse {
    return Err(ToolchainError("could not create directory ${it.path}"))
  }
  val workspace =
    deps.createWorkspace("${paths.toolchainsDir}/.install").getOrElse {
      return Err(ToolchainError("could not create directory ${it.path}"))
    }
  try {
    val archivePath = "$workspace/archive.${konancArchiveExtension(os)}"
    val metadataPath = "$workspace/checksum"
    val extractTempDir = "$workspace/extract"
    val oldUrl = konancDownloadUrl(version, arch, os)
    val newUrl = konancVersionFirstDownloadUrl(version, arch, os)
    val newName = newUrl.substringAfterLast('/')
    var checksumUrl = konancSha256Url(version, arch, os)
    var useApi = false
    progressSink("downloading konanc $version...")
    deps.download(oldUrl, archivePath, null).getOrElse { error ->
      if (error !is DownloadError.HttpFailed || error.statusCode != 404) {
        return Err(ToolchainError(formatDownloadError("konanc", version, archivePath, error)))
      }
      deps.download(newUrl, archivePath, null).getOrElse {
        if (it is DownloadError.HttpFailed && it.statusCode == 404) {
          return Err(
            ToolchainError(
              "neither konanc archive exists: ${oldUrl.substringAfterLast('/')} or $newName (HTTP 404)"
            )
          )
        }
        return Err(ToolchainError(formatDownloadError("konanc", version, archivePath, it)))
      }
      useApi = true
      checksumUrl = konancReleaseApiUrl(version)
    }
    val headers = if (useApi) mapOf("User-Agent" to "kolt/$KOLT_VERSION") else null
    deps.download(checksumUrl, metadataPath, headers).getOrElse {
      if (useApi && it is DownloadError.HttpFailed && it.statusCode in listOf(403, 429)) {
        return Err(
          ToolchainError(
            "GitHub release API rejected konanc $version checksum request (HTTP ${it.statusCode}; access denied or rate limit exceeded)"
          )
        )
      }
      return Err(ToolchainError(formatDownloadError("konanc checksum", version, metadataPath, it)))
    }
    val content =
      deps.read(metadataPath).getOrElse {
        return Err(ToolchainError("could not read ${it.path}"))
      }
    val expectedHash =
      if (useApi) {
        parseKonancDigest(content, newName).getOrElse {
          return Err(it)
        }
      } else content.trim().split(Regex("\\s+")).first()
    val actualHash =
      deps.hash(archivePath).getOrElse {
        return Err(ToolchainError("could not compute sha256 for $archivePath"))
      }
    if (actualHash != expectedHash) {
      return Err(
        ToolchainError(
          "sha256 mismatch for konanc $version (expected $expectedHash, got $actualHash)"
        )
      )
    }
    deps.mkdir(extractTempDir).getOrElse {
      return Err(ToolchainError("could not create directory ${it.path}"))
    }
    progressSink("extracting konanc $version...")
    deps.extract(archivePath, extractTempDir).getOrElse {
      return Err(formatExtractError(it, "konanc", version))
    }
    val directories =
      deps.directories(extractTempDir).getOrElse {
        return Err(ToolchainError("could not list extracted konanc directory ${it.path}"))
      }
    val archiveTopLevelDir =
      directories.singleOrNull()
        ?: return Err(
          ToolchainError(
            "expected exactly one top-level directory in konanc archive, got: $directories"
          )
        )
    if (!deps.exists("$extractTempDir/$archiveTopLevelDir/bin/konanc")) {
      return Err(
        ToolchainError("konanc binary not found in extracted directory $archiveTopLevelDir")
      )
    }
    if (deps.move("$extractTempDir/$archiveTopLevelDir", finalPath) != 0) {
      return Err(ToolchainError("could not move extracted konanc to $finalPath"))
    }
    if (!deps.exists(binPath)) {
      return Err(ToolchainError("konanc binary not found at $binPath after installation"))
    }
    progressSink("installed konanc $version at $finalPath")
    return Ok(Unit)
  } finally {
    deps.remove(workspace).getOrElse {
      eprintln("warning: could not remove temp directory ${it.path}")
    }
  }
}
