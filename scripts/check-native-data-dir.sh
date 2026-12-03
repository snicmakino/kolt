#!/usr/bin/env bash
set -euo pipefail

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
client=$(realpath "${1:?Pass the kolt executable}")
konan_home=$(realpath "${2:?Pass the installed konanc distribution}")
jdk_home=$(realpath "${3:?Pass JDK 25 home}")
compiler_version=$(basename "$konan_home")
export KOLT_NATIVE_DAEMON_JAR="${KOLT_NATIVE_DAEMON_JAR:-$repo/kolt-native-compiler-daemon/build/debug/kolt-native-compiler-daemon.jar}"
work=$(mktemp -d /tmp/k563.XXXXXX)
trap 'status=$?; if (( status == 0 )); then rm -rf "$work"; else echo "Evidence retained at $work" >&2; fi' EXIT

for mode in daemon subprocess; do
  (
    export HOME="$work/$mode home"
    export JAVA_TOOL_OPTIONS="\"-Duser.home=$HOME\""
    unset KONAN_DATA_DIR JAVA_OPTS _JAVA_OPTIONS
    managed="$HOME/.kolt/toolchains/konanc/$compiler_version"
    mkdir -p "$managed" "$HOME/.kolt/toolchains/jdk"
    tar -C "$konan_home" --exclude='./data' -cf - . | tar -C "$managed" -xf -
    ln -s "$jdk_home" "$HOME/.kolt/toolchains/jdk/25"
    test ! -e "$managed/data"
    test ! -e "$HOME/.konan"

    project="$work/$mode fixture"
    cp -R "$repo/test/fixtures/windows-daemon" "$project"
    cd "$project"
    sed -i '/^\[kotlin\]$/a compiler = "'"$compiler_version"'"' kolt.toml
    cat >> kolt.toml <<'TOML'

[[cinterop]]
name = "stdint"
def = "stdint.def"
TOML
    printf 'headers = stdint.h\n' > stdint.def
    options=(--target=linuxX64)
    if [[ "$mode" == subprocess ]]; then options+=(--no-daemon); fi
    trap '"$client" daemon stop >/dev/null 2>&1 || true' EXIT

    "$client" build "${options[@]}" 2>&1 | tee build.log
    if [[ "$mode" == daemon ]]; then
      grep -q 'starting native compiler daemon' build.log
    else
      if grep -q 'starting native compiler daemon' build.log; then exit 1; fi
    fi
    if grep -q 'falling back to subprocess' build.log; then exit 1; fi
    test ! -e "$HOME/.konan"
    test -d "$managed/data/dependencies"
    test -f build/linuxX64/stdint.klib
    test "$(build/debug/linuxX64/daemon-fixture.kexe)" = 42
    if [[ "$mode" == daemon ]]; then "$client" daemon stop; fi

    "$client" test "${options[@]}" 2>&1 | tee test.log
    grep -Eq '\[ +PASSED +\] 1 tests\.' test.log
    if grep -q 'falling back to subprocess' test.log; then exit 1; fi
    if [[ "$mode" == daemon ]]; then
      grep -q 'starting native compiler daemon' test.log
    else
      if grep -q 'starting native compiler daemon' test.log; then exit 1; fi
    fi
    test ! -e "$HOME/.konan"
    echo "Native data directory OK: $mode build, cinterop, and test with an isolated HOME"
  )
done
