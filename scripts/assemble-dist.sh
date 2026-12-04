#!/usr/bin/env bash
#
# assemble-dist.sh — release tarball stitcher for kolt.
#
# Runs `kolt build` serially in three projects (root, kolt-jvm-compiler-daemon,
# kolt-native-compiler-daemon), fetches the `kotlin-build-tools-impl`
# classpath from Maven Central or its GCS mirror with sha256 pins,
# populates the ADR 0018 §1 tarball layout under
# `dist/kolt-<version>-linux-x64/`, and packs it into
# `dist/kolt-<version>-linux-x64.tar.gz`.
#
# Fail-fast: any non-zero build, sha mismatch, or copy failure aborts the
# remaining steps (`set -euo pipefail`).
#
# References: ADR 0018 §1, §2, §4; ADR 0019 §3; ADR 0027 §1;
# daemon-self-host design §Flow 2.
set -euo pipefail

# kotlin-build-tools-impl classpath pin.
#
# ADR 0019 §3 requires `-impl` to load via a child URLClassLoader parented by
# SharedApiClassesClassLoader, so we ship its runtime closure on a separate
# on-disk classpath (`libexec/kolt-bta-impl/`) rather than bundling into the
# daemon fat jar or routing through the kolt resolver. The set and sha256s
# below are the pinned
# `kotlin-build-tools-impl` transitive closure; update the set and the
# sha256s from `kolt-jvm-compiler-daemon/kolt.lock` (`classpath_bundles.bta_impl`,
# minus `kotlin-build-tools-api`) in lockstep when bumping the bundled Kotlin version.
#
# kotlin-stdlib + annotations are shipped in this directory even though the
# daemon's `[dependencies]` resolver closure already drops a stdlib jar into
# `libexec/<daemon>/deps/`. SharedApiClassesClassLoader is a sealed surface:
# it only exposes `kotlin.buildtools.api.*` upward, so the `-impl` child
# cannot reach the daemon-main `kotlin.*` classes through the parent chain.
# Issue #287: missing here, the impl child crashes at first compile with
# `NoClassDefFoundError: kotlin/jvm/internal/Intrinsics`. Pinning to the impl's
# version matches what `kotlin-build-tools-impl-<version>.pom` declares
# directly. `kotlin-build-tools-api` is **not** shipped here on
# purpose — it IS exposed through SharedApiClassesClassLoader (that is the
# loader's whole point) and the daemon's own deps/ already carries it.
#
# Format: "group:artifact:version:filename" (:-separated; filename is the
# exact Maven Central artifact name, including `-jvm` / version variants).
BTA_IMPL_JARS=(
  "org.jetbrains.kotlin:kotlin-build-tools-impl:2.5.0:kotlin-build-tools-impl-2.5.0.jar"
  "org.jetbrains.kotlin:kotlin-build-tools-cri-impl:2.5.0:kotlin-build-tools-cri-impl-2.5.0.jar"
  "org.jetbrains.kotlin:kotlin-compiler-embeddable:2.5.0:kotlin-compiler-embeddable-2.5.0.jar"
  "org.jetbrains.kotlin:kotlin-compiler-runner:2.5.0:kotlin-compiler-runner-2.5.0.jar"
  "org.jetbrains.kotlin:kotlin-daemon-client:2.5.0:kotlin-daemon-client-2.5.0.jar"
  "org.jetbrains.kotlin:kotlin-daemon-embeddable:2.5.0:kotlin-daemon-embeddable-2.5.0.jar"
  "org.jetbrains.kotlin:kotlin-reflect:1.6.10:kotlin-reflect-1.6.10.jar"
  "org.jetbrains.kotlin:kotlin-stdlib:2.5.0:kotlin-stdlib-2.5.0.jar"
  "org.jetbrains.kotlin:kotlin-tooling-core:2.5.0:kotlin-tooling-core-2.5.0.jar"
  "org.jetbrains.kotlin:typescript-export-standalone-embeddable:2.5.0:typescript-export-standalone-embeddable-2.5.0.jar"
  "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.0:kotlinx-coroutines-core-jvm-1.8.0.jar"
  "org.jetbrains:annotations:13.0:annotations-13.0.jar"
)

