# Research & Design Decisions — 527-mingw-fs-types

## Summary
- **Feature**: `527-mingw-fs-types`
- **Discovery Scope**: Extension（light discovery — 既存の expect/actual パターンの mingwX64 拡張）
- **Key Findings**:
  - mingw の `platform.posix` に `symlink` / `readlink` / `lstat` / `S_IFLNK` は存在しない。symlink 系は `platform.windows`（Win32 API）経由が唯一の経路。
  - issue 記載の「fopen/fclose が関数ポインタ」は klib dump で否定された — mingw でも通常の external 関数であり、スパイクのエラーログにも fopen 起因のエラーはない。**fopen 対応作業は不要**。
  - posix `rename()` は Windows では宛先が存在すると失敗する（atomic replace にならない）。self-update のアトミック置換には `MoveFileExW(MOVEFILE_REPLACE_EXISTING)` が必要。
  - `LOCK_EX/LOCK_NB/LOCK_UN` は Linux / darwin で同値（2/4/8、BSD 系）。common 定数化しても両プラットフォームの実 flock に渡す値は変わらない。
  - mingw `stat` 構造体は `st_mtime: Long`（秒、timespec なし）、`st_size: Int`（off32）。`mkdir` は 1 引数。`getcwd` のサイズ引数は `Int`、`write` のカウントは `UInt`。

## Research Log

### スパイク成果物の再確認（/tmp/mingw-spike/）
- **Context**: R7.1 の検証手順は spike 再実行。エラーの正確な内訳が設計の入力。
- **Sources Consulted**: `/tmp/mingw-spike/compile-errors.log`, `spike-local-edits.patch`
- **Findings**:
  - patch は 4 つの .def に `compilerOpts.mingw_x64` / `linkerOpts.mingw_x64` を追加（libcurl / libarchive は `/tmp/mingw-spike/include` を参照、selfexe / un は in-repo の cinterop dir）。`un_compat.h` に `_WIN32` 分岐の `sockaddr_un`（sun_path 108 bytes）を追加。
  - in-scope のエラー: SelfUpdater.kt 12 / ToolchainManager.kt 9 / InfoCommand.kt 8 / ProjectLock.kt 6 / FileSystem.kt 5 / SockaddrUn.kt 4(対象外) / Symlink.kt 1 / InitCommand.kt 1 / ArchiveExtraction系 1（`st_size` Int vs Long, Uploader.kt:166）。
  - out-of-scope（残ってよい）: Process.kt 15 / WatchLoop.kt 14 / UnixSocket.kt 14 / SockaddrUn.kt 4。
- **Implications**: 型幅修正は `.convert()` / `.toLong()` の callsite 修正で済む。symbol 不在系（uname / symlink / LOCK_*）のみ expect/actual 抽出が要る。

### mingw platform klib のシンボル実証（klib dump-metadata）
- **Context**: 設計が依存する Win32 / posix シンボルの存在と正確なシグネチャの確定（memory: reference_konan_klib_symbol_lookup の手法）。
- **Sources Consulted**: `~/.konan/kotlin-native-prebuilt-linux-x86_64-2.3.20/klib/platform/mingw_x64/` を `bin/klib dump-metadata` で確認。dump キャッシュ: `/tmp/mingw_windows.txt`, `/tmp/mingw_posix.txt`
- **Findings**:
  - `platform.windows`: `GetModuleFileNameW(hModule, lpFilename: LPWSTR?, nSize: UInt): UInt`、`LockFileEx` / `UnlockFileEx`（`OVERLAPPED` 必須）、`ReadDirectoryChangesW`、`CreateSymbolicLinkW(@WCString, @WCString, UInt): UByte`（戻り値は BOOLEAN=UByte）、`CreateHardLinkW`、`CreateFileW`（Kotlin String を直接受ける）、`GetFileAttributesW`、`MoveFileExW`、`GetLastError()`、定数 `MAX_PATH=260` / `FILE_ATTRIBUTE_REPARSE_POINT=1024` / `LOCKFILE_EXCLUSIVE_LOCK=2` / `LOCKFILE_FAIL_IMMEDIATELY=1` — すべて存在。
  - `platform.posix`(mingw): `mkdir(@CString path): Int`（1引数）、`getcwd(buf, Int)`、`write(fd: Int, buf, count: UInt): Int`、`stat` 関数あり / `lstat` なし、`fopen/fclose` は通常関数、`setenv` なし（`_putenv` あり）、`realpath` なし（`_fullpath` あり）、`_get_osfhandle` 系で fd→HANDLE 変換、`_errno(): CPointer<IntVar>` 形式で errno 書き込み可。
