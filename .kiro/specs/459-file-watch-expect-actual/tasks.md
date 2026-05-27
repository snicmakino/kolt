# Implementation Plan

- [ ] 1. Foundation: 共通 watch seam を導入しループを張り替える（非分割のまま build green）
- [x] 1.1 中立 seam 型とインターフェースを common に新設し、inotify 委譲アダプタとファクトリを置く
  - common に `interface FileWatcher`、`WatchEvent`（wd / name / isCreate / isDirectory）、`sealed WatchError`、`EXCLUDED_DIRS` を定義する（`EXCLUDED_DIRS` は `Inotify.kt` の定義から移設）。
  - inotify を委譲する `InotifyFileWatcher`（`InotifyEvent(wd,mask,name)` → `WatchEvent(wd,name, isCreate=mask and IN_CREATE, isDirectory=mask and IN_ISDIR)`、`InotifyError` → `WatchError` の 1:1 写像）と、非 expect の `createFileWatcher()` / `watchLimitHint()` を common に置く（この段階ではすべて nativeMain に留め、split は有効化しない）。
  - `addWatch(path)` はマスク引数を取らず、アダプタ内部で `DEFAULT_WATCH_MASK` を適用する。
  - 観測可能な完了条件: `kolt build` / `kolt test` が非分割（MP フラグなし）のまま green で、seam 型と委譲ファクトリが存在する。
  - _Requirements: 1.1, 1.3, 3.1_

- [x] 1.2 WatchLoop を seam へ張り替え、inotify 結合をループから除去する
  - `InotifyWatcher`/`InotifyEvent`/`InotifyError` 参照を `FileWatcher`/`WatchEvent`/`WatchError` に置換し、`createFileWatcher()` 経由で生成する。
  - `autoAddNewDirs` のマスク判定（`IN_CREATE`/`IN_ISDIR`）を `event.isCreate` / `event.isDirectory` に置換し、`platform.linux.IN_*` import を削除する。
  - `reportWatchError` の上限超過ヒントを `watchLimitHint()` 経由にし、汎用エラー文言の "inotify…" を "file watch…" に変更する。
  - 観測可能な完了条件: `WatchLoop.kt` が `platform.linux` シンボルを一切参照せず、`kolt build`/`kolt test` が green、`--watch` が `.kt` 変更で rebuild する。
  - _Requirements: 1.1, 1.2, 1.3, 2.3, 3.2_

- [x] 1.3 委譲アダプタのマスク→bool 写像とループの event 型をテストで固定する
  - linux アダプタで tmp dir を `addWatchRecursive`、サブディレクトリ作成を poll し `isCreate && isDirectory && name` を検証する新規ユニットテストを追加する（写像の唯一の新規ロジックを catch）。
  - 既存 `WatchLoopTest.HasKoltTomlEventTest` の `InotifyEvent(wd,mask,name)` を `WatchEvent(wd,name,isCreate=false,isDirectory=false)` に置換し、アサーションは不変に保つ。
  - 観測可能な完了条件: 新規アダプタテストと更新後 `WatchLoopTest` を含め `kolt test` が green。
  - _Requirements: 2.3, 3.2_

