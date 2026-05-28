# Research & Design Decisions

## Summary

- **Feature**: `494-target-selection`
- **Discovery Scope**: Extension（既存 CLI / Config / Builder への追加）
- **Key Findings**:
  - `config.build.target` は CLI 〜 Builder 〜 Resolver 〜 cinterop の各層が直接参照する **単一 source of truth**。 ここを invocation 単位で書き換える seam を最上位（doBuild / doTest 入口）に置けば、 下流のロジックは無変更で effective target に追従する（`KoltConfig.copy(build = build.copy(target = X))`）。
  - host detection には既存の `konancHostOs()` / `konancHostArch()`（`ToolchainManager.kt`、 `internal` 可視性）が再利用可能。 新規 cinterop は不要。
  - `--release` は kolt-level boolean flag として `parseKoltArgs` で処理されている。 一方 `kolt new --target` は subcommand-level で `Scaffold.kt` が独自 parse している。 後者の precedent に従い、 `kolt build`/`kolt test` の `--target` も subcommand-level として実装する（kolt-level 化は別 issue で検討）。
  - `SourceSets.kt` の `effectiveSourceDirs` / `leafSourceDirs` は `config.build.targets[config.build.target]?.sources` を参照。 effective target を config.copy で書き換える方式と完全に整合する。

## Research Log

### Existing argv parsing pattern (`parseKoltArgs`)

- **Context**: `--target` フラグをどこで parse するか決定する必要があった。
- **Sources Consulted**: `src/nativeMain/kotlin/kolt/cli/Main.kt:155-220`, `src/nativeMain/kotlin/kolt/cli/Scaffold.kt:55-130`, `src/nativeTest/kotlin/kolt/cli/ParseKoltArgsTest.kt`.
- **Findings**:
  - `parseKoltArgs` は subcommand より前 / 後を問わず kolt-level flag（`--release` 等）を抽出し、 `filteredArgs` から strip する。 `--release` は位置非依存。
  - kolt-level flag は全て boolean。 value-taking flag は kolt-level に存在しない（`-D<key>=<value>` のみ inline value）。
  - `kolt new --target X` は `Scaffold.kt` の独自 iterator で parse される。 subcommand-level precedent。
  - 未知 kolt-level flag の検出は subcommand 出現位置までしかかからないため、 subcommand-level `--target` は KNOWN_KOLT_FLAGS と独立。
- **Implications**:
  - `--target` を kolt-level に昇格すると `parseKoltArgs` に value-taking flag handler を新設する必要があり、 加えて `Scaffold.kt` の既存パーサーと衝突する。
  - subcommand-level に置くと既存 precedent と完全整合し、 `parseKoltArgs` 無変更で済む。

### Effective target の seam（`config.build.target` の消費箇所）

- **Context**: effective target を override したい。 既存コードへの影響範囲を測定する必要があった。
- **Sources Consulted**: `src/nativeMain/kotlin/kolt/build/SourceSets.kt`, `src/nativeMain/kotlin/kolt/build/Builder.kt`, `src/nativeMain/kotlin/kolt/cli/BuildCommands.kt`, `src/nativeMain/kotlin/kolt/cli/DependencyCommands.kt`, `src/nativeMain/kotlin/kolt/resolve/NativeResolver.kt`.
- **Findings**:
  - `config.build.target` への直接参照は 8 箇所程度（grep 確認済み）。 いずれも「現在の active target」を意味として使う。
  - `KoltConfig` は data class、 `build` は `BuildSection` data class、 `target` は `String`。 `copy()` で immutable 置換可能。
  - `[build.targets.<name>]` overlay は `config.build.targets[config.build.target]?.sources` の形で active target を index key として消費。 target を書き換えれば overlay 解決も自動で追従。
- **Implications**:
  - effective target を doBuild / doTest 入口で `config.copy(build = build.copy(target = X))` で適用すれば、 下流 8 箇所は無変更で正しく動く。 surface refactor は不要。
  - この seam が無ければ 8 箇所すべてに override 引数を threading する必要があった。 copy seam が design の柱。

### Host detection 機構

- **Context**: host-native target を計算する手段。
- **Sources Consulted**: `src/nativeMain/kotlin/kolt/tool/ToolchainManager.kt:355-387`.
- **Findings**:
  - `konancHostOs()` は `uname()` の sysname を `"macos"` / `"linux"` にマップ（Darwin → macos、 それ以外 → linux）。
  - `konancHostArch()` は `uname()` の machine を `"aarch64"` / `"x86_64"` にマップ。
  - 両者 `internal` 可視性で同一 module 内から再利用可能。
- **Implications**:
  - 新規 cinterop なし。 既存関数 2 つを呼ぶだけで (os, arch) tuple が取れる。
  - mingw（Windows）は `konancHostOs()` 上は `"linux"` に fallback する。 これは macOS 以外を Linux 扱いする実装上の選択であり、 `mingwX64` host を NATIVE_TARGETS にマップする経路が現状ない。 → unknown-host fallback と warning で吸収するのが妥当。

