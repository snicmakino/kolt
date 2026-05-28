#!/usr/bin/env bash
#
# macos-seed.sh — one-time macosArm64 bootstrap seed for kolt.
#
# kolt cannot cross-compile macOS targets from Linux (Konan needs the Apple
# SDK), and no macOS kolt binary exists yet to drive `kolt build` on a Mac.
# This script breaks that chicken-and-egg by invoking konanc directly on a
# macos-latest runner to produce the very first macosArm64 kolt.kexe.
#
# It is THROWAWAY: once that binary ships in a release and
# KOLT_MACOS_BOOTSTRAP_TAG points at it, every later macOS build self-hosts and
# this script (plus the resolve+seed CI plumbing) is deleted. It therefore
# hardcodes the konanc argv that `kolt build --release` constructs for
# macosArm64 rather than reconstructing kolt's logic generically — the argv
# below is a faithful transcription of Builder.kt's nativeLibraryCommand /
# nativeLinkCommand / cinteropCommand for this exact config.
#
# Inputs (from the CI resolve job, see .github/workflows/macos-build.yml):
#   $HOME/.kolt/cache  — macosArm64 dependency klibs + serialization plugin jar,
#                        resolved on Linux and transferred (resolution is
#                        host-independent HTTP; cinterop is not, so it runs here).
#
# `set -x` stays on: the first CI runs verify the emitted argv against kolt's
# real construction. Drop it once the seed is green.
set -euxo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

KOTLIN_VERSION="$(awk '/^\[kotlin\]/{f=1;next} f&&/^version *=/{gsub(/[" ]/,"");split($0,a,"=");print a[2];exit}' kolt.toml)"
: "${KOTLIN_VERSION:?could not read [kotlin] version from kolt.toml}"

TARGET="macosArm64"        # kolt.toml camelCase form (cinterop klib dir + cache suffix)
KONAN_TARGET="macos_arm64" # konanc -target form (konanTargetGradleName)
PROFILE_DIR="build/release"
CACHE="${KOLT_CACHE:-$HOME/.kolt/cache}"

# --- macOS konan distribution (host-specific: the transferred cache carries
# only arch-independent klibs/jars, never the Linux konan dist). ---
KONAN_ROOT="$HOME/konan-dist"
KONAN_HOME="$KONAN_ROOT/kotlin-native-prebuilt-macos-aarch64-$KOTLIN_VERSION"
if [[ ! -x "$KONAN_HOME/bin/konanc" ]]; then
  mkdir -p "$KONAN_ROOT"
  url="https://github.com/JetBrains/kotlin/releases/download/v$KOTLIN_VERSION/kotlin-native-prebuilt-macos-aarch64-$KOTLIN_VERSION.tar.gz"
  curl -fsSL -o /tmp/konan.tar.gz "$url"
  tar -xzf /tmp/konan.tar.gz -C "$KONAN_ROOT"
fi
KONANC="$KONAN_HOME/bin/konanc"
CINTEROP="$KONAN_HOME/bin/cinterop"

# --- cinterop (Apple SDK required; only buildable here, not on the Linux
# resolve job). libcurl + libarchive are Homebrew keg-only; the .def files
# point at /opt/homebrew/opt/{curl,libarchive}. un.def reads <sys/un.h> from
# the default SDK include path and declares no macos compilerOpts. ---
mkdir -p "build/$TARGET"
# macOS sys/un.h lives inside the SDK sysroot. konan cinterop's bundled clang
# needs SDKROOT to resolve <sys/*.h>; without it, the `un` cinterop silently
# parses nothing and emits an empty klib.
export SDKROOT="$(xcrun --show-sdk-path)"
echo "SDKROOT=$SDKROOT"
cinterop_klibs=()
for name in libcurl libarchive un; do
  "$CINTEROP" -target "$KONAN_TARGET" \
    -def "src/nativeInterop/cinterop/$name.def" \
    -o "build/$TARGET/$name"
  cinterop_klibs+=("build/$TARGET/$name.klib")
done

# DIAGNOSTIC (temporary, #478): the stock cinterop call yields an empty
# un.klib on macOS. Try alternative compiler options in parallel to find
# which one binds sockaddr_un.
inspect_klib() {
  local label="$1" path="$2"
  echo "=== klib: $label ==="
  "$KONAN_HOME/bin/klib" dump-metadata "$path" 2>&1 | grep -iE 'package name|class.*sockaddr_un|sun_family|sun_path' | head -10 || true
  echo "=== end $label ==="
}
inspect_klib "stock (no extra opts)" "build/$TARGET/un.klib"

