package kolt.publish

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
