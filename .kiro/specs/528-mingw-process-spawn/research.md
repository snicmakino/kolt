# Research & Design Decisions

---
**Purpose**: Capture discovery findings, architectural investigations, and rationale that inform the technical design.
---

## Gap Analysis (2026-06-12, /kiro-validate-gap)

### Summary

- **Feature**: `528-mingw-process-spawn`
- **Discovery Scope**: Extension（#527 で確立済みの mingwMain 移植パターンの第 2 スライス）
- **Key Findings**:
  - seam パターンは #527 で確立済み: nativeMain に thin `internal expect fun`、leaf（linuxMain / darwinMain / mingwMain）に actual。POSIX 本体は linux / darwin に重複させる前例あり（PlatformFs.kt 40 行 ×2）。
  - mingwMain は `platform.windows` を直接 import できる（ProcessLiveness.kt が OpenProcess / WaitForSingleObject を既に使用）— Win32 プロセス API に cinterop 追加は不要見込み。
  - `kolt.toml` の `[build.targets.X] sources` はリストなので、POSIX 共有ディレクトリを linux / macos 両ターゲットに列挙する選択肢が機構上は存在する（HMPP ではなく「1 leaf に 2 ディレクトリ」）。採用は ADR 0035 のスタンスとの整合判断が要る。
  - 既存テスト網が厚い: ProcessTest / SpawnDetachedTest（detach 完了・log リダイレクトを assert）/ ProcessErrorFormatTest / WatchLoopTest（commandRunner 注入可能）。linuxX64 非回帰（R1.4 / R2.4 / R3.4）はこれらと CI の positive+negative daemon canary（R4.3）で機械的に検証できる。

### Current State Investigation

**Process.kt（`kolt.infra`, nativeMain, 211 行）** — 公開面 4 関数 + エラー ADT:

| 関数 | POSIX API | 要件 |
|---|---|---|
| `executeCommand(args, extraEnv)` | fork / setenv / execvp / waitpid(EINTR retry) / status decode | R1 |
| `executeCommandQuiet(args)` | 上記 + /dev/null への dup2 | R1 |
| `executeAndCapture(command)` | popen / fgets / pclose | R1 |
| `spawnDetached(args, logPath, extraEnv)` | double-fork + setsid + fd リダイレクト + 中間子 waitpid | R2 |

`ProcessError` ADT と `formatProcessError` は純粋な共通コード（プラットフォーム非依存、移動不要）。

**呼び出し側**: 13 ファイル（kolt.build / kolt.cli / kolt.tool / kolt.publish / kolt.usertool）。公開シグネチャ維持（R1.2）が必須だが、expect 化なら呼び出し側は無変更で済む。

**WatchLoop.kt（`kolt.cli`）の private 関数**:
- `spawnInProcessGroup` — fork + setpgid(両側) + execvp
- `killProcessGroup` — kill(-pid, SIGTERM) → WNOHANG ポーリング 5×100ms → kill(-pid, SIGKILL) → waitpid。graceful→forceful エスカレーション（R3.4 の非回帰対象）
- `reapChild` — waitpid(WNOHANG) の非ブロッキング終了検知
- `installSigintHandler` の signal(SIGINT) はスパイクカタログのエラー対象外（mingw CRT が提供）

これらは `kolt.cli` にあり、kolt.infra への移動が必要（leaf source set の慣例配置は `kolt.infra`、cli → infra の依存方向にも適合）。

**検証資産**: `spike/mingw-frontend/` ハーネス（R4.1）、`self-host-smoke.yml` の positive+negative daemon canary（R4.3）、`unit-tests.yml`（R4.2）。

### Requirement-to-Asset Map

