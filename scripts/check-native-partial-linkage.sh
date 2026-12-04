#!/usr/bin/env bash
set -euo pipefail

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
client=$(realpath "${1:?Pass the kolt executable}")
konan_home=$(realpath "${2:?Pass the installed konanc distribution}")
jdk_home=$(realpath "${3:?Pass JDK 25 home}")
compiler_version=$(basename "$konan_home")
fixture="$repo/test/fixtures/native-partial-linkage"
daemon_jar="${KOLT_NATIVE_DAEMON_JAR:-$repo/kolt-native-compiler-daemon/build/debug/kolt-native-compiler-daemon.jar}"
work=$(mktemp -d /tmp/k564.XXXXXX)
started=$(date +%s)
server_pid=
cleanup() {
  status=$?
  if [[ -n "$server_pid" ]]; then
    kill "$server_pid" 2>/dev/null || true
    wait "$server_pid" 2>/dev/null || true
  fi
  if (( status == 0 )); then
    rm -rf "$work"
  else
    echo "Evidence retained at $work" >&2
  fi
}
trap cleanup EXIT
ulimit -c 0

compiler_env=(env -u KONAN_DATA_DIR -u JAVA_OPTS -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS "JAVA_HOME=$jdk_home" NO_COLOR=1)
compiler_args=(-J--sun-misc-unsafe-memory-access=allow -J--enable-native-access=ALL-UNNAMED "-Xkonan-data-dir=$konan_home/data" -target linux_x64)
compile() {
  "${compiler_env[@]}" "$konan_home/bin/konanc" "${compiler_args[@]}" "$@"
}
mkdir -p "$work/klibs/v1" "$work/klibs/v2" "$work/repository" "$work/control-cache"
compile "$fixture/api-v1/Api.kt" -p library -o "$work/klibs/v1/api" > "$work/api-v1.log" 2>&1
compile "$fixture/api-v2/Api.kt" -p library -o "$work/klibs/v2/api" > "$work/api-v2.log" 2>&1
compile "$fixture/consumer/Consumer.kt" -p library -l "$work/klibs/v1/api.klib" -o "$work/klibs/consumer" > "$work/consumer.log" 2>&1

python3 - "$work" <<'PY'
import hashlib
import json
from pathlib import Path
import shutil
import sys

work = Path(sys.argv[1])
group = "dev.kolt.fixture"
attributes = {
    "org.jetbrains.kotlin.platform.type": "native",
    "org.jetbrains.kotlin.native.target": "linux_x64",
    "org.gradle.usage": "kotlin-api",
    "org.gradle.category": "library",
}
for module, version, source in [
    ("api", "1.0", "v1/api.klib"),
    ("api", "2.0", "v2/api.klib"),
    ("consumer", "1.0", "consumer.klib"),
]:
    platform_module = module + "-linuxx64"
    base = work / "repository/dev/kolt/fixture"
    root = base / module / version
    target = base / platform_module / version
    root.mkdir(parents=True)
    target.mkdir(parents=True)
    filename = f"{platform_module}-{version}.klib"
    artifact = target / filename
    shutil.copyfile(work / "klibs" / source, artifact)
    root_metadata = {"formatVersion": "1.1", "variants": [{
        "name": "linuxX64ApiElements", "attributes": attributes,
        "available-at": {"group": group, "module": platform_module, "version": version},
    }]}
    dependencies = []
    if module == "consumer":
        dependencies = [{"group": group, "module": "api", "version": {"requires": "1.0"}}]
    target_metadata = {"formatVersion": "1.1", "variants": [{
        "name": "linuxX64ApiElements", "attributes": attributes,
        "files": [{"name": filename, "url": filename,
                   "sha256": hashlib.sha256(artifact.read_bytes()).hexdigest()}],
        "dependencies": dependencies,
    }]}
    (root / f"{module}-{version}.module").write_text(json.dumps(root_metadata))
    (target / f"{platform_module}-{version}.module").write_text(json.dumps(target_metadata))
PY

python3 -u - "$work" > "$work/server.log" 2>&1 <<'PY' &
from functools import partial
from http.server import HTTPServer, SimpleHTTPRequestHandler
from pathlib import Path
import sys

work = Path(sys.argv[1])
handler = partial(SimpleHTTPRequestHandler, directory=str(work / "repository"))
with HTTPServer(("127.0.0.1", 0), handler) as server:
    (work / "port").write_text(str(server.server_port))
    server.serve_forever()
PY
server_pid=$!
for attempt in {1..100}; do
  if [[ -s "$work/port" ]]; then break; fi
  if ! kill -0 "$server_pid" 2>/dev/null; then cat "$work/server.log" >&2; exit 1; fi
  sleep 0.1
