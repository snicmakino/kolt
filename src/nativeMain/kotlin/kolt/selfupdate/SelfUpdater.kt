package kolt.selfupdate

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.KOLT_VERSION
import kolt.infra.SelfExeError
import kolt.infra.SymlinkError
import kolt.infra.canWrite as fsCanWrite
import kolt.infra.computeSha256
import kolt.infra.deleteFile
import kolt.infra.downloadFile
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.extractArchive
import kolt.infra.fileExists
import kolt.infra.hostUname
import kolt.infra.isProcessDead
import kolt.infra.isWindowsHost
import kolt.infra.listSubdirectories
import kolt.infra.readFileAsString
import kolt.infra.readSelfExe
import kolt.infra.readSymlinkOrNull
import kolt.infra.removeDirectoryRecursive
import kolt.infra.renameReplacing
import kolt.infra.replaceSymlinkAtomically
import kolt.infra.writeFileAsString
import kolt.resolve.compareVersions
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.getpid
import platform.posix.rename

// Maps (sysname, machine) to the kolt release platform label, or null if the
// host is unsupported. `amd64` is accepted as an alias for `x86_64` because
// some kernels report it instead; Darwin reports `arm64` where Linux reports
// `aarch64`, so both are accepted for the arm case.
internal fun koltReleasePlatform(sysname: String, machine: String): String? =
  when (sysname) {
    "Linux" ->
      when (machine) {
        "x86_64",
        "amd64" -> "linux-x64"
        "aarch64" -> "linux-arm64"
        else -> null
      }
    "Darwin" ->
      when (machine) {
        "x86_64",
        "amd64" -> "macos-x64"
        "arm64",
        "aarch64" -> "macos-arm64"
        else -> null
      }
    "Windows" -> if (machine == "x86_64" || machine == "amd64") "windows-x64" else null
    else -> null
  }

