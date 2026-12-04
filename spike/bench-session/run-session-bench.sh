#!/usr/bin/env bash
# Warm JVM-daemon compile time, BuildSession per request vs held for the
# daemon lifetime (#561).
#
# The two conditions differ only in the daemon thin jar: JAR_PER_REQUEST is
# the branch as is, JAR_HELD is the same tree with held-session.patch applied.
# Everything else (kolt binary, fixture, daemon launch, JDK) is shared.
#
# Per (scenario, round, variant): kill every JVM daemon, drop the shared IC
# state, wipe the fixture's build/, then run 1 + PRIME + N builds on one
# daemon. The first build starts the daemon, the next PRIME warm the JIT, the
# last N are recorded. Variant order alternates per round so slow drift on
# the host does not land on one variant.
#
# Scenarios:
#   full   rm -rf build/ before every build. The desync guard then clears the
#          BTA working dir, so each build is a full recompile on a warm daemon.
#   edit   append a unique comment line to one mid-graph file before every
#          build: an ABI-neutral content change, so BTA recompiles that file
#          incrementally. The mtime is also set from a synthetic epoch (WSL2
#          9p has 1s mtime granularity; kolt's up-to-date check is mtime
#          based). A bare touch is not enough: BTA sees no content change and
#          compiles nothing. The appended lines are removed afterwards.
#
# The number recorded is `ic.wall_ms` from the daemon log: builder.build(),
# session open, executeOperation and close. Client wall time is kept as a
# cross-check.
#
# Parameters (environment):
#   KOLT_BIN, KOLT_COMMIT, KOTLIN_VERSION (default 2.5.0)
#   FIXTURE          project dir (default ../bench-scaling/fixtures/<v>/jvm-50)
#   EDIT_FILE        file edited in the edit scenario (default src/File25.kt)
#   JAR_PER_REQUEST  JAR_HELD   daemon thin jars (each with its sibling
#                    <stem>-runtime.classpath)
#   SCENARIOS (default "full edit"), ROUNDS (3), PRIME (5), N (10)
#   LOG_DIR          where per-series daemon logs are copied (default: the
#                    raw dir next to the results file)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
KOTLIN_VERSION="${KOTLIN_VERSION:-2.5.0}"
# Absolute, because every build runs from inside the fixture directory.
KOLT_BIN="$(realpath -m "${KOLT_BIN:-$REPO_ROOT/build/release/linuxX64/kolt.kexe}")"
KOLT_COMMIT="${KOLT_COMMIT:-unrecorded}"
FIXTURE="${FIXTURE:-$HERE/../bench-scaling/fixtures/$KOTLIN_VERSION/jvm-50}"
FIXTURE="$(cd "$FIXTURE" && pwd)"
EDIT_FILE="${EDIT_FILE:-src/File25.kt}"
: "${JAR_PER_REQUEST:?set JAR_PER_REQUEST}"
: "${JAR_HELD:?set JAR_HELD}"
JAR_PER_REQUEST="$(realpath -m "$JAR_PER_REQUEST")"
JAR_HELD="$(realpath -m "$JAR_HELD")"
# shellcheck disable=SC2206
SCENARIOS=(${SCENARIOS:-full edit})
ROUNDS="${ROUNDS:-3}"
PRIME="${PRIME:-5}"
N="${N:-10}"

# Every JVM compiler daemon on the host is stopped, not only this run's: each
# series deletes the shared IC state those daemons own, and a daemon from
# another jar still listening on the fixture's socket would serve the series
# instead of the variant under test. Run on a host with no other kolt use.
DAEMON_PATTERN='java.*kolt\.daemon\.MainKt'


base="$HERE/results-$(date +%Y-%m-%d)-kotlin-${KOTLIN_VERSION}.md"
OUT="$base"
for i in 2 3 4 5 6 7 8 9; do
  [[ -e "$OUT" ]] || break
  OUT="${base%.md}-${i}.md"