- **Implications**: 設計中の全 Win32 API は klib 実証済み。SelfExe / Flock / Symlink / StatMtime の mingw actual は `platform.windows` + `platform.posix` のみで書ける（新規 cinterop 不要 — #529 に依存しない）。

### 影響コードの現状シグネチャ
- **Context**: expect seam の切り方を決めるための callsite 形状の確定。
- **Findings**:
  - uname は 3 箇所で独立に `memScoped { alloc<utsname>(); uname(buf.ptr) }` を実行: SelfUpdater.hostUname() → `Pair(sysname, machine)`、ToolchainManager.konancHostArch()/konancHostOs()、InfoCommand.hostString()。共通抽象なし。
  - Symlink.replaceSymlinkAtomically: `symlink(target, tmp)` → `rename(tmp, linkPath)` → 失敗時 `unlink(tmp)`。
  - SelfUpdater.symlinkTarget: `lstat` + `S_IFMT/S_IFLNK` 判定 + `readlink`。
  - FileSystem: `mkdir(path, mode)` (L65)、`lstat` (isDirectory L151, directorySize L194)、`getcwd(buf, PATH_MAX.toULong())` (L446)。
  - ProjectLock: `open()` の fd に対し expect 済み `flock(fd, LOCK_EX or LOCK_NB)`、解放は `LOCK_UN`、失敗時 `errno == EWOULDBLOCK` 判定。
  - PerTargetSeamIT は fixture project の linuxMain leaf のみ検証。darwinMain 参照なし → mingwMain 追加による既存テスト影響なし。
- **Implications**: uname は「sysname/machine の組を返す」1 expect に一般化できる（3 callsite すべてがこの形に還元可能）。

## Architecture Pattern Evaluation

| Option | Description | Strengths | Risks / Limitations | Notes |
|--------|-------------|-----------|---------------------|-------|
| 低レベル posix shim を多数 expect 化 | mkdir/lstat/readlink… を 1:1 で expect | common ロジック最大共有 | rename の Windows 置換セマンティクスなど「同名でも意味が違う」罠を隠す | rename だけは意味論レベルの seam が必須 |
| 意味論レベルの seam（採用） | 「symlink 作成 or copy」「atomic replace」「host 識別」など操作単位で expect | プラットフォーム差の本質（symlink 不在、rename 非置換）を seam に閉じ込める | linuxMain/darwinMain に小さな重複（既存 Flock.kt と同程度） | 既存パターン（readSelfExe = 意味論 seam）と整合 |
| runtime OS 分岐 | common に `if (isWindows)` | ファイル数最小 | R7.3 違反（明示的禁止） | 不採用 |

## Design Decisions

### Decision: uname 3 callsite を `hostUname(): HostUname` 1 expect に統合
- **Context**: SelfUpdater / ToolchainManager / InfoCommand が独立に utsname を叩く。mingw に utsname はない。
- **Alternatives Considered**:
  1. callsite ごとに 3 つの expect — 重複、一般化なし
  2. `hostUname(): HostUname(sysname, machine)` 1 つ — 全 callsite がこの形に還元可能
- **Selected Approach**: 2。失敗時は actual 内で "unknown" にフォールバック（現行 callsite の挙動を維持しつつ、uname 失敗時の分岐は各 callsite に残す）。mingw actual は `("Windows", "x86_64")` を返す（mingwX64 ターゲットは x86_64 固定）。
- **Trade-offs**: ToolchainManager の「uname 失敗時に warning を出す」挙動を保つため、戻り値で失敗を表現できる形にする（design 参照）。
- **Follow-up**: 設計レビューで scope 確定 — `konancOsFromSysname` の `"Windows" → "windows"` は本スライスに含める（issue の「Windows host detection」文言に整合、known-wrong 配線を #528 に渡さない）。`koltReleasePlatform` は windows release asset が未存在のため #531 据え置き。