done
test -s "$work/port"
port=$(cat "$work/port")

for mode in daemon subprocess; do
  for consistency in inconsistent consistent; do
    (
      case_name="$mode-$consistency"
      case_home="$work/$case_name-home"
      project="$work/$case_name"
      mkdir -p "$case_home/.kolt/toolchains/konanc" "$case_home/.kolt/toolchains/jdk" "$project/src"
      ln -s "$konan_home" "$case_home/.kolt/toolchains/konanc/$compiler_version"
      ln -s "$jdk_home" "$case_home/.kolt/toolchains/jdk/25"
      cp "$fixture/app/Main.kt" "$project/src/Main.kt"
      api_version=1.0
      if [[ "$consistency" == inconsistent ]]; then api_version=2.0; fi
      sed -e "s/@COMPILER@/$compiler_version/g" -e "s/@API_VERSION@/$api_version/g" -e "s/@PORT@/$port/g" \
        "$fixture/kolt.toml.template" > "$project/kolt.toml"
      cd "$project"
      client_env=(env -u KONAN_DATA_DIR -u JAVA_OPTS -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS "HOME=$case_home" "JAVA_HOME=$jdk_home" NO_COLOR=1 "KOLT_NATIVE_DAEMON_JAR=$daemon_jar")
      trap '"${client_env[@]}" "$client" daemon stop >/dev/null 2>&1 || true' EXIT
      options=()
      if [[ "$mode" == subprocess ]]; then options+=(--no-daemon); fi
      if ! "${client_env[@]}" "$client" build "${options[@]}" > "$work/$case_name.stdout" 2> "$work/$case_name.stderr"; then
        cat "$work/$case_name.stdout" "$work/$case_name.stderr" >&2
        exit 1
      fi
      cat "$work/$case_name.stdout" "$work/$case_name.stderr"
      if [[ "$mode" == daemon ]]; then
        grep -q 'starting native compiler daemon' "$work/$case_name.stderr"
      elif grep -q 'starting native compiler daemon' "$work/$case_name.stderr"; then
        exit 1
      fi
      if grep -Eq 'falling back to subprocess|this build runs as subprocess' "$work/$case_name.stderr"; then exit 1; fi
      python3 - "$work/$case_name.stderr" "$work/$case_name.warnings" "$consistency" <<'PY'
from pathlib import Path
import sys

text = Path(sys.argv[1]).read_text()
marker = "warning:"
start = text.find(marker)
warnings = text[start:] if start >= 0 else ""
Path(sys.argv[2]).write_text(warnings)
if sys.argv[3] == "inconsistent":
    assert "Function 'missingSymbol' can not be called" in warnings, text
    assert "No function found for symbol 'fixture.api/missingSymbol" in warnings, text
    assert warnings.count(marker) == 1, text
else:
    assert not warnings, text
PY
      test -f build/debug/linuxX64/partial-linkage.kexe
      if [[ "$consistency" == consistent ]]; then
        test "$(build/debug/linuxX64/partial-linkage.kexe)" = 42
      fi
    )
  done
done
cmp "$work/daemon-inconsistent.warnings" "$work/subprocess-inconsistent.warnings"
cmp "$work/daemon-consistent.warnings" "$work/subprocess-consistent.warnings"

control_project="$work/subprocess-inconsistent/build/debug/linuxX64/partial-linkage-klib"
control_cache="$work/subprocess-inconsistent-home/.kolt/cache/dev/kolt/fixture"
compile -p program -e main -g "-Xinclude=$control_project" \
  -l "$control_cache/consumer-linuxx64/1.0/consumer-linuxx64-1.0.klib" \
  -l "$control_cache/api-linuxx64/2.0/api-linuxx64-2.0.klib" \
  -Xenable-incremental-compilation "-Xic-cache-dir=$work/control-cache" -o "$work/control" \
  > "$work/control-link.stdout" 2> "$work/control-link.stderr"
test ! -s "$work/control-link.stderr"
python3 - "$work" <<'PY'
from pathlib import Path
import subprocess
import sys

work = Path(sys.argv[1])
result = subprocess.run([str(work / "control.kexe")], capture_output=True, text=True)
(work / "control-runtime.stderr").write_text(result.stderr)
assert result.returncode != 0, result.stdout
assert "IrLinkageError" in result.stderr and "missingSymbol" in result.stderr, result.stderr
PY
elapsed=$(($(date +%s) - started))
echo "Partial linkage OK: four backend/dependency cases, identical warnings, silent control with IrLinkageError (${elapsed}s)"
