# Design Document — 458-per-target-source-sets

## Overview

**Purpose**: kolt のビルドに、ソースを共有セット（`[build] sources`）とターゲット別 leaf セット（`[build.targets.X] sources`）へ分割し、解決済みの単一ターゲットに対して「共有 + 一致 leaf」だけをコンパイルする能力を与える。これにより OS 専用シンボル（inotify / kqueue 等）を 1 リポジトリに同居させ、`expect` / `actual` による分岐を単一ターゲットコンパイル内で成立させる。

**Users**: kolt 利用者、特に複数 native ターゲットを 1 プロジェクトで扱う開発者。直近の consumer は kolt 自身（#459 の file watching を inotify/kqueue に分割）。

**Impact**: ビルドパイプラインのソース解決に「ターゲット別 leaf の選択」段を 1 つ追加する。分割を宣言しない既存プロジェクトの挙動・成果物は完全に不変。`[build.targets.X]` の予約面（ADR 0023 §3）を ADR 0035 が follow-on として実装に進める。

### Goals
- 解決済みターゲットに対し「共有 + 一致 leaf」のみコンパイルし、他 leaf を除外する（R1）。
- 共有に `expect`、leaf に `actual` を置いた分割が単一ターゲットでコンパイル成功する（R2）。
- 分割を持たない既存プロジェクトを完全無変更に保つ（R3）。
- build / test で同一の選択規則を適用する（R4）。
- 選択を反映したビルドキャッシュの正しさを保つ（R5）。
- 不正・不一致の宣言を例外でなく診断で報告する（R6）。

### Non-Goals
- 複数ターゲットの同時ビルド、HMPP fragment フラグ、intermediate source-set 階層（v2+、`kolt-target-model.md`）。
- ターゲット別 dependencies / cinterop / `test_sources`（#458 は per-target `sources` のみ。必要時 follow-on）。
- file watching の inotify→kqueue 実装そのもの（#459）。
- `kolt build --target=<value>` フラグ（未実装、本機能は解決済み effective target に依存し、フラグ有無に非依存）。

## Boundary Commitments

### This Spec Owns
- `[build.targets.X] sources` の schema 追加と parse（`BuildTargetEntry` 拡張、`resolveEffectiveTarget` 改訂）。
- 「effective source dirs = 共有 + active leaf」を算出する単一の純粋関数群。
- native build / test の konanc 引数組み立てにおける、effective dirs の使用と分割時の `-Xmulti-platform` / `-Xcommon-sources` 付与。
- JVM build / test の同等の配線。
- ビルドキャッシュの mtime 入力を effective dirs に揃えること。

### Out of Boundary
- 実際の OS 分岐コード（#459 file watch、#460 import）。
- cinterop `.def` の per-target opts（#461）、toolchain/self-update の OS 検出（#462）、CI（#463）。
- native daemon の fingerprint（ソース非依存のため無変更、research.md 参照）。

### Allowed Dependencies
- `kolt.config`（型・parse）。`kolt.build`（command 組み立て、cache）。`kolt.infra.FileSystem`（`expandKotlinSources` / `newestMtime`）。
- 依存方向: Config（types/parse） → build/SourceSets（pure） → Builder / BuildCommands（orchestration）。逆流禁止。

### Revalidation Triggers
- effective source dir の算出規則が変わる → cache 入力・compile 入力の両 consumer を再確認。
- `-Xmulti-platform` / `-Xcommon-sources` 付与条件が変わる → 既存無変更（R3）の回帰確認。
- `[build.targets.X]` の field vocabulary 拡張（test_sources / cinterop 等）→ ADR 0035 と本 spec の再検討。

## Architecture

