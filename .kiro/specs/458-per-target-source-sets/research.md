# Research & Design Decisions — 458-per-target-source-sets

## Summary
- **Feature**: `458-per-target-source-sets`
- **Discovery Scope**: Extension（既存 build パイプラインへのソース選択追加）
- **Key Findings**:
  - 単一ターゲットの expect/actual は安定フラグ `-Xmulti-platform` + `-Xcommon-sources` で成立し、不安定な HMPP フラグ（`-Xfragment-refines` / `-Xfragment-sources`）に触れない。konanc 2.3.20 で確認済み。
  - ビルドキャッシュ（mtime, ADR 0007）と native daemon fingerprint は、選択した dir 集合だけを入力にすれば無変更で R5 を満たす。`newestMtime()` は与えた dir しか walk しない。
  - `[build.targets.X]` テーブルの parse plumbing（`RawBuildSection.targets` / `BuildTargetEntry`）が ADR 0023 §3 で既に予約済み。`sources` フィールド追加 + selection ロジックで最小実装できる。

## Research Log

### ソース解決から konanc 引数までの経路
- **Context**: leaf 選択をどこに差し込むか確定するため。
- **Sources Consulted**: `Builder.kt`（`nativeLibraryCommand` L125-152 / `nativeTestLibraryCommand` L193-221）, `BuildCommands.kt`（JVM `expandKotlinSources` L554, native cache L662-670, test cache L1099-1105 / L1287-1295）, `FileSystem.kt`（`expandKotlinSources` L331-346, `newestMtime` L206-224）。
- **Findings**:
  - native は `config.build.sources` を **dir 文字列のまま** konanc に渡す（konanc が walk）。JVM は `expandKotlinSources` で `.kt` ファイルに展開してから渡す。
  - `-target` は `konanTargetGradleName(config.build.target)` から組まれる（Builder.kt 各 command）。**`kolt build --target=` CLI フラグは未実装** — ターゲットは kolt.toml の `[build] target` のみ由来。
  - build/test の mtime キャッシュは `newestMtime(config.build.sources)` を入力に持つ（BuildCommands.kt L666 / L1099 / L1287）。
- **Implications**: 選択は「dir リストを effective なものに絞る単一関数」を作り、(a) konanc 引数組み立て、(b) `newestMtime` 呼び出し の両方を必ずその関数経由にすれば、キャッシュ正しさ（R5）が自動的に従う。

### 単一ターゲット expect/actual に必要なフラグ
- **Context**: steering の「single-target expect/actual は HMPP フラグ不要」という主張の検証（要件 R2 の土台）。
- **Sources Consulted**: `konanc -X`（toolchains/konanc/2.3.20 と 2.1.0 両方）。
- **Findings**:
  - `-Xmulti-platform` = "Enable language support for multiplatform projects."（expect/actual キーワードを許可）。
  - `-Xcommon-sources=<path>` = "Sources of the common module that need to be compiled together with this module in multiplatform mode."（どのソースが common module かを指定）。**dir 形式の引数を受け付ける**（独立レビューで実測確認）。
  - `-Xfragment-refines` / `-Xfragment-sources` / `-Xfragments` は HMPP（複数ターゲット同時）専用で、本機能では**使わない**。
  - **重要（独立レビューで実測訂正）**: konanc 2.0+ は「ソースから multiplatform library を**直接生成**すること」を禁止する（`error: producing a multiplatform library directly from sources is not allowed since language version 2.0`）。よって common+leaf を 1 回の konanc 呼び出しで直接成果物にする単一パスは**通らない**（file 引数でも dir 引数でも同じ）。
  - MP フラグは **2 段階ビルドの Stage 1（klib 生成、`-p library -nopack`）に付ける**。これは kolt の native ビルドが既に取っている構造（`nativeLibraryCommand` → klib、`nativeLinkCommand` → `-p program -Xinclude=<klib>`）。レビューで `Stage1: konanc -target linux_x64 <common> <leaf> -p library -nopack -Xmulti-platform -Xcommon-sources=<common> -o klib` → `Stage2: konanc -target linux_x64 -p program -e <main> -Xinclude=klib -o app` が端から端まで成功し `.kexe` 実行も確認済み。
  - `main` から到達するソースは Stage 1（klib）側に置く必要がある。leaf を Stage 2 で緩く足すと common 宣言が unresolved になる。
