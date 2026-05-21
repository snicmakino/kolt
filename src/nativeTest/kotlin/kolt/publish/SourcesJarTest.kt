package kolt.publish

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.extractArchive
import kolt.infra.fileExists
import kolt.infra.listKotlinFiles
import kolt.infra.readFileBytes
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.chdir
import platform.posix.mkdtemp

@OptIn(ExperimentalForeignApi::class)
class SourcesJarTest {

  @Test
  fun collectsKtRecursivelyWithPackageRelativeNames() {
    withTempProject { root ->
      write("$root/src/Top.kt", "package top")
      write("$root/src/com/foo/Bar.kt", "package com.foo")
      write("$root/src/com/foo/Baz.kt", "package com.foo")

      val entries = collectSourceEntries(testConfig(sources = listOf("src"))).get()
      assertNull(collectSourceEntries(testConfig(sources = listOf("src"))).getError())

      assertEquals(listOf("Top.kt", "com/foo/Bar.kt", "com/foo/Baz.kt"), entries!!.map { it.name })
    }
  }

  @Test
  fun singleFileRootContributesBasename() {
    withTempProject { root ->
      write("$root/Main.kt", "package main")

      val entries = collectSourceEntries(testConfig(sources = listOf("Main.kt"))).get()
      assertEquals(listOf("Main.kt"), entries?.map { it.name })
    }
  }

  @Test
  fun excludesNonKtFilesUnderRoot() {
    withTempProject { root ->
      write("$root/src/Keep.kt", "package keep")
      write("$root/src/notes.txt", "ignore me")
      write("$root/src/README.md", "ignore me")

      val entries = collectSourceEntries(testConfig(sources = listOf("src"))).get()
      assertEquals(listOf("Keep.kt"), entries?.map { it.name })
    }
  }

  @Test
  fun noKtAnywhereYieldsNoSources() {
    withTempProject { root ->
      write("$root/src/notes.txt", "no kotlin here")

      val err = collectSourceEntries(testConfig(sources = listOf("src"))).getError()
      assertEquals(SourcesJarError.NoSources, err)
    }
  }

  @Test
  fun nonExistentRootContributesNothingAndYieldsNoSources() {
    withTempProject {
      val err = collectSourceEntries(testConfig(sources = listOf("does-not-exist"))).getError()
      assertEquals(SourcesJarError.NoSources, err)
    }
  }

  @Test
  fun entriesAreStablySortedByInJarName() {
    withTempProject { root ->
      write("$root/src/zeta/Z.kt", "package zeta")
      write("$root/src/alpha/A.kt", "package alpha")
      write("$root/src/Mid.kt", "package mid")

      val entries = collectSourceEntries(testConfig(sources = listOf("src"))).get()
      val names = entries?.map { it.name }
      assertEquals(listOf("Mid.kt", "alpha/A.kt", "zeta/Z.kt"), names)
      assertEquals(names?.sorted(), names, "entries must be stably sorted by in-jar name")
    }
  }

  @Test
  fun buildSourcesJarRoundTripsToExpectedEntryTree() {
    withTempProject { root ->
      write("$root/src/Top.kt", "package top\n")
      write("$root/src/com/foo/Bar.kt", "package com.foo\nclass Bar")
      write("$root/src/com/foo/Baz.kt", "package com.foo\nclass Baz")

      val jarPath = "$root/sources.jar"
      val result = buildSourcesJar(testConfig(sources = listOf("src")), jarPath)
      assertNull(result.getError(), "buildSourcesJar should succeed")
      assertTrue(fileExists(jarPath), "jar file must exist")

      val destDir = "$root/extracted"
      ensureDirectoryRecursive(destDir).getError()?.let { fail("mkdir extracted failed: $it") }
      extractArchive(jarPath, destDir).getError()?.let { fail("extractArchive failed: $it") }

      val extracted = listKotlinFiles(destDir).get()?.map { it.removePrefix("$destDir/") }?.sorted()
      assertEquals(listOf("Top.kt", "com/foo/Bar.kt", "com/foo/Baz.kt"), extracted)

      assertEquals("package top\n", readFileBytes("$destDir/Top.kt").get()?.decodeToString())
      assertEquals(
        "package com.foo\nclass Bar",
        readFileBytes("$destDir/com/foo/Bar.kt").get()?.decodeToString(),
      )
      assertEquals(
        "package com.foo\nclass Baz",
        readFileBytes("$destDir/com/foo/Baz.kt").get()?.decodeToString(),
      )
    }
  }

  @Test
  fun buildSourcesJarIsByteDeterministic() {
    withTempProject { root ->
      write("$root/src/Top.kt", "package top\n")
      write("$root/src/com/foo/Bar.kt", "package com.foo\nclass Bar")

      val first = "$root/first.jar"
      val second = "$root/second.jar"
      assertNull(buildSourcesJar(testConfig(sources = listOf("src")), first).getError())
      assertNull(buildSourcesJar(testConfig(sources = listOf("src")), second).getError())

      val a = readFileBytes(first).get() ?: fail("read first jar failed")
      val b = readFileBytes(second).get() ?: fail("read second jar failed")
      assertTrue(a.contentEquals(b), "identical input must yield byte-identical jars")
    }
  }

  @Test
  fun buildSourcesJarNoSourcesWritesNoFile() {
    withTempProject { root ->
      write("$root/src/notes.txt", "no kotlin here")

      val jarPath = "$root/sources.jar"
      val err = buildSourcesJar(testConfig(sources = listOf("src")), jarPath).getError()
      assertEquals(SourcesJarError.NoSources, err)
      assertFalse(fileExists(jarPath), "no jar should be written when there are no sources")
    }
  }

  // mkdtemp + chdir so project-root-relative `build.sources` resolve against a
  // throwaway tree; restore cwd in finally so other tests are unaffected.
  private fun withTempProject(body: TempProject.(root: String) -> Unit) {
    val originalCwd = currentDir()
    val root = createTempDir("kolt_sourcesjar_")
    try {
      if (chdir(root) != 0) error("chdir to temp project failed")
      TempProject.body(root)
    } finally {
      chdir(originalCwd)
      removeDirectoryRecursive(root)
    }
  }

  private object TempProject {
    fun write(path: String, content: String) {
      val parent = path.substringBeforeLast('/')
      val mk = ensureDirectoryRecursive(parent)
      if (mk.getError() != null) fail("ensureDirectoryRecursive failed: ${mk.getError()}")
      val wr = writeFileAsString(path, content)
      if (wr.getError() != null) fail("writeFileAsString failed: ${wr.getError()}")
    }
  }

  private fun currentDir(): String {
    val buf = ByteArray(4096)
    buf.usePinned { pinned ->
      val result = platform.posix.getcwd(pinned.addressOf(0), buf.size.convert())
      return result?.toKString() ?: error("getcwd failed")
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
