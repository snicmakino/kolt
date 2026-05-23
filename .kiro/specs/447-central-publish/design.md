# Design Document: 447-central-publish

## Overview

**Purpose**: `kolt publish` に **Maven Central**（Sonatype Central Portal 経由）への公開経路を
追加する。利用者が `[publish.central]` で Central 経路を選択すると、`kolt publish` は release
プロファイルでビルドした成果物（jar / pom / sources jar / stub javadoc jar）を `gpg` で detached
署名し、署名・checksum を含む Maven レイアウトの bundle zip を組み立て、Central Portal の bundle
API へ multipart アップロードし、deployment status を終端まで poll して結果を報告する。POM の
Central 必須項目は署名前に手元で enforce する。

**Users**: kolt でビルドしたライブラリを Maven Central へ公開したい作者。#21 で汎用 Maven repo へは
公開できるが、Central は PGP 署名・javadoc jar・完全 POM・Portal bundle API を要求するため公開不可
だった。本機能でその穴を埋める。

**Impact**: 新オーケストレータ `kolt.publish.CentralPublisher` と支援コンポーネント（署名・bundle
組成・stub javadoc・POM 完全性・Portal クライアント）を追加し、`kolt.infra` に multipart/bodyless
POST プリミティブを追加し、`kolt.config` の `[publish]` に `[publish.central]` を配線する。#21 の
汎用 PUT 経路（`publish()` / `Uploader`）は不変。`PublishCommands` が `publish.central` の有無で
経路を振り分ける。新規外部依存はゼロ。

### Goals
- `[publish.central]` スキーマ + 検証（公開モード既定 USER_MANAGED、任意署名鍵、Basic auth 必須）
- 成果物 4 点（jar / pom / sources / stub javadoc）の組成と、各ファイルの `.asc` 署名・md5/sha1
- Maven レイアウトの bundle zip 組み立てと Central Portal への multipart アップロード
- deployment status の終端までの poll、進捗表示、FAILED/timeout の非ゼロ報告
- POM の Central 必須項目の署名前 enforcement
- gpg 不在・署名鍵不在の preflight と、署名・認証・アップロード・検証失敗の利用者向け診断
- 一度きりの手動準備（namespace / keyserver / Portal token / CI 署名）のドキュメント

### Non-Goals
- native PGP（署名は常に外部 `gpg`）、Dokka 実 javadoc（#446、本 spec は stub）
- 汎用 PUT 経路（#21）の振る舞い変更
- 公開済みバージョンの drop / 再公開 / 上書き、Central インデックス全文検索反映の確認
- GPG 鍵生成・keyserver 登録・namespace 認証・Portal token 発行の自動化（ドキュメント化のみ）

## Boundary Commitments

### This Spec Owns
- `[publish.central]` の TOML スキーマ（`publishing` / `signing-key`）と検証、および Central 選択時の
  auth/repository 制約（`liftPublishSection` の Central 拡張）
- `CentralPublishSpec` / `PublishingMode` 型
- POM 完全性 enforcement（`kolt.publish.PomCompleteness`）と POM への `<name>` 追加
- stub javadoc jar 生成（`kolt.publish.JavadocJar`）
- GPG detached 署名と preflight（`kolt.publish.Signer`、注入可能 runner）
- Maven レイアウト bundle zip 組成（`kolt.publish.BundleAssembler`）
- Central Portal クライアント: multipart upload + status poll（`kolt.publish.PortalClient`）
- Central 公開オーケストレーション（`kolt.publish.CentralPublisher`）と進捗 sink
  （`kolt.publish.PublishProgressSink`）
- multipart / bodyless POST プリミティブ（`kolt.infra.HttpPost`）
- `PublishCommands` の経路振り分けと Central 用エラー診断、`PublishError` の Central 変種

### Out of Boundary
- 汎用 PUT 経路（`publish()` / `Uploader` / `Pom` の既存出力 / `MavenLayout` / `Checksums`）の振る舞い
  — 本 spec は **読み取り・流用のみ**で変更しない（POM `<name>` 追加を除く、下記 Revalidation 参照）
- 実 javadoc（#446）、native PGP、`gpg` 自体の鍵管理・パスフレーズ
- namespace 認証 / Portal token 発行 / keyserver 登録の自動化
- 取得側 `[repositories.<name>]` / lockfile / resolver / download 経路

### Allowed Dependencies
- `kolt.config`（`KoltConfig` / `PublishSection` / `PublishAuthSpec` / `PomMetadata` /
  `RawCredentialField` / 検証ヘルパ）
- `kolt.build`（`doBuild` / `outputJarPath` / `Profile`）— **呼び出しは `cli.PublishCommands` に置く**
  （`kolt.publish` は build 済み JAR パスを受け取るだけ。upward 依存ゼロ。#21 と同じ規約）
- `kolt.publish`（既存 `Pom` / `MavenLayout` / `SourcesJar`）
- `kolt.infra`（`ZipWriter` / `Checksums` / `Process.executeCommand` / 新規 `HttpPost` /
  `redactUrlUserinfo`）
- libcurl cinterop（ADR 0006、full header 露出）、`kotlinx-serialization-json`（既存）、
  `kotlin.io.encoding.Base64`（既存）

### Revalidation Triggers
- `CentralPublishSpec` / `PublishingMode` / `[publish.central]` スキーマ変更 → docs（#446 含む）
- `kolt.infra.HttpPost` の契約（`HttpResponse` / `HttpPostError` 形状）変更 → PortalClient と将来の
  HTTP 利用者
- `Pom.generatePom` への `<name>` 追加 → **公開済み artifact の POM 形状が変わる**（additive、Maven
  慣例。#21 の汎用経路の出力も `<name>` を含むようになる。consumer 影響は無害だが POM スナップショット
  テストは更新が要る）
- Central Portal API（endpoint / auth header / status enum / bundle layout）の変更 → PortalClient /
  BundleAssembler / Signer

## Architecture

### Existing Architecture Analysis

本機能が乗る既存パターン（#21 で確立）:
- **層と依存方向**: `config → infra / build → publish → cli`（左ほど被依存、`kolt.publish` は `cli` を
  import しない）。例外禁止・全経路 `Result<V, E>`（ADR 0001）、ドメインエラーは sealed ADT。
