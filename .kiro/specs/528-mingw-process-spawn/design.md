# Technical Design Document

## Overview

**Purpose**: kolt のプロセス管理層（同期サブプロセス実行・daemon detach 起動・watch のプロセスグループ制御）を expect/actual seam の背後に移し、`kolt build --target=mingwX64` のフロントエンドエラーから process-spawn クラスタ（Process.kt 15 件 + WatchLoop.kt 14 件）を解消する。

**Users**: kolt メンテナが Windows 移植（#518 ロードマップ）の第 2 スライスとして実装する。エンドユーザーへの可視変化はない（linuxX64 / macOS の挙動は非回帰）。

**Impact**: `kolt.infra.Process` の 4 公開関数の本体が nativeMain から leaf source set へ移動する（シグネチャ不変）。WatchLoop.kt の private POSIX 関数 3 つが `kolt.infra` の新 seam `WatchedProcess` に置き換わる。

### Goals

- Process.kt / WatchLoop.kt を mingwX64 フロントエンドクリーンにする（spike 再実行で残エラーは UnixSocket.kt / SockaddrUn.kt のみ）
- spawn / wait / capture / detach / group-spawn / group-kill / nonblocking-reap を #527 と同型の expect/actual seam に乗せる
- linuxX64 の全テスト緑 + daemon canary（positive / negative 両方）の非回帰

### Non-Goals

- mingwX64 actual の Windows 実機での実行時検証（#531 の Windows CI が所有）
- UnixSocket.kt / SockaddrUn.kt の socket IPC 移植（#530）
- cinterop .def の mingw branch・依存ライブラリ調達（#529）、ドキュメント（#532）
- POSIX 共有ソースディレクトリ（posixMain）の導入 — 本スライスでは見送り（後述 Revisit）

## Boundary Commitments

### This Spec Owns

- `kolt.infra` のプロセス管理契約: `executeCommand` / `executeCommandQuiet` / `executeAndCapture` / `spawnDetached` の expect 宣言と、`WatchedProcess` 新 seam の定義
- 3 leaf（linuxMain / darwinMain / mingwMain）の actual 実装
- WatchLoop.kt の private POSIX 関数の `WatchedProcess` seam への移行
- Windows コマンドライン quoting / environment block 構築の純粋ヘルパとその単体テスト

### Out of Boundary

- mingwX64 actual の実行時正しさ（コンパイル成立まで。#531 所有）
- daemon 起動確認の契約変更 — 「`spawnDetached` の Ok はソケットポーリングで起動確認する」呼び出し側契約は不変
- ProcessError ADT の形状変更・呼び出し元 13 ファイルのシグネチャ変更
- socket クラスタのエラー解消（#530）

### Allowed Dependencies

- leaf actuals → `platform.posix`（linux / darwin）、`platform.windows` + `platform.posix`（mingw、cinterop 追加なし）
- 共通コード → kotlin-result（`Result<V, E>`、ADR 0001）
- #527 が配線済みの `[build.targets.*] sources` leaf 機構（ADR 0035）
- 依存方向: cli → infra を維持。WatchLoop（cli）は infra の seam を呼ぶ。逆方向は禁止

### Revalidation Triggers

- 4 公開関数のシグネチャ / `ProcessError` ADT の形状変更 → 呼び出し元 13 ファイルと #530 以降のスライスが再確認
- `WatchedProcess` の呼び出し順序契約（terminate または exited=true 後は再利用不可）の変更 → WatchLoop と将来の利用箇所
- `spawnDetached` の「Ok ≠ 起動成功」契約の変更 → daemon 起動側（DaemonCompilerBackend / NativeDaemonBackend）と CI canary
- mingwMain のファイル配置・命名変更 → #529 / #530 / #531 の前提

## Architecture

### Existing Architecture Analysis

- #527 が確立した seam パターンを踏襲する: nativeMain に thin `expect`、leaf に actual、leaf ファイル名は expect ファイルと同名（例: PlatformFs.kt が 3 leaf に存在）
- POSIX 実装は linuxMain / darwinMain に重複配置する（PlatformFs.kt 40 行 ×2 の前例）。本スライスの重複は約 260 行 ×2 と大きいが、レイアウト統一を優先し posixMain 共有ディレクトリは導入しない。#530 で同規模の重複が再発した時点で統合を別 issue として切る（research.md の Decision 2 参照）
- mingwMain は `platform.windows` を直接 import できる（ProcessLiveness.kt の前例）。必要シンボルは全て klib dump-metadata で可用性確認済み（research.md 参照）
- `ProcessError` ADT と `formatProcessError` はプラットフォーム非依存の共通コードとして nativeMain に残す

