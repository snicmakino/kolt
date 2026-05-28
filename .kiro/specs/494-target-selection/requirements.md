# Requirements Document

## Introduction

kolt の `kolt build` / `kolt test` は現在、`kolt.toml` の `[build] target` を invocation 単位で override する手段を持たない。 ホストが `[build] target` と一致しない場合、 `kolt test` は cross-target で走り、 cinterop が `.def` の host 不在 path（例: macOS 上での `compilerOpts.linux_x64 = -I/usr/include`）を引いて落ちる。 #494 で観測された macOS 上の `curl/curl.h file not found` がこの構造的問題の表出であり、 Phase 1 probe で target 切替が根本治療であると確認済み。

本機能は (1) `--target <name>` フラグを `kolt build` / `kolt test` に追加し、 (2) `kolt test` の default を host-native target に切り替えることで、 上記の構造を解消する。 `kolt build` の default behavior は不変とし、 `[build] target` を release artifact の宣言として尊重する。 Cargo の `cargo build` / `cargo test` の前例（kolt は既に `--release` で同 precedent を取り入れている）と同じ語彙で乗る。

破壊的変更（pre-v1 policy 下で許容）: non-host target で `kolt test` を叩いていた既存ユーザーは、 Phase 2 後は無言で host target にスイッチする。 Release notes で明示する。

## Boundary Context

- **In scope**:
  - `kolt build` / `kolt test` における `--target <name>` フラグの受理と検証
  - `kolt test` のデフォルト target を host-native に切り替える semantics
  - host (os, arch) → NATIVE_TARGETS メンバへの mapping
  - 実効 target をユーザーから観察可能にする情報出力
  - `kolt-usage` skill 更新と `docs/release-notes/v0.24.md` 追記
  - `.github/workflows/{unit-tests,self-host-smoke}.yml` macOS ジョブの #494 Phase 1 probe step 削除

- **Out of scope**:
  - `--target` の `build` / `test` 以外の subcommand（`run`, `publish`, `check`, `fmt` 等）への横展開
  - cross-target lockfile / cache layout の変更（既存 per-target partitioning でカバー済み）
  - `[build.targets.<name>]` schema 自体の拡張
  - #494 Phase 1 で surface した別件 2 種（macOS 非対応の nativeTest ソース、 v0.23.2 macOS bootstrap tarball に native compiler daemon jar が無い件）— 別 issue で扱う

- **Adjacent expectations**:
  - `[build.targets.<name>]` の source / test_source overlay 機構（#458, ADR 0035）はそのまま流用する。 本機能は effective target を切り替えるだけで overlay 解決ロジック自体は触らない。
  - konanc の sysroot DL、 cinterop の `.def` compilerOpts 選択、 dependency variant 解決は effective target に従って既存ロジック通りに動くことを前提とする。
  - `release.yml` は `kolt build --release` を Linux runner で叩いて linuxX64 artifact を作る contract に依存している。 `[build] target` を release artifact 宣言として残す本設計はこれに無影響であることが前提。

## Requirements

### Requirement 1: `--target` フラグの受理

**Objective:** kolt の開発者として、 `kolt.toml` の `[build] target` を書き換えずに invocation 単位で effective target を override したい。 `release.yml` などの永続的なターゲット宣言と CI ジョブ / ローカル一時試行を独立に扱うためである。

#### Acceptance Criteria

1. When the user runs `kolt build --target <name>`, the kolt CLI shall use `<name>` as the effective target for that invocation, regardless of `[build] target`.
2. When the user runs `kolt test --target <name>`, the kolt CLI shall use `<name>` as the effective target for that invocation, regardless of `[build] target` and regardless of host compatibility.
3. When `--target <name>` is present, the kolt CLI shall apply the `[build.targets.<name>]` overlay (sources / test_sources / etc.) to the effective configuration.
4. When `--target <name>` is present, the kolt CLI shall pass `<name>` to konanc / cinterop / native dependency resolution so that sysroot, `compilerOpts.<konan-target>`, and dependency variant selection all align with `<name>`.
5. When the user runs `kolt build --release --target <name>` or `kolt test --release --target <name>`, the kolt CLI shall compose `--release` and `--target` independently (release profile + target override applied together).
6. The kolt CLI shall accept `--target <name>` and `--target=<name>` forms equivalently, consistent with existing kolt flag conventions.

