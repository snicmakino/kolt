# Requirements Document

## Introduction
`kolt build --target <name>` / `kolt test --target <name>`（v0.24 / #494）が導入された一方、ネイティブ成果物・IC キャッシュ・ビルド状態ファイルは target でパーティションされていない。このため target を切り替えると前 target のバイナリを暗黙に上書きし、up-to-date キャッシュを混乱させる。現状の回避策は切替ごとの `kolt clean`（v0.24 リリースノートに記載）。

本機能は、ネイティブ成果物・IC キャッシュ・状態ファイルを target でパーティションし、`kolt build --target X` の直後に `--target Y` を実行しても両 target の成果物がディスク上に共存し、各 target の up-to-date キャッシュが独立に参照されるようにする。これにより `kolt clean` 回避策を撤去する。kolt は自分自身をビルドして配布する（self-host）ため、出力パスの変更は配布スクリプト・CI・インストール手順と連動する。

## Boundary Context
- **In scope**: ネイティブ target の成果物（`.kexe` / `-test.kexe` / klib / test klib）、ネイティブ IC キャッシュ、**ネイティブビルドの**状態ファイル（build / test）の target パーティション。target 切替時の成果物共存とキャッシュ独立性。self-host 配布（`assemble-dist.sh`・`macos-seed.sh`）・CI ワークフロー・インストール手順ドキュメントの整合更新。`kolt clean` 回避策の撤去。
- **状態ファイルの profile 次元（意図的な副次変更）**: 状態ファイルは現状 `build/.kolt-state.json` で **profile すらパーティションされていない**。ネイティブ状態ファイルを成果物と同じ `build/<profile>/<target>/` に co-locate することで、target だけでなく profile でも分離される。これは issue が要求する「target-aware」を超える挙動変更だが、debug↔release 間の潜在的な誤 up-to-date 判定を同時に解消する意図的な改善として in scope とする。
- **Out of scope**: JVM target（`target = "jvm"`）の成果物および**状態ファイル**レイアウト — `.jar` / `-runtime.classpath` / JVM ビルドの状態ファイルは現状パスを維持し、target セグメントを付与しない（daemon 2 本・`kolt publish` を含む）。cinterop klib のレイアウト — 既に `build/<target>/` で profile 非依存にパーティション済み（#473）であり変更しない。profile パーティション機構そのものの再設計。`scripts/assemble-dist.sh` の `$KOLT` 既定値（`build/bin/.../releaseExecutable/kolt.kexe`）は kolt 出力物ではなく bootstrap ドライバのパスであり変更しない。
- **Adjacent expectations**: パス計算前に `config.build.target`（#494 の target 解決）が確定していることに依存する。配布スクリプト・CI・ドキュメント・パスのドリフトを検知する既存ガードは、出力パス変更と同一変更で lockstep 更新され、リリースと CI がグリーンを保つことを前提とする。`kolt clean` は `build/` 全体を削除するため partition 形状に依らず変更不要（target 列挙ロジックを足さない）。

## Requirements

### Requirement 1: ネイティブ成果物の target パーティション
**Objective:** ネイティブ開発者として、ビルド成果物が target ごとに分離されてほしい。複数 target をビルドしても互いに上書きされないようにするため。

#### Acceptance Criteria
1. When `kolt build` がネイティブ target `T` プロファイル `P` で実行される, the kolt shall 実行ファイルを `build/<P>/<T>/<name>.kexe` に出力する。
2. When ネイティブのライブラリ/テスト成果物が生成される, the kolt shall それらを同一の `build/<P>/<T>/` 配下（`<name>-klib` / `<name>-test.kexe` / `<name>-test-klib`）に出力する。
3. When `kolt run` または `kolt test` がネイティブ target `T` で実行される, the kolt shall `build/<P>/<T>/` 配下の対応バイナリを実行する。
4. The kolt shall ネイティブ成果物パスに常に target セグメントを含める（target が省略され既定 target に解決された場合も含む）。

### Requirement 2: ネイティブ IC キャッシュの target パーティション
**Objective:** ネイティブ開発者として、増分コンパイルキャッシュが target ごとに分離されてほしい。target 切替がキャッシュを破損・全再コンパイル化させないようにするため。

#### Acceptance Criteria
1. When `kolt build` がネイティブ target `T` プロファイル `P` で実行される, the kolt shall IC キャッシュを `build/<P>/<T>/.ic-cache` に配置する。
2. While target `T` 用の IC キャッシュが存在する, when 別 target `U` をビルドする, the kolt shall `T` の IC キャッシュを再利用も破棄もせず `U` 用に独立したキャッシュを用いる。