done
[[ ! -e "$OUT" ]] || { echo "too many same-day runs" >&2; exit 1; }
RAW_DIR="${OUT%.md}-raw"
# Daemon logs are large; LOG_DIR keeps them out of the tree when set.
LOG_DIR="${LOG_DIR:-$RAW_DIR}"
mkdir -p "$RAW_DIR" "$LOG_DIR"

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
  for _ in $(seq 1 20); do
    pgrep -f "$DAEMON_PATTERN" >/dev/null || return 0
    sleep 0.2
  done
  pkill -9 -f "$DAEMON_PATTERN" 2>/dev/null || true
  sleep 0.3
}

BUMP_BASE=$(( $(date +%s) + 10 ))
BUMP_COUNTER=0
edit_once() {
  BUMP_COUNTER=$((BUMP_COUNTER + 1))
  echo "// bench-edit $BUMP_COUNTER" >>"$FIXTURE/$EDIT_FILE"
  touch -d "@$((BUMP_BASE + BUMP_COUNTER))" "$FIXTURE/$EDIT_FILE"
}
restore_edit_file() {
  sed -i '/^\/\/ bench-edit /d' "$FIXTURE/$EDIT_FILE"
}

BUILD_OUT="$(mktemp)"
trap 'restore_edit_file; rm -f "$BUILD_OUT"' EXIT

# Fails on a build error, on any subprocess path (kolt names every fallback,
# unreachable daemon or stale wire, with the word "subprocess"), and when no
# daemon from KOLT_DAEMON_JAR is alive afterwards: any of those would put a
# sample from the wrong process into the variant's column.
build_once() {
  local start end
  start=$(date +%s%N)
  (cd "$FIXTURE" && "$KOLT_BIN" build >"$BUILD_OUT" 2>&1) || {
    echo "FAIL: kolt build in $FIXTURE" >&2
    tail -20 "$BUILD_OUT" >&2
    exit 1
  }
  end=$(date +%s%N)
  if grep -q "subprocess" "$BUILD_OUT"; then
    echo "FAIL: build ran on the subprocess path:" >&2
    grep "subprocess" "$BUILD_OUT" >&2
    exit 1
  fi
  if ! pgrep -f "java.*-cp ${KOLT_DAEMON_JAR//./\\.}[: ].*kolt\.daemon\.MainKt" >/dev/null; then
    echo "FAIL: no daemon from $KOLT_DAEMON_JAR is running after the build" >&2
    exit 1
  fi
  echo $(( (end - start) / 1000000 ))
}

# The daemon dir is ~/.kolt/daemon/<projectHash>/<v>/ with projectHash the
# first 16 hex chars of sha256(absolute project path) (ProjectHash.kt). A
# throwaway build checks that the daemon path is taken.
DAEMON_DIR="$HOME/.kolt/daemon/$(printf '%s' "$FIXTURE" | sha256sum | cut -c1-16)/$KOTLIN_VERSION"
kill_daemon
rm -rf "$FIXTURE/build" "$DAEMON_DIR"
KOLT_DAEMON_JAR="$JAR_PER_REQUEST" build_once >/dev/null
grep -q "ic.wall_ms" "$DAEMON_DIR"/jvm-compiler-daemon*.log || {
  echo "no ic.wall_ms in $DAEMON_DIR — did the build take the daemon path?" >&2
  exit 1
}

stats() {
  printf '%s\n' "$@" | sort -n | awk '{a[NR]=$1} END {
    m = (NR % 2) ? a[(NR+1)/2] : (a[NR/2] + a[NR/2+1]) / 2
    printf "%s %s %s", m, a[1], a[NR] }'
}

