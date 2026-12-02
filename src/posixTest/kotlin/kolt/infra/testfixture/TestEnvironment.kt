package kolt.infra.testfixture

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.setenv
import platform.posix.unsetenv

@OptIn(ExperimentalForeignApi::class)
internal fun setTestEnvironment(name: String, value: String? = null) {
  val result = if (value == null) unsetenv(name) else setenv(name, value, 1)
  check(result == 0) { "could not set $name for the test" }
}
