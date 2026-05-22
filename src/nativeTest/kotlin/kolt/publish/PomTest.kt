package kolt.publish

import kolt.config.CinteropConfig
import kolt.config.PomDeveloper
import kolt.config.PomLicense
import kolt.config.PomMetadata
import kolt.config.PomScm
import kolt.config.PublishAuthSpec
import kolt.config.PublishSection
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun publishSection(group: String = "com.example", pom: PomMetadata = PomMetadata()) =
  PublishSection(
    group = group,
    repository = "https://repo.example.com",
    auth = PublishAuthSpec.Bearer("PUBLISH_TOKEN"),
    pom = pom,
  )

// Extracts the text between the first <tag> and its matching </tag>. Naive but
// sufficient for the flat single-occurrence elements asserted here.
private fun String.elementBody(tag: String): String? {
  val open = "<$tag>"
  val close = "</$tag>"
  val start = indexOf(open)
  if (start < 0) return null
  val from = start + open.length
  val end = indexOf(close, from)
  if (end < 0) return null
  return substring(from, end)
}

class PomTest {
  // 4.1 / 2.6: coordinates and packaging.
  @Test
  fun emitsModelVersionCoordinatesAndPackaging() {
    val config = testConfig(name = "my-lib").copy(version = "1.2.3")
    val pom = generatePom(config, publishSection(group = "com.example.app"))

    assertEquals("4.0.0", pom.elementBody("modelVersion"))
    assertEquals("com.example.app", pom.elementBody("groupId"))
    assertEquals("my-lib", pom.elementBody("artifactId"))
    assertEquals("1.2.3", pom.elementBody("version"))
    assertEquals("jar", pom.elementBody("packaging"))
  }

  // 3.1: a project <name> is emitted, sourced from config.name (the artifactId).
  // It is the first <name> in the document (project-level, before any
  // license/developer name).
  @Test
  fun emitsProjectNameFromConfigName() {
    val config = testConfig(name = "my-lib")
    val pom = generatePom(config, publishSection(group = "com.example.app"))

    assertEquals("my-lib", pom.elementBody("name"))
  }

  // artifactId/version derive from the top-level config, not from PublishSection (2.6).
  @Test
  fun artifactIdAndVersionComeFromTopLevelConfig() {
    val config = testConfig(name = "top-name").copy(version = "9.9.9")
    val pom = generatePom(config, publishSection(group = "g"))

    assertEquals("top-name", pom.elementBody("artifactId"))
    assertEquals("9.9.9", pom.elementBody("version"))
  }

  // 4.2: regular dependencies map to compile scope, split into groupId/artifactId/version.
  @Test
  fun regularDependenciesBecomeCompileScopeDependencies() {
    val config = testConfig(dependencies = mapOf("org.example:lib-core" to "1.0.0"))
    val pom = generatePom(config, publishSection())

    val dep = pom.substringAfter("<dependencies>").substringBefore("</dependencies>")
    assertTrue(dep.contains("<groupId>org.example</groupId>"), pom)
    assertTrue(dep.contains("<artifactId>lib-core</artifactId>"), pom)
    assertTrue(dep.contains("<version>1.0.0</version>"), pom)
    assertTrue(dep.contains("<scope>compile</scope>"), pom)
  }

  // 4.3: test dependencies map to test scope.
  @Test
  fun testDependenciesBecomeTestScopeDependencies() {
    val config = testConfig(testDependencies = mapOf("org.test:framework" to "5.0.0"))
    val pom = generatePom(config, publishSection())

    val dep = pom.substringAfter("<dependencies>").substringBefore("</dependencies>")
    assertTrue(dep.contains("<groupId>org.test</groupId>"), pom)
    assertTrue(dep.contains("<artifactId>framework</artifactId>"), pom)
    assertTrue(dep.contains("<version>5.0.0</version>"), pom)
    assertTrue(dep.contains("<scope>test</scope>"), pom)
  }

