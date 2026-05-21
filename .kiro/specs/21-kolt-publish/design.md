# Design Document: 21-kolt-publish

## Overview

**Purpose**: `kolt publish` は kolt でビルドした JVM ライブラリを汎用 Maven リポジトリ
（GitHub Packages / 社内 Nexus / GitLab / Cloudsmith）へ公開するコマンドを提供する。
`kolt.toml` の `[publish]` で公開先・座標・認証元を宣言し、機密トークンは環境変数経由で
渡す。`kolt publish` は release プロファイルでビルドし、`pom.xml` を生成し、JAR + POM +
チェックサムを認証付き HTTP PUT で配置する。

**Users**: ライブラリ作者。`kolt build` は JAR を作るが POM 生成も upload 経路も無いため、
今は Maven/Gradle に逃げるしかない。本機能でその穴を埋める。

**Impact**: 新パッケージ `kolt.publish` と新サブコマンド `publish` を追加する。`kolt.config`
に `[publish]` スキーマ、`kolt.infra` に単一ファイル HTTP PUT（`Uploader`）と md5/sha1
（`Checksums`）を追加する。既存の取得 (download) 経路・lockfile・resolver は不変。

### Goals

- `[publish]` スキーマ + 検証と、`kolt publish` サブコマンドを追加する
- `kolt.toml` メタデータから valid な最小 POM（座標 + 依存 scope）を生成する
- JAR + POM + `.md5`/`.sha1` を Maven レイアウトへ HTTP PUT で配置する
- env 経由の Basic / Bearer 公開認証を解決し、機密を一切出力に漏らさない
- 認証失敗 / バージョン衝突 / 部分失敗 / ネットワーク失敗を区別して利用者に通知する
- #447（Central）が rewrite でなく additive になるよう、POM メタデータと upload の seam を残す

### Non-Goals

- sources JAR / ZIP 書き出し（#448）、GPG 署名・Central Portal bundle・javadoc（#447）、
  Dokka（#446）
- `maven-metadata.xml` 生成、SNAPSHOT 意味論、native klib publish
- `--dry-run` / 公開プレビュー、公開前のリモート存在事前チェック、部分 upload の自動巻き戻し
- bundle-POST upload 抽象（#447 が追加する。本 spec は単一ファイル PUT のみ）

## Boundary Commitments

### This Spec Owns

- `[publish]` の TOML スキーマ（`group` / `repository` / 任意メタデータ / auth）と検証
- `PublishSection` / `PublishAuthSpec` / `PomMetadata` 型と `liftPublishSection` 検証
- 純関数 POM 生成（`kolt.publish.Pom`）と Maven レイアウトパス計算（`kolt.publish.MavenLayout`）
- 公開オーケストレーション（`kolt.publish.Publisher`）: env auth 解決 → POM 生成 → checksum
  → 順序付き upload → 結果分類・部分失敗集約
- 単一ファイル HTTP PUT（`kolt.infra.Uploader.uploadFile`）と md5/sha1（`kolt.infra.Checksums`）
- `publish` サブコマンド配線（`kolt.cli.PublishCommands` / `Main.kt` / `EXIT_PUBLISH_ERROR`）

### Out of Boundary

- sources JAR と ZIP-writer 能力（#448）。本 spec の PUT は単一ファイル PUT のみで bundle 化しない
- GPG 署名・Central Portal・javadoc（#447）、Dokka（#446）
- `maven-metadata.xml`、取得側 `[repositories.<name>]` のスキーマ・auth・fall-through 動作（#416 / ADR 0034 が所有、本 spec は触らない）
- lockfile / resolver / download 経路

### Allowed Dependencies

- `kolt.config`（`KoltConfig`、`RawCredentialField`、検証ヘルパパターン）
- `kolt.build`（`doBuild` / `BuildResult` / `outputJarPath` / `Profile`）— **ただし呼び出しは
  `kolt.cli.PublishCommands` 側に置く**（`doBuild` は現状 `kolt.cli` 在住のため、`kolt.publish`
  からの upward 依存を避ける。`kolt.publish` はビルド済み JAR パスを入力として受け取る）
- `kolt.config.RepositoryAuth` + `toHeaders()`（解決済み auth のヘッダ生成を再利用）
- `kolt.infra`（`Uploader` / `Checksums` / `getenv` ラッパ / `redactUrlUserinfo`）
- libcurl cinterop（ADR 0006）、`org.kotlincrypto.hash`（既存ファミリ）

### Revalidation Triggers

