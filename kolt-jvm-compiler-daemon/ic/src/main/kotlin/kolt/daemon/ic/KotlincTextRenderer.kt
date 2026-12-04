@file:OptIn(ExperimentalBuildToolsApi::class)

package kolt.daemon.ic

import java.nio.file.Path
import org.jetbrains.kotlin.buildtools.api.CompilerMessageRenderer
import org.jetbrains.kotlin.buildtools.api.CompilerMessageRenderer.Severity
import org.jetbrains.kotlin.buildtools.api.CompilerMessageRenderer.SourceLocation
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi

// Reproduces kotlinc's colourless CLI text (`PlainTextMessageRenderer` with relative paths,
// verified against kotlinc 2.5.0) so the daemon path prints what the subprocess path prints.
// `projectRoot` stands in for kotlinc's working directory.
internal class KotlincTextRenderer(projectRoot: Path) : CompilerMessageRenderer {
  private val root: Path = projectRoot.toAbsolutePath().normalize()

  override fun render(severity: Severity, message: String, location: SourceLocation?): String {
    val severityName =
      when (severity) {
        Severity.ERROR -> "error"
        Severity.WARNING -> "warning"
        Severity.INFO,
        Severity.DEBUG -> return ""
      }
    return buildString {
      if (location != null) {
        append(relativePath(location.path)).append(':')
        if (location.line > 0) {
          append(location.line).append(':')
          if (location.column > 0) append(location.column).append(':')
        }
        append(' ')
      }
      append(severityName).append(": ").append(decapitalizeIfNeeded(message))
      val lineContent = location?.lineContent
      if (lineContent != null && location.column in 1..lineContent.length + 1) {
        append('\n').append(lineContent).append('\n')
        append(" ".repeat(location.column - 1))
        val carets =
          when {
            location.lineEnd > location.line -> lineContent.length - location.column + 1
            location.lineEnd == location.line && location.columnEnd > location.column ->
              location.columnEnd - location.column
            else -> 1
          }
        append("^".repeat(carets))
      }
    }
  }

  private fun relativePath(path: String): String {
    val file = Path.of(path).toAbsolutePath().normalize()
    return if (file.startsWith(root)) root.relativize(file).toString() else path
  }

  private fun decapitalizeIfNeeded(message: String): String {
    if (message.startsWith("Java") || message.startsWith("Kotlin")) return message
    if (message.length >= 2 && message[0].isUpperCase() && message[1].isUpperCase()) return message
    val first = message.firstOrNull() ?: return message
    return if (first in 'A'..'Z') first.lowercaseChar() + message.substring(1) else message
  }
}
