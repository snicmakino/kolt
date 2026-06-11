# Design Document — 527-mingw-fs-types

## Overview

**Purpose**: kolt 自身を `kolt build --target=mingwX64` で Linux からクロスコンパイルしたとき、process-spawn / socket クラスタ以外のフロントエンドエラー（#518 スパイクで 95 件中約 50 件）を解消する。mingwX64 ポート全体（#518）の最初のスライスであり、#528（process）/#529（cinterop）/#530（socket IPC）が積み上がる土台になる。

**Users**: kolt メンテナ。本スライス単体では出荷プラットフォームのユーザーに見える変化はない（非回帰が要件）。

**Impact**: `src/mingwMain` leaf source set を新設し、common コード（`src/nativeMain`）の POSIX 直呼びのうち mingw に存在しない・意味が異なるものを expect/actual seam に移す。既存の linuxMain / darwinMain パターン（ADR 0035）の機械的拡張。

### Goals
- `kolt build --target=mingwX64` のフロントエンドエラーを Process.kt / WatchLoop.kt / UnixSocket.kt / SockaddrUn.kt の 4 ファイルに限定する（R7.1）
- プラットフォーム差異をすべて expect/actual に閉じ込め、common コードに実行時 OS 分岐を持ち込まない（R7.3）
- linuxX64 / macOS の挙動を変えない（R3.3, R4.3, R5.2, R6.2, R7.2）