- **公開オーケストレーション**: `kolt.publish.publish(builtJarPath, config, publish, auth, upload=…,
  buildSources=…)` が汎用 PUT 経路。`upload` / `buildSources` は注入可能（テスト用 seam）。本 spec は
  これと**並列**の Central オーケストレータを足す（既存 `publish()` は触らない）。
- **設定二層**: `RawPublishSection`（ktoml decode、`RawCredentialField` で `{env}`/literal 区別）→
  `liftPublishSection` が検証・de-sugar して `PublishSection` を作る。Central 拡張はこの関数内に足す。
- **HTTP**: `Uploader`（PUT）/ `Downloader`（GET）が libcurl easy-handle + `curl_slist` ヘッダ +
  response body メモリ捕捉 + `redactUrlUserinfo`。multipart POST は `curl_mime_*`（header 露出済み）で新規。
- **外部ツール**: `Process.executeCommand(args)` が fork+execvp、stderr は親へ継承（kotlinc 等と同じ）。
- **ZIP / checksum / sources**: `ZipWriter.writeStoredZip`、`Checksums`、`SourcesJar.buildSourcesJar`。
- **進捗**: `ResolverProgressSink` 形（interface + NoOp + 実装）。poll 進捗もこの形に倣う。
- **CLI**: `doPublish(args)` が `Result<Unit, Int>`、`EXIT_PUBLISH_ERROR=8`、`eprintDiagnostic`。

### Architecture Pattern & Boundary Map

```mermaid
graph LR
  subgraph cli
    PublishCommands
  end
  subgraph publish_existing
    PublishGeneric[publish generic]
    Pom
    MavenLayout
    SourcesJar
  end
  subgraph publish_central
    CentralPublisher
    PomCompleteness
    JavadocJar
    Signer
    BundleAssembler
    PortalClient
    PublishProgressSink
    PublishError
  end
  subgraph infra
    HttpPost
    ZipWriter
    Checksums
    ProcessExec[Process executeCommand]
  end
  subgraph config
    LiftPublishSection
    CentralPublishSpec
  end
  subgraph build
    DoBuild
    OutputJarPath
  end
  PublishCommands --> DoBuild
  PublishCommands --> OutputJarPath
  PublishCommands --> CentralPublisher
  PublishCommands --> PublishGeneric
  PublishCommands --> LiftPublishSection
  CentralPublisher --> PomCompleteness
  CentralPublisher --> Pom
  CentralPublisher --> SourcesJar
  CentralPublisher --> JavadocJar
  CentralPublisher --> Signer
  CentralPublisher --> BundleAssembler
  CentralPublisher --> PortalClient
  CentralPublisher --> PublishProgressSink
  CentralPublisher --> PublishError
  PomCompleteness --> Pom
  JavadocJar --> ZipWriter
  BundleAssembler --> ZipWriter
  BundleAssembler --> Checksums
  BundleAssembler --> MavenLayout
  Signer --> ProcessExec
  PortalClient --> HttpPost
  LiftPublishSection --> CentralPublishSpec
```

**Architecture Integration**:
- **Selected pattern**: 汎用 PUT 経路（#21）と並列の Central オーケストレータ（`CentralPublisher`）+
  凝集した支援コンポーネント。CLI が `publish.central` の有無で振り分ける。research.md Option 1。
- **Boundaries**: ビルドトリガは `cli` に残し、`CentralPublisher` は build 済み JAR パスを受け取る
  （upward 依存ゼロ）。Portal API 意味論は `publish` 層（PortalClient）、raw HTTP は `infra`（HttpPost）。
- **Dependency direction**: `config → infra / build → publish → cli`（既存を維持）。
- **Steering compliance**: 例外禁止（全経路 `Result`）、責務単位分割、機密非露出、ADR 引用をコードに残す。

### Technology Stack

| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| CLI | Kotlin/Native linuxX64（既存 `kolt.cli`） | `publish.central` で経路振り分け、Central 診断 | `EXIT_PUBLISH_ERROR=8` 流用 |
| Orchestration / Domain | Kotlin（`kolt.publish` 追加） | POM 完全性 / 署名 / bundle / Portal クライアント / 公開集約 | 純関数 + Result、注入 seam |
| 署名 | 外部 `gpg`（`Process.executeCommand`） | detached armored 署名・preflight | パスフレーズ非保持、stderr 親継承、ADR 0006 系 external-tool |
| HTTP | libcurl cinterop（ADR 0006） | multipart POST（`curl_mime_*`）+ bodyless POST、response body 捕捉 | `.def` 変更不要（full header 露出）。PUT 用 `Uploader` は不変 |
| ZIP | `kolt.infra.ZipWriter`（既存） | bundle zip / stub javadoc jar（STORED、決定性） | ADR 0031 read-only 据え置き、write は自前 STORED |
| Hash | `kolt.infra.Checksums`（既存） | `.md5` / `.sha1` sidecar | bump 不要 |
| JSON | `kotlinx-serialization-json 1.7.3`（既存直接依存） | status レスポンス decode | `ignoreUnknownKeys=true` |
| Base64 | `kotlin.io.encoding.Base64`（既存使用） | `Bearer base64(user:pass)` | `RepositoryAuth.kt` で使用済み |

> 新規外部依存ゼロ。詳細な API 照合は research.md。

## File Structure Plan

### Directory Structure
```
src/nativeMain/kotlin/kolt/
├── publish/
│   ├── CentralPublisher.kt   # orchestrator: POM enforce → sources/javadoc → 署名 → bundle → upload → poll
│   ├── PomCompleteness.kt    # pure: Central 必須 POM 項目の検証（欠落フィールド列挙）
│   ├── JavadocJar.kt         # stub javadoc jar（ZipWriter で最小 STORED jar）
│   ├── Signer.kt             # gpg preflight + detached 署名（注入可能 runner）
│   ├── BundleAssembler.kt    # 成果物+asc+md5/sha1 を Maven レイアウトの ZipEntry へ → writeStoredZip
│   ├── PortalClient.kt       # multipart upload + status poll（Portal API 意味論、注入可能 transport）
│   └── PublishProgressSink.kt# poll 進捗 sink（interface + NoOp + stderr 実装）
└── infra/
    └── HttpPost.kt           # postMultipartFile / postForBody → HttpResponse（libcurl）
```