mkdir -p /tmp/undiag
"$CINTEROP" -target "$KONAN_TARGET" -def src/nativeInterop/cinterop/un.def \
  -o /tmp/undiag/un-isysroot \
  -compiler-option -isysroot -compiler-option "$SDKROOT" 2>&1 | tail -3 || true
inspect_klib "+isysroot only" "/tmp/undiag/un-isysroot.klib"

"$CINTEROP" -target "$KONAN_TARGET" -def src/nativeInterop/cinterop/un.def \
  -o /tmp/undiag/un-I \
  -compiler-option -I -compiler-option "$SDKROOT/usr/include" 2>&1 | tail -3 || true
inspect_klib "+-I sysroot/usr/include" "/tmp/undiag/un-I.klib"

"$CINTEROP" -target "$KONAN_TARGET" -def src/nativeInterop/cinterop/un.def \
  -o /tmp/undiag/un-both \
  -compiler-option -isysroot -compiler-option "$SDKROOT" \
  -compiler-option -I -compiler-option "$SDKROOT/usr/include" 2>&1 | tail -3 || true
inspect_klib "+isysroot +-I" "/tmp/undiag/un-both.klib"

# --- dependency klibs: every macosArm64 variant the resolve job downloaded. ---
dep_klibs=()
while IFS= read -r k; do dep_klibs+=("$k"); done \
  < <(find "$CACHE" -name '*-macosarm64-*.klib' | sort)
if [[ ${#dep_klibs[@]} -eq 0 ]]; then
  echo "ERROR: no macosArm64 dependency klibs found under $CACHE" >&2
  echo "       (did the Linux resolve job populate and transfer ~/.kolt/cache?)" >&2
  exit 1
fi

# konanc -l for both dependency and cinterop klibs (Builder.kt: klibs = depKlibs + cinteropKlibs).
l_args=()
for k in "${dep_klibs[@]}" "${cinterop_klibs[@]}"; do l_args+=(-l "$k"); done

# --- serialization compiler plugin (-Xplugin), resolved into the cache and
# arch-independent (JVM jar for the konanc frontend). ---
plugin_jar="$(find "$CACHE" -name 'kotlin-serialization-compiler-plugin-*.jar' | head -n1)"
: "${plugin_jar:?serialization compiler plugin jar not found in cache}"

# --- Stage 1: compile sources into a klib with the plugin applied.
# effectiveSourceDirs = [build] sources + [build.targets.macosArm64] sources;
# the split triggers -Xmulti-platform + -Xcommon-sources for the shared dir. ---
mkdir -p "$PROFILE_DIR"
"$KONANC" -target "$KONAN_TARGET" \
  src/nativeMain/kotlin src/darwinMain/kotlin \
  -p library -nopack \
  "${l_args[@]}" \
  -o "$PROFILE_DIR/kolt-klib" \
  -Xmulti-platform -Xcommon-sources=src/nativeMain/kotlin \
  "-Xplugin=$plugin_jar"

# --- Stage 2: link the program (-opt = release profile). ---
mkdir -p "$PROFILE_DIR/.ic-cache"
"$KONANC" -target "$KONAN_TARGET" \
  -p program -e kolt.cli.main \
  "${l_args[@]}" \
  -opt \
  -Xinclude="$PROFILE_DIR/kolt-klib" \
  -Xenable-incremental-compilation \
  -Xic-cache-dir="$PROFILE_DIR/.ic-cache" \
  -o "$PROFILE_DIR/kolt"

# --- assert the artifact is a Mach-O arm64 binary (the only gate that the
# seed produced the right architecture). ---
kexe="$PROFILE_DIR/kolt.kexe"
if [[ ! -f "$kexe" ]]; then
  echo "ERROR: $kexe not produced by konanc" >&2
  exit 1
fi
file "$kexe"
file "$kexe" | grep -q 'Mach-O.*arm64' || {
  echo "ERROR: expected a Mach-O arm64 binary at $kexe" >&2
  exit 1
}
echo "macos-seed: produced $kexe"
