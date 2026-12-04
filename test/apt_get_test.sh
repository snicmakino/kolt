#!/usr/bin/env bash
# Verify scripts/apt-get.sh retries a failing or hung `apt-get update` and
# package download, and still fails the step when every attempt fails
# (#592, #629).
set -u

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
APT_GET_SH="$SCRIPT_DIR/../scripts/apt-get.sh"

TESTDIR=$(mktemp -d)
trap 'rm -rf "$TESTDIR"' EXIT
export APT_GET_DELAY=0

failures=0
fail() {
  echo "FAIL: $1" >&2
  failures=$((failures + 1))
}

# A fake apt-get. A network call (`update` or `install --download-only`) fails
# until its call count reaches $SUCCEED_ON, or hangs on the first call when
# $HANG_FIRST is set. Any other call is the offline install and is logged.
cat >"$TESTDIR/fake-apt" <<'EOF'
#!/usr/bin/env bash
dir=$(dirname "$0")
case " $* " in
  " update "* | *" --download-only "*) ;;
  *) echo "$*" >>"$dir/installed"; sleep "${INSTALL_SECS:-0}"; exit 0 ;;
esac
n=$(( $(cat "$dir/count" 2>/dev/null || echo 0) + 1 ))
echo "$n" >"$dir/count"
if [ -n "${HANG_FIRST:-}" ] && [ "$n" -eq 1 ]; then exec sleep 60; fi
[ "$n" -ge "${SUCCEED_ON:-1}" ]
EOF
chmod +x "$TESTDIR/fake-apt"
export APT_GET_CMD="$TESTDIR/fake-apt"

reset() { rm -f "$TESTDIR/count" "$TESTDIR/installed"; }

for args in "update" "install -y libfoo-dev"; do
  reset
  # shellcheck disable=SC2086 # $args is an argument list, split on purpose
  if ! SUCCEED_ON=3 bash "$APT_GET_SH" $args >/dev/null 2>&1; then
    fail "$args: a failure that clears on the third attempt still failed the step"
  fi
  [ "$(cat "$TESTDIR/count")" = 3 ] || fail "$args: expected 3 attempts, got $(cat "$TESTDIR/count")"

  reset
  # shellcheck disable=SC2086
  if SUCCEED_ON=99 bash "$APT_GET_SH" $args >/dev/null 2>&1; then
    fail "$args: a persistent failure passed the step"
  fi

  reset
  start=$(date +%s)
  # shellcheck disable=SC2086
  if ! HANG_FIRST=1 SUCCEED_ON=2 APT_GET_TIMEOUT=2 bash "$APT_GET_SH" $args >/dev/null 2>&1; then
    fail "$args: a hung first attempt was not cut off and retried"
  fi
  [ $(( $(date +%s) - start )) -lt 30 ] || fail "$args: a hung attempt ran past its time limit"
done

# The packages are installed once, after the download, from the local cache,
# and dpkg is not cut off by the download time limit.
reset
if ! SUCCEED_ON=2 INSTALL_SECS=3 APT_GET_TIMEOUT=1 bash "$APT_GET_SH" install -y libfoo-dev >/dev/null 2>&1; then
  fail "install: the offline install was cut off by the download time limit"
fi
[ "$(cat "$TESTDIR/installed" 2>/dev/null)" = "install -y libfoo-dev" ] ||
  fail "install: expected one offline install of the packages, got '$(cat "$TESTDIR/installed" 2>/dev/null)'"

if [ "$failures" -ne 0 ]; then
  exit 1
fi
echo "apt_get_test: all checks passed"
