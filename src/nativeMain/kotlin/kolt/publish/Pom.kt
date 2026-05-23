package kolt.publish

import kolt.config.KoltConfig
import kolt.config.PomLicense
import kolt.config.PomMetadata
import kolt.config.PublishSection

// Generates a minimal-but-valid Maven POM (modelVersion 4.0.0) from the project
// config and the validated [publish] section. Pure and total — no I/O, no
// failure mode. The only dependency sources are config.dependencies (compile)
// and config.testDependencies (test); kolt-internal constructs (classpaths /
// cinterop / tools) are deliberately never emitted because they are not Maven
// coordinates and would mislead a consumer resolving transitive dependencies.
fun generatePom(config: KoltConfig, publish: PublishSection): String = buildString {
  appendLine("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
  appendLine(
    "<project xmlns=\"http://maven.apache.org/POM/4.0.0\" " +
      "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" " +
      "xsi:schemaLocation=\"http://maven.apache.org/POM/4.0.0 " +
      "https://maven.apache.org/xsd/maven-4.0.0.xsd\">"
  )
  appendLine("  <modelVersion>4.0.0</modelVersion>")
  appendLine("  <groupId>${escapeXml(publish.group)}</groupId>")
  appendLine("  <artifactId>${escapeXml(config.name)}</artifactId>")
  appendLine("  <version>${escapeXml(config.version)}</version>")
  appendLine("  <packaging>jar</packaging>")
  appendLine("  <name>${escapeXml(config.name)}</name>")

  appendMetadata(publish.pom)
  appendDependencies(config)

  append("</project>")
}

private fun StringBuilder.appendMetadata(pom: PomMetadata) {
  pom.description?.let { appendLine("  <description>${escapeXml(it)}</description>") }
  pom.url?.let { appendLine("  <url>${escapeXml(it)}</url>") }

  if (pom.licenses.isNotEmpty()) {
    appendLine("  <licenses>")
    for (license in pom.licenses) {
      appendLicense(license)
    }
    appendLine("  </licenses>")
  }

  if (pom.developers.isNotEmpty()) {
    appendLine("  <developers>")
    for (developer in pom.developers) {
      appendLine("    <developer>")
      appendLine("      <name>${escapeXml(developer.name)}</name>")
      developer.email?.let { appendLine("      <email>${escapeXml(it)}</email>") }
      appendLine("    </developer>")
    }
    appendLine("  </developers>")
  }

  pom.scm?.let { scm ->
    appendLine("  <scm>")
    scm.url?.let { appendLine("    <url>${escapeXml(it)}</url>") }
    scm.connection?.let { appendLine("    <connection>${escapeXml(it)}</connection>") }
    appendLine("  </scm>")
  }
}

private fun StringBuilder.appendLicense(license: PomLicense) {
  appendLine("    <license>")
  appendLine("      <name>${escapeXml(license.name)}</name>")
  license.url?.let { appendLine("      <url>${escapeXml(it)}</url>") }
  appendLine("    </license>")
}

private fun StringBuilder.appendDependencies(config: KoltConfig) {
  if (config.dependencies.isEmpty() && config.testDependencies.isEmpty()) return
  appendLine("  <dependencies>")
  for ((coord, version) in config.dependencies) {
    appendDependency(coord, version, "compile")
  }
  for ((coord, version) in config.testDependencies) {
    appendDependency(coord, version, "test")
  }
  appendLine("  </dependencies>")
}

// A dependency key is "group:artifact"; the value is the version. A malformed
// key with no ':' yields an empty artifactId — kept total here, the [publish]
// validation layer owns rejecting bad coordinates.
private fun StringBuilder.appendDependency(coord: String, version: String, scope: String) {
  val group = coord.substringBefore(':')
  val artifact = coord.substringAfter(':', "")
  appendLine("    <dependency>")
  appendLine("      <groupId>${escapeXml(group)}</groupId>")
  appendLine("      <artifactId>${escapeXml(artifact)}</artifactId>")
  appendLine("      <version>${escapeXml(version)}</version>")
  appendLine("      <scope>$scope</scope>")
  appendLine("    </dependency>")
}

private fun escapeXml(text: String): String =
  buildString(text.length) {
    for (ch in text) {
      when (ch) {
        '&' -> append("&amp;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '"' -> append("&quot;")
        '\'' -> append("&apos;")
        else -> append(ch)
      }
    }
  }
