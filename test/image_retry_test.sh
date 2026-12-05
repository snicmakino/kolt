#!/usr/bin/env bash
set -euo pipefail

if [[ ${1:-} != --isolated ]]; then
  binary=$(realpath "${1:?pass the kolt binary; requires an image-eligible Linux host and cached kotlinc 2.5.0 and JDK 25}")
  scratch=$(mktemp -d)
  trap 'rm -rf "$scratch"' EXIT
  mkdir -p "$scratch/store/toolchains/kotlinc" "$scratch/store/toolchains/jdk" "$scratch/project/src"
  cp -a "$HOME/.kolt/toolchains/kotlinc/2.5.0" "$scratch/store/toolchains/kotlinc/"
  cp -a "$HOME/.kolt/toolchains/jdk/25" "$scratch/store/toolchains/jdk/"
  for artifact in org/jetbrains/kotlin/kotlin-stdlib/2.5.0 org/jetbrains/annotations/13.0; do
    mkdir -p "$scratch/store/cache/$(dirname "$artifact")"
    cp -a "$HOME/.kolt/cache/$artifact" "$scratch/store/cache/$(dirname "$artifact")/"
  done
  unshare --user --map-root-user --mount --net --propagation private \
    bash "$0" --isolated "$binary" "$scratch"
  exit
fi

binary=$2
scratch=$3
mount --bind "$scratch/store" "$HOME/.kolt"
cd "$scratch/project"
cat > kolt.toml <<'EOF'
name = "imageretry"
version = "0.1.0"
kind = "lib"
[kotlin]
version = "2.5.0"
[build]
target = "jvm"
jvm_target = "25"
sources = ["src"]
test_sources = []
EOF
printf 'fun answer(): Int = 42\n' > src/Answer.kt

fail() { echo "$1" >&2; exit 1; }
run() {
  output=$("$binary" "$@" 2>&1) || { echo "$output" >&2; exit 1; }
}
image="$scratch/store/toolchains/kotlinc-native-image/2.5.0"
marker="$scratch/store/state/kotlinc-native-image/2.5.0.failed"
run build --no-daemon
[[ -f $marker ]] || fail 'first provisioning failure must be recorded'
[[ $output == *'run kolt toolchain install to retry'* ]] || fail 'first failure must explain retry'

run build --no-daemon
[[ $output == *'up to date'* ]] || fail 'unchanged build must reuse its output'
[[ $output != *'subprocess compiler uses JVM launcher:'* ]] || fail 'up-to-date build must not warn'

run toolchain list
[[ $output != *'kotlinc-native-image'* ]] || fail 'failure records must not appear as installed images'

run toolchain install
[[ $output == *'downloading native image 2.5.0'* ]] || fail 'toolchain install must retry a recorded failure'
[[ -f $marker ]] || fail 'failed explicit retry must keep the record'

mkdir -p "$image/bin" "$image/lib"
for file in bin/kotlinc-native-image.sh bin/kotlinc-native-image lib/compiler.jar lib/kotlin-stdlib.jar; do
  printf 'complete installation fixture\n' > "$image/$file"
done
run toolchain install
[[ ! -e $marker ]] || fail 'successful explicit install must clear the record'
echo 'image retry CLI tests passed'
