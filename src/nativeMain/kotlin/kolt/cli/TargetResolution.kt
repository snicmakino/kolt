package kolt.cli

internal data class EffectiveTarget(
  val target: String,
  val noticeText: String?,
  val warningText: String?,
)

internal enum class TargetCommand {
  Build,
  Test,
}

// Pure policy. Preconditions: `configTarget` is one of NATIVE_TARGETS ∪ {"jvm"};
// `override` (if non-null) is one of the same set. The decision tree is total
// over the declared input space so the function never fails.
internal fun resolveEffectiveTarget(
  configTarget: String,
  override: String?,
  command: TargetCommand,
  hostTarget: String?,
): EffectiveTarget {
  if (override != null) {
    return EffectiveTarget(target = override, noticeText = null, warningText = null)
  }
  if (command == TargetCommand.Build) {
    return EffectiveTarget(target = configTarget, noticeText = null, warningText = null)
  }
  // command == Test
  if (configTarget == "jvm") {
    return EffectiveTarget(target = configTarget, noticeText = null, warningText = null)
  }
  if (hostTarget == null) {
    return EffectiveTarget(
      target = configTarget,
      noticeText = null,
      warningText =
        "could not detect host target; using configured [build] target '$configTarget' for kolt test",
    )
  }
  if (hostTarget == configTarget) {
    return EffectiveTarget(target = configTarget, noticeText = null, warningText = null)
  }
  return EffectiveTarget(
    target = hostTarget,
    noticeText =
      "using host target '$hostTarget' for kolt test " +
        "(configured [build] target '$configTarget' is not host-compatible)",
    warningText = null,
  )
}