- [ ] 2. Core: per-target split を有効化する（Linux actual + kolt.toml）
- [x] 2.1 inotify とアダプタを Linux leaf へ移し、ファクトリを expect/actual 化、kolt.toml に leaf を宣言する
  - `Inotify.kt`（`InotifyWatcher`/`InotifyEvent`/`InotifyError`/`DEFAULT_WATCH_MASK`）と `InotifyFileWatcher` を `src/linuxMain/kotlin/kolt/infra` へ移動する。唯一の編集は `EXCLUDED_DIRS` 定義除去（common へ移設済み、同 package のため import 追加不要）で `InotifyWatcher` 本体は無変更とする。
  - common の `createFileWatcher()` / `watchLimitHint()` を `expect fun` に変え、Linux `actual fun`（sysctl ヒント）を leaf に置く。
  - `kolt.toml` に `[build.targets.linuxX64]` / `[build.targets.linuxArm64]` → `src/linuxMain/kotlin`、`[build.targets.macosArm64]` / `[build.targets.macosX64]` → `src/darwinMain/kotlin` を追加し、空の `src/darwinMain/kotlin` を作成する。`[build] sources = ["src/nativeMain/kotlin"]` は維持する。
  - 観測可能な完了条件: split が有効化され `-Xmulti-platform` が付与された状態で `kolt build`（linuxX64）が green、生成 `kolt.kexe` が起動し、`InotifyTest` が無変更で pass、`kolt test` が green。
  - _Requirements: 1.1, 1.3, 2.1, 2.2, 2.3, 3.1, 3.3, 5.1, 5.2, 5.3_
  - _Boundary: linux leaf, kolt.toml_

- [ ] 3. Core: macOS kqueue actual を記述する（当ホストでは未コンパイル）
- [x] 3.1 kqueue による macOS FileWatcher actual を `src/darwinMain` に実装する
  - `actual fun createFileWatcher()`（`kqueue()`）/ `actual fun watchLimitHint()`（ulimit ヒント）と kqueue watcher を実装する: dir は `O_EVTONLY|O_DIRECTORY`、レギュラーファイルは `O_EVTONLY` で開き `EVFILT_VNODE`（`NOTE_WRITE|NOTE_DELETE|NOTE_RENAME|NOTE_EXTEND`）を登録する。
  - `addWatch(path)`（非再帰、"." 用）は dir-fd に加え直下レギュラーファイルの file-fd も登録し、`addWatchRecursive(dir)` は `EXCLUDED_DIRS` 除外で walk して各 dir-fd + 配下ファイル fd を登録する。
  - `pollEvents(timeoutMs)` は `kevent` をタイムアウト付きで呼び、dir の NOTE_WRITE で再スキャン差分を取り、**追加** name を `isCreate=true`・**削除/改名で消えた** name を `isCreate=false` で emit（inotify の IN_DELETE/IN_MOVED 相当）、file の NOTE_WRITE は親 dir の wd + basename で emit する。ループへ露出する `WatchEvent.wd` は常に dir の wd とする（file id を漏らさない）。fd 上限超過は `WatchError.WatchLimitExceeded` に写像する。
  - 観測可能な完了条件: darwin actual ソースが seam 全面を実装し、削除/改名 emit・親 dir wd 不変条件・"." 直下 kolt.toml の file-fd 登録がコードに存在しレビュー済み。実コンパイル/動作検証は #82 macOS CI に委ねる。
  - _Requirements: 2.1, 2.2, 2.3, 4.1, 4.2, 4.3, 6.2_
  - _Boundary: darwin leaf_
  - _Depends: 2.1_

- [ ] 4. Validation: self-host build/test・CI 配線・watch スモークを確認する
- [x] 4.1 split 有効化後の linux green と watch 等価性、CI 互換性を検証する
  - linuxX64 で `kolt build` + `kolt test` を実行し、split 有効（MP フラグ付与）で green を確認する。
  - `--watch` スモーク: 監視下の `.kt` 変更で rebuild、`kolt.toml` 変更で reload、`.kt` 削除で rebuild が起きること（Linux 挙動の維持）を確認する。
  - リポジトリと `.github/workflows/` を grep し、`src/nativeMain` のハードコード前提がないこと、`release.yml` の linuxArm64 `sed` 後に linuxMain leaf が拾われること、`unit-tests.yml` のジョブが leaf split で壊れないことを確認する。
  - 観測可能な完了条件: linuxX64 の build+test が green、watch スモーク（変更/削除/.toml）が従来通り、CI 経路が leaf split で破綻しない。
  - _Requirements: 3.2, 3.3, 5.3, 6.1_
  - _Depends: 2.1_

