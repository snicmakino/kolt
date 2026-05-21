package kolt.publish

import kotlin.test.Test
import kotlin.test.assertEquals

class MavenLayoutTest {
  @Test
  fun repoFilePath_converts_group_dots_to_slashes() {
    assertEquals(
      "com/example/foo/1.2.0/foo-1.2.0.jar",
      repoFilePath("com.example", "foo", "1.2.0", "foo-1.2.0.jar"),
    )
  }

  @Test
  fun repoFilePath_handles_multi_segment_groups() {
    assertEquals(
      "io/github/snic/lib/0.1.0/lib-0.1.0.pom",
      repoFilePath("io.github.snic", "lib", "0.1.0", "lib-0.1.0.pom"),
    )
  }

  @Test
  fun repoFilePath_handles_single_segment_group() {
    assertEquals(
      "demo/app/2.0.0/app-2.0.0.jar",
      repoFilePath("demo", "app", "2.0.0", "app-2.0.0.jar"),
    )
  }

  @Test
  fun jarFileName_combines_artifact_and_version() {
    assertEquals("foo-1.2.0.jar", jarFileName("foo", "1.2.0"))
  }

  @Test
  fun pomFileName_combines_artifact_and_version() {
    assertEquals("foo-1.2.0.pom", pomFileName("foo", "1.2.0"))
  }

  @Test
  fun sourcesJarFileName_combines_artifact_and_version() {
    assertEquals("mylib-1.0.0-sources.jar", sourcesJarFileName("mylib", "1.0.0"))
  }

  @Test
  fun repoFilePath_composes_with_derived_filenames() {
    val artifact = "foo"
    val version = "1.2.0"
    assertEquals(
      "com/example/foo/1.2.0/foo-1.2.0.jar",
      repoFilePath("com.example", artifact, version, jarFileName(artifact, version)),
    )
    assertEquals(
      "com/example/foo/1.2.0/foo-1.2.0.pom",
      repoFilePath("com.example", artifact, version, pomFileName(artifact, version)),
    )
  }
}
