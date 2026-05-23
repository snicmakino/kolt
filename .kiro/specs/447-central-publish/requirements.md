# Requirements Document

## Project Description (Input)

**Source**: issue #447 — Maven Central への publish を Sonatype Central Portal 経由で実現する。
Milestone v0.21.0。依存: #21（汎用 Maven publish: per-file HTTP PUT・純関数 POM 生成・
`kolt.infra` の md5/sha1 checksum util・`[publish]` schema、**完了済み**）/ #448（STORE-only
`ZipWriter` による sources jar、**完了済み**）。関連: #446（Dokka による実 javadoc、独立。
Central は stub javadoc で先行）。

**Problem owner**: kolt でビルドしたライブラリを **Maven Central** へ公開したい作者。#21 で
汎用 Maven リポジトリ（GitHub Packages / Nexus / GitLab）への publish はできるが、Maven
Central は PGP 署名・javadoc JAR・完全な POM・Sonatype Central Portal の bundle API 経由の
アップロードを要求するため、現状の汎用 PUT 経路では公開できない。

**Current situation**: `kolt publish` は jar + pom + （任意で）sources jar + checksum を Maven
レイアウトへ HTTP PUT する（#21/#448）。Publisher には #21 の design が per-file-PUT と
bundle-POST の upload strategy seam を明示的に残している。GPG 署名・bundle zip 組み立て・
Central Portal API・deployment status poll・full-POM enforcement・stub javadoc JAR は未実装。

**What should change**: namespace 登録・GPG 鍵・Portal token を整えた利用者が `kolt publish`
を実行すると、全成果物（jar / pom / sources jar / stub javadoc jar）を `gpg` で署名し、署名・
checksum を含む Maven レイアウトの bundle zip を組み立て、Sonatype Central Portal へアップロード
し、deployment status を終端まで監視して結果を報告する。POM 完全性はこの経路で事前に enforce
する。汎用 PUT 経路（#21）は書き換えず、bundle-POST 分岐を seam に追加する。

**Scope decisions taken at requirements time**（壁打ち 2026-05-21 + Central Portal API 公式
ドキュメント照合）:
- **Central 経路は明示的 opt-in**。`[publish]` の設定で選択し、URL から自動判定しない
  （誤公開防止・レビュー可能・testable）。Central を選ばない限り generic PUT 経路（#21）が
  既定で、その振る舞いは一切変えない。
- **公開モードの既定は USER_MANAGED**（アップロード → 検証通過 → `VALIDATED` で停止、利用者が
  Portal で手動公開）。AUTOMATIC（検証通過後そのまま Central へ自動公開）は利用者が明示的に
  opt-in する。安全側を既定にし、Maven Central 初公開での事故を防ぐ。
- **GPG 署名は外部ツール委譲（gpg 任せ）**。kolt は `gpg --detach-sign --armor` を呼ぶだけで
  パスフレーズを保持しない。鍵選択・パスフレーズ供給は gpg-agent / 環境に委ねる。任意で署名
  鍵 key-id を `[publish]` に書ければ `--local-user` で渡す。CI 非対話署名の「迷い・不便」は
  kolt がパスフレーズを肩代わりするのではなく、**preflight チェック・明快な失敗メッセージ・
  CI レシピのドキュメント**で消す。
- **deployment status は終端状態まで poll する**。FAILED は検証エラーの中身を見せて非ゼロ終了。
  進捗表示は「固まった」と誤解されない設計とし、中断しても困らない情報（deployment id）を
  先に出す。
- **stub javadoc JAR** は中身が空。実 javadoc（Dokka）は #446。Central は javadoc JAR を必須と
  するため、Central 経路では sources jar・stub javadoc jar を `[publish] sources` フラグに
  関係なく常に同梱する。

## Introduction

本機能は `kolt publish` に **Maven Central**（Sonatype Central Portal 経由）への公開経路を追加
する。利用者は事前に Portal で namespace を認証し、GPG 鍵ペアを作って公開鍵をキーサーバに登録
し、Portal token を発行しておく（一度きりの手動準備）。`kolt publish` は release プロファイルで
ビルドした成果物（jar / pom / sources jar / stub javadoc jar）を `gpg` で署名し、署名・checksum
を含む Maven レイアウトの bundle zip を組み立て、Central Portal の bundle API へアップロードし、
deployment status を終端まで監視して結果を報告する。POM の Central 必須項目は手元で事前検証する。
本機能は #21 の汎用 PUT 経路を書き換えず、Publisher に残された bundle-POST seam を埋める追加実装
である。native PGP・Dokka 実 javadoc（#446）・汎用 repo の PUT 経路（#21）は対象外。