### Decision: Symlink seam は「作成」と「置換」の 2 操作
- **Context**: mingw に symlink がなく、posix rename は Windows で置換にならない。
- **Alternatives Considered**:
  1. `replaceSymlinkAtomically` 全体を expect 化 — linux/darwin で本体ロジックが重複
  2. `createSymlinkOrCopy(target, linkPath): Int` + `renameReplacing(from, to): Int` の 2 micro-expect — 共通フロー（tmp 作成 → 置換 → 失敗時 unlink）は common に残る
- **Selected Approach**: 2。mingw actual: `CreateSymbolicLinkW`（dwFlags に `SYMBOLIC_LINK_FLAG_ALLOW_UNPRIVILEGED_CREATE` を含む）を試行し、失敗したら `CopyFileW` にフォールバック（R3.2 の junction-or-copy セマンティクス）。`renameReplacing` の mingw actual は `MoveFileExW(MOVEFILE_REPLACE_EXISTING)`。
- **Rationale**: rename の意味論差は klib 実証で確定した既知の罠。#531 の Windows CI まで放置すると known-broken コードを出荷する。
- **Trade-offs**: posix 側 actual は 1 行ラッパで重複が最小。
- **Follow-up**: 解決済み — `SYMBOLIC_LINK_FLAG_ALLOW_UNPRIVILEGED_CREATE`(=2) / `MoveFileExW` / `CopyFileW` / `MOVEFILE_REPLACE_EXISTING` の klib 露出を dump で確認済み（design review 時）。

### Decision: lstat は `lstatCompat`、readlink は `readSymlinkOrNull` として分離
- **Context**: FileSystem は lstat を「型判定」に、SelfUpdater は lstat+readlink を「symlink 先解決」に使う。用途が異なる。
- **Selected Approach**: FileSystem 用に `lstatCompat(path, buf): Int`（mingw actual は `stat` に委譲 — symlink 概念がないため follow の差が消える）。SelfUpdater 用に `readSymlinkOrNull(path): String?`（mingw actual は null — Windows の self-update 経路は copy 配置になるため symlink 解決は常に「リンクではない」扱いで正しい）。
- **Trade-offs**: junction を symlink として解決しない（FILE_ATTRIBUTE_REPARSE_POINT 検査はしない）— Windows 実機検証のある #531 以降で必要になったら拡張。
- **Follow-up**: なし。

### Decision: LOCK_* 定数は common 定数として kolt が所有
- **Context**: mingw posix に LOCK_* はなく、flock 自体が既に expect。定数の意味は「kolt の flock expect のプロトコル」になっている。
- **Selected Approach**: nativeMain の Flock.kt に `internal const val LOCK_EX = 2 / LOCK_NB = 4 / LOCK_UN = 8` を定義（Linux / darwin の実値と同値なので既存 actual にそのまま渡る）。mingw actual がビットを解釈して `LockFileEx(LOCKFILE_EXCLUSIVE_LOCK or LOCKFILE_FAIL_IMMEDIATELY)` / `UnlockFileEx` にマップ。fd→HANDLE は `_get_osfhandle`。非ブロッキング失敗は `_errno()` 経由で `EWOULDBLOCK` を設定し、ProjectLock の `errno == EWOULDBLOCK` 判定を不変に保つ。
- **Trade-offs**: errno を書く actual はやや不格好だが、R2.2（既存シグネチャ不変）を満たす最小手段。
- **Follow-up**: 解決済み — `EWOULDBLOCK`(=140) / `_errno(): CPointer<IntVar>?` / `_get_osfhandle(Int): Long` / `ERROR_LOCK_VIOLATION` の klib 露出を dump で確認済み（design review 時）。

