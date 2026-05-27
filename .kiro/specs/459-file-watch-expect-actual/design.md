# Design Document — 459-file-watch-expect-actual

## Overview

**Purpose**: kolt 自身のファイル監視レイヤーを「共通 `expect` seam + Linux `actual`（inotify）+ macOS `actual`（kqueue）」に分割し、kolt が macOS ターゲット向けにコンパイルできる土台を作る。ADR 0035 / #458 が提供した per-target source set seam（`SourceSets`, `-Xmulti-platform` gating）の最初の実利用者。

**Users**: kolt 自身のビルド（self-host）。延いては `kolt build/run/test --watch` を macOS で使う将来のユーザー（#82）。

**Impact**: kolt のソースツリーに leaf ソースセット（`src/linuxMain`, `src/darwinMain`）を追加し、`kolt.toml` に per-target `[build.targets.X] sources` を宣言する。watch のためのプラットフォーム結合面（inotify 型・マスク）を common から leaf へ退避し、common には中立な seam だけを残す。watch のセマンティクスとループの形は不変。

### Goals
- watch 機能を common `expect` seam に集約し、common から OS 固有 watch シンボルを排除する（R1）。
- 再帰 watch と除外（`build/.git/.gradle/node_modules/.idea`）を Linux/macOS 両方で維持（R2）。
- Linux の watch 挙動と既存テストを不変に保つ（R3）。
- kqueue による macOS `actual` を記述する（R4、当ホストでは未コンパイル）。
- ソースツリーと `kolt.toml` を common + per-target leaf に再編（R5）。
- 完了ゲート = Linux linuxX64/linuxArm64 ビルド・テスト green（R6）。

### Non-Goals
- watch セマンティクス・debounce/poll ループの形の変更。
- per-target `test_sources` / `dependencies` / `cinterop`（ADR 0035 §5 で deferred）。
- ProjectLock / UnixSocket / SockaddrUn など watch 以外の `platform.linux` 使用箇所の macOS 対応（#82 の別サブタスク）。
- macOS CI の整備・当ホストでの macOS コンパイル検証（#82）。

## Boundary Commitments

### This Spec Owns
- common watch seam の契約: common `interface FileWatcher`、`WatchEvent`、`WatchError`、`EXCLUDED_DIRS`（`Inotify.kt` から common へ移設）、`expect fun createFileWatcher()`、`expect fun watchLimitHint()`。
- Linux `actual FileWatcher`（inotify への委譲アダプタ）と、`Inotify.kt` の linux leaf への移動（EXCLUDED_DIRS 移設に伴う最小編集のみ。`InotifyWatcher` 本体ロジックは無変更）。
- macOS `actual FileWatcher`（kqueue）の記述。
- `WatchLoop.kt` の seam への張り替え（型・マスク判定）。
- `kolt.toml` の per-target leaf 宣言と `src/{linuxMain,darwinMain}` の新設。

### Out of Boundary
- `SourceSets` / `Builder` の MP フラグ配線（#458 で完了、本 spec は変更しない）。
- watch 以外の platform.linux コードの macOS 化。
- macOS のコンパイル/動作検証。

### Allowed Dependencies
- `kolt.config`（`KoltConfig`）、`kolt.build.SourceSets`（既存、無変更で利用）、`kolt.infra.FileSystem`（`isDirectory`/`fileExists`/`opendir` 等）、kotlin-result、platform.posix（全 native 共通）/ platform.linux（leaf）/ platform.darwin（leaf）。
- 依存方向: `kolt.infra`(FileWatcher seam) ← `kolt.cli`(WatchLoop)。seam は infra 層、ループは cli 層。leaf actual は infra 層内。

### Revalidation Triggers
- `FileWatcher` / `WatchEvent` / `WatchError` の契約形が変わる → WatchLoop と両 actual を再確認。
- per-target `test_sources` が将来導入される → linux 専用テスト（InotifyTest）の配置を再検討。
- ADR 0035 の MP フラグ配線が変わる → 本機能の split ビルドを再検証。

## Architecture

