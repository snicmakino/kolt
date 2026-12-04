#!/usr/bin/env bash
# Verify scripts/apt-update.sh retries a failing `apt-get update` and still
# fails the step when every attempt fails (#592).
set -u

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
APT_UPDATE_SH="$SCRIPT_DIR/../scripts/apt-update.sh"

TESTDIR=$(mktemp -d)
trap 'rm -rf "$TESTDIR"' EXIT
export APT_UPDATE_DELAY=0

failures=0
fail() {
  echo "FAIL: $1" >&2
  failures=$((failures + 1))
}

# A fake apt-get that fails until its call count reaches $1.
cat >"$TESTDIR/fake-apt" <<'EOF'
#!/usr/bin/env bash
count_file="$(dirname "$0")/count"
n=$(( $(cat "$count_file" 2>/dev/null || echo 0) + 1 ))
echo "$n" >"$count_file"
[ "$n" -ge "$SUCCEED_ON" ]
EOF
chmod +x "$TESTDIR/fake-apt"
export APT_UPDATE_CMD="$TESTDIR/fake-apt"

rm -f "$TESTDIR/count"
if ! SUCCEED_ON=3 bash "$APT_UPDATE_SH" >/dev/null 2>&1; then
  fail "a failure that clears on the third attempt still failed the step"
fi
[ "$(cat "$TESTDIR/count")" = 3 ] || fail "expected 3 attempts, got $(cat "$TESTDIR/count")"

rm -f "$TESTDIR/count"
if SUCCEED_ON=99 bash "$APT_UPDATE_SH" >/dev/null 2>&1; then
  fail "a persistent failure passed the step"
fi

# A fake apt-get that hangs on its first call and succeeds afterwards.
cat >"$TESTDIR/hang-apt" <<'EOF2'
#!/usr/bin/env bash
count_file="$(dirname "$0")/count"
n=$(( $(cat "$count_file" 2>/dev/null || echo 0) + 1 ))
echo "$n" >"$count_file"
[ "$n" -ge 2 ] || exec sleep 60
EOF2
chmod +x "$TESTDIR/hang-apt"

rm -f "$TESTDIR/count"
start=$(date +%s)
if ! APT_UPDATE_CMD="$TESTDIR/hang-apt" APT_UPDATE_TIMEOUT=2 bash "$APT_UPDATE_SH" >/dev/null 2>&1; then
  fail "a hung first attempt was not cut off and retried"
fi
[ $(( $(date +%s) - start )) -lt 30 ] || fail "a hung attempt ran past its time limit"

if [ "$failures" -ne 0 ]; then
  exit 1
fi
echo "apt_update_test: all checks passed"
