# Native-image kotlinc probe (#566)

This spike evaluates the JVM subprocess replacement at base `d63f07f`, under
ADR 0016 section 5 and ADR 0022's 2.3.0 floor. It does not change production
code or the daemon path. See [REPORT.md](REPORT.md) for the decision and
[assets.json](assets.json) and [results.json](results.json) for the evidence.

## Reproduce

Use Linux x86_64, Python 3, Bash, curl, unzip, tar, authenticated `gh`, and JDK 25.
Set `JAVA_HOME` to the JDK installation. From the repository root:

```sh
bash spike/native-image-kotlinc/prepare.sh
OTHER_BUILDS_SEEN=yes python3 spike/native-image-kotlinc/run.py
python3 spike/native-image-kotlinc/summarize.py
```

Set `OTHER_BUILDS_SEEN` to `yes` or `no` based on host observation; it defaults
to `yes` conservatively. The harness never inspects or stops other processes.
It invokes `uptime` before each series and preserves only its load averages.
If load remains high, wait at most 15 minutes and then measure with the shared
host label; do not skip measurement. The recorded run started under modest
load relative to 16 logical CPUs, so no settling delay was necessary.

`prepare.sh` downloads the official Kotlin 2.5.0 JVM compiler and Linux native
image and verifies their SHA-256 sidecars, plus the image's GitHub API digest.
It fetches serialization 1.7.3 core and JSON runtime jars with SHA-256 checks.
The non-embeddable serialization compiler plugin is the Maven artifact selected
by kolt's `PluginJarFetcher`; Maven has no SHA-256 sidecar for this artifact,
so preparation requires byte identity with the plugin in the verified compiler
ZIP. The report records its SHA-256. Downloads and extracted tools stay in
ignored `build/`. The preparation step regenerates only the worktree-local
`bench-scaling/fixtures/2.5.0/jvm-1` and `jvm-25` fixtures.

`inventory.py` queries every GitHub release API page and records all native
image assets, including hash sidecars and SPDX files, from the publication of
2.3.0 through version 2.5.0, including intervening prereleases. It matches both
observed naming families and records explicit empty asset lists. Re-running it
refreshes the snapshot and may include later-published releases in that range.

## Measurement contract

Small and medium copy the deterministic `bench-scaling/gen.sh` fixtures with
1 and 25 generated source files, plus the shared utility file (2 and 26 Kotlin
files total). Serialization explicitly calls `Message.serializer()` and checks
a JSON round trip. Removing `-Xplugin` is a negative control: both compilers
must fail on the missing generated serializer. Error and warning fixtures
exercise a return type mismatch and a deprecated call.

The argument suffix is identical for JVM and image. It follows
`SubprocessCompilerBackend.subprocessArgv` and `BuildCommands`'s main compile:
optional `-cp`, expanded absolute source files, `-jvm-target 25`, optional
`-Xplugin=...`, `-module-name`, `-d`. The plugin fixture's resolved classpath
contains core, JSON, and stdlib. No extra language flags apply because language
and compiler versions are equal. No `-include-runtime` or packaging cost is
included. Both paths write to the same freshly removed classes directory.
The image uses the release's `.sh` launcher, which sets `java.home` and
`kotlin.home` before executing the ELF image; the JVM uses the stock `kotlinc`
shell launcher and its default heap settings.

Both receive the same `JAVA_HOME`, `NO_COLOR=1`, and `LC_ALL=C.UTF-8`. User Java
option variables, compiler overrides, `KOTLIN_RUNNER`, and `CLASSPATH` are
removed. Cold means a fresh compiler process per sample, with no daemon or
incremental state; OS page caches remain warm. Functional probes run first,
then 10 measured rounds per fixture. Odd rounds run JVM then image; even rounds
run image then JVM. All samples, including failures, are retained. No sample
is discarded or counted as a successful compile merely because it exits fast.

Wall time uses Python's monotonic `perf_counter_ns`, from process creation
through captured output and exit. Each successful timed compilation is executed
with Java outside the timing interval; `summarize.py` checks its exit code and
output against the JVM probe. Diagnostic equality is checked before path
redaction. Only repository and JDK roots are replaced in persisted arguments
and output, with `<repo>` and `<jdk>` placeholders.

The median averages the two middle samples. A speed win requires successful
compiles and non-overlapping observed ranges (`image.max < jvm.min`) for each
fixture. This deliberately conservative operational reading of "outside the
spread" is not a statistical confidence interval or a cross-machine claim.
`results.json` checkpoints during execution, so an interrupted run is partial;
`summarize.py` requires all 60 measurements, validates execution order and
runtime results, recomputes summaries, and checks diagnostic and negative
controls before reporting PASS.
