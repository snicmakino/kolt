# Design Document — 494-target-selection

## Overview

`kolt build` / `kolt test` の effective target を invocation 単位で override 可能にする。 主要な構造変更は以下 3 点に集約される:

1. `--target <name>` フラグを `build` / `test` の subcommand-level に追加し、 値検証を invocation 入口で行う。
2. `kolt test` の default target を host-native に切り替える policy を導入する（`[build] target` が host-incompatible のときのみ発動、 explicit `--target` には不干渉）。
3. effective target を `KoltConfig.copy(build = build.copy(target = X))` で 1 点書き換えとして doBuild / doTest 入口で適用し、 下流の overlay 解決・cinterop コマンド構築・sysroot DL・dependency variant 選択を既存ロジックのまま追従させる。

これにより、 `compilerOpts.<konan-target>` 選択を始めとした target-driven な下流挙動が effective target に整合する。 macOS host で `[build] target = "linuxX64"` のまま `kolt test` を叩いた際に cinterop が `compilerOpts.linux_x64 = -I/usr/include` を引いて落ちる #494 の構造は、 policy による host-default 切替で本質的に消える。

### Goals

- `kolt build [--target <name>]` / `kolt test [--target <name>]` が `[build] target` を一回限り override できる。
- `kolt test` が default で host-native target を選ぶ（`[build] target` が host-incompatible 時のみ自動切替）。
- 既存 host == `[build] target` 環境（典型: linuxX64 host）で behavior 不変。
- `kolt build` の default 挙動と release pipeline の contract を完全保護。

### Non-Goals

- `--target` の `run` / `publish` / `check` / `fmt` 等への横展開（必要性が surface するまで保留）。
- `parseKoltArgs` への value-taking kolt-level flag 機構の追加（subcommand-level で十分）。
- `Scaffold.kt` の `kolt new --target` パーサーの再構成。
- `[build.targets.<name>]` の schema 拡張。
- `kolt test --target <foreign>` の kexe 実行ガード（OS の execve エラーで自然に失敗させる）。
- #494 Phase 1 で別件 surface した 2 件（macOS 非対応 nativeTest, v0.23.2 macOS bootstrap tarball の daemon jar 不在）。

## Boundary Commitments

### This Spec Owns

- `kolt build` / `kolt test` の subcommand argv からの `--target X` / `--target=X` 抽出と値検証。
- 値検証エラー時の exit code / メッセージ（`NATIVE_TARGETS ∪ {"jvm"}` 範囲）。
- `kolt test` の host-default policy（host detection 結果と `[build] target` の比較で発動条件を決める）。
- (os, arch) → NATIVE_TARGETS member の mapping 関数。
- doBuild / doTest 入口での `KoltConfig.copy(build = build.copy(target = ...))` 適用。
- 自動切替 notice と unknown-host warning の出力。
- `--help` テキスト、 `/kolt-usage` skill、 `docs/release-notes/v0.24.md` の文面。
- `.github/workflows/{unit-tests,self-host-smoke}.yml` の #494 Phase 1 probe step 削除（同一 PR で）。

### Out of Boundary

- `parseKoltArgs` の API・boolean-only kolt-level flag pattern。
- `Scaffold.kt`（`kolt new --target` 解析）。
- `[build.targets.<name>]` 内部の schema 詳細（既存ロジックそのまま）。
- konanc / cinterop / NativeResolver の引数構築（effective target を読むのみで signature 不変）。
- cross-target `kolt test` 実行時の kexe 起動可否の判定。
- `run` / `publish` / `check` / `fmt` 等の subcommand。
- 別件 follow-up: macOS-portable nativeTest（`htonl` / `st_mtim` / `pthread_t` 等）、 v0.23.2 macOS bootstrap の daemon jar 不在。
- **build artifact path の target partitioning** — `outputKexePath` / `outputNativeTestKexePath` / `outputNativeKlibPath` / `outputJarPath`（`Builder.kt:70-84`）と build state file（`BUILD_STATE_FILE` / `TEST_BUILD_STATE_FILE`）は target を path に含まない（cinterop だけ `build/<target>/...`）。 `--target` 切替で local dev は artifact / state が silent clobber される。 #494 の直接用途（CI / 毎回 fresh runner）は踏まないため本 spec では扱わない。 別 issue で BUILD_DIR の target partitioning を扱う前提（spec landed と同時に follow-up issue を起こす）。 release notes で「local で target を切り替える時は `kolt clean` 推奨」を 1 行触れる。

### Allowed Dependencies

