# Implementation Plan

## 1. Foundation: 設定スキーマと共有型

- [x] 1.1 `[publish.central]` の設定スキーマと検証を追加する
  - `RawCentralSection`（`publishing` / `signing_key`）を `[publish]` の decode に配線し、公開モデル
    `CentralPublishSpec` と `PublishingMode`（既定 UserManaged）、`PublishSection.central` を追加する
  - `liftPublishSection` に Central 分岐を足す: ユーザー指定 `repository` との相互排他を reject、Central
    選択時は `repository` を `CENTRAL_PORTAL_BASE` で内部充填して非null不変条件を保つ、auth は Basic 形
    必須で Bearer 単独を reject、`publishing` は `user_managed`/`automatic` のみ受理、不正値を reject
  - 全 Central 検証失敗が `Err(ConfigError.ParseFailed)`（field + source file 明示、値非 echo）を返し、
    `error()`/throw を新設しないことを確認する
  - 観測可能な完了条件: `[publish.central]` の opt-in・repository 相互排他・Bearer 拒否・公開モード
    parse の各ケースを検証するユニットテストが green
  - _Requirements: 2.1, 2.2, 2.3, 2.4, 2.5, 2.8_

- [x] 1.2 Central 公開の共有型（エラー ADT・レポート・状態列挙）を追加する
  - `DeploymentState`（Pending/Validating/Validated/Publishing/Published/Failed/Unknown）、
    `CentralPublishReport`(coordinates/deploymentId/state/mode) を追加する
  - `PublishError` に Central 変種（`IncompletePom`/`GpgUnavailable`/`SigningKeyMissing`/`SigningFailed`/
    `BundleAssemblyFailed`/`CentralUploadRejected`/`CentralValidationFailed`/`CentralPollTimeout`）を追加し、
    既存 #21 変種は不変に保つ
  - 観測可能な完了条件: 追加した型がコンパイルでき、既存の publish ユニットテストが引き続き green
  - _Requirements: 1.6, 3.2, 5.5, 6.6, 7.6, 7.7_

## 2. Core: 独立コンポーネント

- [x] 2.1 (P) POM に `<name>` を出力し、Central 必須項目の完全性検証を実装する
  - `generatePom` に `<name>`（= `config.name`、非空保証）を additive に出力する
  - `enforceCentralPom` を純関数で実装: description / url / licenses(各 name+url) / developers(各 name) /
    scm(url+connection) の欠落を空白込みで判定し、欠落フィールド名を列挙して `IncompletePom`、全充足で `Ok`
  - `<name>` 追加に伴い #21 の POM スナップショット（`PomTest`）と publish wire 統合（`PublishWireIT`、
    POM バイト列 assert）を更新する
  - 観測可能な完了条件: 各必須項目を1つずつ欠いたケースで正しい欠落名が返り、全充足で `Ok` になる
    ユニットテストが green、更新後の `PomTest`/`PublishWireIT` も green
  - _Requirements: 3.1, 3.2_
  - _Boundary: Pom, PomCompleteness_
  - _Depends: 1.2_

- [x] 2.2 (P) stub javadoc JAR の生成を実装する
  - 既存 STORED ZIP writer を使い、placeholder entry を1つ持つ valid な空 stub javadoc jar を出力する
  - 観測可能な完了条件: 実 `extractArchive` round-trip で valid jar として読めることを確認するユニット
    テストが green
  - _Requirements: 4.2_
  - _Boundary: JavadocJar_

- [x] 2.3 (P) GPG detached 署名と preflight を実装する
  - 注入可能な runner 越しに `gpg` を呼ぶ `Signer` を実装: `preflight` で gpg 存在（`gpg --version`）と
    署名鍵存在（`gpg --list-secret-keys [keyId]`、passphrase 非検証）を確認、`signDetached` で
    `gpg --detach-sign --armor [--local-user keyId] --output <f>.asc <f>` を実行し `.asc` パスを返す
  - 失敗を `SignError`（GpgUnavailable / SigningKeyMissing / SigningFailed）へマップし、kolt は
    passphrase を読まない・渡さない・要求しない。gpg の stderr は親へ継承する（捕捉しない）
  - 観測可能な完了条件: 注入 runner で gpg 不在→`GpgUnavailable`、鍵不在→`SigningKeyMissing`、成功→`.asc`
    パス、非ゼロ→`SigningFailed`、`signing-key` 指定で `--local-user` が args に乗ることを検証する
    ユニットテストが green
  - _Requirements: 5.1, 5.2, 5.3, 5.4_
  - _Boundary: Signer_

- [x] 2.4 (P) Maven レイアウトの bundle zip 組成を実装する
  - 各成果物（jar/pom/sources/javadoc）について本体・md5・sha1・asc を Maven レイアウトの entry 名で
    `ZipEntry` 化し、単一 STORED zip に書く。md5/sha1 は既存 checksum util、entry 順は決定的
  - 観測可能な完了条件: 生成 zip を実 `extractArchive` で展開し、全成果物の本体/md5/sha1/asc が正しい
    Maven パスに揃い決定的順序になることを検証するユニットテストが green
  - _Requirements: 4.3, 4.4, 6.1_
  - _Boundary: BundleAssembler_