### Architecture Pattern & Boundary Map

```mermaid
graph TB
    subgraph nativeMain
        Callers[caller 13 files in build cli tool publish]
        ProcessApi[Process.kt expects and ProcessError]
        WatchLoop[WatchLoop.kt]
        WatchedApi[WatchedProcess.kt expects]
        Helpers[WindowsCommandLine and WindowsEnvironmentBlock pure helpers]
    end
    subgraph linuxMain
        ProcLinux[Process.kt posix actuals]
        WatchLinux[WatchedProcess.kt posix actuals]
    end
    subgraph darwinMain
        ProcDarwin[Process.kt posix actuals copy]
        WatchDarwin[WatchedProcess.kt posix actuals copy]
    end
    subgraph mingwMain
        ProcMingw[Process.kt win32 actuals]
        WatchMingw[WatchedProcess.kt win32 actuals]
    end
    Callers --> ProcessApi
    WatchLoop --> WatchedApi
    ProcessApi -.-> ProcLinux
    ProcessApi -.-> ProcDarwin
    ProcessApi -.-> ProcMingw
    WatchedApi -.-> WatchLinux
    WatchedApi -.-> WatchDarwin
    WatchedApi -.-> WatchMingw
    ProcMingw --> Helpers
```

**Architecture Integration**:
- Selected pattern: 関数単位 expect/actual（操作単位 seam）。fork のような低レベル primitive 単位の seam は Windows に写像できないため、「spawn して wait する」「detach して起動する」を 1 操作として切る
- 統一 spawn-spec 型による集約は採らない: popen キャプチャと fork+wait は実装形が異なり、1 つの spec 型は投機的汎用化になる（synthesis の simplification 判断）
- Steering compliance: cli → infra 依存方向、Result ADT エラーハンドリング（ADR 0001）、ADR 0035 single-target expect/actual、leaf 命名規則を全て維持

### Technology Stack

| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| Native API (linux/darwin) | `platform.posix` | fork / execvp / waitpid / setenv / popen / setpgid / kill | 既存コードの移設のみ |
| Native API (mingw) | `platform.windows` + `platform.posix` | CreateProcessW / Job object / `_popen` | cinterop 追加なし。シンボル可用性は klib dump で確定済み |
| Error handling | kotlin-result 2.3.x | `Result<V, E>`、ProcessError ADT 維持 | ADR 0001 |

新規依存なし。

## File Structure Plan

### New Files

```
src/nativeMain/kotlin/kolt/infra/
├── WatchedProcess.kt            # expect class WatchedProcess + spawn/terminate/exited の expect 3 関数
├── WindowsCommandLine.kt        # argv → Windows コマンドライン文字列の quoting（純粋関数、全 target でコンパイル）
└── WindowsEnvironmentBlock.kt   # 親環境 + extraEnv → environment block 文字列のマージ（純粋関数）

src/linuxMain/kotlin/kolt/infra/
├── Process.kt                   # 4 関数の POSIX actual（現 nativeMain 本体の移設）
└── WatchedProcess.kt            # pid ラッパー actual（現 WatchLoop private 3 関数の移設）

src/darwinMain/kotlin/kolt/infra/
├── Process.kt                   # linuxMain と同一内容のコピー
└── WatchedProcess.kt            # linuxMain と同一内容のコピー

src/mingwMain/kotlin/kolt/infra/
├── Process.kt                   # Win32 actual（CreateProcessW / _popen）
└── WatchedProcess.kt            # Win32 actual（Job object）

src/nativeTest/kotlin/kolt/infra/
├── WindowsCommandLineTest.kt        # quoting 規則の単体テスト（linuxX64 で実行）
└── WindowsEnvironmentBlockTest.kt   # env block マージの単体テスト（linuxX64 で実行）
```

### Modified Files

- `src/nativeMain/kotlin/kolt/infra/Process.kt` — 4 関数の本体を expect 宣言に置換。`ProcessError` / `formatProcessError` は共通コードとして残す
- `src/nativeMain/kotlin/kolt/cli/WatchLoop.kt` — private な `spawnInProcessGroup` / `killProcessGroup` / `reapChild` を削除し、`kolt.infra` の `WatchedProcess` seam 呼び出しに置換（`platform.posix` import を除去。`installSigintHandler` の signal/SIGINT は mingw posix klib に存在するため共通コードのまま）

