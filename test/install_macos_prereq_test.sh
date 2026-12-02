#!/bin/sh
# On macOS the released binary loads Homebrew's curl and libarchive dylibs
# (#552). install.sh must refuse to install, and say what to run, when they
# are missing, and must get past the check when they are present.
set -eu

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
INSTALL_SH="${INSTALL_SH:-$SCRIPT_DIR/../install.sh}"

TESTDIR=$(mktemp -d)
trap 'rm -rf "$TESTDIR"' EXIT

mkdir -p "$TESTDIR/bin"
cat > "$TESTDIR/bin/uname" <<'UNAME'
#!/bin/sh
case "$1" in
    -s) echo Darwin ;;
    -m) echo arm64 ;;
esac
UNAME
chmod +x "$TESTDIR/bin/uname"

run_install() {
    PATH="$TESTDIR/bin:$PATH" HOME="$TESTDIR/home" \
        KOLT_TEST_BREW_PREFIX="$1" \
        KOLT_TEST_YANKED_URL="file://$TESTDIR/no-such-yanked" \
        sh "$INSTALL_SH" 2> "$TESTDIR/stderr"
}

EMPTY_PREFIX="$TESTDIR/brew-empty"
mkdir -p "$EMPTY_PREFIX"
if run_install "$EMPTY_PREFIX"; then
    echo "FAIL: install succeeded without Homebrew curl/libarchive" >&2
    exit 1
fi
if ! grep -q 'brew install curl libarchive' "$TESTDIR/stderr"; then
    echo "FAIL: missing-library error does not say what to run:" >&2
    cat "$TESTDIR/stderr" >&2
    exit 1
fi

# With both present the installer proceeds to its first fetch, which fails on
# the bogus YANKED URL; the prerequisite message must not appear.
FULL_PREFIX="$TESTDIR/brew-full"
mkdir -p "$FULL_PREFIX/opt/curl/lib" "$FULL_PREFIX/opt/libarchive/lib"
run_install "$FULL_PREFIX" || true
if grep -q 'brew install curl libarchive' "$TESTDIR/stderr"; then
    echo "FAIL: prerequisite error shown although both libraries are present" >&2
    exit 1
fi
if ! grep -q 'fetching YANKED manifest' "$TESTDIR/stderr"; then
    echo "FAIL: installer did not reach the first fetch:" >&2
    cat "$TESTDIR/stderr" >&2
    exit 1
fi

echo "PASS"