### Existing Architecture Analysis
- watch は 2 層: `kolt.infra` の inotify ラッパー（`InotifyWatcher`）と `kolt.cli.WatchLoop` のループ（poll → filter → settle/debounce → rebuild/respawn → fork/exec spawn）。
- ループの spawn は `fork`/`execvp`/`waitpid`（platform.posix、全 native 共通）。inotify 結合は型参照とマスク定数のみ。
- `WatchChangeDispatch.kt`（kolt.toml 変更分類）は既に inotify 非依存。
- #458 の `SourceSets`（`effectiveSourceDirs` / `isPlatformSplit` / `commonSourceArgs`）と Builder の MP フラグ配線は完成済み。本機能は config を split にするだけで自動的にそれらが効く。

### Architecture Pattern & Boundary Map

```mermaid
graph TB
    subgraph common [src nativeMain common]
        WatchLoop[WatchLoop loop logic]
        Seam[expect FileWatcher plus WatchEvent WatchError EXCLUDED_DIRS]
        Dispatch[WatchChangeDispatch]
        WatchLoop --> Seam
        WatchLoop --> Dispatch
    end
    subgraph linux [src linuxMain leaf]
        LinuxActual[actual FileWatcher inotify adapter]
        Inotify[InotifyWatcher unchanged]
        LinuxActual --> Inotify
    end
    subgraph darwin [src darwinMain leaf]
        DarwinActual[actual FileWatcher kqueue]
    end
    Seam -.linuxX64 build.-> LinuxActual
    Seam -.macos build.-> DarwinActual
```

**Architecture Integration**:
- Selected pattern: expect/actual seam（watcher のみ）+ common DTO。
- Boundaries: ループ・DTO・除外集合は common 単一所有。inotify / kqueue の syscall は各 leaf が単独所有。共有所有なし。
- Existing patterns preserved: pull 型ループ、wd キーの `wdKinds`、name ベースフィルタ、Result エラー、fork/exec spawn。
- Steering compliance: single-target expect/actual のみ（HMPP 不使用）、例外禁止（Result）、no backward-compat shim。

### Technology Stack

| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| CLI / Runtime | Kotlin/Native 2.3.20, konanc | watch ループ・seam | 単一ターゲットコンパイル |
| Linux watch | platform.linux inotify | linux actual | 既存 `Inotify.kt` を leaf へ移動・無変更 |
| macOS watch | platform.posix/darwin kqueue（`kqueue`/`kevent`/`O_EVTONLY`/`NOTE_*`） | macOS actual | 当ホスト未コンパイル、#82 CI で検証 |
| Build config | `kolt.toml` `[build.targets.X] sources`（ADR 0035） | leaf 選択 | linuxX64/linuxArm64→linuxMain, macos*→darwinMain |

## File Structure Plan

### Directory Structure
```
src/
├── nativeMain/kotlin/kolt/
│   ├── infra/
│   │   └── FileWatcher.kt        # NEW (common): expect class FileWatcher,
│   │                             #   WatchEvent, WatchError, EXCLUDED_DIRS,
│   │                             #   expect fun watchLimitHint()
│   └── cli/
│       └── WatchLoop.kt          # MODIFIED: seam 張り替え、マスク→isCreate/isDirectory
├── linuxMain/kotlin/kolt/infra/  # NEW leaf
│   ├── Inotify.kt                # MOVED from nativeMain. 最小編集: EXCLUDED_DIRS の
│   │                             #   定義を common FileWatcher.kt へ移設(同 package
│   │                             #   kolt.infra なので参照は import 不要)。
│   │                             #   DEFAULT_WATCH_MASK は leaf に留置。
│   │                             #   InotifyWatcher/InotifyEvent/InotifyError 本体は無変更。
│   └── FileWatcherLinux.kt       # NEW: class InotifyFileWatcher : FileWatcher (委譲),
│                                 #   actual fun createFileWatcher(), actual fun watchLimitHint()
└── darwinMain/kotlin/kolt/infra/ # NEW leaf
    └── FileWatcherDarwin.kt      # NEW: actual class FileWatcher (kqueue),
                                  #   actual fun watchLimitHint() (ulimit ヒント)
```

