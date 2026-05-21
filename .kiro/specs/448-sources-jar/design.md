# Design Document: 448-sources-jar

## Overview

**Purpose**: `kolt publish` に sources JAR の opt-in 公開を追加し、kolt で公開したライブラリの consumer が IDE でソースを参照できるようにする。

**Users**: `kolt.toml` の `[publish]` に `sources = true` を設定したライブラリ公開者。設定しなければ既存の publish 挙動（main JAR + POM + checksums）は一切変わらない。

**Impact**: 既存 publish パイプライン（`publish/Publisher.kt`）に成果物セットを 1 つ追加する拡張。中核の新規 capability は ZIP/JAR を書き出す手段で、これは STORE-only（無圧縮）の自前 ZIP writer と、それに必要な CRC-32 実装を `infra` に新設して賄う。libarchive cinterop の read-only 契約（ADR 0031）は変更しない。

### Goals
- `[publish] sources = true` のとき `<artifactId>-<version>-sources.jar` を生成し、`.md5`/`.sha1` 付きで main artifact と並べてアップロードする。
- 同一入力に対してバイト単位で決定的な JAR を生成する。
- 新規依存ゼロ。生成物は標準 ZIP/JAR ツールおよび kolt 自身の `extractArchive` で展開可能。

### Non-Goals
- javadoc/Dokka JAR（#446）、Maven Central 固有要件（#447）。
- `maven-metadata.xml` 生成、sources 専用 POM エントリ。
- DEFLATE（圧縮）対応。STORED のみ。
- libarchive cinterop を write API へ拡張すること（ADR 0031 据え置き）。
- test sources / resources / 依存ソースの取り込み（収集は `config.build.sources` 配下の `.kt` のみ）。

## Boundary Commitments

### This Spec Owns
- `[publish]` の `sources: Boolean`（default false）スキーマと検証。
- `config.build.sources` 配下の `.kt` 収集と JAR 内エントリパス算出（`publish/SourcesJar.kt`）。
- STORE-only ZIP writer と CRC-32（`infra/ZipWriter.kt`, `infra/Crc32.kt`）。
- sources JAR を既存アップロードフローへ合流させる順序と整合性、および sources 固有のエラー意味論。

### Out of Boundary
- POM 生成（`publish/Pom.kt`）・auth 解決・既存アップロード/checksum/順序ロジックの本質的変更。sources は「もう 1 セットの UploadItem」として既存機構に乗るだけ。
- libarchive cinterop の API 面（read 専用のまま）。
- ソースの圧縮・javadoc・metadata（Non-Goals 参照）。

### Allowed Dependencies
- `infra`: `FileSystem`（`listKotlinFiles` / `isDirectory` / 新設 `readFileBytes`）、`Checksums`、`Uploader`、`extractArchive`（テストでの round-trip 検証のみ）。
- `config`: `KoltConfig` / `PublishSection`。
- 依存方向: `infra` ← `publish`（SourcesJar, Publisher, MavenLayout）← `cli`。上方向 import は禁止。

### Revalidation Triggers
- `infra/ZipWriter.kt` の公開 API（`ZipEntry` 形状・`writeStoredZip` シグネチャ）が変わったら、ZIP writer を利用する将来の jar 生成系を再確認。
- `PublishSection` への field 追加は config consumer 全般に波及するため、`liftPublishSection` と parse テストを同時更新（[[feedback_release_pr_file_checklist]] の同期感覚）。
- アップロード順序（POM を最後に保つ不変条件）を変える変更は consumer 整合性に影響するため再検証。

## Architecture

### Existing Architecture Analysis
- `cli/PublishCommands.kt::doPublish`: 早期ゲート（config parse → `[publish]` 有無 → env auth 解決）→ `doBuild(Profile.Release)` → `outputJarPath` → `publish(...)`。
- `publish/Publisher.kt::publish`: POM 生成 → `/tmp/kolt_publish_<pid>_*` へステージ → `checksumItems` で `.md5`/`.sha1` 生成 → 固定順（jar 群 → pom 群、POM が最後）で `uploadFile` PUT → `finally` で staged temp 削除。`UploadItem(localPath, fileName)` 単位、失敗は `classify` で `PublishError` 化（`uploaded` 一覧付き）。
- 維持すべき不変条件: **POM が最後に届く**（consumer が JAR の無い解決可能 POM を見ない）。sources 群は jar 群と pom 群の間に挿入する。