### Modified Files
- `src/nativeMain/kotlin/kolt/config/Config.kt` — `RawCentralSection`（`publishing` / `signing_key`）を
  `RawPublishSection.central` に追加。公開 `CentralPublishSpec` / `PublishingMode` 型と
  `PublishSection.central` を追加。`liftPublishSection` に Central 検証を足す（`repository` との相互排他、
  Basic auth 必須、公開モード parse、既定 USER_MANAGED）。
- `src/nativeMain/kotlin/kolt/publish/Pom.kt` — POM に `<name>`（= `config.name`）を出力（additive）。
- `src/nativeMain/kotlin/kolt/publish/PublishError.kt` — Central 変種（下記 ADT）と
  `CentralPublishReport` を追加。
- `src/nativeMain/kotlin/kolt/cli/PublishCommands.kt` — `publish.central != null` で `CentralPublisher`
  へ振り分け、Central 用エラー診断と進捗配線を追加。
- `src/nativeTest/kotlin/kolt/infra/testfixture/LoopbackHttpServer.kt` — multipart POST（`bundle` part
  受信）と status POST（`?id=` で状態列を返す）に対応（**`KOLT_PUBLISH_WIRE_IT` gate のテスト専用**）。

## System Flows

### Central 公開シーケンス（正常系 + 早期ゲート）

```mermaid
sequenceDiagram
  participant U as User
  participant PC as PublishCommands
  participant CFG as Config
  participant CP as CentralPublisher
  participant SG as Signer
  participant BA as BundleAssembler
  participant PT as PortalClient
  participant API as CentralPortal
  U->>PC: kolt publish
  PC->>CFG: parseConfig
  CFG-->>PC: PublishSection central or ConfigError
  PC->>PC: resolvePublishAuth then narrow to Basic
  PC->>CP: precheck
  CP->>SG: verify gpg and signing key
  SG-->>CP: ok or GpgUnavailable SigningKeyMissing
  CP->>CP: PomCompleteness enforce (build 前)
  CP-->>PC: ok or PublishError
  PC->>PC: doBuild release then outputJarPath
  PC->>CP: publishCentral jarPath config spec auth
  CP->>CP: generatePom buildSourcesJar buildStubJavadoc
  CP->>SG: signDetached for each artifact and pom
  SG-->>CP: asc paths or SigningFailed
  CP->>BA: assemble bundle zip
  BA-->>CP: bundle path or BundleAssemblyFailed
  CP->>PT: uploadBundle bundle auth publishingMode
  PT->>API: multipart POST upload
  API-->>PT: deploymentId or http error
  PT-->>CP: deploymentId (id 先出し)
  loop poll until terminal or timeout
    PT->>API: POST status id
    API-->>PT: deploymentState
    PT-->>CP: tick state elapsed (進捗表示)
  end
  CP-->>PC: CentralPublishReport or PublishError
  PC-->>U: 座標 deploymentId state を stdout / 失敗診断を stderr
```

**Key decisions**:
- **早期ゲート順**: config 検証 → auth env 解決 → **gpg preflight** → **POM 完全性** → build → 署名 →
  bundle → upload → poll。env 未設定・gpg 不在・POM 不備は build 前に失敗（要件 2.6 / 5.1 / 3.2）。
- **署名前 POM enforce**: Central FAILED 往復を避けるため手元で弾く（要件 3）。
- **id 先出し**: upload 成功で deployment id を即表示し、中断安全を案内（要件 7.1）。
- **terminal 判定**: USER_MANAGED は `VALIDATED`、AUTOMATIC は `PUBLISHED` を成功終端、`FAILED` は失敗、
  timeout は最終状態 + id を出して非ゼロ（要件 7.3–7.7）。

### deployment status の状態遷移

```mermaid
stateDiagram-v2
  [*] --> PENDING
  PENDING --> VALIDATING
  VALIDATING --> VALIDATED
  VALIDATING --> FAILED
  VALIDATED --> PUBLISHING: automatic
  PUBLISHING --> PUBLISHED
  PUBLISHING --> FAILED
  VALIDATED --> [*]: user_managed 成功終端
  PUBLISHED --> [*]: 成功終端 (automatic、user_managed で手動公開済みも含む)
  FAILED --> [*]: 検証エラー提示し非ゼロ
```

## Requirements Traceability