### Existing Architecture Analysis
- native build は `config.build.sources` を **dir 文字列のまま** konanc に渡す（`Builder.kt` `nativeLibraryCommand` / `nativeTestLibraryCommand`）。JVM は `expandKotlinSources` で `.kt` 展開後に渡す（`BuildCommands.kt`）。
- ターゲットは kolt.toml の `[build] target` のみ由来（`konanTargetGradleName(config.build.target)`）。CLI フラグ override は無い。
- mtime キャッシュ（ADR 0007）は `newestMtime(config.build.sources)` を入力に持つ。`newestMtime` は与えた dir しか走査しない。
- `[build.targets.X]` は `RawBuildSection.targets: Map<String, BuildTargetEntry>` として既に parse され、`resolveEffectiveTarget` が「scalar XOR tables」「>1 table 拒否」「1 table を scalar へ de-sugar」を行う（ADR 0023 §3）。

### Architecture Pattern & Boundary Map

```mermaid
graph TB
    KoltToml[kolt toml] --> Parse[Config parseConfig]
    Parse --> Cfg[KoltConfig build target plus targets]
    Cfg --> SS[SourceSets pure functions]
    SS --> Eff[effectiveSourceDirs]
    SS --> Split[isPlatformSplit]
    SS --> Common[commonSourceArgs]
    Eff --> Builder[Builder native commands]
    Split --> Builder
    Common --> Builder
    Eff --> Cache[Build and Test cache newestMtime]
    Eff --> Jvm[JVM CompileRequest sources]
    Split --> Jvm
    Builder --> Konanc[konanc invocation]
```

**Key Decisions**:
- 単一チョークポイント `SourceSets`（新規・純粋）が effective dirs と分割判定を供給。compile 入力と cache 入力の両方が必ずこれを経由 → R5 の正しさが構造的に従う。
- `[build] target`（scalar）は active ターゲットの単一の選択子。`[build.targets.X] sources` は per-target の追加ソース宣言（複数可・additive）。active table の sources を共有 sources に併合。
- expect/actual は分割宣言があるときだけ `-Xmulti-platform` + `-Xcommon-sources`（共有=common module）で有効化。非分割は完全無変更。
- **MP フラグは 2 段階ビルドの Stage 1（klib 生成）にのみ付与する**。konanc 2.0+ は「ソースから multiplatform library を直接生成」を禁止するため、単一パスでは通らない（research.md で実測）。link stage は無変更。`-Xcommon-sources` は dir 引数を受ける（native の dir 渡しのまま、確認済み）。

### Technology Stack
| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| CLI / Build | Kotlin/Native (kolt) | source 選択・引数組み立て | 既存 |
| Compiler | konanc 2.3.20 | `-Xmulti-platform` / `-Xcommon-sources` | 安定フラグ。`-Xfragment-*`（HMPP）は不使用（research.md 検証済み） |

## File Structure Plan

### New Files
```
src/nativeMain/kotlin/kolt/build/SourceSets.kt   # 純粋関数: commonSourceDirs / leafSourceDirs /
                                                 # effectiveSourceDirs / isPlatformSplit / commonSourceArgs
docs/adr/0035-single-target-expect-actual-and-per-target-sources.md  # 方針の正式化
```