- **Implications**: MP フラグの挿入点は **Stage 1 の `nativeLibraryCommand` / `nativeTestLibraryCommand` のみ**。link stage（Stage 2）は無変更。`-Xfragment-*` 不要 → steering の却下理由（HMPP フラグ不安定）と衝突しない。ADR 0035 の結論（HMPP 回避・単一ターゲット expect/actual 可）は成立するが、コンパイルモデルは「単一パス」ではなく「2 段階の Stage 1 にフラグ付与」。`-Xcommon-sources` dir 対応が確認できたので、native の dir 渡しのままで足りる（ファイル展開フォールバック不要）。

### キャッシュと daemon への影響
- **Context**: 選択導入で stale cache / stale daemon の regression が出ないか（R5、[[feedback_perf_inversion_dig_state]] / [[feedback_daemon_launch_field_fingerprint]] 系の懸念）。
- **Findings**:
  - `newestMtime()` は渡した dir 内の `.kt` のみ走査。除外 leaf を渡さなければ、その変更は `sources_newest_mtime` に反映されず再ビルドを誘発しない（R5.1 OK）。common / 選択 leaf を渡せば変更は反映される（R5.2 OK）。
  - native daemon の socket fingerprint（`daemonInputsFingerprint`）は plugins + Kotlin version のみ。ソースパス・target を含まないが、ソースは compile 時に konanc 引数として渡るため、target 別に異なるソースを渡しても daemon は透過。fingerprint 更新は不要。
- **Implications**: キャッシュ・daemon に新規フィールドは不要。ただし「effective source dir をキャッシュ入力と compile 入力の両方で必ず一致させる」ことが正しさの条件。

## Architecture Pattern Evaluation

| Option | Description | Strengths | Risks / Limitations | Notes |
|--------|-------------|-----------|---------------------|-------|
| A. `[build.targets.X] sources` augment（採用） | scalar `[build] target` が active を選択。`[build.targets.X]` テーブルが per-target の追加ソース dir を宣言。active の table の sources を `[build] sources`（=common）に併合 | self-describing（kolt.toml だけで決まる、ADR 0023 driver に一致）。予約済み plumbing 再利用。release の sed-target パターン（#83/#82）にそのまま乗る | ADR 0023 §3 の「scalar XOR tables 排他」「>1 table 拒否」を改訂する必要（= ADR 0035 が follow-on として実施） | |
| B. ディレクトリ命名規約（不採用） | `commonMain` の兄弟に `linuxMain` 等を規約で自動検出 | config 追加ゼロ | 規約をハードコード、magic、self-describing でない。ユーザーが任意 dir を列挙する現行 `sources` と整合しない | kolt の「self-describing toml」価値に反する |
| C. plain 重複宣言（expect/actual なし） | leaf に同名 top-level 宣言。1 leaf だけコンパイルされるので衝突しない | `-Xmulti-platform` 不要、最小 | コンパイル時に「全 expect に actual」保証が無い。ユーザーは expect/actual を明示的に希望 | 機構は A と同じ。expect/actual 有効化は A に内包し、規約 C も許容できる |

## Design Decisions

### Decision: per-target ソースは `[build.targets.X] sources` で宣言、scalar target が active を選択
- **Context**: 共有/leaf 分割の宣言面（R1, R3）。
- **Alternatives Considered**:
  1. A: `[build.targets.X] sources` augment（self-describing config）
  2. B: ディレクトリ命名規約（magic）