### `kolt new --target` 既存実装

- **Context**: subcommand-level の precedent 確認。
- **Sources Consulted**: `src/nativeMain/kotlin/kolt/cli/Scaffold.kt:55-130`.
- **Findings**:
  - `arg == "--target" || arg.startsWith("--target=")` の両形式を受け付ける。
  - 値検証は scaffold 文脈の `TargetOption` list（`linuxX64` 等）で行う。
  - 値の二重指定は error として明示拒否。
- **Implications**:
  - 同一形式（`--target X` と `--target=X` の equivalence）を build/test 側でも踏襲することで、 ユーザーの mental model が一貫する。
  - 値検証ロジック自体は build/test では `NATIVE_TARGETS ∪ {"jvm"}` が判定基準なので scaffold とは独立。 共通 helper 化は scope 外。

## Architecture Pattern Evaluation

| Option | Description | Strengths | Risks / Limitations | Notes |
|--------|-------------|-----------|---------------------|-------|
| A. kolt-level value-taking flag | `parseKoltArgs` に value-taking flag handler 新設、 `KoltArgs.target` 追加、 全 subcommand へ thread。 | 位置非依存（`--release` と一貫）、 single source。 | `parseKoltArgs` API 拡張、 `Scaffold.kt` の既存 `--target` 解析と衝突 → refactor 必要、 #494 scope 超過。 | 将来選択肢として残す。 別 issue で検討。 |
| B. subcommand-level flag（採用） | build/test dispatch 直前で `parseTargetFlag(args)` を呼び、 `targetOverride: String?` を doBuild/doTest に渡す。 | `parseKoltArgs` 無変更、 `kolt new` precedent と整合、 blast radius 最小。 | 位置依存（`kolt --target X build` は不可、 `kolt build --target X` のみ）。 | `--release` の位置非依存性は捨てるが、 `kolt new --target` 既存仕様と揃う。 |
| C. config-time 解決 | kolt.toml に新 schema（`[build] host_default = true` 等）。 | CLI 引数なしで動く。 | 永続宣言と invocation override の混同、 schema 拡張、 #494 の主訴と乖離。 | 却下。 |

**選択**: B (subcommand-level)。 詳細は Design Decisions 参照。

| Option | Description | Strengths | Risks / Limitations | Notes |
|--------|-------------|-----------|---------------------|-------|
| α. `config.copy` seam | doBuild/doTest 入口で `config = config.copy(build = build.copy(target = effective))`。 | 下流 8 箇所無変更、 immutable、 test 容易。 | 入口で 1 行追加が必要。 | data class precedent と完全整合。 |
| β. effective target を引数で threading | `effectiveSourceDirs(config, target)`, `cinteropCommand(..., target)` 等の signature 変更。 | 明示的。 | 8 箇所の signature 変更、 既存呼び出し全更新、 PR 肥大化。 | 却下。 |
| γ. mutable global `EffectiveTarget` | ThreadLocal 風 holder。 | コード変更最小。 | invisible state、 test 困難、 kolt の Result + immutable 規範違反。 | 却下。 |

**選択**: α (`config.copy` seam)。

## Design Decisions

### Decision: `--target` を subcommand-level として実装

- **Context**: Req 1.1 / 1.2 は build / test が `--target` を受け付けることを要求。 既存 precedent は `kolt new --target`（subcommand-level）と `kolt --release`（kolt-level boolean）の 2 系統。
- **Alternatives Considered**: kolt-level value-taking flag（位置非依存だが API 拡張 + `Scaffold.kt` refactor が必要）、 subcommand-level（位置依存だが既存 precedent 通り）。
- **Selected Approach**: subcommand-level。 build/test それぞれの dispatch 直前で argv（subcommand 名と `--` 区切りの間）から `--target X` / `--target=X` を抽出し、 値検証後に `targetOverride: String?` として doBuild/doTest に渡す。
- **Rationale**: `parseKoltArgs` 無変更で済むため #494 の blast radius を最小化できる。 `kolt new --target` precedent と一貫し、 ユーザーの mental model も揃う。 value-taking kolt-level flag が必要になったら別 issue で `parseKoltArgs` ごと再設計する。
- **Trade-offs**: 位置依存（`kolt --target X build` は parse error になる）。 `--release` の自由度との非対称が発生。
- **Follow-up**: 将来 `--target` を kolt-level に昇格する判断が起きた場合、 KoltArgs に target を載せ、 Scaffold.kt と build/test の両方で同 source を読む形で統合する。

### Decision: effective target は `KoltConfig.copy()` で書き換える

