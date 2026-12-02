# mingwX64 frontend verification harness

This is the historical frontend harness from before #529. Its patch applies to
revisions before the permanent mingwX64 cinterop definitions. For the current
Windows binding and link check, run
[`check-mingw-cinterop.ps1`](../../scripts/check-mingw-cinterop.ps1) with the
Windows Kotlin/Native compiler directory and the MSYS2 `mingw64` prefix.

Reproducible harness for R7.1 of spec `527-mingw-fs-types`: cross-compile kolt
for `mingwX64` from Linux and confirm the set of files reporting Kotlin/Native
**frontend** errors stays within the process-spawn / unix-socket cluster.

This harness only checks the frontend (compile-to-klib analysis). It does not
link a Windows binary: the cinterop `.def` mingw branches and the curl/libarchive
link are out of scope here and owned by #529. The harness applies a throwaway
`.def` patch and reverts it; **no `.def` change is ever committed**.

## What is committed vs regenerated

Committed: `fetch-headers.sh`, `def-mingw.patch`, `README.md`, `.gitignore`.

Regenerated (git-ignored): `include/` and the `*.tar.gz` source tarballs.
`fetch-headers.sh` recreates them, so a clean checkout reproduces the run from
the committed files alone.

## Reproduce (clean working tree)

```sh
# 0. Build a fresh kolt that supports --target (the installed ~/.local/bin/kolt
#    may predate it). Run from the repo root.
kolt build
BIN=./build/debug/kolt.kexe

# 1. Fetch curl 8.14.1 + libarchive 3.7.9 headers into spike/mingw-frontend/include/.
#    Idempotent; reuses /tmp/mingw-spike/*.tar.gz offline if present, else fetches
#    from curl.se / github.com/libarchive.
bash spike/mingw-frontend/fetch-headers.sh

# 2. Add the throwaway mingw_x64 cinterop branches (points -I at the harness headers).
git apply spike/mingw-frontend/def-mingw.patch

# 3. Cross-compile the frontend for mingwX64. Expect a non-zero exit and frontend errors.
"$BIN" build --target=mingwX64 2>&1 | tee /tmp/mingw-build-out.log

# 4. Print the set of source files that reported frontend errors.
grep -oE 'src/nativeMain/kotlin/kolt/[^:]+\.kt' /tmp/mingw-build-out.log \
    | sort -u | xargs -n1 basename | sort -u

# 5. ALWAYS revert the .def patch. Leaves no tracked-file mutation behind.
git checkout -- src/nativeInterop
git status --porcelain src/nativeInterop/   # must be empty
```

## Baseline (current HEAD, before any 527 leaf/seam change)

Running the sequence at the start of this feature produces **95 frontend errors
across exactly these 12 files**:

```
InfoCommand.kt        src/nativeMain/kotlin/kolt/cli/InfoCommand.kt
InitCommand.kt        src/nativeMain/kotlin/kolt/cli/InitCommand.kt
WatchLoop.kt          src/nativeMain/kotlin/kolt/cli/WatchLoop.kt
ProjectLock.kt        src/nativeMain/kotlin/kolt/concurrency/ProjectLock.kt
FileSystem.kt         src/nativeMain/kotlin/kolt/infra/FileSystem.kt
Process.kt            src/nativeMain/kotlin/kolt/infra/Process.kt
Symlink.kt            src/nativeMain/kotlin/kolt/infra/Symlink.kt
Uploader.kt           src/nativeMain/kotlin/kolt/infra/Uploader.kt
SockaddrUn.kt         src/nativeMain/kotlin/kolt/infra/net/SockaddrUn.kt
UnixSocket.kt         src/nativeMain/kotlin/kolt/infra/net/UnixSocket.kt
SelfUpdater.kt        src/nativeMain/kotlin/kolt/selfupdate/SelfUpdater.kt
ToolchainManager.kt   src/nativeMain/kotlin/kolt/tool/ToolchainManager.kt
```

No "expect has no actual" error appears at this baseline: no `mingwMain` leaf is
wired yet, which is expected — leaf wiring lands in later 527 tasks.

## Acceptance (after the full feature)

The frontend error file set must be a **subset of**:

```
{ Process.kt, WatchLoop.kt, UnixSocket.kt, SockaddrUn.kt }
```

These four belong to the process-spawn (#528) and unix-socket IPC (#530) clusters
that 527 deliberately leaves for later slices. Any other file still in the set
means a seam this slice owns was missed.
