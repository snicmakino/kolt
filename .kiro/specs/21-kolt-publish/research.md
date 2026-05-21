# Gap Analysis: 21-kolt-publish

## 1. Current State 要約

kolt は cli → build → resolve / infra の片方向依存と、責務単位パッケージ分割を採る。エラーは `Result<V, E>`、sealed ADT のドメインエラー、CLI は `ExitCode` 列挙を `main` から返す。

publish が再利用できる既存資産:

- `RawCredentialField.Literal` / `Env` + `RepositoryAuth.Bearer` / `Basic` + `toHeaders()`（取得側スキーマ。`Authorization` ヘッダ生成は完全再利用可）
- `RawRepository` → `Repository` のバリデーション/de-sugar フロー（`Config.kt` 282–428）
- `kolt.infra.Sha256`（`sha256Hex` / `computeSha256`）
- `kolt.infra.Downloader.downloadFile`（libcurl easy-handle セットアップ、`curl_slist` ヘッダ、`CURLINFO_RESPONSE_CODE` 取得）
- `kolt.cli` のサブコマンド dispatch（`Main.kt` + `KNOWN_SUBCOMMANDS_SORTED`）と `doBuild()` → `BuildResult` + `outputJarPath(config, profile)`
- `kolt.infra.testfixture.LoopbackHttpServer`（PUT 受け取りに body キャプチャの拡張が要る）
- `platform.posix.getenv` ラッパ（`FileSystem.kt` `userHome`、`BuildCommands.kt` `parseLockTimeoutMs`）

## 2. Requirement-to-Asset Map

| Req | 必要な能力 | 既存資産 | 状態 |
|---|---|---|---|
| 1 サブコマンド + ビルド前提 | dispatch / ExitCode / `doBuild` 呼び出し | Main.kt / ExitCode.kt / Builder.kt / BuildCommands.kt | **Extend**（エントリ追加・`EXIT_PUBLISH_ERROR` 追加） |
| 2 `[publish]` スキーマ | TOML decode / バリデーション | `RawRepository` パターン / `rejectBaseCredentialFields` | **Extend**（`RawPublishSection` 追加） |
| 3 env 経由認証 | `RawCredentialField.Env` / `RepositoryAuth` / getenv | 完全に存在 | **Extend**（policy 反転: 取得側は Literal 必須・Env 拒否、publish 側は Env 必須・Literal 拒否） |
| 4 POM 生成 | XML 文字列生成（純関数） | **なし** | **Missing — New 必須**（kolt は XML ライブラリを持たない。POM は小さく静的なので手書き emit 可。エスケープ必須） |
| 5.1–5.2 jar + pom + md5/sha1 | md5 / sha1 ハッシュ | `kotlincrypto.hash:sha2-256` のみ | **Missing — 依存追加**（`org.kotlincrypto.hash:md` / `:sha1`、BOM 0.8.0 経由が安全） |
| 5.3 sources jar | ZIP ファイル書き出し | **なし**。`libarchive` cinterop は read-only（ADR 0031） | **Missing — Capability** |
| 5.4–5.5 metadata 不出力 | （生成しない方針） | — | **Constraint**（実装側は何もしない） |
| 6 HTTP PUT + エラー区別 + 部分失敗 | PUT 経路、401/403/409 区別、per-file 状態追跡 | libcurl cinterop は必要 symbol を全て露出（`CURLOPT_UPLOAD` / `READFUNCTION` / `READDATA` / `INFILESIZE_LARGE` / `CUSTOMREQUEST` / `HTTPHEADER`） | **Missing — New 関数**（`uploadFile`）+ **Extend** orchestrator |

## 3. Capability Gap の詳細

### G1. md5 / sha1 ハッシュ（Req 5.2）

`KotlinCrypto/hash` 0.8.0 は per-algorithm モジュール `:md`（MD5 含む）と `:sha1` を `linuxX64` を含む KMP target で提供。BOM 経由で既存 `sha2-256` と整列。Maven の `.md5` / `.sha1` sidecar は **lowercase hex のみ**（filename も改行も含まない、`md5sum` 形式ではない）。同ライブラリの 0.8.0 は kotlin-2.2.20 toolchain で build されているが、Kotlin の klib 前方互換性で kolt の 2.3.x コンパイラから読める。既存 `sha2-256` と同じリスクプロファイル。