- `kolt.tool.ToolchainManager.konancHostOs()` / `konancHostArch()` — 既存 internal helper を呼ぶ。 新規 cinterop なし。
- `kolt.config.NATIVE_TARGETS` constant — 値検証と host mapping で参照。
- `kolt.config.KoltConfig` / `BuildSection` / `BuildTargetConfig` — read-only + `.copy()`。
- `kolt.build.SourceSets.*` — 既存 overlay 解決ロジックは無変更で再利用。
- `kolt.build.Builder.*` / `kolt.resolve.NativeResolver.*` / `kolt.cli.runCinterop` — `config.build.target` を引き続き source of truth として読む（呼出側で書き換え済み）。

### Revalidation Triggers

- `KoltConfig.build.target` が optional 化、 list 化、 nullable 化等で contract 変更 → effective config 適用ロジックを再検討。
- `parseKoltArgs` が subcommand args の構造を変更 → subcommand-level `--target` 抽出位置を再検証。
- NATIVE_TARGETS に新 member 追加 → host detection matrix と flag validation の拡張要。
- `[build.targets.<name>]` overlay の解決方式変更（target を index しない方式へ等） → `config.copy()` seam の妥当性を再検証。
- doBuild / doTest の signature が大きく変わる（lock / config 引数構造の変更等） → `targetOverride` threading を再配線。

## Architecture

### Existing Architecture Analysis

- `parseKoltArgs` は kolt-level boolean flag のみ。 subcommand 固有 args は `filteredArgs` 経由で subcommand dispatch に渡る。 `kolt new --target X` は `Scaffold.kt` が独自 iterator で parse する precedent あり。
- `config.build.target` は `[build] target` の verbatim 値で、 `SourceSets.effectiveSourceDirs` / `cinteropCommand(target=...)` / `resolveNativeDependencies(config, ...)` / `outputNativeKexePath(...)` 等 8 箇所が直接参照。 mutate 経路はないが `KoltConfig` は data class で `copy()` 可能。
- host (uname) 検出は `ToolchainManager.kt` の internal helper（`konancHostOs() → "linux" | "macos"`, `konancHostArch() → "x86_64" | "aarch64"`）。 mingw / freebsd 等は "linux" に fallback する実装。

### Architecture Pattern & Boundary Map

```mermaid
graph TB
    subgraph CliLayer[cli layer]
        Main[Main dispatch]
        TargetFlag[TargetFlag parseTargetFlag]
        TargetResolution[TargetResolution resolveEffectiveTarget]
        DoBuild[BuildCommands doBuild]
        DoTest[BuildCommands doTest]
        WatchLoop[WatchLoop watch dispatch]
    end
    subgraph ToolLayer[tool layer]
        HostTarget[HostTarget detectHostTarget]
        Toolchain[ToolchainManager konancHostOs konancHostArch]
    end
    subgraph BuildResolve[build resolve layer existing]
        SourceSets[SourceSets overlay resolution]
        Builder[Builder konanc args]
        Cinterop[runCinterop]
        NativeResolver[NativeResolver dep variant]
    end

    Main --> TargetFlag
    Main --> TargetResolution
    Main --> DoBuild
    Main --> DoTest
    Main --> WatchLoop
    WatchLoop --> DoBuild
    WatchLoop --> DoTest
    TargetResolution --> HostTarget
    HostTarget --> Toolchain
    DoBuild --> SourceSets
    DoBuild --> Builder
    DoBuild --> Cinterop
    DoBuild --> NativeResolver
    DoTest --> SourceSets
    DoTest --> Builder
    DoTest --> Cinterop
    DoTest --> NativeResolver
```

**Architecture Integration**:

- **Pattern**: subcommand-level argv extraction + immutable config rewrite。 既存の cli → build → resolve 方向に従い、 効果的 target を読む下流は無変更で動く。
- **Boundary seam**: `KoltConfig` の `.copy()` を doBuild / doTest 入口で 1 回適用するのが新規 seam。 これより下では `config.build.target` を verbatim に信頼する既存契約は維持される。
- **Existing patterns preserved**: `kolt new --target` の subcommand-level 解析、 ADR 0001 (Result)、 ADR 0023 / 0035 の overlay schema、 ADR 0030 の `--release` profile precedent。
- **New components rationale**: `parseTargetFlag` は build/test の共通 flag 抽出責務、 `HostTarget` は uname → NATIVE_TARGETS の純粋 mapping、 `TargetResolution` は policy（command 種別と host 情報を入力に effective target を返す）。 いずれも cli → tool 方向で stack に整合。
- **Steering compliance**: `Result<V, E>` 統一、 `is Ok` 不使用 (`getOrElse` / `getError`)、 immutable data class、 single-target schema、 fail-fast、 English code/comments、 native-first。

