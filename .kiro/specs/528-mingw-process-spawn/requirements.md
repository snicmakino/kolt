# Requirements Document

## Project Description (Input)
mingwX64 port: process spawn / detach layer (issue #528, second slice of #518). Port the process-management cluster so Process.kt and WatchLoop.kt are frontend-clean for mingwX64, building on the #527 mingwMain leaf-set scaffolding. Covers: (1) Process.kt — fork/execvp/waitpid/setenv spawn+wait and the double-fork detach for daemon launch; Windows shape is CreateProcessW for spawn+wait, DETACHED_PROCESS (+ CREATE_NEW_PROCESS_GROUP) for daemon launch (double-fork has no analogue), child env via the CreateProcessW environment block rather than setenv. (2) WatchLoop.kt — setpgid/kill/WNOHANG process-group control; the kill-process-group maps to a Job object or TerminateProcess on the child tree. Spawn/wait/kill/detach go behind expect/actual seams with mingwX64 actuals that compile. Spike error catalogue (#518, 2026-06-11): Process.kt 15 errors (fork waitpid setpgid setsid kill WNOHANG SIGKILL setenv popen/pclose), WatchLoop.kt 14 errors (fork setpgid kill waitpid WNOHANG SIGKILL). Definition of done: spawn/wait/kill/detach behind expect/actual; mingwX64 actuals compile; frontend errors in Process.kt and WatchLoop.kt gone from the spike rerun (kolt build --target=mingwX64 from Linux using spike/mingw-frontend/ harness); linuxX64 behavior unchanged — full test suite green and daemon launch detach still works verified by positive AND negative canary (positive-only would mask subprocess-fallback regressions). Scope: process layer only — depends on #527 (merged) for mingwMain leaf scaffolding; cinterop defs (#529), socket IPC (#530), Windows CI/release (#531), docs (#532) are separate slices. Runtime verification of mingwX64 actuals is owned by #531's Windows CI; this slice delivers compile-clean source plus linuxX64 non-regression.

## Introduction

kolt 自身を Linux から `kolt build --target=mingwX64` でクロスコンパイルしたとき、#518 スパイクカタログ（2026-06-11 コメント）の process-spawn クラスタ — Process.kt の 15 件と WatchLoop.kt の 14 件 — のフロントエンドエラーを解消する。#527 で確立した mingwMain leaf source set と single-target expect/actual パターン（ADR 0035）に従い、プロセス管理プリミティブ（spawn / wait / kill / detach）をプラットフォーム seam の背後に移す。本スライスの成果物はコンパイラフロントエンドを通過するソースレイヤーと linuxX64 の挙動非回帰であり、mingwX64 actual の Windows 実機での実行時検証は後続スライス（#531 の Windows CI）が担う。

## Boundary Context

- **In scope**: Process.kt（同期 spawn+wait、出力抑制実行、出力キャプチャ、daemon detach 起動）と WatchLoop.kt（プロセスグループ生成・停止・非ブロッキング終了検知）の expect/actual seam 化、コンパイルが成立する mingwX64 actual、linuxX64 / macOS の挙動非回帰。
- **Out of scope**: UnixSocket.kt / SockaddrUn.kt の socket IPC 移植（#530）、cinterop .def の mingw branch と依存ライブラリ調達（#529）、Windows CI・release artifact（#531）、ドキュメント（#532）、mingwX64 actual の Windows 実機での実行時動作検証。
- **Adjacent expectations**: 本スライスは #527（merged）の mingwMain leaf scaffolding を前提とする。mingwX64 フロントエンド検証は `spike/mingw-frontend/` ハーネス（throwaway .def patch + ヘッダ取得スクリプト）を前提に行う — cinterop の本対応は #529 が所有する。mingwX64 actual の実行時正しさの検証は #531 の Windows CI が所有する。

## Requirements

### Requirement 1: 同期プロセス実行のプラットフォーム分離

**Objective:** kolt メンテナとして、Process.kt の同期サブプロセス実行（終了コード取得、出力抑制、出力キャプチャ）が直接呼んでいる POSIX プロセス API（fork / execvp / waitpid / setenv / popen / pclose）をプラットフォーム抽象の背後に移してほしい。それにより kotlinc・java 等の外部ツール起動が mingwX64 でもコンパイルできる。

#### Acceptance Criteria

1. When mingwX64 向けにコンパイルしたとき, the kolt build shall Process.kt の同期実行経路（`executeCommand` / `executeCommandQuiet` / `executeAndCapture`）でフロントエンドエラーを発生させない。
2. The プロセス抽象 shall 既存の公開シグネチャ（kotlin-result の `Result` 型と `ProcessError` ADT を含む）を呼び出し側の変更なしに保つ。
3. The mingwX64 actual shall 追加環境変数を起動した子プロセスのみに適用し、kolt 自身および後続の子プロセスの環境を変更しないセマンティクスを提供する。
4. While linuxX64 / macOS 向けにビルドしている間, the kolt binary shall 既存の同期実行挙動（終了コードの伝播、シグナルによる終了の区別、子プロセス限定の環境変数注入、出力抑制・キャプチャ）を変更しない。

### Requirement 2: daemon detach 起動のプラットフォーム分離

**Objective:** kolt メンテナとして、daemon 起動に使う double-fork detach（`spawnDetached`）をプラットフォーム抽象の背後に移してほしい。それにより detach の実現機構が異なる Windows でも daemon 起動が表現できる。

#### Acceptance Criteria

1. When mingwX64 向けにコンパイルしたとき, the kolt build shall daemon detach 起動経路でフロントエンドエラーを発生させない。
2. The mingwX64 detach 実装 shall 起動された daemon プロセスが kolt CLI の終了後も実行を継続する detach セマンティクスを提供する。
3. When ログパスを指定して detach 起動したとき, the detach 実装 shall daemon の標準出力・標準エラーを当該ログファイルへ向ける。
4. While linuxX64 / macOS 向けにビルドしている間, the kolt binary shall 既存の daemon detach 起動挙動（detach 完了と起動成功を区別し、起動確認は呼び出し側のソケットポーリングに委ねる契約を含む）を変更しない。

### Requirement 3: watch 実行のプロセスグループ制御のプラットフォーム分離

**Objective:** kolt メンテナとして、WatchLoop.kt の `kolt run --watch` 再起動制御が直接呼んでいる POSIX API（setpgid / kill / waitpid の WNOHANG）をプラットフォーム抽象の背後に移してほしい。それによりアプリの起動・停止・終了検知が mingwX64 でもコンパイルできる。

#### Acceptance Criteria

1. When mingwX64 向けにコンパイルしたとき, the kolt build shall WatchLoop.kt でフロントエンドエラーを発生させない。
2. The mingwX64 のプロセス停止実装 shall 監視対象アプリとその子孫プロセスを終了させるセマンティクスを提供する。
3. The mingwX64 の終了検知実装 shall watch ループをブロックせずに監視対象アプリの終了を検知できる。
4. While linuxX64 / macOS 向けにビルドしている間, the kolt binary shall 既存の watch 挙動（graceful 停止から強制終了へのエスカレーションを含む）を変更しない。

### Requirement 4: 全体検証と回帰防止

**Objective:** kolt メンテナとして、本スライス完了をスパイクと同一手順の再実行で機械的に判定でき、かつ出荷済みプラットフォームに回帰がないことを確認したい。

#### Acceptance Criteria

1. When Linux 上で `spike/mingw-frontend/` ハーネスを適用して `kolt build --target=mingwX64` を再実行したとき, the kotlin frontend shall UnixSocket.kt・SockaddrUn.kt の 2 ファイル以外でエラーを報告しない。
2. When linuxX64 向けに `kolt build` と `kolt test` を実行したとき, the kolt build shall 全テストを成功させる。
3. When linuxX64 の self-host ビルドを実行したとき, the kolt CI shall daemon 経路への到達を確認する positive canary と subprocess fallback の不在を確認する negative canary の両方を成功させる。
4. The kolt common code shall プラットフォーム差異を expect/actual のみで表現し、実行時の OS 分岐を含まない。
