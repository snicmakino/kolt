# Design Document

## Overview

**Purpose**: ネイティブビルド成果物・IC キャッシュ・ビルド状態ファイルを target でパーティションし、`kolt build --target X` の直後に `--target Y` を実行しても両 target の成果物が共存し、各 target の up-to-date 判定が独立するようにする。これにより v0.24 の `kolt clean` 回避策を撤去する。

**Users**: 複数ネイティブ target（linuxX64 / linuxArm64 / macosArm64）を行き来する kolt 利用者と、kolt 自身を self-host ビルド・配布する kolt メンテナ。

**Impact**: ネイティブ成果物の出力パスが `build/<profile>/<name>.kexe` から `build/<profile>/<target>/<name>.kexe` に移る。これは self-host 配布スクリプト・CI・インストール手順・既存テスト assertion と連動する破壊的レイアウト変更（pre-v1 のため backward compat 不要）。JVM target（daemon 2 本・`kolt publish`）は不変。

### Goals
- ネイティブ成果物 / IC キャッシュ / 状態ファイルを `build/<profile>/<target>/` に分離（Req 1, 2, 3, 4）。
- `kolt clean` を挟まずに target 切替で双方の成果物・キャッシュが共存（Req 4）。
- self-host 配布・CI・docs を lockstep 更新し、リリースと CI をグリーン維持（Req 6）。
- `kolt clean` 回避策ドキュメントを撤去（Req 7）。

### Non-Goals
- JVM target レイアウト変更（`.jar` / `-runtime.classpath` / JVM 状態ファイル・daemon jar・publish パス）（Req 5）。
- cinterop klib レイアウト変更（既に `build/<target>/` で partition 済み、#473）。
- profile パーティション機構の再設計（ネイティブ状態ファイルが profile でも分離されるのは co-location の副次効果として受け入れる）。
- `kolt clean` の実装変更（`build/` 全体削除で partition 非依存）。

## Boundary Commitments

### This Spec Owns
- ネイティブパスヘルパ（`outputKexePath` / `outputNativeTestKexePath` / `outputNativeKlibPath` / `outputNativeTestKlibPath` / `nativeIcCacheDir` と link/test の `outputBase` リテラル）への target セグメント挿入、および `wipeNativeIcCache` の追従的シグネチャ変更（`IcStateCleanup.kt`）。
- ネイティブビルドの状態ファイルパス（`buildStateFile` / `testBuildStateFile`）の target/profile 対応。
- self-host 配布スクリプト（`assemble-dist.sh` / `macos-seed.sh`）・CI ワークフロー 4 本・README・steering のネイティブパス整合更新。
- 既存テスト assertion のネイティブパス更新と DriftGuard の target 対応。
- `kolt clean` 回避策ドキュメントの撤去。

### Out of Boundary
- JVM パスヘルパ（`outputJarPath` / `outputRuntimeClasspathPath`）と JVM 状態ファイルパス（変更しない）。
- daemon thin jar の参照パス（CI の `KOLT_DAEMON_JAR` 等、`build/debug/kolt-*-compiler-daemon.jar`）— jvm なので不変。
- cinterop klib 出力（`cinteropOutputKlibPath`、既に target partition 済み）。
- `assemble-dist.sh:111` の `$KOLT` 既定値（`build/bin/.../releaseExecutable/kolt.kexe`）— bootstrap ドライバのパスで kolt 出力物ではない。触らない。
- `kolt clean` の実装（`doClean`）。

### Allowed Dependencies
- `config.build.target`（#494 で解決済み、パス計算時点で確定）に依存してよい。
- `kolt.build.Profile`（`dirName`）と `profileDir` を基点に合成してよい。
- **セグメント識別子は raw `config.build.target` 文字列**（`linuxX64` / `macosArm64`）を用いる。cinterop 出力（`build/<target>/`）と CI のパス表記に一致する。`konanTargetGradleName`（snake_case `linux_x64`、konanc `-target` 引数専用）はセグメントに使わない。