> Windows 専用の純粋ヘルパを nativeMain に置く理由: mingwX64 のテストは #531 まで実行環境がないため、quoting / env block のロジックを cinterop 非依存の純粋関数として共通側に置き、linuxX64 の `kolt test` で単体検証する。linux / darwin バイナリにはデッドコードとして同居する（許容コスト）。

## Requirements Traceability

| Requirement | Summary | Components | Verification |
|-------------|---------|------------|--------------|
| 1.1 | 同期実行 3 関数の mingw コンパイル成立 | Process seam + mingw actual | spike 再実行 |
| 1.2 | 公開シグネチャ不変 | Process seam（expect がシグネチャを固定） | 呼び出し元 13 ファイル無変更でコンパイル |
| 1.3 | extraEnv の子プロセス限定適用 | mingw actual の environment block 構築 + WindowsEnvironmentBlock | WindowsEnvironmentBlockTest（マージの純粋部分） |
| 1.4 | linux/macOS 同期実行非回帰 | linux/darwin actual（本体移設） | ProcessTest / ProcessErrorFormatTest、smoke-macos |
| 2.1 | detach 経路の mingw コンパイル成立 | spawnDetached mingw actual | spike 再実行 |
| 2.2 | CLI 終了後も daemon 継続 | DETACHED_PROCESS 設計（実行時検証は #531） | コンパイル + 設計レビュー |
| 2.3 | logPath への stdout/stderr リダイレクト | mingw actual の STARTF_USESTDHANDLES 設計 | 同上 |
| 2.4 | linux/macOS detach 非回帰（Ok≠起動成功契約含む） | linux/darwin actual（本体移設） | SpawnDetachedTest、CI daemon canary |
| 3.1 | WatchLoop.kt の mingw コンパイル成立 | WatchedProcess seam | spike 再実行 |
| 3.2 | 監視対象アプリ + 子孫の終了 | mingw actual の Job object KILL_ON_JOB_CLOSE | コンパイル + 設計レビュー（実行時は #531） |
| 3.3 | 非ブロッキング終了検知 | hasWatchedProcessExited（WNOHANG / WaitForSingleObject 0ms） | 同上 |
| 3.4 | linux/macOS watch 非回帰（SIGTERM→SIGKILL エスカレーション含む） | linux/darwin actual（本体移設） | WatchLoopTest + 全テストスイート |
| 4.1 | spike 再実行で残エラー 2 ファイルのみ | 全 seam + mingw actuals | `spike/mingw-frontend/` ハーネス再実行 |
| 4.2 | linuxX64 全テスト緑 | 全コンポーネント | `kolt build` + `kolt test` |
| 4.3 | daemon canary positive + negative | spawnDetached linux actual | self-host-smoke.yml の既存 canary |
| 4.4 | expect/actual のみ・実行時 OS 分岐なし | 全 seam | コードレビュー + nativeMain への platform API 残存 grep |

## Components and Interfaces

| Component | Layer | Intent | Req Coverage | Key Dependencies | Contracts |
|-----------|-------|--------|--------------|------------------|-----------|
| Process seam | kolt.infra (nativeMain + 3 leaf) | 同期実行 / capture / detach の expect/actual | 1.1–1.4, 2.1–2.4 | platform.posix / platform.windows (P0) | Service |
| WatchedProcess seam | kolt.infra (nativeMain + 3 leaf) | watch 対象アプリのグループ起動・停止・終了検知 | 3.1–3.4 | platform.posix / platform.windows (P0) | Service, State |
| Windows pure helpers | kolt.infra (nativeMain) | quoting / env block の純粋ロジック | 1.3, 2.3 | なし（cinterop 非依存） | Service |
| WatchLoop migration | kolt.cli (nativeMain) | private POSIX 関数を seam 呼び出しに置換 | 3.1, 3.4 | WatchedProcess seam (P0) | — |

### kolt.infra

#### Process seam

| Field | Detail |
|-------|--------|
| Intent | 同期 spawn+wait・出力抑制・出力キャプチャ・detach 起動の 4 公開関数を expect 化し、leaf actual に本体を置く |
| Requirements | 1.1, 1.2, 1.3, 1.4, 2.1, 2.2, 2.3, 2.4 |