### Technology Stack

| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| Frontend / CLI | Kotlin/Native 2.3.x | argv 解析 + dispatch + notice 出力 | 既存 `Main.kt` / `BuildCommands.kt` 拡張 |
| Backend / Services | — | （該当なし） | |
| Data / Storage | — | （該当なし） | |
| Messaging / Events | — | （該当なし） | |
| Infrastructure / Runtime | konan 2.3.20 / libcurl / libarchive cinterop | host detection と sysroot DL は既存パス | 新規 cinterop なし |

## File Structure Plan

### Directory Structure

```
src/nativeMain/kotlin/kolt/
├── cli/
│   ├── Main.kt                 # modify: build/test dispatch で parseTargetFlag, watchCommandLoop 呼出に targetOverride を thread
│   ├── BuildCommands.kt        # modify: doBuild/doTest が targetOverride: String? を受理し effectiveConfig を適用
│   ├── WatchLoop.kt            # modify: watch dispatch を経由する build/test も targetOverride を thread
│   ├── TargetFlag.kt           # new: parseTargetFlag(args) — --target X / --target=X 抽出と値検証
│   └── TargetResolution.kt     # new: resolveEffectiveTarget(config, override, command, host) policy + EffectiveTarget data class
├── tool/
│   └── HostTarget.kt           # new: detectHostTarget() — (konancHostOs(), konancHostArch()) → NATIVE_TARGETS member or null
src/nativeTest/kotlin/kolt/
├── cli/
│   ├── TargetFlagTest.kt       # new: parse 形式・invalid 値・missing 値・他 args 非破壊
│   ├── TargetResolutionTest.kt # new: command 種別 / host 互換 / explicit override / jvm 例外 / unknown host
│   └── BuildCommandsTargetIT.kt # new: doBuild/doTest 入口で config.copy が適用され下流 (SourceSets / cinterop) に伝播
└── tool/
    └── HostTargetTest.kt       # new: (linux,x86_64) / (linux,aarch64) / (macos,x86_64) / (macos,aarch64) / unknown
```

### Modified Files

- `src/nativeMain/kotlin/kolt/cli/Main.kt` — build / test dispatch を `parseTargetFlag` 経由に変更、 `targetOverride: String?` を `doBuild` / `doTest` / `watchCommandLoop` に渡す。 `usageLines()` の flags セクションに `--target <name>` を追加。
- `src/nativeMain/kotlin/kolt/cli/BuildCommands.kt` — `doBuild` / `doTest` の signature に `targetOverride: String? = null` を追加、 関数冒頭で `resolveEffectiveTarget` を呼んで `config` を `effectiveConfig` で shadow する。 notice / warning 出力は stderr 一行。
- `src/nativeMain/kotlin/kolt/cli/WatchLoop.kt` — watch ループから build/test に渡る経路で `targetOverride` を取り回す。
- `.github/workflows/unit-tests.yml` — `macosArm64-test` ジョブの `Pin target to macosArm64 (#494 Phase 1 probe)` step を削除。
- `.github/workflows/self-host-smoke.yml` — `macos-self-host` ジョブの同じ probe step を削除。
- `.claude/skills/kolt-usage/SKILL.md`（存在する場合） — `--target` と `kolt test` の host-default semantic を記載。
- `docs/release-notes/v0.24.md` — 新規ファイル。 breaking change の文面と `--target` 追加を 5〜7 行で書く（memory feedback_release_notes_user_focused に従い user 向け命令形）。

## System Flows

### `kolt test` での effective target 決定フロー

```mermaid
flowchart TD
    Start([kolt test 呼出]) --> ParseFlag[parseTargetFlag]
    ParseFlag -->|invalid| FailValidation[EXIT_USAGE_ERROR plus accepted 値一覧]
    ParseFlag -->|override 抽出済| ResolvePolicy{override 指定あり?}
    ResolvePolicy -->|Yes| UseOverride[effective is override]
    ResolvePolicy -->|No| TestCommand{command is test?}
    TestCommand -->|No build| UseConfigTarget[effective is build target]
    TestCommand -->|Yes| TargetJvm{build target is jvm?}
    TargetJvm -->|Yes| UseConfigTarget
    TargetJvm -->|No| HostDetect[detectHostTarget]
    HostDetect -->|unknown| WarnFallback[warning plus effective is build target]
    HostDetect -->|known host| HostMatch{host is build target?}
    HostMatch -->|Yes| UseConfigTarget
    HostMatch -->|No| NoticeSwitch[notice plus effective is host]
    UseOverride --> ApplyCopy[config copy build copy target is effective]
    UseConfigTarget --> ApplyCopy
    NoticeSwitch --> ApplyCopy
    WarnFallback --> ApplyCopy
    ApplyCopy --> Downstream[既存 cinterop build resolve 経路]
```

