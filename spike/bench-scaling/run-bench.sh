#!/usr/bin/env bash
# Scaling benchmark harness for issues #96 and #103.
#
# Measures `kolt build` wall-clock wall time across
#   (fixture size × mode) ∈ ({1,10,25,50} × {nodaemon, daemon-cold,
#     daemon-warm, gradle, daemon-warm-noop, daemon-warm-touch})
# using the release kolt binary. N=10 per cell, median/min/max reported;
# warm-family modes discard the first 5 runs as JIT warmup.
#
# Issue #103's "Scenario F" is implemented as a pair of modes rather than a
# single cell. Splitting it keeps the harness shape uniform (one mode per
# run_cell call, one row per mode in the output table) and lets the noop
# number be reused as a fixed-cost reference by other analyses later.
# The two warm-* scenarios added for #103 frame the incremental-build ceiling:
#   - daemon-warm-noop: warm daemon, build/ preserved, no source change.
#     Measures the fixed-cost floor (binary startup + dep resolve + kolt's
#     coarse BuildCache up-to-date check + exit). No correct incremental
#     scheme can go below this.
#   - daemon-warm-touch: warm daemon, build/ preserved, touch one designated
#     mid-graph file before each measured build. Today kolt has no real IC,
#     so this exercises the full-recompile path with a warm daemon. The gap
#     (touch − noop) is the incremental ceiling: the maximum wall time a
#     Phase B implementation could ever hope to recover.
#
# Output: raw per-run table appended into results-YYYY-MM-DD-kotlin-<v>.md
# next to this script. Does not modify kolt source or ADRs.
#
# Parameters (environment):
#   KOTLIN_VERSION  fixture set to measure (default 2.5.0; generate it with
#                   `KOTLIN_VERSION=<v> ./gen.sh`)
#   KOLT_BIN        kolt binary under test (default: the self-host release
#                   build, build/release/linuxX64/kolt.kexe)
#   KOLT_COMMIT     commit the binary was built from; recorded in the header
#   MODES           space-separated mode list (default: every mode except
#                   gradle, whose wrapper left the repo in #316)
#   SIZES           space-separated fixture sizes (default "1 10 25 50")
# A binary outside an installed tree has no libexec/, so point it at the
# daemon thin jars with KOLT_DAEMON_JAR; without it every daemon-* mode
# silently measures the subprocess fallback.

set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
KOTLIN_VERSION="${KOTLIN_VERSION:-2.5.0}"
FIX_DIR="$HERE/fixtures/$KOTLIN_VERSION"
# Absolute, because every build runs from inside a fixture directory.
KOLT_BIN="$(realpath -m "${KOLT_BIN:-$REPO_ROOT/build/release/linuxX64/kolt.kexe}")"
if [[ -n "${KOLT_DAEMON_JAR:-}" ]]; then
  KOLT_DAEMON_JAR="$(realpath -m "$KOLT_DAEMON_JAR")"
  export KOLT_DAEMON_JAR
fi
KOLT_COMMIT="${KOLT_COMMIT:-unrecorded}"

# shellcheck disable=SC2206
SIZES=(${SIZES:-1 10 25 50})
# shellcheck disable=SC2206
MODES=(${MODES:-nodaemon daemon-cold daemon-warm daemon-warm-noop daemon-warm-touch})
N_RUNS="${N_RUNS:-10}"
WARM_DISCARD=5

# Pick an output path that does not clobber a previous run on the same day.
# Previous runs survive as results-YYYY-MM-DD.md, results-YYYY-MM-DD-2.md, ...
base="$HERE/results-$(date +%Y-%m-%d)-kotlin-${KOTLIN_VERSION}.md"
if [[ ! -e "$base" ]]; then
  OUT="$base"
else
  for i in 2 3 4 5 6 7 8 9; do
    candidate="${base%.md}-${i}.md"
    if [[ ! -e "$candidate" ]]; then
      OUT="$candidate"
      break
    fi
  done
  : "${OUT:?too many same-day runs, clean up manually}"
fi

if [[ ! -x "$KOLT_BIN" ]]; then
  echo "release kolt binary not found: $KOLT_BIN" >&2
  echo "build it first: (cd $REPO_ROOT && kolt build --release), or set KOLT_BIN" >&2
  exit 1
