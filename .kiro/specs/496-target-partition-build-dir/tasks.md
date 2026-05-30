# Implementation Plan

> パス文字列を変えると、それを assert する既存テストが同一コミットで赤化する。各コア実装タスクは「そのヘルパが壊す test assertion の更新」を同梱し、各タスク完了時点で `kolt test` が green を保つ（TDD 駆動）。セグメント識別子は raw `config.build.target`（`linuxX64`/`macosArm64`）。

- [x] 1. Foundation: target セグメント基点ヘルパ
- [x] 1.1 `nativeTargetDir` 共有ヘルパを導入する
  - `kolt.build` に `internal fun nativeTargetDir(config, profile)` を追加し `build/<profile.dirName>/<config.build.target>`（raw target、例 `build/debug/linuxX64`）を返す（BuildCache/TestBuildCache から参照するため `internal`、private 不可）。
  - `profileDir` を基点に合成。`konanTargetGradleName`（snake_case）は使わない。
  - 観測可能完了: 単体テストで `(Debug/Release) × (linuxX64/macosArm64)` の 4 組が期待文字列を返す。
  - _Requirements: 1.4_
  - _Boundary: Native path helpers_

- [x] 2. Core: ネイティブ出力・キャッシュ・状態ファイルの target partition
- [x] 2.1 ネイティブ成果物パスを target partition する
  - `outputKexePath` / `outputNativeTestKexePath` / `outputNativeKlibPath` / `outputNativeTestKlibPath` と link/test の `outputBase` リテラルを `nativeTargetDir` 基点に変更。`outputJarPath` / `outputRuntimeClasspathPath` / `cinteropOutputKlibPath` は不変。
  - 同コミットで、これらが壊す全ネイティブパス assertion を新パスに更新: `BuilderTest`（native マトリクス）、`RunnerTest`（`BuildLibraryTest` / `TestLibraryNonRegressionTest` はヘルパ派生比較なので literal 破壊なし、確認のみ）。
  - self バイナリ参照の網羅的追従: `$cwd/build/debug/kolt.kexe` を候補に持つ **全 IT の `locateKoltKexe`**（grep `"build/debug/kolt.kexe"` で機械的に列挙 — `BuildProfileIT` / `MultiShapeDaemonTestCoverageIT` / `StaleDaemonRecycleIT` / `JvmTestSysPropIT` / `SubprocessColorForwardingE2EIT` / `JvmTestUpToDateNoiseIT` / `DidYouMeanE2EIT` / `InfoJsonAnsiE2EIT` / `NoColorE2EIT` / `ConcurrentBuildIT`）に `build/debug/linuxX64/kolt.kexe` を追加。これらは env-gated で default `kolt test` では skip されるが（よって境界での緑は保たれる）、CI gate（KOLT_*_IT/E2E）で実行されるため self kexe 移動に追従させる。
  - 観測可能完了の補足: 作業後 `grep -rn '"build/debug/kolt.kexe"\|"$cwd/build/debug/kolt.kexe"' src/nativeTest` が（partition 後の新パス追加を除き）旧 self パス単独の候補を残さない。
  - 観測可能完了: `kolt test` が green。`BuilderTest` で native 成果物が `build/<profile>/<target>/…` を返し、`outputJarPath`/`outputRuntimeClasspathPath` は `build/<profile>/<name>` のまま（Req 5.1 アンカー）。
  - _Requirements: 1.1, 1.2, 1.3, 5.1_
  - _Boundary: Native path helpers_
  - _Depends: 1.1_

- [x] 2.2 ネイティブ IC キャッシュを target partition する
  - `nativeIcCacheDir(profile)` を `(config, profile)` 化し `nativeTargetDir/.ic-cache` を返す。呼び出し側 `-Xic-cache-dir`（link command 内）と `BuildCommands` の ensureDirectory 側に config を渡す。
  - 連鎖シグネチャ変更: `IcStateCleanup` の `wipeNativeIcCache(profile)` を `(config, profile)` 化し、`BuildCommands` の呼び出し側（config 在圏）から forward。
  - 同コミットで `IcStateCleanupTest`・`BuildCommandsTest`（IC の BUILD_DIR 包含ガード）・`BuildProfileIT`（IC assertion）をシグネチャ/パス変更に追従。
  - 観測可能完了: `kolt test` が green。IC キャッシュパスが `build/<profile>/<target>/.ic-cache` を返し、別 target ビルドが互いの IC を再利用も破棄もしない（パス分離で保証）。
  - _Requirements: 2.1, 2.2_
  - _Boundary: Native path helpers, IcStateCleanup_
  - _Depends: 1.1_

