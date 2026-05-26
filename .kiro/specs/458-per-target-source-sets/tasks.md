# Implementation Plan

- [x] 1. Config: per-target `[build.targets.X] sources` の parse と検証
  - RED を先に書く: `[build] target` + 複数 `[build.targets.X] sources` の併存が parse できる、active target の table sources を取得できる、不正な target 名で `ParseFailed`、scalar 無しで tables だけは「[build] target is required」ハードエラー、tables 無しの既存 kolt.toml が無変更で parse される。
  - `BuildTargetEntry` の `unused` を `sources: List<String>` に置換。public 型 `BuildTargetConfig(sources)` を追加し `BuildSection.targets: Map<String, BuildTargetConfig>` で公開。
  - `resolveEffectiveTarget` を改訂: scalar=active 選択子（必須）、tables は additive・複数可、各 key を `VALID_TARGETS` で検証。旧 scalar-XOR-tables / >1-table 拒否 / 1-table→scalar de-sugar のテストを新規則へ置換（削除でなく）。例外は投げず `ConfigError.ParseFailed`。
  - 観測: 新 parse テスト群が緑、既存 ConfigTest が全緑、不正 target 名と scalar 無し tables が診断付きで失敗する。
  - _Requirements: 1.3, 6.1, 3.1_

- [x] 2. SourceSets: ターゲット別ソース選択の純粋関数
  - RED を先に書く: 分割ありで `effectiveSourceDirs == 共有 + active leaf`、非 active leaf を含まない、非分割で leaf 空かつ `isPlatformSplit == false`。
  - `commonSourceDirs` / `leafSourceDirs`（active target）/ `effectiveSourceDirs` / `isPlatformSplit` / `commonSourceArgs`（`-Xcommon-sources=...` 組み立て）を純粋関数として実装。IO・例外なし。
  - 観測: SourceSetsTest が分割/非分割の両ケースで緑。
  - _Requirements: 1.1, 1.2, 1.4, 3.1_
  - _Depends: 1_

- [x] 3. ビルドコマンドへの配線
- [x] 3.1 (P) native Stage 1 コマンドへ effective dirs と gated MP フラグ
  - RED を先に書く: 分割時 `nativeLibraryCommand` / `nativeTestLibraryCommand` の引数に `-Xmulti-platform`・`-Xcommon-sources=<共有 dir>`・active leaf dir が含まれ、非 active leaf を含まない。非分割時は現行と byte 同一。
  - Stage 1（klib）の free ソース引数を `effectiveSourceDirs`（test は `+ testSources`）に。link stage（`nativeLinkCommand` / `nativeTestLinkCommand`）は無変更（konanc 2.0+ は MP lib 直接生成不可）。
  - 観測: BuilderTest が分割/非分割それぞれの引数集合を assert。
  - _Requirements: 2.1, 3.2, 4.1_
  - _Boundary: Builder（native command 関数）_
  - _Depends: 2_
- [x] 3.2 (P) 全 newestMtime キャッシュ入力を effective dirs に統一
  - RED を先に書く: 非 active leaf の `.kt` 変更で再ビルドしない、共有/active leaf 変更で再ビルドする。synthetic epoch mtime を使う（WSL2 9p では plain touch がキャッシュ無効化に失敗するため）。
  - 4 箇所（JVM build / native build / JVM test / native test）の `newestMtime(config.build.sources)` を `newestMtime(effectiveSourceDirs(config))` に統一。`testSourcesNewestMtime` は per-target 非対象なので `config.build.testSources` ベースのまま。
  - 観測: build/test cache テストが split project で緑、実 build dir の mtime/diff で再ビルド有無を確認。
  - _Requirements: 5.1, 5.2_
  - _Boundary: BuildCommands（cache state 組み立て）_
  - _Depends: 2_
- [x] 3.3 JVM compile/check への effective dirs と MP フラグ（cross-file 統合）
  - RED を先に書く: 分割 JVM プロジェクトで compile ソースが effective dirs、compile 追加引数に MP フラグ、`kolt check` も同様。非分割は無変更。
  - JVM の `CompileRequest.sources`（`expandKotlinSources(effectiveSourceDirs)`）と `CompileRequest.extraArgs`（分割時 MP フラグ）を build/test 両方で更新。`Builder.checkCommand` も effective 化 + 分割時 MP フラグ。JVM は free 引数がファイルなので `-Xcommon-sources` もファイル粒度で揃える。
  - 観測: JVM build/test/check の引数テストが分割/非分割で緑。
  - 3.1（Builder.kt）と 3.2（BuildCommands.kt）の両ファイルを編集する明示的な統合タスクのため、両者の後に実行する。
  - _Requirements: 2.1, 3.2_
  - _Boundary: BuildCommands（JVM compile）, Builder（checkCommand）_
  - _Depends: 3.1, 3.2_

- [x] 4. Validation: seam-proof 実通しビルド
  - 共有に `expect fun`、linuxMain leaf に `actual fun` を置いた最小プロジェクトを linuxX64 で実ビルド（kolt の 2 段階: Stage 1 klib に MP フラグ → Stage 2 link）し、ビルド成功と生成バイナリの実行を確認。
  - actual 欠落版が例外/クラッシュでなく診断付き失敗になることを確認（2.2）。stub でなく実コンパイルを通す。
  - 観測: 統合テストが実コンパイルで緑、バイナリが期待出力を返す。actual 欠落版は失敗診断で停止。
  - _Requirements: 2.1, 2.2_
  - _Depends: 1, 2, 3.1_

## Implementation Notes
- The pre-commit hook runs a strict `kolt fmt --check`. Run `kolt fmt` on changed files before completing a task; implementer subagents do not auto-format. (task 1)
- `isPlatformSplit` keys on a NON-empty per-target `sources` (`.any { it.sources.isNotEmpty() }`), so an empty `[build.targets.X] sources = []` table does NOT trigger split mode (keeps non-split args byte-identical, R3.2). Tasks 3.x consume this predicate as-is. (task 2)
- JVM **test** compile takes NO MP flags: it compiles test sources against the already-built main bytecode (on classpath/friendPaths), not recompiling common/leaf sources, so expect/actual is already actualized at JVM build time. Only the JVM build compile + checkCommand carry MP flags. JVM build uses file-granular `-Xcommon-sources`, checkCommand dir-granular. (task 3.3)