## Boundary Context

- **In scope**: Central 経路の明示的 opt-in と選択; 全成果物（jar / pom / sources jar / stub
  javadoc jar）の組成; 各成果物の `gpg --detach-sign --armor` による `.asc` 署名と
  `.md5` / `.sha1` checksum; Maven レイアウトの bundle zip 組み立て; Sonatype Central Portal
  の bundle API への認証付きアップロード（Portal token）; deployment status の終端までの poll と
  進捗表示; POM 完全性（Central 必須項目）の事前 enforcement; gpg 不在・署名鍵不在の preflight
  チェック; 署名失敗・認証失敗・アップロード失敗・検証失敗（FAILED）の利用者向け診断と終了コード;
  一度きりの手動準備（namespace 登録 / GPG 公開鍵のキーサーバ登録 / Portal token 生成 / CI 署名
  レシピ）のドキュメント。
- **Out of scope**:
  - **native PGP 実装**。署名は常に外部 `gpg` への shell-out（kolt の external-tool モデル）。
  - **Dokka による実 javadoc 生成（#446）**。本 spec は中身が空の stub javadoc JAR を出す。
  - **汎用 repo の PUT 経路（#21）の振る舞い変更**。本 spec は bundle-POST 分岐の追加のみ。
  - **GPG 鍵の生成・キーサーバ登録の自動化**。利用者の一度きりの手動準備（ドキュメント化のみ）。
  - **namespace 登録・Portal token 発行の自動化**。利用者の手動準備（ドキュメント化のみ）。
  - **公開済みバージョンの取り下げ（drop）/ 再公開 / 上書き**。kolt は新規 deployment を投入し、
    結果を報告するのみ。
  - **AUTOMATIC 公開後の Maven Central 全文検索反映の確認**。kolt は Portal の deployment status
    終端までを監視し、Central インデックス伝播は追わない。
- **Adjacent expectations**:
  - 外部 `gpg`（OpenPGP 実装）が PATH 上にあり、署名可能な秘密鍵が利用可能であることを前提と
    する。鍵の生成・パスフレーズ供給（対話 pinentry / gpg-agent / CI の loopback・preset）は
    利用者と gpg の責務であり、kolt はパスフレーズを保持・注入しない。
  - 利用者は事前に Portal で namespace を認証済みで、公開鍵をキーサーバに登録済みで、有効な
    Portal token を持つことを前提とする。これらが未了の場合の最終的な検証失敗は Central 側で
    起こり、kolt は FAILED ステータスとその理由を報告する。
  - Central 経路の認証情報モデルは #21 の env 参照シークレットモデルを再利用する（機密値は
    `{ env = "VAR" }` 経由のみ）。Portal token は username/password ペアであり、Basic 風の
    `username` + `password = { env = "VAR" }` 形で宣言する。
  - POM メタデータスキーマは #21 が Central 必須項目の全集合を受理できるよう既に拡張済みである。
    本機能はその**完全性の enforcement**（Central 経路で必須項目を要求する）を担う。スキーマ
    自体の追加は行わない。

## Requirements

### Requirement 1: Central 公開経路の選択と起動

**Objective:** Maven Central へ公開したい作者として、`kolt publish` 一発でビルドから Central
アップロードまでを完結したい。そうすれば Maven/Gradle 以外のツールチェーンに頼らず公開できる。

#### Acceptance Criteria

1. When the user runs `kolt publish` while the publish configuration selects the Central path, the kolt publish command shall build the project artifact in the release profile and shall publish the release-profile JAR via the Sonatype Central Portal bundle path.
2. While the publish configuration does not select the Central path, the kolt publish command shall use the generic Maven repository PUT path and shall not change its existing behavior.
3. If the project build fails, the kolt publish command shall abort before signing or uploading anything and shall exit with a non-zero status.
4. The kolt publish command shall be invocable independently of whether a prior `kolt build` was run in the working tree.
5. When the publish completes successfully, the kolt publish command shall exit with status 0 and report the published coordinates (groupId:artifactId:version) and the deployment status on stdout.
6. If any failure occurs during the Central publish, the kolt publish command shall exit with a non-zero status and emit a human-readable diagnostic on stderr.

