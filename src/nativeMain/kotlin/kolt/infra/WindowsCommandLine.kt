package kolt.infra

// Reverse of the CommandLineToArgvW / CRT command-line parser rules
// ("Everyone quotes command line arguments the wrong way"): quote an argument
// when it is empty or contains whitespace or a double quote; inside a quoted
// argument a run of backslashes immediately before a quote (or the closing
// quote) is doubled, and embedded quotes are escaped as \".
internal fun joinToWindowsCommandLine(args: List<String>): String =
  args.joinToString(separator = " ") { quoteArgument(it) }

private fun quoteArgument(arg: String): String {
  if (arg.isNotEmpty() && arg.none { it == ' ' || it == '\t' || it == '"' }) {
    return arg
  }

  val sb = StringBuilder()
  sb.append('"')
  var backslashes = 0
  for (c in arg) {
    when (c) {
      '\\' -> backslashes++
      '"' -> {
        // Double the preceding backslash run, then escape the quote.
        repeat(backslashes * 2 + 1) { sb.append('\\') }
        sb.append('"')
        backslashes = 0
      }
      else -> {
        repeat(backslashes) { sb.append('\\') }
        backslashes = 0
        sb.append(c)
      }
    }
  }
  // Trailing backslashes precede the closing quote, so double them.
  repeat(backslashes * 2) { sb.append('\\') }
  sb.append('"')
  return sb.toString()
}
