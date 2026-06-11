# Implementation Plan — 527-mingw-fs-types

- [ ] 1. Foundation: 検証ハーネスと mingwX64 leaf 配線
- [x] 1.1 mingwX64 フロントエンド検証ハーネスを整備する
  - スパイクの /tmp 成果物を `spike/mingw-frontend/`（ヘッダ取得スクリプト・.def への mingw_x64 追記 patch・再実行手順 README）として永続化する
  - ハーネス一式（ヘッダ取得 → patch 適用 → `kolt build --target=mingwX64` → patch revert）を実行し、#518 スパイクと同等のエラーセットが再現することをベースラインとして記録する
  - 完了条件: クリーンな作業ツリーから README のコマンド列だけで mingwX64 フロントエンド検証が再現でき、ベースラインのエラーファイル集合が記録されている
  - _Requirements: 7.1_
- [x] 1.2 mingwX64 ビルドに mingwMain leaf source set を配線する
  - kolt.toml に darwin パターンに従う mingwX64 ターゲット節を追加する（test_sources なし）
  - 空の mingwMain leaf で mingwX64 ビルドが走るかを最初に確認し、空ディレクトリを許容しない場合は最小 actual 1 件（watchLimitHint）を本タスクで先行追加してよい（その場合 6.3 のスコープから除外する）
  - 完了条件: linuxX64 の `kolt build` / `kolt test` が green のまま（leaf が他ターゲットに混入しない）、かつハーネス再実行が 1.1 で記録した leaf 配線前ベースラインと同等のエラーセットで成功する
  - _Requirements: 1.1, 1.2_

- [ ] 2. fs 操作のプラットフォーム seam（PlatformFs）
- [x] 2.1 PlatformFs の expect 契約と posix 側 actual をテストファーストで実装する
  - design の Service Interface どおり 5 操作（mkdir 互換 / lstat 互換 / symlink 先解決 / symlink-or-copy 作成 / 置換 rename）の expect を宣言し、linuxMain / darwinMain の actual を現行 common コードの直呼びから移植する
  - 先に linux 単体テストを書く: dangling symlink で lstat 互換が成功する / symlink 先解決が target を返し通常ファイルで null を返す / linux では実 symlink が作られる（copy にならない）/ 宛先が存在しても置換 rename が成功する（design Testing Strategy の固有リグレッション 4 件）
  - darwinMain actual は現行直呼びコードの逐語移植であることをレビューで確認する（macOS 実行検証は既存 CI の所掌）
  - 完了条件: 新規 PlatformFsTest が green、posix actual の挙動が既存直呼びと同一（移植であって書き換えでない）
  - _Requirements: 3.1, 3.3_
- [x] 2.2 common コードの fs 直呼びを PlatformFs seam に乗り換える
  - FileSystem の mkdir / lstat、Symlink のアトミック置換フロー、SelfUpdater の symlink 先解決を seam 経由に置換する（tmp 作成 → 置換 → 失敗時 unlink の共通フローは common に残す）
  - 完了条件: 既存フルスイートが green、nativeMain に symlink / readlink / lstat / S_IFLNK / 2 引数 mkdir の直接参照が grep で残らない
  - _Requirements: 3.1, 3.3, 6.1_
- [x] 2.3 process-liveness seam（kill 列挙漏れの補完）
  - design 追記の `isProcessDead(pid): Boolean` expect を宣言し、linux/darwin actual を現行 SelfUpdater の `kill(pid, 0)` + `ESRCH` ロジックから移植、SelfUpdater の `isProcessDead` 私製実装を seam 利用に置換、mingw actual（`OpenProcess` ベース、コンパイル成立優先）を追加する
  - テストファースト: linux で「存在しない pid は dead=true」「自プロセス pid は dead=false（生存）」（design の保守的セマンティクスを固定）
  - 完了条件: フルスイート green、nativeMain に `kill` の直接参照が残らない、ハーネス再実行で SelfUpdater.kt の `kill` 起因フロントエンドエラーが消える（SelfUpdater.kt 残エラーは uname クラスタ=task 3 のみ）
  - _Requirements: 3.1, 7.1_
  - _Boundary: process-liveness seam（nativeMain/linuxMain/darwinMain/mingwMain + SelfUpdater 改修）_

- [x] 3. host 検出のプラットフォーム seam（HostUname）
  - sysname / machine の組を返す expect を宣言し、linux / darwin actual を現行 utsname 呼びから移植、SelfUpdater / ToolchainManager / InfoCommand の 3 callsite を乗り換える（uname 失敗時の callsite 別フォールバック挙動は不変に保つ）
  - konanc ホスト OS マッピングに Windows ケースを追加する
  - テストファースト: linux で sysname == "Linux" かつ machine 非空 / Windows 入力のマッピングが "windows" を返す
  - darwinMain actual は現行直呼びコードの逐語移植であることをレビューで確認する（macOS 実行検証は既存 CI の所掌）
  - 完了条件: 新規テスト含めフルスイートが green、nativeMain から uname / utsname の直接参照が消える
  - _Requirements: 4.1, 4.2, 4.3_

