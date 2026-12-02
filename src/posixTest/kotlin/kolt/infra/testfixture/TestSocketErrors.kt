package kolt.infra.testfixture

import platform.posix.ECONNREFUSED
import platform.posix.ENOENT

internal val missingSocketError: Int = ENOENT
internal val refusedSocketError: Int = ECONNREFUSED
