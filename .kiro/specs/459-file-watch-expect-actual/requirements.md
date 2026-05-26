# Requirements Document

## Introduction

kolt 自身のファイル監視レイヤー（`Inotify.kt` / `WatchLoop.kt`）は `platform.linux.*` の inotify シンボルを直接使うため、macOS ターゲット向けにコンパイルできない。本機能はこのレイヤーを「共通の `expect` seam + Linux `actual`（inotify）+ macOS `actual`」に分割し、kolt が macOS ターゲット向けにコンパイルできる土台を作る。#82（macOS support）の一部であり、完了済みの #458（per-target source sets, ADR 0035）が提供する seam（`SourceSets`, `-Xmulti-platform` gating）を最初に利用する。

macOS の watch 機構（kqueue か FSEvents か）は design フェーズで決定する。kolt 自身を含む全コードはこの Linux 開発ホストでビルドされるため、macOS `actual` のコンパイル検証はできない。よって本機能の完了は「Linux ビルド/テストが green のまま + macOS `actual` を記述・レビュー済み」とする。

## Boundary Context

- **In scope**: watch レイヤーの expect/actual 分割、共通 watch ループロジックの common 化、Linux inotify `actual`、macOS `actual` の記述、kolt 自身のソースツリーと `kolt.toml` の common + per-target leaf 再編、両プラットフォームでの再帰 watch と除外の維持。
- **Out of scope**: watch セマンティクスや debounce/poll ループの形の変更、per-target `test_sources` / `dependencies` / `cinterop`（ADR 0035 §5 で deferred）、macOS CI の整備、この Linux ホスト上での macOS コンパイル検証。
- **Adjacent expectations**: #458 / ADR 0035 が提供する `effectiveSourceDirs` と `-Xmulti-platform` gating を前提とする（本機能はそれを変更しない）。macOS `actual` の実コンパイル検証は #82 の macOS CI が後続で担う。

## Requirements

### Requirement 1: 共通 watch seam

**Objective:** kolt メンテナとして、ファイル監視機能をプラットフォーム中立な `expect` seam として common ソースセットに置きたい。そうすれば同一の watch ループロジックがどのターゲットでもコンパイルできる。

#### Acceptance Criteria

1. The file-watching layer shall expose ファイル監視機能を common ソースセット内のプラットフォーム中立な seam として、OS 固有の watch シンボル（`inotify_*` 等）を含めずに公開する。
2. Where デバウンス・ポーリング・サブディレクトリ自動追加・除外フィルタを含む watch ループロジックが動く場合, the file-watching layer shall そのロジックを特定プラットフォーム機構から独立した形で common ソースセットに保持する。
3. If common ソースセットがいずれかの対応ターゲット向けにコンパイルされる場合, then the file-watching layer shall inotify その他の単一 OS 固有シンボルを参照せずにコンパイルできる。

### Requirement 2: 再帰 watch と除外の両プラットフォーム維持

**Objective:** `kolt build --watch` / `kolt run --watch` / `kolt test --watch` を使う kolt ユーザーとして、どのプラットフォームでも確立済みの除外付き再帰 watch を得たい。そうすれば OS 間で watch 挙動が一貫する。

#### Acceptance Criteria

1. When 監視対象のディレクトリツリーが登録される時, the file-watching layer shall Linux と macOS の両方でそれを再帰的に watch する。
2. The file-watching layer shall `build`, `.git`, `.gradle`, `node_modules`, `.idea` を Linux と macOS の両方で再帰 watch から除外する。
3. When 監視対象ツリー配下に新しいサブディレクトリが作成される時, the file-watching layer shall それが除外ディレクトリでない限り Linux と macOS の両方でその watch を開始する。

### Requirement 3: Linux actual（inotify）の挙動・テスト不変

**Objective:** Linux 上の kolt ユーザーとして、watch 挙動が現状と同一であってほしい。そうすれば分割によるリグレッションが起きない。

#### Acceptance Criteria

1. The Linux watcher shall 既存のイベントマスクとエラー報告を維持して inotify を使う。
2. While Linux 上で動作中, when ソース・リソース・`kolt.toml` の関連変更が起きた時, the file-watching layer shall 分割前と同じ rebuild / respawn 挙動を起こす。
3. The kolt linuxX64 / linuxArm64 セルフホストビルドおよび既存 watch テスト群 shall 変更なしで pass する。

### Requirement 4: macOS actual

**Objective:** macOS をターゲットにする kolt メンテナとして、共通 seam の裏に macOS ファイル監視実装が欲しい。そうすれば `kolt ... --watch` が macOS でコンパイル・動作できる。

#### Acceptance Criteria

1. Where アクティブターゲットが macOS ターゲットの場合, the file-watching layer shall 共通 seam を実装する macOS `actual` を提供する。
2. The macOS watcher shall Requirement 2 と同じ除外付き再帰 watch を行う。
3. The macOS watcher shall watch 初期化失敗とパス単位の watch 失敗を Linux watcher と同じエラー面で報告する。

### Requirement 5: ソースツリーと kolt.toml の再編

**Objective:** kolt メンテナとして、kolt 自身のソースを common + per-target leaf に分割し `kolt.toml` を更新したい。そうすれば ADR 0035 に沿って konanc がターゲットごとに正しいファイルをコンパイルする。

#### Acceptance Criteria

1. The kolt source tree shall プラットフォーム分岐する watch コードについて、common ソースセットと per-target leaf ソースセットに再編される。
2. The kolt.toml shall watch 分割のために common な `[build] sources` と per-target な `[build.targets.X] sources` leaf を宣言する。
3. When linuxX64 ターゲットでセルフホストビルドする時, the kolt build shall 分割後も watch 挙動が現状と同一に動作する kolt バイナリを生成する。

### Requirement 6: 完了ゲート（macOS は当ホスト未検証）

**Objective:** Linux ホスト上の開発者として、macOS コードがここではコンパイルできないことを完了基準が織り込んでいてほしい。そうすれば完了判定が「Linux green + macOS 記述済み」で一貫する。

#### Acceptance Criteria

1. The completion gate shall このフィーチャーの完了基準として、Linux ホスト上で kolt linuxX64 / linuxArm64 のビルドとテストスイートが green であることを要求する。
2. The macOS actual shall design で選定した機構について記述・レビューされるが, その macOS ホスト上でのコンパイル検証は #82 の macOS CI に委ね, 本機能の完了ゲートには含めない。
