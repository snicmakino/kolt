# Requirements Document

## Project Description (Input)
Build and upload a sources JAR in `kolt publish` (issue #448, split out of #21).

Problem: `kolt publish` currently uploads the main JAR and POM but not a sources JAR, so consumers' IDEs cannot attach sources for a kolt-published library.

Done when: when opted in, `kolt publish` builds and uploads `<artifactId>-<version>-sources.jar` (with `.md5`/`.sha1` checksums, no separate POM entry) alongside the main artifact (jar + pom + checksums).

Confirmed design decisions:
- ZIP writer: a new hand-rolled STORE-only (uncompressed, compression method 0) ZIP writer in Kotlin/Native, no new dependency. The libarchive cinterop stays read-only (ADR 0031 not reopened). A STORED, uncompressed ZIP is a valid sources JAR for Maven consumers.
- Opt-in mechanism: a new `[publish]` config key `sources = true` (default false) in kolt.toml. No new CLI flag.
- Sources jar contents: collect source files from `config.build.sources` roots (the same roots passed to the compiler), preserving package-relative paths inside the jar.
- Upload ordering/integrity: the sources jar and its checksums upload alongside the main artifact; it gets `.md5`/`.sha1` checksums but no separate POM entry, consistent with existing publish behavior in `src/nativeMain/kotlin/kolt/publish/Publisher.kt`.

Key existing files: src/nativeMain/kotlin/kolt/publish/Publisher.kt, MavenLayout.kt, src/nativeMain/kotlin/kolt/cli/PublishCommands.kt, src/nativeMain/kotlin/kolt/config/Config.kt (PublishSection), src/nativeMain/kotlin/kolt/infra/ for the new ZipWriter.kt.

## Introduction
`kolt publish`（#21）は main JAR・POM・各チェックサムをアップロードするが sources JAR は出さないため、kolt で公開したライブラリの consumer は IDE でソースを参照できない。本機能は、明示的に opt-in したプロジェクトに対して `kolt publish` が `<artifactId>-<version>-sources.jar` をビルドし、`.md5`/`.sha1` 付きで main artifact と並べてアップロードできるようにする。opt-in していない既存の publish 挙動は一切変えない。

## Boundary Context
- **In scope**: `[publish]` に opt-in キーを追加すること、`config.build.sources` 以下のソースファイルから sources JAR を生成すること、生成物を checksums 付きでアップロードフローに組み込むこと、ZIP/JAR を書き出す新規ライタ。
- **Out of scope**: javadoc/Dokka JAR（#446）、Maven Central 固有の要件（#447）、`maven-metadata.xml` の生成、sources JAR 用の独立した POM エントリ、libarchive cinterop の read-only 契約の変更（ADR 0031 は据え置き）、ソース root 以外（test sources、依存ソース、生成物）の取り込み。
- **Adjacent expectations**: 既存の publish パイプライン（POM 生成・チェックサム・アップロード順序・部分公開時の通知）はそのまま流用し、sources JAR はその成果物セットに追加されるだけである。`kolt publish` が常に release プロファイルで自前ビルドしてから公開する前提（#21）は維持する。

## Requirements

### Requirement 1: sources JAR の opt-in 設定
**Objective:** ライブラリ公開者として、`kolt.toml` の `[publish]` で sources JAR の公開を明示的に有効化したい。そうすれば既存の公開挙動を壊さずに、必要なプロジェクトだけソース添付を選べる。

#### Acceptance Criteria
1. Where `[publish]` に `sources = true` が指定されている場合, the publish command shall sources JAR をビルドしアップロード対象に含める。
2. When `[publish]` に `sources` キーが存在しない場合, the publish command shall `sources = false` とみなし、main JAR・POM・各チェックサムのみを公開する（既存挙動）。
3. Where `[publish]` に `sources = false` が指定されている場合, the publish command shall sources JAR を一切ビルドもアップロードもしない。
4. If `sources` の値が真偽値として解釈できない場合, then the config parser shall `kolt publish` の他の早期ゲートと一貫した `ParseFailed` を返し、ビルドもアップロードも行わない。
5. Where `sources = true` の場合, the publish command shall プロジェクトの `kind`（lib / app）に関わらず同一の sources JAR 生成・アップロードを行う（publish 自体が `kind` を gate しない既存挙動と一貫）。

### Requirement 2: sources JAR の生成
**Objective:** ライブラリ公開者として、プロジェクトのソースを Maven 慣習どおりのレイアウトで含む sources JAR を生成したい。そうすれば consumer の IDE がソースを正しく解決できる。

#### Acceptance Criteria
1. When sources JAR をビルドするとき, the publish command shall ファイル名を `<artifactId>-<version>-sources.jar` とする。
2. When `config.build.sources` のエントリがディレクトリのとき, the publish command shall そのディレクトリ以下の `.kt` ファイルを再帰的に収集し、当該ディレクトリからの相対パスを JAR 内エントリパスとして配置する。
3. When `config.build.sources` のエントリが単一ファイルのとき, the publish command shall そのファイルをファイル名（basename）を JAR 内エントリパスとして配置する。
4. The sources JAR shall 標準の ZIP/JAR ツール（`unzip`・`jar`・Maven・IDE）で展開可能な妥当なアーカイブとする。
5. When 同一入力から sources JAR をビルドするとき, the publish command shall バイト単位で同一の出力を生成する（エントリのタイムスタンプは固定、エントリ順は決定的）。同一 JAR 内エントリパスが重複した場合も決定的に振る舞う。
6. If 収集対象の `.kt` ソースが 1 件も無い場合, then the publish command shall 公開を中止し、原因の分かるエラーを返してアップロードを行わない。

### Requirement 3: sources JAR のアップロードと整合性
**Objective:** ライブラリ公開者として、sources JAR を main artifact と同じ整合性保証のもとで公開したい。そうすれば consumer は壊れた、または半端な公開物に当たらない。

#### Acceptance Criteria
1. When sources JAR を公開するとき, the publish command shall sources JAR に対して `.md5` と `.sha1` のチェックサムを生成し、Maven デフォルトレイアウトの所定パスへアップロードする。
2. When sources JAR を公開するとき, the publish command shall sources JAR 専用の POM エントリや `maven-metadata.xml` を生成しない。
3. When 成果物をアップロードするとき, the publish command shall main JAR とそのチェックサムが POM より先に届く既存の順序保証を維持し、consumer が JAR の無い解決可能な POM を見ることがないようにする。
4. When 公開が成功したとき, the publish command shall アップロード済みファイルの通知に sources JAR とそのチェックサムを含める。

### Requirement 4: sources JAR 関連の失敗時の振る舞い
**Objective:** ライブラリ公開者として、sources JAR の生成やアップロードが失敗した場合に、その状況が正直に伝わってほしい。そうすれば半端な公開に気付ける。

#### Acceptance Criteria
1. If sources JAR の生成（ソース読み取り・アーカイブ書き出し）が失敗した場合, then the publish command shall いかなるファイルもアップロードする前に公開を中止し、原因の分かるエラーを返す。
2. If sources JAR またはそのチェックサムのアップロードが失敗した場合, then the publish command shall 既存のアップロード失敗時と同じ意味論で停止し、それまでにアップロード済みのファイル一覧を付けて通知する。
