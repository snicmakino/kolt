# Implementation Plan

このタスク計画は本 PR（Phase 2 実装 PR）で消化する範囲を扱う。 Req 7.5 / 7.6 / 8.1 / 8.2 / 8.3 は bootstrap kolt が Phase 2 入り release に bump された後の follow-up PR で実施する（5.3 で issue として起票する）。

## Phase 1: Foundation

- [x] 1. Host detection モジュールを kolt.tool 層に追加する
  - `mapHostTargetPure(os: String, arch: String): String?` を pure helper として exposed する
  - whitelist 方式で (linux, x86_64) → linuxX64、 (linux, aarch64) → linuxArm64、 (macos, x86_64) → macosX64、 (macos, aarch64) → macosArm64 を返し、 それ以外は null
  - `detectHostTarget()` は既存 `konancHostOs()` / `konancHostArch()` を呼んで `mapHostTargetPure` を委譲する
  - HostTargetTest が 4 mapping + 1 unknown ((freebsd, x86_64) など) の 5 ケースで pass する
  - _Requirements: 4.1, 4.2_
  - _Boundary: kolt.tool.HostTarget_

## Phase 2: Core

- [ ] 2. flag parser と policy を独立に実装する
- [x] 2.1 (P) `--target` subcommand-level フラグの抽出と値検証を実装する
  - `parseTargetFlag(args)` が `--target X` と `--target=X` の両形式を順序保存で抽出する
  - 値検証は `NATIVE_TARGETS ∪ {"jvm"}` の membership で行う
  - missing value（最終位置の `--target` 単独、 次トークンが `--` で始まる場合も含む）と重複指定を sealed error として返す
  - TargetFlagTest が parse 5 ケース + 検証エラー 3 ケースで pass する
  - _Requirements: 1.1, 1.2, 1.6, 2.1, 2.2, 2.3_
  - _Boundary: kolt.cli.TargetFlag_

- [ ] 2.2 (P) effective target policy を pure 関数として実装する
  - `resolveEffectiveTarget(configTarget, override, command, hostTarget): EffectiveTarget` を実装
  - override 明示時は policy をバイパスして noticeText も warningText も null
  - command == Test かつ override 無 かつ configTarget != "jvm" かつ hostTarget が non-null かつ host != configTarget → host を effective とし noticeText に文言
  - hostTarget == null の場合は warningText に文言を入れて configTarget に fallback
  - TargetResolutionTest が policy 6 ブランチで pass する
  - `hostTarget: String?` を引数で受けるので 1 の実装結果に依存せず並列開発可能、 結合は 3.1 で初めて起きる
  - _Requirements: 3.1, 3.2, 3.3, 3.4, 3.5, 4.2, 4.3, 5.1, 5.3, 6.1, 6.2_
  - _Boundary: kolt.cli.TargetResolution_

## Phase 3: Integration

- [ ] 3. CLI dispatch から下流まで targetOverride を thread する
- [ ] 3.1 doBuild / doTest / doNativeTest が `targetOverride: String?` を受理し effective config を適用する
  - `doBuild` / `doTest` / `doNativeTest` の signature に `targetOverride: String? = null` を追加（既存呼び出し非破壊）
  - `loadProjectConfig()` 直後・`rejectCliSysPropsOnNative` の **前** に `resolveEffectiveTarget` を呼び、 返り値の target で `config.copy(build = config.build.copy(target = ...))` を作って以後 shadow する（effective target が cliSysProps validation の入力になる）
  - `noticeText` / `warningText` を既存の `eprintNote` 経路（または kolt.cli の標準 stderr ヘルパ）で 1 行ずつ出力する
  - `kolt build --target macosArm64` と `kolt test --target macosArm64` の両方で effective config の `build.target` が `"macosArm64"` であり、 doNativeTest 経由でも override が落ちないことを assert
  - _Requirements: 1.3, 1.4, 1.5, 5.1, 5.2, 6.1, 6.2_
  - _Boundary: kolt.cli.BuildCommands_

- [ ] 3.2 WatchLoop dispatch を targetOverride に対応させる
  - `watchCommandLoop("build" | "test", ...)` の signature に `targetOverride: String?` を追加し内部で doBuild/doTest に thread する
  - watch 再 trigger ループで `targetOverride` が保持され、 kolt.toml の `[build] target` 編集中も override が優先される
  - watch モードで `kolt --watch build --target macosArm64` を起動した状態で kolt.toml の `target` を編集しても build 経路が override 値を使い続けることを手動 / IT で確認
  - _Requirements: 1.1, 1.2_
  - _Boundary: kolt.cli.WatchLoop_

- [ ] 3.3 Main.kt の build / test dispatch を parseTargetFlag 経由に変更する
  - filteredArgs から subcommand 名直後〜`--` 直前の slice を抽出して `parseTargetFlag` に渡す（test の testArgs 抽出と co-exist）
  - parse error は accepted 値一覧 / value-required メッセージを stderr に出して `EXIT_USAGE_ERROR` で即終了
  - 抽出後の `targetOverride` を `doBuild` / `doTest` / `watchCommandLoop` に渡す
  - `kolt run --target X` / `kolt check --target X` 等で `--target` を silent ignore する旨を Trade-offs として release notes 側で明記（タスク 4.3 と接続）
  - `kolt build --target linuxX46` が non-zero exit + accepted 値一覧を stderr に書くことを assert
  - _Requirements: 1.1, 1.2, 1.5, 2.1, 2.2, 2.3_
  - _Boundary: kolt.cli.Main_
  - _Depends: 2.1, 3.1, 3.2_