# SHA-256 digests in `sha256sum -c` input format: "<digest>  <filename>".
# Paired by filename with BTA_IMPL_JARS; order is not significant.
BTA_IMPL_SHA256=(
  "8cc03d8c0021b0794f5b8f4d383081bb9f9a8b0b9b7cdd5de9430a822de4317e  kotlin-build-tools-impl-2.5.0.jar"
  "50ad893a619caccd92f06694a07b71ad0b792bfbcf8ef5e0639bc5d96e3391b7  kotlin-build-tools-cri-impl-2.5.0.jar"
  "16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81  kotlin-compiler-embeddable-2.5.0.jar"
  "03d19c51a40df983c363a19184c176c46159f85b38d80f6158bbaf6eb280e6fa  kotlin-compiler-runner-2.5.0.jar"
  "08e9ecbf0a46fd02a8e6936d63ec07dead9603c516fbf3658a207e8626666e47  kotlin-daemon-client-2.5.0.jar"
  "68e7b6065b9270e64143b73156898182f9c167c4922ad921d5c1791872a52f8d  kotlin-daemon-embeddable-2.5.0.jar"
  "3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203  kotlin-reflect-1.6.10.jar"
  "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7  kotlin-stdlib-2.5.0.jar"
  "4dc5ec54a924c0d66d6f918e67aa28a569275a64cdfdaab11061c9eb9bb16b67  kotlin-tooling-core-2.5.0.jar"
  "89bd2639ee7dd85727fad2bdab007ef201ee39ea5444580d66e9fc8c941c8633  typescript-export-standalone-embeddable-2.5.0.jar"
  "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5  kotlinx-coroutines-core-jvm-1.8.0.jar"
  "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478  annotations-13.0.jar"
)

MAVEN_CENTRAL_BASE="https://repo1.maven.org/maven2"
MAVEN_MIRROR_BASE="https://maven-central.storage-download.googleapis.com/maven2"

# fetch_bta_impl — download the pinned `-impl` classpath into
# `${DIST_ROOT}/libexec/kolt-bta-impl/` and verify sha256s. Non-zero exit on
# failure from both sources or a sha mismatch (set -e carries the
# sha256sum -c failure).
fetch_bta_impl() {
  local target_dir="$DIST_ROOT/libexec/kolt-bta-impl"
  mkdir -p "$target_dir"
  local entry group artifact version filename group_path url
  for entry in "${BTA_IMPL_JARS[@]}"; do
    IFS=':' read -r group artifact version filename <<< "$entry"
    group_path="${group//./\/}"
    url="${MAVEN_CENTRAL_BASE}/${group_path}/${artifact}/${version}/${filename}"
    echo "assemble-dist: fetching ${group}:${artifact}:${version}"
    # Maven Central answers 429 or resets connections under shared-IP rate
    # limiting. `--retry-all-errors` because plain `--retry` skips resets.
    if ! curl -fsSL --retry 5 --retry-all-errors -o "${target_dir}/${filename}" "$url"; then
      echo "assemble-dist: Maven Central failed for ${filename}; retrying from GCS mirror" >&2
      curl -fsSL --retry 5 --retry-all-errors -o "${target_dir}/${filename}" \
        "${MAVEN_MIRROR_BASE}/${group_path}/${artifact}/${version}/${filename}"
    fi
  done
  echo "assemble-dist: verifying sha256 for kolt-bta-impl"
  (
    cd "$target_dir"
    printf '%s\n' "${BTA_IMPL_SHA256[@]}" | sha256sum -c -
  )
}

if [[ "${BASH_SOURCE[0]}" != "$0" ]]; then
  return
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

# Extract version from root kolt.toml (single `version = "..."` line).
VERSION="$(grep -E '^version = "' kolt.toml | head -n 1 | sed -E 's/^version = "(.*)"/\1/')"
if [[ -z "$VERSION" ]]; then
  echo "assemble-dist: failed to read version from kolt.toml" >&2
  exit 1
fi

DIST_ROOT="dist/kolt-${VERSION}-linux-x64"

# Wipe any previous dist/ so reruns are safe (design §release 配管: rerun safe).
rm -rf dist
mkdir -p "$DIST_ROOT"

