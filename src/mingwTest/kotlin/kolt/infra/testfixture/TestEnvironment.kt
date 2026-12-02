package kolt.infra.testfixture

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix._putenv_s

@OptIn(ExperimentalForeignApi::class)
internal fun setTestEnvironment(name: String, value: String? = null) {
  check(_putenv_s(name, value.orEmpty()) == 0) { "could not set $name for the test" }
}