- [x] 4. (P) ファイルロックプロトコルの common 化
  - LOCK_EX / LOCK_NB / LOCK_UN を kolt 所有の common 定数（Linux/BSD と同値）として定義し、ProjectLock の platform.posix 定数 import を外す
  - 完了条件: 既存 ProjectLock テストが green（多重起動の非ブロッキング検出を含む）で、ロック判定ロジックに変更のない diff であること
  - _Requirements: 5.1, 5.2_
  - _Boundary: Flock protocol_

- [ ] 5. 型幅・シグネチャ差異の callsite 適合
  - getcwd / write のサイズ引数と st_size 消費箇所を `.convert()` / `.toLong()` イディオムに統一する（FileSystem / InitCommand / InfoCommand / Uploader）
  - 完了条件: linuxX64 フルスイートが green、ハーネス再実行で対象ファイルの型幅起因エラーが消えている
  - _Requirements: 6.1, 6.2_

- [ ] 6. mingwMain actuals
- [ ] 6.1 (P) 小型 actual 群（自己実行パス / mtime / host 識別 / fs 操作）
  - readSelfExe は GetModuleFileNameW（バッファ拡大リトライ付き）、statMtimeSeconds は st_mtime、hostUname は ("Windows", "x86_64") 固定、PlatformFs 5 操作は design の実装方針（CreateSymbolicLinkW → CopyFileW フォールバック、MoveFileExW 置換、lstat → stat 委譲、symlink 先解決は null）に従う
  - 既存 expect のシグネチャ・エラー型は変更しない
  - 完了条件: ハーネス再実行で、readSelfExe / statMtimeSeconds / hostUname / PlatformFs の各 expect に対する actual 欠落エラーが消える（対象ファイルの残エラー 0 の判定は task 7 が所有）
  - _Requirements: 2.1, 2.2, 3.2, 4.2_
  - _Boundary: mingwMain infra（SelfExe / StatMtime / HostUname / PlatformFs）_
  - _Depends: 2.1, 3_
- [ ] 6.2 (P) ファイルロック actual
  - fd を OS ハンドルに変換し LockFileEx / UnlockFileEx へマップ、ロック競合時は errno に EWOULDBLOCK を設定して呼び出し側の非ブロッキング判定を不変に保つ
  - 完了条件: ハーネス再実行で ProjectLock のフロントエンドエラーが 0 になる
  - _Requirements: 2.1, 2.2, 5.1_
  - _Boundary: mingwMain Flock_
  - _Depends: 4_
- [ ] 6.3 (P) ファイル監視 actual（ReadDirectoryChangesW）
  - design のイベントマッピング表（FILE_ACTION_* → WatchEvent、isDirectory は属性判定、bWatchSubtree による再帰カバー）に従い、Kqueue 実装の構造（wd 採番・パス対応表）を踏襲する
  - watchLimitHint は Windows 向け文言にする（1.2 で先行追加済みの場合は本タスクから除外）
  - 完了条件: ハーネス再実行で FileWatcher expect の actual 欠落エラーが消える（WatchLoop.kt 自体のエラーは #528 スコープで残ってよい）
  - _Requirements: 2.1, 2.2_
  - _Boundary: mingwMain FileWatcherMingw_

- [ ] 7. 最終検証
  - ハーネス再実行でフロントエンドエラーのファイル集合が {Process.kt, WatchLoop.kt, UnixSocket.kt, SockaddrUn.kt} の部分集合であることを確認し、残エラー件数を記録する
  - linuxX64 で `kolt build` と `kolt test` を実行しフルスイートが green
  - レビューチェック: common / linuxMain / darwinMain に platform.windows の import がない、common に実行時 OS 分岐がない（grep + 目視）
  - 完了条件: 上記 3 点がすべて満たされ、検証結果（エラーファイル集合と件数）が spec 配下に記録される
  - _Requirements: 7.1, 7.2, 7.3, 1.1_

## Implementation Notes
- 1.2: `watchLimitHint` mingw actual lives in `src/mingwMain/kotlin/kolt/infra/WatchLimitHintMingw.kt` (not design's `FileWatcherMingw.kt`). Task 6.3 owns only `createFileWatcher` and must NOT redeclare `watchLimitHint`.
- Harness gating gotcha: `kolt build --target=mingwX64` (and `./build/debug/kolt.kexe`) exits 0 even when konanc frontend fails (#526 swallow-failure). NEVER gate on exit code — grep the konanc `error:` lines / file set from the build output instead.
- Path drift in design.md: it sometimes writes `kolt/toolchain/ToolchainManager.kt`; the real path is `kolt/tool/ToolchainManager.kt`. Also `SelfUpdater.kt` is under `kolt/selfupdate/`, `Uploader.kt` under `kolt/infra/`.
- Use `./build/debug/kolt.kexe` (0.26.0, supports `--target`) for mingw builds; installed `/home/makino/.local/bin/kolt` is 0.23.0.
