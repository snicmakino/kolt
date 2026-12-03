package kolt.resolve

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.config.Repository
import kolt.infra.DownloadError
import kolt.infra.MkdirFailed
import kolt.infra.OpenFailed
import kolt.infra.Sha256Error
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class TransitiveResolverTest {

  @Test
  fun resolveWithNoTransitiveDeps() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val pomXml =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>lib</artifactId>
                <version>1.0.0</version>
            </project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1"),
        pomContents = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to pomXml),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(1, resolved.deps.size)
    assertEquals("com.example:lib", resolved.deps[0].groupArtifact)
    assertFalse(resolved.deps[0].transitive)
  }

  @Test
  fun resolveSingleTransitiveDep() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val libPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>lib</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>transitive</artifactId>
                        <version>2.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val transitivePom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>transitive</artifactId>
                <version>2.0.0</version>
            </project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1",
            "/cache/com/example/transitive/2.0.0/transitive-2.0.0.jar" to "hash2",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to libPom,
            "/cache/com/example/transitive/2.0.0/transitive-2.0.0.pom" to transitivePom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(2, resolved.deps.size)

    val direct = resolved.deps.first { it.groupArtifact == "com.example:lib" }
    assertFalse(direct.transitive)

    val transitive = resolved.deps.first { it.groupArtifact == "com.example:transitive" }
    assertTrue(transitive.transitive)
    assertEquals("2.0.0", transitive.version)
  }

  @Test
  fun diamondDependencyHighestVersionWins() {
    val config =
      testConfig()
        .copy(dependencies = mapOf("com.example:a" to "1.0.0", "com.example:b" to "1.0.0"))
    val aPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>a</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>c</artifactId>
                        <version>1.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val bPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>b</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>c</artifactId>
                        <version>2.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val c1Pom =
      """
            <project><groupId>com.example</groupId><artifactId>c</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()
    val c2Pom =
      """
            <project><groupId>com.example</groupId><artifactId>c</artifactId><version>2.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/a/1.0.0/a-1.0.0.jar" to "hashA",
            "/cache/com/example/b/1.0.0/b-1.0.0.jar" to "hashB",
            "/cache/com/example/c/2.0.0/c-2.0.0.jar" to "hashC2",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/a/1.0.0/a-1.0.0.pom" to aPom,
            "/cache/com/example/b/1.0.0/b-1.0.0.pom" to bPom,
            "/cache/com/example/c/1.0.0/c-1.0.0.pom" to c1Pom,
            "/cache/com/example/c/2.0.0/c-2.0.0.pom" to c2Pom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    val c = resolved.deps.first { it.groupArtifact == "com.example:c" }
    assertEquals("2.0.0", c.version)
  }

  @Test
  fun scopeFilteringSkipsTestAndProvided() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val libPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>lib</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>compile-dep</artifactId>
                        <version>1.0.0</version>
                    </dependency>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>runtime-dep</artifactId>
                        <version>1.0.0</version>
                        <scope>runtime</scope>
                    </dependency>
                    <dependency>
                        <groupId>junit</groupId>
                        <artifactId>junit</artifactId>
                        <version>4.13.2</version>
                        <scope>test</scope>
                    </dependency>
                    <dependency>
                        <groupId>javax.servlet</groupId>
                        <artifactId>servlet-api</artifactId>
                        <version>3.0</version>
                        <scope>provided</scope>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val compilePom =
      """
            <project><groupId>com.example</groupId><artifactId>compile-dep</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()
    val runtimePom =
      """
            <project><groupId>com.example</groupId><artifactId>runtime-dep</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1",
            "/cache/com/example/compile-dep/1.0.0/compile-dep-1.0.0.jar" to "hash2",
            "/cache/com/example/runtime-dep/1.0.0/runtime-dep-1.0.0.jar" to "hash3",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to libPom,
            "/cache/com/example/compile-dep/1.0.0/compile-dep-1.0.0.pom" to compilePom,
            "/cache/com/example/runtime-dep/1.0.0/runtime-dep-1.0.0.pom" to runtimePom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(3, resolved.deps.size)
    val names = resolved.deps.map { it.groupArtifact }.toSet()
    assertTrue("com.example:compile-dep" in names)
    assertTrue("com.example:runtime-dep" in names)
    assertFalse("junit:junit" in names)
    assertFalse("javax.servlet:servlet-api" in names)
  }

  @Test
  fun testSeedsArriveAsOriginTestInResolvedDeps() {
    val config = testConfig().copy(dependencies = mapOf("com.example:main-lib" to "1.0.0"))
    val mainPom =
      """
            <project><groupId>com.example</groupId><artifactId>main-lib</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()
    val testPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>test-lib</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>test-child</artifactId>
                        <version>1.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val testChildPom =
      """
            <project><groupId>com.example</groupId><artifactId>test-child</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/main-lib/1.0.0/main-lib-1.0.0.jar" to "hashMain",
            "/cache/com/example/test-lib/1.0.0/test-lib-1.0.0.jar" to "hashTest",
            "/cache/com/example/test-child/1.0.0/test-child-1.0.0.jar" to "hashTestChild",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/main-lib/1.0.0/main-lib-1.0.0.pom" to mainPom,
            "/cache/com/example/test-lib/1.0.0/test-lib-1.0.0.pom" to testPom,
            "/cache/com/example/test-child/1.0.0/test-child-1.0.0.pom" to testChildPom,
          ),
      )
    val result =
      resolveTransitive(
        config,
        existingLock = null,
        cacheBase = "/cache",
        deps = deps,
        testSeeds = mapOf("com.example:test-lib" to "1.0.0"),
      )
    val resolved = assertNotNull(result.get())
    assertEquals(3, resolved.deps.size)
    val mainLib = resolved.deps.first { it.groupArtifact == "com.example:main-lib" }
    assertEquals(Origin.MAIN, mainLib.origin)
    val testLib = resolved.deps.first { it.groupArtifact == "com.example:test-lib" }
    assertEquals(Origin.TEST, testLib.origin)
    val testChild = resolved.deps.first { it.groupArtifact == "com.example:test-child" }
    assertEquals(Origin.TEST, testChild.origin)
  }

  // Pins the `mainSeeds` plumbing: `resolveTransitive` previously hard-coded
  // `mainSeeds = config.dependencies`, silently dropping any caller-provided
  // seeds (issue #287 follow-on — auto-inject of `kotlin-stdlib` was computed
  // upstream but ignored here). A regression would resolve zero deps when
  // `config.dependencies` is empty regardless of the explicit `mainSeeds`.
  @Test
  fun explicitMainSeedsOverrideEmptyConfigDependencies() {
    val config = testConfig().copy(dependencies = emptyMap())
    val seedPom =
      """
            <project><groupId>com.example</groupId><artifactId>seed-only</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf("/cache/com/example/seed-only/1.0.0/seed-only-1.0.0.jar" to "hashSeed"),
        pomContents = mapOf("/cache/com/example/seed-only/1.0.0/seed-only-1.0.0.pom" to seedPom),
      )
    val result =
      resolveTransitive(
        config,
        existingLock = null,
        cacheBase = "/cache",
        deps = deps,
        mainSeeds = mapOf("com.example:seed-only" to "1.0.0"),
      )
    val resolved = assertNotNull(result.get())
    assertEquals(1, resolved.deps.size)
    val seed = resolved.deps[0]
    assertEquals("com.example:seed-only", seed.groupArtifact)
    assertEquals("1.0.0", seed.version)
    assertEquals(Origin.MAIN, seed.origin)
    assertFalse(seed.transitive, "explicit main seed must materialize as a direct dep")
  }

  @Test
  fun testSeedOverlappingMainIsDroppedWithMainOriginPreserved() {
    val config = testConfig().copy(dependencies = mapOf("com.example:shared" to "1.0.0"))
    val sharedPom =
      """
            <project><groupId>com.example</groupId><artifactId>shared</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results = mapOf("/cache/com/example/shared/1.0.0/shared-1.0.0.jar" to "hashShared"),
        pomContents = mapOf("/cache/com/example/shared/1.0.0/shared-1.0.0.pom" to sharedPom),
      )
    val result =
      resolveTransitive(
        config,
        existingLock = null,
        cacheBase = "/cache",
        deps = deps,
        testSeeds = mapOf("com.example:shared" to "1.0.0"),
      )
    val resolved = assertNotNull(result.get())
    assertEquals(1, resolved.deps.size)
    val shared = resolved.deps[0]
    assertEquals("com.example:shared", shared.groupArtifact)
    assertEquals(Origin.MAIN, shared.origin)
  }

  @Test
  fun optionalDepsAreSkipped() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val libPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>lib</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>required</artifactId>
                        <version>1.0.0</version>
                    </dependency>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>optional-lib</artifactId>
                        <version>1.0.0</version>
                        <optional>true</optional>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val requiredPom =
      """
            <project><groupId>com.example</groupId><artifactId>required</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1",
            "/cache/com/example/required/1.0.0/required-1.0.0.jar" to "hash2",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to libPom,
            "/cache/com/example/required/1.0.0/required-1.0.0.pom" to requiredPom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(2, resolved.deps.size)
    val names = resolved.deps.map { it.groupArtifact }.toSet()
    assertTrue("com.example:required" in names)
    assertFalse("com.example:optional-lib" in names)
  }

  @Test
  fun cycleDetection() {
    val config = testConfig().copy(dependencies = mapOf("com.example:a" to "1.0.0"))
    val aPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>a</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>b</artifactId>
                        <version>1.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val bPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>b</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>a</artifactId>
                        <version>1.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/a/1.0.0/a-1.0.0.jar" to "hashA",
            "/cache/com/example/b/1.0.0/b-1.0.0.jar" to "hashB",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/a/1.0.0/a-1.0.0.pom" to aPom,
            "/cache/com/example/b/1.0.0/b-1.0.0.pom" to bPom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(2, resolved.deps.size)
  }

  @Test
  fun parentPomVersionInheritance() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val libPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>lib</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>child</artifactId>
                        <version>1.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val childPom =
      """
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent-pom</artifactId>
                    <version>1.0.0</version>
                </parent>
                <artifactId>child</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>managed</artifactId>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val parentPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent-pom</artifactId>
                <version>1.0.0</version>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>managed</artifactId>
                            <version>3.0.0</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
        """
        .trimIndent()
    val managedPom =
      """
            <project><groupId>com.example</groupId><artifactId>managed</artifactId><version>3.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1",
            "/cache/com/example/child/1.0.0/child-1.0.0.jar" to "hash2",
            "/cache/com/example/managed/3.0.0/managed-3.0.0.jar" to "hash3",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to libPom,
            "/cache/com/example/child/1.0.0/child-1.0.0.pom" to childPom,
            "/cache/com/example/parent-pom/1.0.0/parent-pom-1.0.0.pom" to parentPom,
            "/cache/com/example/managed/3.0.0/managed-3.0.0.pom" to managedPom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    val managed = resolved.deps.first { it.groupArtifact == "com.example:managed" }
    assertEquals("3.0.0", managed.version)
  }

  @Test
  fun transitiveDepVersionInterpolatesFromParentProperty() {
    val config = testConfig().copy(dependencies = mapOf("com.example:databind" to "2.15.3"))
    val databindPom =
      """
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>bom</artifactId>
                    <version>1.0.0</version>
                </parent>
                <artifactId>databind</artifactId>
                <version>2.15.3</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>core</artifactId>
                        <version>${'$'}{prop.core}</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val bomPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>bom</artifactId>
                <version>1.0.0</version>
                <properties>
                    <prop.core>2.15.3</prop.core>
                </properties>
            </project>
        """
        .trimIndent()
    val corePom =
      """
            <project><groupId>com.example</groupId><artifactId>core</artifactId><version>2.15.3</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/databind/2.15.3/databind-2.15.3.jar" to "hash1",
            "/cache/com/example/core/2.15.3/core-2.15.3.jar" to "hash2",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/databind/2.15.3/databind-2.15.3.pom" to databindPom,
            "/cache/com/example/bom/1.0.0/bom-1.0.0.pom" to bomPom,
            "/cache/com/example/core/2.15.3/core-2.15.3.pom" to corePom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    val core = resolved.deps.first { it.groupArtifact == "com.example:core" }
    assertEquals("2.15.3", core.version)
  }

  @Test
  fun transitiveDepVersionResolvesFromImportScopeBom() {
    val config = testConfig().copy(dependencies = mapOf("com.example:app" to "1.0.0"))
    val appPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>app</artifactId>
                <version>1.0.0</version>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>bom</artifactId>
                            <version>1.0.0</version>
                            <type>pom</type>
                            <scope>import</scope>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>core</artifactId>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val bomPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>bom</artifactId>
                <version>1.0.0</version>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>core</artifactId>
                            <version>2.15.3</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
        """
        .trimIndent()
    val corePom =
      """
            <project><groupId>com.example</groupId><artifactId>core</artifactId><version>2.15.3</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/app/1.0.0/app-1.0.0.jar" to "hash1",
            "/cache/com/example/core/2.15.3/core-2.15.3.jar" to "hash2",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/app/1.0.0/app-1.0.0.pom" to appPom,
            "/cache/com/example/bom/1.0.0/bom-1.0.0.pom" to bomPom,
            "/cache/com/example/core/2.15.3/core-2.15.3.pom" to corePom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    val core = resolved.deps.first { it.groupArtifact == "com.example:core" }
    assertEquals("2.15.3", core.version)
  }

  @Test
  fun directDepsWinOverTransitiveVersionConflict() {
    val config =
      testConfig()
        .copy(dependencies = mapOf("com.example:a" to "1.0.0", "com.example:c" to "1.0.0"))
    val aPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>a</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>c</artifactId>
                        <version>2.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val c1Pom =
      """
            <project><groupId>com.example</groupId><artifactId>c</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/a/1.0.0/a-1.0.0.jar" to "hashA",
            "/cache/com/example/c/1.0.0/c-1.0.0.jar" to "hashC",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/a/1.0.0/a-1.0.0.pom" to aPom,
            "/cache/com/example/c/1.0.0/c-1.0.0.pom" to c1Pom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    val c = resolved.deps.first { it.groupArtifact == "com.example:c" }
    assertEquals("1.0.0", c.version)
    assertFalse(c.transitive)
  }

  @Test
  fun multiLevelTransitivity() {
    val config = testConfig().copy(dependencies = mapOf("com.example:a" to "1.0.0"))
    val aPom =
      """
            <project>
                <groupId>com.example</groupId><artifactId>a</artifactId><version>1.0.0</version>
                <dependencies>
                    <dependency><groupId>com.example</groupId><artifactId>b</artifactId><version>1.0.0</version></dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val bPom =
      """
            <project>
                <groupId>com.example</groupId><artifactId>b</artifactId><version>1.0.0</version>
                <dependencies>
                    <dependency><groupId>com.example</groupId><artifactId>c</artifactId><version>1.0.0</version></dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val cPom =
      """
            <project><groupId>com.example</groupId><artifactId>c</artifactId><version>1.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/a/1.0.0/a-1.0.0.jar" to "hashA",
            "/cache/com/example/b/1.0.0/b-1.0.0.jar" to "hashB",
            "/cache/com/example/c/1.0.0/c-1.0.0.jar" to "hashC",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/a/1.0.0/a-1.0.0.pom" to aPom,
            "/cache/com/example/b/1.0.0/b-1.0.0.pom" to bPom,
            "/cache/com/example/c/1.0.0/c-1.0.0.pom" to cPom,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(3, resolved.deps.size)
    val names = resolved.deps.map { it.groupArtifact }.toSet()
    assertTrue("com.example:a" in names)
    assertTrue("com.example:b" in names)
    assertTrue("com.example:c" in names)
  }

  @Test
  fun pomLookupCachesSharedParentPom() {
    val config =
      testConfig()
        .copy(
          dependencies = mapOf("com.example:child-a" to "1.0.0", "com.example:child-b" to "1.0.0")
        )
    val childAPom =
      """
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0.0</version>
                </parent>
                <artifactId>child-a</artifactId>
                <dependencies>
                    <dependency><groupId>com.example</groupId><artifactId>util</artifactId></dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val childBPom =
      """
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0.0</version>
                </parent>
                <artifactId>child-b</artifactId>
                <dependencies>
                    <dependency><groupId>com.example</groupId><artifactId>util</artifactId></dependency>
                </dependencies>
            </project>
        """
        .trimIndent()
    val parentPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1.0.0</version>
                <dependencyManagement>
                    <dependencies>
                        <dependency><groupId>com.example</groupId><artifactId>util</artifactId><version>2.0.0</version></dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
        """
        .trimIndent()
    val utilPom =
      """
            <project><groupId>com.example</groupId><artifactId>util</artifactId><version>2.0.0</version></project>
        """
        .trimIndent()

    val readCounts = mutableMapOf<String, Int>()
    val deps =
      countingDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/child-a/1.0.0/child-a-1.0.0.jar" to "hashA",
            "/cache/com/example/child-b/1.0.0/child-b-1.0.0.jar" to "hashB",
            "/cache/com/example/util/2.0.0/util-2.0.0.jar" to "hashU",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/child-a/1.0.0/child-a-1.0.0.pom" to childAPom,
            "/cache/com/example/child-b/1.0.0/child-b-1.0.0.pom" to childBPom,
            "/cache/com/example/parent/1.0.0/parent-1.0.0.pom" to parentPom,
            "/cache/com/example/util/2.0.0/util-2.0.0.pom" to utilPom,
          ),
        readCounts = readCounts,
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    assertNotNull(result.get())
    val parentReads = readCounts["/cache/com/example/parent/1.0.0/parent-1.0.0.pom"] ?: 0
    assertEquals(1, parentReads, "Shared parent POM should be read exactly once")
  }

  @Test
  fun kmpLibraryRedirectsToJvmArtifact() {
    val config = testConfig().copy(dependencies = mapOf("com.example:kmp-lib" to "1.0.0"))

    val moduleJson =
      """
        {
          "formatVersion": "1.1",
          "component": { "group": "com.example", "module": "kmp-lib", "version": "1.0.0" },
          "variants": [
            {
              "name": "jvmApiElements-published",
              "attributes": { "org.jetbrains.kotlin.platform.type": "jvm" },
              "available-at": {
                "url": "../../kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.module",
                "group": "com.example",
                "module": "kmp-lib-jvm",
                "version": "1.0.0"
              }
            }
          ]
        }
        """
        .trimIndent()

    val jvmPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>kmp-lib-jvm</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>util</artifactId>
                        <version>2.0.0</version>
                    </dependency>
                </dependencies>
            </project>
        """
        .trimIndent()

    val utilPom =
      """
            <project><groupId>com.example</groupId><artifactId>util</artifactId><version>2.0.0</version></project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.jar" to "hashKmp",
            "/cache/com/example/util/2.0.0/util-2.0.0.jar" to "hashUtil",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/kmp-lib/1.0.0/kmp-lib-1.0.0.module" to moduleJson,
            "/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.pom" to jvmPom,
            "/cache/com/example/util/2.0.0/util-2.0.0.pom" to utilPom,
          ),
      )

    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())

    val kmpDep = resolved.deps.first { it.groupArtifact == "com.example:kmp-lib" }
    assertEquals("/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.jar", kmpDep.cachePath)
    assertFalse(kmpDep.transitive)

    val util = resolved.deps.first { it.groupArtifact == "com.example:util" }
    assertEquals("2.0.0", util.version)
    assertTrue(util.transitive)
  }

  @Test
  fun nonKmpLibraryIgnoresModuleFile() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val libPom =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>lib</artifactId>
                <version>1.0.0</version>
            </project>
        """
        .trimIndent()
    val moduleJson =
      """
        {
          "formatVersion": "1.1",
          "variants": [
            {
              "name": "apiElements",
              "attributes": { "org.gradle.usage": "java-api" },
              "dependencies": []
            }
          ]
        }
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1"),
        pomContents =
          mapOf(
            "/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to libPom,
            "/cache/com/example/lib/1.0.0/lib-1.0.0.module" to moduleJson,
          ),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(1, resolved.deps.size)
    assertEquals("/cache/com/example/lib/1.0.0/lib-1.0.0.jar", resolved.deps[0].cachePath)
  }

  @Test
  fun mixedKmpAndNonKmpDependencies() {
    val config =
      testConfig()
        .copy(
          dependencies = mapOf("com.example:kmp-lib" to "1.0.0", "com.example:plain-lib" to "2.0.0")
        )

    val kmpModuleJson =
      """
        {
          "formatVersion": "1.1",
          "variants": [
            {
              "name": "jvmApiElements-published",
              "attributes": { "org.jetbrains.kotlin.platform.type": "jvm" },
              "available-at": {
                "url": "../../kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.module",
                "group": "com.example",
                "module": "kmp-lib-jvm",
                "version": "1.0.0"
              }
            }
          ]
        }
        """
        .trimIndent()

    val jvmPom =
      """
            <project>
                <groupId>com.example</groupId><artifactId>kmp-lib-jvm</artifactId><version>1.0.0</version>
            </project>
        """
        .trimIndent()

    val plainPom =
      """
            <project>
                <groupId>com.example</groupId><artifactId>plain-lib</artifactId><version>2.0.0</version>
            </project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results =
          mapOf(
            "/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.jar" to "hashKmp",
            "/cache/com/example/plain-lib/2.0.0/plain-lib-2.0.0.jar" to "hashPlain",
          ),
        pomContents =
          mapOf(
            "/cache/com/example/kmp-lib/1.0.0/kmp-lib-1.0.0.module" to kmpModuleJson,
            "/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.pom" to jvmPom,
            "/cache/com/example/plain-lib/2.0.0/plain-lib-2.0.0.pom" to plainPom,
          ),
      )

    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(2, resolved.deps.size)

    val kmp = resolved.deps.first { it.groupArtifact == "com.example:kmp-lib" }
    assertEquals("/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.jar", kmp.cachePath)

    val plain = resolved.deps.first { it.groupArtifact == "com.example:plain-lib" }
    assertEquals("/cache/com/example/plain-lib/2.0.0/plain-lib-2.0.0.jar", plain.cachePath)
  }

  @Test
  fun kmpRedirectWithExistingLockfile() {
    val config = testConfig().copy(dependencies = mapOf("com.example:kmp-lib" to "1.0.0"))
    val lock =
      Lockfile(
        version = 2,
        kotlin = "2.1.0",
        jvmTarget = "17",
        dependencies = mapOf("com.example:kmp-lib" to LockEntry("1.0.0", "hashKmp")),
      )

    val kmpModuleJson =
      """
        {
          "formatVersion": "1.1",
          "variants": [
            {
              "name": "jvmApiElements-published",
              "attributes": { "org.jetbrains.kotlin.platform.type": "jvm" },
              "available-at": {
                "url": "../../kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.module",
                "group": "com.example",
                "module": "kmp-lib-jvm",
                "version": "1.0.0"
              }
            }
          ]
        }
        """
        .trimIndent()

    val jvmPom =
      """
            <project>
                <groupId>com.example</groupId><artifactId>kmp-lib-jvm</artifactId><version>1.0.0</version>
            </project>
        """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        cachedFiles =
          mutableSetOf(
            "/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.jar",
            "/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.pom",
          ),
        sha256Results =
          mapOf("/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.jar" to "hashKmp"),
        pomContents =
          mapOf(
            "/cache/com/example/kmp-lib/1.0.0/kmp-lib-1.0.0.module" to kmpModuleJson,
            "/cache/com/example/kmp-lib-jvm/1.0.0/kmp-lib-jvm-1.0.0.pom" to jvmPom,
          ),
      )

    val result = resolveTransitive(config, lock, "/cache", deps)
    val resolved = assertNotNull(result.get())
    assertEquals(1, resolved.deps.size)
    assertFalse(resolved.lockChanged)
  }

  private fun fakeTransitiveDeps(
    cachedFiles: MutableSet<String> = mutableSetOf(),
    sha256Results: Map<String, String> = emptyMap(),
    pomContents: Map<String, String> = emptyMap(),
    downloadErrors: Map<String, DownloadError> = emptyMap(),
  ): ResolverDeps {
    return object : ResolverDeps {
      override fun fileExists(path: String): Boolean = path in cachedFiles

      override fun ensureDirectoryRecursive(path: String): Result<Unit, MkdirFailed> = Ok(Unit)

      override fun downloadFile(
        url: String,
        destPath: String,
        headers: Map<String, String>?,
      ): Result<Unit, DownloadError> {
        val forcedError = downloadErrors[url]
        if (forcedError != null) return Err(forcedError)
        cachedFiles.add(destPath)
        return Ok(Unit)
      }

      override fun computeSha256(filePath: String): Result<String, Sha256Error> {
        val hash = sha256Results[filePath] ?: return Err(Sha256Error(filePath))
        return Ok(hash)
      }

      override fun readFileContent(path: String): Result<String, OpenFailed> {
        val content = pomContents[path] ?: return Err(OpenFailed(path))
        return Ok(content)
      }
    }
  }

  // Sources are fetched best-effort the first time a binary hits the
  // cache. All failures are silent (missing upstream sources are common
  // and must never fail the build); once the binary is warm we do not
  // re-probe, so a missing sources.jar on a warm cache stays missing
  // until the user clears the cache.
  @Test
  fun resolveSourcesPathReturnsCachedPathWhenAlreadyOnDisk() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val sourcesCachePath = "/cache/com/example/lib/1.0.0/lib-1.0.0-sources.jar"
    val deps = fakeTransitiveDeps(cachedFiles = mutableSetOf(sourcesCachePath))

    val result =
      resolveSourcesPath(
        coord,
        "/cache",
        listOf(Repository(name = "r", url = "https://r")),
        deps,
        binaryWasCached = true,
      )

    assertEquals(sourcesCachePath, result)
  }

  @Test
  fun resolveSourcesPathSkipsNetworkWhenBinaryWasCachedAndNoSourcesOnDisk() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val downloadedUrls = mutableListOf<String>()
    val deps =
      object : ResolverDeps {
        override fun fileExists(path: String): Boolean = false

        override fun ensureDirectoryRecursive(path: String): Result<Unit, MkdirFailed> = Ok(Unit)

        override fun downloadFile(
          url: String,
          destPath: String,
          headers: Map<String, String>?,
        ): Result<Unit, DownloadError> {
          downloadedUrls.add(url)
          return Ok(Unit)
        }

        override fun computeSha256(filePath: String): Result<String, Sha256Error> =
          Err(Sha256Error(filePath))

        override fun readFileContent(path: String): Result<String, OpenFailed> =
          Err(OpenFailed(path))
      }

    val result =
      resolveSourcesPath(
        coord,
        "/cache",
        listOf(Repository(name = "r", url = "https://r")),
        deps,
        binaryWasCached = true,
      )

    assertEquals(null, result)
    assertTrue(downloadedUrls.isEmpty(), "must not re-probe when binary was already cached")
  }

  @Test
  fun resolveSourcesPathDownloadsWhenBinaryWasFreshAndSourcesAvailable() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val deps = fakeTransitiveDeps()

    val result =
      resolveSourcesPath(
        coord,
        "/cache",
        listOf(Repository(name = "r", url = "https://r")),
        deps,
        binaryWasCached = false,
      )

    assertEquals("/cache/com/example/lib/1.0.0/lib-1.0.0-sources.jar", result)
  }

  @Test
  fun resolveSourcesPathReturnsNullOn404() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val sourcesUrl = "https://r/com/example/lib/1.0.0/lib-1.0.0-sources.jar"
    val deps =
      fakeTransitiveDeps(
        downloadErrors = mapOf(sourcesUrl to DownloadError.HttpFailed(sourcesUrl, 404))
      )

    val result =
      resolveSourcesPath(
        coord,
        "/cache",
        listOf(Repository(name = "r", url = "https://r")),
        deps,
        binaryWasCached = false,
      )

    assertEquals(null, result)
  }

  @Test
  fun resolveSourcesPathReturnsNullOnNetworkError() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val sourcesUrl = "https://r/com/example/lib/1.0.0/lib-1.0.0-sources.jar"
    val deps =
      fakeTransitiveDeps(
        downloadErrors = mapOf(sourcesUrl to DownloadError.NetworkError(sourcesUrl, "timeout"))
      )

    val result =
      resolveSourcesPath(
        coord,
        "/cache",
        listOf(Repository(name = "r", url = "https://r")),
        deps,
        binaryWasCached = false,
      )

    assertEquals(null, result)
  }

  @Test
  fun resolveTransitivePopulatesSourcesPathWhenAvailable() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val pomXml =
      """
        <project>
            <groupId>com.example</groupId>
            <artifactId>lib</artifactId>
            <version>1.0.0</version>
        </project>
      """
        .trimIndent()

    val deps =
      fakeTransitiveDeps(
        sha256Results = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1"),
        pomContents = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to pomXml),
      )
    val resolved = assertNotNull(resolveTransitive(config, null, "/cache", deps).get())

    assertEquals("/cache/com/example/lib/1.0.0/lib-1.0.0-sources.jar", resolved.deps[0].sourcesPath)
  }

  @Test
  fun resolveTransitiveLeavesSourcesPathNullWhen404() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val pomXml =
      """
        <project>
            <groupId>com.example</groupId>
            <artifactId>lib</artifactId>
            <version>1.0.0</version>
        </project>
      """
        .trimIndent()
    val sourcesUrl = "https://repo1.maven.org/maven2/com/example/lib/1.0.0/lib-1.0.0-sources.jar"

    val deps =
      fakeTransitiveDeps(
        sha256Results = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1"),
        pomContents = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to pomXml),
        downloadErrors = mapOf(sourcesUrl to DownloadError.HttpFailed(sourcesUrl, 404)),
      )
    val resolved = assertNotNull(resolveTransitive(config, null, "/cache", deps).get())

    assertEquals(null, resolved.deps[0].sourcesPath)
  }

  // A network error on the sources fetch must never cascade into a
  // binary-resolve failure. End-to-end pin for the silent-fail policy.
  @Test
  fun resolveTransitiveLeavesSourcesPathNullOnNetworkErrorWithoutFailingBinary() {
    val config = testConfig().copy(dependencies = mapOf("com.example:lib" to "1.0.0"))
    val pomXml =
      """
        <project>
            <groupId>com.example</groupId>
            <artifactId>lib</artifactId>
            <version>1.0.0</version>
        </project>
      """
        .trimIndent()
    val sourcesUrl = "https://repo1.maven.org/maven2/com/example/lib/1.0.0/lib-1.0.0-sources.jar"

    val deps =
      fakeTransitiveDeps(
        sha256Results = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.jar" to "hash1"),
        pomContents = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to pomXml),
        downloadErrors = mapOf(sourcesUrl to DownloadError.NetworkError(sourcesUrl, "timeout")),
      )
    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get(), "binary resolve must succeed even if sources errors")

    assertEquals(1, resolved.deps.size)
    assertEquals("com.example:lib", resolved.deps[0].groupArtifact)
    assertEquals("hash1", resolved.deps[0].sha256)
    assertEquals(null, resolved.deps[0].sourcesPath)
  }

  @Test
  fun downloadFromRepositoriesSucceedsOnFirstRepo() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val downloadedUrls = mutableListOf<String>()

    val result =
      downloadFromRepositories(
        repos =
          listOf(
            Repository(name = "r1", url = "https://repo1.example.com"),
            Repository(name = "r2", url = "https://repo2.example.com"),
          ),
        destPath = "/cache/lib.jar",
        urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
        download = { url, _, _ ->
          downloadedUrls.add(url)
          Ok(Unit)
        },
      )

    assertNotNull(result.get())
    assertEquals(1, downloadedUrls.size)
    assertEquals("https://repo1.example.com/com/example/lib/1.0.0/lib-1.0.0.jar", downloadedUrls[0])
  }

  @Test
  fun downloadFromRepositoriesFallsBackToSecondRepoOn404() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val downloadedUrls = mutableListOf<String>()
    val repo1Base = "https://repo1.example.com"
    val repo2Base = "https://repo2.example.com"

    val result =
      downloadFromRepositories(
        repos =
          listOf(
            Repository(name = "r1", url = repo1Base),
            Repository(name = "r2", url = repo2Base),
          ),
        destPath = "/cache/lib.jar",
        urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
        download = { url, _, _ ->
          downloadedUrls.add(url)
          if (url.startsWith(repo1Base)) Err(DownloadError.HttpFailed(url, 404)) else Ok(Unit)
        },
      )

    assertNotNull(result.get())
    assertEquals(2, downloadedUrls.size)
    assertEquals("https://repo1.example.com/com/example/lib/1.0.0/lib-1.0.0.jar", downloadedUrls[0])
    assertEquals("https://repo2.example.com/com/example/lib/1.0.0/lib-1.0.0.jar", downloadedUrls[1])
  }

  @Test
  fun downloadFromRepositoriesReturnsErrWhenAllRepos404() {
    val coord = Coordinate("com.example", "lib", "1.0.0")

    val result =
      downloadFromRepositories(
        repos =
          listOf(
            Repository(name = "r1", url = "https://repo1.example.com"),
            Repository(name = "r2", url = "https://repo2.example.com"),
          ),
        destPath = "/cache/lib.jar",
        urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
        download = { url, _, _ -> Err(DownloadError.HttpFailed(url, 404)) },
      )

    val failure = assertIs<RepositoryDownloadFailure.AllAttemptsFailed>(result.getError())
    assertEquals(2, failure.attempts.size)
    assertTrue(failure.attempts.all { it.error is DownloadError.HttpFailed })
    assertEquals(
      "https://repo1.example.com/com/example/lib/1.0.0/lib-1.0.0.jar",
      failure.attempts[0].url,
    )
    assertEquals(404, (failure.attempts[0].error as DownloadError.HttpFailed).statusCode)
    assertEquals(
      "https://repo2.example.com/com/example/lib/1.0.0/lib-1.0.0.jar",
      failure.attempts[1].url,
    )
  }

  @Test
  fun downloadFromRepositoriesFallsThroughOnTransientStatusAndNetworkError() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val failures =
      listOf<(String) -> DownloadError>(
        { DownloadError.HttpFailed(it, 429) },
        { DownloadError.HttpFailed(it, 502) },
        { DownloadError.HttpFailed(it, 503) },
        { DownloadError.HttpFailed(it, 504) },
        { DownloadError.NetworkError(it, "Connection timed out") },
      )
    for (failure in failures) {
      val touched = mutableListOf<String>()
      val result =
        downloadFromRepositories(
          repos =
            listOf(
              Repository(name = "central", url = "https://repo1.example.com"),
              Repository(name = "mirror", url = "https://repo2.example.com"),
            ),
          destPath = "/cache/lib.jar",
          urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
          download = { url, _, _ ->
            touched.add(url)
            if (url.startsWith("https://repo1.example.com")) Err(failure(url)) else Ok(Unit)
          },
        )

      assertNotNull(result.get(), "${failure("u")} must fall through to the next repository")
      assertEquals(2, touched.size)
    }
  }

  @Test
  fun downloadFromRepositoriesStopsOnOtherHttpStatusAndLocalWriteFailure() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val failures =
      listOf<(String) -> DownloadError>(
        { DownloadError.HttpFailed(it, 500) },
        { DownloadError.WriteFailed("/cache/lib.jar") },
      )
    for (failure in failures) {
      val result =
        downloadFromRepositories(
          repos =
            listOf(
              Repository(name = "central", url = "https://repo1.example.com"),
              Repository(name = "mirror", url = "https://repo2.example.com"),
            ),
          destPath = "/cache/lib.jar",
          urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
          download = { url, _, _ ->
            if (url.startsWith("https://repo1.example.com")) Err(failure(url))
            else fail("${failure(url)} must not fall through")
          },
        )

      val error = assertIs<RepositoryDownloadFailure.AllAttemptsFailed>(result.getError())
      assertEquals(1, error.attempts.size)
    }
  }

  @Test
  fun downloadFromRepositoriesRecordsEveryRepositoryWhenAllFail() {
    val coord = Coordinate("com.example", "lib", "1.0.0")

    val result =
      downloadFromRepositories(
        repos =
          listOf(
            Repository(name = "r1", url = "https://repo1.example.com"),
            Repository(name = "r2", url = "https://repo2.example.com"),
            Repository(name = "r3", url = "https://repo3.example.com"),
          ),
        destPath = "/cache/lib.jar",
        urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
        download = { url, _, _ ->
          when {
            url.startsWith("https://repo1.example.com") -> Err(DownloadError.HttpFailed(url, 404))
            url.startsWith("https://repo2.example.com") -> Err(DownloadError.HttpFailed(url, 429))
            else -> Err(DownloadError.NetworkError(url, "Connection timed out"))
          }
        },
      )

    val failure = assertIs<RepositoryDownloadFailure.AllAttemptsFailed>(result.getError())
    assertEquals(listOf("r1", "r2", "r3"), failure.attempts.map { it.repositoryName })
    assertEquals(429, (failure.attempts[1].error as DownloadError.HttpFailed).statusCode)
    assertIs<DownloadError.NetworkError>(failure.attempts[2].error)
  }

  @Test
  fun downloadFromRepositoriesEmptyReposSurfacesAsNoRepositoriesConfigured() {
    val coord = Coordinate("com.example", "lib", "1.0.0")

    val result =
      downloadFromRepositories(
        repos = emptyList(),
        destPath = "/cache/lib.jar",
        urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
        download = { _, _, _ -> fail("should not be invoked") },
      )

    assertEquals(RepositoryDownloadFailure.NoRepositoriesConfigured, result.getError())
  }

  @Test
  fun downloadFromRepositoriesOnRetryFiresOnceWithSecondRepoOn404Then200() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val repo1 = "https://repo1.example.com"
    val repo2 = "https://repo2.example.com"
    val captured = mutableListOf<String>()

    val result =
      downloadFromRepositories(
        repos = listOf(Repository(name = "r1", url = repo1), Repository(name = "r2", url = repo2)),
        destPath = "/cache/lib.jar",
        urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
        download = { url, _, _ ->
          if (url.startsWith(repo1)) Err(DownloadError.HttpFailed(url, 404)) else Ok(Unit)
        },
        onRetry = { repo -> captured.add(repo.url) },
      )

    assertNotNull(result.get())
    assertEquals(listOf(repo2), captured)
  }

  @Test
  fun downloadFromRepositoriesOnRetryFiresZeroTimesWhenFirstAttemptStops() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val repo1 = "https://repo1.example.com"
    val repo2 = "https://repo2.example.com"
    val captured = mutableListOf<String>()

    val result =
      downloadFromRepositories(
        repos = listOf(Repository(name = "r1", url = repo1), Repository(name = "r2", url = repo2)),
        destPath = "/cache/lib.jar",
        urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
        download = { url, _, _ -> Err(DownloadError.HttpFailed(url, 500)) },
        onRetry = { repo -> captured.add(repo.url) },
      )

    assertIs<RepositoryDownloadFailure.AllAttemptsFailed>(result.getError())
    assertEquals(emptyList(), captured)
  }

  @Test
  fun downloadFromRepositoriesOnRetryFiresOnlyOnAdvancesNotAfterLastWhenAll404() {
    val coord = Coordinate("com.example", "lib", "1.0.0")
    val repo1 = "https://repo1.example.com"
    val repo2 = "https://repo2.example.com"
    val repo3 = "https://repo3.example.com"
    val captured = mutableListOf<String>()

    val result =
      downloadFromRepositories(
        repos =
          listOf(
            Repository(name = "r1", url = repo1),
            Repository(name = "r2", url = repo2),
            Repository(name = "r3", url = repo3),
          ),
        destPath = "/cache/lib.jar",
        urlBuilder = { repo -> buildDownloadUrl(coord, repo.url) },
        download = { url, _, _ -> Err(DownloadError.HttpFailed(url, 404)) },
        onRetry = { repo -> captured.add(repo.url) },
      )

    assertIs<RepositoryDownloadFailure.AllAttemptsFailed>(result.getError())
    assertEquals(listOf(repo2, repo3), captured)
  }

  @Test
  fun resolveWithCustomRepositoryUrl() {
    val customRepoBase = "https://nexus.example.com/repository/maven-public"
    val config =
      testConfig(
        dependencies = mapOf("com.example:lib" to "1.0.0"),
        repositories = mapOf("myrepo" to Repository(name = "myrepo", url = customRepoBase)),
      )
    val pomXml =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>lib</artifactId>
                <version>1.0.0</version>
            </project>
        """
        .trimIndent()

    val downloadedUrls = mutableListOf<String>()
    val deps =
      object : ResolverDeps {
        val cachedFiles = mutableSetOf<String>()
        val fileContents = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to pomXml)

        override fun fileExists(path: String) = path in cachedFiles

        override fun ensureDirectoryRecursive(path: String): Result<Unit, MkdirFailed> = Ok(Unit)

        override fun downloadFile(
          url: String,
          destPath: String,
          headers: Map<String, String>?,
        ): Result<Unit, DownloadError> {
          downloadedUrls.add(url)
          cachedFiles.add(destPath)
          return Ok(Unit)
        }

        override fun computeSha256(filePath: String): Result<String, Sha256Error> = Ok("hash1")

        override fun readFileContent(path: String): Result<String, OpenFailed> {
          val content = fileContents[path] ?: return Err(OpenFailed(path))
          return Ok(content)
        }
      }

    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())

    assertEquals(1, resolved.deps.size)
    assertTrue(downloadedUrls.any { it.startsWith(customRepoBase) })
  }

  @Test
  fun resolveWithMultipleRepositoriesFallsBackOn404() {
    val repo1Base = "https://repo1.example.com"
    val repo2Base = "https://repo2.example.com"
    val config =
      testConfig(
        dependencies = mapOf("com.example:lib" to "1.0.0"),
        repositories =
          mapOf(
            "primary" to Repository(name = "primary", url = repo1Base),
            "fallback" to Repository(name = "fallback", url = repo2Base),
          ),
      )
    val pomXml =
      """
            <project>
                <groupId>com.example</groupId>
                <artifactId>lib</artifactId>
                <version>1.0.0</version>
            </project>
        """
        .trimIndent()

    val cachedFiles = mutableSetOf<String>()
    val deps =
      object : ResolverDeps {
        val fileContents = mapOf("/cache/com/example/lib/1.0.0/lib-1.0.0.pom" to pomXml)

        override fun fileExists(path: String) = path in cachedFiles

        override fun ensureDirectoryRecursive(path: String): Result<Unit, MkdirFailed> = Ok(Unit)

        override fun downloadFile(
          url: String,
          destPath: String,
          headers: Map<String, String>?,
        ): Result<Unit, DownloadError> {
          return if (url.startsWith(repo1Base)) {
            Err(DownloadError.HttpFailed(url, 404))
          } else {
            cachedFiles.add(destPath)
            Ok(Unit)
          }
        }

        override fun computeSha256(filePath: String): Result<String, Sha256Error> = Ok("hash1")

        override fun readFileContent(path: String): Result<String, OpenFailed> {
          val content = fileContents[path] ?: return Err(OpenFailed(path))
          return Ok(content)
        }
      }

    val result = resolveTransitive(config, null, "/cache", deps)
    val resolved = assertNotNull(result.get())

    assertEquals(1, resolved.deps.size)
    assertEquals("com.example:lib", resolved.deps[0].groupArtifact)
  }

  private fun countingDeps(
    cachedFiles: MutableSet<String> = mutableSetOf(),
    sha256Results: Map<String, String> = emptyMap(),
    pomContents: Map<String, String> = emptyMap(),
    readCounts: MutableMap<String, Int>,
  ): ResolverDeps {
    return object : ResolverDeps {
      override fun fileExists(path: String): Boolean = path in cachedFiles

      override fun ensureDirectoryRecursive(path: String): Result<Unit, MkdirFailed> = Ok(Unit)

      override fun downloadFile(
        url: String,
        destPath: String,
        headers: Map<String, String>?,
      ): Result<Unit, DownloadError> {
        cachedFiles.add(destPath)
        return Ok(Unit)
      }

      override fun computeSha256(filePath: String): Result<String, Sha256Error> {
        val hash = sha256Results[filePath] ?: return Err(Sha256Error(filePath))
        return Ok(hash)
      }

      override fun readFileContent(path: String): Result<String, OpenFailed> {
        readCounts[path] = (readCounts[path] ?: 0) + 1
        val content = pomContents[path] ?: return Err(OpenFailed(path))
        return Ok(content)
      }
    }
  }
}
