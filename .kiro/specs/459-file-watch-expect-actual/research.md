# Research & Design Decisions — 459-file-watch-expect-actual

## Summary
- **Feature**: `459-file-watch-expect-actual`
- **Discovery Scope**: Extension（既存 watch レイヤーを expect/actual に分割）
- **Key Findings**:
  - `-Xcommon-sources` でマークした common ファイルは、単一ターゲット linuxX64 コンパイルにおいて `platform.posix.*` も `platform.linux.*` も自由に参照できる（実機実証）。よって `src/nativeMain/kotlin` をそのまま common セットにしても kolt の linux ビルドは green を保つ。
  - 既存 watch ループは pull 型（`pollEvents(timeoutMs)`）かつ「per-dir wd + 子要素 name」モデルで、これは inotify の形状そのもの。out-of-scope の「ループの形を変えない」を満たすには、macOS 側もこの形状に写像できる機構が望ましい → kqueue を選択。
  - inotify 固有の結合は `WatchLoop.kt` の型参照とマスク定数のみ。`WatchChangeDispatch.kt` は既に inotify 非依存。

## Research Log

### common ファイルからの platform API 可視性（設計の土台）
- **Context**: `src/nativeMain/kotlin` を `[build] sources`（= common）にして `-Xmulti-platform` を有効化したとき、platform.posix / platform.linux を多用する既存 common コード（ProjectLock, UnixSocket, FileSystem 等）が壊れないか。Gradle KMP の commonMain は platform API を見られないため、ここが崩れると「nativeMain=common」方針が破綻する。#458 の seam proof は純 Kotlin の `expect fun` のみで、この点は未検証だった。
- **Sources Consulted**: `build/debug/kolt.kexe`（schema 対応済みバイナリ）で実 split fixture を 2 本ビルド。konanc 2.3.20。
- **Findings**:
  - common の `Main.kt` が `platform.posix.getpid()` を使用 → `kolt build` 成功、`.kexe` 実行で `pid=... platform=linuxX64`。
  - common の `Main.kt` が `platform.linux.inotify_init1` / `IN_CLOEXEC` を使用 → 同じく成功、実行で `fd>=0=true`。
- **Implications**: 単一ターゲット native コンパイルは 1 つのターゲット klib 群に対するモノリシックなコンパイルで、`-Xcommon-sources` は expect/actual 解決のみを司り、platform API の可視性を制限しない。よって #459 では watch レイヤーだけを leaf に切り出せばよく、ProjectLock / UnixSocket / SockaddrUn（いずれも platform.linux 使用）は common に残したまま linuxX64 ビルドで通る。これらの macOS 対応は #82 の別サブタスク。

### macOS watch 機構: kqueue vs FSEvents
- **Context**: issue が明示した設計分岐。
- **Findings**:
  - 既存 seam は `pollEvents(timeoutMs)` の同期 pull。kqueue は `kevent()` にタイムアウト指定でき pull 型に自然適合。FSEvents は CFRunLoop コールバックの push 型で、pull seam に載せるにはバックグラウンドスレッド + 並行キューが要る。
  - 既存ループは wd（watch descriptor）をキーに `wdKinds`（ROOT/SOURCE/RESOURCE）を引き、イベントの `name`（ファイル名）でフィルタする。kqueue は「dir fd = wd」「子要素変更は再スキャンで name 復元」で、この形状に写像できる。FSEvents は絶対パスを返すため、パス→wd の逆引きが必要でループ形状と食い違う。
  - inotify は dir watch で子ファイルの**内容変更**（IN_MODIFY）も name 付きで報告する。kqueue の dir fd の NOTE_WRITE は**エントリの増減/改名のみ**で発火し、子ファイルの内容編集では発火しない。したがって kqueue は dir に加えて**各ファイルの fd** も watch し、ファイル fd の NOTE_WRITE を「親 dir の wd + basename」のイベントに写像して emit する必要がある（in-place 編集を取りこぼさないため）。これが issue の言う「manual recursive-watch fd management」。
- **Implications**: kqueue を採用。ファイル内容編集を親 dir wd のイベントに re-key することで、共通ループを 1 行も変えずに inotify 相当のセマンティクスを再現できる。fd を dir + file 単位で持つコストは actual 内に閉じる。fd 上限超過は inotify の `WatchLimitExceeded` の macOS 版（`ulimit -n` ヒント）として扱う。

### inotify 結合面のマッピング
- **Context**: 何を common に残し、何を leaf に出すか。
- **Findings**（`grep platform.linux / Inotify*` 実測）:
  - `WatchLoop.kt`: 型（`InotifyWatcher`/`InotifyEvent`/`InotifyError`）参照、`DEFAULT_WATCH_MASK`、`IN_CREATE`/`IN_ISDIR`（`autoAddNewDirs` のマスク判定）、`EXCLUDED_DIRS`。ループロジック本体（debounce/settle/spawn は fork/exec = POSIX）はプラットフォーム中立。
  - `Inotify.kt`: inotify 実装本体。`InotifyTest` がこれを直接テスト（platform.linux マスク使用）。
  - `WatchChangeDispatch.kt`: inotify 非依存（common のまま）。
- **Implications**: 共通 seam `expect class FileWatcher` + common `WatchEvent`/`WatchError`/`EXCLUDED_DIRS` を導入。`WatchLoop.kt` は common のまま型を seam に張り替え、マスク判定を `event.isCreate`/`event.isDirectory` に置換。`Inotify.kt` は linux leaf に移して**無変更**、linux `actual FileWatcher` がそれに委譲。`DEFAULT_WATCH_MASK` は linux leaf 内部に留める。

## Architecture Pattern Evaluation

