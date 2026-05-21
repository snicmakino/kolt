# Requirements Document

## Project Description (Input)

**Source**: issue #21 — `kolt publish` to a generic Maven repository. Milestone v0.21.0.
Related: #447 (Maven Central via Sonatype Central Portal — depends on this spec, additive),
#446 (real javadoc via Dokka — independent). Closest existing ADR for the auth/credential
contract delta: `docs/adr/0034-private-maven-repos.md` (fetch-side auth; publish-side was
explicitly deferred there per #416 — treat as input to design.md, not re-derived).

**Problem owner**: kolt library authors who want to publish a kolt-built artifact so that
other projects can depend on it. Today `kolt build` produces a JAR but kolt offers no POM
generation and no upload path, so publishing is impossible without falling back to Maven/Gradle.

**Current situation**: `KoltConfig` carries `name` (→ artifactId) and `version` but no
`group` and no POM metadata; there is no `[publish]` table. `RepositoryAuth` (Bearer/Basic)
exists but is fetch-side only; #416 (private-maven-repos, ADR 0034) deliberately deferred
publish-side auth and env-var indirection. The infra HTTP layer is GET-only — no PUT.

**What should change**: Add a `kolt publish` command that builds the JAR, generates a
`pom.xml` from `kolt.toml` metadata, and uploads JAR + POM + checksums to a configured
generic Maven repository over authenticated HTTP PUT. Verified against GitHub Packages and
a Nexus-style repository.

**Scope decisions taken at requirements time** (from 壁打ち + research + 独立レビュー):
- `maven-metadata.xml` は v0.21.0 では生成しない。exact version は pom+jar+checksum で
  Maven/Gradle から解決可能。Nexus/GitHub Packages はサーバ側で metadata を再生成する
  ケースが多い。version 一覧/`RELEASE` 解決は #447 以降の拡張余地。
- 公開認証は HTTP Basic（非機密 `username` + env 経由 `password`）と HTTP Bearer（env
  経由 `token` のみ）の両対応。GitHub Packages は Basic+username 必須のため Bearer-only
  では不可。機密値は常に `{ env = "VAR" }` 参照、`username` だけ literal 可。
- `kolt publish` は **release プロファイル**でビルドした成果物（`build/release/<name>.jar`）
  を公開する。JVM の `--release` は ADR 0030 上 no-op で成果物内容に差はないが、公開物は
  release partition を単一の真実とする（利用者契約として固定し設計時の推測を排す）。
- **sources JAR は #448 へ切り出し**、本 spec の対象外。kolt は現状 ZIP/JAR を書けず
  （libarchive は read-only、ADR 0031）、zip-writer は #21 最大の能力ギャップのため。
  v0.21.0 の `kolt publish` は jar + pom + checksum のみを出す最小カット。

## Introduction

`kolt publish` は、kolt でビルドした JVM ライブラリを汎用 Maven リポジトリ（GitHub
Packages / 社内 Nexus / GitLab / Cloudsmith）へ公開するコマンドである。利用者は
`kolt.toml` の `[publish]` で公開先座標と認証元を宣言し、機密トークンは環境変数経由で
渡す。公開された成果物は Maven/Gradle から `group:artifact:version` で解決でき、POM が
推移的依存の唯一の真実となる。Maven Central（GPG 署名・Sonatype Central Portal）と
Dokka javadoc は本 spec の対象外で、それぞれ #447 / #446 が引き継ぐ。本 spec は #447 が
書き直しでなく追加実装になるよう、POM メタデータスキーマと公開経路の拡張余地を残す。

## Boundary Context

- **In scope**: `[publish]` スキーマと検証; POM 生成（座標 + 依存 scope マッピング）;
  release プロファイルの main JAR; 各ファイルの `.md5` / `.sha1` チェックサム; HTTP PUT
  によるアップロード; 環境変数を機密元とする Basic / Bearer 公開認証;
  成否・部分失敗・認証失敗・バージョン衝突の利用者向け診断と終了コード意味付け。
- **Out of scope**:
  - `maven-metadata.xml` の生成・アップロード（v0.21.0 の意図的決定。Req 5.3 で testable
    化。成果物は exact version で解決可能なまま）。
  - **sources JAR の生成・アップロード（#448 へ分離）**。新規 zip-writer 能力を要し、
    その戦略（libarchive-write 拡張 vs 手書き STORE-only writer）と ADR 0031 更新可否は
    #448 の design で決める。
  - GPG 署名 / Sonatype Central Portal bundle upload / javadoc JAR（#447）。
  - Dokka 生成の実 javadoc（#446）。
  - `--dry-run` / 公開プレビュー（将来検討、本 spec では提供しない）。
  - native klib の publish、SNAPSHOT バージョン意味論。
  - 公開前のリモート存在事前チェック（kolt はサーバの拒否に反応する。先回り探索しない）。
  - 部分アップロード済みバージョンの自動ロールバック/クリーンアップ（非アトミック
    プロトコル。kolt は報告するが巻き戻さない）。
- **Adjacent expectations**:
  - 公開側の認証情報モデルは、#416 が publish 側で先送りした取得側
    `[repositories.<name>]` の literal-credential モデルとは意図的に別物である。`[publish]`
    は独立した `url` を持ち、`[repositories.<name>]` を参照しない（取得/公開の関心を分離）。
    この contract delta は設計時に ADR 0034 へ畳み込む（新規 ADR は publish wire 自体が
    必要とする場合のみ — 設計判断）。
  - 公開側は機密の env 参照（`{ env = "VAR" }`）を**意図的に導入する**。取得側は ADR
    0032 / 0034 で v1.0 の env 間接参照を見送っているため、これは board 全体の一貫性から
    の意識的な乖離である（CI で機密を `kolt.toml` に置けないため）。乖離は ADR 0034 へ
    明記する。設計開始前に #416 の取得側 credential フィールド形状が確定済みであることを
    確認する（実装は landed だが ADR 0034 doc は要追随）。
  - POM メタデータスキーマは Central 必須項目の全集合を今受理する。これは #447（Maven
    Central）を rewrite でなく additive な拡張にするためであり、その完全性の enforcement
    は #447 の責務であって本機能の責務ではない。
  - アップロードの振る舞いは #447 の bundle-upload 経路へ拡張可能であることが期待される
    が、その seam 自体は設計コミットメントであり利用者観測可能な要件ではない。

## Requirements

### Requirement 1: `kolt publish` コマンドとビルド前提

**Objective:** kolt でライブラリを書く開発者として、`kolt publish` 一発でビルドから
Maven リポジトリ公開までを完結したい。そうすれば他プロジェクトが依存できる。

#### Acceptance Criteria

1. When the user runs `kolt publish`, the kolt publish command shall build the project artifact in the release profile and shall publish the release-profile JAR.
2. If the project build fails, the kolt publish command shall abort without uploading any file and exit with a non-zero status.
3. When all required files have been uploaded successfully, the kolt publish command shall exit with status 0 and report the published coordinates (groupId:artifactId:version) and the target repository on stdout.
4. If any failure occurs during publish, the kolt publish command shall exit with a non-zero status and emit a human-readable diagnostic on stderr.
5. The kolt publish command shall be invocable independently of whether a prior `kolt build` was run in the working tree.

### Requirement 2: `[publish]` 設定スキーマと検証

**Objective:** kolt 利用者として、公開先と座標を `kolt.toml` の `[publish]` で宣言的に
指定したい。そうすれば公開設定をレビュー/diff でき、誤公開を防げる。

#### Acceptance Criteria

1. The kolt config parser shall accept a `[publish]` table containing a required `group` field and a required `repository` field holding the target repository's base URL, and the `[publish]` table shall not reference a `[repositories.<name>]` entry.
2. If `kolt publish` is invoked while the `[publish]` table is absent, the kolt publish command shall fail with a message stating that publish configuration is required and naming the missing table.
3. If `[publish].group` is missing, empty, or all Unicode whitespace, the kolt config parser shall reject the configuration with a message naming the offending field and the source file.
4. If `[publish].repository` is missing, empty, or not an absolute http(s) URL, the kolt config parser shall reject the configuration with a message naming the offending field and the source file.
5. The kolt config parser shall accept optional POM metadata fields (`description`, `url` for the project homepage, `license`, `developers`, `scm`) under publish configuration without requiring them for the generic-repository path.
6. The published artifactId shall be the existing top-level `name` and the published version shall be the existing top-level `version`.

### Requirement 3: 公開時の認証情報解決（環境変数経由）

**Objective:** CI で公開する利用者として、機密トークンを `kolt.toml` に書かず環境変数
から渡したい。そうすれば誤コミットを防ぎ CI で公開できる。

#### Acceptance Criteria

1. The kolt config parser shall accept HTTP Bearer auth declared as `token = { env = "VAR" }` and HTTP Basic auth declared as a non-secret literal `username` plus `password = { env = "VAR" }`, and shall require the secret (`token` or `password`) to be supplied only by an `{ env = "VAR" }` reference.
2. If `[publish]` sets `token` together with `username` or `password`, or sets `username` without `password` (or `password` without `username`), the kolt config parser shall reject the configuration naming the conflicting fields.
3. If `[publish].token` or `[publish].password` is declared as a literal value (not `{ env = "VAR" }`) in `kolt.toml` or `kolt.local.toml`, the kolt config parser shall reject the configuration with a message directing the user to use an environment-variable reference, and the message shall not echo the value.
4. If the referenced environment variable is unset, empty, or all Unicode whitespace at publish time, the kolt publish command shall fail before building or uploading, with a message naming the expected environment variable.
5. If a publish secret is configured and `[publish].repository` uses a non-HTTPS scheme to a non-loopback host, the kolt config parser shall reject the configuration, naming the credential-exposure risk.
6. While emitting any diagnostic, progress, or log output, the kolt publish command shall not reveal the secret value.
7. When Basic auth is configured, the kolt publish command shall send an `Authorization: Basic` header; when Bearer auth is configured, the kolt publish command shall send an `Authorization: Bearer` header.

### Requirement 4: POM 生成

**Objective:** 公開ライブラリの利用者として、推移的依存が正しく解決できる POM がほしい。
そうすれば実行時に `ClassNotFoundException` にならない。

#### Acceptance Criteria

1. The kolt publish command shall generate a POM containing `modelVersion` `4.0.0`, the configured groupId, the artifactId, the version, and `packaging` `jar`.
2. When the project declares regular dependencies, the kolt publish command shall emit each as a POM `<dependency>` with `compile` scope.
3. When the project declares test dependencies, the kolt publish command shall emit each as a POM `<dependency>` with `test` scope.
4. The kolt publish command shall not emit kolt-internal, non-Maven constructs (named classpath bundles, cinterop entries, runnable tool aliases) as POM dependencies.
5. Where optional metadata (`description` / `url` / `license` / `developers` / `scm`) is configured, the kolt publish command shall include the corresponding POM elements; where it is absent, the kolt publish command shall omit those elements and still produce a valid POM.

### Requirement 5: 公開成果物セットとチェックサム

**Objective:** 公開ライブラリの利用者として、成果物が Maven レイアウトに従い checksum
検証も通ってほしい。そうすればビルドツールが警告なく取得できる。

#### Acceptance Criteria

1. The kolt publish command shall upload the main JAR and the generated POM under the Maven default repository layout path derived from groupId, artifactId, and version, with filenames `<artifactId>-<version>.jar` and `<artifactId>-<version>.pom`.
2. For every uploaded file, the kolt publish command shall also upload an accompanying `.md5` checksum file and a `.sha1` checksum file whose contents are the lowercase hexadecimal digest of the uploaded file.
3. The kolt publish command shall not generate or upload a `maven-metadata.xml` file.

### Requirement 6: アップロードの振る舞いと結果通知

**Objective:** 公開する利用者として、公開の成否と部分失敗を正確に知りたい。そうすれば
壊れた version を放置せず、適切に再公開できる。

#### Acceptance Criteria

1. The kolt publish command shall upload each file via HTTP PUT to the target repository and shall treat a 2xx response as success for that file.
2. If the repository responds with 401, the kolt publish command shall fail with a message indicating the credentials were rejected and that the token or username should be checked.
3. If the repository responds with 403, the kolt publish command shall fail with a message indicating the credentials are valid but lack write permission or scope for the target.
4. If the repository responds with 409, the kolt publish command shall fail with a message stating that the version is already published and must be bumped, and shall not attempt to overwrite it.
5. If the repository responds with any non-2xx status other than 401, 403, or 409, the kolt publish command shall fail with a message including the HTTP status code and any server-provided response body, and shall not report the publish as successful.
6. If an upload fails partway through the file set, the kolt publish command shall report which files were uploaded and which were not, state that the published version may be incomplete and unresolvable, and exit with a non-zero status.
7. If a network error occurs before or during upload (including connection refusal, DNS failure, timeout, or a mid-stream interruption), the kolt publish command shall fail with a message naming the target and the file that failed, and shall not report the publish as successful.