| Req | Summary | Components | Interfaces |
|-----|---------|-----------|------------|
| 1.1 | Central 選択時 release ビルド後に bundle 経路で公開 | PublishCommands, CentralPublisher | `doBuild(Release)` → `publishCentral` |
| 1.2 | Central 非選択は汎用 PUT 経路を不変で使用 | PublishCommands | `publish.central == null` → 既存 `publish()` |
| 1.3 | build 失敗で署名/upload せず非ゼロ | PublishCommands | `doBuild` の `Err(Int)` |
| 1.4 | 事前 build 有無に非依存 | PublishCommands | 常に `doBuild` |
| 1.5 | 成功時 exit 0 + 座標 + status 報告 | CentralPublisher, PublishCommands | `CentralPublishReport` |
| 1.6 | 失敗時 非ゼロ + stderr 診断 | PublishCommands | `PublishError` → 診断 |
| 2.1 | `[publish.central]` opt-in、不在で汎用経路 | Config | `RawCentralSection` / `liftPublishSection` |
| 2.2 | 公開モード（既定 user_managed） | Config | `PublishingMode` |
| 2.3 | 任意署名鍵 id を gpg へ | Config, Signer | `CentralPublishSpec.signingKeyId` → `--local-user` |
| 2.4 | Portal token = username + password={env} | Config | `liftPublishSection`（Central は Basic 必須） |
| 2.5 | literal secret 拒否（no echo） | Config | `liftPublishSection`（既存ロジック流用） |
| 2.6 | env 未設定は build/署名/upload 前に失敗 | CentralPublisher, PublishCommands | `resolvePublishAuth` |
| 2.7 | 出力に secret を出さない | CentralPublisher, PortalClient | base64 はヘッダのみ、診断は redact |
| 3.1 | Central 必須 POM 項目を要求 | PomCompleteness | `enforceCentralPom` |
| 3.2 | 欠落フィールドを署名前に列挙し失敗 | PomCompleteness, CentralPublisher | `PublishError.IncompletePom` |
| 3.3 | 汎用経路では完全性を強制しない | PublishCommands | Central 経路でのみ `enforceCentralPom` |
| 4.1 | jar/pom/sources/javadoc を sources フラグ非依存で同梱 | CentralPublisher | 常に 4 点組成 |
| 4.2 | javadoc は valid な空 stub jar | JavadocJar | `buildStubJavadocJar` |
| 4.3 | 成果物のファイル名規約 | MavenLayout | `*FileName` |
| 4.4 | 各成果物+POM に md5/sha1 | BundleAssembler, Checksums | `computeMd5/Sha1` |
| 5.1 | gpg 存在 + 署名鍵存在の preflight | Signer | `verifyGpgAvailable` / `verifySigningKey` |
| 5.2 | 4 ファイルに detached armored 署名 | Signer | `signDetached` |
| 5.3 | 署名鍵 id を gpg へ | Signer | `--local-user` |
| 5.4 | パスフレーズ非保持 | Signer | gpg 委譲、kolt は渡さない |
| 5.5 | 署名失敗で gpg 出力 + ヒント | Signer, PublishCommands | `SigningFailed` → 診断 |
| 6.1 | bundle を Maven レイアウトで組成 | BundleAssembler | `assembleBundle` |
| 6.2 | bundle を upload、公開モード同梱 | PortalClient | `uploadBundle`（`publishingType` query） |
| 6.3 | Bearer base64(user:pass) 認証 | PortalClient | `centralAuthHeader` |
| 6.4 | 非HTTPS非loopback で credential 送らない | PortalClient | endpoint 固定 https（loopback gate はテスト時） |
| 6.5 | 認証失敗で credentials 確認メッセージ | PortalClient, PublishCommands | `AuthRejected` |
| 6.6 | その他 non-success で status+body | PortalClient | `CentralUploadRejected` |
| 6.7 | network 失敗で target 名 + 非成功 | PortalClient, HttpPost | `HttpPostError.Network` → `NetworkFailure` |
| 7.1 | id 先出し + 所要時間/中断安全の案内 | CentralPublisher, PublishProgressSink | `onDeploymentSubmitted` |
| 7.2 | poll 中に状態 + 経過時間を更新 | PublishProgressSink | `onPollTick` |
| 7.3 | terminal か timeout まで poll | CentralPublisher | ループ所有、`PortalClient.fetchStatus` を間隔 poll |
| 7.4 | user_managed は VALIDATED で成功報告 | CentralPublisher | terminal 判定 |
| 7.5 | automatic は PUBLISHED で成功報告 | CentralPublisher | terminal 判定 |
| 7.6 | FAILED は検証エラー提示し非ゼロ | CentralPublisher, PublishCommands | `CentralValidationFailed` |
| 7.7 | timeout は最終状態 + id 出して非ゼロ | CentralPublisher | `CentralPollTimeout` |
| 8.1–8.5 | 手動準備 + CI 署名 + 設定例の docs | docs | `docs/maven-central.md` |

## Components and Interfaces

| Component | Layer | Intent | Req | Key Deps (P0/P1) | Contracts |
|-----------|-------|--------|-----|------------------|-----------|
| liftPublishSection (Central 拡張) | config | `[publish.central]` 検証・de-sugar | 2.1–2.5 | RawCredentialField (P0) | State |
| PomCompleteness | publish | Central 必須 POM 項目検証（純） | 3.1–3.3 | PomMetadata/KoltConfig (P0) | Service |
| JavadocJar | publish | stub javadoc jar 生成 | 4.2 | ZipWriter (P0) | Service |
| Signer | publish | gpg preflight + detached 署名 | 5.1–5.5 | Process.executeCommand (P0) | Service |
| BundleAssembler | publish | Maven レイアウト bundle 組成 | 4.3, 4.4, 6.1 | ZipWriter (P0), Checksums (P0), MavenLayout (P0) | Service |
| PortalClient | publish | upload + status poll | 6.2–6.7, 7.3 | HttpPost (P0), kotlinx-json (P0), Base64 (P1) | Service |
| PublishProgressSink | publish | poll 進捗表示 | 7.1, 7.2 | — | Service |
| CentralPublisher | publish | Central 公開オーケストレーション | 1.5, 2.6, 3.2, 4.1, 7.4–7.7 | 上記 publish 群 (P0) | Service |
| PublishError (Central 変種) | publish | Central エラー ADT + Report | 1.6, 3.2, 5.5, 6.x, 7.6, 7.7 | — | State |
| HttpPost | infra | multipart/bodyless POST | 6.2, 6.6, 6.7 | libcurl (P0) | Service |
| PublishCommands (振り分け) | cli | 経路選択 + 診断 + 進捗配線 | 1.1–1.6, 3.3 | CentralPublisher (P0), doBuild (P0) | Service |

### config — liftPublishSection（Central 拡張）

**Responsibilities & Constraints**: `RawPublishSection.central` を検証して `CentralPublishSpec` へ
de-sugar。Central 選択時の auth/repository 制約を足す。既存の汎用経路検証は不変。

**Contracts**: State [x]

```kotlin
// 公開モデル（kolt.config 追加）
enum class PublishingMode { UserManaged, Automatic }

data class CentralPublishSpec(
  val publishingMode: PublishingMode,   // 既定 UserManaged
  val signingKeyId: String? = null,     // gpg --local-user。未指定なら gpg 既定鍵
)

// PublishSection に追加（central != null が Central 経路選択）
//   val central: CentralPublishSpec? = null

// RawPublishSection に追加
//   val central: RawCentralSection? = null
@Serializable
internal data class RawCentralSection(
  val publishing: String? = null,            // "user_managed" | "automatic"
  @SerialName("signing_key") val signingKey: String? = null,
)
```