### Requirement 2: `--target` 値の検証

**Objective:** kolt の開発者として、 typo や非対応 target 名を無言で実行されたくない。 早期かつ明確に失敗してほしい。

#### Acceptance Criteria

1. If the value supplied to `--target` is not a member of NATIVE_TARGETS (`linuxX64`, `linuxArm64`, `macosX64`, `macosArm64`, `mingwX64`) or `"jvm"`, then the kolt CLI shall reject the invocation with a non-zero exit code before any compilation work begins.
2. If the value supplied to `--target` is rejected, then the kolt CLI shall emit an error message that lists the accepted values.
3. If `--target` is supplied without a value (e.g. `kolt build --target`), then the kolt CLI shall reject the invocation with a non-zero exit code and an error message indicating that a value is required.
4. When the value supplied to `--target` is a valid NATIVE_TARGETS member but no matching `[build.targets.<name>]` overlay exists in `kolt.toml`, the kolt CLI shall proceed using only the base `[build]` sources (no overlay) and shall not treat the missing overlay as an error.

### Requirement 3: `kolt test` の host-default 切替

**Objective:** kolt のユーザーとして、 `kolt test` がホスト上で実行可能な kexe を produce することを default で期待する。 `[build] target` がホストと不一致の場合に毎回 `--target` を付けて回るのは UX 上の摩擦である。

#### Acceptance Criteria

1. When the user runs `kolt test` without `--target` and `[build] target` is not executable on the current host, the kolt CLI shall use the host-native target as the effective target.
2. When the user runs `kolt test` without `--target` and `[build] target` is executable on the current host, the kolt CLI shall use `[build] target` as the effective target (no change from prior behavior).
3. When the user runs `kolt test --target <name>`, the kolt CLI shall honor `<name>` verbatim and shall not apply the host-default switch (explicit user choice overrides the auto-switch).
4. When the user runs `kolt build` (with or without `--release`) without `--target`, the kolt CLI shall use `[build] target` as the effective target regardless of host compatibility (build behavior is unchanged from prior behavior).
5. Where `[build] target` equals `"jvm"`, the kolt CLI shall treat the target as host-compatible (the JVM JAR runs on any host with a JDK) and shall not apply the host-default switch for `kolt test`.

### Requirement 4: ホスト検出と未知ホストの fallback

**Objective:** kolt のユーザーとして、 自分の OS / arch が `kolt test` の default 計算でどう扱われるかを予測可能にしたい。 未知ホストでの暗黙挙動は避けたい。

#### Acceptance Criteria

1. When detecting the host-native target, the kolt CLI shall map (os, arch) tuples to NATIVE_TARGETS as follows: (linux, x86_64) → linuxX64, (linux, aarch64) → linuxArm64, (macos, x86_64) → macosX64, (macos, aarch64) → macosArm64.
2. If the host (os, arch) tuple does not match any mapping in AC 4.1, then the kolt CLI shall not apply the host-default switch for `kolt test` and shall fall back to `[build] target` as the effective target.
3. If the host (os, arch) tuple does not match any mapping in AC 4.1 and `kolt test` is invoked without `--target`, the kolt CLI shall emit a one-line warning indicating that host detection failed and that `[build] target` is being used.

### Requirement 5: 実効 target の透過性

**Objective:** kolt のユーザーとして、 自分が叩いた `kolt test` が実際にどの target でビルド／実行されたかを後から確認したい。 特に host-default 切替が起きた場合に silent では困る。

#### Acceptance Criteria

1. When the host-default switch causes the effective target to differ from `[build] target` during `kolt test`, the kolt CLI shall emit a one-line notice identifying the effective target that was selected.
2. The kolt CLI shall include the effective target in error messages produced by `kolt build` / `kolt test` when a build / test failure references a target-specific artifact path, so that the user can locate the failure without ambiguity.
3. Where `--target` is supplied explicitly, the kolt CLI shall not emit a redundant notice (the user already declared the target).

### Requirement 6: 既存挙動の互換性

