# Gap Analysis: 448-sources-jar

## 現状調査（Current State）

### publish パイプライン（既存・流用対象）
- `cli/PublishCommands.kt::doPublish` — 早期ゲート（config parse → `[publish]` 有無 → env auth 解決）→ `doBuild(Profile.Release)` → `outputJarPath` → `publish(...)`。
- `publish/Publisher.kt::publish` — POM 生成 → `/tmp/kolt_publish_<pid>_*` にステージ → `checksumItems` で `.md5`/`.sha1` を生成 → 固定順（jar 群 → pom 群）で `uploadFile` を PUT → `finally` で staged temp を削除。`UploadItem(localPath, fileName)` 単位。
- `publish/MavenLayout.kt` — `repoFilePath` / `jarFileName` / `pomFileName`（純関数）。
- `publish/PublishError.kt` — `PublishReport(coordinates, repository, files)` と各エラー variant（`uploaded` 一覧を保持）。
- `config/Config.kt` — public `PublishSection(group, repository, auth, pom)`、internal `RawPublishSection`（strict-unknown-keys、`liftPublishSection` で de-sugar）。`BuildSection.sources: List<String>`。

### 流用できる infra
- `infra/FileSystem.kt::listKotlinFiles(dir)` — 再帰で `.kt` のみ収集、sort 済み、`Result<List<String>, ListFilesFailed>`。`expandKotlinSources` も同様。
- `infra/Checksums.kt::computeMd5/computeSha1(filePath)` — ファイルストリームから hex。sources JAR にもそのまま使える。
- `infra/Uploader.kt::uploadFile(url, filePath, headers)` — ファイルベース PUT。staged sources JAR をそのまま渡せる。
- `infra/FileSystem.kt::writeFileAsString` — **String 専用**（`encodeToByteArray`）。バイナリ ZIP には使えない。

## Requirement → Asset Map

| Requirement | 既存資産 | ギャップ |
|---|---|---|
| 1: opt-in `sources` キー | `RawPublishSection` / `liftPublishSection` / `PublishSection` | **Missing**: `sources: Boolean = false` を Raw・public・lift に追加。非真偽値の `ParseFailed` 化は実テストで pin（D8）。 |
| 1.5: kind 非依存 | `PublishCommands.doPublish`（kind を gate しない） | 追加実装不要。kind 分岐を入れないことを明示（D6）。 |
| 2.1 ファイル名 | `MavenLayout.jarFileName` | **Missing**: `sourcesJarFileName(artifact, version)` を追加。 |
| 2.2 ディレクトリ root の収集とエントリパス | `listKotlinFiles` | **Constraint**: 相対パスは prefix strip。`.kt` のみ（D2 確定）。 |
| 2.3 単一ファイル root | `expandKotlinSources`（file を as-is で許容） | **Missing**: file エントリは basename で配置（D3 確定）。`listKotlinFiles` を file へ直接渡すと `opendir` 失敗で `Err` になる点に注意。 |
| 2.4 妥当なアーカイブ | なし | **Missing（中核）**: STORE-only ZIP writer。CRC-32 も無いので新規実装。 |
| 2.5 再現性・パス重複の決定性 | `listKotlinFiles` は sort 済み | **Missing**: 固定タイムスタンプ・決定的エントリ順（D7 確定）。 |
| 2.6 ソース皆無で中止 | publish の早期 Err パターン | **Missing**: 収集 0 件を `PublishError` 化。 |
| 3.1 checksums | `computeMd5/Sha1` + `checksumItems` | 流用可。sources 用 `UploadItem` セットを追加。 |
| 3.2 独立 POM/metadata なし | 既存も metadata 非生成（5.3） | 追加実装不要（sources 用 POM を作らないだけ）。 |
| 3.3 アップロード順序 | `publish` の固定順 | **Constraint**: sources をどこに挟むか。POM を最後に保つ（下記 D4）。 |
| 3.4 成功通知に含める | `PublishReport.files` / `uploaded` | 流用可（item を足せば自動で載る）。 |
| 4.1 生成失敗で全停止 | `publish` 冒頭の POM ステージ失敗パターン | sources 生成を upload ループ前に置けば自然に満たす。 |
| 4.2 アップロード失敗の意味論 | `classify` / `uploaded` 一覧 | 流用可。 |

## 新規 capability の要点（ZIP STORED）
- STORED（method 0、無圧縮）でも **CRC-32 は local header と central directory の両方で必須**。CRC-32 実装がリポジトリに存在しない → 標準テーブル方式で自前実装が必要。
- 構造: local file header（sig `0x04034b50`）→ ファイルデータ → central directory header（`0x02014b50`）→ end of central directory record（`0x06054b50`）。サイズは事前に全読みするので data descriptor 不要。
- sources JAR はマニフェスト不要（Maven は sources jar に `META-INF/MANIFEST.MF` を要求しない）。プレーンな STORED zip で consumer・IDE が展開可能。
- バイナリ書き出しは `writeFileAsString` 不可。ZipWriter 内で `fopen("wb")`+`fwrite` を直接使うか、`writeFileBytes` ヘルパを足す。
- 再現性: DOS date/time は固定値（例: 1980-01-01 or 全 0）にして決定的にする。

