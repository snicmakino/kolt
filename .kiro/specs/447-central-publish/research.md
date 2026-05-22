# Research & Design Decisions: 447-central-publish

## Summary
- **Feature**: `447-central-publish`
- **Discovery Scope**: Extension（既存 `kolt publish` / #21 に Central 経路を追加）
- **Key Findings**:
  - Sonatype Central Portal API は公式ドキュメントで確定（OSSRH 廃止 2025-06-30、Portal が現行）。
    upload は `POST /api/v1/publisher/upload`（multipart、part 名 `bundle`、query
    `publishingType`）、status は `POST /api/v1/publisher/status?id=<id>`、auth は
    `Authorization: Bearer base64(user:pass)`。
  - 必要な能力は #21/#448 でほぼ揃っている: ZIP writer（`ZipWriter`）、md5/sha1（`Checksums`）、
    POM 生成（`Pom`）、Maven レイアウト（`MavenLayout`）、sources jar（`SourcesJar`）、libcurl
    cinterop（full header 露出 → multipart/POST 利用可）。
  - **新規外部依存ゼロ**: status JSON は既存 `kotlinx-serialization-json 1.7.3`、Bearer 用 base64 は
    既存 `kotlin.io.encoding.Base64`（`RepositoryAuth.kt` で使用済み）で賄える。

## Research Log

### Sonatype Central Portal Publisher API（現行 2025–2026）
- **Context**: issue が「OSSRH/Nexus staging は 2025 年中頃に廃止、Portal API は新しいので design で
  公式ドキュメント照合」を要求。
- **Sources Consulted**:
  - https://central.sonatype.org/publish/publish-portal-api/
  - https://central.sonatype.org/publish/publish-portal-upload/
  - https://central.sonatype.org/publish/requirements/
  - https://central.sonatype.org/publish/requirements/gpg/
  - https://central.sonatype.org/publish/generate-portal-token/
  - https://central.sonatype.org/register/central-portal/ , .../register/namespace/
- **Findings**:
  - **Upload**: `POST https://central.sonatype.com/api/v1/publisher/upload`、`multipart/form-data`、
    単一 part 名 `bundle`（filename 付き、`application/octet-stream`）。query: `name`（任意、表示名）、
    `publishingType` ∈ {`AUTOMATIC`, `USER_MANAGED`}、**未指定の既定は `USER_MANAGED`**。アーカイブは
    zip または tar.gz、最大 1 GB。レスポンスは deployment ID の bare UUID 文字列。
  - **Auth**: `Authorization: Bearer <base64(tokenuser:tokenpass)>`。token は username/password ペア
    （単一不透明文字列ではない）。`UserToken:` ヘッダは deprecated。
  - **Bundle layout**: Maven デフォルトレイアウト `group/path/artifact/version/`。component ごとに
    main jar / pom / sources jar / javadoc jar が必須。**各ファイルに `.asc`・`.md5`・`.sha1` が必要**
    （bundle に同梱、サーバ生成ではない）。`.sha256`/`.sha512` は任意。
  - **Status**: `POST .../api/v1/publisher/status?id=<id>`。レスポンスに `deploymentState` ∈
    {`PENDING`, `VALIDATING`, `VALIDATED`, `PUBLISHING`, `PUBLISHED`, `FAILED`}。USER_MANAGED は
    `VALIDATED` で停止、AUTOMATIC は `PUBLISHING`→`PUBLISHED`。検証エラーは status レスポンスに載る。
  - **GPG**: 各ファイルに detached armored 署名（`.asc`）。`gpg -ab <file>` 相当。公開鍵を
    accepted keyserver（`keyserver.ubuntu.com` / `keys.openpgp.org` / `pgp.mit.edu`）へ送る。
    primary key で署名（subkey 不可）。鍵長の明示的下限はドキュメントに無い（例は RSA 3072）。
  - **POM 必須**: groupId/artifactId/version、`name`、`description`、`url`、`licenses`（name+url）、
    `developers`、`scm`（connection/url）。sources + javadoc jar も必須。
  - **一度きりの手動準備**: アカウント作成 → namespace 認証（DNS TXT / コードホスト repo、GitHub
    ログインは `io.github.<user>` 自動付与）→ Portal token 発行（`/usertoken`、一度しか表示されない）
    → 公開鍵を keyserver へ。
