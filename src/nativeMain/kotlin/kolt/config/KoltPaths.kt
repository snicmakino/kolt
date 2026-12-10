package kolt.config

import com.github.michaelbull.result.Result
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import kolt.infra.homeDirectory
import kolt.infra.isWindowsHost

internal const val KOLT_LOCAL_TOML = "kolt.local.toml"
internal val jvmDaemonSocketStem: String = if (isWindowsHost) "jvm" else "jvm-compiler-daemon"
internal val nativeDaemonSocketName: String =
  if (isWindowsHost) "native.sock" else "native-compiler-daemon.sock"

internal data class KoltPaths(val home: String) {
  val cacheBase: String = "$home/.kolt/cache"
  val nativeCacheDir: String = "$home/.kolt/native-cache"
  val toolsDir: String = "$home/.kolt/tools"
  val toolchainsDir: String = "$home/.kolt/toolchains"
  val stateDir: String = "$home/.kolt/state"
  val daemonBaseDir: String = "$home/.kolt/daemon"
  val daemonIcDir: String = "$daemonBaseDir/ic"

  // konanc's static library caches (`-Xauto-cache-dir`), shared machine-wide.
  fun nativeCacheVersionDir(compilerVersion: String): String = "$nativeCacheDir/$compilerVersion"

  fun daemonDir(projectHash: String, kotlinVersion: String): String =
    "$daemonBaseDir/$projectHash/$kotlinVersion"

  fun daemonSocketPath(projectHash: String, kotlinVersion: String): String =
    "${daemonDir(projectHash, kotlinVersion)}/$jvmDaemonSocketStem.sock"

  fun daemonLogPath(projectHash: String, kotlinVersion: String): String =
    "${daemonDir(projectHash, kotlinVersion)}/jvm-compiler-daemon.log"

  // ADR 0024 §3: native daemon sits under the same <projectHash>/<version>
  // directory as the JVM daemon, distinguished by its socket filename.
  // Keeping both sockets under one directory lets `kolt daemon stop`
  // enumerate them in a single pass (ADR 0020 §2).
  fun nativeDaemonSocketPath(projectHash: String, kotlinVersion: String): String =
    "${daemonDir(projectHash, kotlinVersion)}/$nativeDaemonSocketName"

  fun nativeDaemonLogPath(projectHash: String, kotlinVersion: String): String =
    "${daemonDir(projectHash, kotlinVersion)}/native-compiler-daemon.log"

  fun kotlincPath(version: String): String = "$toolchainsDir/kotlinc/$version"

  fun kotlincBin(version: String): String = "${kotlincPath(version)}/bin/kotlinc"

  fun kotlincImagePath(version: String): String = "$toolchainsDir/kotlinc-native-image/$version"

  fun kotlincImageFailurePath(version: String): String =
    "$stateDir/kotlinc-native-image/$version.failed"

  fun kotlincImageBin(version: String): String =
    "${kotlincImagePath(version)}/bin/kotlinc-native-image.sh"

  fun jdkPath(version: String): String = "$toolchainsDir/jdk/$version"

  fun javaBin(version: String): String = "${jdkPath(version)}/bin/java$javaExecutableExtension"

  fun jarBin(version: String): String = "${jdkPath(version)}/bin/jar$javaExecutableExtension"

  fun konancPath(version: String): String = "$toolchainsDir/konanc/$version"

  fun konanDataDir(version: String): String = "${konancPath(version)}/data"

  fun konancBin(version: String): String = "${konancPath(version)}/bin/konanc"

  fun cinteropBin(version: String): String = "${konancPath(version)}/bin/cinterop"

  // Per-alias bundle layout for `[tools]` runnable jars (separate from the flat
  // `$toolsDir/<filename>` layout used by kolt-internal ktfmt / junit-console).
  fun toolsBundleDir(alias: String, version: String): String = "$toolsDir/bundles/$alias/$version"

  fun toolsBundleJarPath(alias: String, version: String, fileName: String): String =
    "${toolsBundleDir(alias, version)}/$fileName"
}

private val javaExecutableExtension: String = if (isWindowsHost) ".exe" else ""

internal fun resolveKoltPaths(): Result<KoltPaths, String> =
  homeDirectory().map { KoltPaths(it) }.mapError { it.message }