- Preconditions: `raw` は ktoml decode 済み。
- Postconditions（Central 選択時 = `raw.central != null`）:
  - ユーザーが `repository` を明示したら reject（mutex — Central upload target は固定で、ユーザーが
    選ぶ URL ではない、2.8）。
  - **`PublishSection.repository` の型は #21 のまま非null `String` に保つ**（型変更ゼロ＝#21 の
    `Publisher` consumer に波及しない）。Central 選択時は `liftPublishSection` が
    `repository = CENTRAL_PORTAL_BASE`（`https://central.sonatype.com`）を内部充填して非null不変条件を
    満たす。汎用 `publish()` は `central == null` のときしか走らないので、この充填値が PUT に使われる
    ことはない（PortalClient は自身の `baseUrl` を使う）。
  - auth は **Basic 形必須**（`username` + `password = { env }`）。Bearer（token 単独）は reject
    （Portal token は user:pass ペア、2.4）。literal secret 拒否は既存ロジック流用（2.5）。
  - `publishing` は `"user_managed"`（既定）/ `"automatic"` のみ受理、他は reject。
  - **全 Central 検証失敗は `Err(ConfigError.ParseFailed)` を返す**（field + source file、値非 echo）。
    既存の `error("unreachable")`（Config.kt）と異なり、`publishing` enum parse・Bearer 拒否は throw
    せず必ず `Err`（例外禁止、ADR 0001）。
- Invariants: secret 値は保持せず env 変数名のみ（型レベル redaction、#21 不変条件を継承）。

**Implementation Notes**
- Integration: 既存 `liftPublishSection` の「3. auth required」直後に Central 分岐を挿入。既存の
  `repository` 必須チェック（step 2）は `central != null` のとき skip し、代わりに上記の mutex 拒否 +
  `CENTRAL_PORTAL_BASE` 充填を行う。`PublishSection` のフィールド構成は不変（追加は `central` のみ）。
- Validation: Bearer 拒否は `raw.central != null && raw.token != null` を reject。

### publish — PomCompleteness

**Contracts**: Service [x]

```kotlin
// kolt.publish
fun enforceCentralPom(config: KoltConfig, publish: PublishSection): Result<Unit, PublishError.IncompletePom>
```
- Postconditions: 次が全て非空（空白のみは欠落扱い）なら `Ok`、欠けるものを `IncompletePom.missing`
  に列挙して `Err`（3.1, 3.2）: `description`、`url`（POM homepage）、`licenses` ≥1（各 name + url）、
  `developers` ≥1（各 name）、`scm`（url + connection）。`<name>` は `config.name` 由来で常に存在
  （Pom が emit）するため検査対象外だが要件 3.1 の「project name」を構造的に充足。
- Invariants: 純関数・I/O なし。`config.name`/`version`/`group` は #21 で検証済みを前提。

### publish — JavadocJar

**Contracts**: Service [x]

```kotlin
fun buildStubJavadocJar(outputPath: String): Result<Unit, SourcesJarError>
```
- Postconditions: 単一の placeholder entry（例 `README`：本 jar が stub である旨）を持つ valid な
  STORED jar を `outputPath` に書く（4.2）。Central は javadoc jar の存在のみ要求。決定性は ZipWriter
  の固定 timestamp が担保。エラー型は既存 `SourcesJarError.WriteFailed` を流用。

### publish — Signer

**Responsibilities & Constraints**: gpg preflight と detached 署名。kolt はパスフレーズに触れない。
gpg 呼び出しは注入可能な runner 越し（テストは実 gpg なしで成否を fake）。

**Dependencies**: Outbound `Process.executeCommand` (P0) — 既定 runner。

**Contracts**: Service [x]

```kotlin
// kolt.publish
sealed class SignError {
  data object GpgUnavailable : SignError()
  data class SigningKeyMissing(val keyId: String?) : SignError()
  data class SigningFailed(val file: String, val exitCode: Int) : SignError()
}

class Signer(
  private val keyId: String?,
  // 注入: 成否のみ返す runner（既定は executeCommand。stderr は親へ継承）
  private val run: (args: List<String>) -> Result<Int, ProcessError> = ::executeCommand,
) {
  fun preflight(): Result<Unit, SignError>            // gpg 存在 + 署名鍵存在（5.1）
  fun signDetached(filePath: String): Result<String, SignError>  // → 生成した .asc パス（5.2, 5.3）
}
```
- Preconditions: `preflight()` を build/署名前に呼ぶ。
- Postconditions:
  - `preflight`: `gpg --version` 失敗 → `GpgUnavailable`。`gpg --list-secret-keys [keyId]` 失敗 →
    `SigningKeyMissing`（5.1）。
  - `signDetached`: `gpg --detach-sign --armor [--local-user keyId] --output <file>.asc <file>` を実行。
    非ゼロ exit → `SigningFailed(file, exitCode)`。成功で `.asc` パスを返す（5.2）。`keyId` があれば
    `--local-user` で渡す（5.3）。
- 5.5 の責務分担: `executeCommand` は **stderr を親へ継承**するので、gpg 自身のエラーテキスト（bad
  passphrase / no tty / no key 等）は kolt が捕捉せず**直接ユーザー端末に出る**。kolt の寄与は
  `SigningFailed` を受けて出す**ヒント診断**（対話=`GPG_TTY` / CI=loopback・preset / docs 参照）のみ。
  つまり「surface gpg output」は捕捉・再出力ではなく継承で満たす。注入 runner は exit code のみ返すため、
  unit test は exit code とヒント文言を assert し、gpg stderr 内容は assert しない（実 gpg smoke は gate）。
- Invariants: パスフレーズを読まない・渡さない・要求しない（5.4）。`.asc` 出力は kolt 管理の temp パス。

### publish — BundleAssembler

**Contracts**: Service [x]