### Modified Files
- `kolt.toml` — `[build.targets.linuxX64]` / `[linuxArm64]` → `["src/linuxMain/kotlin"]`、`[macosArm64]` / `[macosX64]` → `["src/darwinMain/kotlin"]` を追加。`[build] sources = ["src/nativeMain/kotlin"]` は維持（common）。
- `src/nativeMain/kotlin/kolt/cli/WatchLoop.kt` — 型 `Inotify*`→`FileWatcher`/`WatchEvent`/`WatchError`、`platform.linux.IN_*` import 削除、`autoAddNewDirs` のマスク判定を `event.isCreate`/`event.isDirectory` に、`setupWatches` を `FileWatcher.create()` + `addWatch(dir)`（マスク無）に、`reportWatchError` を `watchLimitHint()` 使用に、common 文字列 "inotify..."→"file watch..."。
- `src/nativeTest/kotlin/kolt/cli/WatchLoopTest.kt` — `HasKoltTomlEventTest` の `InotifyEvent(wd,mask,name)` → `WatchEvent(wd,name,isCreate=false,isDirectory=false)`、import 変更。アサーション不変。

> `src/nativeTest/kotlin/kolt/infra/InotifyTest.kt` は無変更（linux leaf の `InotifyWatcher` を linuxX64 テストビルドで参照）。

## System Flows

macOS kqueue actual がファイル内容編集を「親 dir wd + name」に re-key してループへ渡す経路（既存ループ無変更の要）:

```mermaid
sequenceDiagram
    participant Loop as WatchLoop common
    participant FW as FileWatcher macOS kqueue
    participant KQ as kqueue kevent
    Loop->>FW: pollEvents timeoutMs
    FW->>KQ: kevent with timespec
    KQ-->>FW: dir fd NOTE_WRITE
    FW->>FW: rescan dir diff snapshot
    FW-->>Loop: WatchEvent dirWd newName isCreate true
    KQ-->>FW: file fd NOTE_WRITE
    FW->>FW: lookup parentDirWd plus basename
    FW-->>Loop: WatchEvent parentDirWd name isCreate false
```

- dir fd の NOTE_WRITE = エントリ増減 → 再スキャン差分。**新規** name は `isCreate=true`（dir なら新 fd を追加 watch）、**削除/改名で消えた** name は `isCreate=false` で emit。inotify の `IN_DELETE`/`IN_MOVED_FROM`/`IN_MOVED_TO` 相当を取りこぼさない（`shouldTriggerRebuild` は create/delete/rename を name だけで判定するため、削除・改名でも rebuild する Linux 挙動を再現）。
- file fd の NOTE_WRITE = 内容変更 → 親 dir の wd + basename で emit（inotify の IN_MODIFY 相当）。
- **不変条件**: ループへ渡る `WatchEvent.wd` は常に dir の wd（合成 file id は外に漏らさない）。`autoAddNewDirs` が `pathForWd(event.wd)` + child name で再帰パスを組むため、file id が wd として漏れると不正パスになる。
- いずれも `WatchEvent(wd, name, ...)` 形なのでループの `wdKinds`/`name` フィルタはそのまま機能する。

## Requirements Traceability

| Requirement | Summary | Components | Interfaces | Flows |
|-------------|---------|------------|------------|-------|
| 1.1 | common に中立 seam | FileWatcher.kt | expect FileWatcher / WatchEvent / WatchError | — |
| 1.2 | ループロジックを common 維持 | WatchLoop.kt | pollEvents/addWatchRecursive | — |
| 1.3 | common が単一 OS シンボル非参照でコンパイル | FileWatcher.kt, WatchLoop.kt | seam のみ参照 | — |
| 2.1 | 両 OS で再帰 watch | LinuxActual, DarwinActual | addWatchRecursive | macOS 図 |
| 2.2 | 除外を両 OS で維持 | EXCLUDED_DIRS(common), 各 actual の walk | — | — |
| 2.3 | 新規サブディレクトリ追従 | WatchLoop.autoAddNewDirs, 各 actual | isCreate/isDirectory | macOS 図 |
| 3.1 | inotify マスク・エラー維持 | Inotify.kt(unchanged), LinuxActual | InotifyWatcher | — |
| 3.2 | rebuild/respawn 挙動不変 | WatchLoop.kt | seam | — |
| 3.3 | linux ビルド・既存テスト不変 | InotifyTest(unchanged), self-host build | — | — |
| 4.1 | macOS actual 提供 | DarwinActual | actual FileWatcher | macOS 図 |
| 4.2 | macOS も除外付き再帰 | DarwinActual | addWatchRecursive | macOS 図 |
| 4.3 | エラー面共通 | DarwinActual, WatchError, watchLimitHint | WatchError | — |
| 5.1 | common + leaf 再編 | src/{linuxMain,darwinMain} | — | — |
| 5.2 | kolt.toml leaf 宣言 | kolt.toml | [build.targets.X] | — |
| 5.3 | split 後も linux 挙動同一 | self-host build | — | — |
| 6.1 | linux green が完了ゲート | unit/IT, self-host | — | — |
| 6.2 | macOS は記述のみ、CI 送り | DarwinActual | — | — |

