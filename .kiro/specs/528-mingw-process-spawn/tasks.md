# Implementation Plan

> **Single-target compilation note (ADR 0035)**: kolt compiles common + exactly one leaf source set per invocation. `kolt build` / `kolt test` (linuxX64) never feed mingwMain to konanc, so the mingwMain `actual`s introduced in task 3 are not required for the linuxX64 build to stay green. Kotlin's "every expect needs an actual in every target" rule is only enforced when that target is the resolved leaf (i.e. `--target=mingwX64`, exercised by the spike harness in task 4). This is why the POSIX seam (task 2) and the mingwX64 actuals (task 3) can land as separate, parallel-capable groups.

- [ ] 1. Foundation — Windows command-line and environment-block helpers
- [x] 1.1 (P) Windows command-line quoting helper
  - Implement `joinToWindowsCommandLine` in cinterop-free common code, applying the `CommandLineToArgvW` reverse-quoting rules (quote args containing whitespace or quotes, double backslash runs that precede a quote, escape embedded quotes as `\"`)
  - New common file compiles for all configured targets (no cinterop dependency)
  - Unit test covers: whitespace-containing arg, embedded quote, backslash run immediately before a quote (doubling rule), empty-string arg, simple arg passthrough
  - Observable: `WindowsCommandLineTest` passes under `kolt test` on linuxX64
  - _Requirements: 1.1, 2.1_
  - _Boundary: Windows pure helpers_
- [x] 1.2 (P) Windows environment-block merge helper
  - Implement `mergeWindowsEnvironmentBlock`: merge parent `KEY=VALUE` entries with an extra map, overriding keys case-insensitively, appending new keys, and producing a NUL-delimited, double-NUL-terminated block string without mutating the input
  - New common file compiles for all configured targets (no cinterop dependency)
  - Unit test covers: case-insensitive override (`Path` vs `PATH`), new-key append, double-NUL termination, parent ordering preserved
  - Observable: `WindowsEnvironmentBlockTest` passes under `kolt test` on linuxX64
  - _Requirements: 1.3_
  - _Boundary: Windows pure helpers_

- [ ] 2. POSIX seam extraction (preserve linux/macOS behavior)
- [x] 2.1 (P) Convert the process-execution functions to an expect/actual seam
  - Convert `executeCommand`, `executeCommandQuiet`, `executeAndCapture`, `spawnDetached` to `expect` declarations in common code (default arguments fixed on the expect); keep `ProcessError` and `formatProcessError` as common code
  - Relocate the existing POSIX bodies (including the `EmptyArgs` pre-check) into identical linuxMain and darwinMain `actual`s
  - Observable: existing `ProcessTest`, `ProcessErrorFormatTest`, `SpawnDetachedTest` pass unchanged on linuxX64; linuxX64 `kolt build` green; the 13 caller files compile without edits (signature unchanged); macOS leaf compiles
  - _Requirements: 1.2, 1.4, 2.4_
  - _Boundary: Process seam_
- [x] 2.2 (P) Introduce the watched-process group-control seam
  - Add `expect class WatchedProcess` plus `spawnWatchedProcess` / `terminateWatchedProcess` / `hasWatchedProcessExited`; relocate WatchLoop's `spawnInProcessGroup` / `killProcessGroup` / `reapChild` logic into linuxMain and darwinMain POSIX `actual`s, preserving the SIGTERM → WNOHANG-poll → SIGKILL escalation
  - Document the ordering contract (no reuse of a `WatchedProcess` after `terminate` or after `hasExited` returns true; resources released at that point)
  - Observable: the new seam and its POSIX actuals compile on linuxX64 and macOS leaves with the linuxX64 build green (seam present, consumer wired in 2.3)
  - _Requirements: 3.4_
  - _Boundary: WatchedProcess seam_
- [x] 2.3 Migrate WatchLoop onto the watched-process seam
  - Replace the deleted private functions with seam calls; the `childPid: Int` local becomes a `WatchedProcess?`; the watchRunLoop control flow (childAlive tracking, inner loop) is unchanged
  - Remove the `platform.posix` process imports (fork/setpgid/kill/waitpid) from WatchLoop.kt; keep the `signal`/`SIGINT` SIGINT handler (present in the mingw posix klib)
  - Observable: `WatchLoopTest` passes on linuxX64; WatchLoop.kt no longer imports fork/setpgid/kill/waitpid
  - _Depends: 2.2_
  - _Requirements: 3.1, 3.4_
  - _Boundary: WatchLoop migration_