### Decision: FileWatcher mingw actual は ReadDirectoryChangesW で実装（スタブにしない）
- **Context**: 4 expect のうち最大の actual。実行時検証は #531 まで不可能。
- **Alternatives Considered**:
  1. `Err(InitFailed)` を返す compile-clean スタブ — 最小コストだが issue が RDCW を明記
  2. RDCW + overlapped + `WaitForSingleObject(timeoutMs)` の実装 — KqueueFileWatcher の構造を踏襲
- **Selected Approach**: 2（issue 記載どおり）。`bWatchSubtree=true` が addWatchRecursive を自然にカバーする。
- **Trade-offs**: #531 まで実行検証されないコードがまとまって入る。mingwMain に隔離されており他ターゲットへの影響はゼロ。
- **Follow-up**: #531 の Windows CI で watch 系テストを必ず通すこと（revalidation trigger に記載）。

### Decision: 検証ハーネスを spike/mingw-frontend/ として commit する
- **Context**: R7.1 の検証は `/tmp/mingw-spike/` のヘッダ + def patch に依存。/tmp は揮発性で、レビュー時・将来の再検証で再現できなくなる。
- **Selected Approach**: `spike/bench-scaling/` の前例に従い、`spike/mingw-frontend/` に (a) curl / libarchive ヘッダ取得スクリプト、(b) .def への mingw_x64 追記 patch、(c) 再実行手順 README を置く。.def 本体への commit は #529 の所掌なので patch 形式のまま。
- **Trade-offs**: リポジトリに数十行のスクリプトが増えるのみ。ヘッダ tarball は commit しない（スクリプトで取得）。

### Synthesis 適用結果
- **Generalization**: uname 3 callsite → 1 expect（上記）。型幅修正は `.convert()` / `.toLong()` のイディオムに統一。
- **Build vs Adopt**: すべて Kotlin/Native 同梱の platform klib（platform.windows / platform.posix）で賄う。新規ライブラリ・新規 cinterop なし（#529 非依存）。
- **Simplification**: fopen 対応を削除（klib 実証で非問題と確定）。`setenv` / `realpath` 不在は Process.kt(#528) / 該当 callsite なしのため本スライスでは扱わない。junction の reparse-point 解決は採らない（YAGNI、#531 以降）。

### bootstrap 安全性の確認（design review 時）
- `mingwX64` は v0.12.0（#172）から `VALID_TARGETS` に含まれており、kolt.toml への `[build.targets.mingwX64]` 追加は bootstrap リリース・ローカル installed kolt の parser を通る。schema-break 系の release 順序問題（memory: feedback_selfhost_schema_bootstrap_ordering）は本スライスでは発生しない。

## Risks & Mitigations
- mingw actual の実行時バグは #531 まで検出されない — seam を小さく保ち、posix 側は既存テストで非回帰を担保。Windows 実行検証は #531 の DoD に明示的に委譲（Boundary に記載）。
- `_errno()` / `SYMBOLIC_LINK_FLAG_ALLOW_UNPRIVILEGED_CREATE` / `EWOULDBLOCK` の klib 露出が未確認 — 実装タスク冒頭で dump 確認、なければリテラル + WHY コメント。
- konanc バージョン差で platform klib のシグネチャが変わる可能性 — 検証は kolt.toml が pin する toolchain（spike と同一）で行う。
- スパイクの compile-errors.log は HEAD 時点のもの — 実装中に nativeMain が変わるとエラーセットがずれる。R7.1 は「ファイル集合」で判定するため軽微なずれは吸収できる。

## References
- #518 スパイクコメント（2026-06-11） — エラーカタログと sub-issue 分割の根拠
- #527 — 本スライスの issue
- ADR 0035 — single-target expect/actual + platform source sets の v1 解禁
- `.kiro/steering/kolt-target-model.md` — mingwX64 が v1 サポートセットに含まれる根拠
- memory: reference_konan_klib_symbol_lookup — klib dump-metadata によるシンボル確定手法
- `/tmp/mingw_posix.txt`, `/tmp/mingw_windows.txt` — klib dump キャッシュ（揮発）
