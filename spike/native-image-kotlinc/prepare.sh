#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build
python3 inventory.py
gh release download v2.5.0 --repo JetBrains/kotlin \
  --pattern '*graalvm*linux*tar.gz*' --pattern 'kotlin-compiler-2.5.0.zip*' \
  --dir build --skip-existing
python3 - <<'PY'
import hashlib
import json
from pathlib import Path
release = next(r for r in json.loads(Path('assets.json').read_text()) if r['tag'] == 'v2.5.0')
for name in ['kotlin-compiler-2.5.0.zip', 'kotlin-compiler-graalvm-native-image-linux-x86_64-2.5.0.tar.gz']:
    archive = Path('build') / name
    actual = hashlib.sha256(archive.read_bytes()).hexdigest()
    expected = Path(str(archive) + '.sha256').read_text().split()[0]
    digest = next((a['digest'] for a in release['assets'] if a['name'] == name), None)
    if actual != expected or (digest and digest != 'sha256:' + actual):
        print('Checksum mismatch:', name)
        exit(1)
    print('Verified:', name, actual)
PY
unzip -qo build/kotlin-compiler-2.5.0.zip -d build
tar xzf build/kotlin-compiler-graalvm-native-image-linux-x86_64-2.5.0.tar.gz -C build
for artifact in kotlinx-serialization-core-jvm kotlinx-serialization-json-jvm; do
  base="https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/$artifact/1.7.3/$artifact-1.7.3.jar"
  curl --fail --silent --show-error --location "$base" -o "build/$artifact-1.7.3.jar"
  curl --fail --silent --show-error --location "$base.sha256" -o "build/$artifact-1.7.3.jar.sha256"
done
plugin_url="https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-serialization-compiler-plugin/2.5.0/kotlin-serialization-compiler-plugin-2.5.0.jar"
curl --fail --silent --show-error --location "$plugin_url" -o build/serialization-plugin.jar
python3 - <<'PY'
import hashlib
from pathlib import Path
# The Maven plugin has no SHA-256 sidecar; match the verified compiler distribution.
if Path('build/serialization-plugin.jar').read_bytes() != Path('build/kotlinc/lib/kotlinx-serialization-compiler-plugin.jar').read_bytes():
    print('Plugin differs from the verified compiler distribution')
    exit(1)
for jar in Path('build').glob('kotlinx-*.jar'):
    actual = hashlib.sha256(jar.read_bytes()).hexdigest()
    if actual != Path(str(jar) + '.sha256').read_text().split()[0]:
        print('Checksum mismatch:', jar.name)
        exit(1)
    print('Verified:', jar.name, actual)
PY
KOTLIN_VERSION=2.5.0 bash ../bench-scaling/gen.sh 1 25 > /dev/null