class SelfUpdater(
  private val releases: GithubReleasesClient,
  private val home: String,
  private val currentVersion: String = KOLT_VERSION,
  private val readSelfExe: () -> Result<String, SelfExeError> = ::readSelfExe,
  private val canWrite: (String) -> Boolean = ::fsCanWrite,
  // Asset transport seam: the staged tarball / .sha256 fetch goes through
  // this so tests can serve the binary archive from disk without a real
  // HTTPS round-trip. Production wires the same libcurl GET as everything else.
  private val downloader: Downloader = Downloader(::downloadFile),
  private val replaceSymlink: (String, String) -> Result<Unit, SymlinkError> =
    ::replaceSymlinkAtomically,
  private val uname: () -> Pair<String, String> = {
    hostUname()?.let { it.sysname to it.machine } ?: ("unknown" to "unknown")
  },
  private val out: (String) -> Unit = ::println,
  // Seam mirroring GithubReleasesClient.fetchLatest's own `url` default so
  // loopback-server tests can drive check() without a real GitHub round-trip.
  private val releasesUrl: String = GITHUB_RELEASES_LATEST_URL,
) {
  // --check answers "is a newer stable release out?" with zero filesystem
  // side effects: platform gate first, then fetch + tag-validate + semver
  // compare. No layout probe, no staging, no symlink — those belong to the
  // write-bearing update() path only.
  fun check(): Result<CheckOutcome, SelfUpdateError> {
    ensureSupportedPlatform().getError()?.let {
      return Err(it)
    }

    val release =
      releases.fetchLatest(releasesUrl).getOrElse {
        return Err(it)
      }
    val latest =
      releases.validateTag(release.tagName).getOrElse {
        return Err(it)
      }

    return if (compareVersions(latest, currentVersion) > 0) {
      Ok(CheckOutcome.UpdateAvailable(current = currentVersion, latest = latest))
    } else {
      Ok(CheckOutcome.AlreadyLatest(current = currentVersion))
    }
  }

  // The write-bearing path. The platform gate is first so an unsupported
  // host is rejected before any network or disk work; the layout +
  // writability gates run next so a non-installer layout is rejected
  // without touching GitHub or disk. Only once a strictly newer stable
  // release is confirmed does the staged download/verify/extract/swap run.
  fun update(): Result<UpdateOutcome, SelfUpdateError> {
    val platform =
      ensureSupportedPlatform().getOrElse {
        return Err(it)
      }
    val layout =
      detectLayout().getOrElse {
        return Err(it)
      }
    verifyWritable(layout).getError()?.let {
      return Err(it)
    }

    out("fetching release metadata")
    val release =
      releases.fetchLatest(releasesUrl).getOrElse {
        return Err(it)
      }
    val latest =
      releases.validateTag(release.tagName).getOrElse {
        return Err(it)
      }

    if (compareVersions(latest, currentVersion) <= 0) {
      out("Already at latest version ($currentVersion)")
      return Ok(UpdateOutcome.NoOp(current = currentVersion))
    }

    return runStaged(layout, release, latest, platform)
  }

  // Download → verify → extract → place → swap, all inside this process's
  // own `.staging-<pid>/`. The own-pid staging dir is recreated
  // unconditionally so an interrupted prior run leaves no stale payload;
  // sibling version dirs and other pids' staging dirs are never touched
  // (dead-pid sweep handled separately). The new payload lands at
  // `<shareRoot>/<new>/` only after the checksum matches and extraction
  // succeeds; the swap is a single rename so a concurrent or interrupted
  // run is observed as old-or-new, never partial.
  @OptIn(ExperimentalForeignApi::class)
  private fun runStaged(
    layout: Layout,
    release: LatestRelease,
    newVersion: String,
    platform: String,
  ): Result<UpdateOutcome, SelfUpdateError> {
    val tarballName = "kolt-$newVersion-$platform.tar.gz"
    val sha256Name = "$tarballName.sha256"

    val tarballUrl =
      releases.assetUrl(release, tarballName).getOrElse {
        return Err(it)
      }
    val sha256Url =
      releases.assetUrl(release, sha256Name).getOrElse {
        return Err(it)
      }

    sweepDeadStaging(layout.shareRoot)

    val staging = "${layout.shareRoot}/.staging-${getpid()}"
    removeDirectoryRecursive(staging)
    ensureDirectoryRecursive(staging).getError()?.let {
      return Err(SelfUpdateError.Extract("could not create staging dir $staging"))
    }

    out("downloading tarball")
    val tarballPath = "$staging/$tarballName"
    val sha256Path = "$staging/$sha256Name"
    downloader.downloadFile(tarballUrl, tarballPath, null).getError()?.let {
      return Err(SelfUpdateError.Asset(tarballName, "download failed"))
    }
    downloader.downloadFile(sha256Url, sha256Path, null).getError()?.let {
      return Err(SelfUpdateError.Asset(sha256Name, "download failed"))
    }

    out("verifying checksum")
    val computed =
      computeSha256(tarballPath).getOrElse {
        return Err(SelfUpdateError.Asset(tarballName, "could not hash downloaded tarball"))
      }
    val expected =
      readSha256(sha256Path)
        ?: return Err(SelfUpdateError.Asset(sha256Name, "could not read expected checksum"))
    if (!computed.equals(expected, ignoreCase = true)) {
      return Err(
        SelfUpdateError.Asset(tarballName, "checksum mismatch: expected $expected, got $computed")
      )
    }

    out("extracting")
    val extractDir = "$staging/extract"
    ensureDirectoryRecursive(extractDir).getError()?.let {
      return Err(SelfUpdateError.Extract("could not create extract dir $extractDir"))
    }
    extractArchive(tarballPath, extractDir).getError()?.let {
      return Err(SelfUpdateError.Extract(it.message))
    }

    // The release tarball wraps its content in a `kolt-<ver>-<platform>/`
    // directory (assemble-dist.sh / install.sh contract); when that wrapper
    // is absent the extraction root itself is the payload.
    val wrapper = "$extractDir/kolt-$newVersion-$platform"
    val payloadDir = if (fileExists(wrapper)) wrapper else extractDir
    val newInstallDir = "${layout.shareRoot}/$newVersion"
    if (layout.windows) {
      if (!isWindowsInstall(payloadDir, newVersion)) {
        return Err(SelfUpdateError.Extract("Windows release payload is incomplete"))
      }
      if (
        !isWindowsInstall(newInstallDir, newVersion) &&
          renameReplacing(payloadDir, newInstallDir) != 0
      ) {
        return Err(SelfUpdateError.Extract("could not place new version at $newInstallDir"))
      }
    } else {
      removeDirectoryRecursive(newInstallDir)
      if (rename(payloadDir, newInstallDir) != 0) {
        return Err(SelfUpdateError.Extract("could not place new version at $newInstallDir"))
      }
    }

    out("switching to new version")
    val activated =
      if (layout.windows) replaceVersionFile(layout.binSymlink, newVersion)
      else replaceSymlink(layout.binSymlink, "$newInstallDir/bin/kolt").isOk
    if (!activated) {
      return Err(
        SelfUpdateError.Layout(
          detectedPath = layout.binSymlink,
          detail = "could not activate the new version",
        )
      )
    }

    removeDirectoryRecursive(staging)
    return Ok(UpdateOutcome.Switched(from = currentVersion, to = newVersion))
  }

  private fun isWindowsInstall(directory: String, version: String): Boolean =
    readFileAsString("$directory/VERSION").get()?.trim() == version &&
      fileExists("$directory/bin/kolt.exe")

  @OptIn(ExperimentalForeignApi::class)
  private fun replaceVersionFile(path: String, version: String): Boolean {
    val temporary = "$path-${getpid()}.tmp"
    val replaced =
      writeFileAsString(temporary, "$version\r\n").isOk && renameReplacing(temporary, path) == 0
    if (!replaced) deleteFile(temporary)
    return replaced
  }

  // A `.staging-<pid>/` whose owning process is no longer alive is debris
  // from an interrupted run; with no advisory lock and no dedicated
  // interrupt-recovery, sweeping these here is the only thing that keeps them
  // from accumulating. The probe is `kill(pid, 0)`: a live or
  // permission-shielded (EPERM) pid is left strictly untouched so a
  // concurrent updater's payload is never destroyed; only an ESRCH (no such
  // process) pid is reclaimed, best-effort. The own pid is skipped here — the
  // caller recreates it deterministically right after.
  @OptIn(ExperimentalForeignApi::class)
  private fun sweepDeadStaging(shareRoot: String) {
    val ownPid = getpid()
    val names =
      listSubdirectories(shareRoot).getOrElse {
        return
      }
    for (name in names) {
      val pid =
        name.removePrefix(".staging-").takeIf { name.startsWith(".staging-") }?.toIntOrNull()
      if (pid == null || pid == ownPid) continue
      if (!isProcessDead(pid)) continue
      removeDirectoryRecursive("$shareRoot/$name")
    }
  }

  // Standard `sha256sum` format: `<64-hex>  <filename>`. Take the first
  // whitespace-split field of the first non-blank line.
  private fun readSha256(path: String): String? {
    val body =
      readFileAsString(path).getOrElse {
        return null
      }
    val firstLine = body.lineSequence().firstOrNull { it.isNotBlank() } ?: return null
    return firstLine.trim().split(Regex("\\s+")).firstOrNull()?.takeIf { it.isNotEmpty() }
  }

  // Returns the kolt release platform string for the current host, or an error
  // if the host is not a supported Linux architecture.
  internal fun ensureSupportedPlatform(): Result<String, SelfUpdateError> {
    val (sysname, machine) = uname()
    val platform = koltReleasePlatform(sysname, machine)
    return if (platform != null) {
      Ok(platform)
    } else {
      Err(SelfUpdateError.Platform(sysname = sysname, machine = machine))
    }
  }

  // The installer owns `~/.local/bin/kolt` as a symlink into
  // `~/.local/share/kolt/<X.Y.Z>/bin/kolt`. Every deviation — regular file,
  // dangling link, target escaping the share root — collapses to one
  // `Layout` error; the caller only needs "re-run install.sh", not a taxonomy.
  internal fun detectLayout(): Result<Layout, SelfUpdateError> {
    val shareRoot = "$home/.local/share/kolt"
    if (isWindowsHost) return detectWindowsLayout(shareRoot)
    val binSymlink = "$home/.local/bin/kolt"
    val guidance = "install.sh で入れ直してください"

    val target =
      readSymlinkOrNull(binSymlink)
        ?: return Err(
          SelfUpdateError.Layout(
            detectedPath = binSymlink,
            detail = "$binSymlink is not an installer-managed symlink; $guidance",
          )
        )

    // The target must be the installer's real binary path and must still
    // exist — a dangling link points nowhere installable.
    val prefix = "$shareRoot/"
    val suffix = "/bin/kolt"
    val matchesLayout = target.startsWith(prefix) && target.endsWith(suffix) && fileExists(target)
    if (!matchesLayout) {
      return Err(
        SelfUpdateError.Layout(
          detectedPath = target,
          detail = "$binSymlink does not point under $shareRoot/<version>/bin/kolt; $guidance",
        )
      )
    }

    val currentInstallDir = target.removeSuffix(suffix)
    return Ok(
      Layout(binSymlink = binSymlink, currentInstallDir = currentInstallDir, shareRoot = shareRoot)
    )
  }

  private fun detectWindowsLayout(shareRoot: String): Result<Layout, SelfUpdateError> {
    val pointer = "$shareRoot/current"
    val version = readFileAsString(pointer).get()?.trim()
    val directory = "$shareRoot/$version"
    val actual = readSelfExe().get()?.replace('\\', '/')
    if (
      version == null ||
        !windowsInstalledVersion.matches(version) ||
        !isWindowsInstall(directory, version) ||
        !actual.equals("$directory/bin/kolt.exe", ignoreCase = true)
    ) {
      return Err(SelfUpdateError.Layout(pointer, "reinstall kolt with install.ps1"))
    }
    return Ok(Layout(pointer, directory, shareRoot, windows = true))
  }

  private val windowsInstalledVersion = Regex("""\d+\.\d+\.\d+(?:-(?:rc|beta)\.[1-9][0-9]*)?""")

  // Refuse before any network or extraction work if the user cannot write
  // the share root (where the new version dir lands) or the bin symlink's
  // parent directory. The swap is `symlink()` + `rename(2)` *inside*
  // ~/.local/bin/, so the permission that gates it is write/exec on that
  // directory — never the symlink target's mode. `canWrite(layout.binSymlink)`
  // would `access(2)` through the link to the resolved binary, which both
  // wrongly refuses a 0555 target and wrongly passes a read-only ~/.local/bin/.
  internal fun verifyWritable(layout: Layout): Result<Unit, SelfUpdateError> {
    if (!canWrite(layout.shareRoot)) {
      return Err(
        SelfUpdateError.Layout(
          detectedPath = layout.shareRoot,
          detail = "no write permission on ${layout.shareRoot}",
        )
      )
    }
    val binDir = layout.binSymlink.substringBeforeLast("/")
    if (!canWrite(binDir)) {
      return Err(
        SelfUpdateError.Layout(detectedPath = binDir, detail = "no write permission on $binDir")
      )
    }
    return Ok(Unit)
  }

  data class Layout(
    val binSymlink: String, // ~/.local/bin/kolt
    val currentInstallDir: String, // ~/.local/share/kolt/<ver>/
    val shareRoot: String, // ~/.local/share/kolt/
    val windows: Boolean = false,
  )
}

sealed interface CheckOutcome {
  val current: String

  data class UpdateAvailable(override val current: String, val latest: String) : CheckOutcome

  data class AlreadyLatest(override val current: String) : CheckOutcome
}

sealed interface UpdateOutcome {
  data class Switched(val from: String, val to: String) : UpdateOutcome

  data class NoOp(val current: String) : UpdateOutcome
}