### Requirement 3: ネイティブビルド状態ファイルの target 対応
**Objective:** ネイティブ開発者として、up-to-date 判定が target ごとに独立してほしい。ある target のビルドが別 target の「最新」判定を誤らせないようにするため。

#### Acceptance Criteria
1. When kolt がネイティブ target `T` プロファイル `P` のビルド状態ファイル / テストビルド状態ファイルを書き込む, the kolt shall それらを `build/<P>/<T>/` 配下に書き込む。
2. While ネイティブ target `T` の状態ファイルが「最新」を示す, when 別ネイティブ target `U` をビルドする, the kolt shall `U` の up-to-date 判定に `T` の状態ファイルを使用しない。
3. If あるネイティブ target の状態ファイルが存在しない, then the kolt shall その target をフルビルド対象として扱う。
4. Where target が `jvm` である, the kolt shall ビルド状態ファイル / テストビルド状態ファイルを現状のパスのまま書き込む（target セグメントを付与しない）。

### Requirement 4: target 切替時の成果物共存
**Objective:** ネイティブ開発者として、`kolt clean` を挟まずに target を行き来したい。切替のたびに全再ビルドを強いられないようにするため。

#### Acceptance Criteria
1. When `kolt build --target X` の後に `kolt build --target Y` を実行する, the kolt shall X と Y 両方のバイナリをディスク上に残す。
2. When 上記の後に再度 `kolt build --target X` を実行する, the kolt shall X の up-to-date キャッシュを参照し、入力に変更がなければ再ビルドをスキップする。
3. When `kolt clean` が実行される, the kolt shall すべての target のパーティション済み成果物・キャッシュ・状態ファイルを `build/` ごと削除する。

### Requirement 5: JVM target レイアウトの非変更（境界）
**Objective:** kolt メンテナとして、JVM 成果物のパスを変えたくない。daemon・publish・JVM アプリの配布経路への波及を避けるため。

#### Acceptance Criteria
1. Where target が `jvm` である, the kolt shall `.jar` を `build/<P>/<name>.jar`、ランタイムクラスパスを `build/<P>/<name>-runtime.classpath` に出力する（target セグメントを付与しない）。
2. When daemon サブプロジェクトまたは `kolt publish` が JVM 成果物を参照する, the kolt shall 現状のパスを変更せずに解決する。

### Requirement 6: self-host 配布・CI・インストール手順の整合
**Objective:** リリース運用者として、出力パス変更後もリリースと CI がグリーンであり、インストール手順が正しいパスを示してほしい。配布が壊れないようにするため。

#### Acceptance Criteria
1. When 配布アセンブリ（`assemble-dist.sh` / `macos-seed.sh`）がネイティブのリリースバイナリを読む, the kolt は shall それを target パーティション済みパス（`build/release/<T>/kolt.kexe`、`<T>` は OS ごとの実 target — linux x64 は `linuxX64`、linux arm64 cross-build は `linuxArm64`、macOS は `macosArm64`）から取得する。
2. When CI ワークフローがネイティブ成果物（`kolt.kexe` / `kolt-test.kexe`）を参照する, the kolt プロジェクトは shall それらの参照を OS ごとの実 target セグメント込みのパーティション済みパスに更新する。
3. When CI ワークフローまたは配布物が JVM daemon の thin jar（`kolt-jvm-compiler-daemon.jar` / `kolt-native-compiler-daemon.jar`）を参照する, the kolt プロジェクトは shall それらのパスを変更しないまま維持する（daemon は `target = "jvm"`、Req 5 と整合）。
4. When インストール手順ドキュメント（README）がネイティブバイナリのパスを示す, the kolt プロジェクトは shall 新しいパーティション済みパスを記載する。
5. If 出力パスのリテラルと配布スクリプト/ガードが食い違う, then ドリフト検知ガードは shall 失敗してリリース前に不整合を表面化する。
6. The ドリフト検知ガードは shall ローカル（linux）で検証可能な範囲（dist スクリプトの linux/release リテラル）を対象とし、macOS 固有の target パス（`build/release/macosArm64/kolt.kexe`）の実在検証は macOS CI（`macos-build.yml` / `release.yml`）に委ねる。

### Requirement 7: 回避策ドキュメントの撤去
**Objective:** kolt 利用者として、不要になった `kolt clean` 回避策の記述を見たくない。誤った手順に従わないようにするため。

#### Acceptance Criteria
1. When 本機能が出荷される, the kolt プロジェクトは shall `docs/release-notes/v0.24.0.md`（該当記述は line 13）および `/kolt-usage` SKILL（該当記述は `.claude/skills/kolt-usage/SKILL.md` の複数行段落）から target 切替時の `kolt clean` 回避策の記述を撤去する。
