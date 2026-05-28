package kolt.build

import kolt.config.BuildTargetConfig
import kolt.config.KoltConfig
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceSetsTest {

  private fun splitConfig(
    target: String = "linuxX64",
    common: List<String> = listOf("src/commonMain/kotlin"),
    targets: Map<String, BuildTargetConfig> =
      mapOf(
        "linuxX64" to BuildTargetConfig(sources = listOf("src/linuxMain/kotlin")),
        "macosArm64" to BuildTargetConfig(sources = listOf("src/darwinMain/kotlin")),
      ),
  ): KoltConfig {
    val base = testConfig(target = target, sources = common)
    return base.copy(build = base.build.copy(targets = targets))
  }

  @Test
  fun commonSourceDirsAreTheBuildSources() {
    assertEquals(listOf("src/commonMain/kotlin"), commonSourceDirs(splitConfig()))
  }

  @Test
  fun leafSourceDirsAreTheActiveTargetLeaves() {
    assertEquals(listOf("src/linuxMain/kotlin"), leafSourceDirs(splitConfig(target = "linuxX64")))
  }

  @Test
  fun effectiveSourceDirsAreCommonPlusActiveLeaf() {
    assertEquals(
      listOf("src/commonMain/kotlin", "src/linuxMain/kotlin"),
      effectiveSourceDirs(splitConfig(target = "linuxX64")),
    )
  }

  @Test
  fun effectiveSourceDirsExcludeNonActiveLeaves() {
    val dirs = effectiveSourceDirs(splitConfig(target = "linuxX64"))

    assertFalse("src/darwinMain/kotlin" in dirs)
  }

  @Test
  fun isPlatformSplitTrueWhenAnyTargetDeclaresSources() {
    assertTrue(isPlatformSplit(splitConfig()))
  }

  @Test
  fun commonSourceArgsEmitOneXcommonSourcesPerCommonDirWhenSplit() {
    val config = splitConfig(common = listOf("src/commonMain/kotlin", "src/sharedMain/kotlin"))

    assertEquals(
      listOf("-Xcommon-sources=src/commonMain/kotlin", "-Xcommon-sources=src/sharedMain/kotlin"),
      commonSourceArgs(config),
    )
  }

  @Test
  fun nonSplitConfigHasEmptyLeafAndNotPlatformSplit() {
    val config = testConfig(target = "jvm", sources = listOf("src"))

    assertEquals(emptyList(), leafSourceDirs(config))
    assertFalse(isPlatformSplit(config))
  }

  @Test
  fun nonSplitConfigEffectiveDirsAreJustCommon() {
    val config = testConfig(target = "jvm", sources = listOf("src"))

    assertEquals(listOf("src"), effectiveSourceDirs(config))
  }

  @Test
  fun commonSourceArgsEmptyWhenNotSplit() {
    val config = testConfig(target = "jvm", sources = listOf("src"))

    assertEquals(emptyList(), commonSourceArgs(config))
  }

  @Test
  fun isPlatformSplitTrueEvenWhenActiveTargetHasNoLeafTable() {
    // A project is split if ANY target declares non-empty sources, even if the
    // active target's own table is absent (ADR 0035 §4: MP mode with common only).
    val config =
      splitConfig(target = "linuxX64").let {
        it.copy(
          build =
            it.build.copy(
              targets = mapOf("macosArm64" to BuildTargetConfig(sources = listOf("src/darwinMain")))
            )
        )
      }

    assertTrue(isPlatformSplit(config))
    assertEquals(emptyList(), leafSourceDirs(config))
  }

  @Test
  fun leafTestSourceDirsAreTheActiveTargetTestLeaves() {
    val config =
      splitConfig(target = "linuxX64").let {
        it.copy(
          build =
            it.build.copy(
              targets =
                mapOf(
                  "linuxX64" to
                    BuildTargetConfig(
                      sources = listOf("src/linuxMain/kotlin"),
                      testSources = listOf("src/linuxTest/kotlin"),
                    ),
                  "macosArm64" to BuildTargetConfig(sources = listOf("src/darwinMain/kotlin")),
                )
            )
        )
      }
    assertEquals(listOf("src/linuxTest/kotlin"), leafTestSourceDirs(config))
  }

  @Test
  fun leafTestSourceDirsAreEmptyForTargetWithoutTestSources() {
    val config =
      splitConfig(target = "macosArm64").let {
        it.copy(
          build =
            it.build.copy(
              targets =
                mapOf(
                  "linuxX64" to
                    BuildTargetConfig(
                      sources = listOf("src/linuxMain/kotlin"),
                      testSources = listOf("src/linuxTest/kotlin"),
                    ),
                  "macosArm64" to BuildTargetConfig(sources = listOf("src/darwinMain/kotlin")),
                )
            )
        )
      }
    assertEquals(emptyList(), leafTestSourceDirs(config))
  }

  @Test
  fun effectiveTestSourceDirsAreCommonPlusActiveLeaf() {
    val base = testConfig(target = "linuxX64", sources = listOf("src/nativeMain/kotlin"))
    val config =
      base.copy(
        build =
          base.build.copy(
            testSources = listOf("src/nativeTest/kotlin"),
            targets =
              mapOf(
                "linuxX64" to
                  BuildTargetConfig(
                    sources = listOf("src/linuxMain/kotlin"),
                    testSources = listOf("src/linuxTest/kotlin"),
                  )
              ),
          )
      )
    assertEquals(
      listOf("src/nativeTest/kotlin", "src/linuxTest/kotlin"),
      effectiveTestSourceDirs(config),
    )
  }

  @Test
  fun effectiveTestSourceDirsExcludeNonActiveLeaves() {
    val base = testConfig(target = "macosArm64", sources = listOf("src/nativeMain/kotlin"))
    val config =
      base.copy(
        build =
          base.build.copy(
            testSources = listOf("src/nativeTest/kotlin"),
            targets =
              mapOf(
                "linuxX64" to
                  BuildTargetConfig(
                    sources = listOf("src/linuxMain/kotlin"),
                    testSources = listOf("src/linuxTest/kotlin"),
                  ),
                "macosArm64" to BuildTargetConfig(sources = listOf("src/darwinMain/kotlin")),
              ),
          )
      )
    val dirs = effectiveTestSourceDirs(config)
    assertFalse("src/linuxTest/kotlin" in dirs)
    assertEquals(listOf("src/nativeTest/kotlin"), dirs)
  }

  @Test
  fun emptyTargetSourcesDoNotCountAsSplit() {
    // A [build.targets.X] table that declares an empty sources list is not an
    // opt-in to the split (isPlatformSplit keys on a non-empty declaration).
    val config =
      splitConfig().let {
        it.copy(
          build = it.build.copy(targets = mapOf("linuxX64" to BuildTargetConfig(emptyList())))
        )
      }

    assertFalse(isPlatformSplit(config))
  }
}