```kotlin
data class BundleArtifact(val fileName: String, val localPath: String)  // 例: lib-1.0.0.jar

fun assembleBundle(
  group: String, artifact: String, version: String,
  artifacts: List<BundleArtifact>,   // jar/pom/sources/javadoc（.asc は signer 出力を別途）
  ascPaths: Map<String, String>,     // fileName → .asc localPath
  outputZipPath: String,
): Result<Unit, PublishError.BundleAssemblyFailed>
```
- Postconditions: 各 artifact について本体・`.md5`・`.sha1`・`.asc` を Maven レイアウトの entry 名
  （`repoFilePath(group, artifact, version, fileName[.ext]）`）で `ZipEntry` 化し、`writeStoredZip` で
  単一 zip を書く（4.4, 6.1）。md5/sha1 は `computeMd5/Sha1`。読み取り/書き出し失敗は
  `BundleAssemblyFailed(message)`。
- Invariants: entry 順は決定的（artifact 名 → 拡張子の安定順）。

### publish — PortalClient

**Responsibilities & Constraints**: Central Portal API 意味論（endpoint・auth ヘッダ・status enum）。
raw HTTP は `infra.HttpPost` 経由。transport は注入可能（in-memory fake でテスト）。

**Dependencies**: Outbound `HttpPost` (P0)、`kotlinx-serialization-json` (P0)、`Base64` (P1)。

**Contracts**: Service [x]

```kotlin
// kolt.publish
enum class DeploymentState { Pending, Validating, Validated, Publishing, Published, Failed, Unknown }

data class DeploymentStatus(val state: DeploymentState, val errors: List<String>)

class PortalClient(
  // secret は RepositoryAuth.Basic 内のみに留める（redacted toString、#21 不変条件を継承）。
  // raw String フィールドへ widening しない（2.7）。
  private val auth: RepositoryAuth.Basic,
  private val transport: HttpTransport = LibcurlHttpPost,  // 注入 seam
  private val baseUrl: String = CENTRAL_PORTAL_BASE,       // https://central.sonatype.com
) {
  // multipart POST /api/v1/publisher/upload?publishingType=...
  fun uploadBundle(bundlePath: String, mode: PublishingMode): Result<String, PublishError>  // → deploymentId
  // POST /api/v1/publisher/status?id=...
  fun fetchStatus(deploymentId: String): Result<DeploymentStatus, PublishError>
}
```
- Postconditions:
  - `uploadBundle`: `bundle` part に zip を載せ multipart POST、`Authorization: Bearer
    base64(user:pass)`（6.2, 6.3）。2xx で body（UUID）を deploymentId として返す。401/403 →
    `AuthRejected`（6.5）。他 non-2xx → `CentralUploadRejected(status, body)`（6.6）。network →
    `NetworkFailure`（6.7）。
  - `fetchStatus`: status を POST、JSON を `DeploymentStatus` に decode（`ignoreUnknownKeys`）。未知
    state は `Unknown`。
- Invariants: base64 ヘッダは各リクエスト構築時に `auth.user`/`auth.password` から作り、ローカル変数に
  留めて診断・ログ・進捗には出さない（2.7）。`PortalClient` 自身も raw secret をフィールドに保持しない
  （`RepositoryAuth.Basic` の redacted toString に依存）。
- 6.4 ガード: 既定 `baseUrl` は固定 https だが、`baseUrl` は注入可能（テスト時 loopback）なので、
  credential 送信前に **明示的に scheme+host を検査**する。非 https かつ host が非 loopback
  （`127.0.0.1`/`::1`/`localhost`）なら Authorization を付けず失敗（`#21` の `LOOPBACK_HOSTS` 判定を流用）。

### publish — PublishProgressSink

**Contracts**: Service [x]

```kotlin
interface PublishProgressSink {
  fun onDeploymentSubmitted(deploymentId: String, mode: PublishingMode)   // id 先出し + 案内（7.1）
  fun onPollTick(state: DeploymentState, elapsedSeconds: Long)            // 状態 + 経過（7.2）
  companion object { val NoOp: PublishProgressSink }
}
```
- stderr 実装は「deployment <id> を受理。検証/公開には時間がかかる。中断しても Portal 側で進行し、
  この id で後から確認・公開できる」を出し、poll 中は `state... (elapsed m:ss)` を更新。`ResolverProgressSink`
  と同じ形。

### publish — CentralPublisher

**Responsibilities & Constraints**: Central 経路の集約。build 済み JAR を入力に、POM 完全性 →
sources/javadoc 生成 → 全成果物署名 → bundle 組成 → upload → poll → 結果分類。`doBuild` は呼ばない。

**Contracts**: Service [x]

CentralPublisher は Central 経路の**全ロジックを単一所有**する。CLI は build の前後で 2 つの入口を
呼ぶだけで、Central 固有の判断（gpg/POM/署名/bundle/poll）は CLI に漏らさない。`Signer` は
`CentralPublisher` が `publish.central.signingKeyId` から **一度だけ**生成し、precheck（preflight）と
publishCentral（実署名）で同一インスタンスを使う（Issue 1: preflight と署名の鍵ドリフトを防ぐ）。

```kotlin
// env → RepositoryAuth（build 前に cli が呼ぶ。2.6。Central は Basic のみ。
// config 検証が Bearer を弾くため、ここで Basic へ narrow できる不変条件を持つ）
fun resolvePublishAuth(spec: PublishAuthSpec): Result<RepositoryAuth, PublishError.EnvMissing> // #21 既存を流用

class CentralPublisher(
  private val config: KoltConfig,
  private val publish: PublishSection,
  private val central: CentralPublishSpec,    // CLI が publish.central から narrow 済み（非null。`!!` を避ける）
  private val auth: RepositoryAuth.Basic,      // env 解決済み（実フィールドは auth.user / auth.password）
  // テスト seam（既定は実装）。Signer は単一所有:
  private val signer: Signer = Signer(central.signingKeyId),
  private val portal: PortalClient = PortalClient(auth),
  private val pollIntervalSeconds: Long = DEFAULT_POLL_INTERVAL,   // 既定 10
  private val pollTimeoutSeconds: Long = DEFAULT_POLL_TIMEOUT,     // 既定 1200（20 分）
) {
  // build 前ゲート: gpg preflight + POM 完全性（5.1, 3.2）。CLI が build の前に呼ぶ。
  fun precheck(): Result<Unit, PublishError>

  // build 後本体: cli が build → outputJarPath の後に呼ぶ。
  fun publishCentral(
    builtJarPath: String,
    progress: PublishProgressSink = PublishProgressSink.NoOp,
  ): Result<CentralPublishReport, PublishError>
}
```
- Preconditions（`publishCentral`）: `builtJarPath` は release JAR。`precheck()` が build 前に成功済み。
- `precheck` Postconditions: `signer.preflight()`（gpg/鍵不在 → `GpgUnavailable`/`SigningKeyMissing`、5.1）
  と `enforceCentralPom(config, publish)`（不備 → `IncompletePom`、3.2）を順に実行。両方 `Ok` で `Ok(Unit)`。