fi
if [[ " ${MODES[*]} " == *" daemon-"* && -z "${KOLT_DAEMON_JAR:-}" \
  && ! -d "$(dirname "$(dirname "$KOLT_BIN")")/libexec" ]]; then
  echo "KOLT_DAEMON_JAR unset and no libexec/ next to $KOLT_BIN:" \
    "daemon-* modes would time the subprocess fallback" >&2
  exit 1
fi

# Pattern used to find kolt-jvm-compiler-daemon JVM processes. Post-#231 the
# daemon is launched via `java -cp <cp> kolt.daemon.MainKt` (dev) or
# `java @<argfile>` (installed) — the main-class FQN is the only invariant
# across both forms, so we anchor on it.
#
# Every JVM compiler daemon on the host is stopped, not only this run's: the
# cold reset deletes the shared IC state those daemons own, and a daemon from
# another jar still listening on a fixture's socket would serve a "cold" build
# warm. Run on a host with no other kolt use.
DAEMON_PATTERN='java.*kolt\.daemon\.MainKt'
# The daemon this run expects to be served by: the first classpath entry is
# the jar itself, so it is matched up to the separator.
OWN_DAEMON_PATTERN="$DAEMON_PATTERN"
if [[ -n "${KOLT_DAEMON_JAR:-}" ]]; then
  OWN_DAEMON_PATTERN="java.*-cp ${KOLT_DAEMON_JAR//./\\.}[: ].*kolt\.daemon\.MainKt"
fi

# Relative path (from the fixture root) of the source file to touch in the
# daemon-warm-touch scenario. Picks a mid-graph file so the downstream chain
# of `work${i+1}` references into `work${i}` is exercised — not a leaf.
# See gen.sh: files form a linear chain Main → File2 → ... → FileN.
designated_touch_file() {
  local n="$1"
  if (( n == 1 )); then
    echo "src/Main.kt"
  else
    echo "src/File$((n / 2)).kt"
  fi
}

# Cold-daemon reset: kill every compiler daemon and drop the shared IC state
# (BTA working dirs, classpath and shrunk snapshot caches).
reset_daemon_state() {
  kill_daemon
  rm -rf "$HOME/.kolt/daemon/ic"
}