KOLT="${KOLT:-./build/bin/linuxX64/releaseExecutable/kolt.kexe}"
# Resolve KOLT to an absolute path so the per-project `cd` below does not
# break relative defaults.
case "$KOLT" in
  /*) ;;
  *) KOLT="$ROOT_DIR/$KOLT" ;;
esac
if [[ ! -x "$KOLT" ]]; then
  echo "assemble-dist: KOLT binary not found or not executable: $KOLT" >&2
  exit 1
fi

# Run 3 x kolt build serially. `set -e` plus the subshell `exit` propagate
# failure so later projects do not run if an earlier one fails.
for project in "." "kolt-jvm-compiler-daemon" "kolt-native-compiler-daemon"; do
  echo "assemble-dist: building $project"
  (
    cd "$project"
    "$KOLT" build --release
  )
done

# Fetch kotlin-build-tools-impl from Maven Central or its mirror. Runs after the
# three `kolt build` invocations so that a broken local build fails before we
# touch the network.
fetch_bta_impl

# Daemon metadata: name -> main class FQN. The two daemons share the same
# JVM kind=app build shape (thin jar + runtime classpath manifest), and
# differ only in their main class (per `kolt.toml` [build].main) and their
# resolved deps. Main class FQNs follow Kotlin's file-class convention
# (`kolt.daemon.main` in kolt.toml -> `kolt.daemon.MainKt` on the JVM).
DAEMONS=(
  "kolt-jvm-compiler-daemon:kolt.daemon.MainKt"
  "kolt-native-compiler-daemon:kolt.nativedaemon.MainKt"
)

# `@KOLT_LIBEXEC@` is a placeholder that `install.sh` (or the CI companion in
# Task 4.3) rewrites to the absolute `libexec/` path at install time. Writing
# a placeholder rather than an absolute path keeps the tarball install-location
# agnostic (ADR 0018 §1 note that the tarball is the unit of relocation);
# emitting absolute paths here would hard-code `~/.local/share/kolt/<version>/`
# or equivalent into the release artifact. Post-install substitution is a
# `sed -i 's|@KOLT_LIBEXEC@|<abs libexec>|g'` pass over each argfile.
LIBEXEC_PLACEHOLDER="@KOLT_LIBEXEC@"

# copy_manifest_deps — copy every jar listed in the given runtime classpath
# manifest into `<target_dir>/` preserving its file name. Manifest entries
# are absolute paths (one per line, ADR 0027 §1); duplicates are flagged as
# a bug in the resolver rather than silently overwriting.
#
# The `|| [[ -n "$jar" ]]` keeps the last entry: ADR 0027 §1 pins the
# manifest format as "no trailing blank line", so the final line is
# unterminated and a vanilla `while IFS= read -r` would silently drop it.
# Issue #286: dropping the last entry left `kotlinx-serialization-json-jvm`
# out of the native daemon's deps/ and `ktoml-core-jvm` out of the JVM
# daemon's, which are precisely the alphabetical-last entries.
copy_manifest_deps() {
  local manifest="$1"
  local target_dir="$2"
  mkdir -p "$target_dir"
  local jar base
  while IFS= read -r jar || [[ -n "$jar" ]]; do
    [[ -z "$jar" ]] && continue
    base="$(basename "$jar")"
    if [[ -e "$target_dir/$base" ]]; then
      echo "assemble-dist: duplicate dep file name '$base' in $manifest" >&2
      exit 1
    fi
    cp "$jar" "$target_dir/$base"
  done < "$manifest"
}

# write_argfile — emit `<libexec>/classpath/<daemon>.argfile` in the
# `java @argfile` format (ADR 0018 §2): one switch per line, absolute paths,
# main class on the final line. Classpath ordering is: self jar, then
# manifest-order deps (alphabetical by file name, ADR 0027 §1), then the
# kolt-bta-impl jars (alphabetical by file name) via `@KOLT_LIBEXEC@`
# placeholders resolved at install time.
write_argfile() {
  local daemon="$1"
  local main_class="$2"
  local manifest="$3"
  local argfile="$DIST_ROOT/libexec/classpath/${daemon}.argfile"

  local cp_entries=()
  cp_entries+=("${LIBEXEC_PLACEHOLDER}/${daemon}/${daemon}.jar")
  local jar base
  # See `copy_manifest_deps` for why the last-line guard is required.
  while IFS= read -r jar || [[ -n "$jar" ]]; do
    [[ -z "$jar" ]] && continue
    base="$(basename "$jar")"
    cp_entries+=("${LIBEXEC_PLACEHOLDER}/${daemon}/deps/${base}")
  done < "$manifest"
  # kolt-bta-impl jars in alphabetical order for determinism.
  local impl_jar
  while IFS= read -r impl_jar; do
    base="$(basename "$impl_jar")"
    cp_entries+=("${LIBEXEC_PLACEHOLDER}/kolt-bta-impl/${base}")
  done < <(find "$DIST_ROOT/libexec/kolt-bta-impl" -maxdepth 1 -name '*.jar' | sort)

  local cpath
  # `:` separator is hard-coded; linuxX64 is the only supported target
  # today. Windows would need `;` and a per-platform branch here.
  local IFS=':'
  cpath="${cp_entries[*]}"
  unset IFS

  {
    printf '%s\n' '-cp'
    printf '%s\n' "$cpath"
    printf '%s\n' "$main_class"
  } > "$argfile"
}

# Populate the tarball layout (Task 3.3). Subdirectories are created just
# in time so a partial rerun after a failure leaves the previous tree in
# place for debugging (`rm -rf dist` at the top of the script provides the
# clean-slate idempotency).
mkdir -p "$DIST_ROOT/bin" "$DIST_ROOT/libexec/classpath"

# `bin/kolt` is the kolt.kexe produced by the root `kolt build --release`
# above (self-hosted). `KOLT` (used to drive the three builds) may point at
# the Gradle-built binary; `./build/release/linuxX64/kolt.kexe` is always the
# self-host release-profile output.
ROOT_KEXE="$ROOT_DIR/build/release/linuxX64/kolt.kexe"
if [[ ! -x "$ROOT_KEXE" ]]; then
  echo "assemble-dist: root kolt.kexe not found at $ROOT_KEXE" >&2
  exit 1
fi
cp "$ROOT_KEXE" "$DIST_ROOT/bin/kolt"
chmod +x "$DIST_ROOT/bin/kolt"

for entry in "${DAEMONS[@]}"; do
  IFS=':' read -r daemon main_class <<< "$entry"
  daemon_jar="$ROOT_DIR/$daemon/build/release/${daemon}.jar"
  manifest="$ROOT_DIR/$daemon/build/release/${daemon}-runtime.classpath"
  if [[ ! -f "$daemon_jar" ]]; then
    echo "assemble-dist: missing daemon jar: $daemon_jar" >&2
    exit 1
  fi
  if [[ ! -f "$manifest" ]]; then
    echo "assemble-dist: missing runtime classpath manifest: $manifest" >&2
    exit 1
  fi
  mkdir -p "$DIST_ROOT/libexec/$daemon"
  cp "$daemon_jar" "$DIST_ROOT/libexec/$daemon/${daemon}.jar"
  copy_manifest_deps "$manifest" "$DIST_ROOT/libexec/$daemon/deps"
  write_argfile "$daemon" "$main_class" "$manifest"
  echo "assemble-dist: populated libexec/$daemon"
done

# `VERSION` is the bare semver (no newline besides the trailing one `printf`
# emits; matches ADR 0018 §1 "bare semver, matches git tag").
printf '%s\n' "$VERSION" > "$DIST_ROOT/VERSION"

# Pack the tarball. `-C dist` cd's into dist/ first so the archive's top
# level is the versioned directory name (ADR 0018 §1: "extracts to a
# versioned top-level directory").
TARBALL="dist/kolt-${VERSION}-linux-x64.tar.gz"
tar czf "$TARBALL" -C dist "kolt-${VERSION}-linux-x64"

# Emit `<TARBALL>.sha256` in `sha256sum -c` input format (`<hex>  <basename>`).
# install.sh fetches both the tarball and this digest file and verifies
# integrity before extraction (ADR 0018 §4 + installer design §5).
# `(cd dist && ...)` keeps the digest's `<basename>` as just the filename so
# the file is install-location agnostic.
(cd dist && sha256sum "kolt-${VERSION}-linux-x64.tar.gz" > "kolt-${VERSION}-linux-x64.tar.gz.sha256")

echo "assemble-dist: wrote $TARBALL"
echo "assemble-dist: wrote $TARBALL.sha256"