**Responsibilities & Constraints**
- 公開シグネチャと `ProcessError` ADT は現行と bit-for-bit 同一（expect 宣言が default 引数ごと固定する。actual は default を再宣言しない）
- `spawnDetached` の契約「Ok(Unit) = 起動要求の完了であり exec 成功ではない。起動確認は呼び出し側のソケットポーリング」を全 leaf で維持

**Dependencies**
- Inbound: kolt.build / kolt.cli / kolt.tool / kolt.publish / kolt.usertool の 13 ファイル — 外部ツール起動（P0）
- External: platform.posix（linux/darwin actual）、platform.windows + platform.posix の `_popen`（mingw actual）（P0）

**Contracts**: Service [x]

##### Service Interface（nativeMain、シグネチャ現行不変）

```kotlin
// kolt/infra/Process.kt — ProcessError / formatProcessError は共通コードのまま
expect fun executeCommand(
  args: List<String>,
  extraEnv: Map<String, String> = emptyMap(),
): Result<Int, ProcessError>

expect fun executeCommandQuiet(args: List<String>): Result<Int, ProcessError>

expect fun executeAndCapture(command: String): Result<String, ProcessError>

expect fun spawnDetached(
  args: List<String>,
  logPath: String? = null,
  extraEnv: Map<String, String> = emptyMap(),
): Result<Unit, ProcessError>
```

- Preconditions: `args` 非空（空は `EmptyArgs`、共通の検査だが actual 側に置く — expect は宣言のみのため）
- Postconditions: 終了コード 0 → `Ok`、非 0 → `NonZeroExit`、シグナル死（POSIX のみ）→ `SignalKilled`
- Invariants: `extraEnv` は子プロセスのみに見え、kolt 自身と後続 spawn の環境を汚さない（1.3）

##### mingwX64 actual の設計（コンパイル形状の決定。実行時検証は #531）

| 関数 | Win32 実装形 |
|------|--------------|
| `executeCommand` | `CreateProcessW`（lpApplicationName=null、commandLine は可変 UTF-16 バッファ、`CREATE_UNICODE_ENVIRONMENT`、stdio は親継承）→ `WaitForSingleObject(INFINITE)` → `GetExitCodeProcess` |
| `executeCommandQuiet` | 同上 + `CreateFileW("NUL")` の継承可能ハンドルを `STARTF_USESTDHANDLES` で stdout/stderr に接続、`bInheritHandles=TRUE` |
| `executeAndCapture` | `_popen` / `fgets` / `_pclose`（CRT 直接対応。`_pclose` の戻り値は終了コードそのもので POSIX status word デコード不要） |
| `spawnDetached` | `CreateProcessW`（`DETACHED_PROCESS or CREATE_NEW_PROCESS_GROUP or CREATE_UNICODE_ENVIRONMENT`）。logPath は `CreateFileW(FILE_APPEND_DATA, OPEN_ALWAYS, 継承可能)` を hStdOutput/hStdError に接続。double-fork 相当は不要 — 親は wait せず hProcess/hThread を即 CloseHandle して `Ok(Unit)` |

- ProcessError 写像: `CreateProcessW` 失敗 → `ForkFailed`、`WaitForSingleObject` / `GetExitCodeProcess` 失敗 → `WaitFailed`、`_popen` null → `PopenFailed`。`SignalKilled` は mingw では到達しない（ADT 互換のため variant は維持）
- environment block: `GetEnvironmentStringsW` で親環境を列挙し、`mergeWindowsEnvironmentBlock`（純粋ヘルパ）で extraEnv を大文字小文字非依存に上書きマージ → `CreateProcessW` の lpEnvironment に渡す。親プロセス環境は変異しない（1.3。POSIX 側の「fork 後の子で setenv」と等価）

**Implementation Notes**
- Integration: linux/darwin actual は現 nativeMain 本体の機械的移設（diff レビューは移動として読める粒度を保つ）。darwin コピーは linux と同一内容 — 現に nativeMain で両 target にコンパイルできている実績がある
- Validation: spike 再実行（4.1）、ProcessTest / SpawnDetachedTest（1.4, 2.4）、CI daemon canary（4.3）
- Risks: `CreateProcessW` の lpCommandLine は Win32 が変異し得るため `String` 自動変換ではなく可変バッファ確保が必要（klib 調査で確認済み、research.md 参照）

#### WatchedProcess seam