### Architecture Pattern & Boundary Map

```mermaid
graph LR
  CLI[cli PublishCommands] --> Publisher[publish Publisher]
  Publisher --> SourcesJar[publish SourcesJar]
  Publisher --> Layout[publish MavenLayout]
  Publisher --> Checksums[infra Checksums]
  Publisher --> Uploader[infra Uploader]
  SourcesJar --> ZipWriter[infra ZipWriter]
  SourcesJar --> FileSystem[infra FileSystem]
  ZipWriter --> Crc32[infra Crc32]
  Config[config PublishSection] --> Publisher
```

**Architecture Integration**:
- Selected pattern: 既存 publish オーケストレータ（Publisher）への垂直追加。新規 capability は `infra` の純度方針（ADR 0004）に沿って下位レイヤへ切り出す。
- 新規コンポーネント根拠: `Crc32`（STORED でも CRC-32 必須・既存実装なし）、`ZipWriter`（汎用 STORE-only writer、将来 jar 生成にも再利用可）、`SourcesJar`（収集とエントリ算出の publish 固有ロジック）。
- 既存パターン維持: `UploadItem`/`checksumItems`/`finally` クリーンアップ/`PublishError.uploaded`/`/tmp/kolt_publish_<pid>_*` 規約をそのまま流用。

### Technology Stack

| Layer | Choice / Version | Role in Feature | Notes |
|-------|------------------|-----------------|-------|
| CLI | Kotlin/Native linuxX64 | publish 起動・診断出力 | 既存 |
| Services | `publish/SourcesJar.kt`（新）, `publish/Publisher.kt`（改） | 収集・順序統合 | 新規依存なし |
| Infrastructure / Runtime | `infra/ZipWriter.kt`（新）, `infra/Crc32.kt`（新）, POSIX `fopen`/`fwrite` | バイナリ書き出し・CRC-32 | `@OptIn(ExperimentalForeignApi::class)` を関数単位で付与 |

> zlib の crc32 は libcurl/libarchive の `.def` がヘッダを宣言しておらず Kotlin へ露出しないため流用不可（research.md 参照）。CRC-32 はテーブル方式で自前実装。

## File Structure Plan

### New Files
```
src/nativeMain/kotlin/kolt/infra/Crc32.kt          # CRC-32 (IEEE 802.3, table-based), pure
src/nativeMain/kotlin/kolt/infra/ZipWriter.kt      # STORE-only ZIP writer + ZipEntry/ZipWriteError
src/nativeMain/kotlin/kolt/publish/SourcesJar.kt   # collect .kt from build.sources, build sources jar
```

### Modified Files
- `src/nativeMain/kotlin/kolt/infra/FileSystem.kt` — 新設 `readFileBytes(path): Result<ByteArray, OpenFailed>`（バイナリ読み取り。`readFileAsString` は String 化で lossy のため使えない）。
- `src/nativeMain/kotlin/kolt/publish/MavenLayout.kt` — `sourcesJarFileName(artifact, version)` 追加。
- `src/nativeMain/kotlin/kolt/publish/Publisher.kt` — `publish.sources` 時に sources jar をステージ・checksum・jar 群と pom 群の間に挿入。`buildSources` を注入可能にしてテスト容易化。生成失敗はアップロード前に `Err`。
- `src/nativeMain/kotlin/kolt/publish/PublishError.kt` — `SourcesJarFailed(message)` variant 追加。
- `src/nativeMain/kotlin/kolt/cli/PublishCommands.kt` — `publishDiagnostic` に `SourcesJarFailed` ケース追加。
- `src/nativeMain/kotlin/kolt/config/Config.kt` — `RawPublishSection.sources: Boolean = false`、`PublishSection.sources: Boolean`、`liftPublishSection` の `Ok(PublishSection(...))` に `sources = raw.sources` を追加。

### Test Files
```
src/nativeTest/kotlin/kolt/infra/Crc32Test.kt          # 既知ベクタ
src/nativeTest/kotlin/kolt/infra/ZipWriterTest.kt      # 妥当性(extractArchive round-trip) + バイト決定性
src/nativeTest/kotlin/kolt/publish/SourcesJarTest.kt   # 収集・エントリパス・空・決定性
```
既存テストの拡張: `PublisherTest.kt`（順序・report・生成失敗の早期 abort）、`LiftPublishSectionTest.kt`（`sources` default/true/非真偽値）、`PublishCommandsTest.kt`（`SourcesJarFailed` 診断文言）。

