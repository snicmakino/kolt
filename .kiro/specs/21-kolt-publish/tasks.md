# Implementation Plan

- [ ] 1. Foundation: 依存とテスト基盤
- [x] 1.1 MD5 / SHA-1 ハッシュ依存の追加
  - `org.kotlincrypto.hash:md5` と `:sha1` を既存 `sha2-256` と同一版 (0.2.7) で追加する
  - 追加後に build / test が両 artifact を linuxX64 で解決し、classpath に乗ることを確認する
  - _Requirements: 5.2_
  - _Boundary: build config (kolt.toml)_

- [x] 1.2 (P) ループバック HTTP テストサーバの PUT 対応
  - PUT リクエストの受信、Content-Length に基づく body 読み取り・保持、`Authorization` ヘッダの捕捉を追加する
  - パス別に応答ステータス (200 / 401 / 403 / 409 / 500) を設定できるようにする
  - フィクスチャ単体テストで PUT body とヘッダが記録され、設定したステータスが返ることを確認する
  - _Requirements: 6.1_
  - _Boundary: LoopbackHttpServer (testfixture)_

- [ ] 2. Core: publish の構成要素
- [x] 2.1 (P) publish 設定スキーマと検証
  - `[publish]` を group / repository (base URL) / auth (必須) / 任意 POM メタデータとして受理する型と検証を追加する
  - group 空欠如、repository 空欠如・非絶対 http(s)、auth 不在、token と user/password の相互排他および対整合、機密の literal 指定、機密設定時の非HTTPS非loopback を、フィールドと source file を名指しして拒否する（値は出力しない）
  - 機密はモデルに値を持たず env 変数名のみを保持する
  - 単体テストで上記の受理・拒否と、artifactId=name / version=version の対応を確認する
  - _Requirements: 2.1, 2.3, 2.4, 2.5, 2.6, 3.1, 3.2, 3.3, 3.5_
  - _Boundary: Config_

- [x] 2.2 (P) プロジェクトメタデータからの POM 生成
  - modelVersion 4.0.0 / groupId / artifactId / version / packaging jar を含む最小 POM を純関数で生成する
  - 通常依存を compile、テスト依存を test scope の依存要素として展開し、内部構造 (classpath bundle / cinterop / tool) は出さない
  - 任意メタデータ (description / url / license / developers / scm) は存在時のみ要素化し、特殊文字を XML エスケープする
  - 単体テストで座標・scope マッピング・内部構造除外・メタデータの emit/omit・エスケープを確認する
  - _Requirements: 4.1, 4.2, 4.3, 4.4, 4.5, 2.6_
  - _Boundary: Pom_

- [x] 2.3 (P) Maven レイアウトパス計算
  - group のドットをスラッシュへ変換し、artifact / version / ファイル名から既定レイアウトの配置パスを組み立てる純関数を追加する
  - jar / pom のファイル名 (`<artifact>-<version>.jar` / `.pom`) を導出する
  - 単体テストで group 変換とファイル名・パス構成を確認する
  - _Requirements: 5.1_
  - _Boundary: MavenLayout_

- [x] 2.4 (P) MD5 / SHA-1 チェックサム計算
  - ファイルおよびバイト列から MD5 と SHA-1 の小文字 hex (32 / 40 桁、ファイル名や空白を含まない) を算出する関数を追加する
  - 既知ベクタの単体テストで hex 出力を確認する
  - _Depends: 1.1_
  - _Requirements: 5.2_
  - _Boundary: Checksums_

- [x] 2.5 (P) 認証付き単一ファイル HTTP PUT
  - 任意ヘッダ付きで単一ファイルを HTTP PUT し、2xx を成功、非 2xx を status と response body 付きで、接続拒否・DNS・タイムアウト・中断をネットワーク失敗として返す関数を追加する
  - 固定 Content-Length 送信と Expect:100-continue 抑制を行う
  - 拡張フィクスチャに対する統合テストで、2xx 成功・非 2xx の status/body 取得・閉じたポートでのネットワーク失敗・`Authorization` ヘッダ送出を確認する
  - _Depends: 1.2_
  - _Requirements: 6.1, 6.5, 6.7_
  - _Boundary: Uploader_

