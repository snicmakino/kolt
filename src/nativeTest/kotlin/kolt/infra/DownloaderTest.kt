package kolt.infra

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.testfixture.testTempRoot
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rmdir
import platform.posix.time
import platform.posix.time_tVar
import platform.posix.utimbuf
import platform.posix.utime

@OptIn(ExperimentalForeignApi::class)
class DownloaderTest {

  @Test
  fun downloadToNonExistentDirectoryReturnsErr() {
    val result =
      downloadFile("http://127.0.0.1:9/never-fetched", "/nonexistent_root/subdir/file.xml")
    assertIs<DownloadError>(result.getError())
  }

  // Per design.md §324 (Downloader 改修) the SHA-256 verification stays in
  // the caller (TransitiveResolver / PluginJarFetcher). Downloader's contract
  // is "atomic write" only. We therefore exercise the rename-failure analogue
  // — a download whose URL fails after the temp file has been opened — and
  // simultaneously verify the per-pid temp naming convention by checking
  // that no leftover sibling files remain.
  @Test
  fun networkErrorRemovesTempAndDoesNotTouchDestPath() {
    val dir = "$testTempRoot/kolt_dl_test_net_${currentPid()}"
    cleanDirectory(dir)
    mkdirCompat(dir, 0b111111101u)
    val destPath = "$dir/should-not-appear.jar"
    try {
      // Unresolvable host triggers libcurl network error after fopen has
      // already created the temp file — exercising the failure cleanup
      // branch without depending on internal SHA verification.
      val url = "https://kolt-test-nonexistent-host.invalid/file.jar"
      val result = downloadFile(url, destPath)
      assertIs<DownloadError>(result.getError())
      assertFalse(fileExists(destPath), "destPath must not appear on network error")
      val siblings = listDirEntries(dir)
      val temps = siblings.filter { it.contains(".tmp.") }
      assertTrue(temps.isEmpty(), "expected no .tmp.* leftover, found $temps")
    } finally {
      cleanDirectory(dir)
      rmdir(dir)
    }
  }
}

@OptIn(ExperimentalForeignApi::class) internal fun currentPid(): Int = platform.posix.getpid()

@OptIn(ExperimentalForeignApi::class)
internal fun listDirEntries(path: String): List<String> {
  val dir = opendir(path) ?: return emptyList()
  val out = mutableListOf<String>()
  try {
    while (true) {
      val entry = readdir(dir) ?: break
      val name = entry.pointed.d_name.toKString()
      if (name == "." || name == "..") continue
      out.add(name)
    }
  } finally {
    closedir(dir)
  }
  return out
}

@OptIn(ExperimentalForeignApi::class)
internal fun cleanDirectory(path: String) {
  if (!fileExists(path)) return
  for (name in listDirEntries(path)) {
    remove("$path/$name")
  }
}

// utime adjusts both atime and mtime to (now + offsetSeconds). 1-second
// granularity is fine for the 24h sweep test.
@OptIn(ExperimentalForeignApi::class)
internal fun backdateMtime(path: String, secondsFromNow: Long) {
  memScoped {
    val nowVar = alloc<time_tVar>()
    val now = time(nowVar.ptr)
    val target = now + secondsFromNow
    val buf = alloc<utimbuf>()
    buf.actime = target.convert()
    buf.modtime = target.convert()
    utime(path, buf.ptr)
  }
}