### Revalidation Triggers
- ネイティブ成果物パスの形（`build/<profile>/<target>/<name>`）が変わると、配布スクリプト・CI・README・DriftGuard・テスト assertion の再点検が必要。
- セグメント識別子の表記（raw camelCase）が変わると cinterop・CI と乖離する。
- 状態ファイルの置き場が変わると up-to-date 判定と JvmTestUpToDateNoiseIT 等の固定パス assertion に波及。
- **dispatch 不変条件**: ネイティブ出力ヘルパが jvm 分岐を持たないのは、`doBuildInner` の `if (config.build.target in NATIVE_TARGETS)` 早期分岐（`BuildCommands.kt:493`）後でのみ評価されるため。この早期分岐が移動/削除されると native ヘルパに `target=="jvm"` が流入し `build/<profile>/jvm/…kexe` を生む。分岐構造を変える際は native ヘルパに jvm ガードを足す要否を再点検する。

## Architecture

### Existing Architecture Analysis
- 全ネイティブパスヘルパは `(config, profile)` を取り `profileDir(profile) = "build/<profile.dirName>"` を基点とする（`Builder.kt`）。`config.build.target` は同 config から読めるため、**target セグメント挿入はヘルパ内部に局在化でき、出力パス系の消費側（`Runner`・`BuildCommands`・`PublishCommands`）はシグネチャ変更なしに自動追従する**。
- 例外として **2 つの IC cache 関数がシグネチャ変更**を要する: (1) `nativeIcCacheDir(profile)`（profile のみ）→ `(config, profile)`、(2) `IcStateCleanup.kt:56` の `wipeNativeIcCache(profile)` は内部で `nativeIcCacheDir(profile)` を呼ぶが **config を scope に持たない** → `wipeNativeIcCache(config, profile)` に変更し、呼び出し側 `BuildCommands.kt:868`（config 在圏）から forward する。前例 `release-build-profile/design.md` も `IcStateCleanup.kt` を同様に変更している。
- 状態ファイルは `const val BUILD_STATE_FILE = "build/.kolt-state.json"` 等で、**profile すら partition されず build 直下**。JVM/native 両ビルドパスが同一 const を使う（`BuildCommands.kt` に 12 参照）。target 対応には const → 関数化が必要で、JVM/native の分岐はここに置く。
- production 消費はヘルパ経由で自動追従する一方、**(a) テスト assertion（固定文字列）と (b) shell スクリプト（`assemble-dist.sh` / `macos-seed.sh`）・CI yaml の hardcoded パスは手動 lockstep 更新が必須**（最大の機械的作業かつ漏れリスク）。

### Architecture Pattern & Boundary Map

```mermaid
graph TB
    Config[config.build.target] --> NTD[nativeTargetDir helper]
    Profile[Profile.dirName] --> ProfileDir[profileDir]
    ProfileDir --> NTD
    NTD --> NativePaths[native path helpers: kexe/klib/test/ic-cache]
    NTD --> StateNative[buildStateFile/testBuildStateFile native branch]
    Config --> StateJvm[state file jvm branch unchanged]
    NativePaths --> Consumers[Runner / BuildCommands / cinterop-independent]
    NativePaths --> Lockstep[assemble-dist.sh / macos-seed.sh / CI yaml / README / DriftGuard / tests]
    ProfileDir --> JvmPaths[outputJarPath / outputRuntimeClasspathPath unchanged]
```

**Architecture Integration**:
- **選択パターン**: 単一の派生ヘルパ `nativeTargetDir(config, profile)` に集約（Generalization）。Req 1/2/3 は「ネイティブパスに per-(profile,target) セグメントを挿入する」同一問題であり、全ネイティブ出力ヘルパと状態ファイル関数がこの 1 ヘルパを基点にする。
- **境界**: ネイティブパス計算は Builder.kt が単独所有。JVM/native の分岐は状態ファイル関数にのみ存在（ネイティブ出力ヘルパは native ビルドからのみ呼ばれるため分岐不要）。
- **保持パターン**: `profileDir` / `Profile.dirName` / cinterop の raw-target セグメント表記を踏襲。
- **steering 準拠**: kotlin-result による Result 型エラー、例外不使用、ADR 0030（profile partition）の延長。

### Technology Stack

| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| CLI / Build | Kotlin/Native (既存 `kolt.build` / `kolt.cli`) | パスヘルパ・状態ファイル関数 | 新規依存なし |
| Infrastructure / Runtime | Bash (`assemble-dist.sh` / `macos-seed.sh`)、GitHub Actions yaml ×4 | self-host 配布・CI のパス整合 | lockstep 更新 |
| Docs | README.md / README.ja.md / steering / release-notes / kolt-usage SKILL | パス記載・回避策撤去 | — |

## File Structure Plan

### Modified Files

**コアロジック（kolt.build / kolt.cli）**
- `src/nativeMain/kotlin/kolt/build/Builder.kt` — 新規 `nativeTargetDir(config, profile)`（`internal`: BuildCache/TestBuildCache から参照するため private 不可）。`outputKexePath` / `outputNativeTestKexePath` / `outputNativeKlibPath` / `outputNativeTestKlibPath` と link/test の `outputBase` リテラル（行 177/246）を `nativeTargetDir` 基点に変更。`nativeIcCacheDir`（定義 `:19`）を `(config, profile)` 化し `nativeTargetDir/.ic-cache` を返す（呼び出し側 `:198` の `-Xic-cache-dir` も config 経由に）。`outputJarPath` / `outputRuntimeClasspathPath` / `cinteropOutputKlibPath` は不変。
- `src/nativeMain/kotlin/kolt/build/daemon/IcStateCleanup.kt` — `wipeNativeIcCache(profile)`（:56）を `wipeNativeIcCache(config, profile)` に変更し `nativeIcCacheDir(config, profile)`（:57）へ forward。
- `src/nativeMain/kotlin/kolt/build/BuildCache.kt` — `const val BUILD_STATE_FILE` を関数 `buildStateFile(config, profile)` に置換（native: `nativeTargetDir/.kolt-state.json`、jvm: 現状 `build/.kolt-state.json`）。
- `src/nativeMain/kotlin/kolt/build/TestBuildCache.kt` — 同様に `testBuildStateFile(config, profile)`（native: `.kolt-test-state.json` を `nativeTargetDir` 配下、jvm: 現状）。
- `src/nativeMain/kotlin/kolt/cli/BuildCommands.kt` — 状態ファイル const 参照 12 箇所（BUILD 512/566/700/757/766/889、TEST 1215/1227/1340/1407/1423/1521）を関数呼び出しに更新。`nativeIcCacheDir`（:854）と `wipeNativeIcCache`（:868）呼び出しに config を渡す。

**self-host 配布・CI（shell / yaml）**
- `scripts/assemble-dist.sh` — `ROOT_KEXE="$ROOT_DIR/build/release/linuxX64/kolt.kexe"`（:236 周辺）。`$KOLT` 既定値（:111）は触らない。
- `scripts/macos-seed.sh` — `PROFILE_DIR="build/release"`（:35）を `PROFILE_DIR="build/release/$TARGET"` に 1 行変更（`TARGET="macosArm64"` は同 :35 で定義済み）。これで kexe/klib/`.ic-cache`（`-o` :91/:104、`-Xinclude` :101、`mkdir`/`-Xic-cache-dir` :96/:103、:108）が派生で追従する。個別行の splice は不要。
- `.github/workflows/self-host-smoke.yml` — linux self-host job の `build/debug/kolt.kexe`（114/125）→ `build/debug/linuxX64/kolt.kexe`。**macOS smoke job の `:780`（`--target macosArm64` ビルド）は `build/debug/macosArm64/kolt.kexe`**（linuxX64 ではない）。`build/release/<daemon>-runtime.classpath`（312、jvm）・`KOLT_DAEMON_JAR`（221/264、jvm）・`build/debug/smoke.jar`（641、fixture）は不変。
- `.github/workflows/release.yml` — linux x64 release は `build/release/linuxX64/kolt.kexe`、`:232` の arm64 cross-build は `build/release/linuxArm64/kolt.kexe`、`:419/420/421/435` を該当 target セグメントに。
- `.github/workflows/macos-build.yml` — `build/release/kolt.kexe`（:149）→ `build/release/macosArm64/kolt.kexe`。
- `.github/workflows/unit-tests.yml` — `build/debug/kolt-test.kexe`（113/128/142/273/282/291/468/478/488）→ `build/debug/<target>/kolt-test.kexe`（linux job=linuxX64、arm64 job=linuxArm64、macos job=macosArm64）。daemon jar（165/168/305/306/503/504、jvm）は不変。

