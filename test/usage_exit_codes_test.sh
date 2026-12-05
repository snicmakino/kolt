#!/usr/bin/env bash
set -euo pipefail

kolt="$(realpath "${1:?pass the kolt binary to test}")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"

assert_exit() {
  local expected="$1"
  shift
  local actual=0
  "$kolt" "$@" >stdout 2>stderr || actual=$?
  if [[ "$actual" != "$expected" ]]; then
    printf 'FAIL: kolt %s: expected %s, got %s\n' "$*" "$expected" "$actual" >&2
    cat stderr >&2
    exit 1
  fi
}

flag_shaped_command_names() {
  assert_exit 64 -x
  for command in cache toolchain daemon tool self; do
    assert_exit 64 "$command" --bogus
  done
}

missing_required_arguments() {
  for command in cache toolchain daemon tool new; do
    assert_exit 64 "$command"
  done
  assert_exit 64 tool run
  assert_exit 64 toolchain remove kotlinc
}

unknown_flags() {
  assert_exit 64 --no-clor build
  for command in build check clean fetch fmt publish run test tree update version --version; do
    assert_exit 64 "$command" --bogus
  done
  assert_exit 64 toolchain install --bogus
  assert_exit 64 toolchain list --bogus
  assert_exit 64 daemon stop --bogus
  assert_exit 64 daemon reap --bogus
  assert_exit 64 self update --bogus
  assert_exit 64 cache clean --bogus
  for command in info outdated init new; do
    assert_exit 64 "$command" --bogus
  done
}

missing_flag_values() {
  assert_exit 64 outdated --filter
  for command in init new; do
    assert_exit 64 "$command" sample --target
    assert_exit 64 "$command" sample --group
    assert_exit 64 "$command" sample --target=
    assert_exit 64 "$command" sample --target --lib
  done
  assert_exit 64 build --target
  assert_exit 64 test --target=
}

invalid_flag_values() {
  assert_exit 64 info --format=yaml
  assert_exit 64 outdated --filter huge
  for command in init new; do
    assert_exit 64 "$command" sample --target wasm
    assert_exit 64 "$command" sample --group 9bad
  done
  assert_exit 64 toolchain remove bogus 1.0
  assert_exit 64 build --target macosX64
  assert_exit 64 test --target wasm
}

explicit_invalid_project_names() {
  assert_exit 64 new 'bad/name'
  assert_exit 64 init 'bad/name'
  mkdir '!invalid'
  (
    cd '!invalid'
    assert_exit 2 init
  )
}

rejected_conflicts() {
  assert_exit 64 check --watch
  for command in init new; do
    assert_exit 64 "$command" sample --lib --app
    assert_exit 64 "$command" sample --target jvm --target linuxX64
    assert_exit 64 "$command" sample --group com.a --group com.b
  done
  assert_exit 64 build --target jvm --target jvm
}

dependency_arguments_precede_lock() {
  mkdir blocked
  (
    cd blocked
    : >build
    for command in add remove; do
      assert_exit 64 "$command"
      assert_exit 64 "$command" malformed
    done
    test -f build
  )
  mkdir -p locked/build
  (
    cd locked
    flock -x 9
    export KOLT_LOCK_TIMEOUT_MS=0
    assert_exit 64 add malformed
    assert_exit 64 remove malformed
  ) 9>locked/build/.kolt-build.lock
}

stray_positional_arguments() {
  for command in build check clean fetch fmt publish run test tree update version --version info outdated; do
    assert_exit 64 "$command" extra
  done
  assert_exit 64 toolchain install extra
  assert_exit 64 toolchain list extra
  assert_exit 64 daemon stop extra
  assert_exit 64 daemon reap extra
  assert_exit 64 cache clean extra
  assert_exit 64 self update extra
  assert_exit 64 new sample extra
  assert_exit 64 init sample extra
}

help_and_argument_acceptance_are_unchanged() {
  assert_exit 0 build --release --help
  grep -Fq 'usage: kolt build' stdout
  test ! -s stderr
  assert_exit 64 build --help --bogus
  assert_exit 0 build --target bogus --help
  assert_exit 0 self update --bogus --help
  assert_exit 0 version -- --bogus
  assert_exit 0 --version
  assert_exit 0 self
  assert_exit 0
  assert_exit 2 add g:a:1 extra
  assert_exit 2 remove g:a:1 extra
}

unknown_top_level_command_names() {
  assert_exit 127 buidl
  grep -Fq 'Did you mean `build`?' stderr
}

flag_shaped_command_names
missing_required_arguments
unknown_flags
missing_flag_values
invalid_flag_values
explicit_invalid_project_names
rejected_conflicts
dependency_arguments_precede_lock
stray_positional_arguments
help_and_argument_acceptance_are_unchanged
unknown_top_level_command_names
echo 'PASS: CLI usage exit codes'
