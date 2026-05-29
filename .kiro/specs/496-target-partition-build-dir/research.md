# Gap Analysis — 496-target-partition-build-dir

要件はまだ Project Description のみ（EARS 未生成）。本分析は issue #496 + Project Description を入力に、既存コードとの差分・実装方式・設計判断を洗い出して requirements / design に供する。

## 1. 現状調査（Current State）

### パスヘルパ（`src/nativeMain/kotlin/kolt/build/Builder.kt`）
全ヘルパが `(config, profile)` を取り、`profileDir(profile) = "build/<profile.dirName>"` を基点にする。`config.build.target` は同じ `config` から読めるため、**target セグメント追加はヘルパ内部に局在化できる**（消費側の呼び出しシグネチャ変更不要）。

| ヘルパ | 現状パス | 行 |
|---|---|---|
| `outputKexePath` | `build/<profile>/<name>.kexe` | 70 |
| `outputNativeTestKexePath` | `build/<profile>/<name>-test.kexe` | 74 |
| `outputNativeKlibPath` | `build/<profile>/<name>-klib` | 79 |
| `outputNativeTestKlibPath` | `build/<profile>/<name>-test-klib` | 82 |
| `outputJarPath` | `build/<profile>/<name>.jar` | 23 |
| `outputRuntimeClasspathPath` | `build/<profile>/<name>-runtime.classpath` | 27 |
| `nativeIcCacheDir` | `build/<profile>/.ic-cache` | 19 |
| link/test の `outputBase` リテラル | `${profileDir}/<name>` / `-test` | 177, 246 |

加えて 177 / 246 行に `"${profileDir(profile)}/${config.name}"` の**リテラル組み立て**があり、ヘルパ経由でない。ここも要修正。

### state file（const、profile 非partition）
- `BUILD_STATE_FILE = "build/.kolt-state.json"`（`BuildCache.kt:8`）
- `TEST_BUILD_STATE_FILE = "build/.kolt-test-state.json"`（`TestBuildCache.kt:10`）
- **profile すらパーティションされず build 直下**。`const` なので target 対応には関数化が必要。`BuildCommands.kt` に ~9 箇所の参照（512/566/700/757/766/889/1215…）。

### cinterop（既に target-partition、profile 非依存）
`cinteropOutputKlibPath = "$outputDir/$target/<name>.klib"`（Builder.kt:307、#473）。profile セグメント無しは意図的（cinterop は `-g`/`-opt` 非依存）。**本 spec では変更不要**。artifact が `build/<profile>/<target>/` に対し cinterop が `build/<target>/` という非対称は残るが正当。

### 消費側（すべてヘルパ経由＝自動追従）
- `BuildCommands.kt`: 217/243/252/530/1072/1395（manifest/klib/kexe/jar/run/test）
- `Runner.kt`: 36/42（run / test 実行で kexe パス）
- `PublishCommands.kt`: 62/125（`outputJarPath(config, Release)`）
これらは `outputXxxPath(config, profile)` 呼び出しなので、ヘルパ内部で target を足せば**自動で追従**。Kotlin 側 consume の変更は基本不要。

### `kolt clean`
`doClean` は `removeDirectoryRecursive(BUILD_DIR)` で `build/` 丸ごと削除（BuildCommands.kt:430-433）。partition 形状に依らず安全、**変更不要**。

### self-host / 配布の hardcoded path（lockstep 必須）
- `scripts/assemble-dist.sh:236` `ROOT_KEXE="$ROOT_DIR/build/release/kolt.kexe"`、:129 `kolt build --release`、:76 daemon jar の `cp "$jar" …`
- `DriftGuardsTest.profileLiteralsAndDistScriptAreInSync`: `build/${Profile.Release.dirName}/kolt.kexe` を assemble-dist と突き合わせて lock → **期待パスを target 込みに更新必須**
- CI（`.github/workflows/`）:
  - `self-host-smoke.yml`: 114/125/780 `build/debug/kolt.kexe`、221/264 `KOLT_DAEMON_JAR`/`KOLT_NATIVE_DAEMON_JAR`（daemon thin jar パス）、312 `build/release/<daemon>-runtime.classpath`、641 `build/debug/smoke.jar`
  - `release.yml`: 232/419/420/435 `build/release/kolt.kexe`
  - `macos-build.yml`: 149 `build/release/kolt.kexe`
  - `unit-tests.yml`: 113/128/142/273/282/291/468/478/488 `build/debug/kolt-test.kexe`、165/168/305/306/503/504 `build/debug/kolt-jvm-compiler-daemon.jar`