- **Selected Approach**: `[build] target = "X"` は従来どおり active ターゲットの選択子。`[build.targets.Y] sources = [...]` は per-target の追加ソース dir 宣言。effective source dirs = `[build] sources` + `[build.targets.<active>].sources`（無ければ空）。非 active の table は target 名検証のみ行い、コンパイルには寄与しない。
- **Rationale**: kolt.toml だけで成果物が決まる（ADR 0023 の主要 driver）。release CI が target scalar を sed 置換するだけで leaf も切り替わる（#83/#82 パターンと整合）。予約済み plumbing を活かし最小。`--target` フラグ未実装に依存しない。
- **Trade-offs**: ADR 0023 §3 の排他規則を改訂（ADR 0035）。multi-target 同時ビルドは依然不可（scope 内）。
- **Follow-up**: `-Xcommon-sources` が dir 引数を受けるか実装時に確認（native は dir 渡し前提。不可なら `expandKotlinSources` でファイル展開）。

### Decision: expect/actual は分割宣言があるときだけ `-Xmulti-platform` + `-Xcommon-sources` を付与
- **Context**: R2（expect/actual 解決）と R3（既存無変更）の両立。
- **Selected Approach**: 分割を宣言したプロジェクトでのみ、**Stage 1（klib）コマンド**で `[build] sources`（common）を `-Xcommon-sources=<dir>` 指定し `-Xmulti-platform` を付ける。link stage は無変更。分割が無い既存プロジェクトはフラグを付けず従来と完全に同一。
- **Rationale**: 既存単一ソースプロジェクトの挙動・成果物を保つ（R3.2）。フラグは分割導入の対価としてのみ発生。kolt は既に 2 段階なので挿入点が自然。
- **Trade-offs**: フラグ付与の有無がビルドモードを分岐させる（条件分岐 1 箇所）。
- **Follow-up**: `-Xexpect-actual-classes`（Beta、expect/actual class 用）が必要になるかは #459 の実装形（class vs top-level fun）次第。#458 では top-level fun/val の expect/actual を seam proof とし、class 版は必要時に follow-up。JVM 経路（`CompileRequest.extraArgs` / `checkCommand`）も同じ条件で MP フラグを付与する（free 引数がファイルなので `-Xcommon-sources` もファイル粒度で揃える）。

## Risks & Mitigations
- effective source dir がキャッシュ入力と compile 入力でズレると stale cache → **単一の `effectiveSourceDirs()` 関数を唯一の供給源にし、native build/test・JVM build/test の全 `newestMtime` 呼び出しと全 compile 経路から呼ぶ**。[[feedback_perf_inversion_dig_state]] の教訓に沿い、検証時は build dir を ls/diff。
- MP フラグを誤って Stage 2（link）や単一パスに付ける → konanc 2.0+ が「ソースから MP lib 直接生成」を拒否するため RED で即座に露見。挿入点は Stage 1 klib コマンドのみと固定。
- 既存プロジェクトへの意図せぬフラグ混入 → 分割宣言が無いときはフラグを一切付けない条件分岐をテストで固定（R3.1/R3.2）。
- ADR 0023 §3 改訂で過去の parse テスト（>1 table 拒否、scalar XOR tables、1 table→scalar de-sugar）が変わる → 当該テストを ADR 0035 の新規則に合わせて置換（削除でなく）。tables-only（scalar 無し）は新規則では「[build] target required」ハードエラー。

## References
- ADR 0023 §3 — `[build.targets.X]` 予約面（本 follow-on が改訂）
- ADR 0007 — mtime build cache（入力に effective source dir を使う）
- ADR 0024 — native compiler daemon（fingerprint 無変更を確認）
- ADR 0014 — native two-stage library link（引数組み立ての対象 command）
- `.kiro/steering/kolt-target-model.md` — single-target expect/actual 解禁方針（2026-05-26 更新）
- konanc 2.3.20 `-X` 出力 — `-Xmulti-platform` / `-Xcommon-sources` / `-Xfragment-*` の区別