- `PublishSection` / `PublishAuthSpec` / `PomMetadata` の形状変更 → #447 が再確認
- `Uploader.uploadFile` の契約（戻り値 `UploadError` 形状）変更 → #447 の bundle upload と #448 が再確認
- `RepositoryAuth` / `toHeaders()` の変更 → 取得側 #416 と本 spec 双方
- POM 出力フォーマット（要素・scope マッピング・エスケープ）変更 → 公開済み artifact の consumer

## Architecture

### Existing Architecture Analysis

kolt は native-first CLI、`cli → build → resolve / infra` の片方向依存、責務単位パッケージ
分割、`Result<V, E>` エラー（例外禁止、ADR 0001）、ドメインエラーは sealed ADT。本機能が
乗る既存パターン:

- 設定: `RawKoltConfig`（ktoml decode）→ `parseConfig` が検証・de-sugar して公開
  `KoltConfig` を作る二層構造。`RawRepository` → `Repository`、`rejectBaseCredentialFields`、
  `RawCredentialField`（`{ literal }` / `{ env }` を「ちょうど一方」で検証）が既存テンプレート。
- 認証: `RepositoryAuth.Bearer/Basic` と `toHeaders()`（`Authorization` ヘッダ生成、`toString`
  は redact 済み）。取得側専用だが解決済み auth の表現として再利用できる。
- HTTP: `kolt.infra.downloadFile(url, destPath, headers): Result<Unit, DownloadError>`。libcurl
  easy-handle、`curl_slist` ヘッダ、`CURLINFO_RESPONSE_CODE`、`redactUrlUserinfo` を持つ。GET 専用。
- チェックサム: `kolt.infra.Sha256`（`sha256Hex` / `computeSha256`、lowercase hex）。md5/sha1 は無い。
- CLI: `Main.kt` の `when` dispatch + `KNOWN_SUBCOMMANDS_SORTED`、`ExitCode` 定数、コマンドは
  `Result<Unit, Int>` を返し eprintError/println で出力（`doFetch` パターン）。
- ビルド: `doBuild(useDaemon, profile): Result<BuildResult, Int>` と
  `outputJarPath(config, profile): String`（= `build/<profile>/<name>.jar`）。
- テスト: `kolt.infra.testfixture.LoopbackHttpServer`（GET 用、body は破棄）。

### Architecture Pattern & Boundary Map

```mermaid
graph LR
  subgraph cli
    PublishCommands
    Main
  end
  subgraph publish
    Publisher
    Pom
    MavenLayout
    PublishError
  end
  subgraph infra
    Uploader
    Checksums
    GetEnv
  end
  subgraph config
    PublishSection
    LiftPublishSection
  end
  subgraph build
    DoBuild
    OutputJarPath
  end
  Main --> PublishCommands
  PublishCommands --> DoBuild
  PublishCommands --> OutputJarPath
  PublishCommands --> Publisher
  PublishCommands --> LiftPublishSection
  Publisher --> Pom
  Publisher --> MavenLayout
  Publisher --> Checksums
  Publisher --> Uploader
  Publisher --> GetEnv
  Publisher --> PublishError
  LiftPublishSection --> PublishSection
```

**Architecture Integration**:
- **Selected pattern**: 純ドメイン（`Pom` / `MavenLayout`）+ オーケストレータ（`Publisher`）+
  I/O プリミティブ（`Uploader` / `Checksums`）の分離。research.md Option B。
- **Boundaries**: ビルドトリガは `cli.PublishCommands` に置き、`kolt.publish` は build 済み JAR
  パスを受け取るだけ（upward 依存ゼロ）。#447 は `Publisher` に bundle 経路を、#448 は sources
  JAR を、いずれも `kolt.publish` 内追加で済む。
- **Dependency direction**: `config → infra / build → publish → cli`（左ほど被依存。`kolt.publish`
  は `cli` を import しない）。
- **Steering compliance**: 例外禁止（全経路 `Result`）、責務単位分割、redact 済み `toString`、
  ADR 引用をコードに残す。

### Technology Stack

| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| CLI | Kotlin/Native linuxX64 | `publish` サブコマンド、ExitCode マップ | 既存 `kolt.cli` |
| Orchestration / Domain | Kotlin（新 `kolt.publish`） | POM 生成・レイアウト・upload 集約 | 純関数 + Result |
| HTTP | libcurl cinterop（ADR 0006） | `CURLOPT_UPLOAD` 単一ファイル PUT | `Uploader` 新規。read callback は `staticCFunction` + `StableRef`、`Expect:` 抑制、`INFILESIZE_LARGE` で固定 Content-Length |
| Hash | `org.kotlincrypto.hash:md5 = "0.2.7"` / `:sha1 = "0.2.7"` | `.md5` / `.sha1` sidecar（lowercase hex） | **Maven Central 確認済**: 既存 `sha2-256:0.2.7` の sibling として `md5:0.2.7` / `sha1:0.2.7` が存在、linuxX64 klib 同梱。bump 不要・手書き fallback 不要。注意: 0.5+ で `md5`→`md` / `sha2-256`→`sha2` に改名されるため、版を上げる時は coordinate も変える |
| Config | ktoml-core（既存） | `[publish]` decode + 検証 | `RawRepository` パターン踏襲 |

> 依存追加は kolt 自身のバージョン互換ではなく外部ライブラリ。既存 `sha2-256` のピン版を
> 不要に bump しない（既存 klib 回帰回避）。詳細な調査ノートは research.md。

## File Structure Plan

### Directory Structure

```
src/nativeMain/kotlin/kolt/
├── publish/
│   ├── Publisher.kt        # orchestrator: env auth 解決 → POM → checksum → 順序 upload → 集約
│   ├── Pom.kt              # pure: KoltConfig + PublishSection → POM XML string
│   ├── MavenLayout.kt      # pure: group/artifact/version/filename → repo path + filenames
│   └── PublishError.kt     # sealed ADT（公開フェーズのエラー）+ PublishReport
├── infra/
│   ├── Uploader.kt         # uploadFile(url, filePath, headers): Result<Unit, UploadError>
│   └── Checksums.kt        # md5Hex / sha1Hex / computeMd5 / computeSha1
└── cli/
    └── PublishCommands.kt  # doPublish(args): Result<Unit, Int> — build → publish → ExitCode/診断
```

### Modified Files

- `src/nativeMain/kotlin/kolt/config/Config.kt` — `RawPublishSection` / `PublishSection` /
  `PublishAuthSpec` / `PomMetadata` 型と `liftPublishSection` を追加し、`RawKoltConfig.publish`
  /`KoltConfig.publish` を配線。検証は `RawRepository` 系ヘルパを踏襲。
- `src/nativeMain/kotlin/kolt/cli/Main.kt` — `when` dispatch に `"publish"` を追加、
  `KNOWN_SUBCOMMANDS_SORTED` に登録。
- `src/nativeMain/kotlin/kolt/cli/ExitCode.kt` — `EXIT_PUBLISH_ERROR = 8` を追加。
- `kolt.toml`（root）— `org.kotlincrypto.hash:md5` / `:sha1` を既存 `sha2-256` と同一版で追加。
- `src/nativeTest/kotlin/kolt/infra/testfixture/LoopbackHttpServer.kt` — PUT 受信（Content-Length
  body 読み取り・保持）、パス別ステータス応答（200/401/403/409/500）、`Authorization` ヘッダ
  キャプチャを追加。
- `src/nativeInterop/cinterop/libcurl.def` — 既に `CURLOPT_UPLOAD` / `CURLOPT_READFUNCTION` /
  `CURLOPT_READDATA` / `CURLOPT_INFILESIZE_LARGE` を露出済み（research §G2 確認済み）。露出が無い
  シンボルがあれば追記。

## System Flows

### 公開シーケンス（正常系 + 早期失敗ゲート）

```mermaid
sequenceDiagram
  participant U as User
  participant PC as PublishCommands
  participant CFG as Config
  participant PUB as Publisher
  participant INF as Uploader
  participant R as Repository
  U->>PC: kolt publish
  PC->>CFG: parseConfig
  CFG-->>PC: KoltConfig + PublishSection or ConfigError
  PC->>PC: publish 欠如なら ConfigMissing で失敗
  PC->>PUB: resolvePublishAuth(spec)
  PUB-->>PC: RepositoryAuth or EnvMissing
  PC->>PC: build 前に EnvMissing なら失敗
  PC->>PC: doBuild(release) → outputJarPath
  PC->>PUB: publish(jarPath, config, publishSection, auth)
  PUB->>PUB: Pom.generatePom / Checksums
  loop jar, jar.md5, jar.sha1, pom, pom.md5, pom.sha1
    PUB->>INF: uploadFile(url, file, headers)
    INF->>R: HTTP PUT
    R-->>INF: status
    INF-->>PUB: Ok or UploadError
  end
  PUB-->>PC: PublishReport or PublishError(uploaded=...)
  PC-->>U: 成否・座標・部分失敗を stdout/stderr へ
```