### G2. HTTP PUT（Req 6.1）

libcurl の **`CURLOPT_UPLOAD=1` + `CURLOPT_READFUNCTION` + `CURLOPT_INFILESIZE_LARGE`** が canonical。`CUSTOMREQUEST="PUT"` + `POSTFIELDS` ルートは大バイナリで不可（payload 全体常駐、`x-www-form-urlencoded` セマンティクス）。`INFILESIZE_LARGE` が固定 `Content-Length` を作るため、Maven/Nexus が期待する non-chunked PUT になる。Kotlin/Native では read callback を `staticCFunction` で書き、cursor 構造体を `StableRef` 経由で `CURLOPT_READDATA` に渡す。`Expect: 100-continue` は `Expect:` 空 override で抑制可能（一部サーバが応答せず 1s 待ちが発生する事例あり）。Redirect 時は seek callback が要る場合があり、follow を有効にするなら `CURLOPT_SEEKFUNCTION` を供給するか follow を切る。

### G3. Sources JAR の zip 生成（Req 5.3）

最大の能力ギャップ。jar は STORE-only zip でも valid（Java は `JarInputStream` で STORE/DEFLATE 両対応、Maven は sources jar の圧縮を要求しない）。選択肢:

- **G3-a**: `libarchive` cinterop を `archive_write_*` まで拡張し `archive_write_set_format_zip` を使う。ADR 0031 が read-only に scope を絞っているため、拡張は ADR 更新を伴う。zlib が transitively link されていれば DEFLATE、なければ `zip:compression=store` で fallback。エントリ毎の `archive_entry_set_size` を正確に、pathname は forward slash で。
- **G3-b**: STORE-only の手書き ZIP writer（local file header + data + central directory + EOCD、CRC-32 per entry、すべて little-endian、~150 行）。kolt が新規依存を増やさない最小ルート。CRC と offset 簿記が落とし穴。
- **G3-c**: `jar` / `zip` への shell-out → kolt は JDK on PATH を前提にしない設計のため不採用。

### G4. 認証 placement policy の反転（Req 3）

取得側 #416 は **literal in kolt.local.toml、env 形式拒否**。publish 側は **env 必須、literal 拒否**。同じ `RawCredentialField` 型を使うが validation policy が逆向き。実装上は `liftPublishSection` で literal を拒否し、`{ env = "..." }` を受け入れる validator を書くだけだが、設計時に「同じ型・逆 policy」を ADR 0034 へ畳む必要がある（#447 にも引き継ぐ）。

### G5. LoopbackHttpServer の PUT 拡張

`LoopbackHttpServer` は GET 用に request body を捨てる（`readRequestHead` で headers までで止まる）。publish の integration test には `Content-Length` を読んで body を吸い、checksum 検証応答を返す拡張が要る。新 `Response.WithBody` variant + access log の body 露出。

### G6. publish の build トリガ

`doBuild()` は `Result<BuildResult, Int>` を返し再利用可能。jar path は `outputJarPath(config, profile)` で別途算出する分離設計のため、publish からは `doBuild` → `outputJarPath` の 2 ステップで取得できる。Build を embed する関数は無いが、現状の分離で十分。

## 4. Implementation Approach Options

### Option A — Pure-Extension（既存パッケージのみ拡張）

`PublishCommands.kt` 内に POM 生成・orchestration・checksum・zip 書き出しを内包し、`Downloader.kt` に `uploadFile` を足す。

- ✅ 新規ファイル最小
- ❌ `kolt.cli` の責務（thin parse/dispatch）を破る。orchestration は cli に置くべきでない
- ❌ `Downloader.kt` が download/upload 両方を抱えて命名と単一責任が崩れる
- ❌ zip writer の自然な置き場がなく `kolt.infra` を肥大化させる
- ❌ #447 が orchestration を追加する時、cli 層に手を入れることになる

### Option B — `kolt.publish` 新規パッケージ + infra 拡張（推奨）

