import argparse
from pathlib import Path
import re
import subprocess
import tempfile
import tomllib

parser = argparse.ArgumentParser()
parser.add_argument("--kolt", required=True, type=Path)
parser.add_argument("--strace", default="strace")
args = parser.parse_args()
kolt = args.kolt.resolve()
kotlin = tomllib.loads(Path("kolt.toml").read_text())["kotlin"]
version = kotlin["version"]
compiler = kotlin.get("compiler", version)

with tempfile.TemporaryDirectory(prefix="kolt-image-smoke-") as directory:
    root = Path(directory)
    (root / "src").mkdir()
    (root / "kolt.toml").write_text(f"""name = "image-smoke"
version = "0.0.1"
[kotlin]
version = "{version}"
compiler = "{compiler}"
[kotlin.plugins]
serialization = true
[build]
target = "jvm"
jvm_target = "25"
jdk = "25"
main = "smoke.main"
sources = ["src"]
[dependencies]
"org.jetbrains.kotlinx:kotlinx-serialization-json" = "1.7.3"
[repositories.central]
url = "https://repo1.maven.org/maven2"
[repositories.mirror]
url = "https://maven-central.storage-download.googleapis.com/maven2"
""")
    (root / "src/Main.kt").write_text("""package smoke
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
@Serializable data class Message(val text: String)
fun main() {
    val value = Message("image OK")
    val encoded = Json.encodeToString(Message.serializer(), value)
    check(Json.decodeFromString(Message.serializer(), encoded) == value)
    println(encoded)
}
""")
    build = subprocess.run(
        [
            args.strace,
            "-f",
            "-qq",
            "-s",
            "4096",
            "-e",
            "trace=execve",
            str(kolt),
            "build",
            "--no-daemon",
        ],
        cwd=root,
        capture_output=True,
        text=True,
        timeout=900,
    )
    if build.returncode:
        raise SystemExit(f"Native image smoke build failed (exit {build.returncode})")
    executed = re.findall(r'execve\("([^"\n]+)"[^\n]*\) = 0', build.stderr)
    if not any(path.endswith("/bin/kotlinc-native-image") for path in executed):
        raise SystemExit("Native image canary failed: image binary did not execute")
    if any(path.endswith("/bin/kotlinc") for path in executed):
        raise SystemExit("Native image canary failed: JVM launcher executed")
    run = subprocess.run(
        [str(kolt), "run", "--no-daemon"],
        cwd=root,
        capture_output=True,
        text=True,
        timeout=120,
    )
    if run.returncode or '{"text":"image OK"}' not in run.stdout.splitlines():
        raise SystemExit("Native image canary failed: generated serializer did not run")
    print(
        "Native image canary OK: image executed, JVM launcher absent, serializer round trip passed"
    )
