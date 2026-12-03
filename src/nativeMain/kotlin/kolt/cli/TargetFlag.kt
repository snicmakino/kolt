package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import kolt.config.NATIVE_TARGETS
import kolt.config.REMOVED_TARGETS

internal data class TargetFlagResult(val targetOverride: String?, val remainingArgs: List<String>)

internal sealed class TargetFlagError {
  data class UnknownTarget(val value: String, val accepted: List<String>) : TargetFlagError()

  data class RemovedTarget(val value: String, val reason: String) : TargetFlagError()

  data object MissingValue : TargetFlagError()

  data class Duplicate(val first: String, val second: String) : TargetFlagError()
}

private val ACCEPTED_TARGETS: List<String> = (NATIVE_TARGETS + "jvm").sorted()

internal fun parseTargetFlag(args: List<String>): Result<TargetFlagResult, TargetFlagError> {
  var override: String? = null
  val remaining = mutableListOf<String>()
  var i = 0
  while (i < args.size) {
    val arg = args[i]
    when {
      arg == "--target" -> {
        // A value-less `--target` at the tail, or a value that starts with
        // `--`, both look like missing values: greedily consuming the next
        // token would silently swallow another flag.
        val next = args.getOrNull(i + 1)
        if (next == null || next.startsWith("--")) {
          return Err(TargetFlagError.MissingValue)
        }
        val merged = mergeOverride(override, next) ?: return duplicate(override!!, next)
        validateTargetValue(merged).getError()?.let {
          return Err(it)
        }
        override = merged
        i += 2
        continue
      }
      arg.startsWith("--target=") -> {
        val value = arg.removePrefix("--target=")
        if (value.isEmpty()) return Err(TargetFlagError.MissingValue)
        val merged = mergeOverride(override, value) ?: return duplicate(override!!, value)
        validateTargetValue(merged).getError()?.let {
          return Err(it)
        }
        override = merged
        i += 1
        continue
      }
      else -> remaining.add(arg)
    }
    i += 1
  }
  return Ok(TargetFlagResult(targetOverride = override, remainingArgs = remaining))
}

private fun validateTargetValue(value: String): Result<Unit, TargetFlagError> {
  REMOVED_TARGETS[value]?.let {
    return Err(TargetFlagError.RemovedTarget(value, it))
  }
  if (value !in ACCEPTED_TARGETS) return Err(TargetFlagError.UnknownTarget(value, ACCEPTED_TARGETS))
  return Ok(Unit)
}

// Returns the new value when no override is set yet, or null when a previous
// override exists (the caller turns that into a Duplicate error).
private fun mergeOverride(existing: String?, value: String): String? =
  if (existing == null) value else null

private fun duplicate(first: String, second: String): Result<TargetFlagResult, TargetFlagError> =
  Err(TargetFlagError.Duplicate(first, second))