```
kolt.publish/
  Publisher.kt       # orchestrator: build → POM → checksum → upload, partial-failure aggregation
  Pom.kt             # pure: KoltConfig + PublishSection → POM XML string
  MavenLayout.kt     # pure: group/artifact/version → repo path + filenames
  Checksums.kt       # md5Hex / sha1Hex / computeMd5 / computeSha1 ラッパ
  SourcesJar.kt      # zip writer（G3-a または G3-b）
  PublishError.kt    # sealed ADT: ConfigInvalid / EnvMissing / BuildFailed / AuthRejected / Forbidden / VersionExists / PartialUpload / NetworkError / ...
kolt.infra/
  Uploader.kt        # uploadFile()（Downloader.kt と並置、命名で責務分離）
kolt.config/
  Config.kt          # RawPublishSection / PublishSection / liftPublishSection 追加
kolt.cli/
  PublishCommands.kt # thin: arg parse → Publisher 呼び出し → ExitCode マップ
```

- ✅ structure.md の「責務単位分割」と cli → build → resolve/infra の片方向依存に整合
- ✅ #447 は `kolt.publish` 内で `Publisher` に bundle 経路と GPG step を追加するだけで、cli/config/infra を触らなくて済む（spec の adjacent expectation が満たせる）
- ✅ Pom / MavenLayout / Checksums / SourcesJar はすべて純関数（無 I/O）で単体テスト容易
- ❌ 新規ファイル 6 個前後、Option A より上流設計コストが上がる

### Option C — Hybrid（sources jar を follow-up に分離）

Option B の構造を採るが、Req 5.3（sources jar）を v0.21.0 から外して別 issue 化し、G3 のスコープを切る。

- ✅ G3 リスク回避、v0.21.0 を最小スコープで切れる
- ❌ 要件 5.3 を後退させる（既に user 承認済みのスコープを再オープンする）
- ❌ sources jar 無しの publish は IDE 統合が貧しくなり、library 公開の実用性が落ちる

## 5. Recommendation

**Option B**。kolt の package-by-responsibility 規約に整合し、#447 の additive 拡張が cli/infra/config に触らずに済む。`SourcesJar.kt` の zip 戦略（G3-a vs G3-b）は design フェーズで一本化する。

## 6. Effort & Risk

- **Effort: L（1–2 週間）** — 主要新規コンポーネント 4 件（POM emitter、checksum util 一般化、HTTP PUT + auth orchestration、sources jar zip writer）、Config 拡張、CLI wiring、PUT integration test 用の LoopbackHttpServer 拡張、self-host smoke 検証。
- **Risk: Medium** — libcurl PUT は API は固いが Kotlin/Native の `staticCFunction` + `StableRef` lifetime と redirect/seek 相互作用が要注意。zip writer は STORE-only なら低リスクだが libarchive 拡張を選ぶと ADR 0031 への更新が必要。kotlincrypto md/sha1 の klib forward-compat は既存 sha2-256 と同じ低リスク。auth policy 反転は両 path 双方の test が要る微細な seam。

## 7. Design フェーズへ持ち越す研究項目

1. **Sources jar zip 戦略**: G3-a（libarchive write API 拡張、ADR 0031 を update）と G3-b（手書き STORE-only writer、依存ゼロ）の選択。`-lz` リンク状況を確認し、DEFLATE / STORE の方針を決定。
2. **libcurl PUT read callback の lifetime**: `StableRef`-via-`CURLOPT_READDATA` パターン、`CURLOPT_SEEKFUNCTION` 供給の要否、`Expect: 100-continue` 抑制の既定（Maven repo 側挙動次第）。
3. **`[publish]` の repository フィールド形状**: (a) 独立 URL を `[publish].url` に直書き（取得側 `[repositories]` と完全分離）、(b) `[publish].repository = "name"` で既存 `[repositories.<name>]` を参照（DRY だが取得/公開の関心が混ざる）。要件は URL の存在しか規定していないため設計判断。issue 本文の original proposal は (a) 寄り。recommend (a)：取得/公開モデルの分離を清浄に保つ。
4. **Build profile**: `kolt publish` が debug/release のどちらをアップロードするか。JVM `--release` は ADR 0030 で no-op だが、disk partition は変わる。recommend release（意味論的に正しい、`build/release/` のみ参照）。
5. **ADR 配置**: publish-auth の policy 反転と publish wire（PUT、md5/sha1 sidecar、no maven-metadata）を ADR 0034 へ畳むか新規 ADR を切るか。recommend ADR 0034 を §publish で増補（CLAUDE.md「契約 delta は近接 ADR に畳む」に整合）。
6. **POM XML エスケープ**: description / license などのユーザ文字列が含む `<` `>` `&` `"` のエスケープ規約と、空メタデータの omit ルール（空要素を出力しない／空でも出力する）。