- [x] 2.5 (P) multipart / bodyless POST の HTTP プリミティブを infra に追加する
  - libcurl で `postMultipartFile`（`curl_mime_*` + `CURLOPT_MIMEPOST`、単一ファイル part）と
    `postForBody`（`CURLOPT_POST` + サイズ0）を実装し、いずれも `HttpResponse(status, body)` を返す。
    response 捕捉パターンは `HttpPost` 内に**再実装**する（`Uploader.kt` は #21 の Out-of-Boundary なので
    private ヘルパの抽出・改変はしない＝汎用 PUT 経路を不変に保つ）
  - connect/DNS/timeout/中断を `HttpPostError.Network` に、URL 診断は `redactUrlUserinfo` を通す
  - 観測可能な完了条件: 閉じたポートへの POST が `Network` を返すユニットテストが green（実サーバ往復は
    タスク 5 の gated wire IT で確認）
  - _Requirements: 6.7_
  - _Boundary: HttpPost_

- [x] 2.6 (P) poll 進捗表示の sink を実装する
  - `PublishProgressSink`（interface + NoOp + stderr 実装）を追加: `onDeploymentSubmitted` で deployment
    id を先出しし「検証/公開に時間がかかる」「中断しても Portal 側で進行しこの id で後から確認・公開可」を
    案内、`onPollTick` で現在状態と経過時間を更新表示する
  - 観測可能な完了条件: stderr 実装が id 先出し + 中断安全案内 + 経過つき状態更新を出すことを検証する
    ユニットテストが green
  - _Requirements: 7.1, 7.2_
  - _Boundary: PublishProgressSink_
  - _Depends: 1.2_

- [x] 2.7 Central Portal クライアント（アップロード + status）を実装する
  - `PortalClient(auth: RepositoryAuth.Basic, transport, baseUrl)` を実装: `uploadBundle` が
    `bundle` part を `POST /api/v1/publisher/upload?publishingType=...` し deploymentId(UUID) を返す、
    `fetchStatus` が `POST /api/v1/publisher/status?id=...` の JSON を `DeploymentStatus` に decode する
  - 認証は `Authorization: Bearer base64(user:pass)` をリクエスト構築時にローカルで生成（フィールドに raw
    secret を持たない、診断・ログに出さない）。送信前に scheme+host を検査し、非https かつ非loopback なら
    credential を付けず失敗する。401/403→`AuthRejected`、他 non-2xx→`CentralUploadRejected`、network→
    `NetworkFailure` にマップ
  - 観測可能な完了条件: 注入 transport で status JSON→各 `DeploymentState`(+Unknown)・errors 抽出、
    Bearer base64 ヘッダ生成、401/403/その他 non-2xx のエラーマップ、非https非loopback ガードを検証する
    ユニットテストが green
  - _Requirements: 2.7, 6.2, 6.3, 6.4, 6.5, 6.6, 6.7_
  - _Boundary: PortalClient_
  - _Depends: 1.2, 2.5_

## 3. Integration: Central 公開の集約と CLI 配線

- [x] 3.1 Central 成果物パイプライン（precheck → 署名 → bundle → upload）を実装する
  - `CentralPublisher`（config / publish / 非null `CentralPublishSpec` / `RepositoryAuth.Basic` / 注入
    signer・portal / poll 間隔・timeout 既定）の骨格と単一所有の `Signer`（precheck と実署名で同一）を作る
  - `precheck()`: `signer.preflight()` と `enforceCentralPom` を実行（build 前ゲート）
  - `publishCentral()` の前半: POM 生成（`<name>` 含む）→ sources jar → stub javadoc → 4 成果物+POM を
    署名 → bundle 組成 → `portal.uploadBundle` で deploymentId を取得。temp（各 jar/asc/md5/sha1/bundle）を
    単一リストで所有し finally で削除する
  - 観測可能な完了条件: 注入 signer/portal で正常系が deploymentId を返し、署名失敗→`SigningFailed`・
    bundle 失敗→`BundleAssemblyFailed`・upload 失敗→`AuthRejected`/`CentralUploadRejected`/`NetworkFailure`
    にマップされ、いずれの失敗でも temp が削除されることを検証するユニットテストが green
  - _Requirements: 1.5, 2.7, 3.2, 4.1, 5.1, 5.5, 6.1_
  - _Boundary: CentralPublisher_
  - _Depends: 2.1, 2.2, 2.3, 2.4, 2.7_

