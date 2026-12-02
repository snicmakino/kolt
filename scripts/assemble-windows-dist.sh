#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=scripts/assemble-dist.sh
source "$root/scripts/assemble-dist.sh"
cd "$root"

profile="${1:-release}"
version="$(awk -F '"' '$1 == "version = " {print $2; exit}' kolt.toml)"
[[ -n "$version" ]]
name="kolt-$version-windows-x64"
mkdir -p "$root/dist"
staging="$(mktemp -d "$root/dist/.windows-XXXXXX")"
case "$staging" in "$root"/dist/.windows-*) ;; *) exit 1 ;; esac
trap 'rm -rf -- "$staging"' EXIT
DIST_ROOT="$staging/$name"
mkdir -p "$DIST_ROOT/bin" "$DIST_ROOT/libexec/classpath"
cp "build/$profile/mingwX64/kolt.exe" "$DIST_ROOT/bin/"
cp "$root/LICENSE" "$DIST_ROOT/"
printf '%s\n' "$version" > "$DIST_ROOT/VERSION"
if [[ -d build/mingw64/licenses ]]; then
  cp -Lr build/mingw64/licenses "$DIST_ROOT/"
fi

declare -A dlls
for file in build/mingw64/bin/*.dll; do
  dlls["${file##*/}"]="$file"
done
stage_dlls() {
  local file="$1" dll source
  while IFS= read -r dll; do
    source="${dlls[$dll]:-}"
    if [[ -n "$source" && ! -e "$DIST_ROOT/bin/$dll" ]]; then
      cp "$source" "$DIST_ROOT/bin/"
      stage_dlls "$source"
    fi
  done < <(objdump -p "$file" | awk '/DLL Name:/ {print $3}')
}
stage_dlls "$DIST_ROOT/bin/kolt.exe"
[[ -e "$DIST_ROOT/bin/libcurl-4.dll" && -e "$DIST_ROOT/bin/libarchive-13.dll" ]]

for kind in jvm native; do
  stem="kolt-$kind-compiler-daemon"
  daemon_build="$stem/build/debug"
  if [[ "$kind" == jvm ]]; then
    daemon_build="${KOLT_WINDOWS_JVM_BUILD:-$daemon_build}"
  fi
  destination="$DIST_ROOT/libexec/$stem"
  mkdir -p "$destination/deps"
  cp "$daemon_build/$stem.jar" "$destination/"
  cp_entries=("@KOLT_LIBEXEC@/$stem/$stem.jar")
  while IFS= read -r jar || [[ -n "$jar" ]]; do
    basename="${jar##*/}"
    [[ ! -e "$destination/deps/$basename" ]]
    cp "$jar" "$destination/deps/"
    cp_entries+=("@KOLT_LIBEXEC@/$stem/deps/$basename")
  done < "$daemon_build/$stem-runtime.classpath"
  main_class=kolt.daemon.MainKt
  if [[ "$kind" == native ]]; then main_class=kolt.nativedaemon.MainKt; fi
  printf '%s\n' '-cp' "$(IFS=';'; printf '%s' "${cp_entries[*]}")" "$main_class" \
    > "$DIST_ROOT/libexec/classpath/$stem.argfile"
done

fetch_bta_impl
(cd dist && tar -czf "$name.tar.gz" -C "$staging" "$name" && sha256sum "$name.tar.gz" > "$name.tar.gz.sha256")