**Key flow decisions**:

- explicit `--target` は policy をバイパスする（Req 3.3）。 notice も抑止される（Req 5.3）。
- `kolt build` 側は `TestCommand` 分岐で `No` に流れ、 host-default も jvm 例外も走らない（Req 3.4 / 6.2）。
- unknown host は fallback して `[build] target` を使うが warning を出す（Req 4.2 / 4.3）。

## Requirements Traceability

| Requirement | Summary | Components | Interfaces | Flows |
|-------------|---------|------------|------------|-------|
| 1.1 | `kolt build --target X` 受理 | Main, TargetFlag, BuildCommands.doBuild | `parseTargetFlag(args)`, `doBuild(targetOverride)` | — |
| 1.2 | `kolt test --target X` 受理 | Main, TargetFlag, BuildCommands.doTest | `parseTargetFlag(args)`, `doTest(targetOverride)` | host-flow（override 経路） |
| 1.3 | overlay が effective target に追従 | BuildCommands (config.copy), 既存 SourceSets | `resolveEffectiveTarget`, `KoltConfig.copy()` | host-flow（ApplyCopy） |
| 1.4 | sysroot / compilerOpts / dep variant が effective target に追従 | BuildCommands (config.copy), 既存 Builder/Cinterop/NativeResolver | `KoltConfig.copy()` | host-flow（ApplyCopy） |
| 1.5 | `--release + --target` 合成 | Main（既存 profile 抽出と直交） | parseKoltArgs（既存） + parseTargetFlag | — |
| 1.6 | `--target X` / `--target=X` 等価 | TargetFlag | `parseTargetFlag` | — |
| 2.1 | 不正値の reject | TargetFlag | `parseTargetFlag → Err` | host-flow（FailValidation） |
| 2.2 | accepted 値一覧の表示 | TargetFlag | エラーメッセージ contract | — |
| 2.3 | missing value の reject | TargetFlag | `parseTargetFlag → Err` | — |
| 2.4 | overlay 不在は許容 | （既存 SourceSets の behavior 維持） | — | — |
| 3.1 | host-default 切替（test, --target 無, host 非互換） | TargetResolution | `resolveEffectiveTarget(command=test)` | host-flow（NoticeSwitch） |
| 3.2 | host-default 不発（test, --target 無, host 互換） | TargetResolution | 同上 | host-flow（HostMatch=Yes） |
| 3.3 | explicit `--target` の尊重 | TargetResolution | 同上 | host-flow（UseOverride） |
| 3.4 | build の default 不変 | TargetResolution | `resolveEffectiveTarget(command=build)` | host-flow（TestCommand=No） |
| 3.5 | jvm target は常に host-compat | TargetResolution | 同上 | host-flow（TargetJvm=Yes） |
| 4.1 | (os, arch) → target matrix | HostTarget | `detectHostTarget()` | — |
| 4.2 | unknown host fallback | TargetResolution + HostTarget | `detectHostTarget() → null` | host-flow（WarnFallback） |
| 4.3 | unknown host warning | TargetResolution | 同上 | host-flow（WarnFallback） |
| 5.1 | switch notice 出力 | BuildCommands（doTest 入口 print） | `EffectiveTarget.noticeText` | host-flow（NoticeSwitch） |
| 5.2 | エラーメッセージに target を含める | （既存 error path、 effective target 経由） | — | — |
| 5.3 | explicit 時の冗長 notice 抑止 | TargetResolution | `EffectiveTarget.noticeText == null` | host-flow（UseOverride） |
| 6.1 | host == config target で behavior 不変 | TargetResolution + 既存パス | `resolveEffectiveTarget` no-op | host-flow（HostMatch=Yes） |
| 6.2 | build default 不変 | TargetResolution | command=build no-switch | host-flow（TestCommand=No） |
| 6.3 | overlay 無しプロジェクトの不変 | （既存 SourceSets） | — | — |
| 7.1 | `/kolt-usage` 更新 | `.claude/skills/kolt-usage/SKILL.md` | docs | — |
| 7.2 | `--help` テキスト更新 | Main.usageLines() | help text | — |
| 7.3 | release notes v0.24.md | `docs/release-notes/v0.24.md` | release notes | — |
| 7.4 | 本 PR では Phase 1 probe を残置 | `.github/workflows/{unit-tests,self-host-smoke}.yml` | YAML（無変更） | — |
| 7.5 | bootstrap bump 後の follow-up PR で unit-tests probe を削除 | `.github/workflows/unit-tests.yml` | YAML | — |
| 7.6 | 同 follow-up PR で self-host-smoke の build に `--target macosArm64` を渡し probe を削除 | `.github/workflows/self-host-smoke.yml` | YAML | — |
| 8.1 | cinterop pass + switch notice の観察 assert | CI step（unit-tests / self-host-smoke） | stderr grep | — |
| 8.2 | `curl/curl.h not found` non-occurrence | CI step（同上） | stderr grep | — |
| 8.3 | 完了 gate は AC 8.1 / 8.2 の観察、 全体 job pass/fail ではない | CI policy | — | — |