run_series() {
  local scenario="$1" variant="$2" jar="$3" tag="$4"
  kill_daemon
  restore_edit_file
  rm -rf "$HOME/.kolt/daemon/ic" "$DAEMON_DIR" "$FIXTURE/build"
  local client=()
  local total=$((1 + PRIME + N)) i
  for ((i = 1; i <= total; i++)); do
    if (( i > 1 )); then
      case "$scenario" in
        full) rm -rf "$FIXTURE/build" ;;
        edit) edit_once ;;
      esac
    fi
    local ms
    ms=$(KOLT_DAEMON_JAR="$jar" build_once)
    (( i > 1 + PRIME )) && client+=("$ms")
  done
  local log
  log=$(ls "$DAEMON_DIR"/jvm-compiler-daemon*.log)
  # A smoke run once found the last ic.wall_ms line missing right after the
  # client exited; poll briefly before failing. Cause not confirmed.
  for _ in $(seq 1 25); do
    mapfile -t wall < <(grep -o '"ic.wall_ms","value":[0-9]*' "$log" | grep -o '[0-9]*$')
    (( ${#wall[@]} >= total )) && break
    sleep 0.2
  done
  cp "$log" "$LOG_DIR/$tag.log"
  if (( ${#wall[@]} != total )); then
    echo "FAIL: $tag expected $total ic.wall_ms lines, got ${#wall[@]}" >&2
    exit 1
  fi
  local kept=("${wall[@]:$((1 + PRIME))}")
  local s c
  s=$(stats "${kept[@]}")
  c=$(stats "${client[@]}")
  printf '%s %s\n' "$scenario/$variant" "${kept[*]}" >>"$RAW_DIR/samples.txt"
  printf '| %s | %s | %s | %d | %s | %s | %s | %s | %s |\n' \
    "$scenario" "$variant" "$tag" "${#kept[@]}" $s "$(IFS=,; echo "${kept[*]}")" \
    "$(echo "$c" | cut -d' ' -f1)" >>"$OUT"
  echo "  $tag ic.wall_ms median/min/max = $s; client median $(echo "$c" | cut -d' ' -f1)"
}

{
  echo "# BuildSession lifetime — warm JVM daemon (#561)"
  echo
  echo "- Date: $(date --iso-8601=seconds)"
  echo "- Host: $(uname -srm), $(nproc) CPUs, $(free -g | awk '/Mem:/ {print $2}') GiB"
  echo "- JDK (daemon): $("$HOME/.kolt/toolchains/jdk/25/bin/java" -version 2>&1 | head -1)"
  echo "- Harness commit: $(git -C "$REPO_ROOT" rev-parse --short HEAD)$(git -C "$REPO_ROOT" diff --quiet -- "$HERE" || echo ' (spike dir modified)')"
  echo "- kolt: \`$(display_path "$KOLT_BIN")\` ($("$KOLT_BIN" --version 2>&1 | head -1), commit $KOLT_COMMIT)"
  echo "- Kotlin (fixture, BTA impl): $KOTLIN_VERSION"
  echo "- Fixture: \`$(display_path "$FIXTURE")\`, edit file \`$EDIT_FILE\`"
  echo "- Per series: 1 daemon start + $PRIME warm-up + $N recorded builds; $ROUNDS rounds, variant order alternating"
  echo "- Load before run: \`$(uptime)\`"
  echo
  echo "| scenario | session | series | N | median ic.wall_ms | min | max | raw ic.wall_ms | client median (ms) |"
  echo "|---|---|---|---|---|---|---|---|---|"
} >"$OUT"

for scenario in "${SCENARIOS[@]}"; do
  for ((r = 1; r <= ROUNDS; r++)); do
    if (( r % 2 )); then order=(per-request held); else order=(held per-request); fi
    for variant in "${order[@]}"; do
      jar="$JAR_PER_REQUEST"
      [[ "$variant" == held ]] && jar="$JAR_HELD"
      echo "==> $scenario round $r $variant (load: $(cut -d' ' -f1-3 /proc/loadavg))"
      run_series "$scenario" "$variant" "$jar" "$scenario-r$r-$variant"
    done
  done
done
kill_daemon

{
  echo
  echo "## Pooled per condition"
  echo
  echo "| scenario | session | N | median | min | max |"
  echo "|---|---|---|---|---|---|"
  for scenario in "${SCENARIOS[@]}"; do
    for variant in per-request held; do
      # shellcheck disable=SC2207
      all=($(grep "^$scenario/$variant " "$RAW_DIR/samples.txt" | cut -d' ' -f2-))
      printf '| %s | %s | %d | %s | %s | %s |\n' "$scenario" "$variant" "${#all[@]}" $(stats "${all[@]}")
    done
  done
} >>"$OUT"

echo "results written to $OUT"