**docs**
- `README.md`（419/422）・`README.ja.md`（418/421）— `cp build/debug/kolt.kexe …` を `build/debug/linuxX64/kolt.kexe` に。
- `.claude/skills/kolt-dev/SKILL.md`（:18 `Binary: build/debug/kolt.kexe`）— native パス更新。
- `docs/adr/0030-build-profiles.md` — native の `build/release/kolt.kexe`（25/178）と `build/<profile>/.ic-cache`（18/31/114/202/207/298 等）が target partition で陳腐化。CLAUDE.md「contract delta は最寄り ADR に 1–2 行」に従い、0030 に target 軸の追記（native は `build/<profile>/<target>/`）を fold。
- `.kiro/steering/tech.md`（84/101）— 記載は profile レベルの `build/release/`（:101 は jvm jar）で native kexe セグメントは不要。実質 cosmetic、必要なら軽微更新。
- `docs/release-notes/v0.24.0.md`（:13）— `kolt clean` 回避策行を撤去。
- `.claude/skills/kolt-usage/SKILL.md` — 回避策の複数行段落（126–130）撤去に加え、native パス例 `build/debug/<name>.kexe`（:139）・`build/release/<name>.kexe`（:140）・`build/<profile>/.ic-cache`（:147）を target partition 形に更新。

**テスト**
- `src/nativeTest/kotlin/kolt/build/BuilderTest.kt`（native パス assertion 46 件）・`RunnerTest.kt`（8）・`cli/BuildProfileIT.kt`（native パス/IC ~8 件、:68/69 含む）・`BuildLibraryTest.kt`（native 分）・`DidYouMeanE2EIT.kt` / `InfoJsonAnsiE2EIT.kt` / `NoColorE2EIT.kt` / `ConcurrentBuildIT.kt` 等 — ネイティブ期待パスを `build/<profile>/<target>/` 形に更新。**jvm パス assertion（RuntimeClasspathManifestTest、JvmTest 系、daemon 系）は据え置き**。
- `src/nativeTest/kotlin/kolt/build/daemon/IcStateCleanupTest.kt`（:108/109/115/124/125/131/140）— `nativeIcCacheDir` / `wipeNativeIcCache` のシグネチャ変更（config 追加）に追従。
- `src/nativeTest/kotlin/kolt/cli/BuildCommandsTest.kt`（:386）— `nativeIcCacheDir(Profile.Debug)` の BUILD_DIR 包含ガードを config 付き呼び出しに更新。
- `src/nativeTest/kotlin/kolt/build/TestBuildCacheTest.kt`（:271-281）— const `TEST_BUILD_STATE_FILE`/`BUILD_STATE_FILE` 直接参照が関数化で compile-break。`testBuildStateFile`/`buildStateFile` 形に書き換え（同コミット必須）。
- `src/nativeTest/kotlin/kolt/cli/{BuildProfileIT,MultiShapeDaemonTestCoverageIT,StaleDaemonRecycleIT}.kt` の `locateKoltKexe` 候補リスト — self kexe 移動に追従し `build/debug/linuxX64/kolt.kexe` を追加（env-gated、default suite は skip だが CI gate で実行）。
- `src/nativeTest/kotlin/kolt/build/DriftGuardsTest.kt`（:104）— `expectedRootKexe` を `build/release/linuxX64/kolt.kexe` に更新。
- `src/nativeTest/kotlin/kolt/cli/JvmTestUpToDateNoiseIT.kt`（:108 付近）— `build/.kolt-test-state.json` は **jvm fixture なので据え置き**（jvm 状態ファイル不変を確認するアンカーとして機能）。

### New Files
なし（既存ファイルの拡張のみ）。

## Requirements Traceability