**Key decisions**:
- **早期ゲート順**: config 検証 → publish 欠如チェック → **env auth 解決** → build → upload。
  env 未設定はビルド前に失敗（要件 3.4）。
- **upload 順序**: jar とそのチェックサムを先に、POM とそのチェックサムを最後に。consumer は
  POM を起点に解決するため、失敗時に「解決可能な POM だけ存在し JAR 欠落」窓を最小化する。
- **部分失敗**: いずれかの file で停止し、`PublishError` に `uploaded`（成功済みファイル列）を
  載せて返す。`uploaded` が非空なら「version は不完全で解決不能の可能性」を付記（要件 6.6）。

## Requirements Traceability

| Req | Summary | Components | Interfaces |
|-----|---------|-----------|------------|
| 1.1 | release ビルド後に公開 | PublishCommands | `doBuild(Profile.Release)` → `outputJarPath` |
| 1.2 | build 失敗で upload せず非ゼロ | PublishCommands | `doBuild` の `Err(Int)` を返す |
| 1.3 | 成功時 exit 0 + 座標報告 | PublishCommands, Publisher | `PublishReport` |
| 1.4 | 失敗時 非ゼロ + stderr 診断 | PublishCommands | `PublishError` → 診断レンダリング |
| 1.5 | 事前 build 有無に非依存 | PublishCommands | 常に `doBuild` を呼ぶ |
| 2.1 | `[publish]` group + repository、`[repositories]` 不参照 | Config | `RawPublishSection` / `liftPublishSection` |
| 2.2 | publish 欠如で失敗 | PublishCommands | `PublishError.ConfigMissing` |
| 2.3 | group 空/欠如を拒否 | Config | `liftPublishSection` |
| 2.4 | repository 空/非絶対URLを拒否 | Config | `liftPublishSection` |
| 2.5 | 任意 POM メタデータを受理 | Config | `PomMetadata` |
| 2.6 | artifactId=name, version=version | Config, Pom | `PublishSection`/`generatePom` |
| 3.1 | Bearer `token={env}` / Basic `username`+`password={env}` | Config | `PublishAuthSpec` |
| 3.2 | mutex / pair 検証 | Config | `liftPublishSection` |
| 3.3 | literal secret 拒否（no echo） | Config | `liftPublishSection` |
| 3.4 | env 未設定は build 前に失敗 | Publisher, PublishCommands | `resolvePublishAuth` |
| 3.5 | secret×非HTTPS非loopback を拒否 | Config | `liftPublishSection` |
| 3.6 | 出力に secret を出さない | Publisher, Config | `RepositoryAuth.toString` redact |
| 3.7 | Basic/Bearer で適切な Authorization | Publisher, Uploader | `RepositoryAuth.toHeaders()` |
| 4.1 | modelVersion/座標/packaging jar | Pom | `generatePom` |
| 4.2 | 通常依存→compile scope | Pom | `generatePom` |
| 4.3 | テスト依存→test scope | Pom | `generatePom` |
| 4.4 | 内部構造を POM 依存にしない | Pom | `generatePom` |
| 4.5 | 任意メタデータの emit/omit | Pom | `generatePom` |
| 5.1 | Maven レイアウトへ jar+pom | Publisher, MavenLayout | `repoFilePath` |
| 5.2 | 各 file に md5/sha1（lowercase hex） | Publisher, Checksums | `md5Hex`/`sha1Hex` |
| 5.3 | maven-metadata を出さない | Publisher | upload リストに含めない |
| 6.1 | HTTP PUT、2xx を成功 | Uploader | `uploadFile` |
| 6.2 | 401→credentials rejected | Publisher | `UploadError.HttpStatus`→`AuthRejected` |
| 6.3 | 403→no permission | Publisher | →`Forbidden` |
| 6.4 | 409→version 衝突、上書きせず | Publisher | →`VersionConflict` |
| 6.5 | 他 non-2xx→status+body | Publisher | →`UploadRejected` |
| 6.6 | 部分失敗の報告 | Publisher | `PublishError.uploaded` |
| 6.7 | connect/DNS/timeout/中断 失敗 | Uploader, Publisher | `UploadError.Network`→`NetworkFailure` |

## Components and Interfaces

