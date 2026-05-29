package kolt.infra

import com.github.michaelbull.result.Result

data class SelfExeError(val errno: Int, val message: String)

// The path to the running executable. `/proc/self/exe` exists only on Linux,
// so the lookup is expect/actual: Linux reads the procfs symlink, darwin uses
// `_NSGetExecutablePath`. Both return a canonical absolute path or an error.
expect fun readSelfExe(): Result<String, SelfExeError>