## Components and Interfaces

### CLI Layer

#### `kolt.cli.TargetFlag`

| Field | Detail |
|-------|--------|
| Intent | subcommand argv から `--target X` / `--target=X` を抽出し値検証する |
| Requirements | 1.1, 1.2, 1.6, 2.1, 2.2, 2.3 |

**Responsibilities & Constraints**:

- 入力 args（subcommand 後・`--` 前の部分）から `--target` を抽出。 残りは無加工で返す。
- 値検証は `NATIVE_TARGETS ∪ {"jvm"}` 集合との membership で判定。
- 値の二重指定（`--target a --target b`）は error（既存 Scaffold.kt と同方針）。
- `--` 以後の passthrough 領域内の `--target` は無視。

**Dependencies**:

- Inbound: `kolt.cli.Main`（build/test dispatch）（P0）。
- Outbound: `kolt.config.NATIVE_TARGETS`（read-only constant）（P0）。

**Contracts**: Service [x]

##### Service Interface

```kotlin
internal data class TargetFlagResult(
  val targetOverride: String?,
  val remainingArgs: List<String>,
)

internal sealed class TargetFlagError {
  data class UnknownTarget(val value: String, val accepted: List<String>) : TargetFlagError()
  data object MissingValue : TargetFlagError()
  data class Duplicate(val first: String, val second: String) : TargetFlagError()
}

internal fun parseTargetFlag(args: List<String>): Result<TargetFlagResult, TargetFlagError>
```

- Preconditions: `args` は subcommand 名 / passthrough を含まない subcommand-level argv 片（後述の Main.kt 抽出ルールに従う）。
- Postconditions: 返り値 `remainingArgs` は `--target`/`--target=...` の両 token を除いた order 保存リスト。
- Invariants: 例外を投げない（ADR 0001）。

**Implementation Notes**:

- Integration: Main.kt の build / test dispatch から呼ぶ。 doBuild / doTest 内では呼ばない（layer を超えないため）。
- Validation: `value !in (NATIVE_TARGETS + "jvm")` → `UnknownTarget`。 `--target` 単独最終位置 → `MissingValue`。 同一値の重複指定も Duplicate（user error の早期検出）。
- Risks: parseKoltArgs の `--release` 等が subcommand 後に残るケースは既に剥がされているため衝突なし。

#### `kolt.cli.TargetResolution`

| Field | Detail |
|-------|--------|
| Intent | (config, override, command, host detection 結果) から effective target を決定する pure policy |
| Requirements | 3.1, 3.2, 3.3, 3.4, 3.5, 4.2, 4.3, 5.1, 5.3, 6.1, 6.2 |

**Responsibilities & Constraints**:

- pure 関数: IO なし、 `Result` 不使用（policy 自体は失敗しない）。
- override が non-null なら override を effective target に採用、 notice / warning なし。
- override が null かつ command == `"test"` の時のみ host-default 切替の検討。
- `command == "build"` は常に `config.build.target` を effective に採用。
- `config.build.target == "jvm"` の時は host-default 切替を抑止。
- host detection 失敗（`null`）時は `config.build.target` に fallback し warning。
- effective target が `config.build.target` と一致する場合は notice なし（no-op の通知抑止、 6.1 の no regression）。

**Dependencies**:

- Inbound: `kolt.cli.BuildCommands.doBuild` / `doTest`（P0）。
- Outbound: `kolt.tool.HostTarget.detectHostTarget`（P0）。

**Contracts**: Service [x]

##### Service Interface

```kotlin
internal data class EffectiveTarget(
  val target: String,
  val noticeText: String?,    // null when no auto-switch occurred (explicit override or no-op)
  val warningText: String?,   // non-null only on unknown-host fallback
)

internal enum class TargetCommand { Build, Test }

internal fun resolveEffectiveTarget(
  configTarget: String,
  override: String?,
  command: TargetCommand,
  hostTarget: String?,        // null = unknown host (mingw/freebsd/…)
): EffectiveTarget
```