| Requirement | Summary | Components | Interfaces/Path |
|-------------|---------|------------|-----------------|
| 1.1–1.4 | native 成果物の target partition（既定 target 時も付与） | Builder native helpers | `outputKexePath` 等 → `build/<P>/<T>/<name>.kexe` |
| 2.1–2.2 | native IC cache の target partition | `nativeIcCacheDir(config, profile)` | `build/<P>/<T>/.ic-cache` |
| 3.1–3.3 | native 状態ファイルの target 独立 | `buildStateFile` / `testBuildStateFile` native branch | `build/<P>/<T>/.kolt-state.json` |
| 3.4 | jvm 状態ファイル不変 | state file jvm branch | `build/.kolt-state.json`（現状） |
| 4.1–4.2 | target 切替で成果物共存・キャッシュ独立 | Builder helpers + state files | path 分離による自然な共存 |
| 4.3 | `kolt clean` は全削除 | `doClean`（不変） | `removeDirectoryRecursive(BUILD_DIR)` |
| 5.1–5.2 | jvm レイアウト不変 | `outputJarPath` / `outputRuntimeClasspathPath`（不変） | `build/<P>/<name>.jar` |
| 6.1–6.6 | 配布・CI・docs・DriftGuard 整合 | assemble-dist / macos-seed / CI yaml / README / DriftGuardsTest | per-OS target セグメント |
| 7.1 | 回避策ドキュメント撤去 | release-notes / kolt-usage SKILL | — |

## Components and Interfaces

| Component | Domain/Layer | Intent | Req Coverage | Key Dependencies | Contracts |
|-----------|--------------|--------|--------------|------------------|-----------|
| Native path helpers | build | native 出力パスに target セグメント挿入 | 1, 2 | config.build.target, profileDir (P0) | Service |
| State file paths | build | 状態ファイルの target/profile 対応＋jvm 分岐 | 3, 5 | nativeTargetDir (P0) | Service |
| Self-host lockstep | infra/docs | 配布・CI・docs のパス整合 | 6, 7 | native path 形 (P0) | Batch |
| Test path updates | test | native assertion 更新・DriftGuard 対応 | 1, 6 | native path helpers (P0) | — |

### build

#### Native path helpers

| Field | Detail |
|-------|--------|
| Intent | ネイティブ出力パスに `build/<profile>/<target>/` セグメントを挿入 |
| Requirements | 1.1, 1.2, 1.3, 1.4, 2.1, 2.2 |

**Responsibilities & Constraints**
- 単一の派生ヘルパ `nativeTargetDir(config, profile)` を導入し、全ネイティブ出力ヘルパの基点にする。
- セグメント値は **raw `config.build.target`**（cinterop・CI と一致）。
- ネイティブ出力ヘルパは native ビルドからのみ呼ばれるため、jvm 分岐は持たない（無条件にセグメント付与＝Req 1.4 を自然に満たす）。
- `cinteropOutputKlibPath` は不変（profile 非依存の `build/<target>/`）。

**Dependencies**
- Outbound: `profileDir`（既存 private）— profile セグメント（P0）
- Outbound: `config.build.target` — target セグメント（P0）

**Contracts**: Service [x]

##### Service Interface
```kotlin
// 新規 private helper
private fun nativeTargetDir(config: KoltConfig, profile: Profile): String =
  "${profileDir(profile)}/${config.build.target}"   // 例: build/debug/linuxX64

internal fun outputKexePath(config: KoltConfig, profile: Profile = Profile.Debug): String =
  "${nativeTargetDir(config, profile)}/${config.name}.kexe"
// outputNativeTestKexePath / outputNativeKlibPath / outputNativeTestKlibPath も同型

// シグネチャ変更 1/2: profile-only → (config, profile)
internal fun nativeIcCacheDir(config: KoltConfig, profile: Profile = Profile.Debug): String =
  "${nativeTargetDir(config, profile)}/.ic-cache"

// シグネチャ変更 2/2 (IcStateCleanup.kt): config を受け nativeIcCacheDir へ forward
internal fun wipeNativeIcCache(config: KoltConfig, profile: Profile): Boolean { /* nativeIcCacheDir(config, profile) */ }
```
- Preconditions: `config.build.target` がネイティブ target。ネイティブ出力ヘルパは `doBuildInner` の `NATIVE_TARGETS` 早期分岐（`BuildCommands.kt:493`）後でのみ評価されるため、`target=="jvm"` は流入しない（→ jvm 分岐を持たない。dispatch 不変条件として Revalidation Triggers に記載）。
- Postconditions: 返り値は常に target セグメントを含む（Req 1.4）。
- Invariants: `outputJarPath` / `outputRuntimeClasspathPath` は `profileDir` 基点のまま（セグメントなし）。