## Phase 4: Documentation surface

- [ ] 4. user-facing surface を更新する
- [ ] 4.1 (P) `usageLines()` の flags セクションに `--target <name>` を追加する
  - 1 行 helper text を追加（accepted 値 5 個 + jvm をブラケット表記で示唆）
  - 既存の `usageLines()` snapshot / assertion test に `--target` が現れることを assert する一行を追加
  - `kolt --help` 出力に `--target <name>` が表示される
  - _Requirements: 7.2_
  - _Boundary: kolt.cli.Main.usageLines_

- [ ] 4.2 (P) `/kolt-usage` skill に `--target` と host-default semantic を追記する
  - `.claude/skills/kolt-usage/SKILL.md`（存在する path）に `kolt build [--target <name>]` / `kolt test [--target <name>]` の用法 + Cargo-style と「test は host-default」のセマンティクスを追記
  - skill ファイルを open すると `--target` セクションが見える
  - _Requirements: 7.1_
  - _Boundary: kolt-usage skill_

- [ ] 4.3 (P) `docs/release-notes/v0.24.md` を新規作成する
  - breaking change: 「`kolt test` のデフォルトターゲットは `[build] target` ではなく host になりました。 cross-target で test したい場合は `--target <name>` を渡してください」
  - 新フラグ: 「`kolt build --target <name>` / `kolt test --target <name>` を追加しました」
  - スコープ note: 「`--target` は `kolt build` と `kolt test` のみ受け付けます。 `kolt run` / `check` / `publish` 等で `--target` を渡しても無視されます」
  - 既知の gotcha: 「`build/<profile>/` の artifact は target で分かれていません。 local で頻繁に target を切り替える場合は `kolt clean` を併用してください（follow-up issue で artifact partition を扱います）」
  - cross-target test の note: 「`kolt test --target <foreign>` はビルドは通りますが foreign-target kexe は host で実行できません」
  - 命令形 1 文 / 段落、 設計 rationale や peer-tool 比較は PR/ADR 行きとする（memory feedback_release_notes_user_focused 準拠）
  - ファイルが存在し 5 トピックが含まれている
  - _Requirements: 7.3_
  - _Boundary: docs/release-notes_

## Phase 5: End-to-end verification と follow-up 起票

- [ ] 5. 結合テストと follow-up issue
- [ ] 5.1 doBuild / doTest 入口で config.copy が下流に伝播することを IT で assert する
  - `kolt build --target macosArm64` を loopback で動かし、 cinterop コマンド構築 / sourceset 解決 / artifact path などが override target に整合することを観察する 2 ケースを追加
  - `kolt test` の host-default 切替を loopback host 情報を inject して assert する 1 ケースを追加
  - `[build.targets.<override>]` overlay が定義されていない target を `--target` 指定しても base sources のみで build が通り（error でも warning でもない）、 全体 behavior が overlay 有り project と区別不能なことを assert する 1 ケースを追加
  - BuildCommandsTargetIT が green
  - _Requirements: 1.3, 1.4, 2.4, 3.1, 5.1, 6.3_
  - _Boundary: kolt.cli.BuildCommands_
  - _Depends: 3.1, 3.2, 3.3_

- [ ] 5.2 (P) 本 PR が `.github/workflows/` を一切変更しないことを確認する
  - 本 PR は main 由来で、 Phase 1 probe step（管理は #485 / 後続 cleanup PR）を含まない。 本 PR が workflow を触らないことが Req 7.4 の不変量「probe を維持する」を満たす最小条件
  - `git diff origin/main -- .github/workflows/` が空であることを assert
  - 本 PR description に「workflow は無変更、 probe lifecycle は #485 / 後続 cleanup PR で管理する」を 1 行明記する
  - _Requirements: 7.4_
  - _Boundary: .github/workflows + PR description_

- [ ] 5.3 follow-up issue を作成して bootstrap bump 後の作業 / 別件を tracking する
  - issue 1: 「Phase 2 入り release を bootstrap として bump 後の CI cleanup（unit-tests probe 削除 / self-host-smoke の `--target macosArm64` 明示渡し + probe 削除 / cinterop pass の観察可能 assert 追加）」 — Req 7.5 / 7.6 / 8.1 / 8.2 / 8.3 を含む
  - issue 2: 「`build/<profile>/` の artifact / state file を target で partition する（`--target` 切替の silent clobber 対策）」 — design.md Out of Boundary 由来
  - 既存 issue（#494 Phase 1 で surface した A / B）に `target-selection` ラベルでリンクを貼って依存関係を可視化
  - `gh issue list --label target-selection-followup` で 2 件新規 issue が見える
  - _Requirements: 7.5, 7.6, 8.1, 8.2, 8.3_
  - _Boundary: GitHub issues_