- Preconditions: `configTarget` は kolt.toml で validate 済み（`NATIVE_TARGETS ∪ {"jvm"}` のいずれか）。 `override` も validate 済み（呼出側で parseTargetFlag 通過済み）。
- Postconditions: `target` は `override ?: hostTarget ?: configTarget` のいずれか（policy 通り）。 `noticeText` / `warningText` のいずれか・両方が null になることがある。
- Invariants: 同一入力から同一出力（pure）。

**Implementation Notes**:

- Integration: doBuild / doTest 入口で 1 回呼ぶ。 返り値の `target` で `config.copy(build = config.build.copy(target = ...))` を作る。 `noticeText` / `warningText` は stderr に 1 行出力する。
- Validation: なし（呼出側で済んでいる前提）。
- Risks: `command == "test"` かつ `override == null` かつ `hostTarget == null` の時に warning を出すが effective は `configTarget` を採用するため build は走る（Req 4.2）。

#### `kolt.cli.Main` (modified)

| Field | Detail |
|-------|--------|
| Intent | argv を kolt-level（既存）と subcommand-level（新）で 2 段階に解析し doBuild / doTest に effective target override を渡す |
| Requirements | 1.1, 1.2, 1.5, 7.2 |

**Responsibilities & Constraints**:

- `filteredArgs` から subcommand 名直後 〜 `--` 直前の slice を抽出して `parseTargetFlag` に渡す。
- `parseTargetFlag` の error は `EXIT_USAGE_ERROR` で即終了し stderr に accepted 値一覧を出す。
- `usageLines()` の flags 一覧に `--target <name>` の 1 行追加。
- `watchCommandLoop("build" / "test", ...)` 呼出にも `targetOverride` を渡す（watch 経由でも override が落ちないように）。

**Dependencies**:

- Inbound: ユーザー shell（P0）。
- Outbound: `parseTargetFlag` (P0), `doBuild` / `doTest` (P0), `watchCommandLoop` (P1)。

**Contracts**: Service [x]

#### `kolt.cli.BuildCommands` (modified)

| Field | Detail |
|-------|--------|
| Intent | doBuild / doTest が targetOverride を受け取り effectiveConfig を 1 行で構築して下流に渡す |
| Requirements | 1.3, 1.4, 1.5, 2.4, 3.1〜3.5, 4.2, 4.3, 5.1, 5.2, 5.3, 6.1〜6.3 |

**Responsibilities & Constraints**:

- 関数 signature に `targetOverride: String? = null` を追加（defaulted で既存呼出非破壊）。
- `loadProjectConfig()` 直後に `resolveEffectiveTarget(...)` を呼び、 返り値の `target` で `config.copy(build = config.build.copy(target = ...))` を行い、 以後 shadow した `config` のみを使う。
- `noticeText` は `eprintln`（kolt の既存 eprint*）に流す。 `warningText` も同経路。
- effective target を引数として下流（`runCinterop` / `Builder` 等）に渡しているコードは存在しないが、 `cinteropCommand(target = config.build.target, ...)` のように config 経由で消費しているので、 `config.copy` だけで自動で追従する（Req 1.3 / 1.4）。

**Dependencies**:

- Inbound: `Main.kt` dispatch / `WatchLoop` (P0)。
- Outbound: `TargetResolution.resolveEffectiveTarget` (P0), `HostTarget.detectHostTarget` (P0)。

**Contracts**: Service [x]

#### `kolt.cli.WatchLoop` (modified)

| Field | Detail |
|-------|--------|
| Intent | watch loop 経由でも `targetOverride` を build/test に届ける |
| Requirements | 1.1, 1.2（watch サブモード）|

**Responsibilities & Constraints**:

- `watchCommandLoop(command, useDaemon, ..., targetOverride: String? = null, ...)` の signature 追加。
- 内部の build/test 起動箇所に override を pass-through。

**Contracts**: Service [x]

### Tool Layer

#### `kolt.tool.HostTarget`

| Field | Detail |
|-------|--------|
| Intent | uname の sysname / machine 値を NATIVE_TARGETS member にマップする pure helper |
| Requirements | 4.1, 4.2 |

**Responsibilities & Constraints**:

- `detectHostTarget()`: `konancHostOs()` と `konancHostArch()` を呼んで (os, arch) tuple を構築、 内部 mapping で NATIVE_TARGETS member を返す。 unknown combination は `null`。
- mapping は `mapHostTargetPure(os: String, arch: String): String?` に分離して unit test 可能にする。
- mingw / windows host は uname で `"Linux"` 系 fallback になるため `(linux, x86_64) → linuxX64` にマップされる（Linux 上で `mingwX64` cross は別経路）。 windows host を将来サポートする時の trigger は Revalidation Triggers に列挙済み。

**Dependencies**:

- Inbound: `kolt.cli.TargetResolution` (P0)。
- Outbound: `kolt.tool.ToolchainManager.konancHostOs / konancHostArch` (P0), `kolt.config.NATIVE_TARGETS` (P0)。

**Contracts**: Service [x]

##### Service Interface

```kotlin
// Returns a NATIVE_TARGETS member when host (os, arch) maps cleanly, or null
// for unknown combinations. Callers (TargetResolution) decide whether null
// triggers a fallback + warning.
fun detectHostTarget(): String?

// Pure helper exposed for unit tests; bypasses uname IO.
internal fun mapHostTargetPure(os: String, arch: String): String?
```

- Preconditions: `os` ∈ `{"linux", "macos"}` 想定（uname 結果由来）。 それ以外は `null` を返す。
- Postconditions: 返り値が non-null なら NATIVE_TARGETS member であることを保証。

## Data Models

### Domain Model

新たな永続データなし。 in-memory only:

- `TargetFlagResult` — flag parse の結果（override + remaining args）。
- `TargetFlagError` — `UnknownTarget` / `MissingValue` / `Duplicate` の sealed ADT。
- `EffectiveTarget` — policy の結果（target + 通知文字列）。
- `TargetCommand` — `Build` / `Test` の enum（policy 入力）。

`KoltConfig` / `BuildSection` / `BuildTargetConfig` は既存定義をそのまま使う（data class の `.copy()` で in-place 置換）。

## Error Handling

### Error Strategy

- **Flag parse error**（`UnknownTarget` / `MissingValue` / `Duplicate`） → Main.kt が `EXIT_USAGE_ERROR` (`64`) で即終了。 stderr に `error: ` 行 + accepted 値一覧 / 修正ヒントを 1〜2 行。
- **Unknown host fallback** → `EffectiveTarget.warningText` に文言を持たせ、 doBuild/doTest 入口で stderr に `warning: ` 行 1 行。 ビルドは継続。
- **Host-default switch notice** → `EffectiveTarget.noticeText` に文言を持たせ、 stderr に 1 行（`info:` プレフィクス無し、 既存 kolt の `eprintln` 通常出力スタイルに合わせる）。
- **下流（cinterop / konanc）失敗** → 既存パス通り。 message に effective target を含めるのは既存 `cinterop ({entry.name}) failed with exit code X` 表記が target を含まないため別途調整するが、 既存 `cinteropOutputKlibPath` 等が `build/<target>/...` を返すのでパス由来で identify は可能（Req 5.2）。

### Error Categories and Responses

| 区分 | 起点 | 出力 | 終了コード |
|------|------|------|------------|
| User error | parseTargetFlag | stderr `error: unknown target '...'; accepted: ...` | EXIT_USAGE_ERROR |
| User error | parseTargetFlag | stderr `error: --target requires a value` | EXIT_USAGE_ERROR |
| Environment warning | TargetResolution | stderr `warning: could not detect host target; using [build] target ...` | 0（継続） |
| Auto-switch notice | TargetResolution | stderr `using host target '...' for kolt test (configured [build] target '...' is not host-compatible)` | 0（継続） |
| Downstream build/test fail | 既存 | 既存通り | 既存 EXIT_BUILD_ERROR / EXIT_TEST_ERROR |

## Testing Strategy

### Unit Tests

各テストが唯一補足する regression を明示する。

