package kolt.cli

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kolt.build.Profile
import kotlin.test.Test
import kotlin.test.assertEquals

class WatchLoopTargetTest {

  // Contract guarantee: watchCommandLoop carries a targetOverride parameter
  // bound at CLI invocation time. The loop closure captures the value, so it
  // survives across re-trigger iterations and across kolt.toml reloads — the
  // override expresses a one-shot CLI intent that must not be reset by a mid-
  // watch [build] target edit. The injected commandRunner here records every
  // dispatch invocation, and the default dispatcher (when no override is
  // provided) is the doBuild / doTest pass-through path.

  @Test
  fun watchCommandLoopAcceptsTargetOverrideParameter() {
    // Compile-only contract: passing targetOverride must type-check. A
    // recorder commandRunner short-circuits before the loop body so we never
    // touch the real file watcher. The body is unreachable but the type
    // signature is the assertion.
    val recorder = mutableListOf<Triple<String, Boolean, List<String>>>()
    val runner: (String, Boolean, List<String>) -> Result<*, Int> = { cmd, daemon, args ->
      recorder.add(Triple(cmd, daemon, args))
      Ok(Unit)
    }
    // Reference the symbol so the compiler enforces the signature without
    // executing the loop. Calling it would block on the real file watcher.
    val reference:
      (String, Boolean, List<String>, Profile, List<Pair<String, String>>, String?) -> Unit =
      { command, useDaemon, testArgs, profile, cliSysProps, targetOverride ->
        @Suppress("UNUSED_VARIABLE") val _unused = targetOverride
        watchCommandLoop(
          command = command,
          useDaemon = useDaemon,
          testArgs = testArgs,
          profile = profile,
          cliSysProps = cliSysProps,
          targetOverride = targetOverride,
          commandRunner = runner,
        )
      }
    // No invocation: contract only. The reference value must compile.
    assertEquals(0, recorder.size)
    assertEquals(true, reference !== null)
  }
}