## Components and Interfaces

| Component | Layer | Intent | Req Coverage | Key Dependencies | Contracts |
|-----------|-------|--------|--------------|------------------|-----------|
| FileWatcher seam | infra(common) | 中立 watcher 契約 + DTO | 1.1,1.3 | platform.posix(actual 内) | Service, State |
| FileWatcherLinux actual | infra(linux leaf) | inotify 委譲 | 2.x,3.x | InotifyWatcher | Service |
| FileWatcherDarwin actual | infra(darwin leaf) | kqueue 実装 | 2.x,4.x | platform.posix/darwin | Service |
| WatchLoop | cli(common) | poll/filter/spawn ループ | 1.2,2.3,3.2 | FileWatcher seam (P0) | Service |

### infra（common seam）

#### FileWatcher seam

| Field | Detail |
|-------|--------|
| Intent | プラットフォーム中立な watcher 契約と共通 DTO |
| Requirements | 1.1, 1.3, 2.x |

**Responsibilities & Constraints**
- seam は common `interface FileWatcher` + stable `expect fun createFileWatcher()` で表現する。`expect/actual class`（Beta、`-Xexpect-actual-classes` 要）は使わない（ADR 0035 §4 / 実機検証で interface 版が警告なしでビルド成功）。
- `wd`（watch descriptor）は不透明な `Int` ハンドル。inotify は wd、kqueue は dir fd / 合成 id。ループは中身を解釈しない。
- `addWatch(path)` は非再帰（"." の kolt.toml 監視用）、`addWatchRecursive(dir)` は除外付き再帰。
- `WatchEvent` はマスクを露出せず `isCreate` / `isDirectory` の bool を持つ（ループから platform 定数を排除）。

**Contracts**: Service [x] / State [x]

##### Service Interface
```kotlin
// src/nativeMain/kotlin/kolt/infra/FileWatcher.kt (common)
val EXCLUDED_DIRS = setOf("build", ".git", ".gradle", "node_modules", ".idea")

sealed class WatchError {
  data class InitFailed(val errno: Int) : WatchError()
  data class WatchFailed(val path: String, val errno: Int) : WatchError()
  data class WatchLimitExceeded(val path: String) : WatchError()
  data class ReadFailed(val errno: Int) : WatchError()
}

data class WatchEvent(
  val wd: Int,
  val name: String,
  val isCreate: Boolean,
  val isDirectory: Boolean,
)

interface FileWatcher {
  fun addWatch(path: String): Result<Int, WatchError>
  fun addWatchRecursive(directory: String): Result<List<Int>, WatchError>
  fun pathForWd(wd: Int): String?
  fun pollEvents(timeoutMs: Int): Result<List<WatchEvent>, WatchError>
  fun close()
}

// stable expect fun（#458 が実証した形）。actual は各 leaf。
expect fun createFileWatcher(): Result<FileWatcher, WatchError>

// 監視上限超過時のプラットフォーム固有ヒント（WatchLimitExceeded 用）
expect fun watchLimitHint(): String
```
- Preconditions: `addWatch*` は存在するディレクトリパスを想定（不在は `WatchFailed`）。
- Postconditions: `pollEvents` は timeout で空リスト、エラーは Result。
- Invariants: `pathForWd` は登録済み wd→path を返す。`EXCLUDED_DIRS` は再帰登録から除外。

### infra（linux leaf actual）

#### FileWatcherLinux

| Field | Detail |
|-------|--------|
| Intent | `InotifyWatcher` への委譲で seam を満たす | 
| Requirements | 2.1, 2.2, 2.3, 3.1, 3.2 |

