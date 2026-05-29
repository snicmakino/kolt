package kolt.cli

import com.github.michaelbull.result.getOrElse
import kolt.config.BuildTargetConfig
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.mkdir
import platform.posix.mkdtemp
import platform.posix.remove
import platform.posix.rmdir
import platform.posix.utimbuf
import platform.posix.utime

// The build/test mtime cache must key its source-mtime input on the effective
// source dirs (common + active leaf), not the flat [build] sources. For a
// platform-split project a change to a NON-active leaf must never enter the
// cache key (else it triggers a spurious rebuild for the active target), while
// a change to common or the active leaf must (ADR 0035 §3, requirements 5.1/5.2).
//
// Synthetic absolute epoch mtimes (via utime) drive this — on WSL2 9p a plain
// touch has 1s granularity and is unreliable for cache assertions
// ([[feedback_bench_mtime_granularity]]).
@OptIn(ExperimentalForeignApi::class)
class CacheSourceInputTest {

  // Unique per-instance temp root (mkdtemp) so parallel test runs never share a
  // path — a fixed /tmp dir let one run's @AfterTest delete another run's files
  // and corrupt the mtime assertions.
  private lateinit var root: String
  private val common
    get() = "$root/common"

  private val activeLeaf
    get() = "$root/linuxMain"

  private val nonActiveLeaf
    get() = "$root/darwinMain"

  private val commonMtime = 1_000_000L
  private val activeLeafMtime = 2_000_000L
  private val nonActiveLeafMtime = 9_000_000L

  private fun splitConfig() =
    testConfig(
      target = "linuxX64",
      sources = listOf(common),
      targets =
        mapOf(
          "linuxX64" to BuildTargetConfig(sources = listOf(activeLeaf)),
          "macosArm64" to BuildTargetConfig(sources = listOf(nonActiveLeaf)),
        ),
    )

  private fun setup() {
    root = createTempDir("kolt-cache-source-input-")
    for (dir in listOf(common, activeLeaf, nonActiveLeaf)) {
      mkdir(dir, 0b111_111_111.convert())
    }
    writeKt("$common/Common.kt", commonMtime)
    writeKt("$activeLeaf/Linux.kt", activeLeafMtime)
    writeKt("$nonActiveLeaf/Darwin.kt", nonActiveLeafMtime)
  }

  @AfterTest
  fun cleanup() {
    remove("$common/Common.kt")
    remove("$activeLeaf/Linux.kt")
    remove("$nonActiveLeaf/Darwin.kt")
    rmdir(common)
    rmdir(activeLeaf)
    rmdir(nonActiveLeaf)
    rmdir(root)
  }

  @Test
  fun cacheInputExcludesNonActiveLeaf() {
    setup()

    // Non-active leaf carries the newest mtime; if it leaked into the cache
    // input the result would be nonActiveLeafMtime. It must not.
    assertEquals(
      activeLeafMtime,
      sourcesNewestMtimeForCache(splitConfig()),
      "Cache source-mtime input must be the max over common + active leaf only, " +
        "excluding the non-active leaf",
    )
  }

  @Test
  fun cacheInputTracksActiveLeafChange() {
    setup()
    writeKt("$activeLeaf/Linux.kt", 3_000_000L)

    assertEquals(
      3_000_000L,
      sourcesNewestMtimeForCache(splitConfig()),
      "A change to the active leaf must enter the cache input",
    )
  }

  @Test
  fun cacheInputTracksCommonChange() {
    setup()
    writeKt("$common/Common.kt", 5_000_000L)

    assertEquals(
      5_000_000L,
      sourcesNewestMtimeForCache(splitConfig()),
      "A change to the common set must enter the cache input",
    )
  }

  private fun writeKt(path: String, mtime: Long) {
    writeFileAsString(path, "// kt").getOrElse {}
    setMtime(path, mtime)
  }

  private fun setMtime(path: String, mtime: Long) {
    memScoped {
      val buf = alloc<utimbuf>()
      buf.actime = mtime
      buf.modtime = mtime
      utime(path, buf.ptr)
    }
  }

  private fun createTempDir(prefix: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    buf.usePinned { pinned ->
      val result = mkdtemp(pinned.addressOf(0)) ?: error("mkdtemp failed")
      return result.toKString()
    }
  }
}