- docs: `README.md:419/422`・`README.ja.md:418/421`（`cp build/debug/kolt.kexe …`）、`.kiro/steering/tech.md:84/101`
- v0.24 リリースノート + `/kolt-usage` skill の `kolt clean` 回避策行（DoD で撤去指定）

### 前例（prior art）
`.kiro/specs/release-build-profile` が profile パーティションを実施。IC cache を `build/<profile>/.ic-cache` に移動、`DriftGuardsTest` に dist-script triangle を追加、`BuilderTest` にパスマトリクスを追加した。本 spec は **同型の target 軸版**。design/tasks の骨格を流用できる。

## 2. 要件実現性 / ギャップ

- **gap-1**: パスヘルパ 6 種 + リテラル 2 箇所に target セグメント挿入。`config.build.target` は in-scope なので容易（effort S）。
- **gap-2**: state file 2 種を `const` → target-aware 関数化。`BuildCommands.kt` ~9 参照の追従（effort S–M）。
- **gap-3（discovered）**: **IC cache の target partition**。`nativeIcCacheDir(profile)` は target 非依存。konanc の IC は target 固有なので、target 共有のままだと切替時に再コンパイル/破損 → DoD「up-to-date cache is consulted per-target」を満たすため **target partition 必須**（issue 本文は未言及だが load-bearing）。`build/<profile>/<target>/.ic-cache` を推奨。
- **gap-4**: self-host blast radius。default target=`linuxX64` のため `build/debug/kolt.kexe` → `build/debug/linuxX64/kolt.kexe` に動く。assemble-dist / 全 CI / README / DriftGuard を lockstep 更新（effort M、ここが本 spec の重量物）。
- **gap-5（macOS 次元）**: `release.yml` / `macos-build.yml` は `build/release/kolt.kexe` を読むが macOS は `--target macosArm64` でビルド → `build/release/macosArm64/kolt.kexe`、linux は `…/linuxX64/…`。**CI のパスが OS ごとに target で分岐**する。

## 3. 実装方式オプション

### 中心的な設計判断 D1: JVM target にセグメントを付けるか
daemon 2 本は `target = "jvm"`、`kolt publish` も jvm jar。ここが blast radius を二分する。

- **Option A（uniform）**: 全 target に `build/<profile>/<target>/`。jvm も `build/<profile>/jvm/<name>.jar`。
  - ✅ 規則が単純・一貫、将来の jvm 変種に強い
  - ❌ daemon jar が `build/debug/jvm/…jar` に移動 → CI canary(unit-tests 6 箇所)・`KOLT_DAEMON_JAR`/`KOLT_NATIVE_DAEMON_JAR`(smoke)・assemble-dist の daemon cp・publish jar パス・README(jvm) が連鎖
- **Option B（native-only、推奨）**: native target のみセグメント。jvm は現状維持 `build/<profile>/<name>.jar`。
  - 根拠: #496 の実問題は **native の target 切替**（linuxX64 ↔ macosArm64）。jvm は論理的に単一 target で「切替」概念が無い
  - ✅ daemon jar / publish / jvm-README が無変更 → blast radius を native 系に限定
  - ❌ `target == "jvm"` を特別扱いする分岐がパスヘルパに 1 つ入る（非対称）

→ **B を推奨**（実問題をカバーしつつ blast radius 最小）。ただし A の一貫性も一理あり、**ユーザー判断を仰ぐべき第一の論点**。

### Option（構造）: Extend existing（採用）
新規モジュールは不要。`Builder.kt` のパスヘルパ拡張 + state file 関数化 + lockstep 更新。prior art と同型。Hybrid/New は過剰。