- [x] 2.6 publish オーケストレーションと結果分類
  - env 変数から認証情報を解決し、未設定・空・空白は env 変数名を名指しして失敗する
  - ビルド済み JAR・生成 POM・各チェックサムを jar→pom の順 (POM を最後) にアップロードし、`maven-metadata.xml` は生成・送信しない
  - アップロード結果を 401→認証拒否 / 403→権限不足 / 409→バージョン衝突 (上書きせず、前回部分公開なら残骸の可能性をヒント) / その他 non-2xx→status+body / ネットワーク失敗 に分類し、成功済みファイル列を載せて部分公開を報告する
  - スタブ uploader を使う単体テストで、認証解決・各結果分類・部分公開の成功列・機密の非漏洩を確認する
  - _Depends: 2.1, 2.2, 2.3, 2.4, 2.5_
  - _Requirements: 3.4, 3.6, 5.1, 5.2, 5.3, 6.2, 6.3, 6.4, 6.5, 6.6, 6.7_
  - _Boundary: Publisher, PublishError_

- [ ] 3. Integration: コマンド配線
- [ ] 3.1 publish サブコマンド配線と終了コード対応
  - `publish` をサブコマンド一覧と dispatch に追加し、`EXIT_PUBLISH_ERROR` を導入する
  - 設定解析 → `[publish]` 不在なら失敗 → env 認証解決 (ビルド前) → release ビルド → 公開、の順で実行し、事前 build の有無に依存しない
  - 成功時は座標と公開先を stdout に出して終了 0、失敗時は stderr に人間可読の診断を出して非ゼロ、ビルド失敗時はアップロードせずビルドの終了コードを返す
  - _Depends: 2.6_
  - _Requirements: 1.1, 1.2, 1.3, 1.4, 1.5, 2.2, 3.4, 3.7_
  - _Boundary: PublishCommands, Main, ExitCode_

- [ ] 4. Validation: 公開フロー統合テスト
- [ ] 4.1 エンドツーエンド公開統合テスト
  - 拡張フィクスチャに対し、正常系で jar+pom+md5+sha1 が順序通り PUT され、座標報告と終了 0、scheme に応じた `Authorization` ヘッダ、`maven-metadata.xml` を送らないことを確認する
  - 401 / 403 / 409 / 500 応答で各診断、pom 段階での失敗で成功/失敗ファイルと部分公開警告・非ゼロ、閉じたポートでネットワーク失敗を確認する
  - ビルド失敗でアップロードせず非ゼロ、env 未設定でビルド前に失敗、事前 build 無しでも実行可、出力に機密が現れないことを確認する
  - _Depends: 3.1_
  - _Requirements: 1.2, 1.3, 1.5, 3.4, 3.6, 3.7, 5.1, 5.2, 5.3, 6.1, 6.2, 6.3, 6.4, 6.5, 6.6, 6.7_
  - _Boundary: PublishCommands, LoopbackHttpServer_

## Implementation Notes

- 実 libcurl + `LoopbackHttpServer`（pthread worker）を default `kolt test` に入れると状態が漏れて後続 fork test を deadlock させる（#444、~2h hang）。対策パターン: 該当テストを `*WireIT.kt` として env-gate（例 `KOLT_PUBLISH_WIRE_IT=1`、未設定時は skip）し、CI は `--ktest_filter` で単独プロセス実行。default suite には fork するテストとの同居を持ち込まない。参照: `src/nativeTest/kotlin/kolt/selfupdate/GithubReleasesClientWireIT.kt`。
  - 影響: task 2.5（Uploader 統合）と 4.1（E2E）の実 libcurl PUT × LoopbackHttpServer テストは gate/分離する。Publisher のロジック検証（2.6）は stub uploader で default suite に置く。
  - task 1.2 の fixture 自己テストは libcurl を使わず raw socket で PUT を投げて検証し、default suite に libcurl fork-hang を持ち込まない。
- 新 WireIT は default `kolt test` で skip されるため、CI で実行されるには既存 `GithubReleasesClientWireIT` と同様に env (`KOLT_PUBLISH_WIRE_IT=1`) + `--ktest_filter` 単独実行ステップへ登録が必要。対象: `UploaderWireIT`（2.5）と publish E2E WireIT（4.1）。最終 validation 前に `.github/workflows/` を grep して配線する（memory: subagent smoke は CI yaml の hardcoded path/順序を見落とす）。