- `publishCentral` Postconditions: POM 生成（`<name>` 含む）→ sources jar（`buildSourcesJar`）→ stub
  javadoc（`buildStubJavadocJar`）→ 4 成果物 + POM を `signer.signDetached` → `assembleBundle` →
  `portal.uploadBundle` → `progress.onDeploymentSubmitted` → **CentralPublisher がループを所有**し、
  `pollIntervalSeconds` 間隔で `portal.fetchStatus` を呼びつつ各 tick を `onPollTick`、terminal か
  `pollTimeoutSeconds` 経過まで継続（7.1–7.3）。終端で:
  - USER_MANAGED × (`Validated` または `Published`) → `CentralPublishReport`（成功。`Validated` なら
    手動公開待ち、`Published`（途中で手動公開された場合）なら公開済みを明記、7.4）
  - AUTOMATIC × `Published` → `CentralPublishReport`（公開済み、7.5）
  - `Failed` → `CentralValidationFailed(deploymentId, errors)`（7.6）
  - timeout → `CentralPollTimeout(deploymentId, lastState)`（7.7）
- Invariants: `CentralPublisher` が #21 の `stagedTemp` 同様に**単一の temp リスト**を所有し、pom / sources /
  javadoc の各 jar、Signer 生成の各 `.asc`、md5/sha1、bundle zip をすべて登録して `finally` で削除する
  （全 temp は kolt 管理パス `/tmp/kolt_publish_<pid>_*`、#21 と同じ）。機密非露出（2.7）。

### publish — PublishError（Central 変種）/ CentralPublishReport

**Contracts**: State [x]

```kotlin
data class CentralPublishReport(
  val coordinates: String, val deploymentId: String,
  val state: DeploymentState, val mode: PublishingMode,
)

// PublishError に追加（既存 #21 変種は不変）
//   data class IncompletePom(val missing: List<String>) : PublishError()          // 3.2
//   data object GpgUnavailable : PublishError()                                   // 5.1
//   data class SigningKeyMissing(val keyId: String?) : PublishError()             // 5.1
//   data class SigningFailed(val file: String, val exitCode: Int) : PublishError()// 5.5
//   data class BundleAssemblyFailed(val message: String) : PublishError()         // 6.1
//   data class CentralUploadRejected(val status: Int, val body: String?) : PublishError() // 6.6
//   data class CentralValidationFailed(val deploymentId: String, val errors: List<String>) : PublishError() // 7.6
//   data class CentralPollTimeout(val deploymentId: String, val lastState: DeploymentState) : PublishError() // 7.7
```
- 既存 `AuthRejected` / `Forbidden` / `NetworkFailure` / `EnvMissing` / `ConfigMissing` は Central でも
  流用（`uploaded` フィールドは bundle 経路では空 — bundle は単一 POST で部分公開窓が無い）。

### infra — HttpPost

**Responsibilities & Constraints**: 汎用 HTTP POST。Portal 意味論は知らず、status + body を返す。

**Contracts**: Service [x]

```kotlin
// kolt.infra
data class HttpResponse(val status: Int, val body: String)

sealed class HttpPostError {
  data class Network(val url: String, val message: String) : HttpPostError()
  data class ReadFailed(val path: String) : HttpPostError()
}

// multipart/form-data、単一ファイル part
fun postMultipartFile(
  url: String, fieldName: String, filePath: String, headers: Map<String, String>? = null,
): Result<HttpResponse, HttpPostError>

// body 無し POST（status エンドポイント用）、response body を捕捉
fun postForBody(
  url: String, headers: Map<String, String>? = null,
): Result<HttpResponse, HttpPostError>
```
- Postconditions: `HttpResponse(status, body)` を常に返す（非 2xx も body 付きで返し、分類は呼び元）。
  connect/DNS/timeout/中断は `Network`（6.7）。URL は診断前に `redactUrlUserinfo`。
- Implementation Notes:
  - multipart は `curl_mime_init` / `curl_mime_addpart` / `curl_mime_name(part, fieldName)` /
    `curl_mime_filedata(part, filePath)` + `CURLOPT_MIMEPOST`。`curl_slist` に `Expect:` を積む。
  - response 捕捉: `Uploader.kt` の `ResponseBuffer` と write callback は **private** なので直接流用不可。
    `HttpPost.kt` に同パターンを再実装するか、共有 internal ヘルパへ抽出する（タスク化時に選択）。
  - `postForBody` は `CURLOPT_POST=1` + `CURLOPT_POSTFIELDSIZE=0`。
  - `.def` 変更不要（`curl/curl.h` 全露出）。FOLLOWLOCATION 無効（research §G2 と同方針）。

### cli — PublishCommands（振り分け）

**Contracts**: Service [x]

```kotlin
internal fun doPublish(args: List<String>): Result<Unit, Int>  // 既存シグネチャ
```
- Postconditions: `parseConfig` → `publish` 不在は `ConfigMissing`。`publish.central != null` のとき
  Central 経路（CLI は薄い orchestration のみ。Central 判断は CentralPublisher 所有、Issue 1）:
  (1) `resolvePublishAuth`（`EnvMissing`→build 前失敗、2.6）→ 結果を `RepositoryAuth.Basic` へ narrow
  （config が Bearer を弾く不変条件が裏付け）、(2) `CentralPublisher(config, publish, publish.central, basicAuth)`
  を構築（`publish.central` を非null spec として渡す）し `precheck()`（gpg/POM ゲート→build 前失敗、
  5.1/3.2）、(3) `doBuild(Profile.Release)`（失敗→exit code、
  1.3）、(4) `outputJarPath`、(5) `publishCentral(jarPath, progress = stderr sink)` → `CentralPublishReport`
  を stdout（座標 + deploymentId + state + 手動公開要否）に出し `EXIT_SUCCESS`（1.5）、`PublishError` を
  stderr 診断 + `EXIT_PUBLISH_ERROR`（1.6）。`publish.central == null` のときは既存 `publish()` 経路
  （1.2、不変）。