### 補助判断
- **D2 state file 置き場**: `build/<profile>/<target>/.kolt-state.json`（artifact と co-located、profile-sharing の潜在バグも同時解消）を推奨。代替は target のみ `build/<target>/…`（artifact と非整合で不可）。
- **D3 IC cache**: `build/<profile>/<target>/.ic-cache`（gap-3）。
- **D4 DriftGuard**: `profileLiteralsAndDistScriptAreInSync` の期待 kexe を target 込みに更新。さらに「default target literal ↔ assemble-dist のパス」triangle を 1 assertion 追加するか検討（過剰なら見送り、`feedback_sdd_test_inflation` 参照）。

## 4. 複雑度 / リスク

- **Effort**: M（コア S だが lockstep + macOS 次元 + CI 検証で増）。
- **最大リスク**: CI / assemble-dist の hardcoded path 漏れ。subagent の self-host smoke だけでは CI yaml の hardcoded path を見落とす（`feedback_subagent_smoke_misses_ci`）。**全 workflow + scripts + docs の grep を tasks に明示**し、release/macos の per-OS target パスを個別検証。
- **self-host 順序**: schema 変更ではないが、release binary の出力パスが動く。assemble-dist と release.yml を同一 PR で更新すれば self-host post-migration は保たれる（v1 前で backward-compat 不要）。
- **macOS 検証不可**: macos の `build/release/macosArm64/kolt.kexe` 実在は CI 依存（ローカル linux で不可）。

## 5. Research Needed（design フェーズへ）

- **R1**: ~~D1（jvm セグメント A/B）の確定~~ → **決定済み: Option B（native-only）**。`target == "jvm"` はセグメント無しで現状維持（daemon jar / publish / jvm 系 README・CI は無変更）。native target のみ `build/<profile>/<target>/` を付与。

---

## 独立レビュー後の訂正・追補（2 サブエージェントの fact-check 反映）

本節は requirements/research を独立サブエージェントに実コード照合レビューさせた結果の訂正。すべて file:line で裏取り済み。

### CRITICAL: 見落とした consumer

- **`scripts/macos-seed.sh`（§1 で完全欠落）**: macOS 初回リリース用に konanc link を手動再現し、`build/release` 直下に kexe/klib/IC cache を書く。`:35 PROFILE_DIR="build/release"`、`:91 -o "$PROFILE_DIR/kolt-klib"`、`:96 mkdir .ic-cache`、`:103 -Xic-cache-dir`、`:104 -o "$PROFILE_DIR/kolt"`、`:108 kexe="$PROFILE_DIR/kolt.kexe"`。本 spec が動かす **kexe・klib・IC cache の 3 点すべて**をハードコードしており、`macosArm64` consumer として gap-5 に含めて lockstep 更新必須。

- **既存ユニットテストの assertion churn（§2 で過小評価）**: 「Kotlin consume 変更不要」は production (`src/nativeMain`) には真だが、テストは期待パス文字列をハードコードしており target セグメント挿入で一斉に書き換えが要る。実測: `BuilderTest.kt` 46、`RunnerTest.kt` 8、`BuildProfileIT.kt` 5、`BuildLibraryTest.kt` 3、`DidYouMeanE2EIT.kt`/`InfoJsonAnsiE2EIT.kt` 各 3、`NoColorE2EIT.kt`/`JvmTestUpToDateNoiseIT.kt`/`ConcurrentBuildIT.kt` 各 2、ほか多数。**ただし jvm パス（RuntimeClasspathManifestTest、JvmTest 系、daemon 系）は Option B で据え置きなので変更不可**——native/jvm の選別が必要。これが作業の最大の機械的部分。tasks に「native パス assertion の一斉更新（jvm は除外）」を明示。

### SHOULD-FIX: 数え漏れ・パス訂正