**Implementation Notes**
- Integration: link/test コマンドの `outputBase` リテラル（Builder.kt:177/246）も `nativeTargetDir` 基点に置換。`nativeIcCacheDir` 呼び出し側（link command 内、config 在圏）に config を渡す。
- Validation: `BuilderTest` のパスマトリクスで `(Debug/Release) × target` の文字列を assert。
- Risks: セグメントに `konanTargetGradleName`（snake_case）を誤用すると cinterop/CI と乖離。raw 文字列厳守。

#### State file paths

| Field | Detail |
|-------|--------|
| Intent | 状態ファイルを native は target/profile partition、jvm は現状維持 |
| Requirements | 3.1, 3.2, 3.3, 3.4, 5.1 |

**Responsibilities & Constraints**
- `const` を関数化し、JVM/native 分岐をここに集約（ネイティブ出力ヘルパには分岐を持たせない設計と対称）。
- native: `nativeTargetDir(config, profile)/.kolt-state.json`（profile 化も伴う＝C2 の意図的副次変更）。jvm（`config.build.target == "jvm"`）: 現状 `build/.kolt-state.json`。

**Contracts**: Service [x]

##### Service Interface
```kotlin
internal fun buildStateFile(config: KoltConfig, profile: Profile = Profile.Debug): String =
  if (config.build.target == "jvm") "$BUILD_DIR/.kolt-state.json"
  else "${nativeTargetDir(config, profile)}/.kolt-state.json"

internal fun testBuildStateFile(config: KoltConfig, profile: Profile = Profile.Debug): String =
  if (config.build.target == "jvm") "$BUILD_DIR/.kolt-test-state.json"
  else "${nativeTargetDir(config, profile)}/.kolt-test-state.json"
```
- Preconditions: 状態ファイル読み書きの前に config/profile が確定。
- Postconditions: native では target ごとに別ファイル（Req 3.2）、jvm は単一既存パス（Req 3.4）。
- Invariants: 状態ファイルが存在しない target はフルビルド扱い（Req 3.3、既存挙動）。

**Implementation Notes**
- Integration: `BuildCommands.kt` の 12 参照を関数呼び出しに更新。`nativeTargetDir` は `internal`（Builder.kt）にして BuildCache/TestBuildCache から共有（同 `kolt.build` パッケージ。private では別ファイルから参照不可）。
- Decisions: jvm 分岐はこの関数に置く**唯一の chokepoint**。実際の呼び出しは dispatch で jvm/native が分離済み（jvm path 512/566/700 は native 早期 return 後に到達しない）なので「片側でしか発火しない」が、単一の真実源として保持する（冗長として削除しない）。
- Risks: profile 化により debug↔release で状態が分離。**注**: 現状 debug↔release の取り違えを防いでいるのは `config_mtime` ではなく **artifact-path divergence**（`BuildState` に profile フィールドは無く、`classesDirMtime` が profile 分離済みパス `build/<profile>/…kexe` 由来）。状態ファイルを `build/<profile>/<target>/` に移すのは取り違えを更に強く防ぐ**改善**であり回帰ではない。jvm fixture テスト（JvmTestUpToDateNoiseIT）が `build/.kolt-test-state.json` を見るのは jvm 分岐で保たれる。

### infra/docs

#### Self-host lockstep

| Field | Detail |
|-------|--------|
| Intent | 配布スクリプト・CI・docs・DriftGuard を native path 形に整合 |
| Requirements | 6.1, 6.2, 6.3, 6.4, 6.5, 6.6, 7.1 |

**Responsibilities & Constraints**
- File Structure Plan の Modified Files（shell/yaml/docs/test）を per-OS 実 target セグメントで更新。
- daemon jar・jvm 系参照は不変（Req 6.3 / 5）。
- DriftGuard は linux/release リテラルを対象に更新（Req 6.5）、macOS パス実在は CI に委譲（Req 6.6）。

