# kolt

[![Unit tests](https://github.com/snicmakino/kolt/actions/workflows/unit-tests.yml/badge.svg)](https://github.com/snicmakino/kolt/actions/workflows/unit-tests.yml)
[![Self-host smoke test](https://github.com/snicmakino/kolt/actions/workflows/self-host-smoke.yml/badge.svg)](https://github.com/snicmakino/kolt/actions/workflows/self-host-smoke.yml)

[English](README.md) | 日本語

> v1.0.0-rc.1 — 初期段階のプロジェクトです。破壊的変更の可能性があります。

Kotlin 向けの軽量ビルドツールです。TOML 設定ファイルのみで動作し、Kotlin DSL のビルドスクリプト評価は不要です。単一の Kotlin/Native バイナリとして配布されるため、利用に Java のインストールは必要ありません。

ツール自体は瞬時に起動します。実際のコンパイルは `kotlinc` / `konanc` に委譲するため、ビルド時間は Kotlin コンパイラに直接依存します。mtime ベースのキャッシュによるインクリメンタルビルドで、変更のないソースは完全にスキップされます。ウォーム JVM コンパイラデーモンが JVM 起動コストを償却し、ウォームビルドの典型的なレイテンシは約 0.3 秒です。

## インストール

Linux (x64 / arm64) または macOS (Apple Silicon) で最新リリースをインストール:

```sh
curl -fsSL https://raw.githubusercontent.com/snicmakino/kolt/main/install.sh | sh
```

インストーラーは GitHub Releases から該当 version の tarball を取得し、SHA-256 を検証した上で `~/.local/share/kolt/<version>/` 配下に展開し、`~/.local/bin/kolt` に symlink を作成します。`~/.local/bin` を `PATH` に追加する必要がある場合があります:

```sh
export PATH="$HOME/.local/bin:$PATH"
```

macOS では、kolt のバイナリが Homebrew の `curl` と `libarchive` を使います。インストーラーを実行する前に `brew install curl libarchive` を実行するか、kolt 自体を Homebrew でインストールしてください。Homebrew でインストールする場合は、両方とも自動で入ります。

```sh
brew install snicmakino/kolt/kolt
```

Windows x64 では、`install.ps1` をダウンロードして PowerShell で実行します。[install.ps1](https://github.com/snicmakino/kolt/blob/main/install.ps1)

```powershell
.\install.ps1
kolt --version
```

インストーラーは Windows 版アーカイブの SHA-256 を検証し、`~/.local/share/kolt/` に展開して `~/.local/bin` をユーザーの `PATH` に追加します。インストール後は `kolt self update` で更新できます。

手動で使う場合は、Windows 版アーカイブとチェックサムをダウンロードし、`Get-FileHash -Algorithm SHA256` で検証してから展開し、`bin\kolt.exe` を実行します。[GitHub Releases](https://github.com/snicmakino/kolt/releases)

### 環境変数

- `KOLT_VERSION=<v>` (`install.sh`) — 最新版ではなく特定 version をインストール
- `KOLT_ALLOW_YANKED=1` — yank された version でも強制インストール (デフォルトでは推奨される replacement を表示して refuse)

### サポート対象 platform

シェル版インストーラーは **linux-x64**・**linux-arm64**・**macos-arm64** を自動選択します。PowerShell 版は **windows-x64** に対応します。

- **linux-x64** — フル対応。
- **macos-arm64** (Apple Silicon) — フル対応。
- **windows-x64** — JVM と `mingwX64` のビルド・テストに対応し、どちらもコンパイラデーモンとサブプロセスへのフォールバックが使えます。外部 C ライブラリを使う Native プロジェクトには、その開発用ヘッダーとインポートライブラリが必要です。
- **linux-arm64** — JVM のみ。JetBrains が linux-aarch64 向けの Kotlin/Native コンパイラ (`konanc`) を配布していないため、linux-arm64 ホスト上では native target (`linuxArm64` 等) をコンパイルできません。`[build] target = "jvm"` のプロジェクトは build / test / run とも通常どおり動作します。配布される arm64 バイナリ自体は x64 上でクロスコンパイルしています。

macOS x64 (Intel) には対応しません。Kotlin 2.5.0 で `macosX64` target が削除され、Intel Mac 向けの Kotlin/Native コンパイラも配布されていません。それ以外の platform は [ソースからビルド](#ソースからビルド) を参照。

## クイックスタート

```sh
mkdir my-app && cd my-app
kolt init
kolt build
kolt run
```

カレントディレクトリに以下の構造が生成されます：

```
kolt.toml
src/Main.kt
test/MainTest.kt
```

プロジェクト名はディレクトリ名から推測されます。別の名前を使う場合：

```sh
kolt init custom-name
```

## コマンド

```
kolt init [name]       新しいプロジェクトを作成
kolt build             プロジェクトをコンパイル（デフォルトは debug プロファイル）
kolt build --release   release プロファイルでコンパイル
kolt run               ビルドして実行（kolt run -- args でアプリ引数を渡す）
kolt test              ビルドしてテスト実行（kolt test -- args で JUnit Platform 引数を渡す）
kolt check             型チェックのみ（JVM は jar を作らず、native はリンクしない）
kolt add <dep>         依存を kolt.toml に追加
kolt remove <ga>       依存を kolt.toml から削除
kolt fetch             依存を解決して JAR をダウンロード
kolt update            依存を再解決して kolt.lock を更新
kolt tree              依存ツリーを表示

# --watch フラグ：ソースを監視し、変更時に再ビルド
kolt build --watch     監視して再ビルド
kolt test --watch      監視して再テスト
kolt run --watch       監視して再ビルド・アプリ再起動
kolt fmt               ktfmt でソースファイルをフォーマット
kolt fmt --check       フォーマットチェック（CI モード）
kolt clean             ビルド成果物を削除

kolt publish           ライブラリを Maven リポジトリ（または Maven Central）に公開

kolt toolchain install kolt.toml で定義された kotlinc バージョンをインストール

kolt daemon stop       このプロジェクトのコンパイラデーモンを停止
kolt daemon stop --all 全コンパイラデーモンを停止
kolt daemon reap       古いデーモンディレクトリと孤立ソケットを削除

kolt --version         バージョンを表示
```

### フラグ

| フラグ | 説明 |
|--------|------|
| `--watch` | ソースファイルを監視し、変更時にコマンドを再実行（build/test/run）。`check` では非対応 — エディタ向け型チェックは LSP を利用してください。 |
| `--no-daemon` | この実行でウォームコンパイラデーモンをスキップ。daemon サポート対象外の Kotlin バージョン (ADR 0022) でも常に利用可能。 |
| `--release` | release プロファイルでビルドする。Native は `-opt` を有効化し `-g` を外して `build/release/` に出力。JVM では宣言上 no-op（kotlinc 引数も daemon IC パスも変わらない）だが、両プロファイル成果物を相互に上書きしないよう成果物パスは `build/release/<name>.jar` に切り替わる。デフォルトは `debug` プロファイルで、両プロファイルの成果物はディスク上に共存するためプロファイルを切り替えても他方の IC が無効化されることはない。詳細は [ADR 0030](docs/adr/0030-build-profiles.md) を参照。 |
| `-D<key>=<value>` | `kolt test` / `kolt run` 用の JVM システムプロパティ（JVM ターゲットのみ）。宣言済みの `[test.sys_props]` / `[run.sys_props]` に対するオーバーレイで、同一キーが衝突した場合は kolt.toml 側のエントリを破棄する。CLI 値は literal のみ。詳細は [ADR 0032](docs/adr/0032-kolt-toml-env-agnostic.md) を参照。 |

## 設定

`kolt.toml` — 宣言的な TOML ベースの設定ファイル：

```toml
name = "my-app"
version = "0.1.0"

[kotlin]
version = "2.5.0"

[kotlin.plugins]
serialization = true

[build]
target = "jvm"
jvm_target = "25"
main = "main"
sources = ["src"]
resources = ["resources"]
test_resources = ["test-resources"]

[dependencies]
"org.jetbrains.kotlinx:kotlinx-coroutines-core" = "1.9.0"

[repositories.central]
url = "https://repo1.maven.org/maven2"

[repositories.jitpack]
url = "https://jitpack.io"
```

### フィールド

| キー | 説明 | デフォルト |
|------|------|-----------|
| `name` | プロジェクト名 | （必須） |
| `version` | プロジェクトバージョン | （必須） |
| `[kotlin] version` | Kotlin 言語／API バージョン（`compiler` 未指定時はコンパイラバージョンも兼ねる） | （必須） |
| `[kotlin] compiler` | `version` と独立して kotlinc / daemon のバージョンを固定（`>= version` 必須） | `version` |
| `[kotlin.plugins]` | コンパイラプラグイン（`serialization`、`allopen`、`noarg`） | `{}` |
| `[build] target` | `"jvm"` または KonanTarget（`"linuxX64"`, `"linuxArm64"`, `"macosArm64"`, `"mingwX64"`） | （必須） |
| `[build] jvm_target` | JVM バイトコードターゲット | `"25"` |
| `[build] jdk` | daemon/runtime 用の JDK バージョン | （ホスト JDK） |
| `[build] main` | エントリポイント関数の FQN（例：`"main"` または `"com.example.main"`） | （必須） |
| `[build] sources` | ソースディレクトリ | （必須） |
| `[build] test_sources` | テストソースディレクトリ | `["test"]` |
| `[build] resources` | ビルド出力に含めるリソースディレクトリ | `[]` |
| `[build] test_resources` | テスト時のクラスパスに追加するリソースディレクトリ | `[]` |
| `[fmt] style` | ktfmt スタイル：`"google"`、`"kotlinlang"`、`"meta"` | `"google"` |
| `[[cinterop]]` | native target 用の C interop バインディング（`.def` ごとに 1 エントリ） | `[]` |
| `[repositories.<name>]` | Maven リポジトリのサブテーブル（`url` フィールド） | Maven Central のみ |
| `[classpaths.<name>]` | `[dependencies]` と独立に解決される名前付き jar bundle。TOML 形式は `[dependencies]` と同じ（`"group:artifact" = "version"`）。JVM ターゲットのみ。 | `{}` |
| `[test.sys_props]` | テスト JVM 用 `-D<key>=<value>` のマップ。各値は `{ literal = "..." }` / `{ classpath = "<bundle>" }` / `{ project_dir = "<rel>" }` のいずれか。JVM ターゲットのみ。 | `{}` |
| `[run.sys_props]` | `kolt run` 用、形式は `[test.sys_props]` と同じ。JVM ターゲット + `kind = "app"` のみ。 | `{}` |

### 依存関係

`kolt add` で依存を追加：

```sh
kolt add org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0
kolt add org.jetbrains.kotlinx:kotlinx-coroutines-core   # 最新安定バージョン
kolt add --test io.kotest:kotest-runner-junit5:5.8.0      # テスト依存
```

`kolt remove <group:artifact>` で依存を削除します。 `[dependencies]` と `[test-dependencies]` の両方を自動検索し、 両方に同じ座標があれば両方から削除します。 `~/.kolt/cache/` の共有キャッシュは触らないので、 ディスク掃除は別途 `kolt cache clean` を実行してください。

または `[dependencies]` に Maven 座標を直接記述：

```toml
[dependencies]
"org.jetbrains.kotlinx:kotlinx-coroutines-core" = "1.9.0"
"com.squareup.okhttp3:okhttp" = "4.12.0"
```

`kolt fetch` を実行すると、ビルドせずにすべての依存を解決・ダウンロードします。

推移的依存は POM メタデータを通じて自動解決されます。`kolt.lock` ファイルがバージョンと SHA-256 ハッシュを記録し、再現可能なビルドを保証します。

### カスタムリポジトリ

デフォルトでは Maven Central から依存を解決します。カスタムリポジトリ（例：JitPack）を追加するには `[repositories.<name>]` サブテーブルとして宣言します：

```toml
[repositories.central]
url = "https://repo1.maven.org/maven2"

[repositories.jitpack]
url = "https://jitpack.io"
```

リポジトリは宣言順に試行されます。省略時は Maven Central が使用されます。

### コンパイラプラグイン

`[kotlin.plugins]` で Kotlin コンパイラプラグインを有効化：

```toml
[kotlin.plugins]
serialization = true
```

対応プラグイン：`serialization`、`allopen`、`noarg`。プラグイン JAR は Kotlin コンパイラディストリビューションから解決されます。

プラグインは `target = "jvm"` と native target（`"linuxX64"` など）の両方で動作します。Native では、konanc の 2 段階コンパイル（`-p library` → `-p program -Xinclude=...`）でプラグインレジストラをライブラリ段階で実行します。これは、konanc の単一ステップ `-p program` がコンパイラプラグインを暗黙にスキップする問題への回避策です。詳細は ADR 0014 を参照してください。Native プロジェクトでプラグインを有効にすると、現在は `<kotlincHome>/lib/` からプラグイン JAR を借用するために kotlinc ディストリビューションをサイドカーとしてプロビジョニングします。将来的に Maven Central からの直接解決に切り替え予定です。

### C Interop（native ターゲット）

C ライブラリを呼び出す native target プロジェクトでは、`.def` ファイルごとに `[[cinterop]]` エントリを宣言します。kolt は各エントリに対して konan の `cinterop` ツールを呼び出し、生成された `.klib` を `build/` にキャッシュして、ライブラリおよびリンク段階で `-l` を通じて `konanc` に渡します。

```toml
[[cinterop]]
name = "libcurl"
def = "src/nativeInterop/cinterop/libcurl.def"
package = "libcurl"
```

| フィールド | 説明 | デフォルト |
|-----------|------|-----------|
| `name` | 出力 klib のベース名（`build/<name>.klib`） | （必須） |
| `def` | バインディングを記述する `.def` ファイルのパス | （必須） |
| `package` | 生成バインディングの Kotlin パッケージ | （`.def` から導出） |

コンパイラおよびリンカオプションは `.def` ファイル内に、Kotlin/Native 標準の `compilerOpts.<platform>` / `linkerOpts.<platform>` キーで記述します。例：

```ini
headers = curl/curl.h
compilerOpts.linux = -I/usr/include -I/usr/include/x86_64-linux-gnu
linkerOpts.linux = -L/usr/lib/x86_64-linux-gnu -lcurl
```

`cinterop` klib は `.def` ファイルの mtime が変更された場合に再生成されます。ソースのみの編集ではキャッシュ済み klib を再利用します。複数の `[[cinterop]]` エントリが許可され、宣言順にリンクされます。

### JVM システムプロパティ

JVM ターゲットのプロジェクトは、`kolt test` 用の `[test.sys_props]` と `kolt run` 用の `[run.sys_props]` で `-D<key>=<value>` JVM システムプロパティを宣言できます。各値は 3 種類のインラインテーブル形式のいずれか：`{ literal = "..." }` (リテラル文字列)、`{ classpath = "<bundle>" }` (`[classpaths.<bundle>]` の解決後コロン区切り絶対パス)、`{ project_dir = "<rel>" }` (`<project root>/<rel>` の絶対パス)。

```toml
[classpaths.compiler-plugins]
"org.example:my-plugin" = "1.2.0"

[test.sys_props]
"my.app.fixture" = { project_dir = "test/fixtures" }
"my.app.plugins" = { classpath = "compiler-plugins" }
"my.app.mode"    = { literal = "test" }

[run.sys_props]
"my.app.config" = { project_dir = "config" }
```

コマンドラインの `-D<key>=<value>` フラグは、起動時に宣言済みの sysprops にオーバーレイします。toml エントリは宣言順に先頭側、CLI エントリはコマンドライン順で末尾側に配置され、同一キー衝突時は toml 側のエントリを破棄します（CLI が勝つ）。CLI 値は literal のみ。

```sh
kolt test -Dlog.level=DEBUG
kolt run -Dapi.endpoint=http://localhost:8080
```

`kolt.toml` は `${env.X}` 補間を行いません — 値は parse 時にリテラルとして扱われます。マシン固有値は CLI フラグ（現在）か `kolt.local.toml`（v1.x ロードマップ）で渡します。スキーマは native ターゲットの `[test.sys_props]` / `[run.sys_props]` / `[classpaths.*]`、および `kind = "lib"` の `[run.sys_props]` を parse 時に拒否します。詳細は [ADR 0032](docs/adr/0032-kolt-toml-env-agnostic.md) を参照。

### リソースファイル

リソースファイル（設定ファイル、テンプレート、静的アセット）をビルド出力に含める：

```toml
[build]
resources = ["resources"]
test_resources = ["test-resources"]
```

`resources` ディレクトリのファイルはビルド出力にコピーされ、JAR に含まれます。`test_resources` ディレクトリのファイルはテスト実行時のクラスパスに追加されます。存在しないディレクトリは暗黙にスキップされます。

### テスト依存

JVM ターゲットでは、kolt が Kotlin バージョンに合わせて `kotlin-test-junit5` を自動注入します。`kotlin.test` を使ってテストを書くだけです：

```kotlin
import kotlin.test.Test
import kotlin.test.assertEquals

class MyTest {
    @Test
    fun testAdd() {
        assertEquals(3, add(1, 2))
    }
}
```

追加のテストフレームワーク（例：Kotest）を使う場合は `[test-dependencies]` で宣言：

```toml
[test-dependencies]
"io.kotest:kotest-runner-junit5" = "5.8.0"
```

## テスト

kolt は JUnit Platform Console Standalone を通じてテストを実行します。対応フレームワーク：

- **kotlin.test**（kotlin-test-junit5 経由、自動注入）
- **JUnit 5**（直接）
- **Kotest**（kotest-runner-junit5 経由）

```sh
kolt test
kolt test -- --include-classname ".*IntegrationTest"
```

## 依存管理

- **グローバルキャッシュ**：`~/.kolt/cache/` — プロジェクト間で共有（Maven 互換レイアウト）
- **ロックファイル**：`kolt.lock` がバージョンと SHA-256 ハッシュを記録
- **SHA-256 検証**：不一致時はエラー（暗黙の再ダウンロードなし）
- **明示的な更新**：`kolt update` で依存を再解決しハッシュを更新

## 公開（Publishing）

`kolt publish` で `kind = "lib"` プロジェクトを Maven リポジトリに公開します。`[publish]` テーブルに Maven の `group`、公開先の `repository` ベース URL、生成 POM に使う `url` を宣言します。認証情報は必須で、公開時に環境変数から読み込まれるため、シークレットが `kolt.toml` に残ることはありません。

```toml
[publish]
group = "com.example"
repository = "https://maven.pkg.github.com/me/my-lib"
url = "https://github.com/me/my-lib"
username = "me"
password = { env = "GITHUB_TOKEN" }   # または Bearer 認証: token = { env = "..." }
```

`kolt publish` は release プロファイルでビルドし、完全な POM を生成、`.md5`/`.sha1`/`.sha256`/`.sha512` チェックサムを計算して全成果物をアップロードします。`[publish] sources = true` で sources JAR も公開できます。

**Maven Central**（Sonatype Central Portal 経由）に公開するには `[publish.central]` テーブルを追加します。kolt は各成果物を GPG 署名し、sources JAR と Dokka 生成の javadoc JAR を常に含め、Central 必須項目を満たす POM を強制し、Maven レイアウトの bundle を Portal API でアップロードします。名前空間・GPG・トークンの初回セットアップは [docs/maven-central.md](docs/maven-central.md) を参照してください。

## ツールチェイン管理

kolt は独自の kotlinc インストールを管理できるため、システムワイドにインストールする必要はありません。

```sh
kolt toolchain install   # kolt.toml で指定された kotlinc バージョンをダウンロード
```

ツールチェインは `~/.kolt/toolchains/kotlinc/{version}/` に保存されます。管理対象のツールチェインが利用可能な場合は自動的に使用され、なければ PATH 上のシステム `kotlinc` にフォールバックします。

### 未対応の機能

v1.0 以降で対応予定：

- マルチモジュールプロジェクト
- Kotlin/Java 混合ソースのコンパイル

## Kotlin バージョンサポート

kolt は **Kotlin 2.4.0 から 2.5.x まで**を daemon の対象としてサポートします。
判定には実際のコンパイラ版（`compiler`、未指定時は `version`）を使うため、言語版が 2.3.x でもコンパイラが対応範囲内なら daemon を利用できます。
`[kotlin.plugins]` を使うプロジェクトも対象です。
Kotlin 2.5.0 はバンドル済みで、他のコンパイラ版は初回使用時に取得してキャッシュします。

2.4.0 未満のコンパイラでは subprocess を使い、キャッシュミスしたコンパイル単位ごとに警告を出します。
`kolt test` では main と test の両方で警告が出る場合があります。
2.3.x の BTA 実装は設定変更を追跡せず、古い出力を成功として返す可能性があるためです。
キャッシュヒット時と `--no-daemon` を指定した場合は、この警告を出しません。

将来の Kotlin 言語リリース（2.6.0 …）のサポート範囲は事前に約束せず、各リリース時点で再評価します。ポリシーの詳細は [ADR 0022](docs/adr/0022-supported-kotlin-version-policy.md) を参照してください。

### language バージョンと切り離して compiler を固定する

古い言語バージョン（例：Kotlin 2.3）のままで daemon の恩恵を受けたい場合、
`compiler` を daemon サポート対象のバージョンに固定します：

```toml
[kotlin]
version = "2.3.20"     # Language / API version
compiler = "2.4.0"     # Compiler version; defaults to version
```

`compiler > version` の場合、kolt は 2.4.0 の daemon / kotlinc を使いつつ
コンパイル時に `-language-version 2.3` / `-api-version 2.3` を渡します
（`major.minor` のみ — kotlinc は patch 付きの値を拒否します）。
`compiler < version` はパース時にエラーとなります。`version` のみを指定した
場合は従来どおりの挙動です。

## なぜ kolt？

Gradle は強力ですが、シンプルな Kotlin プロジェクトには重すぎます：

- JVM 起動コスト
- ビルドスクリプトのコンパイル
- タスクグラフの構築

kolt は Go における `go build`、Rust における `cargo build` に相当するものを目指しています。宣言的な設定ファイルとゼロセレモニーで Kotlin プロジェクトをビルドする、高速で集中したツールです。

## 終了コード

| コード | 意味 |
|--------|------|
| 0 | 成功 |
| 1 | ビルドエラー |
| 2 | 設定またはプロジェクト環境のエラー |
| 3 | 依存エラー |
| 4 | テストエラー |
| 5 | フォーマットエラー |
| 6 | プロジェクトロックの取得待ちタイムアウト |
| 7 | ユーザーツールの起動エラー |
| 8 | 公開エラー |
| 64 | コマンド引数のエラー |
| 127 | 未知のコマンドまたはサブコマンド |

64 は、未知のフラグ、コマンド名の位置にあるフラグ形式の入力、余分な位置引数、必須引数やサブコマンドの不足、フラグ値の不足、不正な明示値、拒否される競合を表します。
設定依存の実行可否は既存の分類を維持します。
`kolt tool run` は起動したツールの終了コードをそのまま返すため、その値はこの表の分類と一致するとは限りません。

## アーキテクチャ

内部設計（コンポーネント概要、ビルドフロー、デーモンライフサイクル、アーキテクチャ上の決定事項）については [docs/architecture.ja.md](docs/architecture.ja.md) を参照してください。

## ソースからビルド

ソースからビルドするには、事前に kolt をインストールしてください。[インストール手順](#インストール)

Linux x64 では次のようにビルドします。

```sh
git clone https://github.com/snicmakino/kolt.git
cd kolt
kolt build
```

Linux と macOS では、バイナリが `build/debug/<target>/kolt.kexe` に生成されます。Linux x64 で `PATH` から使うには、インストーラーと同じディレクトリにコピーします。

```sh
cp build/debug/linuxX64/kolt.kexe ~/.local/bin/kolt
```

Windows x64 では、MSYS2 に `mingw-w64-x86_64-curl` と `mingw-w64-x86_64-libarchive` をインストールします。リポジトリのルートから開発用ファイルを配置し、現在の PowerShell セッションの `PATH` に DLL のディレクトリを追加します。最初のコマンドのパスは MSYS2 のインストール先に合わせてください。

```powershell
.\scripts\stage-mingw-imports.ps1 -MingwPrefix C:\msys64\mingw64
$env:Path = "$(Resolve-Path .\build\mingw64\bin);$env:Path"
kolt build --target=mingwX64
.\build\debug\mingwX64\kolt.exe --version
```

## Claude Code 連携

このプロジェクトには [Claude Code](https://claude.ai/code) のスキルが含まれています。Claude Code を使用する場合、`/kolt-usage` スキルで kolt のコマンド、設定、依存管理についてのインタラクティブなヘルプを利用できます。[直接参照](.claude/skills/kolt-usage/SKILL.md) することもできます。

## 名前

**kolt** = **Kot**lin + bo**lt** — 高速で軽量な Kotlin ツーリング。

## ライセンス

MIT
