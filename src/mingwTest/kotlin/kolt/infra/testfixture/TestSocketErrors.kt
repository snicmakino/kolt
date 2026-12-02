package kolt.infra.testfixture

import platform.windows.WSAEADDRNOTAVAIL
import platform.windows.WSAECONNREFUSED

internal val missingSocketError: Int = WSAEADDRNOTAVAIL
internal val refusedSocketError: Int = WSAECONNREFUSED