### Modified Files
- `src/nativeMain/kotlin/kolt/config/Config.kt` — `BuildTargetEntry`（`internal`）の `unused` を `sources: List<String>` に置換。**新規 public 型 `BuildTargetConfig(val sources: List<String>)`** を追加し `BuildSection.targets: Map<String, BuildTargetConfig>` で公開。`resolveEffectiveTarget` を「scalar=active 選択子（必須）/ tables=additive・複数可」へ改訂（現行の scalar-XOR-tables 排他・>1 table 拒否・1 table→scalar de-sugar の 3 分岐を置換）。**tables だけで scalar 無しは「[build] target is required」ハードエラー**。parseConfig の lift に target 名検証（key ∈ VALID_TARGETS）を追加。
- `src/nativeMain/kotlin/kolt/build/Builder.kt` — `nativeLibraryCommand` / `nativeTestLibraryCommand`（**Stage 1 klib**）の free ソース引数を `effectiveSourceDirs` へ。分割時のみ `-Xmulti-platform` と `-Xcommon-sources`（共有 dirs）を付与。`nativeLinkCommand` / `nativeTestLinkCommand`（Stage 2）は無変更。JVM の `checkCommand` も effective 化 + 分割時 MP フラグ。
- `src/nativeMain/kotlin/kolt/cli/BuildCommands.kt` — `newestMtime(config.build.sources)` を `newestMtime(effectiveSourceDirs(config))` に揃える（**4 箇所: JVM build / native build / JVM test / native test**）。JVM の **build** compile の `CompileRequest.sources`（`expandKotlinSources(effectiveSourceDirs)`）と `CompileRequest.extraArgs`（分割時 MP フラグ）を更新。JVM の **test** compile は test ソースを既ビルドの main bytecode（classpath 上）に対してコンパイルし、common/leaf ソースを再コンパイルしない（expect/actual は build 時に actual 化済み）ため MP フラグは付けない。JVM test の cache 入力は effective dirs に揃える（4 箇所のうちの 1 つ）。`testSourcesNewestMtime` は per-target test_sources が非対象なので `config.build.testSources` ベースのまま。
- `docs/adr/0023-target-and-kind-schema.md` — §3 が ADR 0035 に supersede された旨を Related に追記（実施済み）。

### Test Files
- `src/nativeTest/kotlin/kolt/build/SourceSetsTest.kt` — effective/leaf/split のユニット。
- `src/nativeTest/kotlin/kolt/config/ConfigTest.kt`（既存）— `[build.targets.X] sources` parse、scalar+tables 併存、target 名検証、無 leaf 既存形の無変更。
- `src/nativeTest/kotlin/kolt/build/BuilderTest.kt`（既存）— 分割時/非分割時の konanc 引数（MP フラグ有無、common-sources、active leaf のみ含む）。

## System Flows

ソース選択 → 引数組み立ての分岐:

```mermaid
flowchart TD
    Start[build or test invocation] --> Resolve[resolve active target from build target]
    Resolve --> Eff[effectiveSourceDirs equals common plus active leaf]
    Eff --> Split{isPlatformSplit}
    Split -- no --> Plain[konanc args common dirs only no MP flags]
    Split -- yes --> Mp[konanc args common plus active leaf with Xmulti-platform and Xcommon-sources common]
    Plain --> Cache[newestMtime over effective dirs]
    Mp --> Cache
```

**Key Decisions**: `isPlatformSplit` はプロジェクトが `[build.targets.*] sources` を 1 つでも宣言しているかで判定。active target の table が**存在しない**場合も、table が**あるが空**の場合も、分割プロジェクトなら MP モードで common のみ（+ test sources）をコンパイルする（common に expect があれば actual 欠落をコンパイラが検出 → R2.2）。MP フラグは Stage 1 klib コマンドに付与。

## Requirements Traceability
| Requirement | Summary | Components | Interfaces | Flows |
|-------------|---------|------------|------------|-------|
| 1.1, 1.2, 1.4 | 共有+一致leafのみ選択、他除外 | SourceSets, Builder | `effectiveSourceDirs`, `leafSourceDirs` | 選択フロー |
| 1.3 | 1 invocation 1 leaf | Config, SourceSets | `resolveEffectiveTarget` | 選択フロー |
| 2.1 | expect/actual 解決 | Builder | `-Xmulti-platform` + `-Xcommon-sources` | MP 分岐 |
| 2.2 | actual 欠落は診断 | Builder/backend | konanc エラー伝播（no throw） | MP 分岐 |
| 3.1, 3.2 | 既存無変更 | SourceSets, Builder | `isPlatformSplit` gate | 非分割分岐 |
| 4.1 | build/test 同一規則 | Builder, BuildCommands | `nativeTestLibraryCommand` | 選択フロー |
| 5.1, 5.2 | キャッシュ正しさ | BuildCommands | `newestMtime(effectiveSourceDirs)` | cache |
| 6.1 | 宣言検証・診断 | Config | `ConfigError.ParseFailed` | parse |