- [x] 3.2 deployment status の poll ループと終端判定・進捗を実装する
  - `publishCentral()` の後半: deploymentId を先出し（進捗 sink）→ CentralPublisher がループを所有して
    `pollIntervalSeconds` 間隔で `portal.fetchStatus` を呼びつつ tick を進捗表示 → terminal か
    `pollTimeoutSeconds` 経過まで継続
  - 終端判定: user_managed は Validated か Published で成功、automatic は Published で成功、Failed→
    `CentralValidationFailed`、timeout→`CentralPollTimeout`。成功時は `CentralPublishReport` を返す
  - 観測可能な完了条件: 注入 portal で user_managed×Validated / user_managed×Published / automatic×Published
    の成功、Failed→検証エラー、timeout→最終状態+id の各終端を検証するユニットテストが green
  - _Requirements: 7.1, 7.2, 7.3, 7.4, 7.5, 7.6, 7.7_
  - _Boundary: CentralPublisher_
  - _Depends: 2.6, 3.1_

- [x] 3.3 `kolt publish` の経路振り分けと診断・進捗を配線する
  - `doPublish` で `publish.central != null` のとき Central 経路へ: `resolvePublishAuth`→`RepositoryAuth.Basic`
    へ narrow（env 未設定は build 前失敗）、`CentralPublisher(... publish.central ...)` 構築→`precheck()`
    （gpg/POM ゲート、build 前失敗）→`doBuild(Release)`→`outputJarPath`→`publishCentral`（stderr 進捗 sink）。
    `publish.central == null` のときは既存 `publish()` 経路を不変で使う
  - `CentralPublishReport` を stdout（座標 + deploymentId + state + 手動公開要否）に、`PublishError`
    Central 変種を stderr 診断（`SigningFailed` は GPG_TTY/CI/docs ヒント併記）+ `EXIT_PUBLISH_ERROR` に
    マップする
  - 観測可能な完了条件: Central 選択時に env/gpg/POM 不備が build 前に失敗し非ゼロ、build 失敗で署名/upload
    せず非ゼロ、汎用経路が不変であることを検証するユニット/CLI テストが green
  - _Requirements: 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 2.6, 3.3_
  - _Boundary: PublishCommands_
  - _Depends: 1.1, 3.2_

## 4. Validation: wire 統合とドキュメント

- [x] 4.1 テスト用 LoopbackHttpServer を multipart upload + status POST に対応させる
  - `bundle` part を受信して deploymentId を返し、`?id=` に対し状態遷移列（VALIDATING→VALIDATED /
    →PUBLISHED / →FAILED）を返し、`Authorization` ヘッダをキャプチャできるようにする
  - 観測可能な完了条件: 拡張サーバ単体が multipart 受信と status 遷移応答を返すことをフィクスチャ
    レベルで確認できる
  - _Requirements: 6.2, 7.3_
  - _Boundary: LoopbackHttpServer (test fixture)_
  - _Depends: 3.2_

- [ ] 4.2 実 libcurl × Loopback で Central 経路の gated wire 統合テストを追加する
  - `KOLT_PUBLISH_WIRE_IT` gate（#21 と同運用、full suite の fork-hang 回避）で、実 libcurl による
    multipart upload（Bearer base64 ヘッダ検証）と status poll 遷移を通し、user_managed/automatic の成功と
    FAILED/network の失敗を CentralPublisher 経由で検証する
  - 観測可能な完了条件: gate 有効時に wire 統合テストが green、gate 無効時はスキップされ full suite が
    fork-hang しない
  - _Requirements: 6.2, 6.3, 7.4, 7.5, 7.6, 7.7_
  - _Boundary: PortalClient, CentralPublisher, LoopbackHttpServer (test fixture)_
  - _Depends: 4.1, 3.2_

- [ ] 4.3 Maven Central 公開の一度きりの手動準備ドキュメントを書く
  - 注: 本タスクは tasks-generation §8「code-only / docs 除外」を**意図的に上書き**する。R8(8.1–8.5) が
    検証可能な成果物を持つ契約要件であり、カバレッジ上タスク化が必須のため
  - namespace 登録・認証、GPG 鍵生成と公開鍵の keyserver 登録、Portal token 発行と env 経由の供給、
    CI 非対話 GPG 署名のコピペ可能なレシピ、`[publish.central]` 設定例（公開モード・任意署名鍵）を記載する
  - 観測可能な完了条件: `docs/maven-central.md` が上記5点を含み、設定例が 1.1 のスキーマと一致する
  - _Requirements: 8.1, 8.2, 8.3, 8.4, 8.5_
  - _Boundary: docs_
  - _Depends: 1.1_

## Implementation Notes

- 1.2: adding Central variants to the sealed `PublishError` forced a generic `else` branch in `cli/PublishCommands.kt:publishDiagnostic` to keep the exhaustive `when` compiling. Task 3.3 MUST remove that `else` and add explicit per-variant diagnostics (IncompletePom/GpgUnavailable/SigningKeyMissing/SigningFailed/BundleAssemblyFailed/CentralUploadRejected/CentralValidationFailed/CentralPollTimeout); the `else` currently masks missing-variant compiler warnings.