| Component | Layer | Intent | Req | Key Deps (P0/P1) | Contracts |
|-----------|-------|--------|-----|------------------|-----------|
| liftPublishSection | config | `[publish]` 検証・de-sugar | 2.x, 3.1–3.3, 3.5 | RawCredentialField (P0) | State |
| Pom | publish | POM XML 生成（純） | 4.x, 2.6 | KoltConfig (P0) | Service |
| MavenLayout | publish | レイアウトパス（純） | 5.1 | — | Service |
| Publisher | publish | 公開オーケストレーション | 1.3, 3.4, 3.6–3.7, 5.x, 6.2–6.7 | Uploader (P0), Checksums (P0), Pom (P0), RepositoryAuth (P0) | Service |
| PublishError | publish | 公開エラー ADT + Report | 1.4, 6.x | — | State |
| Uploader | infra | 単一ファイル HTTP PUT | 6.1, 6.5, 6.7 | libcurl (P0) | Service |
| Checksums | infra | md5/sha1 hex | 5.2 | kotlincrypto (P0) | Service |
| PublishCommands | cli | build→publish→ExitCode | 1.1–1.5, 2.2 | doBuild (P0), Publisher (P0) | Service |

### config — liftPublishSection

**Responsibilities & Constraints**: `RawPublishSection` を検証して公開 `PublishSection` へ
de-sugar。secret は値を保持せず env 変数名のみを `PublishAuthSpec` に格納（モデルに機密を
入れない＝ redaction を型で保証）。`[publish]` 不在は valid（非公開プロジェクト）で、これは
`KoltConfig.publish = null` になる。

**Contracts**: State [x]

```kotlin
// 公開モデル（kolt.config）
data class PublishSection(
  val group: String,
  val repository: String,                 // 配置先 base URL（絶対 http(s)）
  val auth: PublishAuthSpec,              // 必須（匿名公開は非対応。不在は config 拒否）
  val pom: PomMetadata,                   // 任意メタデータ（無指定なら全 null/空）
)

sealed class PublishAuthSpec {
  data class Bearer(val tokenEnv: String) : PublishAuthSpec()
  data class Basic(val username: String, val passwordEnv: String) : PublishAuthSpec()
}

data class PomMetadata(
  val description: String? = null,
  val url: String? = null,                // プロジェクトホームページ（repository とは別）
  val licenses: List<PomLicense> = emptyList(),
  val developers: List<PomDeveloper> = emptyList(),
  val scm: PomScm? = null,
)
data class PomLicense(val name: String, val url: String? = null)
data class PomDeveloper(val name: String, val email: String? = null)
data class PomScm(val url: String? = null, val connection: String? = null)

// 検証（kolt.config 内、parseConfig から呼ぶ）
internal fun liftPublishSection(
  raw: RawPublishSection?,
  sourceFile: String,
): Result<PublishSection?, ConfigError>
```

- Preconditions: `raw` は ktoml decode 済み（`token`/`password` は `RawCredentialField`）。
- Postconditions: `group`/`repository` 非空、`repository` は絶対 http(s)、**auth は必須**
  （Bearer xor Basic、不在は拒否 — 匿名公開は非対応）かつ pair 整合、secret は `{ env }` のみ
  （literal は拒否、3.3）、`repository` が非HTTPS非loopback なら拒否（3.5、auth 必須のため secret
  は常に存在）。違反は `ConfigError.ParseFailed`（field + source file を明示、値は echo しない）。
- Invariants: `PublishSection` は機密値を保持しない（env 変数名のみ）。

**Implementation Notes**
- Integration: `RawKoltConfig.publish: RawPublishSection?` を追加し `parseConfig` で
  `liftPublishSection` を呼ぶ。`RawPublishSection` は `RawRepository` と同様、`token`/`password`
  を `RawCredentialField?`、`username`/`group`/`repository`/メタデータを素の型で持つ。
- Validation: mutex（`token` と `username`/`password` 同時設定）と pair（`username`⟺`password`）
  は `RawRepository` の相互排他検証パターンを踏襲。loopback 判定はホスト名が `127.0.0.1` /
  `::1` / `localhost`。
- Risks: `[publish].url`（POM homepage）と `repository`（配置先）のキー衝突を避けるため別名に
  確定済み（research §8）。

### publish — Pom

**Contracts**: Service [x]