- [x] 2.3 ネイティブビルド状態ファイルを target/profile partition する
  - `BUILD_STATE_FILE` / `TEST_BUILD_STATE_FILE` const を関数 `buildStateFile(config, profile)` / `testBuildStateFile(config, profile)` に置換。native は `nativeTargetDir/.kolt-(test-)state.json`、`config.build.target == "jvm"` は現状 `build/.kolt-(test-)state.json`（単一 chokepoint の jvm 分岐、冗長として削除しない）。
  - `BuildCommands` の状態ファイル参照 12 箇所を関数呼び出しに更新。
  - 同コミットで、const 削除で compile-break するテストを関数形に更新: `TestBuildCacheTest`（`TEST_BUILD_STATE_FILE`/`BUILD_STATE_FILE` を直接参照、:271-281）を `testBuildStateFile(jvmConfig)`/`buildStateFile(...)` 形に書き換え。`JvmTestUpToDateNoiseIT` の `build/.kolt-test-state.json` 参照は jvm fixture なので据え置き（jvm 不変アンカー）。
  - 観測可能完了: `kolt test` が green。native 状態ファイルが target ごとに別ファイルになり、`target=jvm` は現状パスのまま（両分岐をテストで確認）。存在しない target はフルビルド扱い（既存挙動）。
  - _Requirements: 3.1, 3.2, 3.3, 3.4, 5.2_
  - _Boundary: State file paths_
  - _Depends: 1.1_

- [~] 3. Integration: self-host 配布・CI・docs の lockstep 更新  (3.1/3.4 done; 3.2/3.3 deferred — bootstrap 順序)
- [x] 3.1 (P) 配布スクリプトとドリフトガードを新パスに整合する
  - `assemble-dist.sh` の `ROOT_KEXE` を `build/release/linuxX64/kolt.kexe` に。`$KOLT` 既定値（legacy ドライバ）は触らない。
  - `DriftGuardsTest` の `expectedRootKexe` を新リテラルに更新（assemble-dist と突き合わせ、linux で検証可能な範囲）。両者は同タスクで原子的に更新（ガードが dist リテラルを lock するため）。
  - 観測可能完了: `DriftGuardsTest` が新 `build/release/linuxX64/kolt.kexe` リテラルで pass。
  - _Requirements: 6.1, 6.5_
  - _Boundary: Self-host lockstep_
  - _Depends: 2.1_

- [~] 3.2 (P) macOS seed スクリプトを target partition する  _(DEFERRED: bootstrap 順序、follow-up へ。flat に revert 済み)_
  - `macos-seed.sh` の `PROFILE_DIR="build/release"` を `PROFILE_DIR="build/release/$TARGET"`（`TARGET="macosArm64"` 定義済み）に 1 行変更。kexe/klib/`.ic-cache` は派生で追従。
  - 観測可能完了: スクリプトの出力 kexe/klib/IC パスが `build/release/macosArm64/…` を指す（diff 上で確認）。
  - _Requirements: 6.1_
  - _Boundary: Self-host lockstep_
  - _Depends: 2.1, 2.2_

- [~] 3.3 (P) CI ワークフローのネイティブパスを per-OS target で更新する  _(DEFERRED: bootstrap 順序、follow-up へ。bootstrap 生成物参照を flat に revert 済み)_
  - `self-host-smoke.yml`: linux job の `build/debug/kolt.kexe` → `build/debug/linuxX64/kolt.kexe`、macOS job（:780、`--target macosArm64`）→ `build/debug/macosArm64/kolt.kexe`。
  - `release.yml`: linux x64 → `linuxX64`、arm64 cross-build（:232）→ `linuxArm64`、macos → `macosArm64`。`macos-build.yml`: → `build/release/macosArm64/kolt.kexe`。`unit-tests.yml`: `build/debug/kolt-test.kexe` → 各 job の実 target セグメント。
  - daemon thin jar（`KOLT_DAEMON_JAR` 等）・`runtime.classpath`・`smoke.jar` は jvm/fixture なので不変。
  - 観測可能完了: 4 workflow のネイティブ kexe/test-kexe 参照が per-OS target セグメント込みに更新され、jvm daemon jar 参照は無変更（diff で確認）。
  - _Requirements: 6.2, 6.3, 6.6_
  - _Boundary: Self-host lockstep_
  - _Depends: 2.1, 2.3_