**Contracts**: Batch [x]（ビルド/リリースパイプライン）

**Implementation Notes**
- Integration: 全 workflow + scripts + docs を grep し、`build/debug` / `build/release` のネイティブ参照を漏れなく更新（jvm daemon jar は除外）。per-OS: linux=linuxX64、linux arm64 cross=linuxArm64、macos=macosArm64。
- Validation: `DriftGuardsTest.profileLiteralsAndDistScriptAreInSync` を新 path に更新（linux で実行可能な範囲）。
- Risks: subagent の self-host smoke だけだと CI yaml の hardcoded path を見落とす（既知の落とし穴）。grep を網羅し、release/macos の per-OS 分岐を個別確認。

## Error Handling

本機能はパス文字列合成と const→関数化が中心で、新規の実行時エラー経路を導入しない。既存の Result 型エラー（ディレクトリ作成失敗 = `could not create directory`、状態ファイル読み書き失敗）の経路はパスが変わるのみで挙動不変。`ensureDirectoryRecursive` は新しい `build/<profile>/<target>/` を再帰生成するため追加対応不要。

## Testing Strategy

### Unit Tests（Req 1, 2, 3, 5）
- `BuilderTest`: `outputKexePath` / `outputNativeTestKexePath` / `outputNativeKlibPath` / `outputNativeTestKlibPath` / `nativeIcCacheDir` が `(Debug/Release) × (linuxX64/macosArm64)` で `build/<profile>/<target>/…` を返す（パスマトリクス、konanc 実走なし＝test inflation 回避）。
- `BuilderTest`: `outputJarPath` / `outputRuntimeClasspathPath` が `build/<profile>/<name>` のまま（**Req 5.2 jvm 不変アンカー**、既存 assertion を流用）。
- 状態ファイル関数: native target で `build/<P>/<T>/.kolt-state.json`、`target=jvm` で `build/.kolt-state.json`（分岐両方）。

### Integration Tests（Req 4）
> linux CI runner では kolt が native ビルド/実行できるのは `linuxX64` のみで、`macosArm64`/`linuxArm64` の実 kexe を linux 上で作って「クロス target 共存」を実証することはできない。よって Req 4 はパス文字列分離 + 実 linuxX64 の up-to-date 往復で検証し、クロス target の実バイナリ共存は multi-OS CI に委譲する（macOS 委譲と同方針）。
- **パス分離**: 異なる target の config で `outputKexePath` が distinct な `build/<P>/<T>/` を返す（共存はパス分離から従う、文字列 assertion）。
- **load-bearing 回帰テスト（Req 4.2 + 状態分離）**: 実 linuxX64 で `kolt build`（debug）→ `kolt build --release` → 再度 `kolt build`（debug）の順で、最後の debug が **up-to-date** と判定される。現状の共有 `build/.kolt-state.json` では release ビルドが debug の状態を上書きし得るため、これが profile/target 分離の固有の回帰捕捉になる（この 1 本だけが konanc 実走を正当化する）。
- 同一 target 再ビルドで up-to-date キャッシュがヒットし再ビルドをスキップ（状態ファイルの target 独立性、上記回帰テストに包含）。

### Drift / Self-host（Req 6）
- `DriftGuardsTest.profileLiteralsAndDistScriptAreInSync`: 新 `build/release/linuxX64/kolt.kexe` リテラルが `assemble-dist.sh` と一致。
- macOS の `build/release/macosArm64/kolt.kexe` 実在と self-host build は macОС CI（`macos-build.yml` / `self-host-smoke.yml`）で検証（ローカル linux 検証不可）。

## Migration Strategy

破壊的レイアウト変更だが pre-v1 で backward compat 不要。コア（Builder/state）・配布スクリプト・CI・docs・テストを**同一 PR**で更新すれば self-host post-migration はグリーンを保つ（ドライバは DL 済み旧リリースで、出力パスのみ移動）。ローカル開発者は次回 `kolt build` で新パスに出力されるだけで移行作業不要（`kolt clean` も不要）。