```kotlin
// kolt.publish
fun generatePom(config: KoltConfig, publish: PublishSection): String
```
- Postconditions: `modelVersion=4.0.0`、`groupId=publish.group`、`artifactId=config.name`、
  `version=config.version`、`packaging=jar`（4.1, 2.6）。`config.dependencies` を `compile`、
  `config.testDependencies` を `test` scope の `<dependency>` に展開（4.2, 4.3）。`classpaths`
  / `cinterop` / `tools` は出さない（4.4）。`PomMetadata` の各項目は存在時のみ要素を出力し、
  空なら省略しても valid（4.5）。テキストは XML エスケープ（`&`<`>`"`）。
- Invariants: 依存キー `"group:artifact"` を `<groupId>`/`<artifactId>` に分割。

### publish — MavenLayout

**Contracts**: Service [x]

```kotlin
fun repoFilePath(group: String, artifact: String, version: String, fileName: String): String
fun jarFileName(artifact: String, version: String): String   // "$artifact-$version.jar"
fun pomFileName(artifact: String, version: String): String   // "$artifact-$version.pom"
```
- Postconditions: `group` のドットを `/` に変換し `"$groupPath/$artifact/$version/$fileName"`
  を返す（5.1）。upload URL は `publish.repository` 末尾 `/` を正規化して連結。

### publish — Publisher

**Responsibilities & Constraints**: ビルド済み JAR を入力に、env auth 解決・POM 生成・
checksum 計算・順序付き upload・結果分類を行う。`doBuild` は呼ばない（cli が呼ぶ）。

**Dependencies**
- Outbound: `Pom` (P0), `MavenLayout` (P0), `Checksums` (P0), `Uploader` (P0)
- Outbound: `RepositoryAuth.toHeaders()` (P0) — 解決済み auth のヘッダ生成
- External: `getenv`（infra）(P0) — env secret 解決

**Contracts**: Service [x] / State [x]

```kotlin
// env → RepositoryAuth（build 前に cli が呼ぶ。3.4）
fun resolvePublishAuth(spec: PublishAuthSpec): Result<RepositoryAuth, PublishError.EnvMissing>

// 公開本体（cli が build 後に呼ぶ）
fun publish(
  builtJarPath: String,
  config: KoltConfig,
  publish: PublishSection,
  auth: RepositoryAuth,
): Result<PublishReport, PublishError>
```
- Preconditions: `builtJarPath` は存在する release JAR。`auth` は env 解決済み。
- Postconditions: `[jar, jar.md5, jar.sha1, pom, pom.md5, pom.sha1]` の順に `uploadFile`。全 2xx
  で `PublishReport`（座標 + target + 配置ファイル列）。最初の失敗で停止し、`UploadError` を
  publish セマンティクスへ分類（401→`AuthRejected` / 403→`Forbidden` / 409→`VersionConflict` /
  他 non-2xx→`UploadRejected(status, body)` / network→`NetworkFailure`）、`uploaded` に成功済み
  列を載せて返す（6.2–6.7）。`maven-metadata.xml` は生成・送信しない（5.3）。
- Invariants: 機密は `RepositoryAuth` 内のみ、ログ・診断・例外メッセージへ出さない（3.6）。

### publish — PublishError / PublishReport

**Contracts**: State [x]

```kotlin
data class PublishReport(val coordinates: String, val repository: String, val files: List<String>)

sealed class PublishError {
  object ConfigMissing : PublishError()                                  // 2.2
  data class EnvMissing(val varName: String) : PublishError()           // 3.4
  data class AuthRejected(val target: String, val uploaded: List<String>) : PublishError()      // 6.2
  data class Forbidden(val target: String, val uploaded: List<String>) : PublishError()         // 6.3
  data class VersionConflict(val coordinates: String, val uploaded: List<String>) : PublishError() // 6.4
  data class UploadRejected(                                             // 6.5
    val target: String, val file: String, val status: Int,
    val body: String?, val uploaded: List<String>,
  ) : PublishError()
  data class NetworkFailure(                                             // 6.7
    val target: String, val file: String, val message: String, val uploaded: List<String>,
  ) : PublishError()
}
```
- `uploaded` 非空 ⇒ 部分公開。cli の診断が「version は不完全/解決不能の可能性」を付記（6.6）。

### infra — Uploader

**Responsibilities & Constraints**: 汎用 single-file HTTP PUT。publish セマンティクス（衝突等）
は知らず、HTTP ステータスをそのまま返す（分類は Publisher）。

**Contracts**: Service [x]