| Option | Description | Strengths | Risks / Limitations | Notes |
|--------|-------------|-----------|---------------------|-------|
| common interface FileWatcher + expect fun createFileWatcher | watcher を interface 化、factory のみ expect、DTO は common | stable フラグのみ（Beta 不要）、ループ無変更、テスト影響最小 | linux に委譲アダプタ ~40 行 | **採用** |
| expect class FileWatcher + companion create | watcher を expect/actual class 化 | issue 文言に直結 | Beta（`-Xexpect-actual-classes` 要）。ADR 0035 §4 が回避を指示 | 不採用 |
| InotifyWatcher を actual に吸収（rename） | アダプタ不要 | コード最小 | InotifyTest を全面改名（R3.3 違反） | 不採用 |
| 共通 seam を「変更パス集合」にする | path ベースの抽象 | macOS と相性可 | Linux 側 event モデルを破壊、ループ再設計が必要（out-of-scope） | 不採用 |

### seam 形状: interface + expect fun（Beta 回避）の実機検証
- **Context**: issue は "expect/actual" と書くが、`expect/actual class` は konanc 2.3.20 で Beta 警告（`-Xexpect-actual-classes` 推奨）。ADR 0035 §4 は「expect/actual class は consumer が必要とするときだけ、v1 seam は top-level expect fun で」と指示。
- **Findings**（`build/debug/kolt.kexe` で 2 形を実ビルド）:
  - `expect class FileWatcher { companion object { fun create() } ... }` → BUILD_OK だが Beta 警告 4 件。
  - common `interface FileWatcher` + `expect fun createFileWatcher(): FileWatcher`（actual は leaf の `class : FileWatcher`）→ **警告ゼロ**でビルド・実行成功。
- **Implications**: interface + stable `expect fun` を採用。`-Xexpect-actual-classes` 不要。`InotifyWatcher` は signature を変えられない（InotifyTest 維持）ため interface を直接 implement せず、leaf に `InotifyFileWatcher : FileWatcher` アダプタを置いて委譲する。

## Design Decisions

### Decision: macOS は kqueue を採用
- **Context**: kqueue vs FSEvents（issue 明示の分岐）。
- **Alternatives Considered**:
  1. kqueue — pull 型、per-dir/per-file fd を手動管理、再スキャンで name 復元。
  2. FSEvents — recursive・content 変更も拾うが push 型で CFRunLoop スレッド + path→wd 逆引きが必要。
- **Selected Approach**: kqueue。dir fd と file fd を watch し、ファイル内容変更を「親 dir wd + basename」に re-key して emit。`kevent()` のタイムアウトで `pollEvents(timeoutMs)` seam を満たす。
- **Rationale**: 既存ループ（pull・wd キー・name フィルタ）を 1 行も変えずに inotify セマンティクスを再現できる。「ループの形を変えない」(out-of-scope) を厳守。CoreServices/CFRunLoop の K/N interop リスクを回避。
- **Trade-offs**: dir+file 単位の fd 管理コストと再スキャンが必要。大規模ツリーでは fd 上限が制約（`build` 等は除外済みで実用上問題なし）。
- **Follow-up**: macOS 実コンパイルは #82 CI で検証（当 Linux ホストでは不可）。`O_EVTONLY` / NOTE_* fflags / `kevent` の K/N バインディング（platform.posix / platform.darwin）は実装時に確認。

### Decision: InotifyTest を verbatim 維持するため linux actual は委譲アダプタにする
- **Context**: R3.3「既存 watch テスト不変」。
- **Selected Approach**: `Inotify.kt`（InotifyWatcher/InotifyEvent/InotifyError）を linux leaf に**無変更移動**。linux `actual class FileWatcher` がそれに委譲し、`InotifyEvent(wd,mask,name)` → `WatchEvent(wd,name,isCreate,isDirectory)` を写像。
- **Rationale**: `InotifyTest` は inotify actual 固有の振る舞い（マスク・再帰）を検証する linux 専用テスト。委譲により byte-unchanged で維持できる。
- **Trade-offs**: `WatchLoopTest.HasKoltTomlEventTest` だけは `InotifyEvent` → `WatchEvent` の機械的置換が不可避（ループの event 型が変わるため）。アサーションは同一で振る舞い不変。

## Risks & Mitigations
- **release.yml の linuxArm64 cross-compile**: `sed -i 's/^target = "linuxX64"/target = "linuxArm64"/'`（release.yml:199）後に active target が linuxArm64 になる。`[build.targets.linuxArm64] sources` を宣言しておかないと leaf が拾われない → 必ず宣言する。
- **CI 配線の見落とし** [[feedback_subagent_smoke_misses_ci]]: `.github/workflows/unit-tests.yml`（linuxArm64-test ジョブ含む）が split 後の `kolt build`/`kolt test` で通るか impl で grep + 確認。
- **native daemon**: split で kolt 自身のビルドが `-Xmulti-platform` を渡す。daemon は per-invocation args を pass-through（ADR 0035 §3 で fingerprint 無変更）。kolt 自身を split でビルドできること（self-host smoke）が最終 integration proof。
- **macOS 未検証**: kqueue actual は当ホストでコンパイルできない（R6）。完了ゲートは Linux green + macOS 記述済み。

## References
- ADR 0035 — single-target expect/actual と per-target source sets（本機能が最初の consumer）
- `.kiro/steering/kolt-target-model.md` — single-target expect/actual 解禁方針
- `.kiro/specs/458-per-target-source-sets/{design,research}.md` — seam の配線（`SourceSets`, MP フラグは Stage 1 klib）
- #82 — macOS support（親 issue）; #459 — 本 issue
- konanc 2.3.20 `-Xmulti-platform` / `-Xcommon-sources`（dir 引数可、実測）