## System Flows

```mermaid
flowchart TD
  Start[publish PublishSection auth] --> Pom[generate and stage POM]
  Pom --> JarCk[checksumItems main jar]
  JarCk --> SrcGate{publish.sources true}
  SrcGate -- no --> PomCk[checksumItems pom]
  SrcGate -- yes --> Build[buildSourcesJar to tmp]
  Build -- Err --> Abort[return SourcesJarFailed before any upload]
  Build -- Ok --> SrcCk[checksumItems sources jar]
  SrcCk --> PomCk
  PomCk --> Upload[upload items in order jar then sources then pom]
  Upload --> Report[PublishReport includes sources files]
```

**Key decisions**:
- sources jar の生成・checksum はアップロードループの **前** に完了させる。失敗は `SourcesJarFailed` で全 upload を行わず中止（4.1, 2.6）。
- items 順は `jar群 → sources群 → pom群`。POM が最後である不変条件を保つ（3.3）。
- 生成した sources jar と checksums は `stagedTemp` に積み `finally` で削除（既存 D5 規約）。

## Requirements Traceability

| Requirement | Summary | Components | Interfaces |
|-------------|---------|------------|------------|
| 1.1 | sources=true で生成・アップロード | Publisher, SourcesJar | `publish(...)` |
| 1.2 | キー不在は false 既存挙動 | Config | `RawPublishSection.sources=false` |
| 1.3 | false は何もしない | Publisher | `publish.sources` 分岐 |
| 1.4 | 非真偽値は ParseFailed | Config | ktoml decode → catch → `ConfigError.ParseFailed` |
| 1.5 | kind 非依存 | PublishCommands | kind 分岐を入れない（既存） |
| 2.1 | ファイル名 | MavenLayout | `sourcesJarFileName` |
| 2.2 | ディレクトリ root を相対パスで収集 | SourcesJar | `collectEntries` |
| 2.3 | 単一ファイル root は basename | SourcesJar | `collectEntries` |
| 2.4 | 妥当なアーカイブ | ZipWriter | `writeStoredZip` |
| 2.5 | バイト決定性・パス重複の決定性 | ZipWriter, SourcesJar | 固定 timestamp・sort |
| 2.6 | ソース皆無で中止 | SourcesJar | `SourcesJarError.NoSources` |
| 3.1 | sources の checksum | Publisher | `checksumItems` 流用 |
| 3.2 | 独立 POM/metadata なし | Publisher | sources 用 POM を作らない |
| 3.3 | POM 最後の順序保証 | Publisher | items 並び |
| 3.4 | 成功通知に sources を含む | Publisher | `PublishReport.files` |
| 4.1 | 生成失敗で upload 前に中止 | Publisher | `SourcesJarFailed` |
| 4.2 | upload 失敗は既存意味論 | Publisher | `classify` 流用 |

## Components and Interfaces

| Component | Layer | Intent | Req Coverage | Key Dependencies | Contracts |
|-----------|-------|--------|--------------|------------------|-----------|
| Crc32 | infra | CRC-32 計算 | 2.4 | — | Service |
| ZipWriter | infra | STORE-only ZIP 書き出し | 2.4, 2.5 | Crc32, FileSystem (P0) | Service |
| SourcesJar | publish | `.kt` 収集と jar 生成 | 2.1–2.6 | ZipWriter, FileSystem, MavenLayout (P0) | Service |
| Publisher (改) | publish | sources を順序統合 | 1.1,1.3,3.1–3.4,4.1,4.2 | SourcesJar, Checksums, Uploader (P0) | Service |
| Config (改) | config | `sources` スキーマ | 1.2,1.4,1.5 | — | State |

### infra

#### Crc32
| Field | Detail |
|-------|--------|
| Intent | IEEE 802.3 CRC-32 を ByteArray から算出 |
| Requirements | 2.4 |

**Responsibilities & Constraints**: 純関数。例外を投げない（戻りは値）。テーブルは初回 lazy 構築。