**Responsibilities & Constraints**
- `Inotify.kt`（`InotifyWatcher`/`InotifyEvent`/`InotifyError`/`DEFAULT_WATCH_MASK`）を linux leaf へ移動。唯一の編集は `EXCLUDED_DIRS` 定義を common へ移すこと（同 package `kolt.infra` なので残りコードは import 追加不要）。`InotifyWatcher` 本体は無変更で、`InotifyTest` はそのまま linuxX64 テストで通る。
- leaf に `class InotifyFileWatcher(private val inner: InotifyWatcher) : FileWatcher` を新設。`addWatch(path)` は `inner.addWatch(path, DEFAULT_WATCH_MASK)`。`pollEvents` は `InotifyEvent(wd,mask,name)` → `WatchEvent(wd, name, isCreate = mask and IN_CREATE != 0u, isDirectory = mask and IN_ISDIR != 0u)` に写像。`InotifyError` → `WatchError` は同形 1:1 写像。
- `actual fun createFileWatcher()` = `InotifyWatcher.create()` を `InotifyFileWatcher` で包んで返す。
- `actual fun watchLimitHint()` = "hint: increase with: sudo sysctl -w fs.inotify.max_user_watches=65536"（現行 Linux 文言を保持）。

**Implementation Notes**
- Integration: seam factory が inotify を包む。`InotifyWatcher` 自体は無変更（`InotifyTest` 維持）。
- Validation: 委譲とマスク→bool 写像を 1 本のユニットテストで固定（後述）。
- Risks: なし（既存 inotify 実装を温存）。

### infra（darwin leaf actual）

#### FileWatcherDarwin

| Field | Detail |
|-------|--------|
| Intent | kqueue で seam を満たす（当ホスト未コンパイル） |
| Requirements | 2.1, 2.2, 2.3, 4.1, 4.2, 4.3 |

**Responsibilities & Constraints**
- leaf に `class KqueueFileWatcher : FileWatcher`、`actual fun createFileWatcher()` = `kqueue()` で fd 確保して包む。
- watch モデル: dir は `open(path, O_EVTONLY | O_DIRECTORY)`、各ファイルは `open(path, O_EVTONLY)`。`kevent` に `EVFILT_VNODE`、fflags = `NOTE_WRITE|NOTE_DELETE|NOTE_RENAME|NOTE_EXTEND` を登録。各 fd を不透明 `wd`（合成 Int）に割当て、`dirPath→dirWd`/`dirWd→path`、`fileFd→(parentDirWd, name)`、`dirWd→entrySnapshot` を保持。**dir の wd のみがループへ露出する**（file fd は内部 id）。
- `addWatch(path)`（非再帰、"." 用）: その dir の fd を登録し、**かつ直下の各レギュラーファイルの file-fd も登録**する。これがないと "." 直下 `kolt.toml` の in-place 内容編集（dir エントリ非変更）を取りこぼす（inotify は dir watch で IN_MODIFY を name 付き報告するため、この file-fd 登録が等価性の要）。
- `addWatchRecursive(dir)`: `EXCLUDED_DIRS` を除外しつつツリーを walk、各 dir の dir-fd + 配下レギュラーファイルの file-fd を登録（inotify の `addWatchSubdirs` と同じ除外規則）。
- `pollEvents(timeoutMs)`: `kevent` を `timespec`(timeoutMs) で呼ぶ。dir の NOTE_WRITE → 再スキャン差分で **新規** entry を `WatchEvent(dirWd, name, isCreate=true, isDirectory=<stat>)`（新規 dir/file は追加登録）、**消えた** entry を `WatchEvent(dirWd, name, isCreate=false, isDirectory=<旧 snapshot>)` で emit し当該 file/dir fd を解放。file の NOTE_WRITE → `WatchEvent(parentDirWd, basename, isCreate=false, isDirectory=false)`。
- `close()`: 全 fd と kqueue fd を閉じる。
- `watchLimitHint()` = "hint: raise the open-file limit with: ulimit -n 4096"。
- fd 上限超過（`open`/`kevent` の EMFILE）は `WatchError.WatchLimitExceeded(path)` に写像。

**Implementation Notes**
- Integration: 出力 `WatchEvent` 形状は inotify と同一なので WatchLoop は無変更。
- Validation: 当 Linux ホストでコンパイル不可（R6）。記述・レビューのみ。実コンパイル/動作は #82 macOS CI。
- Risks: `O_EVTONLY` / `NOTE_*` / `kevent` の K/N バインディング名（platform.posix か platform.darwin か）は #82 実機で要確認。fd 多消費（除外で実用上問題なし）。