- **Implications**: kolt は Central 経路で固定 endpoint（`central.sonatype.com`）へ multipart POST し、
  Basic 風 auth（username + password env）を `Bearer base64(user:pass)` に組み立てる。bundle は
  Maven レイアウトの STORED zip。status は終端まで poll。

### 既存 kolt 資産の再利用可否
- **Context**: #21 design が「bundle-POST は #447 が seam に追加」と明記。能力ギャップを洗う。
- **Findings**:
  - `kolt.infra.ZipWriter.writeStoredZip(path, List<ZipEntry>)`: STORED zip、決定性（固定 DOS
    timestamp）、UTF-8 entry 名 flag。bundle 組み立てと stub javadoc jar に流用可。
  - `kolt.infra.Checksums.computeMd5/computeSha1`: lowercase hex sidecar。流用可。
  - `kolt.publish.Pom.generatePom`: 純関数。`<name>` 要素は未出力 → Central 用に追加が必要。
  - `kolt.publish.MavenLayout.repoFilePath`: bundle の entry 名（Maven レイアウトパス）に流用可。
  - `kolt.publish.SourcesJar.buildSourcesJar`: sources jar 生成。流用可。
  - `kolt.infra.Uploader`: response body をメモリ捕捉する libcurl 構成は multipart POST/status の
    雛形になる。ただし PUT 専用なので multipart POST は新規。
  - `src/nativeInterop/cinterop/libcurl.def` は `curl/curl.h` を丸ごと include → `curl_mime_*` /
    `CURLOPT_MIMEPOST` 等は **.def 変更なしで露出済み**。
  - `kolt.infra.Process.executeCommand`: fork+execvp、stderr は親へ継承。gpg 呼び出しに流用可
    （gpg の stderr は端末へ直接出る → 失敗時の「surface gpg output」を満たす）。

## Architecture Pattern Evaluation

| Option | Description | Strengths | Risks / Limitations | Notes |
|--------|-------------|-----------|---------------------|-------|
| 経路を `CentralPublisher` として分離、CLI が分岐 | 汎用 `publish()`（#21）と Central を別オーケストレータにし、`PublishCommands` が `publish.central` の有無で振り分け | #21 の PUT 経路を一切触らない（revalidation 最小）。Central 固有の段（署名・bundle・poll）を凝集 | オーケストレータ 2 本 | **採用**。#21 の seam 意図（additive）に合致 |
| 既存 `publish()` に bundle 分岐を内蔵 | `publish()` 内で if(central) 分岐 | 入口が 1 つ | PUT 経路に Central の関心が混入、#21 のテスト面が膨らむ | 却下 |
| Portal クライアントを infra に置く | Portal API 意味論を infra へ | — | infra が Central を知る（層侵食） | 却下。raw HTTP のみ infra、Portal 意味論は publish |

## Design Decisions

### Decision: Central 経路の opt-in は `[publish.central]` サブテーブル
- **Context**: Central は固定 endpoint で `repository`（汎用 base URL）を取らず、公開モード・署名鍵
  という Central 固有の knob を持つ。経路選択は明示的・レビュー可能・testable であること（要件 2.1）。
- **Alternatives Considered**:
  1. `central = true` フラット boolean — 最小だが公開モード/署名鍵が `[publish]` 直下に浮く
  2. `registry = "central"` 文字列 — 将来の registry 拡張に開くが今は Central のみ
  3. `[publish.central]` サブテーブル — その存在が opt-in、Central 固有 knob を凝集
- **Selected Approach**: `[publish.central]` の存在が Central 経路を選択。サブテーブルは
  `publishing`（`"user_managed"` 既定 / `"automatic"`）と任意の `signing-key`（GPG key id）を持つ。
- **Rationale**: Central 固有設定が一箇所にまとまり自己文書化。存在判定がそのまま経路選択。`[publish]`
  の共有フィールド（group / auth / POM メタデータ）は両経路で再利用。
- **Trade-offs**: ktoml の nested table を 1 つ増やすが、`RawRepository` と同じ素直な decode。
- **Follow-up**: `[publish.central]` と `repository` は相互排他（同時指定は reject）。

### Decision: Central auth は Basic 形（username + password={env}）を必須とし `Bearer base64(user:pass)` で送る
- **Context**: Portal token は username/password ペア。#21 の `PublishAuthSpec` は Bearer(token) と
  Basic(username, passwordEnv) を持つ。
