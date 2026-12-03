package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

// Runs before any konanc download: Kotlin 2.5.0 publishes no
// kotlin-native-prebuilt-*-macos-x86_64 archive, so on an Intel Mac the
// download would otherwise fail with a bare 404.
internal fun checkKonancHost(
  os: String = konancHostOs(),
  arch: String = konancHostArch(),
): Result<Unit, ToolchainError> {
  if (os == "macos" && arch == "x86_64") {
    return Err(
      ToolchainError(
        "konanc does not support Intel macOS hosts: Kotlin 2.5.0 ships no macos-x86_64 " +
          "Kotlin/Native toolchain; use an Apple silicon Mac, Linux or Windows host"
      )
    )
  }
  return Ok(Unit)
}
