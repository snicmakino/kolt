package kolt.cli

import com.github.michaelbull.result.getOrElse
import kolt.build.cinteropCommand
import kolt.build.cinteropOutputKlibPath
import kolt.build.effectiveSourceDirs
import kolt.config.parseConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Integration test for the `--target` rewrite seam. Locks the invariant that `applyEffectiveTarget`
 * at the CLI entry produces an effective `KoltConfig` whose `build.target` is the single source of
 * truth read by the downstream helpers (`effectiveSourceDirs`, `cinteropCommand`,
 * `cinteropOutputKlibPath`).
 *
 * Run as an in-process IT (not a kolt subprocess): a real cross-target build from a linuxX64 dev
 * host cannot complete because the Apple SDK is absent; what this test verifies is that the seam
 * threads through every downstream helper a real build would call, not that konanc itself succeeds.
 *
 * Requirements: 1.3 (overlay follows effective target), 1.4 (cinterop / klib path follow effective
 * target), 2.4 (overlay-less target is allowed), 3.1 (host-default switch), 5.1 (switch notice),
 * 6.3 (overlay-less project unchanged).
 */
class BuildCommandsTargetIT {

  // Case 1 (Req 1.3, 1.4): `kolt build --target macosArm64` against a project
  // with overlays for both linuxX64 (the [build] target) and macosArm64.
  // After applyEffectiveTarget rewrites the config, the downstream helpers
  // must observe the macosArm64 leaf source dir and a macos_arm64 cinterop
  // argv — the overlay path that fixes #494's compilerOpts.linux_x64 leak.
  @Test
  fun buildOverridePropagatesToSourceSetsAndCinterop() {
    val raw =
      parseConfig(
          """
            name = "demo"
            version = "0.1.0"

            [kotlin]
            version = "2.3.20"

            [build]
            target = "linuxX64"
            main = "com.example.main"
            sources = ["src/commonMain/kotlin"]

            [build.targets.linuxX64]
            sources = ["src/linuxMain/kotlin"]

            [build.targets.macosArm64]
            sources = ["src/darwinMain/kotlin"]

            [[cinterop]]
            name = "libcurl"
            def = "src/nativeInterop/cinterop/libcurl.def"
          """
            .trimIndent()
        )
        .getOrElse { error("fixture parse failed: $it") }

    val effective =
      applyEffectiveTarget(
        rawConfig = raw,
        override = "macosArm64",
        command = TargetCommand.Build,
        hostTarget = "linuxX64",
      )

    assertEquals("macosArm64", effective.config.build.target)
    assertNull(effective.noticeText)
    assertNull(effective.warningText)

    val sourceDirs = effectiveSourceDirs(effective.config)
    assertTrue(
      "src/darwinMain/kotlin" in sourceDirs,
      "expected darwinMain leaf to be active under macosArm64 override; got $sourceDirs",
    )
    assertTrue(
      "src/linuxMain/kotlin" !in sourceDirs,
      "expected linuxMain leaf to be excluded under macosArm64 override; got $sourceDirs",
    )
    assertTrue(
      "src/commonMain/kotlin" in sourceDirs,
      "expected commonMain shared sources to be retained; got $sourceDirs",
    )

    val cinteropEntry = effective.config.cinterop.single()
    val cmd =
      cinteropCommand(
        cinteropEntry,
        target = effective.config.build.target,
        cinteropPath = "/dev/null/cinterop",
        konanDataDir = "/managed/konan data",
      )
    val targetFlagIndex = cmd.args.indexOf("-target")
    assertTrue(targetFlagIndex >= 0, "expected -target flag in cinterop argv: ${cmd.args}")
    assertEquals(
      "macos_arm64",
      cmd.args[targetFlagIndex + 1],
      "expected konanc -target arg to follow the override; got ${cmd.args}",
    )
  }