- **state file consumer は 12 件**（research 本文「~9」は誤り）: `BUILD_STATE_FILE` ×6（BuildCommands.kt:512/566/700/757/766/889）＋ `TEST_BUILD_STATE_FILE` ×6（1215/1227/1340/1407/1423/1521）。const 定義位置（BuildCache.kt:8 / TestBuildCache.kt:10）と「build 直下・profile 非partition」分類は正しい。
- **release.yml:232 は linuxArm64 cross-build**（x64 runner 上）: `cp build/release/kolt.kexe` の出力は `build/release/linuxArm64/kolt.kexe` に動く（linuxX64 ではない）。gap-5 / R2 の per-OS 次元に arm64 を明示。
- **doc パス訂正**: リリースノートは `docs/release-notes/v0.24.0.md`（`v0.24.md` ではない）の **line 13**。`/kolt-usage` の回避策は `.claude/skills/kolt-usage/SKILL.md` の**複数行段落**（単一行ではない）。literal な `sed`/grep 削除に注意。
- **assemble-dist の daemon jar `cp` は :257**（本文「:76」は誤り）。daemon ソース jar は :246/:247。
- **`assemble-dist.sh:111` `KOLT="${KOLT:-./build/bin/linuxX64/releaseExecutable/kolt.kexe}"` は legacy Gradle ドライバ既定値**（kolt 出力物ではない）。本 spec では変更しない——design で「触らない」と明記し reviewer の誤修正を防ぐ。

### 検証済み（指摘なし、research の主張は正しい）

パスヘルパ全 7 種と行番号（19/23/26-29/70/73-76/78/81-84）、リテラル outputBase（177/246）、native/jvm 分類、IC cache の target 衝突バグ（nativeIcCacheDir:19 が target 非依存 ↔ link は `-target` 毎）、cinterop（cinteropOutputKlibPath:307-311 が profile 非依存で out of scope）、`doClean`（BUILD_DIR 丸ごと削除で変更不要）、DriftGuard 期待 kexe（DriftGuardsTest.kt:104）、self-host bootstrap 低リスク（ドライバは DL 済み旧リリース、出力パスのみ移動・同一 PR で配布側更新）。

### requirements への反映済み修正

- **C1**（Req3 と Req5 の矛盾: state file は jvm/native 共有 const）→ Req3 を native 限定にし、Req3.4 で jvm 状態ファイル据え置きを明記。
- **C2**（state co-location が profile 化も伴う暗黙の挙動変更）→ Boundary Context に意図的副次変更として明記。
- **S1**（Req6.2 の EARS subject 不正）→ Req6 を well-formed に再構成、native test kexe の CI 移動と jvm daemon jar 据え置きを別基準に分離（S4）。
- **S5**（clean 過剰主張）→ Boundary に「clean 変更不要・target 列挙ロジックを足さない」を明記。

---

## Design Synthesis 結果（design.md 生成時）

- **Generalization**: Req 1/2/3 は「ネイティブパスに per-(profile,target) セグメントを挿入」の同一問題。単一の派生ヘルパ `nativeTargetDir(config, profile) = "${profileDir(profile)}/${config.build.target}"` に集約し、全ネイティブ出力ヘルパ・状態ファイル関数の基点にする。実装ではなくインタフェースを一般化（design-synthesis 準拠）。
- **Build vs Adopt**: 外部解なし。既存の `profileDir` / cinterop の raw-target セグメント表記を adopt。
- **Simplification**: ネイティブ出力ヘルパは native ビルドからのみ呼ばれるため jvm 分岐を持たせない（無条件セグメント付与で Req 1.4 を自然充足）。JVM/native 分岐は**状態ファイル関数にのみ**集約（状態ファイルは jvm/native 共有 const のため）。
- **確定した重要決定（罠回避）**: セグメント識別子は **raw `config.build.target`**（`linuxX64`/`macosArm64`）。実機確認で cinterop 出力は `build/linuxX64/<name>.klib`（raw、profile 非依存）、CI も raw 表記。`konanTargetGradleName` は camelCase→snake_case 変換（`linux_x64`）で konanc `-target` 引数専用 → セグメントに使うと cinterop/CI と乖離するので**使わない**。
- **唯一のシグネチャ変更**: ~~`nativeIcCacheDir(profile)` のみ~~ → **訂正: 2 つ**（下記 design レビューで判明）。