**Objective:** kolt のユーザーとして、 host が `[build] target` と一致する従来環境（典型: linuxX64 host + `[build] target = "linuxX64"`）では Phase 2 後も挙動が変わらないことを保証したい。 Release pipeline の回帰を避けたい。

#### Acceptance Criteria

1. While host (os, arch) maps to the same NATIVE_TARGETS value as `[build] target`, the kolt CLI shall produce identical effective target selection to the pre-Phase-2 behavior for `kolt build` and `kolt test`.
2. The kolt CLI's `kolt build` behavior (effective target selection, artifact path, dependency variant selection) shall remain identical to the pre-Phase-2 behavior whenever `--target` is not supplied.
3. While `kolt.toml` declares only a single host-matching target with no `[build.targets.<name>]` overlays, the kolt CLI shall produce no behavior change relative to pre-Phase-2 for any subcommand.

### Requirement 7: ドキュメンテーションと CI 後始末

**Objective:** kolt のユーザーとして、 `--target` フラグと `kolt test` の semantic 変更を発見可能な場所で読みたい。 また Phase 1 の臨時 CI hack はクリーンに撤去されてほしい。 ただし bootstrap kolt は前 release 版であり Phase 2 を直ちには知らないため、 probe 撤去は bootstrap bump 後に行う必要がある。

#### Acceptance Criteria

1. The kolt project shall update the `/kolt-usage` skill so that `--target` and the `kolt test` host-default semantics are documented as part of the supported CLI surface.
2. The kolt project shall update `kolt --help` (and `kolt build --help` / `kolt test --help` if they exist) so that `--target <name>` appears with its accepted values.
3. The kolt project shall add a `docs/release-notes/v0.24.md` entry describing the breaking change (`kolt test` default target now follows host) and the new flag.
4. While `KOLT_MACOS_BOOTSTRAP_TAG` points at a release older than the one that ships Phase 2, the kolt project shall keep the `#494 Phase 1 probe` step in `.github/workflows/unit-tests.yml` and `.github/workflows/self-host-smoke.yml`. (Bootstrap kolt does not yet know `--target` and would otherwise reproduce the cross-target cinterop failure.)
5. After a kolt release containing Phase 2 ships and `KOLT_MACOS_BOOTSTRAP_TAG` is bumped to that release in a follow-up PR, the kolt project shall delete the `#494 Phase 1 probe` step from `.github/workflows/unit-tests.yml`'s `macosArm64-test` job in the same follow-up PR. The macOS unit tests then exercise the new `kolt test` host-default semantics natively.
6. In the same follow-up PR as AC 7.5, the kolt project shall update `.github/workflows/self-host-smoke.yml`'s `macos-self-host` job's `Self-host build` step to invoke `$MACOS_BOOTSTRAP_KOLT build --target macosArm64` (explicit `--target`, because `kolt build` does not auto-switch per Req 6.2) and shall delete the Phase 1 probe step in the same change.

### Requirement 8: Phase 2 動作の CI 観察可能 assert

**Objective:** kolt の maintainer として、 Phase 2 が #494 の cinterop blocker を本当に解消したことを CI で観測可能にしたい。 別件の (A) `nativeTest` Linux 専用シンボルや (B) macOS bootstrap tarball の daemon jar 不在で macOS unit-tests / self-host-smoke ジョブが依然 red のままでも、 cinterop は通ったという事実を独立に確認したい。

#### Acceptance Criteria

1. When `kolt test` is invoked on a macOS host with the Phase 2 bootstrap kolt and the host-default switch fires, the kolt project shall observe in `kolt test` stderr (a) a line indicating the host-default switch occurred, and (b) the `generating cinterop klib for libcurl` / `libarchive` / `un` lines emitted by the existing cinterop runner.
2. If `kolt test` stderr on the macOS host contains the substring `curl/curl.h` or `archive.h` followed by `file not found`, the Phase 2 implementation shall be considered to have regressed and the CI assert shall fail.
3. The macOS CI jobs that exercise AC 8.1 may continue to fail at a later stage (e.g., kotlinc compile of `nativeTest` sources or daemon-jar canary) because of out-of-scope follow-ups (A) and (B). The Phase 2 completion gate shall be the AC 8.1 / 8.2 observation, not the overall job pass/fail.