### Requirement 2: Central 公開の設定スキーマと検証

**Objective:** kolt 利用者として、Central 公開先と公開モードを `kolt.toml` で宣言的に指定したい。
そうすれば公開設定をレビュー/diff でき、誤公開を防げる。

#### Acceptance Criteria

1. The kolt config parser shall accept an explicit opt-in indicator in the `[publish]` configuration that selects the Central Portal path, and the absence of that indicator shall leave the generic repository PUT path selected.
2. The kolt config parser shall accept an optional publishing-mode field selecting either user-managed or automatic publishing, and shall default to user-managed when the field is absent.
3. The kolt config parser shall accept an optional GPG signing key identifier field; when present the kolt publish command shall pass it to `gpg` as the signing key selector, and when absent the kolt publish command shall let `gpg` choose its default signing key.
4. The kolt config parser shall accept the Portal token as a non-secret literal `username` plus `password = { env = "VAR" }`, and shall require the secret (`password`) to be supplied only by an `{ env = "VAR" }` reference.
5. If the Portal token secret is declared as a literal value (not `{ env = "VAR" }`) in `kolt.toml` or `kolt.local.toml`, the kolt config parser shall reject the configuration with a message directing the user to use an environment-variable reference, and the message shall not echo the value.
6. If the referenced environment variable is unset, empty, or all Unicode whitespace at publish time, the kolt publish command shall fail before building, signing, or uploading, with a message naming the expected environment variable.
7. While emitting any diagnostic, progress, or log output, the kolt publish command shall not reveal the Portal token secret value.
8. If the Central path is selected together with a generic `repository` value, the kolt config parser shall reject the configuration naming the conflict, because the Central upload target is fixed and is not a user-chosen repository URL.

### Requirement 3: POM 完全性の事前 enforcement

**Objective:** Central へ公開する作者として、POM の必須項目漏れを Central に弾かれる前に手元で
知りたい。そうすれば検証失敗で往復する手間を省ける。

#### Acceptance Criteria

1. While the Central path is selected, the kolt publish command shall require the POM to contain a project name, a description, a project url, at least one license (name and url), at least one developer, and SCM information, in addition to the coordinates required by the generic path.
2. If any Central-required POM field is missing, empty, or all Unicode whitespace, the kolt publish command shall fail before signing or uploading, with a message naming every missing field and the source configuration.
3. While the generic repository PUT path is selected, the kolt publish command shall not enforce the Central-required POM completeness.

### Requirement 4: 公開成果物セット

**Objective:** Maven Central の利用者として、ライブラリが Central の必須成果物を全て備えていて
ほしい。そうすればビルドツールが警告なく取得でき、IDE がソースと javadoc を引ける。

#### Acceptance Criteria

1. While the Central path is selected, the kolt publish command shall include in the deployment the main JAR, the generated POM, a sources JAR, and a javadoc JAR, regardless of the `[publish] sources` flag value.
2. The kolt publish command shall produce the javadoc JAR as a valid but empty stub JAR.
3. The kolt publish command shall name the artifacts `<artifactId>-<version>.jar`, `<artifactId>-<version>.pom`, `<artifactId>-<version>-sources.jar`, and `<artifactId>-<version>-javadoc.jar`.
4. For every published artifact and the POM, the kolt publish command shall include a `.md5` and a `.sha1` checksum file whose contents are the lowercase hexadecimal digest of the corresponding file.

### Requirement 5: GPG 署名

**Objective:** Central へ公開する作者として、全成果物に PGP 署名を付けたい。そうすれば Central の
署名検証を通過でき、利用者が成果物の出所を検証できる。

#### Acceptance Criteria