---

## design.md 独立レビュー後の訂正（2 サブエージェント、実コード照合）

- **C1（Critical, 訂正）**: シグネチャ変更は **2 つ**。`nativeIcCacheDir(profile)`（Builder.kt:19）に加え、`IcStateCleanup.kt:56` の `wipeNativeIcCache(profile)` が `nativeIcCacheDir(profile)`（:57）を呼ぶが config 不在 → `wipeNativeIcCache(config, profile)` に変更し `BuildCommands.kt:868`（config 在圏）から forward。前例 release-build-profile も IcStateCleanup を変更している。design.md の Modified Files / 「唯一」記述を修正済み。
- **C2（Critical, 訂正）**: `self-host-smoke.yml:780` は **macOS smoke job**（`--target macosArm64` ビルド）で、出力は `build/debug/macosArm64/kolt.kexe`。linuxX64 ではない。design.md 修正済み。
- **追加テスト consumer**: `IcStateCleanupTest.kt`（108/109/115/124/125/131/140）、`BuildCommandsTest.kt:386`、`BuildProfileIT.kt:68/69` が IC 関数を直接呼ぶ → シグネチャ変更追従。Modified Files に追加済み。
- **追加 docs consumer**: `kolt-dev/SKILL.md:18`、`docs/adr/0030-build-profiles.md`（native `build/release/kolt.kexe` と `build/<profile>/.ic-cache` 多数、CLAUDE.md の ADR fold 規約に従い 0030 に追記）、`kolt-usage/SKILL.md:139/140/147`（回避策段落以外の native パス例）。追加済み。
- **macos-seed.sh（簡素化）**: 6 行 splice ではなく `PROFILE_DIR="build/release/$TARGET"`（:35、`TARGET` 定義済み）の 1 行変更で派生追従。
- **S-1（rationale 訂正・load-bearing テスト）**: profile-staleness を防ぐ機構は `config_mtime` ではなく **artifact-path divergence**（`BuildState` に profile フィールド無し、`classesDirMtime` が profile 分離済みパス由来）。状態ファイルの target/profile 分離は回帰ではなく改善。固有の回帰捕捉として「debug → release → debug 再ビルドで debug が up-to-date」テストを 1 本追加（konanc 実走を正当化する唯一の統合テスト）。design Testing Strategy に反映済み。
- **S-3（Req4 テスト実現性）**: linux CI では実 macosArm64/linuxArm64 kexe を作れず「クロス target 実バイナリ共存」は実証不可。パス文字列分離 assertion ＋ 実 linuxX64 の up-to-date 往復で検証し、クロス target 実バイナリは multi-OS CI に委譲。design 反映済み。
- **dispatch 不変条件（C-1 rev2）**: native 出力ヘルパが jvm 分岐を持たないのは `doBuildInner` の `NATIVE_TARGETS` 早期分岐（BuildCommands.kt:493）後でのみ評価されるため。Revalidation Trigger に明記済み。

### 検証済み（design レビューで正しさ確認）
raw segment 決定（cinterop `build/linuxX64/*.klib` 実在 + CI sed は kolt.toml の camelCase target を切替）、パスヘルパ inventory（70/73/78/81 + literal 177/246 + ic-cache 呼び出し 198）、state const（internal const、12 site）、jvm 判定（`target == "jvm"`、VALID_TARGETS）、release.yml arm64=linuxArm64 / macos=macosArm64、DriftGuard:104、jvm 除外（daemon jar / runtime.classpath / smoke.jar / assemble-dist:111 legacy driver）。
- **R2**: release.yml / macos-build.yml の正確な行と、per-OS target パス（linuxX64 / linuxArm64 / macosArm64）の網羅。
- **R3**: state file を profile+target に移すことで release-build-profile の profile-staleness 挙動に回帰が無いか（config_mtime による無効化で吸収されるか）。
- **R4**: DriftGuard の追加 assertion 要否（test inflation を避ける）。