## Components and Interfaces

| Component | Domain/Layer | Intent | Req Coverage | Key Dependencies | Contracts |
|-----------|--------------|--------|--------------|------------------|-----------|
| SourceSets | build (pure) | effective/leaf/共有 dirs と分割判定の単一供給源 | 1.1,1.2,1.4,3.1,5.1,5.2 | Config 型 (P0) | Service |
| Config 改訂 | config | per-target sources の schema/parse/検証 | 1.3,6.1 | ktoml (P0) | Service, State |
| Builder 配線 | build | konanc 引数に effective dirs + MP フラグ | 2.1,2.2,3.2,4.1 | SourceSets (P0) | Service |

### build (pure)

#### SourceSets

| Field | Detail |
|-------|--------|
| Intent | 解決済みターゲットに対する共有/leaf/effective dirs と分割判定を純粋に算出 |
| Requirements | 1.1, 1.2, 1.4, 3.1, 5.1, 5.2 |

**Responsibilities & Constraints**
- compile 入力と cache 入力の唯一の供給源。両者がこれを経由することで R5 を構造的に保証。
- 純粋関数のみ（IO なし）。例外を投げない。

##### Service Interface
```kotlin
// 共有ソース dir（= [build] sources）。
fun commonSourceDirs(config: KoltConfig): List<String>

// active ターゲット（config.build.target）の leaf dir。宣言が無ければ空。
fun leafSourceDirs(config: KoltConfig): List<String>

// 共有 + active leaf。compile/cache の両方がこれを使う。
fun effectiveSourceDirs(config: KoltConfig): List<String>

// プロジェクトが [build.targets.*] sources を 1 つでも宣言しているか。
// true のとき konanc に -Xmulti-platform / -Xcommon-sources を付ける。
fun isPlatformSplit(config: KoltConfig): Boolean
```
- Preconditions: `config.build.target ∈ VALID_TARGETS`（parse 済み）。
- Postconditions: `effectiveSourceDirs == commonSourceDirs + leafSourceDirs`。非分割時 `leafSourceDirs == []`。
- Invariants: 入力 config が同じなら出力は決定的。

### config

#### Config 改訂

| Field | Detail |
|-------|--------|
| Intent | `[build.targets.X] sources` の schema・parse・検証 |
| Requirements | 1.3, 6.1 |

**Responsibilities & Constraints**
- `[build] target`（scalar）を active 選択子として必須化。`[build.targets.X]` は additive な per-target sources 宣言（複数可）。
- ADR 0023 §3 の「scalar XOR tables」「>1 table 拒否」「1 table de-sugar」を置換（ADR 0035）。
- 不正な target 名・解釈不能な宣言は `ConfigError.ParseFailed`（例外なし、R6.1）。

##### State Management（schema 変更）
- `BuildTargetEntry(val sources: List<String> = emptyList())`（`unused` を置換）。
- `BuildSection.targets: Map<String, BuildTargetConfig>`（`BuildTargetConfig(val sources: List<String>)`）追加。
- `resolveEffectiveTarget`: scalar `target` を active として返す（必須）。tables は併存可・additive・複数可で、検証のみ行う。tables の各 key を `VALID_TARGETS` で検証、不正なら `ParseFailed`。**scalar 無しで tables だけは「[build] target is required」ハードエラー**（旧 1-table→scalar de-sugar は廃止）。

**Implementation Notes**
- Integration: `parseConfig` の lift で `BuildSection.targets` を埋める。
- Validation: target 名検証（6.1）。active leaf の欠落・空そのものは parse では弾かず（合法）、未解決 `expect` があればコンパイラ診断に委ねる（R2.2）。
- Risks: 既存の `resolveEffectiveTarget` 系テストが新規則で変わる → 置換（削除でなく）。

### build

#### Builder 配線

| Field | Detail |
|-------|--------|
| Intent | konanc 引数に effective dirs と分割時の MP フラグを反映 |
| Requirements | 2.1, 2.2, 3.2, 4.1 |

