# Requirements Document

## Introduction

kolt は現在 `[build] sources` の単一フラットなディレクトリ集合を、解決済みの単一 `target` で konanc に渡す。このため、ある OS でしか解決できないシンボル（Linux の inotify、macOS の kqueue など）を含むコードを 1 リポジトリに共存させ、ターゲットごとに対象ソースだけをコンパイルする手段が無い。Kotlin にはプリプロセッサが無く、未解決 import はそのままコンパイルエラーになるため、「実行時 if」では回避できない。

本機能は、プロジェクトのソースを **共有セット（commonMain）** と **ターゲット別の leaf セット（linuxMain / darwinMain 等）** に分割できるようにし、kolt build / test が解決済みターゲットに対して「共有セット + 一致する leaf セット」だけをコンパイルする（他の leaf は除外する）ことを可能にする。これにより `expect` / `actual` による OS 分岐が単一ターゲットのコンパイル内で成立する。これは #82（macOS 対応）の土台であり、ADR 0035 と `kolt-target-model.md` が定める「single-target expect/actual を v1 で解禁する」方針に基づく。

## Boundary Context

- **In scope**: 1 invocation で 1 leaf ターゲットをビルドする際の、共有 + ターゲット別ソースの選択。その分割上での `expect` / `actual` 解決。`kolt build` と `kolt test` の両方での一貫した選択。分割を持たない既存プロジェクトの無変更動作。分割選択を反映したビルドキャッシュの正しさ。
- **Out of scope**: 複数ターゲットの同時ビルド、ターゲット別 dependencies、intermediate source-set 階層 / HMPP fragment フラグ、`multiplatform lib` preset（いずれも v2+ 据置、`kolt-target-model.md`）。file watching の inotify→kqueue 実装そのもの（#459）。cinterop `.def` の macOS opts（#461）。
- **Adjacent expectations**: 分割の宣言方式（規約ディレクトリ名か `[build.targets.X]` テーブルの起動か）と内部構成は design / ADR 0035 で確定する。本機能は #459 以降の OS 分岐コードに「ターゲット別ソースがコンパイルされる」土台を提供する。

## Requirements

### Requirement 1: ターゲット別ソースセットの選択

**Objective:** kolt 利用者として、ソースを共有セットとターゲット別 leaf セットに分割し、ビルド対象ターゲットに合う leaf だけがコンパイルされるようにしたい。これにより、ある OS 専用のシンボルを含むコードを他ターゲットのビルドを壊さずに同居させられる。

#### Acceptance Criteria
1. When プロジェクトが共有セットと 1 つ以上のターゲット別 leaf セットに分割されている, the kolt build shall 共有セットと解決済みターゲットに対応する leaf セットのソースのみをコンパイル対象に含める。
2. When 解決済みターゲットに対応しない leaf セットが存在する, the kolt build shall それらのソースをコンパイル対象から除外する。
3. The kolt build shall 1 回の invocation につき 1 つの解決済みターゲットに対応する leaf セットだけを選択し、他ターゲットの leaf セットは選択しない。
4. The kolt build shall 解決済みターゲットの leaf セットに含まれるソースを、共有セットと同一のコンパイル単位として扱う。

### Requirement 2: 分割上での expect / actual 解決

**Objective:** kolt 利用者として、共有セットに `expect` 宣言、leaf セットに `actual` 実装を置き、ビルド対象ターゲットの `actual` だけで解決させたい。これが OS 分岐の中心手段になる。

#### Acceptance Criteria
1. When 共有セットに `expect` 宣言、解決済みターゲットの leaf セットに対応する `actual` 実装が置かれている, the kolt build shall そのターゲット向けにコンパイルを成功させる。
2. If 解決済みターゲットの leaf セットに `expect` 宣言に対応する `actual` 実装が存在しない, then the kolt build shall コンパイルエラーを失敗として（例外を投げず）利用者に報告する。

### Requirement 3: 既存プロジェクトの無変更動作

**Objective:** kolt 利用者として、ソース分割を採用していない既存プロジェクトが、本機能の導入後も従来どおりビルド・テストされることを保証したい。

#### Acceptance Criteria
1. Where プロジェクトが leaf セットへの分割を宣言していない, the kolt build shall `[build] sources` を従来どおり単一の集合としてコンパイルし、leaf 選択ロジックを適用しない。
2. Where プロジェクトが leaf セットへの分割を宣言していない, the kolt build shall コンパイラに multiplatform 関連フラグを一切付与しない。

### Requirement 4: ビルドとテストでの一貫した選択

**Objective:** kolt 利用者として、`kolt test` が `kolt build` と同じターゲット別選択規則に従い、テストコードからも `expect` / `actual` 分岐を利用できるようにしたい。

#### Acceptance Criteria
1. When `kolt test` が分割を持つプロジェクトで実行される, the kolt test shall `kolt build` と同一の規則で共有セットと解決済みターゲットの leaf セットを選択する。

### Requirement 5: 分割選択を反映したビルドキャッシュ

**Objective:** kolt 利用者として、選択されない leaf セットの変更が無駄な再ビルドを起こさず、選択されるソースの変更は確実に再ビルドを起こすようにしたい。

#### Acceptance Criteria
1. When 解決済みターゲットに選択されない leaf セットのソースが変更される, the kolt build shall 当該ターゲットの成果物を再ビルドしない。
2. When 共有セットまたは解決済みターゲットの leaf セットのソースが変更される, the kolt build shall 当該ターゲットの成果物を再ビルドする。

### Requirement 6: 分割宣言の検証と診断

**Objective:** kolt 利用者として、分割の宣言が不正・曖昧なとき、例外ではなく明確な診断で原因を知りたい。

#### Acceptance Criteria
1. If `[build.targets.X]` の宣言が不正または解釈不能である（不正なターゲット名・解釈不能な構造）, then the kolt build shall 該当箇所を示す診断を失敗として（例外を投げず）報告する。

（解決済みターゲットの leaf に `actual` が欠落する場合の扱いは R2.2 が規定する。active leaf の宣言が無い／空であること自体はエラーではなく、未解決の `expect` があればコンパイラ診断で失敗する。）