- [x] 3.4 (P) ドキュメントを新パスに更新し回避策を撤去する
  - `README.md` / `README.ja.md` のインストール手順を `build/debug/linuxX64/kolt.kexe` に。`kolt-dev/SKILL.md` の native binary パス更新。`kolt-usage/SKILL.md` の native パス例（kexe/IC）更新。
  - ADR 0030 に target 軸の contract delta を 1–2 行 fold（native は `build/<profile>/<target>/`）。
  - `docs/release-notes/v0.24.0.md` の `kolt clean` 回避策行と `kolt-usage/SKILL.md` の回避策段落を撤去。
  - 観測可能完了: 回避策の記述が両 doc から消え、README/SKILL の native パスが新形になっている（grep で `kolt clean` 回避策・旧 native パスが残っていない）。
  - _Requirements: 6.4, 7.1_
  - _Boundary: Self-host lockstep_

- [x] 4. Validation: 回帰テストと self-host 検証
- [x] 4.1 target/profile 分離の load-bearing 回帰テストを追加する
  - 実 linuxX64 で `kolt build`（debug）→ `kolt build --release` → 再度 `kolt build`（debug）の順に実行し、最後の debug が **up-to-date** と判定されることを assert（共有状態ファイルでは release が debug 状態を上書きし得たため、これが固有の回帰捕捉）。
  - クロス target の実バイナリ共存（macosArm64/linuxArm64）は linux で実証不可のためパス文字列分離 assertion に留め、実バイナリ共存は multi-OS CI に委譲する旨をテストコメントに明記。
  - 観測可能完了: 新規統合テストが green。debug→release→debug で再ビルドがスキップされる（konanc 実走を正当化する唯一の統合テスト）。
  - _Requirements: 4.1, 4.2_
  - _Depends: 2.1, 2.3_

- [x] 4.2 フルスイートと self-host build を検証する
  - linux で `kolt test`（全スイート）green を確認。`kolt build` の出力が `build/debug/linuxX64/kolt.kexe` に出ることを確認。
  - `kolt clean` が `build/` 全体を削除し、全 target のパーティション済み成果物・キャッシュ・状態ファイルが消えることを確認（doClean 不変・target 列挙ロジック不要）。
  - assemble-dist 経路（`DriftGuardsTest` 含む）が green。macOS の `build/release/macosArm64/kolt.kexe` 実在と self-host smoke は macOS CI に委譲。
  - 観測可能完了: 全スイート green、新パスにバイナリ出力、`kolt clean` で全削除を確認。
  - _Requirements: 4.3, 6.6_
  - _Depends: 2.1, 2.2, 2.3, 3.1, 3.2, 3.3, 4.1_

## Implementation Notes
- 1.1: implementer 生成コードは `kolt fmt` 未適用で pre-commit の format check に落ちることがある。各 commit 前に `kolt fmt` を実行する（実装者にも fmt 実行を指示）。
- 1.1: `kolt test` の up-to-date キャッシュで full suite が skip されることがある。強制実行は `build/debug/kolt-test.kexe` 直接実行か state file 削除。nativeTest の fork-deadlock は既知 transient、retry で解消。
- 3.x: **self-host bootstrap 順序の発見（feature 検証時）** — CI は旧リリース(v0.24.0, flat path)の bootstrap kolt で HEAD をビルドするため、成果物は flat パスに出る。一方 HEAD kolt が自ら作る成果物（self-host-smoke job2 / release.yml 2 段目の assemble-dist 経路）は partitioned。不変条件: **現行 kolt が生成する成果物の参照 = partitioned（assemble-dist + DriftGuard、3.1 維持）／ bootstrap が生成する成果物の参照 = flat（unit-tests test-kexe / self-host-smoke job1 / release.yml arm64・macos / macos-build / macos-seed、3.2/3.3 revert）**。
- 3.x: **release.yml linux-x64 assemble は本 PR で 2 段 self-host 化（鶏卵解消）** — `assemble-dist.sh` の ROOT_KEXE が partitioned を要求し、v0.24.0 bootstrap は flat しか産出しないため literal swap では partition-release を cut できない。release.yml の linux-x64 assemble を「Stage A: `$BOOTSTRAP_KOLT build --release` で HEAD kexe を flat 生成 → Stage B: その HEAD kexe で `assemble-dist.sh` 駆動 → partitioned 産出」に構造変更（self-host-smoke job1→job2 と同型）。これにより v0.24.0 bootstrap のまま partition-release を cut 可能。
- 3.x: **#507 の残スコープ** — KOLT_BOOTSTRAP_TAG を消費実装入り release に bump した後: (1) bootstrap 生成物参照（unit-tests test-kexe / self-host-smoke job1 / release.yml arm64・macos / macos-build / macos-seed）を partitioned に戻す、(2) release.yml Stage A を撤去し KOLT を `$BOOTSTRAP_KOLT` に戻す（bump 後は bootstrap が直接 partitioned を産出するため）。
