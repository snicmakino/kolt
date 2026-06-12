# Final Verification — 527-mingw-fs-types (task 7)

実施日: 2026-06-12。手順は `spike/mingw-frontend/README.md` のとおり（kolt 0.26.0 = `build/debug/kolt.kexe`、def patch は検証後 revert 済み・未コミット）。

## R7.1 — mingwX64 フロントエンドエラー集合

`kolt build --target=mingwX64`（ハーネス適用下）の frontend エラー:

```
src/nativeMain/kotlin/kolt/cli/WatchLoop.kt
src/nativeMain/kotlin/kolt/infra/Process.kt
src/nativeMain/kotlin/kolt/infra/net/SockaddrUn.kt
src/nativeMain/kotlin/kolt/infra/net/UnixSocket.kt
```

エラー総数 40。受け入れ集合 {Process.kt, WatchLoop.kt, UnixSocket.kt, SockaddrUn.kt} と**完全一致**（ベースライン: 12 ファイル / 95 エラー → 4 ファイル / 40 エラー）。残 4 ファイルは #528（process spawn）/ #530（socket IPC）の所掌。mingwMain の全 actual（FileWatcherMingw 含む）はフロントエンド通過。

## R7.2 — linuxX64 非回帰

`kolt build` + `kolt test`: **2523 tests from 281 test cases — all PASSED**（3m 0.6s）。

## R7.3 — seam 規律

- `platform.windows` の import は mingwMain 以外（nativeMain / linuxMain / darwinMain）にゼロ
- nativeMain に `platform.posix` の uname / utsname / lstat / symlink / readlink / S_IFLNK / LOCK_* import なし
- 実行時 OS 分岐（isWindows 等）なし — プラットフォーム差異はすべて expect/actual

## 残課題（後続スライスへの引き継ぎ）

mingwMain actuals の実行時検証は #531 の Windows CI が所有（design Revalidation Triggers）。本 PR の frontend 検証は mingwMain のコンパイル成立しか見ないため、以下はすべて Windows 実機まで観測できない。PR #533 レビュー（2026-06-12）で挙がった項目を含めて整理する。

### #531 で実機検証・対応する項目

- **FileWatcher**: RDCW の overflow 時（bytesReturned==0）の rescan 合図を合成イベント化、watch 解放経路の不在、root subtree watch と `autoAddNewDirs` の二重配送、`drain()` の re-arm 失敗時に収集済みイベントを破棄する点（WatchLoop が `getOrElse { emptyList() }` で握るため変更が silent に消える — 安全側は「re-arm 失敗を記録しつつ収集済みは返す」）、watch 0 件時に timeoutMs を消費せず即 return する busy-spin の芽
- **Flock**: errno マッピング、`LOCKFILE_FAIL_IMMEDIATELY` を無条件付与している点（現状 ProjectLock は `LOCK_EX or LOCK_NB` のみ渡すので正しいが、将来 blocking lock 追加時の silent try-lock 化を防ぐなら `operation and LOCK_NB != 0` で分岐）、`_get_osfhandle` が bad fd で返す `INVALID_HANDLE_VALUE`(-1) が null チェックを素通りする点（後段 LockFileEx 失敗で EIO に落ちるため実害はないが意図経路ではない）
- **Symlink**: `CreateSymbolicLinkW`→`CopyFileW` フォールバック全般、copy fallback が相対 target を CWD 基準で解決する点（`CreateSymbolicLinkW` はリンク位置基準、`CopyFileW` は CWD 基準で乖離。現本番呼び出し元 `replaceSymlinkAtomically` は絶対パスを渡すため dormant）、ディレクトリ target 時の `SYMBOLIC_LINK_FLAG_DIRECTORY` 欠如
- **テストのゲーティング**: `PlatformFsTest.kt` / `HostUnameTest.kt` は `S_IFLNK` / `mkdtemp` / `/tmp` ハードコードに依存し mingwX64 の nativeTest をコンパイルできない。Windows CI 到達時に macOS 同様（st_mtim 系 divergence で実施済み）のターゲット別ゲーティングが必要

### 他スライス

- `.def` の mingw_x64 branch 本対応は #529（ハーネスの def-mingw.patch が出発点）
