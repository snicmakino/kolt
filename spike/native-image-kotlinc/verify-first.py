import json
import os
import shutil
import subprocess
import tarfile
from pathlib import Path

root = Path("spike/native-image-kotlinc").resolve()
build = root / "build"
work = build / "verify-first"
shutil.rmtree(work, ignore_errors=True)
work.mkdir()
jdk = Path.home() / ".kolt/toolchains/jdk/25"
env = {
    k: v
    for k, v in os.environ.items()
    if k
    not in (
        "JAVA_OPTS",
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "KOTLIN_HOME",
        "KOTLIN_RUNNER",
        "KOTLIN_COMPILER",
        "CLASSPATH",
    )
}
env.update(JAVA_HOME=str(jdk), NO_COLOR="1", LC_ALL="C.UTF-8")
imagehome = work / "toolchains/kotlinc-native-image/2.5.0"
imagehome.parent.mkdir(parents=True, exist_ok=True)
with tarfile.open(
    build / "kotlin-compiler-graalvm-native-image-linux-x86_64-2.5.0.tar.gz"
) as archive:
    archive.extractall(work / "extract", filter="data")
shutil.move(str(next((work / "extract").iterdir())), imagehome)
stdlib = imagehome / "lib/kotlin-stdlib.jar"
pluginjars = {}
for name in ("allopen", "noarg"):
    jar = work / f"{name}.jar"
    url = f"https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-{name}-compiler-plugin/2.5.0/kotlin-{name}-compiler-plugin-2.5.0.jar"
    p = subprocess.run(["curl", "-fsSL", url, "-o", str(jar)])
    if p.returncode:
        exit(p.returncode)
    if (
        jar.read_bytes()
        != (build / f"kotlinc/lib/{name}-compiler-plugin.jar").read_bytes()
    ):
        print("Plugin artifact mismatch:", name)
        exit(1)
    pluginjars[name] = jar
pluginjars["serialization"] = build / "serialization-plugin.jar"
fixtures = {
    "allopen": (
        """package probe
annotation class OpenMe
@OpenMe class Base { fun value() = "base" }
class Derived : Base() { override fun value() = "opened" }
fun main() { check(Derived().value() == "opened"); println("allopen OK") }
""",
        ["-P", "plugin:org.jetbrains.kotlin.allopen:annotation=probe.OpenMe"],
    ),
    "noarg": (
        """package probe
annotation class EmptyConstructor
@EmptyConstructor class Model(val value: String)
fun main() { check(Model::class.java.getDeclaredConstructor().newInstance() is Model); println("noarg OK") }
""",
        ["-P", "plugin:org.jetbrains.kotlin.noarg:annotation=probe.EmptyConstructor"],
    ),
    "serialization": ((root / "sources/Serialization.kt").read_text(), []),
    "friend_main": ('package probe\ninternal fun hidden() = "friend OK"\n', []),
    "friend_test": (
        'package probe\nfun main() { check(hidden() == "friend OK"); println(hidden()) }\n',
        [],
    ),
    "warning": ("package probe\nfun warn(s: String): Int { return s!!.length }\n", []),
    "check": ('package probe\nfun main() { println("check OK") }\n', []),
    "mpp": ("expect fun answer(): Int\n", []),
}
for name, (source, _) in fixtures.items():
    (work / name).mkdir(exist_ok=True)
    (work / name / ("Library.kt" if name == "friend_main" else "Main.kt")).write_text(
        source
    )
(work / "mpp/Actual.kt").write_text(
    'actual fun answer(): Int = 42\nfun main() { check(answer() == 42); println("mpp OK") }\n'
)
results = {}


def run(args):
    p = subprocess.run(
        [str(x) for x in args], cwd=work, env=env, capture_output=True, text=True
    )
    clean = lambda s: s.replace(str(root), "<spike>").replace(str(jdk), "<jdk>")
    return dict(exit_code=p.returncode, stdout=clean(p.stdout), stderr=clean(p.stderr))


def runtime(out, name, cp):
    main = (
        "MainKt"
        if name == "serialization"
        else ("ActualKt" if name == "mpp" else "probe.MainKt")
    )
    return run([jdk / "bin/java", "-cp", ":".join(str(x) for x in [out, *cp]), main])


for variant, compiler in [
    ("jvm", build / "kotlinc/bin/kotlinc"),
    ("image", imagehome / "bin/kotlinc-native-image.sh"),
]:
    results[variant] = {}
    hidden = None
    if variant == "image":
        hidden = build / "kotlinc-hidden"
        (build / "kotlinc").rename(hidden)
    try:
        for name, (_, options) in fixtures.items():
            cp = [stdlib]
            if name == "serialization":
                cp += [
                    build / f"kotlinx-serialization-{k}-jvm-1.7.3.jar"
                    for k in ("core", "json")
                ]
            if name == "friend_test":
                cp += [work / f"{variant}-friend_main"]
            out = work / f"{variant}-{name}"
            args = ["-cp", ":".join(str(x) for x in cp)]
            if name == "check":
                args += [str(work / name)]
            else:
                args += [str(p) for p in sorted((work / name).glob("*.kt"))]
            args += [
                "-jvm-target",
                "21",
                "-language-version",
                "2.4",
                "-api-version",
                "2.4",
            ]
            if name in pluginjars:
                args += ["-Xplugin=" + str(pluginjars[name]), *options]
            if name == "mpp":
                args += [
                    "-Xmulti-platform",
                    "-Xcommon-sources=" + str(work / "mpp/Main.kt"),
                ]
            if name == "friend_test":
                args += ["-Xfriend-paths=" + str(work / f"{variant}-friend_main")]
            if name != "check":
                args += ["-module-name", "verify", "-d", str(out)]
            res = run([compiler, *args])
            results[variant][name] = res
            if res["exit_code"] == 0 and name not in (
                "friend_main",
                "warning",
                "check",
            ):
                res["runtime"] = runtime(out, name, cp)
            print(variant, name, json.dumps(res), flush=True)
    finally:
        if hidden:
            hidden.rename(build / "kotlinc")
(root / "build/verify-first-results.json").write_text(
    json.dumps(results, indent=2) + "\n"
)
failed = []
for name in results["jvm"]:
    for variant in results:
        value = results[variant][name]
        if value["exit_code"] or value.get("runtime", {}).get("exit_code", 0):
            failed.append((variant, name))
    if results["jvm"][name] != results["image"][name]:
        failed.append(("parity", name))
print("Verify first:", "PASS" if not failed else failed)
exit(bool(failed))
