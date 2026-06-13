package kolt.infra

// Merge extraEnv onto the parent environment into the block form CreateProcessW's
// lpEnvironment expects: NUL-delimited "KEY=VALUE" entries with a final extra NUL
// (double-NUL terminator overall). UTF-16 conversion is the mingw actual's job.
//
// Windows env var names are case-insensitive, so an extra key overrides a parent
// key regardless of case (Path overrides PATH) and keeps the parent entry's slot;
// brand-new extra keys are appended at the end. Inputs are not mutated.
internal fun mergeWindowsEnvironmentBlock(
  parent: List<String>,
  extra: Map<String, String>,
): String {
  val remaining = extra.toMutableMap()
  val merged = mutableListOf<String>()

  for (entry in parent) {
    val name = entry.substringBefore('=')
    val overrideKey = remaining.keys.firstOrNull { it.equals(name, ignoreCase = true) }
    if (overrideKey != null) {
      merged.add("$name=${remaining.remove(overrideKey)}")
    } else {
      merged.add(entry)
    }
  }
  for ((key, value) in remaining) {
    merged.add("$key=$value")
  }

  val sb = StringBuilder()
  for (entry in merged) {
    sb.append(entry)
    sb.append('\u0000')
  }
  sb.append('\u0000')
  return sb.toString()
}