```kotlin
// kolt.infra
sealed class UploadError {
  data class HttpStatus(val url: String, val statusCode: Int, val responseBody: String?) : UploadError()
  data class Network(val url: String, val message: String) : UploadError()
  data class ReadFailed(val path: String) : UploadError()
}

fun uploadFile(
  url: String,
  filePath: String,
  headers: Map<String, String>? = null,
): Result<Unit, UploadError>
```
- Postconditions: 2xx で `Ok(Unit)`。非 2xx で `HttpStatus`（response body をメモリ捕捉して
  載せる、6.5）。connect/DNS/timeout/中断は `Network`（6.7）。URL は診断前に `redactUrlUserinfo`。

**Implementation Notes**
- Integration: `downloadFile` の easy-handle 構成を踏襲。`CURLOPT_UPLOAD=1` +
  `CURLOPT_READFUNCTION`（`fopen(filePath,"rb")` を `fread`）+ `CURLOPT_INFILESIZE_LARGE`（固定
  Content-Length）。response body 捕捉は `CURLOPT_WRITEFUNCTION` でメモリバッファへ。`curl_slist`
  に `headers` と `Expect:`（空、100-continue 待ち抑制）を積む。read callback は `staticCFunction`、
  状態は `StableRef` で `CURLOPT_READDATA` 経由。
- Risks: redirect 時の body 再送には `CURLOPT_SEEKFUNCTION` が要る。本機能は publish 先への直接
  PUT で redirect を想定せず、follow を有効化しない方針（research §G2）。

### infra — Checksums

**Contracts**: Service [x]

```kotlin
fun md5Hex(bytes: ByteArray): String
fun sha1Hex(bytes: ByteArray): String
fun computeMd5(filePath: String): Result<String, ChecksumError>
fun computeSha1(filePath: String): Result<String, ChecksumError>
```
- Postconditions: lowercase hex（MD5=32 桁 / SHA-1=40 桁）、ファイル名や空白を含まない（5.2）。
  `Sha256.kt` の streaming 構成を踏襲。

### cli — PublishCommands

**Contracts**: Service [x]

```kotlin
// kolt.cli
internal fun doPublish(args: List<String>): Result<Unit, Int>
```
- Postconditions: 順に (1) `parseConfig`（失敗→`EXIT_CONFIG_ERROR`）、(2) `publish` 不在→
  `ConfigMissing` 診断 + `EXIT_PUBLISH_ERROR`（2.2）、(3) `resolvePublishAuth`（`EnvMissing`→
  build 前に `EXIT_PUBLISH_ERROR`、3.4）、(4) `doBuild(useDaemon=true, Profile.Release)`（失敗→
  その exit code、1.2）、(5) `outputJarPath`、(6) `Publisher.publish` → `PublishReport` を stdout
  に座標 + target 表示し `EXIT_SUCCESS`（1.3）、`PublishError` を stderr 診断 + `EXIT_PUBLISH_ERROR`
  （1.4, 6.x）。常に build を実行（1.5）。

## Data Models

### Domain Model

- `KoltConfig.publish: PublishSection?`（`@Transient`、`RawPublishSection?` から de-sugar）。
- `PublishSection` は機密を保持しない（`PublishAuthSpec` は env 変数名のみ）。これが redaction を
  型レベルで保証する不変条件。
- POM 依存は `config.dependencies`（compile）と `config.testDependencies`（test）のみが source。
  `classpaths`/`cinterop`/`tools` は POM の対象外（4.4）。

### TOML スキーマ（`[publish]`）

```toml
[publish]
group = "com.example"
repository = "https://maven.pkg.github.com/owner/repo"
# Bearer:
token = { env = "PUBLISH_TOKEN" }
# または Basic:
# username = "owner"
# password = { env = "GITHUB_TOKEN" }
# 任意 POM メタデータ（#447 の Central 必須集合を先取り）:
description = "..."
url = "https://example.com/project"
scm = { url = "...", connection = "..." }
[[publish.licenses]]
name = "Apache-2.0"
url = "https://www.apache.org/licenses/LICENSE-2.0"
[[publish.developers]]
name = "..."
email = "..."
```

## Error Handling

### Error Strategy

全経路 `Result<V, E>`（例外禁止、ADR 0001）。`ConfigError`（parse 失敗、`EXIT_CONFIG_ERROR`）、
`PublishError`（公開フェーズ、`EXIT_PUBLISH_ERROR`）、`doBuild` の exit code（build 失敗）を
`doPublish` が一元的に ExitCode + 診断へマップ。`UploadError` は infra ローカルで、Publisher が
publish セマンティクスへ翻訳する（infra は publish を知らない）。