## Error Handling

### Error Strategy
全経路 `Result<V, E>`（ADR 0001）。`ConfigError`（`EXIT_CONFIG_ERROR`）、`PublishError`
（`EXIT_PUBLISH_ERROR`）、`doBuild` の exit code を `doPublish` が一元的に ExitCode + 診断へマップ。
`HttpPostError` / `SignError` / `ProcessError` は内部ローカルで、`CentralPublisher` / `PortalClient` /
`Signer` が `PublishError` へ翻訳する（infra は Portal/publish を知らない）。

### Error Categories and Responses
- **設定エラー**（parse 時）: `[publish.central]` × `repository` 同時指定、Bearer auth、不正
  `publishing` 値、literal secret → field + source file 明示、値非表示（2.1–2.5）。
- **早期ゲート**（build 前）: env 未設定（2.6）、gpg 不在 / 署名鍵不在（5.1）、POM 不備（3.2）。
- **署名失敗**: gpg 非ゼロ → gpg 自身の stderr（継承）+ kolt のヒント（GPG_TTY / CI loopback / docs、5.5）。
- **アップロード**: 401/403 → credentials 確認（6.5）、他 non-2xx → status + body（6.6）、network（6.7）。
- **検証**: `FAILED` → Portal の errors を提示し非ゼロ（7.6）。timeout → 最終状態 + id（7.7）。

### Monitoring
進捗は stderr（`PublishProgressSink`：id 先出し + poll tick）、結果は stdout。機密は全経路で非表示
（base64 はヘッダのみ、URL は `redactUrlUserinfo`）。

## Testing Strategy

### Unit Tests（純関数・検証中心、実 gpg/libcurl なし）
- `PomCompleteness.enforceCentralPom`: description/url/licenses/developers/scm の各欠落で `IncompletePom`
  に正しい欠落名、全充足で `Ok`（3.1, 3.2）。各 test は固有の欠落ケースを 1 つ catch する。
- `liftPublishSection`（Central）: `[publish.central]` opt-in、`repository` 同時指定 reject、Bearer
  reject、Basic 受理、`publishing` 既定 user_managed / automatic 受理 / 不正値 reject、literal secret
  拒否（2.1–2.5）。
- `Signer`（注入 runner）: preflight で gpg 不在→`GpgUnavailable`、鍵不在→`SigningKeyMissing`、
  `signDetached` 成功で `.asc` パス、非ゼロ→`SigningFailed`、`signing-key` 指定で `--local-user` が
  args に乗る（5.1–5.3, 5.5）。
- `JavadocJar.buildStubJavadocJar`: 実 `extractArchive` round-trip で valid jar（4.2）。
- `BundleAssembler.assembleBundle`: entry 名が Maven レイアウト、各 artifact に md5/sha1/asc が揃う、
  決定的順序（4.3, 4.4, 6.1）— 実 `extractArchive` で検証。
- `PortalClient`（注入 transport）: status JSON → `DeploymentState`（各 enum + Unknown）、errors 抽出、
  upload 401/403→`AuthRejected`、他 non-2xx→`CentralUploadRejected`、Bearer base64 ヘッダ生成（6.3, 6.5, 6.6）。
- `CentralPublisher` terminal 判定（注入 portal）: user_managed×Validated→成功、automatic×Published→成功、
  Failed→`CentralValidationFailed`、timeout→`CentralPollTimeout`（7.4–7.7）。
- `Pom.generatePom`: `<name>`（= `config.name`、#21 で非空が保証）を emit、既存出力との差分は `<name>`
  のみ。これに伴い **#21 の POM スナップショット系（`PomTest.kt`）と publish wire 統合（`PublishWireIT`、
  POM バイト列を assert）を更新**する（汎用経路の POM 出力も `<name>` を含むようになるため）。

### Integration Tests（`KOLT_PUBLISH_WIRE_IT` gate、実 libcurl × 拡張 LoopbackHttpServer）
- multipart upload: `bundle` part を受信し UUID を返す、`Authorization: Bearer <base64>` 検証（6.2, 6.3）。
- status poll: id に対し `VALIDATING → VALIDATED`（user_managed）/ `→ PUBLISHED`（automatic）/ `→ FAILED`
  の遷移列を返し、CentralPublisher が正しい終端で成否（7.4–7.7）。
- network 失敗: 閉じたポート → `NetworkFailure`（6.7）。

> 実 libcurl + LoopbackHttpServer は full suite に入れると後続 fork test が deadlock するため
> `KOLT_PUBLISH_WIRE_IT` gate（#21 の WireIT と同じ運用、[[feedback_nativetest_libcurl_fork_hang]]）。
> 実 gpg を使う署名 smoke は重く鍵を要するため CI 既定では走らせない（注入 runner で代替）。実 Central
> への smoke は手動確認（自動テスト対象外）。

### Boundary
- 早期ゲート: build 失敗→署名/upload せず非ゼロ（1.3）、env/gpg/POM 不備→build 前失敗（2.6, 5.1, 3.2）、
  事前 build 無しでも実行可（1.4）、`publish.central == null` は汎用 PUT 経路が不変（1.2）。

## Security Considerations
- Portal token secret は env 参照のみ（literal 拒否、2.5、#21 ロジック流用）。`CentralPublishSpec` は
  secret を保持しない。base64(user:pass) は `Authorization` ヘッダ構築時のみ生成し、診断・ログ・進捗に
  出さない（2.7）。endpoint は固定 https。
- GPG パスフレーズは kolt が一切扱わない（5.4）。署名は外部 gpg 委譲。
- 取得側 #416 が v1.0 で見送った env 間接参照を publish 側は意図的に導入（#21 で確立、ADR 0034 §publish）。
  本 spec は同じ env モデルを Central へ拡張するだけで新たな逸脱は無い。