| 要件 | 既存資産 | ギャップ |
|---|---|---|
| R1 同期実行 | Process.kt 3 関数、ProcessTest、13 呼び出し元 | **Missing**: mingw actual。**Research**: argv→コマンドライン文字列の quoting 規則、親環境継承 + extraEnv マージの environment block 構築、`_popen`/`_pclose` の mingw klib 上の有無 |
| R2 detach 起動 | spawnDetached、SpawnDetachedTest、CI canary | **Missing**: mingw actual。**Research**: DETACHED_PROCESS + CREATE_NEW_PROCESS_GROUP とログファイルへの stdio ハンドル接続の併用形。**Constraint**: double-fork は Windows に類似物なし → seam は操作単位（"detach して起動する"）でしか切れない |
| R3 プロセスグループ制御 | WatchLoop.kt private 3 関数（テストは間接） | **Missing**: kolt.infra への seam 切り出し + mingw actual。**Research**: Job object（KILL_ON_JOB_CLOSE）vs TerminateProcess の子孫終了戦略。**Constraint**: Windows に SIGTERM 相当の graceful 停止がない → mingw 側は forceful-only が現実解（R3.2 は子孫終了のみ要求、エスカレーション維持は R3.4 で POSIX 側のみ） |
| R4 検証 | spike ハーネス、canary、フルテスト | ギャップなし（#527 R7 と同型の再実行で判定可能） |

### Implementation Approach Options

**Option A: 関数単位の expect/actual + POSIX 本体を linux/darwin に重複**
- Process.kt の 4 関数と WatchLoop 系 3 関数をそのまま expect 化し、現行本体を linuxMain と darwinMain にコピー、mingwMain に Win32 actual を新規作成。
- ✅ #527 の前例と完全に同型。シグネチャ維持（R1.2）が自明。設計リスク最小。
- ❌ 約 260 行の POSIX 実装が linux / darwin に二重化（PlatformFs の 40 行 ×2 より一桁大きい）。linux と darwin で内容が完全同一なのに分かれる。

**Option B: 低レベル統一 seam（単一の `spawnProcess(spec)` expect）**
- spawn/wait/detach/group を 1 つの spec 型に畳み、expect を 1 本に集約。
- ✅ actual の本数が最小。
- ❌ popen キャプチャと fork+wait は実装形が異なり 1 つの spec に無理が出る。投機的な汎用化で、既存パターンからの逸脱コストが利得を上回る。

**Option C: Option A の seam + POSIX 共有ソースディレクトリ**
- expect の切り方は A と同じだが、POSIX actual を共有ディレクトリ（例: `src/posixMain/kotlin`）に 1 部だけ置き、linuxX64 / linuxArm64 / macos* の `sources` リストに追加。
- ✅ 重複ゼロ。konanc 呼び出しは依然「common + 1 leaf 分のソース集合」で HMPP 機構不要。
- ❌ #527 が確立した「leaf = 1 ディレクトリ」レイアウトからの逸脱。ADR 0035 への 1-2 行の delta 追記が必要。既存 7 ファイル（PlatformFs 等）との不統一が生じる（process だけ posixMain）。

### Effort & Risk

| Option | Effort | Risk | 根拠 |
|---|---|---|---|
| A | M (3-5日) | **Low** | 前例踏襲のみ。未知は Win32 シンボル可用性だけで、klib dump-metadata で事前確定可能 |
| B | M-L | **Medium** | 新規抽象の設計が必要、既存パターン逸脱 |
| C | M (3-5日) | **Low-Medium** | A と同じ + レイアウト判断と ADR delta。機構は kolt.toml が既にサポート |

DoD がコンパイル成立 + linuxX64 非回帰に限定されている（実行時検証は #531 所有）ため、全体リスクは低め。

### Research Needed（design フェーズへ持ち越し）

1. **mingw klib シンボル可用性の確定**: `CreateProcessW` / `STARTUPINFOW` / `CREATE_UNICODE_ENVIRONMENT` / `DETACHED_PROCESS` / `CREATE_NEW_PROCESS_GROUP` / `GetExitCodeProcess` / `CreateJobObjectW` / `AssignProcessToJobObject` / `TerminateJobObject` / `_popen` / `_pclose` を Linux 上の `klib dump-metadata` で確認（確立済み手法）。
2. **argv → Windows コマンドライン quoting**: CreateProcessW は単一文字列を取るため、`CommandLineToArgvW` の逆変換規則（空白・引用符・バックスラッシュ）での joinToCommandLine が必要。
3. **environment block 構築**: 親環境継承 + extraEnv マージを子のみに適用する形（親プロセス環境を変異させない — R1.3）。
4. **子孫プロセス終了戦略**: Job object（KILL_ON_JOB_CLOSE）採用か TerminateProcess 単発か。watch の respawn 制御に必要な範囲を見極める。
5. **WatchLoop 残余シンボル**: `usleep` / `signal(SIGINT)` がスパイクカタログ外であることの再確認（スパイク再実行で機械検証される）。

