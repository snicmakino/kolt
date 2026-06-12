#!/usr/bin/env bash
# Fetch the C headers needed by the mingwX64 frontend verification harness.
#
# Downloads pinned curl + libarchive source tarballs and extracts their public
# headers into a harness-local include/ directory laid out so the cinterop .def
# files resolve <curl/curl.h>, <archive.h>, and <archive_entry.h> with a single
# -I<harness>/include. This keeps the harness independent of any volatile /tmp
# scratch dir: a clean checkout can reproduce R7.1 verification from these
# scripts alone.
#
# Idempotent: skips download if the tarball is already present, skips extract if
# the headers are already in place. Delete include/ and the tarballs to force a
# full refresh.
set -euo pipefail

CURL_VERSION="8.14.1"
LIBARCHIVE_VERSION="3.7.9"

CURL_TARBALL="curl-${CURL_VERSION}.tar.gz"
LIBARCHIVE_TARBALL="libarchive-${LIBARCHIVE_VERSION}.tar.gz"

CURL_URL="https://curl.se/download/${CURL_TARBALL}"
LIBARCHIVE_URL="https://github.com/libarchive/libarchive/releases/download/v${LIBARCHIVE_VERSION}/${LIBARCHIVE_TARBALL}"

# Optional offline source: reuse tarballs already downloaded by the #518 spike.
SPIKE_CACHE="/tmp/mingw-spike"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INCLUDE_DIR="${SCRIPT_DIR}/include"

download() {
    local tarball="$1" url="$2"
    local dest="${SCRIPT_DIR}/${tarball}"
    if [ -f "${dest}" ]; then
        echo "have ${tarball}"
        return
    fi
    if [ -f "${SPIKE_CACHE}/${tarball}" ]; then
        echo "reuse ${SPIKE_CACHE}/${tarball}"
        cp "${SPIKE_CACHE}/${tarball}" "${dest}"
        return
    fi
    echo "download ${url}"
    curl -fSL --retry 3 -o "${dest}" "${url}"
}

extract() {
    local tarball="$1"
    tar -xzf "${SCRIPT_DIR}/${tarball}" -C "${SCRIPT_DIR}"
}

if [ -f "${INCLUDE_DIR}/curl/curl.h" ] && \
   [ -f "${INCLUDE_DIR}/archive.h" ] && \
   [ -f "${INCLUDE_DIR}/archive_entry.h" ]; then
    echo "headers already present: ${INCLUDE_DIR}"
    exit 0
fi

download "${CURL_TARBALL}" "${CURL_URL}"
download "${LIBARCHIVE_TARBALL}" "${LIBARCHIVE_URL}"

extract "${CURL_TARBALL}"
extract "${LIBARCHIVE_TARBALL}"

mkdir -p "${INCLUDE_DIR}/curl"

# curl ships its headers under include/curl/; copy only the *.h files (skip
# Makefile.am/.in) so the -I points at a clean curl/ subtree.
cp "${SCRIPT_DIR}/curl-${CURL_VERSION}/include/curl/"*.h "${INCLUDE_DIR}/curl/"

# libarchive keeps archive.h / archive_entry.h under libarchive/; the .def
# expects them at the include root (headers = archive.h archive_entry.h).
cp "${SCRIPT_DIR}/libarchive-${LIBARCHIVE_VERSION}/libarchive/archive.h" "${INCLUDE_DIR}/"
cp "${SCRIPT_DIR}/libarchive-${LIBARCHIVE_VERSION}/libarchive/archive_entry.h" "${INCLUDE_DIR}/"

# Drop the extracted source trees; only include/ is needed downstream.
rm -rf "${SCRIPT_DIR}/curl-${CURL_VERSION}" "${SCRIPT_DIR}/libarchive-${LIBARCHIVE_VERSION}"

echo "headers ready: ${INCLUDE_DIR}"