| Field | Detail |
|-------|--------|
| Intent | watch 対象アプリの「グループとして起動・グループごと終了・非ブロッキング終了検知」を opaque ハンドル型で抽象化 |
| Requirements | 3.1, 3.2, 3.3, 3.4 |

**Responsibilities & Constraints**
- pid（POSIX）と HANDLE 組（Windows）の表現差を `expect class WatchedProcess` で隠蔽する。Int pid の seam では Windows の Job handle を運べないため、ハンドル型が必須
- 呼び出し順序契約: `terminateWatchedProcess` 呼び出し後、または `hasWatchedProcessExited` が true を返した後は、その `WatchedProcess` に対する以降の呼び出しは不可（actual がその時点でリソースを解放する）

**Dependencies**
- Inbound: WatchLoop.kt（watchRunLoop）— アプリの respawn 制御（P0）
- External: platform.posix（linux/darwin）、platform.windows（mingw）（P0）

**Contracts**: Service [x] / State [x]

##### Service Interface

```kotlin
// kolt/infra/WatchedProcess.kt (nativeMain)
internal expect class WatchedProcess

// 失敗時 null（現 spawnInProcessGroup の pid < 0 と等価）
internal expect fun spawnWatchedProcess(args: List<String>): WatchedProcess?

// グループ（子孫含む）を終了させる。POSIX は SIGTERM → WNOHANG ポーリング → SIGKILL の
// 既存エスカレーションを維持（3.4）。戻り時にリソース解放済み
internal expect fun terminateWatchedProcess(process: WatchedProcess)

// 非ブロッキング終了検知。true を返した時点でリソース解放済み
internal expect fun hasWatchedProcessExited(process: WatchedProcess): Boolean
```

##### State Management

- State model: `spawned → (terminated | exited)` の単方向。終端状態以降の再利用は契約違反
- POSIX actual: `WatchedProcess(pid)`。spawn = fork + setpgid（親子両側、現行どおり）、terminate = `kill(-pid, SIGTERM)` → 5×100ms WNOHANG ポーリング → `kill(-pid, SIGKILL)` → waitpid、exited = `waitpid(WNOHANG)`
- mingw actual: `WatchedProcess(hProcess, hJob)`。spawn = `CreateJobObjectW` → `SetInformationJobObject(JobObjectExtendedLimitInformation, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE)` → `CreateProcessW(CREATE_SUSPENDED)` → `AssignProcessToJobObject` → `ResumeThread`（suspended 起動で「Job 割当前に孫が逃げる」レースを防ぐ）。terminate = `TerminateJobObject` + CloseHandle、exited = `WaitForSingleObject(hProcess, 0) == WAIT_OBJECT_0`（true で CloseHandle）
- Windows に SIGTERM 相当の graceful 停止はないため mingw の terminate は forceful-only。3.2 は子孫終了のみを要求しており、エスカレーション維持（3.4）は POSIX 側の非回帰条件

**Implementation Notes**
- Integration: WatchLoop.kt の `childPid: Int` ローカルが `WatchedProcess?` に変わる。watchRunLoop の制御フロー（childAlive 管理、inner loop）は不変
- Validation: WatchLoopTest（注入 commandRunner で watch 制御フローを検証、3.4）+ 全テストスイート（4.2）
- Risks: KILL_ON_JOB_CLOSE により handle leak がそのまま子プロセス kill になる Windows 側の挙動は #531 の実行時検証項目として申し送る

#### Windows pure helpers

| Field | Detail |
|-------|--------|
| Intent | mingw actual から呼ぶ quoting / env block 構築を cinterop 非依存の純粋関数として共通側に置き、linuxX64 でテスト可能にする |
| Requirements | 1.3, 2.3（および 1.1 / 2.1 の実装部品） |

**Contracts**: Service [x]

```kotlin
// kolt/infra/WindowsCommandLine.kt (nativeMain)
// CommandLineToArgvW / CRT パーサの逆規則: 空白か引用符を含む引数を引用符で囲み、
// 引用符直前のバックスラッシュ列を倍化、内部の引用符を \" にエスケープする
internal fun joinToWindowsCommandLine(args: List<String>): String

// kolt/infra/WindowsEnvironmentBlock.kt (nativeMain)
// parent: "KEY=VALUE" 形式のエントリ列。extra のキーは大文字小文字非依存で上書き、
// 新規キーは末尾に追加。戻り値は NUL 区切り + 二重 NUL 終端のブロック文字列
internal fun mergeWindowsEnvironmentBlock(
  parent: List<String>,
  extra: Map<String, String>,
): String
```