### Recommendation for Design Phase (superseded by Design Decisions below)

- **A を基線、C を設計時の明示判断として併記**。B は非推奨（投機的汎用化）。
- seam の切り口は「操作単位」（spawn+wait / capture / detach-spawn / group-spawn / group-kill / nonblocking-reap）で固定してよい — fork のような低レベル primitive 単位は Windows に写像できない。
- WatchLoop の private 3 関数は kolt.infra への移動を伴う（cli → infra 方向で整合）。
- Research 1（klib シンボル確認）は設計の最初に片付けると Win32 側の形が確定する。

---

## Design Phase (2026-06-12, /kiro-spec-design)

### Research Log

#### mingw_x64 klib シンボル可用性（Research Needed 1 の解決）

- **Context**: Win32 actual のコンパイル形状を確定するため、設計前にシンボル存在を確認。
- **Sources Consulted**: `~/.konan/kotlin-native-prebuilt-linux-x86_64-2.3.20/bin/klib dump-metadata`（mingw_x64 の platform.windows / platform.posix klib、dump は /tmp/mingw_windows.kt・/tmp/mingw_posix.kt）。
- **Findings**:
  - 必要シンボルは全て可用: CreateProcessW / STARTUPINFOW / PROCESS_INFORMATION / GetExitCodeProcess / WaitForSingleObject / CloseHandle / DETACHED_PROCESS / CREATE_NEW_PROCESS_GROUP / CREATE_UNICODE_ENVIRONMENT / CREATE_SUSPENDED / ResumeThread / GetEnvironmentStringsW / CreateJobObjectW / SetInformationJobObject / AssignProcessToJobObject / TerminateJobObject / JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE / TerminateProcess / CreateFileW / SECURITY_ATTRIBUTES / CreatePipe — 全て flat な `platform.windows` に存在、cinterop 追加不要。
  - **`popen` / `pclose` は mingw posix klib に存在しない** — CRT 接頭辞付き `_popen` / `_pclose` のみ。executeAndCapture の seam 必須性が確定。
  - `usleep` / `signal` / `SIGINT` / `getenv` / `environ` は mingw `platform.posix` に存在 → WatchLoop の SIGINT ハンドラと killProcessGroup の usleep は共通コードのままで良い。
  - CreateProcessW の `lpCommandLine` は `CPointer<WCHARVar>?`（Win32 が変異し得るため String 自動 marshal 不可）— 可変 UTF-16 バッファの確保が必要。`lpApplicationName` / `lpCurrentDirectory` は `String?` を直接受ける非対称に注意。
  - フラグ定数は Int、`dwCreationFlags` 等の引数は UInt — `.convert()` / `.toUInt()` ノイズが出る（#527 の型幅クラスタと同種）。
- **Implications**: mingw actual は platform.windows 直 import で書ける。#529（cinterop）への依存なし。

### Design Decisions

#### Decision 1: seam 粒度は関数単位 expect/actual（操作単位）

- **Alternatives**: (a) 関数単位 expect（現公開 API をそのまま expect 化）、(b) 統一 spawn-spec 型による単一 expect。
- **Selected**: (a)。`executeCommand` / `executeCommandQuiet` / `executeAndCapture` / `spawnDetached` を expect 宣言にし、本体を leaf actual へ移設。WatchLoop の private 3 関数は `expect class WatchedProcess` + 3 expect 関数として kolt.infra に新設。
- **Rationale**: fork 単位の低レベル seam は Windows に写像できない。統一 spec 型は popen キャプチャと fork+wait の実装形差を吸収できず投機的汎用化になる（synthesis: simplification）。関数単位なら R1.2（シグネチャ不変）が expect 宣言で機械的に保証され、呼び出し元 13 ファイルは無変更。
- **Trade-offs**: executeCommand と executeCommandQuiet の本体重複は現行コードが既に持つ重複の踏襲（移設で増えない）。

#### Decision 2: POSIX 重複（Option A）を採用、posixMain 共有ディレクトリは見送り