- **Context**: Req 1.3 / 1.4 は overlay / cinterop / sysroot / dependency variant が effective target に従うことを要求。 既存コードは `config.build.target` を 8 箇所程度で直接参照。
- **Alternatives Considered**: 引数 threading（signature 変更、 全呼び出し更新）、 グローバル holder（invisible state、 規範違反）、 `config.copy()` seam。
- **Selected Approach**: doBuild / doTest 入口で `effectiveConfig = config.copy(build = config.build.copy(target = effective))` を 1 回適用し、 以後 `effectiveConfig` を下流に渡す。
- **Rationale**: kolt は immutable data class + Result 規範。 既存 8 箇所はそのままで overlay 解決・cinterop コマンド・sysroot DL・dependency variant が同じ key（`config.build.target`）を読み続けるので、 1 点書き換えで全層が integrated。
- **Trade-offs**: doBuild / doTest が `config` 引数を内部で shadow するため、 関数内で `config` と `effectiveConfig` の混在に注意が必要。 関数冒頭で elevation する規律で吸収。
- **Follow-up**: テストで「override 後の `config.build.target` が override 値である」「下流の `cinteropCommand(target = ...)` が override 値で呼ばれる」両方を assert する。

### Decision: `kolt test` の host-default は `[build] target` が host-incompatible の時のみ発動

- **Context**: Req 3.1 / 3.2 / 3.3 で `kolt test` の default semantic を再定義。 既存ユーザー（linuxX64 host + linuxX64 target）に regression を出さない要請（Req 6.1, 6.3）あり。
- **Alternatives Considered**: 常に host-default（既存 linuxX64 ユーザーにも影響、 但し host == target なら結果同一）、 host-incompatible 時のみ host-default（既存挙動を保護）、 設定で opt-in。
- **Selected Approach**: host-incompatible 時のみ自動切替。 host == target なら従来通り `[build] target` を effective target として使う（noop に等しい挙動）。
- **Rationale**: Req 6.1 / 6.3 を機械的に満たす。 linuxX64 host での behavior は invariant。 macOS host で `[build] target = "linuxX64"` のときだけ host-default が発動。 host detection 失敗時は `[build] target` に fallback（Req 4.2 / 4.3）。
- **Trade-offs**: `target = "jvm"` は常に host-compat 扱い（JAR は任意 host で実行可、 Req 3.5）。 native target 間 mismatch のみ自動切替対象。
- **Follow-up**: host 検出失敗時の warning 文言、 自動切替時の notice 文言は design で確定（テストで文言の一部を assert）。

### Decision: `--target` 値検証は早期失敗

- **Context**: Req 2 で typo / 未対応値を確実に reject することが要求された。
- **Alternatives Considered**: 値検証を konanc 呼出時まで遅延（typo を konanc エラーで surfacing）、 早期 fail-fast。
- **Selected Approach**: doBuild / doTest 入口で `NATIVE_TARGETS ∪ {"jvm"}` 判定を行い、 不正値は `EXIT_USAGE_ERROR`（既存 exit code）で即終了。 エラーメッセージは accept 値一覧を含む。
- **Rationale**: ADR 0001 と整合（fail fast）。 konanc 呼出は重い（sysroot DL 等）ので、 typo を早期に止めることでユーザーの試行錯誤コストが下がる。
- **Trade-offs**: 検証ロジックの 1 行追加で済むため明確なデメリットなし。
- **Follow-up**: テストで「不正値で非ゼロ exit + 候補一覧 stderr」「missing value で非ゼロ exit + value-required メッセージ」を assert。

## Risks & Mitigations

- **R1: doBuild / doTest 内で `config` と `effectiveConfig` の混在ミス** — 関数冒頭で `val config = resolveEffectiveConfig(rawConfig, ...).getOrElse { return Err(it) }` の形で **shadow & overwrite** し、 関数内に raw config を残さない。 test で「override 後の `config.build.target` を assert」する canary を 1 件入れる。
- **R2: `watchCommandLoop` 経由の build/test で override が落ちる** — `watch` モードは Main.kt から `watchCommandLoop("build", useDaemon, profile = ...)` に dispatch されている。 `target` 引数も同様に thread する必要あり。 設計で signature 変更を明示。
- **R3: `kolt test --target` で cross-target kexe を作って exec が失敗する** — Req 3.3 通り `--target` は explicit user choice として尊重。 kexe exec 失敗の処理は OS の execve エラーで naturally 失敗するため、 追加 guard は入れない。 release notes で「cross-target で test は run できない」と明示。
- **R4: `kolt build --target=jvm` で `[build.targets.jvm]` overlay が無い場合** — Req 2.4 通り overlay 不在は許容、 base sources のみで進む。 jvm 自体が `NATIVE_TARGETS` に含まれないため `[build.targets.jvm]` は元々想定されていないが、 統一 schema として overlay 不在 = no-op 扱い。

## References

- ADR 0023 / 0035 — `[build] target` 必須化と `[build.targets.<name>]` overlay schema（`SourceSets.kt` の根拠）。
- ADR 0030 — Cargo-style `--release` profile precedent。
- `cargo` build/test --target 仕様（Cargo の precedent。 公式ドキュメント参照）。
- Phase 1 probe commit `2214044` — 仮説確定の根拠。
- #494 GitHub issue — 原問題の症状記述。
