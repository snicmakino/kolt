# Stage 2 pre-implementation verification

Verified against Kotlin 2.5.0 after incorporating integration commit `fe6355a`,
including `b1a5412`, while retaining Stage 1 commit `34a17d4`.
All three prerequisites in the Decision (2026-12-04) comment passed.

Run `python3 spike/native-image-kotlinc/verify-first.py` from the repository
root after Stage 1 preparation. It uses the managed JDK 25 and replaces only
its own ignored verification directory. Results are in
[verify-first-results.json](verify-first-results.json); regenerated results
stay under `build/` for comparison before replacing the checked-in snapshot.

The non-embeddable Maven allopen and noarg jars match the bytes in the verified
compiler ZIP. The serialization jar and dependencies are those verified in
Stage 1. Allopen permits inheritance and overriding an otherwise final method;
noarg supplies a reflectively invoked zero-argument constructor; serialization
supplies a generated serializer used in a JSON round trip. Both launchers
compiled and executed all three successfully with identical output.

Both accept JVM target 21, language/API version 2.4, module name, classpath,
output directory, plugin arguments, and friend paths. A test compilation calls
an internal function in a separately compiled main module and executes it.
The check-shaped invocation passes a source directory and omits `-d` and
`-module-name`, just as `checkCommand` does. Common and actual sources compile
and run with `-Xmulti-platform` and `-Xcommon-sources`. The warning used by the
diagnostics parity tests is identical on both launchers.

The image is extracted and moved into `toolchains/kotlinc-native-image/2.5.0`
inside the verification workspace, retaining its own `bin/` and `lib/`.
During every image invocation, the Stage 1 JVM compiler distribution is
renamed out of reach and restored in a `finally` block. The classpath uses the
image's own stdlib and independently provisioned Maven dependencies. Compiler
option environment overrides are removed. This verifies that the relocated
release wrapper and image do not require the JVM distribution's `lib/`.

A source search found the daemon preconditions still enumerate compiler jars
in `KoltPaths.kotlincPath(version)/lib`. Native plugin fetching already uses
Maven, and JVM runtime/test dependencies resolve through Maven as well. The
JVM compiler distribution must remain available when attempting the daemon;
image-only subprocess and check operations do not need it.

An additional successful compile with only the image's automatic stdlib and
JDK used `strace -f -e trace=file`. No access to the managed JVM launcher's
library directory or the Stage 1 JVM distribution's library directory was
observed. The trace was inspected in memory and was not saved.