---

## 8. 要件確定時の解決（独立サブエージェントレビュー後、2026-05-21）

独立レビュー verdict = **GO WITH FIXES**。BLOCKER 2 + MAJOR 4 + 推奨を requirements.md に反映。研究項目のうち以下を要件レベルで確定し、design での再オープンを防ぐ:

- **研究項目 #3（repository フィールド形状）解決**: `[publish].repository`（リポジトリ base URL を直書き）に確定。`[repositories.<name>]` は参照しない。POM プロジェクトホームページは別キー `[publish].url`（任意メタデータ）。Req 2.1 / 2.4 / 2.5。
- **研究項目 #4（build profile）解決**: `kolt publish` は **release** をビルドし `build/release/<name>.jar` を公開。Req 1.1。
- **sources JAR を #448 へ分離**: G3 の zip-writer ギャップごと v0.21.0 の #21 から除外。本 spec は jar + pom + checksum のみ。研究項目 #1（zip 戦略）と #2 の seek/Expect は #448 / design で扱う（#21 の PUT は単一ファイル PUT のみ）。
- **auth キー形状確定**: Bearer = `token = { env = "VAR" }`、Basic = `username`（literal 非機密）+ `password = { env = "VAR" }`。機密は env 参照のみ、literal 拒否。mutex（token ⊻ user/pass）と pair 必須も Req 3.2 で施行。
- **secret × transport**: 機密設定時、非 loopback への非 HTTPS `repository` は parse 拒否（Req 3.5）。
- **version 衝突の testable 化**: 409 を version-already-published に分類（Req 6.4）、その他 non-2xx は status + server body を含めて surface（Req 6.5）。Nexus の 400 を一律 conflict 扱いする推測分類は採らない。
- **残る研究項目**: #2（libcurl PUT read callback の `StableRef`/seek/Expect、ただし単一ファイル PUT に限定）、#5（ADR 0034 増補。設計開始前に landed #416 の取得側フィールド形状と ADR 0034 doc の追随を確認）、#6（POM XML エスケープ・空メタデータ omit）。

---

## 9. Design synthesis（design.md 起草前、2026-05-21）

- **Generalization**: 公開 auth は既存 `RepositoryAuth`（Bearer/Basic）+ `toHeaders()` の特殊例。専用 auth 型を作らず、parse 時は秘密値を持たない `PublishAuthSpec`（env 変数名のみ）に留め、runtime で `RepositoryAuth` へ解決して再利用。upload は単一ファイル PUT に限定し、bundle-POST は #447 が `Publisher` に足す seam として残す（インターフェースのみ将来拡張可、実装は最小）。
- **Build vs Adopt**: HTTP PUT = libcurl adopt（ADR 0006、`downloadFile` の easy-handle 構成を踏襲した `uploadFile`）。md5/sha1 = `org.kotlincrypto.hash` adopt。**Maven Central 確認済（2026-05-21, validate-design）**: `md5:0.2.7` と `sha1:0.2.7` が存在し、既存 `sha2-256:0.2.7` の sibling として linuxX64 klib 同梱。bump 不要・手書き fallback 不要。注意: 0.5+ で `md5`→`md` / `sha2-256`→`sha2` に改名（md5 は 0.5.6 が最終）。版を上げる時は coordinate も変える。POM = build（kolt に XML ライブラリ無し、小さく静的なので純関数で文字列 emit + エスケープ）。
- **Simplification**: bundle 抽象・zip writer（#448）・maven-metadata・専用 PublishAuth 型を作らない。`Publisher` は build を呼ばず（`doBuild` は cli 在住のため upward 依存回避）、build 済み JAR パスを入力に取る。pure 部（`Pom`/`MavenLayout`/`Checksums`）と I/O（`Uploader`）と orchestration（`Publisher`）を分離し並行実装可能にする。
- **依存方向**: `config → infra/build → publish → cli`。`kolt.publish` は `kolt.cli` を import しない。