### Error Categories and Responses

- **設定エラー**: group/repository 欠如・非絶対URL・auth mutex/pair・literal secret・secret×非HTTPS
  → parse 時 reject、field + source file 明示、値は非表示（2.3/2.4/3.2/3.3/3.5）。
- **早期ゲート**: publish 不在（2.2）、env 未設定（3.4）は build 前に失敗。
- **認証/権限**: 401→credentials 確認、403→write 権限不足（6.2/6.3）。
- **バージョン衝突**: 409→既公開・version を上げる、上書きしない（6.4）。診断には「前回の
  publish が部分公開で終わっていた場合、リモートに既存ファイルが残っている可能性」を併記する
  （immutable repo で部分公開後に再実行すると jar 再 PUT が 409 になり 6.6 と紛らわしいため。
  事前存在チェックは要件 out-of-scope のままヒント文言で補う）。
- **その他 non-2xx**: status + server body を提示（6.5）。
- **ネットワーク**: connect/DNS/timeout/中断（6.7）。
- **部分失敗**: `uploaded` 非空時に「不完全/解決不能の可能性」を付記、非ゼロ終了（6.6）。

### Monitoring

進捗は stderr（`fetching`/`uploading <file>...` 形式に倣う）、結果は stdout。機密は全経路で
非表示（`RepositoryAuth.toString` redact + URL userinfo scrub）。

## Testing Strategy

### Unit Tests（純関数・検証中心）
- `Pom.generatePom`: 座標 + packaging（4.1）、compile/test scope マッピング（4.2/4.3）、
  classpaths/cinterop/tools 非出力（4.4）、任意メタデータの emit/omit と valid XML（4.5/2.5）、
  特殊文字の XML エスケープ。
- `MavenLayout.repoFilePath`: group ドット→スラッシュ + filename（5.1）。
- `Checksums`: 既知ベクタで md5/sha1 が lowercase hex・ファイル名無し（5.2）。
- `liftPublishSection`: group 空/欠如（2.3）、repository 空/非絶対URL（2.4）、auth キー形状と
  env-only secret（3.1）、literal secret 拒否・no echo（3.3）、mutex/pair（3.2）、secret×非HTTPS
  非loopback 拒否（3.5）、メタデータ受理（2.5）、artifactId/version 由来（2.6）。
- `resolvePublishAuth`: env 未設定/空/空白→`EnvMissing`（3.4）、Bearer/Basic への解決、`toString`
  が secret を redact（3.6）。

### Integration Tests（拡張 LoopbackHttpServer に対する PUT）
- 正常系: jar+pom+md5+sha1 を順序通り PUT、`Authorization` ヘッダ検証（3.7）、座標報告と exit 0
  （1.3/5.1/5.2/6.1）、`maven-metadata.xml` を PUT しないこと（5.3）。
- 401/403/409/500 応答 → `AuthRejected`/`Forbidden`/`VersionConflict`/`UploadRejected`（status+body）
  の各診断（6.2–6.5）。
- 部分失敗: jar+checksum 成功後 pom で失敗 → 成功/失敗ファイルと不完全警告、非ゼロ（6.6）。
- ネットワーク: 閉じたポートへ → `NetworkFailure`（6.7）。
- ゲート: build 失敗→upload せず非ゼロ（1.2）、env 未設定→build 前に失敗（3.4）、事前 build 無し
  でも実行可（1.5）。

> `LoopbackHttpServer` の PUT 拡張（body 読取・保持、パス別ステータス、ヘッダ捕捉）が integration
> の前提。実 GitHub Packages / Nexus への smoke は自動テスト対象外（手動確認）。

## Security Considerations

- 機密は `kolt.toml`/`kolt.local.toml` に literal で書けない（env 参照のみ、3.3）。`PublishSection`
  は env 変数名のみ保持し値を持たない。`RepositoryAuth.toString` と `RawCredentialField.toString`
  は redact 済み。診断の URL は `redactUrlUserinfo`。
- secret 設定時、非 loopback への非 HTTPS `repository` は parse 時に拒否（3.5）。loopback
  （`127.0.0.1`/`::1`/`localhost`）は integration テストのため許容。
- 取得側 #416 が v1.0 で見送った env 間接参照を publish 側は意図的に導入する。ADR 0032/0034
  との一貫性差分は ADR 0034 に §publish として畳み込む（research §5/§8）。設計開始前に landed
  #416 の取得側フィールド形状と ADR 0034 doc の追随を確認する。