1. **`TargetFlagTest.parsesValueArgFormForBuildAndTest`** — `--target macosArm64` の取り出し regression（split form の未対応）。
2. **`TargetFlagTest.parsesValueEqualsForm`** — `--target=macosArm64` の取り出し regression（`=` 区切り未対応）。
3. **`TargetFlagTest.rejectsUnknownTargetValue`** — typo（例: `linuxX46`）が konanc 呼出まで到達してしまう regression。
4. **`TargetFlagTest.rejectsMissingValue`** — `--target` 単独最終位置で next 引数を貪欲に食う regression。
5. **`TargetFlagTest.preservesOtherArgsOrder`** — `--target X` 抽出時に隣接 argv を歪める regression。
6. **`HostTargetTest.matrixMappingForAllSupportedHosts`** — `(linux, x86_64) / (linux, aarch64) / (macos, x86_64) / (macos, aarch64)` の 4 通りが NATIVE_TARGETS に正しく落ちるかの mapping regression。
7. **`HostTargetTest.unknownHostReturnsNull`** — `(freebsd, x86_64)` 等 fallback パスの null 返却 regression。
8. **`TargetResolutionTest.explicitOverrideBypassesPolicy`** — `--target` 明示時に host 互換性判定をスキップする contract の regression。
9. **`TargetResolutionTest.testCommandSwitchesOnHostIncompatibleConfig`** — macOS host + linuxX64 config の自動切替 regression（#494 主訴の直接 mapping）。
10. **`TargetResolutionTest.testCommandKeepsHostCompatibleConfig`** — linuxX64 host + linuxX64 config の no-op 不変 regression（Req 6.1）。
11. **`TargetResolutionTest.buildCommandNeverSwitches`** — `kolt build` の自動切替混入 regression（Req 6.2）。
12. **`TargetResolutionTest.jvmTargetIsHostCompatible`** — `target = jvm` で自動切替が誤発火する regression。
13. **`TargetResolutionTest.unknownHostFallsBackWithWarning`** — `hostTarget == null` 時に warning を出しつつ `configTarget` に倒れる regression。

### Integration Tests

14. **`BuildCommandsTargetIT.doBuildAppliesOverrideToEffectiveConfig`** — `doBuild` 入口で `config.copy` 適用後、 `cinteropCommand` / `outputNativeKexePath` 等が override target に整合する regression。 政策が正しくても threading が落ちる結合バグを捕える。
15. **`BuildCommandsTargetIT.doTestHostDefaultThreadsThroughToCinterop`** — `doTest` 入口で host-default が発動した結果、 cinterop コマンドの `-target` 引数が host target になる regression。

### Workflow / Manual Tests

16. `--help` テキストに `--target` が含まれる assertion（既存 `usageLines()` snapshot test に行追加で吸収可能）。

### CI Observability Assert (Phase 2 完了 gate, Req 8)

Phase 2 を含む release が bootstrap として bump されたあとの follow-up PR（Req 7.5 / 7.6）で、 macOS unit-tests / self-host-smoke ジョブに以下の観察可能 assert を追加する。 別件 (A) macOS-portable nativeTest や (B) macOS bootstrap daemon jar 不在で全体 job が依然 red でも、 Phase 2 が cinterop blocker を本当に消したことを独立に確認する目的:

17. **`kolt test` stderr ストリーム観察** — `kolt test` 実行を `2>&1 | tee kolt-test.log` で捕捉し、 次の 2 点を assert する CI step を `macosArm64-test` ジョブに追加:
    - **Positive**: `kolt-test.log` に `generating cinterop klib for libcurl` / `libarchive` / `un` の 3 行が現れる（cinterop が 3 件とも走った証跡）。 加えて Req 5.1 の host-default 切替 notice 行が含まれる（switch が発火した証跡）。
    - **Negative**: `kolt-test.log` に `curl/curl.h` / `archive.h` を含む `file not found` 行が現れない（#494 主訴の non-occurrence）。

    両 assert は test compile が後段で失敗しても独立に成立する。 失敗した場合は Phase 2 regression として CI を red にする。

18. **`kolt build --target macosArm64` の同等 assert** — `macos-self-host` ジョブ（Req 7.6 で `--target macosArm64` 明示渡しに変更済み）でも 17 と同じ stderr 観察を入れる。 build 経路は auto-switch しないため notice 行は出ないが、 cinterop 3 件の生成と `file not found` の不在は assert する。

これらの assert が green である限り、 (A)/(B) で全体 job が red のままでも #494 の根本治療は CI で実証される。

## Migration Strategy

### Breaking change の周知

- `docs/release-notes/v0.24.md` に: 「`kolt test` のデフォルトターゲットは `[build] target` ではなく host になりました。 cross-target で test したい時は `--target <name>` を渡してください。」を 1 文。
- `/kolt-usage` skill 更新で日常の発見性を確保。

### Backwards compatibility

- linuxX64 host + linuxX64 config の従来環境では behavior bit-identical（Req 6.1 / 6.3）。
- `kolt build` は全 host で behavior bit-identical（Req 6.2）。
- v1.0 まで migration shim は入れない（CLAUDE.md 規範）。

## Supporting References

- `research.md` — 詳細な discovery log と alternatives 比較。
- ADR 0023 / 0035 — `[build] target` と `[build.targets.<name>]` の schema 根拠。
- ADR 0030 — `--release` Cargo-style 前例。
- Phase 1 probe commit `2214044` — 仮説確定の経緯。