# Result files are committed, so header paths are repo- or home-relative.
display_path() {
  case "$1" in
    "$REPO_ROOT"/*) echo "${1#"$REPO_ROOT"/}" ;;
    "$HOME"/*) echo "~/${1#"$HOME"/}" ;;
    *) echo "<outside repo>/$(basename "$1")" ;;
  esac
}

kill_daemon() {
  pkill -f "$DAEMON_PATTERN" 2>/dev/null || true
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    if ! pgrep -f "$DAEMON_PATTERN" >/dev/null; then
      return 0
    fi
    sleep 0.2
  done
  pkill -9 -f "$DAEMON_PATTERN" 2>/dev/null || true
  sleep 0.3
}

# Run a command and print elapsed wall seconds (%e) on stdout.
# A failed build aborts the run instead of recording a fast failure as a
# sample; the command's own status is checked because time's %x reads 0 for a
# child killed by a signal. With EXPECT_DAEMON=1 the build must have been
# served by a daemon: kolt names every subprocess fallback (unreachable
# daemon, stale wire) with the word "subprocess", and such a build succeeds
# and would otherwise be recorded as a daemon-* sample.
MEASURE_TMP="$(mktemp -d)"
trap 'rm -rf "$MEASURE_TMP"' EXIT
measure() {
  local t rc=0
  /usr/bin/time -f '%e %x' -o "$MEASURE_TMP/time" "$@" >"$MEASURE_TMP/out" 2>&1 || rc=$?
  t=$(tail -1 "$MEASURE_TMP/time")
  if [[ "$rc" != 0 || "${t#* }" != "0" ]]; then
    echo "FAIL: '$*' exited $rc (time: ${t#* }) in $PWD" >&2
    tail -20 "$MEASURE_TMP/out" >&2
    exit 1
  fi
  if [[ "${EXPECT_DAEMON:-0}" == 1 ]]; then
    if grep -q "subprocess" "$MEASURE_TMP/out"; then
      echo "FAIL: daemon-mode build ran on the subprocess path in $PWD:" >&2
      grep "subprocess" "$MEASURE_TMP/out" >&2
      exit 1
    fi
    if ! pgrep -f "$OWN_DAEMON_PATTERN" >/dev/null; then
      echo "FAIL: no daemon matching $OWN_DAEMON_PATTERN is running after a daemon-mode build" >&2
      exit 1
    fi
  fi
  echo "${t%% *}"
}

median_minmax() {
  # args: list of decimal seconds
  local arr=("$@")
  local sorted
  sorted=$(printf '%s\n' "${arr[@]}" | sort -n)
  local n=${#arr[@]}
  local min max med
  min=$(echo "$sorted" | head -1)
  max=$(echo "$sorted" | tail -1)
  med=$(echo "$sorted" | awk -v n="$n" '{a[NR]=$1} END {
    if (n % 2) print a[(n+1)/2]; else print (a[n/2] + a[n/2+1]) / 2 }')
  echo "$med $min $max"
}

run_cell() {
  local fixture_dir="$1" mode="$2"
  local label="$3"
  local fixture_size="$4"
  local samples=()
  local prime=0
  local total_runs="$N_RUNS"

  case "$mode" in
    nodaemon)
      for i in $(seq 1 "$total_runs"); do
        kill_daemon
        rm -rf "$fixture_dir/build"
        local t; t=$(cd "$fixture_dir" && measure "$KOLT_BIN" build --no-daemon)
        samples+=("$t")
      done
      ;;
    daemon-cold)
      for i in $(seq 1 "$total_runs"); do
        reset_daemon_state
        rm -rf "$fixture_dir/build"
        local t; t=$(cd "$fixture_dir" && EXPECT_DAEMON=1 measure "$KOLT_BIN" build)
        samples+=("$t")
      done
      ;;
    daemon-warm)
      prime="$WARM_DISCARD"
      reset_daemon_state
      rm -rf "$fixture_dir/build"
      for i in $(seq 1 "$((total_runs + prime))"); do
        rm -rf "$fixture_dir/build"
        local t; t=$(cd "$fixture_dir" && EXPECT_DAEMON=1 measure "$KOLT_BIN" build)
        if (( i > prime )); then
          samples+=("$t")
        fi
      done
      ;;
    daemon-warm-noop)
      # Fixed-cost floor (#103). Warm daemon, build/ populated once, then
      # N measured builds with no source change. BuildCache sees the state
      # file matches and takes the up-to-date fast path (BuildCommands.kt
      # doBuild: up-to-date return happens before resolveDependencies).
      # We are timing: binary startup + config parse + toolchain resolve +
      # mtime scan + short-circuit exit. resolveDependencies and the daemon
      # round-trip are NOT exercised on this path. This is the absolute
      # lower bound any kolt build invocation can hit today.
      prime="$WARM_DISCARD"
      reset_daemon_state
      rm -rf "$fixture_dir/build"
      for i in $(seq 1 "$prime"); do
        (cd "$fixture_dir" && "$KOLT_BIN" build >/dev/null 2>&1)
      done
      for i in $(seq 1 "$total_runs"); do
        local t; t=$(cd "$fixture_dir" && EXPECT_DAEMON=1 measure "$KOLT_BIN" build)
        samples+=("$t")
      done
      ;;
    daemon-warm-touch)
      # Incremental ceiling baseline (#103). Warm daemon, build/ populated,
      # but each iteration touches one designated mid-graph source file
      # before building. Today's kolt has no file-level incremental, so
      # this is a full recompile on the warm daemon path. Phase B's target
      # is to push this number toward daemon-warm-noop.
      prime="$WARM_DISCARD"
      reset_daemon_state
      rm -rf "$fixture_dir/build"
      local touch_rel
      touch_rel=$(designated_touch_file "$fixture_size")
      if [[ ! -f "$fixture_dir/$touch_rel" ]]; then
        echo "designated touch file missing: $fixture_dir/$touch_rel" >&2
        return 1
      fi
      # Force the touched file's mtime strictly forward each iteration.
      # WSL2 9p (and several other filesystems) expose 1-second mtime
      # granularity, so a plain `touch` run within the same wall-clock
      # second as the previous build's cached sourcesNewestMtime leaves
      # the mtime value unchanged, BuildCache short-circuits to the
      # up-to-date fast path, and the "touch → full recompile" signal
      # we are trying to measure is lost. A monotonically-increasing
      # synthetic epoch sidesteps the clock entirely.
      local bump_counter=0
      local bump_base
      bump_base=$(( $(date +%s) + 10 ))
      for i in $(seq 1 "$prime"); do
        bump_counter=$(( bump_counter + 1 ))
        (cd "$fixture_dir" && touch -d "@$((bump_base + bump_counter))" "$touch_rel")
        (cd "$fixture_dir" && "$KOLT_BIN" build >/dev/null 2>&1)
      done
      for i in $(seq 1 "$total_runs"); do
        bump_counter=$(( bump_counter + 1 ))
        (cd "$fixture_dir" && touch -d "@$((bump_base + bump_counter))" "$touch_rel")
        local t; t=$(cd "$fixture_dir" && EXPECT_DAEMON=1 measure "$KOLT_BIN" build)
        samples+=("$t")
      done
      ;;
    gradle)
      # Fair comparison with kolt: `rm -rf build` happens OUTSIDE the
      # timed region (kolt's `rm -rf build` does too), and `-x test`
      # skips the test task family so we are comparing compileKotlin
      # + jar assembly only.
      prime="$WARM_DISCARD"
      for i in $(seq 1 "$((total_runs + prime))"); do
        rm -rf "$fixture_dir/build"
        local t; t=$(cd "$fixture_dir" && measure ./gradlew build -x test -q)
        if (( i > prime )); then
          samples+=("$t")
        fi
      done
      ;;
    *)
      echo "unknown mode $mode" >&2
      return 1
      ;;
  esac

  read -r med mn mx <<<"$(median_minmax "${samples[@]}")"
  local raw
  raw=$(IFS=,; echo "${samples[*]}")
  printf '| %s | %s | %d | %s | %s | %s | %s |\n' \
    "$label" "$mode" "${#samples[@]}" "$med" "$mn" "$mx" "$raw" \
    >>"$OUT"
  echo "  $label $mode → median=${med}s min=${mn}s max=${mx}s (n=${#samples[@]})"
}

{
  echo "# Phase A daemon scaling benchmark — #96"
  echo
  echo "- Date: $(date --iso-8601=seconds)"
  echo "- Host: $(uname -srm)"
  echo "- JDK (PATH): $(java -version 2>&1 | head -1)"
  echo "- JDKs kolt manages: $(for j in "$HOME"/.kolt/toolchains/jdk/*/bin/java; do printf '%s: %s; ' "$(basename "$(dirname "$(dirname "$j")")")" "$("$j" -version 2>&1 | head -1)"; done)"
  echo "- Harness commit: $(git -C "$REPO_ROOT" rev-parse --short HEAD)$(git -C "$REPO_ROOT" diff --quiet -- "$HERE" || echo ' (spike dir modified)')"
  echo "- kolt binary: \`$(display_path "$KOLT_BIN")\`"
  echo "- kolt binary mtime: $(date -r "$KOLT_BIN" --iso-8601=seconds)"
  echo "- kolt binary version: $("$KOLT_BIN" --version 2>&1 | head -1)"
  echo "- kolt commit: $KOLT_COMMIT"
  echo "- JVM daemon jar: \`$([[ -n "${KOLT_DAEMON_JAR:-}" ]] && display_path "$KOLT_DAEMON_JAR" || echo "<libexec>")\`"
  echo "- Kotlin (fixtures): $KOTLIN_VERSION"
  echo "- Load before series: $(uptime)"
  echo "- N per cell: $N_RUNS (warm modes discard first $WARM_DISCARD)"
  echo
  echo "| Fixture | Mode | N | median (s) | min (s) | max (s) | raw |"
  echo "|---|---|---|---|---|---|---|"
} >"$OUT"

for n in "${SIZES[@]}"; do
  fix="$FIX_DIR/jvm-${n}"
  [[ -d "$fix" ]] || { echo "missing fixture $fix — run KOTLIN_VERSION=$KOTLIN_VERSION ./gen.sh first" >&2; exit 1; }
  echo "==> jvm-${n}"
  for mode in "${MODES[@]}"; do
    run_cell "$fix" "$mode" "jvm-${n}" "$n"
  done
done

kill_daemon

echo
echo "results written to $OUT"