## Implementation Notes
- 検証は `./build/debug/kolt.kexe build` / `./build/debug/kolt.kexe test` を使う。PATH の `kolt` は 0.19.3 で per-target schema 非対応。
- 新規/変更 `.kt` は commit 前に `scripts/fmt.sh`（引数なし）で整形すること。pre-commit hook が installed kolt の `kolt fmt --check` で未整形を弾く（task 1.1 で FileWatcherLinux.kt が一度弾かれた）。
- task 1.2 carryover: common `reportWatchError` (WatchLoop.kt:108) の "inotify watch limit exceeded" プレフィックスは macOS でも走るため、task 3.1 で "file watch limit exceeded" に汎用化する（R4.3。hint は既に `watchLimitHint()` で platform 別）。
- task 3.1 → #82 macOS CI carryover (当 Linux ホストでコンパイル不可、レビューで検出): (1) `FileWatcherDarwin.kt` の複数関数（registerFile/releaseFile/registerDir/registerDirChildren/addWatch/addWatchRecursive/addWatchSubdirs/diffDirectory）に function-level `@OptIn(ExperimentalForeignApi::class)` が欠落（platform.posix.close 等を呼ぶ。CLAUDE.md 必須）。(2) dir fd を `O_EVTONLY` のみで open、design §266/§270 は `O_EVTONLY|O_DIRECTORY`（機能的には無害だが #82 で揃える）。
- task 4.1 検証結果: linuxX64 `kolt build`+`kolt test`(2431) green / watch スモーク(modify→1,add→2,delete→3 rebuild,SIGINT clean exit) 従来通り / docs 以外に `src/nativeMain` ハードコード無し(移動した Inotify.kt は docs 参照なし) / release.yml の `sed s/linuxX64/linuxArm64/` は scalar target 行のみ置換で `[build.targets.linuxArm64]` leaf を拾う(split OK)。
- **MERGE BLOCKER (CI bootstrap, #459 のコードでは解決不可)**: `unit-tests.yml` の `KOLT_BOOTSTRAP_TAG=v0.20.0` と最新 release v0.21.0(2026-05-25) はいずれも #458(cb05a8b, 05-26 マージ) の per-target **選択**(SourceSets.effectiveSourceDirs / MP フラグ配線)を含まない。published release が一つも leaf 選択をサポートしないため、split 化した kolt.toml を bootstrap kolt がビルドできず unit-tests.yml / release.yml が red になる。解決順序: (1) #458 を含む main から新 release(例 0.22.0)を発行 → (2) `unit-tests.yml` の `KOLT_BOOTSTRAP_TAG` をその release に bump → (3) #459 を merge。これは release 運用の依存であり #459 ブランチ内では直せない。
- PR #465 review fixes (2026-05-27, 当ホスト未コンパイルだがコードレビューで修正): (1) 🔴 `registerDir` をパス冪等化 — 新規 dir を diffDirectory と common の autoAddNewDirs が二重 registerDir して fd リーク + イベント二重 emit するバグを修正（inotify の wd dedup と等価性回復）。(2) 🟡 `releaseDir` を再帰化 — 子孫 dir/file fd も close（inotify の subtree wd 自動失効と等価、深いツリー削除での fd リーク防止）。
- 可視性: seam 型（FileWatcher/WatchEvent/WatchError/EXCLUDED_DIRS/createFileWatcher/watchLimitHint）を `internal` に絞った。nativeTest は friend-paths で internal を参照可（WatchKind 等の既存 internal も test 利用済み）。
- #82 残carryover（コンパイル時対応・縮小版）: (1) `FileWatcherDarwin.kt` の foreign-API 関数群に function-level `@OptIn(ExperimentalForeignApi::class)` 追加、(2) dir fd を `O_EVTONLY|O_DIRECTORY` で open、(3) 任意: dir path→wd の逆引き map で `wdForDirPath` の O(n) を解消。MERGE BLOCKER は v0.22.1（daemon regression #470 修正・#458 入り）への bootstrap bump 済みで解消。