- [ ] 3. mingwX64 actuals
- [x] 3.1 (P) Implement the mingwX64 process-execution actuals
  - `executeCommand` / `executeCommandQuiet` via `CreateProcessW` (mutable UTF-16 command-line buffer from the quoting helper, `CREATE_UNICODE_ENVIRONMENT`, NUL stdout/stderr handles via `CreateFileW` for the quiet variant) → `WaitForSingleObject(INFINITE)` → `GetExitCodeProcess`
  - `executeAndCapture` via `_popen` / `_pclose`; `spawnDetached` via `CreateProcessW` with `DETACHED_PROCESS or CREATE_NEW_PROCESS_GROUP`, logPath wired to an append `CreateFileW` handle on stdout/stderr, parent closes handles and returns `Ok(Unit)` without waiting
  - Build the child environment block with the merge helper so `extraEnv` is applied to the child only (parent env unchanged); map failures to `ForkFailed` / `WaitFailed` / `PopenFailed`; include the `EmptyArgs` pre-check
  - Observable: the spike harness rerun (`--target=mingwX64`) reports no frontend errors in Process.kt
  - _Depends: 1.1, 1.2, 2.1_
  - _Requirements: 1.1, 1.3, 2.1, 2.2, 2.3_
  - _Boundary: Process seam (mingwMain)_
- [x] 3.2 (P) Implement the mingwX64 watched-process actual
  - `spawnWatchedProcess`: `CreateJobObjectW` → `SetInformationJobObject(JobObjectExtendedLimitInformation, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE)` → `CreateProcessW(CREATE_SUSPENDED)` → `AssignProcessToJobObject` → `ResumeThread` (suspended start closes the assign-before-escape race)
  - `terminateWatchedProcess`: `TerminateJobObject` + `CloseHandle` (forceful-only; no SIGTERM analogue); `hasWatchedProcessExited`: `WaitForSingleObject(hProcess, 0) == WAIT_OBJECT_0`, releasing handles when true
  - Observable: the spike harness rerun reports no frontend errors in WatchLoop.kt
  - _Depends: 2.2_
  - _Requirements: 3.1, 3.2, 3.3_
  - _Boundary: WatchedProcess seam (mingwMain)_

- [ ] 4. Validation
- [x] 4.1 mingwX64 frontend rerun and common-code grep
  - Run the `spike/mingw-frontend/` harness (fetch-headers.sh + apply def-mingw.patch, then `kolt build --target=mingwX64`) and confirm the set of files reporting frontend errors is exactly `UnixSocket.kt` and `SockaddrUn.kt`
  - Grep nativeMain process/watch code for residual fork/waitpid/setpgid/popen imports and for runtime OS branching in common code
  - Observable: harness output lists exactly those 2 files; grep finds no POSIX process imports or OS branching in the migrated common code
  - _Depends: 2.3, 3.1, 3.2_
  - _Requirements: 4.1, 4.4_
- [x] 4.2 (P) linuxX64 full suite and daemon canary non-regression
  - Run `kolt build` + `kolt test` on linuxX64; run the self-host-smoke daemon canary (positive: native daemon spawn path reached; negative: no "falling back to subprocess")
  - Observable: full test suite green; both canary greps pass ("native daemon engaged")
  - _Depends: 2.1, 2.3_
  - _Requirements: 4.2, 4.3_

## Implementation Notes

- The native daemon canary is only meaningful on a COLD native compile. A warm build short-circuits with `kolt is up to date` and emits no `starting native compiler daemon` line, which would make the positive grep fail. To reproduce locally, wipe `~/.kolt/daemon` AND clean `build/debug/linuxX64` to force a real compile; CI hits cold naturally because it builds HEAD from a bootstrap binary.
- A single-process `kolt test` of the full 2541-test suite deadlocks in WSL2 (documented libcurl + LoopbackHttpServer fork-hang). Run it split (non-network packages, then network packages) or per-package; CI runs tests per-subproject so this is not a coverage gap.
- mingwX64 frontend verification: `spike/mingw-frontend/` harness needs `git apply def-mingw.patch` (throwaway, never committed) — always `git apply -R` it afterward. fetch-headers.sh is idempotent and offline-safe when /tmp tarballs are cached.
- PR #534 review remediation: addressed reviewer findings in the mingwX64 actuals — set hStdInput under STARTF_USESTDHANDLES to match POSIX (executeCommandQuiet inherits parent stdin; spawnDetached redirects stdin←NUL, stdout/stderr←log-or-NUL), check AssignProcessToJobObject and terminate→null on failure, map `_pclose` -1 to WaitFailed, and replace `!!` with null-checks. Deferred (follow-up candidate): mergeWindowsEnvironmentBlock does not alphabetically sort the block — CreateProcessW documents sorted blocks but tolerates unsorted in practice; sorting would churn the tested parent-order-preserved contract and is a #531 runtime concern.