- Invariants: 入力を変異しない。出力は `CreateProcessW` が受理するブロック形式（UTF-16 変換は mingw actual 側の責務）

**Implementation Notes**
- Validation: WindowsCommandLineTest（空白入り引数 / 埋め込み引用符 / 引用符直前のバックスラッシュ連鎖 / 空文字列引数）、WindowsEnvironmentBlockTest（大文字小文字非依存上書き / 二重 NUL 終端 / parent 順序保存）
- Risks: quoting 規則の誤りは Windows 実行時まで顕在化しない — だからこそ純粋関数化して規則自体を linuxX64 でテストする

### kolt.cli

#### WatchLoop migration

Summary-only: private な `spawnInProcessGroup` / `killProcessGroup` / `reapChild` を削除し `WatchedProcess` seam の 3 関数に置換。`platform.posix` import が WatchLoop.kt から消えることが 3.1 の成立条件。`installSigintHandler`（signal / SIGINT）は mingw posix klib に存在することを確認済みのため共通コードに残す。制御フロー・ユーザー可視挙動は不変（3.4）。

## Error Handling

### Error Strategy

`ProcessError` ADT（ADR 0001 準拠）を唯一のエラー封筒として全 leaf で共有する。新 variant は追加しない。

| ProcessError | POSIX 発生源（現行） | mingw 発生源（新規） |
|---|---|---|
| `EmptyArgs` | args 空チェック | 同左（actual 冒頭で同一検査） |
| `ForkFailed` | `fork() < 0` | `CreateProcessW == 0` |
| `WaitFailed` | `waitpid == -1 && errno != EINTR` | `WaitForSingleObject` / `GetExitCodeProcess` 失敗 |
| `NonZeroExit(code)` | exit status デコード | `GetExitCodeProcess` の非 0 値 |
| `SignalKilled` | `WIFSIGNALED` 相当 | 到達しない（variant は ADT 互換のため維持） |
| `PopenFailed` | `popen == null` | `_popen == null` |

`formatProcessError` は変更なし — ユーザー向けエラーメッセージは全プラットフォームで同一文面。

## Testing Strategy

### Unit Tests（linuxX64 で実行、`kolt test`）

1. **WindowsCommandLineTest**: 引用規則の境界 — 空白入り引数、埋め込み `"`、引用符直前の `\` 連鎖（倍化規則）、空文字列引数、引用不要な単純引数の素通し。捕捉する regression: mingw actual のコマンドライン破壊（Windows 実行時まで他に検知手段がない）
2. **WindowsEnvironmentBlockTest**: 大文字小文字非依存の上書き（`Path` vs `PATH`）、新規キー追加、二重 NUL 終端。捕捉する regression: extraEnv が子に渡らない / 親環境が落ちる（1.3 の純粋部分）
3. **既存 ProcessTest / ProcessErrorFormatTest**: seam 化後も無変更で緑 — 公開シグネチャ不変（1.2）と POSIX 移設の等価性（1.4）の機械的証明
4. **既存 SpawnDetachedTest**: detach 完了・grandchild 実行・logPath リダイレクトの非回帰（2.4）

### Integration / Non-Regression

1. **既存 WatchLoopTest**: 注入 commandRunner による watch 制御フローの非回帰（3.4）
2. **`kolt build` + `kolt test`（linuxX64）全緑**（4.2）
3. **CI daemon canary（self-host-smoke.yml）**: positive（daemon spawn 経路到達）+ negative（subprocess fallback 不在）の両 grep（4.3）。spawnDetached 移設の実通し検証
4. **smoke-macos**: darwin コピーのコンパイル + 既存スモーク非回帰（1.4 / 2.4 / 3.4 の macOS 側）

### Frontend Verification（mingwX64）

1. **spike 再実行**: `spike/mingw-frontend/` ハーネス（fetch-headers.sh + def-mingw.patch 適用）で `kolt build --target=mingwX64` → フロントエンドエラー報告ファイルが `UnixSocket.kt` / `SockaddrUn.kt` のみ（4.1）
2. **grep 検査**: nativeMain に fork / waitpid / setpgid / popen 系 import が残存しないこと、実行時 OS 分岐が共通コードにないこと（4.4）