- **Selected Approach**: Central 経路では Basic 形のみ許可（Bearer 単独は reject）。送信時に
  `Base64.encode("$user:$password")` を `Authorization: Bearer <...>` に組む。
- **Rationale**: Portal の auth は user:pass の base64。Basic スペックがちょうどそのデータを持つ。
  base64 化は既存 `kotlin.io.encoding.Base64`（`RepositoryAuth.Basic.toHeaders` で使用済み）を再利用。
- **Trade-offs**: ヘッダ prefix が Basic と違い `Bearer` なので、`RepositoryAuth.toHeaders()` は流用
  せず PortalClient 内で専用に組む（PUT 用 toHeaders を汚さない）。

### Decision: GPG 署名は外部 gpg 委譲、kolt はパスフレーズ非保持
- **Context**: 要件 5.4（パスフレーズ非保持）。kolt の external-tool モデル。
- **Selected Approach**: `gpg --detach-sign --armor [--local-user <keyid>] --output <tmp>.asc <file>`
  を `executeCommand` で実行。preflight で `gpg` 存在（`gpg --version`）と署名鍵存在
  （`gpg --list-secret-keys [keyid]`）を確認。gpg の stderr は親へ継承（失敗時に gpg 自身の理由が
  端末に出る）し、kolt は非ゼロ exit を検知して「対話=GPG_TTY / CI=loopback・preset、→docs」の
  ヒントを添える。署名処理は注入可能な runner 越しに呼び、unit test は実 gpg なしで成否を fake。
- **Rationale**: gpg-agent という標準機構があり、kolt が機密に触れない。テスト容易性は runner 注入で確保。
- **Trade-offs**: CI 非対話署名の準備は利用者責務 → docs の CI レシピで補う（要件 8.4）。

### Decision: status JSON は kotlinx-serialization-json、新規依存なし
- **Context**: status レスポンスから `deploymentState` と検証エラーを取り出す。
- **Selected Approach**: 既存 `kotlinx-serialization-json 1.7.3`（`@Serializable` data class で
  `deploymentState` 等を decode、`ignoreUnknownKeys = true`）。
- **Rationale**: 既にプロジェクトの直接依存。手書きパース不要。

### Decision: 実 libcurl/gpg を使う wire/署名テストは env gate、既定スイートは fake 注入
- **Context**: [[feedback_nativetest_libcurl_fork_hang]] — 実 libcurl + LoopbackHttpServer を full
  suite に入れると後続 fork test が deadlock。#21 は `KOLT_PUBLISH_WIRE_IT=1` で gate。
- **Selected Approach**: PortalClient は注入トランスポート（in-memory fake）で unit テスト。実
  libcurl multipart は拡張 `LoopbackHttpServer` に対し `KOLT_PUBLISH_WIRE_IT` gate で実行。Signer は
  注入 runner で unit テスト、実 gpg smoke は gate（任意）。
- **Rationale**: full-suite の fork-hang を回避しつつ wire 正しさを保証。

## Risks & Mitigations
- **実 Portal への誤公開**: 既定 USER_MANAGED で VALIDATED 停止 → 手動公開。AUTOMATIC は明示 opt-in。
- **poll 中断で「固まった」誤解**: deployment id を先出し + 経過時間付き状態更新 + 中断安全の案内（要件 7.1/7.2）。
- **POM 必須項目漏れで Central FAILED 往復**: 手元で完全性 enforce（要件 3）し署名前に停止。
- **fork-hang 回帰**: 実 libcurl/gpg テストを env gate（上記決定）。
- **stub javadoc を Central が拒否**: Central は javadoc jar の存在のみ要求。空に近い STORED jar で充足。
  実 javadoc は #446。

## References
- [Publish Portal API](https://central.sonatype.org/publish/publish-portal-api/)
- [Publishing By Uploading a Bundle](https://central.sonatype.org/publish/publish-portal-upload/)
- [Component Requirements](https://central.sonatype.org/publish/requirements/)
- [GPG Signing](https://central.sonatype.org/publish/requirements/gpg/)
- [Generating a Portal Token](https://central.sonatype.org/publish/generate-portal-token/)
- `.kiro/specs/21-kolt-publish/design.md` — 汎用 publish 経路（本 spec はこの seam に additive）
- ADR 0006（libcurl HTTP）、ADR 0001（例外禁止 / Result）、ADR 0031（ZIP read-only 据え置き）