### Non-Goals
- Windows 実機での実行時動作の検証（#531 の Windows CI が所有）
- Process.kt / WatchLoop.kt の CreateProcessW 移植（#528）
- UnixSocket.kt / SockaddrUn.kt の winsock 対応(#530)、cinterop .def の mingw_x64 branch の commit（#529）
- `koltReleasePlatform` への Windows マッピング追加（selfupdate の windows asset は未存在 — #531）。`konancOsFromSysname` の Windows ケースは本スライスに**含む**（設計レビューで確定）
- junction を symlink として解決する reparse-point 検査（必要になれば #531 以降）

## Boundary Commitments

### This Spec Owns
- `src/mingwMain/kotlin` leaf source set の新設と `kolt.toml` の `[build.targets.mingwX64]` 配線
- 既存 4 expect（`readSelfExe` / `statMtimeSeconds` / `flock` / `createFileWatcher`+`watchLimitHint`）の mingwX64 actual
- 新設する expect seam の契約: `hostUname` / `mkdirCompat` / `lstatCompat` / `readSymlinkOrNull` / `createSymlinkOrCopy` / `renameReplacing` / `isProcessDead`、および common 定数化する `LOCK_EX` / `LOCK_NB` / `LOCK_UN`
  - `isProcessDead(pid)` は設計初版の列挙漏れを補う追加 seam（実装時に判明）。SelfUpdater の `.staging-<pid>/` debris 掃除が `kill(pid, 0)` + `ESRCH` 判定で生存確認しており、mingw に `kill` が無いため R3.1/R7.1（SelfUpdater.kt の mingw クリーン）を満たすには seam 化が必須。意味論: `true` = この pid のプロセスは存在しない（debris 回収可）/ `false` = 生存・権限不明・errno 不明（保守的に触らない）。linux/darwin actual は現行 `kill(pid,0)`/`ESRCH` ロジックの移植。mingw actual は `OpenProcess` ベース（コンパイル成立優先、runtime 検証は #531）。
- common コードの型幅適合（`.convert()` / `.toLong()` イディオム）
- mingwX64 フロントエンド検証ハーネス `spike/mingw-frontend/`

### Out of Boundary
- 上記 Non-Goals のすべて。特に「Windows でこの actual が正しく動くか」は本 spec の検証対象外 — コンパイル成立と契約準拠（コードレビュー）までを所有する
- `.def` ファイル本体の変更（検証ハーネスは patch を当てるだけで commit しない — #529 が所有）
- `~/.kolt` パスや `/` 区切りなどのパス表現の Windows 対応（スパイクのエラーに現れておらず、実行時の問題として #531 以降で扱う）

### Allowed Dependencies
- mingwMain actuals → `platform.windows` / `platform.posix`（Kotlin/Native 同梱 platform klib のみ。新規 cinterop なし）
- common（nativeMain） → expect 宣言のみ。**common および linuxMain / darwinMain から `platform.windows` を import してはならない**
- 既存の kotlin-result `Result<V, E>`、既存エラー型（`SelfExeError` / `WatchError` / `SymlinkError` / `LockError`）

### Revalidation Triggers
- 新設 expect のシグネチャ変更 → #528 / #530 / #531 の各スライスは seam を再確認
- `LOCK_*` 定数値の変更 → ProjectLock のロックプロトコルと mingw actual のビット解釈の整合を再検証
- #531 の Windows CI 立ち上げ時 → 本スライスの mingwMain actuals（特に FileWatcher / Flock / Symlink フォールバック）を実行時テストで必ずカバーすること
- kolt.toml が pin する Kotlin toolchain の更新 → mingw platform klib のシグネチャ（research.md の dump 結果）を再確認

## Architecture

### Existing Architecture Analysis
- ADR 0035: common(`nativeMain`) + per-target leaf の flat split。konanc は common + 1 leaf を 1 コンパイルで処理し、HMPP 機構は不要。
- 既存 seam の流儀: 意味論レベルの小さな expect 関数（`readSelfExe()` など）を `kolt/infra` / `kolt/concurrency` に置き、linuxMain / darwinMain が数行の actual を持つ。actual の重複（Flock.kt がほぼ同一）は許容済みのパターン。
- 本設計はこの流儀を変えずに seam の数を増やすだけ。新しいアーキテクチャ要素はない。

### Architecture Pattern & Boundary Map

```mermaid
graph TB
    subgraph nativeMain common
        FileSystem[FileSystem.kt]
        SelfUpdater[SelfUpdater.kt]
        Symlink[Symlink.kt]
        ProjectLock[ProjectLock.kt]
        Toolchain[ToolchainManager.kt]
        Info[InfoCommand.kt]
        Expects[expect seams PlatformFs HostUname Flock SelfExe StatMtime FileWatcher]
    end
    subgraph leaf sets
        LinuxMain[linuxMain actuals]
        DarwinMain[darwinMain actuals]
        MingwMain[mingwMain actuals NEW]
    end
    FileSystem --> Expects
    SelfUpdater --> Expects
    Symlink --> Expects
    ProjectLock --> Expects
    Toolchain --> Expects
    Info --> Expects
    Expects --> LinuxMain
    Expects --> DarwinMain
    Expects --> MingwMain
    LinuxMain --> PosixKlib[platform posix]
    DarwinMain --> PosixKlib
    MingwMain --> PosixKlib
    MingwMain --> WinKlib[platform windows]
```

**Key Decisions**:
- seam は POSIX 関数の 1:1 shim ではなく操作の意味論で切る（`renameReplacing` = 「宛先があっても置き換える rename」）。posix の `rename` は Windows で置換にならないため、同名 shim では罠が残る。
- `LOCK_*` 定数は kolt 所有の common 定数に昇格する。値（2/4/8）は Linux / darwin の platform 値と同一なので既存 actual は素通しのまま。定数の意味は「kolt の flock expect のプロトコル」であり、mingw actual がビットを LockFileEx / UnlockFileEx に解釈する。
- 依存方向: common → expect のみ。platform.windows に触れるのは mingwMain だけ。

### Technology Stack

| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| Native platform API | platform.windows / platform.posix（Kotlin/Native 同梱 platform klib、kolt.toml pin の toolchain） | mingwMain actuals の実装基盤 | 全使用シンボルは klib dump で実証済み（research.md）。新規依存・新規 cinterop なし |
| Error handling | kotlin-result 2.x | 既存エラー型の維持 | `is Ok/is Err` 不可、`getOrElse`/`isErr` を使う（既存規約） |
| Verification | spike/mingw-frontend/ ハーネス | R7.1 のフロントエンド検証 | curl/libarchive ヘッダ取得スクリプト + .def patch。.def 本体変更は #529 |

## File Structure Plan

### Directory Structure（新規）
```
src/mingwMain/kotlin/kolt/
├── concurrency/
│   └── Flock.kt              # actual flock: _get_osfhandle + LockFileEx/UnlockFileEx、非ブロック失敗で errno=EWOULDBLOCK
└── infra/
    ├── SelfExe.kt            # actual readSelfExe: GetModuleFileNameW（バッファ不足時は拡大リトライ）
    ├── StatMtime.kt          # actual statMtimeSeconds: statBuf.st_mtime（mingw は Long 秒、timespec なし）
    ├── FileWatcherMingw.kt   # actual createFileWatcher/watchLimitHint: ReadDirectoryChangesW + overlapped + timeout 待ち
    ├── PlatformFs.kt         # actual mkdirCompat/lstatCompat/readSymlinkOrNull/createSymlinkOrCopy/renameReplacing
    └── HostUname.kt          # actual hostUname: HostUname("Windows", "x86_64") 固定
spike/mingw-frontend/
├── README.md                 # 再実行手順（R7.1 の検証コマンド）
├── fetch-headers.sh          # curl / libarchive ヘッダの取得・展開
└── def-mingw.patch           # .def への compilerOpts.mingw_x64 追記（commit しない変更を patch で保持）
```

### 新規（nativeMain / linuxMain / darwinMain）
- `src/nativeMain/kotlin/kolt/infra/PlatformFs.kt` — 5 つの expect 宣言（下記契約）
- `src/nativeMain/kotlin/kolt/infra/HostUname.kt` — `HostUname` data class + expect 宣言
- `src/linuxMain/kotlin/kolt/infra/PlatformFs.kt` / `HostUname.kt` — posix 直呼びの actual（現行 common コードの移植）
- `src/darwinMain/kotlin/kolt/infra/PlatformFs.kt` / `HostUname.kt` — linuxMain とほぼ同一（既存 Flock.kt と同程度の重複を許容）

### Modified Files
- `kolt.toml` — `[build.targets.mingwX64] sources = ["src/mingwMain/kotlin"]` を追加（darwin パターン、test_sources なし）
- `src/nativeMain/kotlin/kolt/concurrency/Flock.kt` — `LOCK_EX/LOCK_NB/LOCK_UN` の common 定数を追加
- `src/nativeMain/kotlin/kolt/concurrency/ProjectLock.kt` — `platform.posix.LOCK_*` import を削除（同パッケージ定数を参照）
- `src/nativeMain/kotlin/kolt/infra/Symlink.kt` — `symlink`/`rename` 直呼びを `createSymlinkOrCopy`/`renameReplacing` に置換
- `src/nativeMain/kotlin/kolt/infra/SelfUpdater.kt` — `hostUname()` 私製実装を expect 利用に置換、`symlinkTarget()` を `readSymlinkOrNull` に置換
- `src/nativeMain/kotlin/kolt/infra/FileSystem.kt` — `mkdir`→`mkdirCompat`、`lstat`→`lstatCompat`、`getcwd`/`write` の型幅を `.convert()` 化
- `src/nativeMain/kotlin/kolt/toolchain/ToolchainManager.kt` — `konancHostArch`/`konancHostOs` を expect `hostUname` 利用に置換（uname 失敗時 warning の挙動は維持）、`konancOsFromSysname` に `"Windows" → "windows"` ケースを追加
- `src/nativeMain/kotlin/kolt/cli/InfoCommand.kt` — `hostString()` を expect 利用に、`getcwd` 型幅修正
- `src/nativeMain/kotlin/kolt/cli/InitCommand.kt` — `getcwd` 型幅修正
- `src/nativeMain/kotlin/kolt/publish/Uploader.kt` — `st_size` の `.toLong()` 化（mingw は Int、linux は Long）
- `src/nativeTest/kotlin/kolt/infra/PlatformFsTest.kt`（新規） / `HostUnameTest.kt`（新規） — Testing Strategy 参照

> ArchiveExtraction.kt の `getcwd` は既に `.convert()` 済みでエラーなし。fopen/fclose は klib 実証で非問題と確定し、対応しない（research.md）。

## Requirements Traceability

| Requirement | Summary | Components | 検証手段 |
|-------------|---------|------------|----------|
| 1.1, 1.2 | mingwMain leaf の配線 | kolt.toml `[build.targets.mingwX64]` | R7.1 再実行で leaf がコンパイル対象に入ること / linuxX64 ビルドに mingwMain が混入しないこと（既存ビルド green） |
| 2.1, 2.2 | 4 expect の mingw actual | mingwMain SelfExe / StatMtime / Flock / FileWatcherMingw | R7.1 再実行（actual 欠落はフロントエンドエラーになる）+ シグネチャ diff レビュー |
| 3.1, 3.2, 3.3 | symlink クラスタの seam 化 | PlatformFs（readSymlinkOrNull / createSymlinkOrCopy / renameReplacing）+ Symlink.kt / SelfUpdater.kt / FileSystem.kt 改修 | R7.1 + linux 単体テスト（PlatformFsTest）+ 既存スイート |
| 4.1, 4.2, 4.3 | host 検出の seam 化 | HostUname + ToolchainManager.kt / InfoCommand.kt / SelfUpdater.kt 改修 | R7.1 + HostUnameTest + 既存スイート |
| 5.1, 5.2 | LOCK_* 定数の common 化 | Flock.kt 定数 + ProjectLock.kt 改修 + mingwMain Flock | R7.1 + 既存 ProjectLock テスト |
| 6.1, 6.2 | 型幅適合 | FileSystem / InitCommand / InfoCommand / Uploader の callsite 修正 + mkdirCompat / lstatCompat | R7.1 + 既存スイート |
| 7.1 | フロントエンド検証 | spike/mingw-frontend/ ハーネス | エラーファイル集合 ⊆ {Process, WatchLoop, UnixSocket, SockaddrUn} |
| 7.2 | 非回帰 | 全変更 | `kolt build` + `kolt test`（linuxX64）green |
| 7.3 | 実行時 OS 分岐禁止 | 全 seam | コードレビュー（common に platform 分岐・platform.windows import がないこと） |

## Components and Interfaces

| Component | Domain/Layer | Intent | Req Coverage | Key Dependencies | Contracts |
|-----------|--------------|--------|--------------|------------------|-----------|
| mingwX64 target wiring | build config | mingwMain leaf を mingwX64 ビルドに接続 | 1.1, 1.2 | kolt.toml schema（既存） | State |
| PlatformFs seam | infra | fs 操作のプラットフォーム差を expect 化 | 3.1–3.3, 6.1 | platform.posix / platform.windows (P0) | Service |
| HostUname seam | infra | host OS / arch 識別の expect 化 | 4.1–4.3 | platform.posix / 固定値 (P0) | Service |
| Flock protocol | concurrency | LOCK_* 定数の所有 + mingw actual | 5.1, 5.2, 2.1 | platform.windows LockFileEx (P0) | Service |
| mingw actuals（SelfExe / StatMtime / FileWatcher） | infra | 既存 expect の mingwX64 実装 | 2.1, 2.2 | platform.windows (P0) | Service |
| Type-width fixes | infra/cli/publish | `.convert()` / `.toLong()` イディオムへの統一 | 6.1, 6.2 | なし | — |
| Verification harness | spike | R7.1 の再現可能な検証 | 7.1 | /tmp 非依存のヘッダ取得スクリプト | Batch |

### infra — PlatformFs seam

| Field | Detail |
|-------|--------|
| Intent | mingw に存在しない／意味が異なる fs 操作を意味論レベルの expect に隔離 |
| Requirements | 3.1, 3.2, 3.3, 6.1 |

**Service Interface**（`src/nativeMain/kotlin/kolt/infra/PlatformFs.kt`）
```kotlin
// Returns 0 on success, -1 with errno on failure (existing POSIX-shim convention).
@OptIn(ExperimentalForeignApi::class)
internal expect fun mkdirCompat(path: String, mode: UInt): Int

// lstat where available; mingw delegates to stat (no symlink concept to not-follow).
@OptIn(ExperimentalForeignApi::class)
internal expect fun lstatCompat(path: String, buf: CValuesRef<stat>): Int

// Resolves a symlink's target. null = not a symlink, unsupported, or unreadable.
internal expect fun readSymlinkOrNull(path: String): String?

// Creates a symlink at linkPath pointing to target; platforms without
// unprivileged symlinks fall back to a content copy (R3.2 junction-or-copy).
internal expect fun createSymlinkOrCopy(target: String, linkPath: String): Int

// rename(2) that replaces an existing destination atomically on every platform.
internal expect fun renameReplacing(from: String, to: String): Int
```
- Preconditions: パスは UTF-8 の Kotlin String（Win32 側は `@WCString` 変換を klib が担う）
- Postconditions: 失敗時は errno が設定済み（mingw actual は Win32 エラーを errno に best-effort マップ。`_errno()` 経由）
- Invariants: linux / darwin actual は現行 common コードの直呼びと bit-identical な挙動（移植であって書き換えではない）

**mingw actual の実装方針**: `createSymlinkOrCopy` は `CreateSymbolicLinkW`（`SYMBOLIC_LINK_FLAG_ALLOW_UNPRIVILEGED_CREATE` 含む）を試行 → 失敗時 `CopyFileW` フォールバック。`renameReplacing` は `MoveFileExW(MOVEFILE_REPLACE_EXISTING)`。`readSymlinkOrNull` は常に null（Windows の self-update 経路は copy 配置になるため「リンクではない」が正）。

**Implementation Notes**
- Integration: FileSystem.isDirectory / directorySize は `lstatCompat`、Symlink.replaceSymlinkAtomically は `createSymlinkOrCopy` + `renameReplacing`、SelfUpdater.symlinkTarget は `readSymlinkOrNull` に乗り換え。共通フロー（tmp → 置換 → 失敗時 unlink）は common に残す。
- Validation: linux actual の単体テストで seam 抽出前後の意味論一致を固定（Testing Strategy）。
- Risks: mingw actual の Win32→errno マップは粗い（メッセージ品質は #531/#532 で改善）。

### infra — HostUname seam

| Field | Detail |
|-------|--------|
| Intent | utsname 不在の mingw でも host 識別を成立させる |
| Requirements | 4.1, 4.2, 4.3 |

**Service Interface**（`src/nativeMain/kotlin/kolt/infra/HostUname.kt`）
```kotlin
internal data class HostUname(val sysname: String, val machine: String)

// null = detection failed (callers keep their existing per-site fallbacks:
// ToolchainManager warns, SelfUpdater/InfoCommand fall back to "unknown").
internal expect fun hostUname(): HostUname?
```
- linux / darwin actual: 現行の `memScoped { alloc<utsname>(); uname(...) }` を移植し、失敗時 null
- mingw actual: `HostUname("Windows", "x86_64")` 固定（mingwX64 は x86_64 専用ターゲット。検出不要・失敗しない）
- 制約: `konancOsFromSysname` に `"Windows" → "windows"` を追加する（konanc の windows-x86_64 dist は実在。これがないと else 分岐で `"linux"` を返す known-wrong 配線が #528 に渡る）。`koltReleasePlatform`（selfupdate の release asset 名マッピング）は windows asset が未存在のため変更しない（#531 所掌）。

### concurrency — Flock protocol

| Field | Detail |
|-------|--------|
| Intent | LOCK_* を kolt 所有のプロトコル定数にし、mingw で LockFileEx に解釈する |
| Requirements | 5.1, 5.2, 2.1, 2.2 |

**Service Interface**（`src/nativeMain/kotlin/kolt/concurrency/Flock.kt` に追記）
```kotlin
// kolt's flock protocol constants. Values match the Linux/BSD flock(2)
// constants so the posix actuals pass them through unchanged.
internal const val LOCK_EX: Int = 2
internal const val LOCK_NB: Int = 4
internal const val LOCK_UN: Int = 8

internal expect fun flock(fd: Int, operation: Int): Int  // existing, unchanged
```
- mingw actual: `_get_osfhandle(fd)` で HANDLE 化し、`LOCK_EX or LOCK_NB` → `LockFileEx(LOCKFILE_EXCLUSIVE_LOCK or LOCKFILE_FAIL_IMMEDIATELY)`、`LOCK_UN` → `UnlockFileEx`。ロック競合（`GetLastError() == ERROR_LOCK_VIOLATION`）時は `_errno()` に `EWOULDBLOCK` を設定して -1 — ProjectLock の `errno == EWOULDBLOCK` 判定（非ブロッキング多重起動検出）を不変に保つ。
- ProjectLock.kt は `platform.posix.LOCK_*` import を外すだけで、ロジック・テストは不変。

### infra — mingw actuals（SelfExe / StatMtime / FileWatcher）

| Field | Detail |
|-------|--------|
| Intent | 既存 expect の mingwX64 実装（シグネチャ・エラー型は不変 = R2.2） |
| Requirements | 2.1, 2.2 |

- `readSelfExe`: `GetModuleFileNameW(null, buf, size)` — 戻り値 == size はバッファ不足なので拡大リトライ。失敗時 `SelfExeError(GetLastError().toInt(), ...)`。
- `statMtimeSeconds`: `statBuf.st_mtime`（mingw は `Long` 秒。linux の `st_mtim.tv_sec` と同じ秒精度）。
- `createFileWatcher`: `MingwFileWatcher` — ディレクトリごとに `CreateFileW(FILE_FLAG_BACKUP_SEMANTICS or FILE_FLAG_OVERLAPPED)` でハンドルを取り、`ReadDirectoryChangesW`（`bWatchSubtree = true` が `addWatchRecursive` を直接カバー）+ overlapped。`pollEvents(timeoutMs)` は `WaitForSingleObject` / `GetOverlappedResult` で締め切り待ち。`FileWatcher` インターフェース（addWatch / addWatchRecursive / pathForWd / pollEvents / close）と `WatchError` 契約は既存のまま。`watchLimitHint` は Windows 向け文言。
- **イベントマッピング**（`InotifyFileWatcher.toWatchEvent` と等価な意味論を正とする）:
  - `dwNotifyFilter` = `FILE_NOTIFY_CHANGE_FILE_NAME or FILE_NOTIFY_CHANGE_DIR_NAME or FILE_NOTIFY_CHANGE_LAST_WRITE`（inotify の watch mask `IN_MODIFY|IN_CREATE|IN_DELETE|IN_MOVED_FROM|IN_MOVED_TO` に対応）
  - `WatchEvent.isCreate` = Action が `FILE_ACTION_ADDED` または `FILE_ACTION_RENAMED_NEW_NAME`（inotify の `IN_CREATE|IN_MOVED_TO` に対応）。`FILE_ACTION_MODIFIED` / `FILE_ACTION_REMOVED` / `FILE_ACTION_RENAMED_OLD_NAME` は false
  - `WatchEvent.isDirectory` = `GetFileAttributesW(監視ディレクトリ + name)` の `FILE_ATTRIBUTE_DIRECTORY` 判定（削除済みパスは false）— RDCW は inotify の `IN_ISDIR` 相当を Action に含まないため
  - `WatchEvent.name` = `FILE_NOTIFY_INFORMATION.FileName`（UTF-16 → String、監視ルートからの相対パス）、`WatchEvent.wd` = 当該ディレクトリハンドルに採番した ID（Kqueue 実装の wd 採番方式を踏襲）
- Risks: 本スライスではコンパイル成立 + レビューのみ。実行時検証は #531 の Windows CI が所有（Revalidation Triggers 記載）。KqueueFileWatcher の構造（wd 採番、パス対応表）を踏襲して差分を最小化する。

### spike — Verification harness

| Field | Detail |
|-------|--------|
| Intent | R7.1 の検証を /tmp の揮発成果物に依存させず再現可能にする |
| Requirements | 7.1 |

**Batch / Job Contract**
- Trigger: 手動（実装中の確認とレビュー時）
- 手順: `fetch-headers.sh`（curl 8.x / libarchive 3.x のソース tarball からヘッダ抽出）→ `git apply spike/mingw-frontend/def-mingw.patch` → `kolt build --target=mingwX64` → エラー出力の file 集合を確認 → `git checkout -- src/nativeInterop`
- Output / 判定: エラーが報告されたファイル集合が {Process.kt, WatchLoop.kt, UnixSocket.kt, SockaddrUn.kt} の部分集合であること
- Idempotency: patch 適用 → 検証 → revert で作業ツリーを汚さない。`.def` の mingw_x64 branch を commit するのは #529

## Error Handling

### Error Strategy
- 例外送出は禁止（既存規約）。新設 seam は「Int 戻り値 + errno」（既存 POSIX shim 流儀）か既存エラー型（`SelfExeError` / `WatchError`）のどちらかに揃え、新しいエラー型は導入しない。
- mingw actual 内の Win32 エラーは errno / 既存エラー型の `errno` フィールドに best-effort でマップする。Windows 向けエラーメッセージの品質改善は #531/#532 の所掌。

## Testing Strategy

各テストが捕まえる固有のリグレッションを 1 行で示す（テスト膨張防止）。実行はすべて linuxX64（`kolt test`）。

### Unit Tests（新規 — `src/nativeTest/kotlin/kolt/infra/`）
- `PlatformFsTest.readSymlinkOrNull`: symlink → target 文字列 / 通常ファイル → null。**捕まえるもの**: seam 抽出時に lstat+S_IFLNK 判定を stat に書き間違えると dangling symlink で挙動が変わる。
- `PlatformFsTest.lstatCompat`: dangling symlink に対し成功する（stat なら失敗する）。**捕まえるもの**: lstat→stat の無断置換。
- `PlatformFsTest.createSymlinkOrCopy`: linux では実 symlink が作られる（copy にならない）。**捕まえるもの**: posix actual がフォールバック側に倒れる実装ミス。
- `PlatformFsTest.renameReplacing`: 宛先が存在しても置換に成功する。**捕まえるもの**: 「置換できる rename」契約の取り違え。
- `HostUnameTest`: linux で `sysname == "Linux"` かつ machine 非空。**捕まえるもの**: utsname 移植時のフィールド取り違え。
- `konancOsFromSysname("Windows") == "windows"`（純関数、既存テストファイルに追記）。**捕まえるもの**: else 分岐が `"linux"` を返す known-wrong 配線の残存。

> `mkdirCompat` / `statMtimeSeconds` / `flock` / `readSelfExe` は既存スイート（FileSystem / ProjectLock / SelfUpdate 系テスト）が経路ごと踏むため専用テストを追加しない。

### Integration / Regression
- 既存フルスイート green（R7.2） — seam 抽出による意味論変化の包括的検出。
- `spike/mingw-frontend/` ハーネス再実行（R7.1） — フロントエンドエラーのファイル集合判定。
- mingwMain actuals は本スライスではコンパイル + レビューのみ（実行時テストは #531 へ — Boundary 記載）。