## 実装アプローチ（Options）

### Option A: Publisher を直接拡張（zip ロジックも publish 内）
- Publisher に collect+zip+CRC を直書き。
- ✅ ファイル数最小。 ❌ Publisher が肥大化、ZIP writer を単体テストしづらい、再利用不可。

### Option B: 全部新規コンポーネント（推奨ベース）
- `infra/ZipWriter.kt`（汎用 STORE-only writer + CRC-32）、`publish/SourcesJar.kt`（root から収集しエントリ算出して ZipWriter 呼び出し）。Publisher は sources item セットを足すだけ。
- ✅ 関心分離、ZIP writer を単体テスト（unzip/jar で読めるか）しやすい、将来の jar 生成にも再利用可。 ❌ ファイル増。

### Option C: ハイブリッド（**採用推奨**）
- `infra/ZipWriter.kt` を汎用に切り出し（`infra` の純度方針 ADR 0004 に沿って IO は端に寄せる）、収集とエントリ算出は `publish/SourcesJar.kt` に置き、Publisher.publish に opt-in 分岐と item 合流だけ足す。
- ✅ B の利点 + Publisher への侵襲を最小化。 既存の `checksumItems`/`UploadItem`/`finally` クリーンアップにそのまま乗る。

## 設計フェーズに送る決定事項（Decisions）

レビュー（独立サブエージェント）を経て確定済み。

- **D1（CRC-32 実装）**: テーブル方式の純 Kotlin 実装。`infra` に置き単体テストで既知ベクタ検証。zlib の crc32 は libcurl/libarchive の `.def` がヘッダを宣言していないため Kotlin 側へ露出せず、流用不可（確認済み）。
- **D2（収集対象）= 確定: `.kt` のみ**。`listKotlinFiles` を流用し "コンパイラに渡す root" と一致させる。resources（`BuildSection.resources` は別フィールド）は Boundary で out-of-scope 宣言済みのため取り込まない。defer しない。
- **D3（source エントリの形）= 確定: ディレクトリ／単一ファイル両対応**。`config.build.sources` は kotlinc に verbatim 渡され、ディレクトリ root と単一 `.kt` ファイルの両方を取り得る（`Builder.kt:116` / `expandKotlinSources` が file エントリを as-is で許容）。ディレクトリは相対パスで配置、単一ファイルは basename で配置（Req 2.2 / 2.3）。複数エントリが同一 JAR 内パスを出す稀ケースは決定的に振る舞う（Req 2.5、検出機構は作らない＝過剰仕様を避ける）。
- **D4（アップロード順序）**: 既存の「jar 群 → pom 群、POM を最後」を維持し、sources 群は main jar 群の直後・POM 群の前に挿入する案を推奨（POM が最後＝整合性保証 Req 3.3 を維持）。
- **D5（ステージ場所/クリーンアップ）**: 既存 `/tmp/kolt_publish_<pid>_*` 規約に合わせ、sources jar と checksums も `stagedTemp` に積んで `finally` 削除。
- **D6（kind 相互作用）= 確定: kind 非依存で常に honor**。`kolt publish` は `kind`（lib/app）を gate しない既存挙動と一貫させ、`sources = true` なら kind に関わらず生成・アップロードする（Req 1.5）。
- **D7（再現性）= 確定: バイト単位で決定的**。ZIP エントリのタイムスタンプは固定値、エントリ順は決定的（`listKotlinFiles` は sort 済み）。mtime 由来にしない（WSL2 9p 1s mtime 罠 [[feedback_mtime_unittest_gotcha]] を回避、Req 2.5）。
- **D8（`sources` 非真偽値の扱い）**: ktoml の boolean coercion は lenient なことがある（[[reference_ktoml_decode_quirks]]）。`sources = "yes"` / `sources = 1` 等が `ParseFailed` 化することを推論で済ませず、ConfigParserTest の実ケースで pin する（Req 1.4）。

## Effort / Risk
- **Effort: M（3–7 日）** — opt-in スキーマ追加は小、収集・順序統合は既存パターン流用で小〜中、ZIP writer + CRC-32 が新規で中核。
- **Risk: Medium** — 主因はハンドメイド ZIP/CRC-32 の正しさ。実際に `unzip -t` / `jar tf` / Maven 解決で読めることを実通しテストで lock する必要（[[feedback_seam_bug_needs_real_integration_test]] の趣旨）。バイナリ書き出し経路も新規。