  // 4.4: kolt-internal constructs (classpaths / cinterop / tools) are not POM deps.
  @Test
  fun internalConstructsAreNotEmittedAsDependencies() {
    val config =
      testConfig(
          dependencies = mapOf("org.real:dep" to "1.0.0"),
          cinterop = listOf(CinteropConfig(name = "curl", def = "libcurl.def")),
        )
        .copy(classpaths = mapOf("ktlint" to mapOf("com.pinterest:ktlint" to "1.0.0")))

    val pom = generatePom(config, publishSection())

    assertFalse(pom.contains("ktlint"), pom)
    assertFalse(pom.contains("libcurl"), pom)
    assertFalse(pom.contains("curl"), pom)
    // The real dependency is still present.
    assertTrue(pom.contains("<artifactId>dep</artifactId>"), pom)
  }

  // 4.5: optional metadata emitted only when present; absent => omitted, still valid.
  @Test
  fun omitsOptionalMetadataWhenAbsent() {
    val pom = generatePom(testConfig(), publishSection(pom = PomMetadata()))

    assertFalse(pom.contains("<description>"), pom)
    assertFalse(pom.contains("<url>"), pom)
    assertFalse(pom.contains("<licenses>"), pom)
    assertFalse(pom.contains("<developers>"), pom)
    assertFalse(pom.contains("<scm>"), pom)
    // Still a valid POM: has the required coordinate elements.
    assertEquals("4.0.0", pom.elementBody("modelVersion"))
    assertEquals("jar", pom.elementBody("packaging"))
  }

  // 4.5: full optional metadata emitted in Maven element shapes.
  @Test
  fun emitsOptionalMetadataWhenPresent() {
    val meta =
      PomMetadata(
        description = "A sample library",
        url = "https://example.com/project",
        licenses = listOf(PomLicense("Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0")),
        developers = listOf(PomDeveloper("Jane Doe", "jane@example.com")),
        scm = PomScm("https://github.com/o/r", "scm:git:https://github.com/o/r.git"),
      )
    val pom = generatePom(testConfig(), publishSection(pom = meta))

    assertEquals("A sample library", pom.elementBody("description"))
    // Project homepage url present.
    assertTrue(pom.contains("<url>https://example.com/project</url>"), pom)

    val license = pom.substringAfter("<licenses>").substringBefore("</licenses>")
    assertTrue(license.contains("<name>Apache-2.0</name>"), pom)
    assertTrue(license.contains("<url>https://www.apache.org/licenses/LICENSE-2.0</url>"), pom)

    val devs = pom.substringAfter("<developers>").substringBefore("</developers>")
    assertTrue(devs.contains("<name>Jane Doe</name>"), pom)
    assertTrue(devs.contains("<email>jane@example.com</email>"), pom)

    val scm = pom.substringAfter("<scm>").substringBefore("</scm>")
    assertTrue(scm.contains("<url>https://github.com/o/r</url>"), pom)
    assertTrue(scm.contains("<connection>scm:git:https://github.com/o/r.git</connection>"), pom)
  }

  // 4.5: license url is optional; a license without a url omits the <url> child.
  @Test
  fun licenseWithoutUrlOmitsUrlChild() {
    val meta = PomMetadata(licenses = listOf(PomLicense("MIT")))
    val pom = generatePom(testConfig(), publishSection(pom = meta))

    val license = pom.substringAfter("<licenses>").substringBefore("</licenses>")
    assertTrue(license.contains("<name>MIT</name>"), pom)
    assertFalse(license.contains("<url>"), license)
  }

  // XML escaping: special characters in text content produce well-formed XML.
  @Test
  fun escapesXmlSpecialCharactersInTextContent() {
    val meta = PomMetadata(description = "a & b < c > d \" e ' f")
    val pom = generatePom(testConfig(), publishSection(pom = meta))

    assertTrue(pom.contains("a &amp; b &lt; c &gt; d"), pom)
    assertFalse(pom.contains("a & b"), pom)
    // Raw unescaped angle brackets from the value must not appear.
    assertFalse(pom.contains("b < c"), pom)
  }

  // XML escaping applies to dependency coordinates too (defensive: ampersand).
  @Test
  fun escapesXmlSpecialCharactersInDependencyCoordinates() {
    val config = testConfig(dependencies = mapOf("a&b:c" to "1.0"))
    val pom = generatePom(config, publishSection())

    assertTrue(pom.contains("<groupId>a&amp;b</groupId>"), pom)
    assertFalse(pom.contains("<groupId>a&b</groupId>"), pom)
  }
}