1. Before building or assembling artifacts, the kolt publish command shall verify that `gpg` is available on PATH and that a secret signing key matching the configured key identifier (or a default secret key when none is configured) is present, and shall fail with an actionable message if either check fails; this preflight shall not verify the key passphrase.
2. When producing the deployment, the kolt publish command shall create a detached, ASCII-armored PGP signature (`.asc`) for the main JAR, the POM, the sources JAR, and the javadoc JAR by invoking `gpg --detach-sign --armor`.
3. Where a signing key identifier is configured, the kolt publish command shall pass it to `gpg` as the signing-key selector.
4. The kolt publish command shall not read, store, request, or inject the GPG passphrase; passphrase supply shall be left to `gpg` and its agent/environment.
5. If `gpg` exits non-zero while signing, the kolt publish command shall fail before uploading, surface the `gpg` error output, and emit a hint pointing to interactive (e.g. `GPG_TTY`) and non-interactive/CI (e.g. loopback or preset passphrase) setup and to the prerequisites documentation.

### Requirement 6: bundle 組み立てと Portal アップロード

**Objective:** Central へ公開する作者として、成果物・署名・checksum が Central の要求する形で
まとめてアップロードされてほしい。そうすれば公開が受理される。

#### Acceptance Criteria

1. The kolt publish command shall assemble a single bundle archive containing the artifacts, their `.asc` signatures, and their `.md5`/`.sha1` checksum files laid out under the Maven default repository layout path derived from groupId, artifactId, and version.
2. The kolt publish command shall upload the bundle to the Sonatype Central Portal upload endpoint and shall include the configured publishing mode (user-managed or automatic) in the request.
3. The kolt publish command shall authenticate the upload by sending an `Authorization: Bearer` header whose value is the base64 encoding of `username:secret` (the Portal token is a username/password pair; this is distinct from the generic path's `Authorization: Basic`).
4. If the Central path is selected and the upload endpoint is reached over a non-HTTPS scheme to a non-loopback host, the kolt publish command shall refuse to send the credential, naming the credential-exposure risk.
5. If the upload is rejected with an authentication or authorization failure, the kolt publish command shall fail with a message indicating the credentials were rejected and that the Portal token should be checked.
6. If the upload fails with any other non-success HTTP status, the kolt publish command shall fail with a message including the HTTP status code and any server-provided response body, and shall not report the publish as successful.
7. If a network error occurs before or during the upload (connection refusal, DNS failure, timeout, or mid-stream interruption), the kolt publish command shall fail with a message naming the target, and shall not report the publish as successful.

### Requirement 7: deployment status の監視と進捗表示

**Objective:** Central へ公開する作者として、アップロード後に検証・公開が成功したか失敗したかを
一回の実行で知りたい。そうすれば壊れた deployment を放置せず、失敗理由を即座に直せる。

#### Acceptance Criteria

1. When the upload succeeds, the kolt publish command shall obtain the deployment identifier and shall print it before starting to poll, together with a notice that validation/publishing may take time and that interrupting the command does not undo the deployment (which can be checked or published later by that identifier).
2. While polling the deployment status, the kolt publish command shall periodically display the current deployment state and elapsed time so that the wait is distinguishable from a hang.
3. The kolt publish command shall poll the deployment status until it reaches a terminal state or a bounded default timeout elapses.
4. While the publishing mode is user-managed, when the deployment reaches the validated state (or the published state, if it was released in the meantime), the kolt publish command shall report success, state that the deployment is validated and awaiting manual release in the Central Portal (or already published), and exit with status 0.
5. While the publishing mode is automatic, when the deployment reaches the published state, the kolt publish command shall report that the version was published to Maven Central and exit with status 0.
6. If the deployment reaches the failed state, the kolt publish command shall surface the validation errors reported by the Portal and exit with a non-zero status.
7. If the timeout elapses before a terminal state is reached, the kolt publish command shall report the last observed state and the deployment identifier for later checking, and shall exit with a non-zero status without claiming success.

### Requirement 8: 一度きりの手動準備のドキュメント

**Objective:** Maven Central 公開が初めての利用者として、公開前の準備手順を一通り知りたい。
そうすれば最初の公開でつまずかない。

#### Acceptance Criteria

1. The kolt documentation shall describe how to register and verify a namespace in the Sonatype Central Portal.
2. The kolt documentation shall describe how to generate a GPG key pair and publish the public key to an accepted keyserver.
3. The kolt documentation shall describe how to generate a Portal token and supply its secret to kolt via an environment variable.
4. The kolt documentation shall provide a copy-pasteable recipe for non-interactive GPG signing in CI.
5. The kolt documentation shall show the `[publish]` configuration required to select the Central path, including the publishing-mode and optional signing-key settings.