  // Case 2 (Req 1.4): the cinterop klib output path is partitioned per target
  // (`build/<target>/<entry>.klib`). The override must reach that path
  // computation so a fresh `--target macosArm64` build does not silently
  // reuse a linuxX64-shaped klib in `build/linuxX64/`.
  @Test
  fun buildOverridePropagatesToCinteropKlibPath() {
    val raw =
      parseConfig(
          """
            name = "demo"
            version = "0.1.0"

            [kotlin]
            version = "2.3.20"

            [build]
            target = "linuxX64"
            main = "com.example.main"
            sources = ["src/commonMain/kotlin"]

            [build.targets.linuxX64]
            sources = ["src/linuxMain/kotlin"]

            [build.targets.macosArm64]
            sources = ["src/darwinMain/kotlin"]

            [[cinterop]]
            name = "libcurl"
            def = "src/nativeInterop/cinterop/libcurl.def"
          """
            .trimIndent()
        )
        .getOrElse { error("fixture parse failed: $it") }

    val effective =
      applyEffectiveTarget(
        rawConfig = raw,
        override = "macosArm64",
        command = TargetCommand.Build,
        hostTarget = "linuxX64",
      )

    val cinteropEntry = effective.config.cinterop.single()
    val klibPath = cinteropOutputKlibPath(cinteropEntry, target = effective.config.build.target)
    assertTrue(
      "macosArm64" in klibPath,
      "expected cinterop klib path to be partitioned under macosArm64; got $klibPath",
    )
    assertTrue(
      "linuxX64" !in klibPath,
      "expected cinterop klib path to not contain the configured linuxX64 segment; got $klibPath",
    )
  }

  // Case 3 (Req 3.1, 5.1, 2.4): host-default switch on `kolt test`. With no
  // override and a host that is incompatible with [build] target, the
  // effective config flips to the host target and a one-line notice surfaces
  // for the user. The (host-default) target has no overlay declared, so
  // effectiveSourceDirs reduces to the base [build] sources — proving the
  // missing overlay is silently accepted (Req 2.4).
  @Test
  fun testHostDefaultSwitchPropagatesAndSurfacesNotice() {
    val raw =
      parseConfig(
          """
            name = "demo"
            version = "0.1.0"

            [kotlin]
            version = "2.3.20"

            [build]
            target = "linuxX64"
            main = "com.example.main"
            sources = ["src/commonMain/kotlin"]

            [build.targets.linuxX64]
            sources = ["src/linuxMain/kotlin"]
          """
            .trimIndent()
        )
        .getOrElse { error("fixture parse failed: $it") }

    val effective =
      applyEffectiveTarget(
        rawConfig = raw,
        override = null,
        command = TargetCommand.Test,
        hostTarget = "macosArm64",
      )

    assertEquals("macosArm64", effective.config.build.target)
    val notice = assertNotNull(effective.noticeText)
    assertTrue(
      "macosArm64" in notice,
      "expected notice to mention the host target macosArm64; got '$notice'",
    )
    assertTrue(
      "linuxX64" in notice,
      "expected notice to mention the configured linuxX64; got '$notice'",
    )
    assertNull(effective.warningText)

    val sourceDirs = effectiveSourceDirs(effective.config)
    assertEquals(
      listOf("src/commonMain/kotlin"),
      sourceDirs,
      "expected base sources only when host-default target has no overlay (Req 2.4)",
    )
  }

  // Case 4 (Req 6.3): a project without any [build.targets.X] block is
  // indistinguishable from an overlay-declared project that simply lacks an
  // entry for the override target — `kolt build --target macosArm64` must
  // succeed silently (no error, no warning) and the source set must collapse
  // to the base sources.
  @Test
  fun overrideOnOverlayLessProjectFallsBackToBaseSourcesSilently() {
    val raw =
      parseConfig(
          """
            name = "demo"
            version = "0.1.0"

            [kotlin]
            version = "2.3.20"

            [build]
            target = "linuxX64"
            main = "com.example.main"
            sources = ["src/nativeMain/kotlin"]
          """
            .trimIndent()
        )
        .getOrElse { error("fixture parse failed: $it") }

    val effective =
      applyEffectiveTarget(
        rawConfig = raw,
        override = "macosArm64",
        command = TargetCommand.Build,
        hostTarget = "linuxX64",
      )

    assertEquals("macosArm64", effective.config.build.target)
    assertNull(effective.noticeText)
    assertNull(effective.warningText)
    assertEquals(
      listOf("src/nativeMain/kotlin"),
      effectiveSourceDirs(effective.config),
      "overlay-less project must emit exactly the base [build] sources (Req 6.3)",
    )
  }
}
