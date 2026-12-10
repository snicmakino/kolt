# kolt

[![Unit tests](https://github.com/snicmakino/kolt/actions/workflows/unit-tests.yml/badge.svg)](https://github.com/snicmakino/kolt/actions/workflows/unit-tests.yml)
[![Self-host smoke test](https://github.com/snicmakino/kolt/actions/workflows/self-host-smoke.yml/badge.svg)](https://github.com/snicmakino/kolt/actions/workflows/self-host-smoke.yml)

English | [日本語](README.ja.md)

> v1.0.0-rc.1 — Early-stage project. Expect breaking changes.

A lightweight build tool for Kotlin. TOML config — no Kotlin DSL build scripts to evaluate. Distributed as a single Kotlin/Native binary — no Java install required to use it.

The tool itself starts instantly. Actual compilation delegates to `kotlinc` / `konanc`, so build times track the Kotlin compiler directly. Incremental builds via mtime-based caching skip unchanged sources entirely. A warm JVM compiler daemon amortizes JVM startup across successive builds — typical warm-build latency is ~0.3 s.

## Installation

Install the latest release on Linux (x64 or arm64) or macOS (Apple Silicon):

```sh
curl -fsSL https://raw.githubusercontent.com/snicmakino/kolt/main/install.sh | sh
```

The installer fetches the matching tarball from GitHub Releases, verifies its SHA-256, and unpacks it under `~/.local/share/kolt/<version>/` with a symlink at `~/.local/bin/kolt`. You may need to add `~/.local/bin` to your `PATH`:

```sh
export PATH="$HOME/.local/bin:$PATH"
```

On macOS the kolt binary uses Homebrew's `curl` and `libarchive`. Run `brew install curl libarchive` before the installer, or install kolt itself through [Homebrew](https://brew.sh), which pulls them in:

```sh
brew install snicmakino/kolt/kolt
```

The formula in [snicmakino/homebrew-kolt](https://github.com/snicmakino/homebrew-kolt) is bumped automatically on each release.

On Windows x64, download [`install.ps1`](https://github.com/snicmakino/kolt/blob/main/install.ps1) and run it from PowerShell:

```powershell
.\install.ps1
kolt --version
```

The installer verifies the Windows archive's SHA-256, installs it under `~/.local/share/kolt/`, and adds `~/.local/bin` to the user PATH. `kolt self update` switches the installed version in place. For a portable installation, download the Windows archive and its checksum from [GitHub Releases](https://github.com/snicmakino/kolt/releases), verify it with `Get-FileHash -Algorithm SHA256`, extract it, and run `bin\kolt.exe`.

### Environment variables

- `KOLT_VERSION=<v>` (`install.sh`) — install a specific version instead of the latest stable.
- `KOLT_ALLOW_YANKED=1` — install a yanked version anyway (otherwise the installer refuses and prints the recommended replacement).

### Supported platforms

The shell installer selects **linux-x64**, **linux-arm64**, or **macos-arm64**. The PowerShell installer supports **windows-x64**.

- **linux-x64** — fully supported.
- **macos-arm64** (Apple Silicon) — fully supported.
- **windows-x64** — JVM and `mingwX64` build and test, with both compiler daemons and subprocess fallback. Native projects using third-party C libraries need those libraries' development headers and import libraries.
- **linux-arm64** — JVM-only. JetBrains ships no Kotlin/Native compiler (`konanc`) for linux-aarch64, so native targets (`linuxArm64`, etc.) cannot be compiled on a linux-arm64 host; `[build] target = "jvm"` projects build, test, and run normally. The released arm64 binary is itself cross-compiled on x64.

macOS x64 (Intel) is not supported: Kotlin 2.5.0 removed the `macosX64` target and ships no Kotlin/Native compiler for Intel Macs. For other platforms see [Building from source](#building-from-source).

## Quick Start

```sh
mkdir my-app && cd my-app
kolt init
kolt build
kolt run
```

This creates the following structure in the current directory:

```
kolt.toml
src/Main.kt
test/MainTest.kt
```

The project name is inferred from the directory name. To use a different name:

```sh
kolt init custom-name
```

## Commands

```
kolt init [name]       Scaffold a project in the current directory
kolt new <name>        Create a new project in a new directory
kolt build             Compile the project (debug profile by default)
kolt build --release   Compile under the release profile
kolt run               Build and run (kolt run -- args for app arguments)
kolt test              Build and run tests (kolt test -- args for JUnit Platform arguments)
kolt check             Type-check only: no jar on JVM, no link on native targets
kolt add <dep>         Add a dependency to kolt.toml
kolt remove <ga>       Remove a dependency from kolt.toml
kolt fetch             Resolve dependencies and download JARs
kolt update            Re-resolve dependencies and update kolt.lock
kolt tree              Show dependency tree

# --watch flag: monitor sources, rebuild on change
kolt build --watch     Watch and rebuild
kolt test --watch      Watch and retest
kolt run --watch       Watch, rebuild, and restart app
kolt fmt               Format source files with ktfmt
kolt fmt --check       Check formatting (CI mode)
kolt clean             Remove build artifacts
kolt cache clean       Remove ~/.kolt/cache/ and ~/.kolt/native-cache/ (--tools: also ~/.kolt/tools/)

kolt publish           Publish a library to a Maven repository (or Maven Central)

kolt toolchain install Preinstall toolchains defined in kolt.toml

kolt daemon stop       Stop the compiler daemon for this project
kolt daemon stop --all Stop all compiler daemons
kolt daemon reap       Remove stale daemon directories and orphaned sockets

kolt --version         Show version
```

### Flags

| Flag | Description |
|------|-------------|
| `--watch` | Watch source files and re-run the command on change (build/test/run). Not supported for `check` — use an LSP for editor type-check feedback. |
| `--no-daemon` | Skip the warm compiler daemon for this invocation. Always available, including on Kotlin versions outside the daemon's supported range (ADR 0022). |
| `--release` | Build under the release profile. Native: enables `-opt`, omits `-g`, writes artifacts to `build/release/`. JVM: declared no-op (same kotlinc args, same daemon IC path) — the artifact still moves to `build/release/<name>.jar` so the two profiles' outputs do not overwrite each other. Default profile is `debug`; both profiles' artifacts coexist on disk so switching between them does not invalidate the other. See [ADR 0030](docs/adr/0030-build-profiles.md). |
| `-D<key>=<value>` | JVM system property for `kolt test` / `kolt run` (JVM target only). Overlays declared `[test.sys_props]` / `[run.sys_props]`; same-key collisions drop the toml entry. CLI values are literal-only. See [ADR 0032](docs/adr/0032-kolt-toml-env-agnostic.md). |

## Configuration

`kolt.toml` — declarative, TOML-based:

```toml
name = "my-app"
version = "0.1.0"

[kotlin]
version = "2.5.0"

[kotlin.plugins]
serialization = true

[build]
target = "jvm"
jvm_target = "25"
main = "main"
sources = ["src"]
resources = ["resources"]
test_resources = ["test-resources"]

[dependencies]
"org.jetbrains.kotlinx:kotlinx-coroutines-core" = "1.9.0"

[repositories.central]
url = "https://repo1.maven.org/maven2"

[repositories.jitpack]
url = "https://jitpack.io"
```

### Fields

| Key | Description | Default |
|-------|-------------|---------|
| `name` | Project name | (required) |
| `version` | Project version | (required) |
| `[kotlin] version` | Kotlin language/API version (also the default compiler version) | (required) |
| `[kotlin] compiler` | Override kotlinc/daemon version independently of `version`. Must be `>= version`. | `version` |
| `[kotlin.plugins]` | Compiler plugins (`serialization`, `allopen`, `noarg`) | `{}` |
| `[build] target` | `"jvm"` or a KonanTarget (`"linuxX64"`, `"linuxArm64"`, `"macosArm64"`, `"mingwX64"`) | (required) |
| `[build] jvm_target` | JVM bytecode target | `"25"` |
| `[build] jdk` | JDK version pin for daemon/runtime | (host JDK) |
| `[build] main` | Entry point function FQN (e.g. `"main"` or `"com.example.main"`) | (required) |
| `[build] sources` | Source directories | (required) |
| `[build] test_sources` | Test source directories | `["test"]` |
| `[build] resources` | Resource directories to include in build output | `[]` |
| `[build] test_resources` | Test resource directories added to test classpath | `[]` |
| `[fmt] style` | ktfmt style: `"google"`, `"kotlinlang"`, `"meta"` | `"google"` |
| `[[cinterop]]` | C interop bindings for native targets (one array entry per `.def`) | `[]` |
| `[repositories.<name>]` | Maven repository sub-table with `url` field | Maven Central only |
| `[classpaths.<name>]` | Named jar bundle, resolved independently of `[dependencies]`. Same TOML shape (`"group:artifact" = "version"`). JVM target only. | `{}` |
| `[test.sys_props]` | Map of `-D<key>=<value>` for the test JVM. Each value is `{ literal = "..." }` / `{ classpath = "<bundle>" }` / `{ project_dir = "<rel>" }`. JVM target only. | `{}` |
| `[run.sys_props]` | Same shape as `[test.sys_props]` for `kolt run`. JVM target + `kind = "app"` only. | `{}` |

### Dependencies

Add dependencies with `kolt add`:

```sh
kolt add org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0
kolt add org.jetbrains.kotlinx:kotlinx-coroutines-core   # latest stable version
kolt add --test io.kotest:kotest-runner-junit5:5.8.0      # test dependency
```

Remove dependencies with `kolt remove <group:artifact>`. The command auto-searches both `[dependencies]` and `[test-dependencies]`; if the same coord lives in both, both are dropped. The shared cache at `~/.kolt/cache/` is left untouched — run `kolt cache clean` separately to reclaim disk space.

Or declare Maven coordinates directly in `[dependencies]`:

```toml
[dependencies]
"org.jetbrains.kotlinx:kotlinx-coroutines-core" = "1.9.0"
"com.squareup.okhttp3:okhttp" = "4.12.0"
```

Run `kolt fetch` to resolve and download all dependencies without building.

Transitive dependencies are resolved automatically via POM metadata. On JVM targets, `kolt.lock` records versions and SHA-256 hashes for reproducible builds. Native dependencies are not pinned yet ([#688](https://github.com/snicmakino/kolt/issues/688)).

### Custom Repositories

By default, kolt resolves dependencies from Maven Central. To add custom repositories (e.g., JitPack), declare them as `[repositories.<name>]` sub-tables:

```toml
[repositories.central]
url = "https://repo1.maven.org/maven2"

[repositories.jitpack]
url = "https://jitpack.io"
```

Repositories are tried in declaration order. When omitted, Maven Central is used. kolt moves on to the next repository when one answers 404, still answers 429, 502, 503 or 504 after kolt's own retries, or cannot be reached. 401 and 403 stop the resolve instead, so a credential problem is never hidden behind another repository.

Maven Central rate-limits per IP, which shared CI runners and corporate NAT can hit. To fall back to a Central mirror, list it after Central:

```toml
[repositories.central]
url = "https://repo1.maven.org/maven2"

[repositories.mirror]
url = "https://maven-central.storage-download.googleapis.com/maven2"
```

### Compiler Plugins

Enable Kotlin compiler plugins in `[kotlin.plugins]`:

```toml
[kotlin.plugins]
serialization = true
```

Supported plugins: `serialization`, `allopen`, `noarg`. Plugin JARs are fetched from Maven Central for the configured compiler version.

Plugins work for both `target = "jvm"` and native targets (`"linuxX64"`, etc.). On native, kolt compiles the project in two konanc stages (`-p library` then `-p program -Xinclude=...`) so the plugin registrars run on the library stage; this is a workaround for a konanc quirk where single-step `-p program` invocations silently skip compiler plugins. See ADR 0014 for details. Plugin jars for JVM and native builds are fetched from Maven Central; native plugin use does not require the JVM compiler distribution.

### C Interop (native target)

For native targets that need to call C libraries, declare one `[[cinterop]]` entry per `.def` file. kolt invokes the konan `cinterop` tool for each entry, caches the generated `.klib` under `build/`, and passes it to `konanc` via `-l` on both the library and link stages.

```toml
[[cinterop]]
name = "libcurl"
def = "src/nativeInterop/cinterop/libcurl.def"
package = "libcurl"
```

| Field | Description | Default |
|-------|-------------|---------|
| `name` | Output klib base name (`build/<name>.klib`) | (required) |
| `def` | Path to the `.def` file describing the binding | (required) |
| `package` | Kotlin package for generated bindings | (derived from `.def`) |

Compiler and linker options belong inside the `.def` file itself, using the Kotlin/Native standard `compilerOpts.<platform>` / `linkerOpts.<platform>` keys. For example:

```ini
headers = curl/curl.h
compilerOpts.linux = -I/usr/include -I/usr/include/x86_64-linux-gnu
linkerOpts.linux = -L/usr/lib/x86_64-linux-gnu -lcurl
```

The `cinterop` klib is regenerated when the `.def` file's mtime changes; source-only edits reuse the cached klib. Multiple `[[cinterop]]` entries are allowed and are linked in declaration order.

### JVM System Properties

JVM-target projects can declare `-D<key>=<value>` system properties for `kolt test` (`[test.sys_props]`) and `kolt run` (`[run.sys_props]`). Each value is one of three inline-table shapes: `{ literal = "..." }` (verbatim), `{ classpath = "<bundle>" }` (colon-joined paths from a `[classpaths.<bundle>]` declaration), or `{ project_dir = "<rel>" }` (`<project root>/<rel>` as absolute path).

```toml
[classpaths.compiler-plugins]
"org.example:my-plugin" = "1.2.0"

[test.sys_props]
"my.app.fixture" = { project_dir = "test/fixtures" }
"my.app.plugins" = { classpath = "compiler-plugins" }
"my.app.mode"    = { literal = "test" }

[run.sys_props]
"my.app.config" = { project_dir = "config" }
```

`-D<key>=<value>` flags on the command line overlay declared sysprops at invocation time. Toml entries are emitted first in declaration order; CLI entries are appended in command-line order; same-key collisions drop the toml entry (CLI wins). CLI values are literal-only.

```sh
kolt test -Dlog.level=DEBUG
kolt run -Dapi.endpoint=http://localhost:8080
```

`kolt.toml` does not interpolate `${env.X}` — values are literal at parse time. Per-machine values arrive through the CLI flag (now) or `kolt.local.toml` (planned, post-1.0). The schema rejects `[test.sys_props]` / `[run.sys_props]` / `[classpaths.*]` on native targets and `[run.sys_props]` on `kind = "lib"`. See [ADR 0032](docs/adr/0032-kolt-toml-env-agnostic.md).

### Resource Files

Include resource files (config files, templates, static assets) in the build output:

```toml
[build]
resources = ["resources"]
test_resources = ["test-resources"]
```

Files in `resources` directories are copied into the build output and included in the JAR. Files in `test_resources` directories are added to the classpath during test execution. Non-existent directories are skipped with a warning.

### Test Dependencies

For JVM targets, kolt automatically injects `kotlin-test-junit5` matching your Kotlin version. Just write tests using `kotlin.test`:

```kotlin
import kotlin.test.Test
import kotlin.test.assertEquals

class MyTest {
    @Test
    fun testAdd() {
        assertEquals(3, add(1, 2))
    }
}
```

For additional test frameworks (e.g., Kotest), declare them in `[test-dependencies]`:

```toml
[test-dependencies]
"io.kotest:kotest-runner-junit5" = "5.8.0"
```

## Testing

kolt runs tests via JUnit Platform Console Standalone, supporting:

- **kotlin.test** (via kotlin-test-junit5, auto-injected)
- **JUnit 5** (direct)
- **Kotest** (via kotest-runner-junit5)

```sh
kolt test
kolt test -- --include-classname ".*IntegrationTest"
```

## Dependency Management

- **Global cache**: `~/.kolt/cache/` — shared across projects (Maven-compatible layout)
- **Native library cache**: `~/.kolt/native-cache/<compiler version>/` — konanc static caches of native dependencies, shared across projects. `kolt cache clean` removes it together with `~/.kolt/cache/`; the next debug build rebuilds it
- **Lockfile**: `kolt.lock` records versions and SHA-256 hashes of JVM dependencies and `[tools]` jars. Native dependencies are not pinned yet ([#688](https://github.com/snicmakino/kolt/issues/688))
- **SHA-256 verification**: Mismatches cause errors (no silent re-download)
- **Explicit update**: `kolt update` to re-resolve and refresh hashes

## Publishing

Publish a `kind = "lib"` project to a Maven repository with `kolt publish`. Declare a `[publish]` table with the Maven `group`, the target `repository` base URL, and the project `url` (used in the generated POM). Credentials are required and read from environment variables at publish time, so secrets never live in `kolt.toml`.

```toml
[publish]
group = "com.example"
repository = "https://maven.pkg.github.com/me/my-lib"
url = "https://github.com/me/my-lib"
username = "me"
password = { env = "GITHUB_TOKEN" }   # or: token = { env = "..." } for Bearer auth
```

`kolt publish` builds in the release profile, generates a complete POM, computes `.md5`/`.sha1`/`.sha256`/`.sha512` checksums, and uploads every artifact. Add `[publish] sources = true` to also publish a sources JAR.

To publish to **Maven Central** through the Sonatype Central Portal, add a `[publish.central]` table. kolt then GPG-signs every artifact, always includes a sources JAR and a Dokka-generated javadoc JAR, enforces a Central-complete POM, packs a Maven-layout bundle, and uploads it via the Portal API. See [docs/maven-central.md](docs/maven-central.md) for the one-time namespace, GPG, and token setup.

## Toolchain Management

kolt can manage its own kotlinc installation, so you don't need to install it system-wide.

```sh
kolt toolchain install   # Preinstall configured toolchains
kolt toolchain list      # List installed toolchains
kolt toolchain remove kotlinc-native-image 2.5.0
```

Toolchains are installed automatically under `~/.kolt/toolchains/` for the configured compiler and JDK versions; kolt does not select a compiler from PATH.
The JVM launcher lives in `kotlinc/<version>/`, and the optional GraalVM compiler image lives in `kotlinc-native-image/<version>/` with its own listing and removal entry.

On Linux x64 with x86-64-v3 CPU/OS support, glibc >= 2.34, and Kotlin 2.5.0 or later, subprocess compilation uses the image when the enabled plugins are serialization, allopen, noarg, or none.
This applies to daemon fallback, `--no-daemon` builds, test compilation, and `kolt check`; the warm daemon is unchanged.
Other hosts, CPU capabilities, libc versions, compiler versions, or plugin sets use the JVM launcher silently.
A failure to provision an eligible image is remembered indefinitely for its effective compiler version in machine-local state; later compiler selections skip provisioning and emit one warning directing users to `kolt toolchain install` to retry.
A complete installed image takes precedence over that record; a compilation error from the image is returned directly and is not retried on the JVM.
The image still needs a JDK, and builds that attempt the daemon also provision the JVM compiler distribution for its compiler libraries.
`kolt info` reads local installation and failure state without downloading. A remembered failure selects the JVM launcher unless a complete image is installed; `kolt info --verbose` gives the reason and the `kolt toolchain install` retry command. Missing or incomplete selected compilers are shown as `(not installed)`, and JSON omits `compilerPath` until that compiler is installed.

Failure records live in `~/.kolt/state/kotlinc-native-image/<version>.failed`, outside both `~/.kolt/toolchains/` and `~/.kolt/cache/`. A fresh CI runner restoring only those caches tries a missing eligible image once per run. To carry retry suppression across runs deliberately, cache `~/.kolt/state/` explicitly as well.

### Not yet supported

Planned post-1.0:

- Multi-module projects
- Mixed Kotlin/Java source compilation

## Kotlin version support

kolt supports Kotlin **2.4.0 through 2.5.x** as a first-class daemon target. Any `kolt.toml` whose effective compiler (`compiler`, or `version` when omitted) is in that range uses the warm compiler daemon, including `[kotlin.plugins]` projects. Kotlin 2.5.0 ships bundled so the first build pays no download; other versions are fetched from Maven Central on first use and cached under `~/.kolt/cache/`.

Below 2.4.0 is a soft floor: `kolt build` still works via subprocess compile and prints a one-line warning per cache-miss compile unit (main and test may each warn). Kotlin 2.3.x uses subprocess because its BTA impl can return stale output after an option change. Pass `--no-daemon` to silence this daemon warning; it bypasses the daemon regardless of Kotlin version.

Support for future Kotlin language releases (2.6.0, …) is re-evaluated at each release rather than promised ahead of time. See [ADR 0022](docs/adr/0022-supported-kotlin-version-policy.md) for the policy.

### Pinning the compiler independently of the language version

To keep a project on an older language surface (e.g. Kotlin 2.3) while still
benefitting from the daemon, pin `compiler` to a daemon-supported version:

```toml
[kotlin]
version = "2.3.20"     # language / API version
compiler = "2.4.0"     # kotlinc + daemon version; defaults to `version`
```

With both set and `compiler > version`, kolt drives the 2.4.0 daemon/kotlinc
and passes `-language-version 2.3` / `-api-version 2.3` to the compile
(`major.minor` only — kotlinc rejects the patch form). Setting `compiler <
version` is rejected at parse time. Set only `version` to get the original
single-pin behavior.

## Why kolt?

Gradle is powerful but heavy for simple Kotlin projects. It imposes:

- JVM startup cost
- Build script compilation
- Task graph construction

kolt aims to be what `go build` is to Go or `cargo build` is to Rust — a fast, focused tool for building Kotlin projects with a declarative config file and zero ceremony.

## Exit Codes

| Code | Meaning |
|------|---------|
| 0 | Success |
| 1 | Build error |
| 2 | Configuration or project environment error |
| 3 | Dependency error |
| 4 | Test error |
| 5 | Format error |
| 6 | Project lock acquisition timeout |
| 7 | User tool launch error |
| 8 | Publish error |
| 64 | Invalid command arguments |
| 127 | Unknown command or subcommand |

64 covers unknown flags, flag-shaped tokens in command-name positions, stray positional arguments, missing required arguments or subcommands, missing flag values, invalid explicit values, and rejected conflicts.
Project-dependent execution checks retain their existing classifications.
`kolt tool run` returns the launched tool's exit code unchanged, so that status need not have the meaning listed here.

## Architecture

See [docs/architecture.md](docs/architecture.md) ([日本語](docs/architecture.ja.md)) for the internal design — component overview, build flow, daemon lifecycle, and architectural decisions.

## Building from source

Install kolt before building it from source. [Installation](#installation)

On Linux x64, clone the repository and build it with kolt.

```sh
git clone https://github.com/snicmakino/kolt.git
cd kolt
kolt build
```

The binary is produced at `build/debug/<target>/kolt.kexe` on Linux and macOS. To put the Linux x64 build on your PATH, copy it to the directory used by the installer.

```sh
cp build/debug/linuxX64/kolt.kexe ~/.local/bin/kolt
```

On Windows x64, install the `mingw-w64-x86_64-curl` and `mingw-w64-x86_64-libarchive` packages in MSYS2. From the repository root, stage the development files and add the runtime DLL directory to the current PowerShell session's PATH. Use your MSYS2 installation path in the first command.

```powershell
.\scripts\stage-mingw-imports.ps1 -MingwPrefix C:\msys64\mingw64
$env:Path = "$(Resolve-Path .\build\mingw64\bin);$env:Path"
kolt build --target=mingwX64
.\build\debug\mingwX64\kolt.exe --version
```

## Claude Code Integration

This project includes [Claude Code](https://claude.ai/code) skills. If you use Claude Code, the `/kolt-usage` skill provides interactive help with kolt commands, configuration, and dependency management. You can also [read it directly](.claude/skills/kolt-usage/SKILL.md) as a reference.

## Name

**kolt** = **Kot**lin + bo**lt** — fast, lightweight Kotlin tooling.

## License

MIT
