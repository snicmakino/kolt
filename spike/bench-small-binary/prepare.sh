#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
work="$root/build/bench-small-binary"
patch="$root/spike/bench-small-binary/small-binary.patch"
git diff --exit-code HEAD -- src kolt.toml
if [[ -e "$work/project" ]]; then
  echo 'Project already exists; preserve prior results and use a fresh benchmark directory.' >&2
  exit 1
fi
mkdir -p "$work/bootstrap"
gh release download v0.28.1 --repo snicmakino/kolt \
  --pattern 'kolt-0.28.1-linux-x64.tar.gz*' --dir "$work/bootstrap" --skip-existing
(
  cd "$work/bootstrap"
  sha256sum -c kolt-0.28.1-linux-x64.tar.gz.sha256
  tar xzf kolt-0.28.1-linux-x64.tar.gz
)
bootstrap="$work/bootstrap/kolt-0.28.1-linux-x64/bin/kolt"
rm -f build/debug/linuxX64/kolt.kexe
"$bootstrap" build --no-daemon > "$work/bootstrap-build.log" 2>&1
cp build/debug/linuxX64/kolt.kexe "$work/driver-baseline.kexe"
git apply "$patch"
trap 'git apply -R "$patch"' EXIT
# #565: deleting the artifact avoids a same-second WSL2 mtime cache hit.
rm -f build/debug/linuxX64/kolt.kexe
"$bootstrap" build --no-daemon > "$work/patched-driver-build.log" 2>&1
cp build/debug/linuxX64/kolt.kexe "$work/driver-small.kexe"
git apply -R "$patch"
trap - EXIT
git diff --exit-code HEAD -- src kolt.toml
(
  cd kolt-native-compiler-daemon
  "$work/driver-baseline.kexe" build --no-daemon > "$work/daemon-build.log" 2>&1
)
mkdir -p "$work/daemon"
cp kolt-native-compiler-daemon/build/debug/kolt-native-compiler-daemon{.jar,-runtime.classpath} "$work/daemon/"
mkdir -p "$work/project"
git archive HEAD src kolt.toml | tar -x -C "$work/project"
git rev-parse HEAD > "$work/source-commit"