##### Service Interface
```kotlin
fun crc32(bytes: ByteArray): UInt
```
- Postconditions: 既知ベクタ（空 = 0x00000000、`"123456789"` = 0xCBF43926）に一致。

#### ZipWriter
| Field | Detail |
|-------|--------|
| Intent | エントリ列を STORED（method 0）ZIP として 1 ファイルに書き出す |
| Requirements | 2.4, 2.5 |

**Responsibilities & Constraints**
- 各エントリに local file header（sig `0x04034b50`）→ データ → 末尾に central directory（`0x02014b50`）→ EOCD（`0x06054b50`）を書く。サイズ既知のため data descriptor なし。
- CRC-32 と圧縮前/後サイズ（STORED なので同値）を両ヘッダに格納。
- **決定性**: エントリの DOS date/time は固定値（1980-01-01 00:00:00）。エントリ順は呼び出し側が与えた順を保持（SourcesJar が sort 済みで渡す）。
- バイナリ書き出しは内部で `fopen(path,"wb")` + `fwrite`（`@OptIn(ExperimentalForeignApi::class)`）。

**Dependencies**: Outbound: Crc32 (P0)。External: POSIX stdio (P0)。

##### Service Interface
```kotlin
data class ZipEntry(val name: String, val content: ByteArray)
data class ZipWriteError(val path: String)

fun writeStoredZip(outputPath: String, entries: List<ZipEntry>): Result<Unit, ZipWriteError>
```
- Preconditions: `name` は `/` 区切りの相対パス、先頭 `/` なし。
- Postconditions: 出力は `extractArchive` および標準 ZIP/JAR ツールで展開可能。同一 `entries` から同一バイト列。

**Implementation Notes**
- Risks: ヘッダのフィールド幅/エンディアン（ZIP は little-endian）誤りは自前リーダでは気付けない → 実 reader（`extractArchive`）round-trip で検証（[[feedback_seam_bug_needs_real_integration_test]]）。

### publish

#### SourcesJar
| Field | Detail |
|-------|--------|
| Intent | `config.build.sources` から `.kt` を集め sources jar を生成 |
| Requirements | 2.1–2.6 |

**Responsibilities & Constraints**
- 各 `config.build.sources` エントリについて: `isDirectory` なら `listKotlinFiles`（再帰・`.kt`・sort 済み）で収集し、エントリ名 = そのディレクトリからの相対パス。`isRegularFile` なら名前 = basename（`.kt` のみ対象）。
- 収集 0 件なら `Err(SourcesJarError.NoSources)`（root 不在もここに含む）。
- エントリ名で安定 sort。重複名は先勝ち（決定的）。各ファイルを `readFileBytes` で読み `ZipEntry` 化、`writeStoredZip` を呼ぶ。
- 割り切り: 全ソースを `ByteArray` でメモリに載せてから書き出す。sources は小さい前提でストリーミングは非対象（巨大プロジェクトで全ソース同時常駐になる点は許容）。

**Dependencies**: Outbound: ZipWriter, FileSystem (`listKotlinFiles`/`isDirectory`/`isRegularFile`/`readFileBytes`), MavenLayout (P0)。

##### Service Interface
```kotlin
sealed class SourcesJarError {
  object NoSources : SourcesJarError()
  data class ReadFailed(val path: String) : SourcesJarError()
  data class WriteFailed(val path: String) : SourcesJarError()
}

fun buildSourcesJar(config: KoltConfig, outputPath: String): Result<Unit, SourcesJarError>
```
- Preconditions: cwd がプロジェクトルート（既存 publish と同じ前提）。
- Postconditions: `outputPath` に決定的 sources jar が生成される。

#### Publisher (改)
| Field | Detail |
|-------|--------|
| Intent | sources jar をステージ・checksum・順序統合 |
| Requirements | 1.1, 1.3, 3.1–3.4, 4.1, 4.2 |

**Responsibilities & Constraints**
- `publish.sources` が true のとき: `sourcesJarFileName` で命名し `/tmp/kolt_publish_<pid>_<name>` へ `buildSources` 実行。`Err` は `PublishError.SourcesJarFailed(message)` に変換し **upload 前に return**（uploaded は空）。
- `checksumItems(sourcesPath, sourcesName, publish)` を main jar 群の後・pom 群の前へ挿入。staged temp に sources jar/checksums を追加。
- `buildSources: (KoltConfig, String) -> Result<Unit, SourcesJarError>` を引数注入（default `::buildSourcesJar`）し、PublisherTest がファイル生成なしで順序・分岐を検証できるようにする。

