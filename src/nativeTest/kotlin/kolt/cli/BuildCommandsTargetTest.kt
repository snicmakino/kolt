package kolt.cli

import kolt.config.BuildSection
import kolt.config.KoltConfig
import kolt.config.KotlinSection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BuildCommandsTargetTest {

  // The rewrite seam: applyEffectiveTarget produces an effective config whose
  // build.target reflects the override / policy decision, plus optional
  // notice / warning text that doBuild / doTest emit before any downstream
  // call inspects config.build.target.

  @Test
  fun overrideRewritesConfigBuildTargetForBuild() {
    val raw = minimalConfig(target = "linuxX64")
    val result =
      applyEffectiveTarget(
        rawConfig = raw,
        override = "macosArm64",
        command = TargetCommand.Build,
        hostTarget = "linuxX64",
      )
    assertEquals("macosArm64", result.config.build.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun overrideRewritesConfigBuildTargetForTest() {
    val raw = minimalConfig(target = "linuxX64")
    val result =
      applyEffectiveTarget(
        rawConfig = raw,
        override = "macosArm64",
        command = TargetCommand.Test,
        hostTarget = "linuxX64",
      )
    assertEquals("macosArm64", result.config.build.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun hostDefaultSwitchAppliesWhenTestAndHostDiffersFromConfig() {
    val raw = minimalConfig(target = "linuxX64")
    val result =
      applyEffectiveTarget(
        rawConfig = raw,
        override = null,
        command = TargetCommand.Test,
        hostTarget = "macosArm64",
      )
    assertEquals("macosArm64", result.config.build.target)
    val notice = assertNotNull(result.noticeText)
    assertEquals(true, "macosArm64" in notice)
  }

  @Test
  fun noSwitchWhenTestAndHostMatchesConfig() {
    val raw = minimalConfig(target = "linuxX64")
    val result =
      applyEffectiveTarget(
        rawConfig = raw,
        override = null,
        command = TargetCommand.Test,
        hostTarget = "linuxX64",
      )
    assertEquals("linuxX64", result.config.build.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun buildNeverAppliesHostDefaultSwitch() {
    val raw = minimalConfig(target = "linuxX64")
    val result =
      applyEffectiveTarget(
        rawConfig = raw,
        override = null,
        command = TargetCommand.Build,
        hostTarget = "macosArm64",
      )
    assertEquals("linuxX64", result.config.build.target)
    assertNull(result.noticeText)
    assertNull(result.warningText)
  }

  @Test
  fun unknownHostFallsBackToConfigWithWarningForTest() {
    val raw = minimalConfig(target = "linuxX64")
    val result =
      applyEffectiveTarget(
        rawConfig = raw,
        override = null,
        command = TargetCommand.Test,
        hostTarget = null,
      )
    assertEquals("linuxX64", result.config.build.target)
    val warning = assertNotNull(result.warningText)
    assertEquals(true, "linuxX64" in warning)
  }

  @Test
  fun rewritePreservesOtherBuildFields() {
    val raw =
      KoltConfig(
        name = "it",
        version = "1.2.3",
        kotlin = KotlinSection(version = "2.3.20"),
        build =
          BuildSection(
            target = "linuxX64",
            jvmTarget = "21",
            jdk = "21",
            main = "AppKt",
            sources = listOf("src/main"),
            testSources = listOf("src/test"),
            resources = listOf("res"),
            testResources = listOf("test-res"),
          ),
      )
    val result =
      applyEffectiveTarget(
        rawConfig = raw,
        override = "macosArm64",
        command = TargetCommand.Build,
        hostTarget = "linuxX64",
      )
    val build = result.config.build
    assertEquals("macosArm64", build.target)
    assertEquals("21", build.jvmTarget)
    assertEquals("21", build.jdk)
    assertEquals("AppKt", build.main)
    assertEquals(listOf("src/main"), build.sources)
    assertEquals(listOf("src/test"), build.testSources)
    assertEquals(listOf("res"), build.resources)
    assertEquals(listOf("test-res"), build.testResources)
    assertEquals("it", result.config.name)
    assertEquals("1.2.3", result.config.version)
  }

  private fun minimalConfig(target: String): KoltConfig =
    KoltConfig(
      name = "it",
      version = "0.0.0",
      kotlin = KotlinSection(version = "2.3.20"),
      build = BuildSection(target = target, main = "AppKt", sources = emptyList()),
    )
}
