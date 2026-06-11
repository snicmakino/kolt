# Requirements Document

## Project Description (Input)
mingwX64 port: fs / types source layer (issue #527, first slice of #518). Make src/nativeMain frontend-clean for mingwX64 everywhere outside the process-spawn and socket clusters, per the #518 spike catalogue (2026-06-11 comment). Covers: (1) mingwMain leaf source set + [build.targets.mingwX64] in kolt.toml following the darwin pattern; (2) mingwMain actuals for the four existing expects — SelfExe (GetModuleFileNameW), StatMtime (FILETIME), Flock (LockFileEx), FileWatcher (ReadDirectoryChangesW); (3) symlink/readlink/lstat/S_IFLNK call sites (SelfUpdater.kt, Symlink.kt, FileSystem.kt) with junction-or-copy semantics on Windows; (4) uname/utsname call sites (ToolchainManager.kt, InfoCommand.kt) for Windows host detection; (5) flock LOCK_* constants (ProjectLock.kt); (6) type-width noise — 1-arg mkdir, Int/UInt size params on getcwd/write/recv/send, time_t width, fopen/fclose as function pointers. Definition of done: rerunning the spike (kolt build --target=mingwX64 from Linux, using /tmp/mingw-spike/ cinterop header patch) leaves frontend errors only in Process.kt, WatchLoop.kt, UnixSocket.kt, SockaddrUn.kt; new platform divergences live behind expect/actual with no runtime branching in common code; linuxX64 build and full test suite stay green. Scope: source layer only — process spawn, socket IPC, cinterop defs, CI are separate slices (#528-#532).

## Introduction

kolt 自身を Linux から `kolt build --target=mingwX64` でクロスコンパイルしたとき、#518 スパイク（2026-06-11 コメント）が分類した 95 件のフロントエンドエラーのうち、process-spawn クラスタと socket クラスタを除くすべてを解消する。プラットフォーム差異は既存の linuxMain / darwinMain パターン（ADR 0035 の single-target expect/actual モデル）に従い `mingwMain` leaf source set に隔離する。本スライスの成果物はコンパイラフロントエンドを通過するソースレイヤーであり、Windows 実機での実行時動作の検証は後続スライス（#531 の Windows CI）が担う。

## Boundary Context

- **In scope**: `mingwMain` leaf source set の配線、既存 4 expect の mingwX64 actual、symlink / host 検出 / ファイルロック / 型幅クラスタの expect/actual 化、linuxX64・macOS の挙動非回帰。
- **Out of scope**: Process.kt / WatchLoop.kt の process spawn 移植（#528）、UnixSocket.kt / SockaddrUn.kt の socket IPC 移植（#530）、cinterop .def の mingw_x64 branch と依存ライブラリ調達（#529）、Windows CI・release artifact・installer（#531）、ドキュメント（#532）、Windows 実機での実行時動作検証。
- **Adjacent expectations**: mingwX64 フロントエンド検証は `/tmp/mingw-spike/` の cinterop ヘッダパッチ（curl / libarchive ヘッダ抽出 + def 編集）を前提に行う — cinterop の本対応は #529 が所有する。mingwX64 actual の実行時正しさの検証は #531 の Windows CI が所有する。

## Requirements

### Requirement 1: mingwX64 leaf source set の配線

**Objective:** kolt メンテナとして、mingwX64 向けプラットフォーム固有コードを置く leaf source set が darwin と同じパターンで配線されていてほしい。それにより以降の mingwX64 移植作業がすべて確立済みの expect/actual 機構に乗る。

#### Acceptance Criteria

1. When `kolt build --target=mingwX64` を実行したとき, the kolt build shall `mingwMain` leaf source set を共通ソースとともにコンパイル対象に含める。
2. When `--target=mingwX64` 以外のターゲットでビルドしたとき, the kolt build shall `mingwMain` 配下のソースをコンパイル対象に含めない。

### Requirement 2: 既存 expect 宣言の mingwX64 actual

**Objective:** kolt メンテナとして、linuxMain / darwinMain が actual を提供している既存の expect 宣言（自己実行パス解決、stat mtime 取得、ファイルロック、ファイル監視）に mingwX64 の actual もあってほしい。それにより mingwX64 コンパイルが actual 欠落で失敗しない。

#### Acceptance Criteria

1. When mingwX64 向けにコンパイルしたとき, the kolt build shall `readSelfExe` / `statMtimeSeconds` / `flock` / `createFileWatcher` / `watchLimitHint` の全 expect を mingwMain の actual で解決する。
2. The mingwX64 actuals shall 各 expect の既存シグネチャ（kotlin-result の `Result` 型を含む）を変更せずに実装する。

### Requirement 3: symlink / self-update クラスタのプラットフォーム分離

**Objective:** kolt メンテナとして、SelfUpdater.kt・Symlink.kt・FileSystem.kt が直接呼んでいる POSIX symlink 系 API（symlink / readlink / lstat / S_IFLNK）をプラットフォーム抽象の背後に移してほしい。それにより symlink 概念が異なる Windows でも同じ共通コードがコンパイルできる。

#### Acceptance Criteria

1. When mingwX64 向けにコンパイルしたとき, the kolt build shall SelfUpdater.kt・Symlink.kt・FileSystem.kt でフロントエンドエラーを発生させない。
2. The mingwX64 実装 shall シンボリックリンク作成要求に対して junction または copy 相当のセマンティクス（リンク先の内容が同パスで解決できる状態）を提供する。
3. While linuxX64 / macOS 向けにビルドしている間, the kolt binary shall 既存の symlink / self-update 挙動（アトミックな symlink 置換を含む）を変更しない。

### Requirement 4: host 検出のプラットフォーム分離

**Objective:** kolt メンテナとして、ToolchainManager.kt・InfoCommand.kt が直接呼んでいる uname / utsname をプラットフォーム抽象の背後に移してほしい。それにより Windows host でもツールチェーン選択と `kolt info` 表示が成立する。

#### Acceptance Criteria

1. When mingwX64 向けにコンパイルしたとき, the kolt build shall ToolchainManager.kt・InfoCommand.kt でフロントエンドエラーを発生させない。
2. The mingwX64 の host 検出 shall Windows / x86_64 に相当する OS 名・アーキテクチャ識別子を返す。
3. While linuxX64 / macOS 向けにビルドしている間, the kolt binary shall 既存の host 検出結果（konanc 配布物の選択と `kolt info` の表示）を変更しない。

### Requirement 5: ファイルロック定数の抽象化

**Objective:** kolt メンテナとして、ProjectLock.kt が import している LOCK_EX / LOCK_NB / LOCK_UN 定数をプラットフォーム抽象に含めてほしい。それにより既に expect 化済みの `flock` 関数と合わせてロック機構全体が mingwX64 でコンパイルできる。

#### Acceptance Criteria

1. When mingwX64 向けにコンパイルしたとき, the kolt build shall ProjectLock.kt でフロントエンドエラーを発生させない。
2. While linuxX64 / macOS 向けにビルドしている間, the kolt binary shall 既存の排他ロック挙動（多重起動時の非ブロッキング検出を含む）を変更しない。

### Requirement 6: 型幅・シグネチャ差異の解消

**Objective:** kolt メンテナとして、mingw の posix バインディングと linux のそれとの型幅・シグネチャ差（1 引数 mkdir、getcwd / write / recv / send のサイズ引数幅、time_t 幅、関数ポインタとして公開される fopen / fclose）に起因するフロントエンドエラーを解消してほしい。それにより共通コードが両プラットフォームの型に適合する。

#### Acceptance Criteria

1. When mingwX64 向けにコンパイルしたとき, the kolt build shall Process.kt・WatchLoop.kt・UnixSocket.kt・SockaddrUn.kt 以外のファイルで型幅・シグネチャ差異起因のフロントエンドエラーを発生させない。
2. While linuxX64 / macOS 向けにビルドしている間, the kolt build shall 型適合の変更によるコンパイルエラー・挙動変化を生じさせない。

### Requirement 7: 全体検証と回帰防止

**Objective:** kolt メンテナとして、本スライス完了をスパイクと同一手順の再実行で機械的に判定でき、かつ出荷済みプラットフォームに回帰がないことを確認したい。

#### Acceptance Criteria

1. When Linux 上で `/tmp/mingw-spike/` の cinterop ヘッダパッチを適用して `kolt build --target=mingwX64` を再実行したとき, the kotlin frontend shall Process.kt・WatchLoop.kt・UnixSocket.kt・SockaddrUn.kt の 4 ファイル以外でエラーを報告しない。
2. When linuxX64 向けに `kolt build` と `kolt test` を実行したとき, the kolt build shall 全テストを成功させる。
3. The kolt common code shall プラットフォーム差異を expect/actual のみで表現し、実行時の OS 分岐を含まない。