##### Service Interface（変更箇所）
```kotlin
fun publish(
  builtJarPath: String,
  config: KoltConfig,
  publish: PublishSection,
  auth: RepositoryAuth,
  upload: (...) -> Result<Unit, UploadError> = ::uploadFile,
  buildSources: (KoltConfig, String) -> Result<Unit, SourcesJarError> = ::buildSourcesJar,
): Result<PublishReport, PublishError>
```

#### Config (改)
- `RawPublishSection` に `val sources: Boolean = false` を追加。`PublishSection` に `val sources: Boolean`。`liftPublishSection` の `Ok(PublishSection(...))` に `sources = raw.sources`。
- 非真偽値（`sources = "yes"` 等）は ktoml の decode 失敗 → 既存 catch（`SerializationException`/`IllegalArgumentException`）→ `ConfigError.ParseFailed`。ktoml の lenient coercion 有無は実テストで pin（[[reference_ktoml_decode_quirks]]）。

## Error Handling

### Error Strategy
全て kotlin-result `Result<V, E>` で表現（例外禁止）。kotlin-result 2.x は value class のため `is Ok`/`is Err` 不可、`getOrElse`/`getError`/`isErr` を使う（[[feedback_kotlin_result_value_class]]）。

### Error Categories and Responses
- **設定エラー**: `sources` 非真偽値 → `ConfigError.ParseFailed`（早期ゲートで build/upload 前に中止、1.4）。
- **生成エラー**: `SourcesJarError`（NoSources/ReadFailed/WriteFailed）→ Publisher が `PublishError.SourcesJarFailed(message)` に変換。CLI は `EXIT_PUBLISH_ERROR`、`uploaded` 空なので部分公開警告は出さない（4.1, 2.6）。空ソースは hard fail を維持し、診断文言で原因を name する（例: `[publish] sources = true ですが収集対象の .kt が見つかりません; [build] sources を確認してください`）。黙ってスキップすると opt-in したのに sources が付かず気付けないため、本体公開ごと中止する方を採る。
- **アップロードエラー**: sources jar/checksum の upload 失敗は既存 `classify` 経路を通り、`uploaded` 一覧付きで通知（4.2）。

### Monitoring
追加の監視面なし。診断は既存 `eprintDiagnostic` 経由。`SourcesJarFailed` の文言は原因（no sources / read / write）を含めるが、パス以外の秘匿情報は持たない。

## Testing Strategy

### Unit Tests
- `Crc32Test`: 既知ベクタ（空 / `"123456789"` = 0xCBF43926 / 既知バイナリ）で値一致。
- `SourcesJarTest`: ①ディレクトリ root の `.kt` 再帰収集とパッケージ相対エントリ ②単一ファイル root は basename ③`.kt` 以外/test sources を含めない ④収集 0 件で `NoSources` ⑤同一入力でエントリ列が決定的。
- `LiftPublishSectionTest`: `sources` 省略→false、`true`→true、`sources = "yes"`/`1`→`ParseFailed`。

### Integration Tests
- `ZipWriterTest`: `writeStoredZip` 出力を `extractArchive` で展開し、エントリ名と内容が往復一致（実 reader 検証）。同一 `entries` 2 回生成でバイト一致（決定性）。
- `PublisherTest`（拡張）: ①`sources=true` で upload 順が `jar群 → sources群 → pom群`（POM 最後）②`PublishReport.files` に sources jar と checksums を含む ③`buildSources` が `Err` を返すと一切 upload せず `SourcesJarFailed`（fake upload が呼ばれないことを assert）。
- `PublishCommandsTest`（拡張）: `SourcesJarFailed` が `EXIT_PUBLISH_ERROR` と原因入り文言にマップされる。

> 各テストが押さえる固有 regression を 1 行で言える範囲に絞る（[[feedback_sdd_test_inflation]]）。実 wire 通し（`KOLT_PUBLISH_WIRE_IT`）への sources 追加は #21 の wire IT に余裕があれば 1 ケース足す程度に留め、過剰発注しない。