**Responsibilities & Constraints**
- `nativeLibraryCommand` / `nativeTestLibraryCommand`（**Stage 1 klib**）: 自由ソース引数を `effectiveSourceDirs(config)`（test は `+ testSources`）に。
- `isPlatformSplit(config)` が true のとき Stage 1 に `-Xmulti-platform` と各共有 dir への `-Xcommon-sources=<dir>` を付与。false のとき従来と完全同一の引数（R3.2）。
- link stage（`nativeLinkCommand` / `nativeTestLinkCommand`）は無変更（konanc 2.0+ は MP lib 直接生成不可なので、フラグは klib stage 限定）。
- JVM の build compile（`CompileRequest.extraArgs`）と `checkCommand` も同条件で effective 化 + MP フラグ。JVM build compile は free 引数がファイル（`expandKotlinSources`）なので `-Xcommon-sources` もファイル粒度、`checkCommand` は dir 渡しなので dir 粒度で揃える。JVM **test** compile は main bytecode に対するコンパイルのため MP フラグ対象外。

**Implementation Notes**
- Integration: `commonSourceArgs(config): List<String>`（`-Xcommon-sources=...` の組み立て）は SourceSets に置き、native/JVM 両 consumer から呼ぶ。
- Validation: 非分割で MP フラグが付かないことをテストで固定（R3）。`-Xcommon-sources` の dir 形式は native で確認済み（research.md）。
- Risks: 4 つの `newestMtime` 呼び出し（JVM/native × build/test）と JVM-test の cache site（見落としやすい）を漏れなく effective 化。

## Error Handling

### Error Strategy
- 全エラーは `Result<_, ConfigError>` / backend のエラー envelope。例外は投げない（CLAUDE.md / ADR 0001）。
- parse 段: 不正 target 名・解釈不能宣言 → `ConfigError.ParseFailed`（path/line 付き、R6.1）。
- compile 段: active leaf に actual 欠落 → konanc がエラーを返し、既存の backend エラー伝播経路で失敗として報告（R2.2）。kolt は新たな握り潰しをしない。

## Testing Strategy

### Unit Tests
- `SourceSetsTest`: 分割宣言ありで `effectiveSourceDirs == common + active leaf`、非 active leaf を含まない（1.1/1.2）。非分割で `leafSourceDirs == []` かつ `isPlatformSplit == false`（3.1）。
- `ConfigTest`: `[build] target` + 複数 `[build.targets.X] sources` の併存 parse、active table の sources 取得、不正 target 名で `ParseFailed`（1.3/6.1）。
- `ConfigTest`: tables 無しの既存 kolt.toml が従来どおり parse・無変更（3.1）。

### Integration Tests
- `BuilderTest`: 分割時の `nativeLibraryCommand` 引数に `-Xmulti-platform`・`-Xcommon-sources=<共有>`・active leaf dir が含まれ、非 active leaf を含まない（2.1）。
- `BuilderTest`: 非分割時の引数が現行と byte 同一（MP フラグ無し）（3.2）。
- `nativeTestLibraryCommand` が build と同一の選択・フラグ規則に従う（4.1）。
- **Seam proof（DoD）**: 共有に `expect fun`、linux leaf に `actual fun` を置いた最小プロジェクトを linuxX64 で実ビルドし成功する実通しテスト（2.1）。kolt の既存 2 段階ビルド（Stage 1 klib に MP フラグ → Stage 2 link）をそのまま通す。[[feedback_seam_bug_needs_real_integration_test]] に従い stub でなく実コンパイル。独立レビューが同等の手順を konanc 2.3.20 で実機確認済み。

### Cache Tests
- 非 active leaf の `.kt` 変更で再ビルドしない（5.1）。共有/active leaf 変更で再ビルドする（5.2）。実 build dir の mtime/diff で確認（[[feedback_perf_inversion_dig_state]]、WSL2 mtime 注意 [[feedback_bench_mtime_granularity]]）。