- **Alternatives**: A = linuxMain / darwinMain に同一 POSIX actual を重複配置（#527 前例）、C = `kolt.toml` の sources リストに POSIX 共有ディレクトリを追加。
- **Selected**: A。
- **Rationale**: #527 が前日に確立した「leaf = 1 ディレクトリ」レイアウトとの統一を優先。C は機構上可能（sources はリスト）だが、既存 7 ファイルとの不統一・ADR 0035 への delta・#530 と合わせた判断が必要で、本スライスのスコープを超える。
- **Follow-up（revisit trigger）**: #530（socket）で同規模の POSIX 重複が再発した時点で、posixMain 統合を独立 issue として起票し判断する。
- **Trade-offs**: 約 260 行 ×2 の重複。POSIX 側のバグ修正は 2 箇所適用になる（現状 linux/darwin で内容同一のためコピー間 drift リスクは低い）。

#### Decision 3: WatchedProcess は opaque な expect class（Int pid では不足）

- **Context**: Windows のグループ kill は Job object HANDLE を spawn 時に確保して保持する必要があり、pid だけでは表現できない。
- **Selected**: `internal expect class WatchedProcess` + spawn / terminate / hasExited の 3 関数。順序契約（terminate 後・exited=true 後は再利用不可、その時点でリソース解放）を design.md に明記。
- **Rationale**: ハンドル所有をプラットフォーム側に隠蔽しつつ WatchLoop の制御フローを不変に保つ最小の型。
- **Follow-up**: KILL_ON_JOB_CLOSE の実挙動（handle leak = 子 kill）は #531 の実行時検証項目。

#### Decision 4: Windows 純粋ヘルパを nativeMain に置き linuxX64 でテストする

- **Context**: mingwX64 のテスト実行環境は #531 まで存在しない。quoting 規則の誤りは Windows 実行時まで顕在化しない。
- **Selected**: `joinToWindowsCommandLine`（CommandLineToArgvW 逆規則）と `mergeWindowsEnvironmentBlock`（大文字小文字非依存上書き + 二重 NUL 終端）を cinterop 非依存の純粋関数として nativeMain に置き、nativeTest（linuxX64 実行）で単体テストする。
- **Trade-offs**: linux / darwin バイナリにデッドコードが同居する（数十行、許容）。

#### Decision 5: mingw terminate は forceful-only

- **Context**: Windows に SIGTERM 相当の graceful 停止プロトコルがない（GenerateConsoleCtrlEvent は console 共有前提で信頼できない）。
- **Selected**: mingw の terminateWatchedProcess は TerminateJobObject 一発。SIGTERM → SIGKILL エスカレーションは POSIX actual の非回帰条件（R3.4）としてのみ維持。
- **Rationale**: R3.2 は「子孫を終了させる」ことのみ要求しており graceful 段階は要求していない。

### Synthesis Outcomes

- **Generalization**: 見送り。spawn 系 4 関数を 1 つの spec 型に畳む案は実装形差（popen vs CreateProcessW vs detach）で破綻するため、インターフェースは現行公開面をそのまま固定した。
- **Build vs Adopt**: 全て platform klib の直接利用（adopt）。cinterop 追加・外部ライブラリなし。quoting だけは自前実装（MS 公式規則の逆変換、battle-tested な Kotlin 実装が存在しないため build）。
- **Simplification**: 新規抽象は WatchedProcess の 1 型のみ。ProcessError ADT・formatProcessError・呼び出し元は一切触らない。

### Risks & Mitigations

- quoting 規則の誤り（実行時まで不可視）— 純粋関数化 + linuxX64 単体テストで規則自体を検証（Decision 4）。
- CreateProcessW lpCommandLine の String marshal 罠 — klib 調査で形状確定済み、design.md の Risks に明記。
- Job 割当前に孫プロセスが逃げるレース — CREATE_SUSPENDED → AssignProcessToJobObject → ResumeThread の順序で防止。
- darwin コピーの drift — 現状内容同一、smoke-macos がコンパイル非回帰を担保。

### References

- [Everyone quotes command line arguments the wrong way (MS DevBlogs)](https://learn.microsoft.com/en-us/archive/blogs/twistylittlepassagesallalike/everyone-quotes-command-line-arguments-the-wrong-way) — CommandLineToArgvW 逆規則の正典。
- [CreateProcessW (Win32 API)](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-createprocessw) — environment block / 継承ハンドル仕様。
- ADR 0035 — single-target expect/actual モデル。
- `.kiro/specs/527-mingw-fs-types/` — seam パターンと spike ハーネスの前例。