### cli（common）

#### WatchLoop（変更）
| Field | Detail |
|-------|--------|
| Intent | seam へ張り替え、ループ・挙動は不変 | 
| Requirements | 1.2, 1.3, 2.3, 3.2 |

**Responsibilities & Constraints**
- `InotifyWatcher`/`InotifyEvent`/`InotifyError` → `FileWatcher`/`WatchEvent`/`WatchError`。
- `autoAddNewDirs`: `event.mask and IN_CREATE`/`IN_ISDIR` → `event.isCreate`/`event.isDirectory`。`platform.linux` import 削除。
- `setupWatches`: `createFileWatcher()` と `addWatch(dir)`（マスク引数なし、"." 監視）。`DEFAULT_WATCH_MASK` 参照削除。`WatchSetup`/各 helper の `InotifyWatcher` 型を `FileWatcher`（interface）へ。
- `reportWatchError`: `WatchLimitExceeded` 時に `watchLimitHint()` を付与。汎用文言の "inotify" → "file watch"（"failed to initialize inotify"→"failed to initialize file watcher" 等）。
- debounce/settle/spawn/kolt.toml dispatch ロジックは無変更。

**Implementation Notes**
- Risks: 汎用エラー文言の "inotify"→"file" 変更は stderr 文言の差分。テストアサーション無し（grep 済み）なので Linux 挙動の実質的変更なし。

## Error Handling
- 全エラーは `WatchError`（Result）。例外送出なし（CLAUDE.md）。
- `WatchLimitExceeded` のみプラットフォーム固有ヒント（`watchLimitHint()`）。他はジェネリック文言。
- macOS actual の `open`/`kevent` 失敗は errno を `WatchError` に写像（Linux と同じ envelope）。

## Testing Strategy

### Unit Tests（linuxX64 で実行）
- `WatchLoopTest.HasKoltTomlEventTest`（既存・型のみ `WatchEvent` へ）— ROOT_DIR の kolt.toml 検出・source dir の非検出。ループの kolt.toml 判定リグレッションを固定。
- `FileWatcherLinuxTest`（新規・1〜2 ケース）— linux `actual FileWatcher` で tmp dir を `addWatch`、サブディレクトリ作成を poll し `isCreate && isDirectory && name` を検証。**マスク→bool 写像の誤りを catch**（これが唯一の新規ロジック）。
- `shouldTriggerRebuild` / `collectWatchPaths`（既存・無変更）。

### Integration Tests（linuxX64）
- `InotifyTest`（既存・無変更）— inotify actual の作成/再帰/検出/timeout。R3.1。
  - **R3.3 が成立する根拠**: `Builder.nativeTestLibraryCommand` は `effectiveSourceDirs`（common + linux leaf）に加えて `testSources` を 1 つの konanc パスで `-Xmulti-platform`/`-Xcommon-sources` 付きでコンパイルする（#458 で配線済み）。よって flat な `nativeTest` にある `InotifyTest`（`platform.linux.*` と leaf の `InotifyWatcher` を参照）は linuxX64 テストビルドで解決される。ADR 0035 §5 の per-target `test_sources` deferral は flat test を維持する限り影響しない。
- **Self-host seam proof（DoD, R5.3/R6.1）**: split した `kolt.toml` で `kolt build`（linuxX64）が green、生成 `kolt.kexe` の `--watch` が実ファイル変更で rebuild する（手動 or 既存 watch IT の枠）。`kolt test` 全 green。

### macOS
- 当ホストでは実行不可。kqueue actual はコードレビューのみ。実コンパイル/動作は #82 macOS CI（R6.2）。

## Open Questions / Risks
- seam 形状は確定（実機検証済み）: common `interface FileWatcher` + stable `expect fun createFileWatcher()`。`expect/actual class`（Beta / `-Xexpect-actual-classes`）は不要。
- release.yml の linuxArm64 sed 後に leaf が拾われること（`[build.targets.linuxArm64]` 宣言で担保）、CI yaml 配線の確認。
- macOS の `O_EVTONLY` / `NOTE_*` / `kevent` の K/N バインディング所在（platform.posix か platform.darwin か）は #82 実機で確認。当ホストでは未コンパイル。
